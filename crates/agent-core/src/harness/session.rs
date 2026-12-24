use crate::harness::context::compact_in_turn_messages;
use crate::harness::guard::LoopState;
use crate::harness::tools::truncator::{bound_receipt, RECEIPT_BUDGET_BYTES};
use crate::harness::tools::validate::validate_tool_args;
use crate::protocol::provider::{reply, Question};
use serde::Deserialize;
use serde_json::{json, Value};

/// 两端共用同一套响应解析。只产生提案，权限和实际操作留在宿主。
pub fn inspect(api: &str, response: &Value) -> Option<Value> {
    if !matches!(api, "chat" | "responses") || !response["error"].is_null() {
        return None;
    }
    if reply(api, response).is_some() {
        return Some(json!({"done": true}));
    }
    let (call, id, items) = if api == "responses" {
        if response["status"] != "completed" || !response["incomplete_details"].is_null() {
            return None;
        }
        let output = &response["output"];
        for item in output.as_array()? {
            if item["type"] == "message" {
                reply(api, &json!({"status": "completed", "output": [item]}))?;
            }
        }
        let mut calls = output
            .as_array()?
            .iter()
            .filter(|item| item["type"] != "reasoning" && item["type"] != "message");
        let call = calls.next()?;
        if calls.next().is_some()
            || call["type"] != "function_call"
            || call.get("status").is_some_and(|v| v != "completed")
        {
            return None;
        }
        (call, call["call_id"].as_str()?, output.clone())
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
        // DeepSeek 等非严格模式模型可能同时发出多个 tool_calls，这里只取第一条，其余丢弃不执行。
        let call = msg["tool_calls"].as_array()?.first()?;
        if call["type"] != "function" {
            return None;
        }
        let mut assistant = json!({"role": "assistant", "tool_calls": [call]});
        if let Some(content) = msg["content"].as_str().filter(|s| !s.trim().is_empty()) {
            assistant["content"] = json!(content);
        }
        (&call["function"], call["id"].as_str()?, json!([assistant]))
    };
    if id.trim().is_empty() || id.len() > 256 || id.chars().any(char::is_control) {
        return None;
    }
    if Question::parse(api, response).is_some() {
        return Some(json!({"done": true, "question": true, "callId": id}));
    }
    let name = call["name"].as_str()?;
    let raw = call["arguments"].as_str()?;
    let args = validate_tool_args(name, raw)?;
    Some(json!({"done": false, "name": name, "args": args, "callId": id, "items": items}))
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub struct StepInput {
    pub api: String,
    pub response: Value,
    #[serde(default)]
    pub state: Option<LoopState>,
}

/// Rust 驱动的单步判定：集成响应校验、callId 去重、重复动作检测、步数与熔断检查。
pub fn step(input: StepInput) -> Option<Value> {
    let mut state = input.state.unwrap_or_default();
    let inspected = inspect(&input.api, &input.response)?;
    if inspected["done"].as_bool() == Some(true) {
        if inspected["question"].as_bool() == Some(true) {
            let call_id = inspected["callId"].as_str()?;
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
        return Some(json!({"done": true, "state": state}));
    }
    let call_id = inspected["callId"].as_str()?;
    let name = inspected["name"].as_str()?;
    let args = &inspected["args"];
    let fresh = state.register_call(call_id, name, args)?;
    Some(json!({
        "done": false,
        "duplicate": !fresh,
        "name": name,
        "args": args,
        "callId": call_id,
        "items": inspected["items"],
        "step": state.steps,
        "state": state,
    }))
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

/// Rust 驱动的回执拼装：裁剪超大工具输出、步内压缩历史大回执、统一判定是否强制文本收尾。
pub fn append_tool_result(mut input: AppendInput) -> Option<Value> {
    if !matches!(input.api.as_str(), "chat" | "responses") {
        return None;
    }
    let responses = input.api == "responses";
    let key = if responses { "input" } else { "messages" };
    let (bounded_output, receipt_truncated) =
        bound_receipt(input.receipt.clone(), RECEIPT_BUDGET_BYTES);
    let force_text = input.state.observe_receipt(&input.name, &input.receipt);

    {
        let arr = input.request.get_mut(key)?.as_array_mut()?;
        for item in input.items {
            arr.push(item);
        }
        let tool_msg = if responses {
            json!({
                "type": "function_call_output",
                "call_id": input.call_id,
                "output": bounded_output
            })
        } else {
            json!({
                "role": "tool",
                "tool_call_id": input.call_id,
                "content": bounded_output
            })
        };
        arr.push(tool_msg);
    }

    let compacted_old = compact_in_turn_messages(&input.api, &mut input.request);
    if force_text {
        input.request["tool_choice"] = json!("none");
    }

    Some(json!({
        "request": input.request,
        "state": input.state,
        "forceText": force_text,
        "receiptTruncated": receipt_truncated,
        "compactedOld": compacted_old,
    }))
}
