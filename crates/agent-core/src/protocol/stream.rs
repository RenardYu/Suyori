use crate::protocol::provider::Failure;
use crate::runtime::messages;
use rusqlite::{params, OptionalExtension, Transaction};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

// 仅保留文本或一次函数调用的增量，不保存模型推理或原始网络帧。
#[derive(Default, Serialize, Deserialize)]
#[serde(default)]
struct State {
    seq: u32,
    name: String,
    arguments: String,
    ended: bool,
}

impl State {
    fn consume(&mut self, api: &str, data: &str, chat: bool) -> Result<Option<Value>, ()> {
        if data.is_empty() {
            return Ok(None);
        }
        if data == "[DONE]" {
            if api != "chat" || !self.ended {
                return Err(());
            }
            if chat {
                return Ok(Some(
                    json!({"choices":[{"finish_reason":"stop","message":{"content":self.arguments}}]}),
                ));
            }
            return Ok(Some(
                json!({"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[{
                    "type":"function","function":{"name": self.name,"arguments":self.arguments}
                }]}}]}),
            ));
        }
        let event: Value = serde_json::from_str(data).map_err(|_| ())?;
        if !event["error"].is_null() {
            return Err(());
        }
        if api == "responses" {
            match event["type"].as_str().ok_or(())? {
                "response.completed" => return Ok(Some(event["response"].clone())),
                "error" | "response.failed" | "response.incomplete" | "response.refusal.delta" => {
                    return Err(())
                }
                "response.function_call_arguments.delta" if chat => return Err(()),
                "response.output_text.delta" if chat => {
                    self.arguments.push_str(event["delta"].as_str().ok_or(())?);
                }
                "response.function_call_arguments.delta" => {
                    self.arguments.push_str(event["delta"].as_str().ok_or(())?);
                }
                _ => {}
            }
        } else {
            let choices = event["choices"].as_array().ok_or(())?;
            if choices.is_empty() {
                return Ok(None);
            }
            if choices.len() != 1 || self.ended {
                return Err(());
            }
            let choice = &choices[0];
            let delta = &choice["delta"];
            if !delta["refusal"].is_null() {
                return Err(());
            }
            if chat {
                if !delta["tool_calls"].is_null() || !delta["function_call"].is_null() {
                    return Err(());
                }
                if let Some(text) = delta["content"].as_str() {
                    self.arguments.push_str(text);
                }
            } else if !delta["tool_calls"].is_null() {
                let calls = delta["tool_calls"].as_array().ok_or(())?;
                if calls.len() > 1 {
                    return Err(());
                }
                if let Some(call) = calls.first() {
                    if call["index"] != 0 || (!call["type"].is_null() && call["type"] != "function")
                    {
                        return Err(());
                    }
                    let f = &call["function"];
                    if let Some(name) = f["name"].as_str() {
                        self.name.push_str(name);
                    }
                    if let Some(args) = f["arguments"].as_str() {
                        self.arguments.push_str(args);
                    }
                }
            }
            if !choice["finish_reason"].is_null() {
                if choice["finish_reason"] != if chat { "stop" } else { "tool_calls" } {
                    return Err(());
                }
                self.ended = true;
            }
        }
        if self.arguments.len() > 65536 || self.name.len() > 64 {
            return Err(());
        }
        Ok(None)
    }

    fn preview(&self) -> String {
        // 预览只展示已闭合的文本，半个转义字符或未完成的条目等下一帧。
        let mut rest = self.arguments.as_str();
        let mut lines = Vec::new();
        while let Some(index) = rest.find('"') {
            rest = &rest[index..];
            let mut parser = serde_json::Deserializer::from_str(rest).into_iter::<String>();
            let Some(Ok(text)) = parser.next() else { break };
            rest = rest[parser.byte_offset()..].trim_start();
            if rest.is_empty() || rest.starts_with(':') {
                continue;
            }
            if lines.len() >= 31 || text.chars().any(char::is_control) || text.chars().count() > 240
            {
                break;
            }
            lines.push(text);
        }
        lines.join("\n")
    }
}

