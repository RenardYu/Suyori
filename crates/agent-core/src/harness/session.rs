use crate::harness::context::compact_in_turn_messages;
use crate::harness::guard::{LoopState, AGENT_STEPS};
use crate::harness::policy::{self, ToolConcurrency};
use crate::harness::tools::truncator::{bound_receipt, RECEIPT_BUDGET_BYTES};
use crate::harness::tools::validate::validate_tool_args;
use crate::protocol::provider::{reply, Question};
use serde::Deserialize;
use serde_json::{json, Value};

const MAX_CALLS_PER_TURN: usize = 8;

struct ParsedCall {
    call_id: String,
    name: String,
    args: Value,
}

fn valid_call_id(id: &str) -> bool {
    !id.trim().is_empty() && id.len() <= 256 && !id.chars().any(char::is_control)
}

/// 解析模型一轮回复中的所有合法工具提案（兼容 OpenAI Responses 多 function_call 与 Chat Completions 多 tool_calls）。
fn parse_turn(api: &str, response: &Value) -> Option<(Vec<ParsedCall>, Value, bool)> {
    if !matches!(api, "chat" | "responses") || !response["error"].is_null() {
        return None;
    }
    if reply(api, response).is_some() {
        return Some((Vec::new(), json!([]), false));
    }
    if Question::parse(api, response).is_some() {
        let id = if api == "responses" {
            response["output"]
                .as_array()?
                .iter()
                .find(|item| item["type"] == "function_call")?["call_id"]
                .as_str()?
        } else {
            response["choices"].as_array()?.first()?["message"]["tool_calls"]
                .as_array()?
                .first()?["id"]
                .as_str()?
        };
        if !valid_call_id(id) {
            return None;
        }
        return Some((
            vec![ParsedCall {
                call_id: id.to_owned(),
                name: "ask_user".into(),
                args: json!({}),
            }],
            json!([]),
            true,
        ));
    }

    if api == "responses" {
        if response["status"] != "completed" || !response["incomplete_details"].is_null() {
            return None;
        }
        let output = response["output"].as_array()?;
        for item in output {
            if item["type"] == "message" {
                reply(api, &json!({"status": "completed", "output": [item]}))?;
            }
        }
        let mut parsed = Vec::new();
        let mut kept_items = Vec::new();
        for item in output {
            match item["type"].as_str() {
                Some("reasoning") | Some("message") => kept_items.push(item.clone()),
                Some("function_call") => {
                    if item.get("status").is_some_and(|v| v != "completed") {
                        return None;
                    }
                    if parsed.len() >= MAX_CALLS_PER_TURN {
                        continue;
                    }
                    let id = item["call_id"].as_str()?;
                    let name = item["name"].as_str()?;
                    let raw = item["arguments"].as_str()?;
                    if !valid_call_id(id) {
                        return None;
                    }
                    let args = validate_tool_args(name, raw)?;
                    parsed.push(ParsedCall {
                        call_id: id.to_owned(),
                        name: name.to_owned(),
                        args,
                    });
                    kept_items.push(item.clone());
                }
                _ => return None,
            }
        }
        if parsed.is_empty() {
            return None;
        }
        Some((parsed, Value::Array(kept_items), false))
    } else {
        let [choice] = response["choices"].as_array()?.as_slice() else {
            return None;
        };
        let msg = &choice["message"];
        if choice["finish_reason"] != "tool_calls"
            || !msg["function_call"].is_null()
            || !msg["refusal"].is_null()
        {
            return None;
        }
        let raw_calls = msg["tool_calls"].as_array()?;
        if raw_calls.is_empty() {
            return None;
        }
        let mut parsed = Vec::new();
        let mut kept_calls = Vec::new();
        for call in raw_calls.iter().take(MAX_CALLS_PER_TURN) {
            if call["type"] != "function" {
                return None;
            }
            let id = call["id"].as_str()?;
            let func = &call["function"];
            let name = func["name"].as_str()?;
            let raw = func["arguments"].as_str()?;
            if !valid_call_id(id) {
                return None;
            }
            let args = validate_tool_args(name, raw)?;
            parsed.push(ParsedCall {
                call_id: id.to_owned(),
                name: name.to_owned(),
                args,
            });
            kept_calls.push(call.clone());
        }
        let mut assistant = json!({"role": "assistant", "tool_calls": kept_calls});
        if let Some(content) = msg["content"].as_str().filter(|s| !s.trim().is_empty()) {
            assistant["content"] = json!(content);
        }
        Some((parsed, json!([assistant]), false))
    }
}

