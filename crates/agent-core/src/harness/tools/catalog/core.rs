//! Harness 核心：澄清提问与实时计划。

use super::{text, ToolSpec};
use crate::harness::tools::registry::{Approval::*, Availability::*, Effect::*};
use serde_json::json;

pub(super) fn specs() -> Vec<ToolSpec> {
    vec![
        ToolSpec {
            name: "ask_user",
            availability: All,
            effect: Interact,
            approval: ByAccessMode,
            description: "Ask one necessary clarifying question only when missing user intent blocks progress. Never include a custom/other option.",
            params: |_| {
                json!({
                    "question": text(),
                    "options": {"type":"array","items":{"type":"string"}}
                })
            },
        },
        ToolSpec {
            name: "update_plan",
            availability: All,
            effect: State,
            approval: ByAccessMode,
            description: "Maintain a concise live checklist (1-12 steps) for multi-step work so the user sees progress. Always pass the full ordered list.",
            params: |_| {
                json!({
                    "steps": {
                        "type": "array",
                        "items": {
                            "type": "object",
                            "properties": {
                                "title": text(),
                                "status": {"type":"string","enum":["pending","in_progress","done","skipped"]}
                            },
                            "required": ["title", "status"],
                            "additionalProperties": false
                        }
                    }
                })
            },
        },
    ]
}
