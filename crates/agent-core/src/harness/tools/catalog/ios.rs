//! iOS 专属：快捷指令桥。

use super::{text, ToolSpec};
use crate::harness::tools::registry::{Approval::*, Availability::*, Effect::*};
use serde_json::json;

pub(super) fn specs() -> Vec<ToolSpec> {
    vec![ToolSpec {
        name: "run_shortcut",
        availability: Ios,
        effect: External,
        approval: EveryTime,
        description: "Trigger a user-installed Apple Shortcut by exact name with optional text input after user confirmation.",
        params: |_| json!({"name": text(), "input": text()}),
    }]
}