/// 兼容旧版单调用 inspect 接口。
pub fn inspect(api: &str, response: &Value) -> Option<Value> {
    let (calls, items, is_question) = parse_turn(api, response)?;
    if is_question {
        let first = calls.first()?;
        return Some(json!({"done": true, "question": true, "callId": first.call_id}));
    }
    let Some(first) = calls.first() else {
        return Some(json!({"done": true}));
    };
    // 旧 inspect 契约下 Responses 若出现多调用仍拒绝，保持与历史测试一致；新调用方请使用 harness_step。
    if api == "responses" && calls.len() > 1 {
        return None;
    }
    let single_items = if api == "chat" && calls.len() > 1 {
        let mut msg = items[0].clone();
        if let Some(first_call) = msg["tool_calls"]
            .as_array()
            .and_then(|a| a.first())
            .cloned()
        {
            msg["tool_calls"] = json!([first_call]);
        }
        json!([msg])
    } else {
        items
    };
    Some(json!({
        "done": false,
        "name": first.name,
        "args": first.args,
        "callId": first.call_id,
        "items": single_items,
    }))
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub struct StepInput {
    pub api: String,
    pub response: Value,
    #[serde(default)]
    pub state: Option<LoopState>,
    #[serde(default)]
    pub plan_mode: bool,
}

/// Rust 驱动的单步判定：支持多工具批次、只读并发判定、Plan Mode 拦截、callId 去重、重复动作检测、步数与熔断检查。
pub fn step(input: StepInput) -> Option<Value> {
    let mut state = input.state.unwrap_or_default();
    let (parsed, items, is_question) = parse_turn(&input.api, &input.response)?;
    if is_question {
        let call_id = &parsed.first()?.call_id;
        if !state.register_question(call_id) {
            return None;
        }
        return Some(json!({
            "done": true,
            "question": true,
            "callId": call_id,
            "state": state,
        }));
    }
    if parsed.is_empty() {
        return Some(json!({"done": true, "state": state}));
    }

    // 截断超过剩余步数配额的多余并行调用，并同步裁剪 items 保持 tool_call_id 一一对应。
    let remaining = AGENT_STEPS.saturating_sub(state.steps);
    if state.force_text || remaining == 0 {
        return None;
    }
    let take_count = parsed.len().min(remaining);
    let active_calls = &parsed[..take_count];
    let kept_items = trim_items(&input.api, items, active_calls);

    let mut out_calls = Vec::with_capacity(active_calls.len());
    let mut all_parallel_safe = active_calls.len() > 1;
    for c in active_calls {
        let fresh = state.register_call(&c.call_id, &c.name, &c.args)?;
        let plan_blocked = input.plan_mode && policy::blocked_in_plan_mode(&c.name);
        let can_parallel = policy::concurrency(&c.name) == ToolConcurrency::ReadOnlyParallel;
        if !can_parallel {
            all_parallel_safe = false;
        }
        out_calls.push(json!({
            "callId": c.call_id,
            "name": c.name,
            "args": c.args,
            "duplicate": !fresh,
            "planBlocked": plan_blocked,
            "parallel": can_parallel,
            "alwaysConfirm": policy::always_requires_confirm(&c.name),
        }));
    }

    let first = &out_calls[0];
    Some(json!({
        "done": false,
        "parallel": all_parallel_safe,
        "calls": out_calls,
        // 向后兼容旧版单调用宿主字段：
        "duplicate": first["duplicate"],
        "planBlocked": first["planBlocked"],
        "name": first["name"],
        "args": first["args"],
        "callId": first["callId"],
        "items": kept_items,
        "step": state.steps,
        "state": state,
    }))
}

fn trim_items(api: &str, items: Value, kept: &[ParsedCall]) -> Value {
    let ids: std::collections::HashSet<&str> = kept.iter().map(|c| c.call_id.as_str()).collect();
    if api == "responses" {
        let filtered: Vec<Value> = items
            .as_array()
            .cloned()
            .unwrap_or_default()
            .into_iter()
            .filter(|item| {
                item["type"] != "function_call"
                    || item["call_id"].as_str().is_some_and(|id| ids.contains(id))
            })
            .collect();
        Value::Array(filtered)
    } else {
        let mut arr = items.as_array().cloned().unwrap_or_default();
        if let Some(msg) = arr.first_mut() {
            if let Some(tc) = msg["tool_calls"].as_array() {
                let filtered: Vec<Value> = tc
                    .iter()
                    .filter(|c| c["id"].as_str().is_some_and(|id| ids.contains(id)))
                    .cloned()
                    .collect();
                msg["tool_calls"] = Value::Array(filtered);
            }
        }
        Value::Array(arr)
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub struct AppendInput {
    pub api: String,
    pub request: Value,
    pub state: LoopState,
    pub items: Vec<Value>,
    #[serde(rename = "callId")]
    pub call_id: String,
    pub name: String,
    pub receipt: Value,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub struct BatchReceipt {
    #[serde(rename = "callId")]
    pub call_id: String,
    pub name: String,
    pub receipt: Value,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub struct AppendBatchInput {
    pub api: String,
    pub request: Value,
    pub state: LoopState,
    pub items: Vec<Value>,
    pub results: Vec<BatchReceipt>,
}

/// 单条回执拼装（兼容既有接口，内部委托给批处理实现）。
pub fn append_tool_result(input: AppendInput) -> Option<Value> {
    append_batch(AppendBatchInput {
        api: input.api,
        request: input.request,
        state: input.state,
        items: input.items,
        results: vec![BatchReceipt {
            call_id: input.call_id,
            name: input.name,
            receipt: input.receipt,
        }],
    })
}

/// Rust 驱动的批次工具回执拼装：按原始顺序裁剪每条输出、步内压缩历史大回执并统一熔断。
pub fn append_batch(mut input: AppendBatchInput) -> Option<Value> {
    if !matches!(input.api.as_str(), "chat" | "responses") || input.results.is_empty() {
        return None;
    }
    let responses = input.api == "responses";
    let key = if responses { "input" } else { "messages" };
    // 多条并行回执共享总预算上限，确保单轮不会瞬间灌爆上下文。
    let per_budget = if input.results.len() > 1 {
        (RECEIPT_BUDGET_BYTES * 2 / input.results.len()).clamp(4096, RECEIPT_BUDGET_BYTES)
    } else {
        RECEIPT_BUDGET_BYTES
    };

    let mut any_truncated = false;
    let mut force_text = input.state.force_text;

    {
        let arr = input.request.get_mut(key)?.as_array_mut()?;
        for item in input.items {
            arr.push(item);
        }
        for res in input.results {
            if input.state.observe_receipt(&res.name, &res.receipt) {
                force_text = true;
            }
            let mut receipt = res.receipt;
            if input.state.should_warn_pagination(&res.name) {
                if let Some(obj) = receipt.as_object_mut() {
                    obj.insert(
                        "loop_hint".into(),
                        json!("You have called this search/list tool many times in a row. Stop paging and summarize what you already know, or use query_media / storage_breakdown for fast aggregate counts."),
                    );
                }
            }
            let (bounded_output, truncated) = bound_receipt(receipt, per_budget);
            if truncated {
                any_truncated = true;
            }
            let tool_msg = if responses {
                json!({
                    "type": "function_call_output",
                    "call_id": res.call_id,
                    "output": bounded_output
                })
            } else {
                json!({
                    "role": "tool",
                    "tool_call_id": res.call_id,
                    "content": bounded_output
                })
            };
            arr.push(tool_msg);
        }
    }

    let compacted_old = compact_in_turn_messages(&input.api, &mut input.request);
    if force_text {
        input.request["tool_choice"] = json!("none");
    }

    Some(json!({
        "request": input.request,
        "state": input.state,
        "forceText": force_text,
        "receiptTruncated": any_truncated,
        "compactedOld": compacted_old,
    }))
}
