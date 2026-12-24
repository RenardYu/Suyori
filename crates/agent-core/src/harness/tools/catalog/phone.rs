//! 双端共有的手机系统能力：剪贴板、分享、日历、闹钟、联系人、草稿、媒体库、相册与网页。

use super::{int, text, ToolSpec};
use crate::harness::tools::registry::{Approval::*, Availability::*, Effect::*};
use serde_json::json;

pub(super) fn specs() -> Vec<ToolSpec> {
    vec![
        ToolSpec {
            name: "clipboard_read",
            availability: All,
            effect: Read,
            approval: ByAccessMode,
            description: "Read current plain text from the phone clipboard after permission.",
            params: |_| json!({}),
        },
        ToolSpec {
            name: "clipboard_write",
            availability: All,
            effect: Mutating,
            approval: EveryTime,
            description: "Copy plain text to the phone clipboard after user confirmation.",
            params: |_| json!({"text": text()}),
        },
        ToolSpec {
            name: "share_content",
            availability: All,
            effect: External,
            approval: EveryTime,
            description: "Open the phone's system share sheet to share text to another app (e.g. WeChat, Notes, Mail).",
            params: |_| json!({"title": text(), "text": text()}),
        },
        ToolSpec {
            name: "calendar_query",
            availability: All,
            effect: Read,
            approval: ByAccessMode,
            description: "Query phone calendar events for a date window (days 1-60 starting offset_days from today, negative for past).",
            params: |_| json!({"days": int(1, 60), "offset_days": int(-30, 365)}),
        },
        ToolSpec {
            name: "calendar_create",
            availability: All,
            effect: Mutating,
            approval: EveryTime,
            description: "Create a new calendar event after user confirmation. Use ISO-8601 local timestamps like 2026-12-25T09:30.",
            params: |_| {
                json!({
                    "title": text(),
                    "start_iso": text(),
                    "end_iso": text(),
                    "location": text(),
                    "notes": text()
                })
            },
        },
        ToolSpec {
            name: "set_alarm_timer",
            availability: All,
            effect: Mutating,
            approval: ByAccessMode,
            description: "Set an alarm (hour 0-23, minute 0-59), countdown timer (seconds > 0), or reminder after user confirmation.",
            params: |_| {
                json!({
                    "kind": {"type":"string","enum":["alarm","timer","reminder"]},
                    "title": text(),
                    "seconds": int(0, 86400),
                    "hour": int(-1, 23),
                    "minute": int(-1, 59)
                })
            },
        },
        ToolSpec {
            name: "contacts_search",
            availability: All,
            effect: Read,
            approval: ByAccessMode,
            description: "Search phone contacts by name or phone number (read-only metadata).",
            params: |_| json!({"query": text(), "limit": int(1, 20)}),
        },
        ToolSpec {
            name: "draft_message",
            availability: All,
            effect: External,
            approval: EveryTime,
            description: "Open the system SMS, Email, or Phone dialer draft screen prefilled with recipient/body. Never sends automatically.",
            params: |_| {
                json!({
                    "channel": {"type":"string","enum":["sms","email","tel"]},
                    "recipient": text(),
                    "subject": text(),
                    "body": text()
                })
            },
        },
        ToolSpec {
            name: "query_media",
            availability: All,
            effect: Read,
            approval: ByAccessMode,
            description: "Query device media library (images, videos, audio) by time window, album keyword (e.g. Screenshots, Camera, WeiXin), minimum size and sort order. On Android each item has an id usable with trash_media.",
            params: |_| {
                json!({
                    "kind": {"type":"string","enum":["image","video","audio"]},
                    "days": int(0, 3650),
                    "album": text(),
                    "min_size_bytes": int(0, 1_073_741_824),
                    "sort": {"type":"string","enum":["date","size"]},
                    "limit": int(1, 100)
                })
            },
        },
        ToolSpec {
            name: "search_photos",
            availability: All,
            effect: Mutating,
            approval: ByAccessMode,
            description: "Show phone photos locally so the user can pick photos to delete by hand. days is 1-31 local days ending offset days ago (0-3650). Ends this turn.",
            params: |_| json!({"days": int(1, 31), "offset": int(0, 3650)}),
        },
        ToolSpec {
            name: "open_url",
            availability: All,
            effect: External,
            approval: ByAccessMode,
            description: "Ask the user to open a public HTTPS link in the phone's browser or associated app.",
            params: |_| json!({"url": text()}),
        },
    ]
}
