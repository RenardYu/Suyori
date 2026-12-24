use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::BTreeSet;

// 一次发送最多执行的工具调用数，宿主必须按同一上限强制。
pub const AGENT_STEPS: usize = 20;

// 同一工具连续出错（非权限拒绝）达到该次数后触发熔断，避免模型死循环空转。
const MAX_CONSECUTIVE_SAME_TOOL_ERRORS: u8 = 3;

/// 单轮多步工具循环的显式运行态（在内存往返于宿主与 Rust 之间，无 DB 锁开销）。
#[derive(Default, Serialize, Deserialize, Clone, Debug)]
#[serde(default, deny_unknown_fields)]
pub struct LoopState {
    pub steps: usize,
    pub call_ids: BTreeSet<String>,
    pub action_signatures: BTreeSet<String>,
    pub force_text: bool,
    pub last_error_tool: String,
    pub consecutive_tool_errors: u8,
    pub last_screen_hash: String,
    pub stagnant_ui_steps: u8,
}

impl LoopState {
    pub fn canonical_signature(name: &str, args: &Value) -> String {
        format!("{name}:{}", canonical_json(args))
    }

    /// 登记一次工具调用，返回是否为首次非重复调用。
    pub fn register_call(&mut self, call_id: &str, name: &str, args: &Value) -> Option<bool> {
        if self.force_text || self.steps >= AGENT_STEPS {
            return None;
        }
        if !self.call_ids.insert(call_id.to_owned()) {
            return None;
        }
        self.steps += 1;
        let sig = Self::canonical_signature(name, args);
        Some(self.action_signatures.insert(sig))
    }

    pub fn register_question(&mut self, call_id: &str) -> bool {
        !self.force_text && self.call_ids.insert(call_id.to_owned())
    }

    /// 根据工具回执更新熔断状态，返回是否应立即强制下一轮以纯文本结束。
    pub fn observe_receipt(&mut self, name: &str, receipt: &Value) -> bool {
        let err = receipt["error"].as_str().unwrap_or("");
        if err == "permission_denied" || err == "no_access" || err == "sensitive_screen_blocked" {
            self.force_text = true;
            return true;
        }
        // GUI Agent 界面停滞检测：连续 3 次观察到相同画面哈希强制停止，避免无意义盲点。
        if name == "ui_observe" {
            if let Some(hash) = receipt["screen_hash"].as_str().filter(|s| !s.is_empty()) {
                if self.last_screen_hash == hash {
                    self.stagnant_ui_steps = self.stagnant_ui_steps.saturating_add(1);
                } else {
                    self.last_screen_hash = hash.to_owned();
                    self.stagnant_ui_steps = 1;
                }
                if self.stagnant_ui_steps >= 3 {
                    self.force_text = true;
                    return true;
                }
            }
        }
        if !err.is_empty() && err != "duplicate_call" {
            if self.last_error_tool == name {
                self.consecutive_tool_errors = self.consecutive_tool_errors.saturating_add(1);
            } else {
                self.last_error_tool = name.to_owned();
                self.consecutive_tool_errors = 1;
            }
            if self.consecutive_tool_errors >= MAX_CONSECUTIVE_SAME_TOOL_ERRORS {
                self.force_text = true;
                return true;
            }
        } else if err.is_empty() {
            self.last_error_tool.clear();
            self.consecutive_tool_errors = 0;
        }
        if self.steps >= AGENT_STEPS {
            self.force_text = true;
        }
        self.force_text
    }
}

/// 确定性键序 JSON 编码，确保重复调用签名不受字段顺序影响。
fn canonical_json(value: &Value) -> String {
    match value {
        Value::Object(map) => {
            let mut keys: Vec<&String> = map.keys().collect();
            keys.sort();
            let mut out = String::from("{");
            for (i, k) in keys.into_iter().enumerate() {
                if i > 0 {
                    out.push(',');
                }
                out.push_str(&serde_json::to_string(k).unwrap_or_default());
                out.push(':');
                out.push_str(&canonical_json(&map[k]));
            }
            out.push('}');
            out
        }
        Value::Array(arr) => {
            let mut out = String::from("[");
            for (i, item) in arr.iter().enumerate() {
                if i > 0 {
                    out.push(',');
                }
                out.push_str(&canonical_json(item));
            }
            out.push(']');
            out
        }
        other => other.to_string(),
    }
}
