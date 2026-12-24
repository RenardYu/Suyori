use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::BTreeSet;

// 一次发送最多执行的工具调用数，宿主必须按同一上限强制。
pub const AGENT_STEPS: usize = 20;

// 同一工具连续出错（非权限拒绝）达到该次数后触发熔断，避免模型死循环空转。
const MAX_CONSECUTIVE_SAME_TOOL_ERRORS: u8 = 3;

// 连续重复调用达到该次数立即熔断收尾，防止小模型原地打转耗尽 20 步。
const MAX_CONSECUTIVE_DUPLICATES: u8 = 2;

// 同一检索工具单轮连续翻页/调用超过阈值后提示收口，达到硬上限强制收尾。
const SAME_SEARCH_STREAK_WARN: u8 = 6;
const SAME_SEARCH_STREAK_STOP: u8 = 10;

fn is_paginated_search(name: &str) -> bool {
    matches!(name, "search_files" | "list_files" | "grep_files")
}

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
    pub consecutive_duplicates: u8,
    pub last_tool_name: String,
    pub same_tool_streak: u8,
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

    /// 当前是否处于同一检索工具连续翻页过多状态（供回执注入收口提示）。
    pub fn should_warn_pagination(&self, name: &str) -> bool {
        is_paginated_search(name)
            && self.last_tool_name == name
            && self.same_tool_streak >= SAME_SEARCH_STREAK_WARN
            && !self.force_text
    }

    /// 根据工具回执更新熔断状态，返回是否应立即强制下一轮以纯文本结束。
    pub fn observe_receipt(&mut self, name: &str, receipt: &Value) -> bool {
        let err = receipt["error"].as_str().unwrap_or("");
        if err == "permission_denied" || err == "no_access" || err == "sensitive_screen_blocked" {
            self.force_text = true;
            return true;
        }
        // 重复调用熔断：连续 2 次 duplicate_call 立即收尾。
        if err == "duplicate_call" {
            self.consecutive_duplicates = self.consecutive_duplicates.saturating_add(1);
            if self.consecutive_duplicates >= MAX_CONSECUTIVE_DUPLICATES {
                self.force_text = true;
                return true;
            }
        } else {
            self.consecutive_duplicates = 0;
        }
        // 连续调用同一检索工具计数（防止无限翻页空转）。
        if is_paginated_search(name) {
            if self.last_tool_name == name {
                self.same_tool_streak = self.same_tool_streak.saturating_add(1);
            } else {
                self.last_tool_name = name.to_owned();
                self.same_tool_streak = 1;
            }
            if self.same_tool_streak >= SAME_SEARCH_STREAK_STOP {
                self.force_text = true;
                return true;
            }
        } else {
            self.last_tool_name.clear();
            self.same_tool_streak = 0;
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

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn duplicate_calls_break_loop_after_two() {
        let mut s = LoopState::default();
        assert!(!s.observe_receipt("list_files", &json!({"error": "duplicate_call"})));
        assert!(s.observe_receipt("list_files", &json!({"error": "duplicate_call"})));
        assert!(s.force_text);
    }

    #[test]
    fn paginated_search_streak_warns_then_stops() {
        let mut s = LoopState::default();
        for i in 1..=5 {
            assert!(!s.observe_receipt("search_files", &json!({"total_matches": i})));
            assert!(!s.should_warn_pagination("search_files"));
        }
        assert!(!s.observe_receipt("search_files", &json!({"total_matches": 6})));
        assert!(s.should_warn_pagination("search_files"));
        for i in 7..=9 {
            assert!(!s.observe_receipt("search_files", &json!({"total_matches": i})));
        }
        assert!(s.observe_receipt("search_files", &json!({"total_matches": 10})));
        assert!(s.force_text);
    }
}