pub fn receive(tx: &Transaction<'_>, id: i64, seq: u32, frame: &str) -> rusqlite::Result<Value> {
    let row: Option<(String, String, String)> = tx
        .query_row(
            "SELECT api, stream_state, kind FROM tasks WHERE id=? AND status='planning' AND stream_state IS NOT NULL",
            [id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?;
    let Some((api, raw, kind)) = row else {
        return Ok(json!({"error":"任务已结束"}));
    };
    let Ok(mut state) = serde_json::from_str::<State>(&raw) else {
        return Ok(json!({"error":"接收进度损坏"}));
    };
    if state.seq.checked_add(1) != Some(seq) {
        return Ok(json!({"error":"回复顺序不匹配"}));
    }
    state.seq = seq;
    let data = frame
        .lines()
        .filter_map(|l| l.strip_prefix("data:"))
        .map(str::trim_start)
        .collect::<Vec<_>>()
        .join("\n");
    let chat = kind == "chat";
    match state.consume(&api, data.trim(), chat) {
        Ok(None) => {
            let preview = if chat {
                state.arguments.clone()
            } else {
                state.preview()
            };
            tx.execute(
                "UPDATE tasks SET stream_state=?, preview=? WHERE id=? AND status='planning'",
                params![json!(state).to_string(), preview, id],
            )?;
            return Ok(json!({"v":1,"finished":false,"preview":preview}));
        }
        Ok(Some(response)) => {
            messages::complete(tx, id, &response, None)?;
        }
        Err(()) => {
            messages::complete(tx, id, &Value::Null, Some(Failure::Invalid))?;
        }
    }
    Ok(json!({"v":1,"finished":true}))
}

// 工作模式的每次推理使用独立的内存缓冲，支持单轮最多 8 条并行工具调用。未经校验的工具参数不写入数据库或界面。
#[derive(Default, Serialize, Deserialize, Clone)]
#[serde(default, deny_unknown_fields)]
struct PendingCall {
    index: usize,
    id: String,
    name: String,
    args: String,
}

#[derive(Default, Serialize, Deserialize)]
#[serde(default, deny_unknown_fields)]
struct AgentStream {
    seq: u32,
    text: String,
    calls: Vec<PendingCall>,
    finish: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Frame {
    api: String,
    seq: u32,
    state: Option<AgentStream>,
    frame: String,
}

impl Frame {
    pub fn decode(self) -> Option<Value> {
        let mut state = self.state.unwrap_or_default();
        if state.seq.checked_add(1)? != self.seq
            || !matches!(self.api.as_str(), "chat" | "responses")
        {
            return None;
        }
        state.seq = self.seq;
        let data = self
            .frame
            .lines()
            .filter_map(|line| line.strip_prefix("data:"))
            .map(str::trim_start)
            .collect::<Vec<_>>()
            .join("\n");
        if data.trim().is_empty() {
            return Some(json!({"state":state}));
        }
        if data.trim() == "[DONE]" {
            if self.api != "chat" {
                return None;
            }
            let message = match state.finish.as_str() {
                "stop" if state.calls.is_empty() => json!({"content":state.text}),
                "tool_calls" if !state.calls.is_empty() => {
                    let mut calls = state.calls.clone();
                    calls.sort_by_key(|c| c.index);
                    let mut assembled = Vec::with_capacity(calls.len());
                    for c in calls {
                        if c.name.is_empty() || c.id.is_empty() {
                            return None;
                        }
                        assembled.push(json!({
                            "type": "function",
                            "id": c.id,
                            "function": {"name": c.name, "arguments": c.args}
                        }));
                    }
                    json!({"content":state.text,"tool_calls":assembled})
                }
                _ => return None,
            };
            return Some(
                json!({"response":{"choices":[{"finish_reason":state.finish,"message":message}]}}),
            );
        }
        let event: Value = serde_json::from_str(&data).ok()?;
        if !event["error"].is_null() {
            return None;
        }
        let delta = if self.api == "responses" {
            match event["type"].as_str()? {
                "response.completed" => return Some(json!({"response":event.get("response")?})),
                "error" | "response.failed" | "response.incomplete" | "response.refusal.delta" => {
                    return None
                }
                "response.output_text.delta" => event["delta"].as_str()?,
                _ => "",
            }
        } else {
            let choices = event["choices"].as_array()?;
            if choices.is_empty() {
                return Some(json!({"state":state}));
            }
            let [choice] = choices.as_slice() else {
                return None;
            };
            let delta = &choice["delta"];
            if !delta["refusal"].is_null() || !delta["function_call"].is_null() {
                return None;
            }
            if !state.finish.is_empty() {
                // 部分兼容服务在 finish_reason 后还会发一条空 delta 的用量帧，直接忽略。
                let empty_delta = delta["content"].is_null()
                    && delta["tool_calls"].is_null()
                    && choice["finish_reason"].is_null();
                return empty_delta.then(|| json!({"state":state,"delta":""}));
            }
            if !delta["tool_calls"].is_null() {
                let calls = delta["tool_calls"].as_array()?;
                for call in calls {
                    let index = usize::try_from(call["index"].as_u64()?).ok()?;
                    // 单轮最多保留前 8 条并行工具调用，超出的忽略以防上下文暴涨。
                    if index >= 8 {
                        continue;
                    }
                    if let Some(kind) = call["type"].as_str() {
                        if !kind.is_empty() && kind != "function" {
                            return None;
                        }
                    } else if !call["type"].is_null() {
                        return None;
                    }
                    let slot = if let Some(pos) = state.calls.iter().position(|c| c.index == index)
                    {
                        &mut state.calls[pos]
                    } else {
                        state.calls.push(PendingCall {
                            index,
                            ..PendingCall::default()
                        });
                        state.calls.last_mut().unwrap()
                    };
                    if let Some(id) = call["id"].as_str() {
                        if !id.is_empty() {
                            if !slot.id.is_empty() && id != slot.id {
                                return None;
                            }
                            slot.id = id.into();
                        }
                    } else if !call["id"].is_null() {
                        return None;
                    }
                    for (key, output) in [("name", &mut slot.name), ("arguments", &mut slot.args)] {
                        let part = &call["function"][key];
                        if !part.is_null() {
                            output.push_str(part.as_str()?);
                        }
                    }
                }
            }
            if !choice["finish_reason"].is_null() {
                state.finish = choice["finish_reason"].as_str()?.into();
            }
            if delta["content"].is_null() {
                ""
            } else {
                delta["content"].as_str()?
            }
        };
        // Responses 在终帧提供完整输出，增量只用于展示。
        if self.api == "chat" {
            state.text.push_str(delta);
        }
        let total_args: usize = state.calls.iter().map(|c| c.args.len()).sum();
        if state.text.len() > 65536
            || total_args > 400_000
            || state
                .calls
                .iter()
                .any(|c| c.name.len() > 64 || c.id.len() > 256)
        {
            return None;
        }
        Some(json!({"state":state,"delta":delta}))
    }
}
