//! Android 专属：设备状态、系统设置、媒体按键、应用启动、通知、AI 选片删除与实验室 GUI Agent。

use super::{int, text, ToolSpec};
use crate::harness::tools::registry::{Approval::*, Availability::*, Effect::*};
use serde_json::json;

pub(super) fn specs() -> Vec<ToolSpec> {
    vec![
        ToolSpec {
            name: "count_images",
            availability: Android,
            effect: Read,
            approval: ByAccessMode,
            description: "Count images added in the last 1-31 local calendar days including today. Returns daily aggregate counts only.",
            params: |_| json!({"days": int(1, 31)}),
        },
        ToolSpec {
            name: "device_status",
            availability: Android,
            effect: Read,
            approval: ByAccessMode,
            description: "Read battery percentage or available internal storage.",
            params: |_| json!({"metric": {"type":"string","enum":["battery","storage"]}}),
        },
        ToolSpec {
            name: "open_settings",
            availability: Android,
            effect: External,
            approval: ByAccessMode,
            description: "Ask to open a system settings page. Cannot change settings.",
            params: |_| json!({"page": {"type":"string","enum":["wifi","bluetooth","storage","app"]}}),
        },
        ToolSpec {
            name: "media_control",
            availability: Android,
            effect: External,
            approval: ByAccessMode,
            description: "Send a standard media playback key event (play_pause, next, previous, stop) to the active music app on Android.",
            params: |_| json!({"action": {"type":"string","enum":["play_pause","next","previous","stop"]}}),
        },
        ToolSpec {
            name: "list_apps",
            availability: Android,
            effect: Read,
            approval: ByAccessMode,
            description: "List installed launchable apps on Android filtered by optional query keyword (matches display name or package).",
            params: |_| json!({"query": text(), "limit": int(1, 100)}),
        },
        ToolSpec {
            name: "open_app",
            availability: Android,
            effect: External,
            approval: ByAccessMode,
            description: "Launch an installed Android app by display name (e.g. QQ音乐, 微信, 抖音) or package name. Call it directly when the user asks to open an app; list_apps is only needed if this returns ambiguous or not_installed.",
            params: |_| json!({"app": text()}),
        },
        ToolSpec {
            name: "read_notifications",
            availability: Android,
            effect: Read,
            approval: ByAccessMode,
            description: "Read recent non-sensitive cached notifications (requires user opt-in Notification Listener permission). Sensitive OTP/payment notifications are redacted.",
            params: |_| json!({"query": text(), "limit": int(1, 50)}),
        },
        ToolSpec {
            name: "trash_media",
            availability: Android,
            effect: Mutating,
            approval: EveryTime,
            description: "AI-assisted photo deletion: propose moving specific photos (ids from query_media kind=image) to the system trash (recoverable for 30 days). The user sees one review card with thumbnails and can confirm your selection or switch to picking by hand. Ends this turn.",
            params: |_| {
                json!({
                    "ids": {"type":"array","items":{"type":"integer","minimum":1}},
                    "reason": text()
                })
            },
        },
        // === 实验室 GUI Agent（默认关闭，仅显式开启时注入）===
        ToolSpec {
            name: "ui_observe",
            availability: AndroidGuiLab,
            effect: Interact,
            approval: ByAccessMode,
            description: "Observe the current Android foreground screen via compact numbered accessibility tree (and optional compressed screenshot). Blocked automatically on banking/payment/password/CAPTCHA screens.",
            params: |_| json!({"include_screenshot": {"type":"boolean"}}),
        },
        ToolSpec {
            name: "ui_act",
            availability: AndroidGuiLab,
            effect: Mutating,
            approval: EveryTime,
            description: "Perform one UI action on Android via AccessibilityService after user confirmation: tap/long_press/input_text by node_id or (x,y), swipe direction (up/down/left/right), back, home, or wait. Pass -1 for unused coordinates/node_id.",
            params: |_| {
                json!({
                    "action": {"type":"string","enum":["tap","long_press","input_text","swipe","back","home","wait"]},
                    "node_id": int(-1, 500),
                    "x": int(-1, 4000),
                    "y": int(-1, 4000),
                    "text": text(),
                    "direction": {"type":"string","enum":["","up","down","left","right"]}
                })
            },
        },
        ToolSpec {
            name: "shizuku_exec",
            availability: AndroidGuiLab,
            effect: External,
            approval: EveryTime,
            description: "Execute a strictly whitelisted read-only or am-start Android command via Shizuku after user confirmation.",
            params: |_| json!({"command": text()}),
        },
    ]
}
