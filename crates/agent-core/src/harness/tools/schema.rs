use crate::protocol::provider::Platform;
use serde_json::{json, Value};

/// 按平台、协议及可选高级实验模式生成工具定义列表。
/// OpenAI strict 模式要求 required 包含全部属性；非严格模型（DeepSeek）省略可选字段时由 validate.rs 补齐默认值。
pub fn definitions(
    api: &str,
    platform: Platform,
    strict: bool,
    gui_agent_enabled: bool,
) -> Vec<Value> {
    let android = matches!(platform, Platform::Android);
    let responses = api == "responses";
    let scopes = if android {
        json!({"type":"string","enum":["workspace","device"]})
    } else {
        json!({"type":"string","enum":["workspace"]})
    };
    let file_types =
        json!({"type":"string","enum":["any","folder","audio","image","video","document"]});
    let text = json!({"type":"string"});

    let mut tools = Vec::new();
    let mut add = |name: &str, description: &str, properties: Value| {
        let keys = properties.as_object().unwrap().keys().collect::<Vec<_>>();
        let mut tool = json!({
            "name": name,
            "description": description,
            "parameters": {
                "type": "object",
                "properties": properties,
                "required": keys,
                "additionalProperties": false
            }
        });
        if strict {
            tool["strict"] = json!(true);
        }
        if responses {
            tool["type"] = json!("function");
        } else {
            tool = json!({"type": "function", "function": tool});
        }
        tools.push(tool);
    };

    // === Harness 核心与规划 ===
    add(
        "ask_user",
        "Ask one necessary clarifying question only when missing user intent blocks progress. Never include a custom/other option.",
        json!({
            "question": text,
            "options": {"type":"array","items":{"type":"string"}}
        }),
    );

    add(
        "update_plan",
        "Maintain a concise live checklist (1-12 steps) for multi-step work so the user sees progress. Always pass the full ordered list.",
        json!({
            "steps": {
                "type": "array",
                "items": {
                    "type": "object",
                    "properties": {
                        "title": text,
                        "status": {"type":"string","enum":["pending","in_progress","done","skipped"]}
                    },
                    "required": ["title", "status"],
                    "additionalProperties": false
                }
            }
        }),
    );

    // === P0 文件、全文检索、富文档、去重、批处理与打开 ===
    add(
        "search_files",
        "Recursively search files and folders under path with multi-keyword matching, Chinese/English folder aliases, type filter, modified_within_days, sorting and pagination.",
        json!({
            "scope": scopes,
            "path": text,
            "query": text,
            "type": file_types,
            "modified_within_days": {"type":"integer","minimum":0,"maximum":3650},
            "sort": {"type":"string","enum":["relevance","modified","size","name"]},
            "offset": {"type":"integer","minimum":0,"maximum":100000},
            "limit": {"type":"integer","minimum":1,"maximum":100}
        }),
    );

    add(
        "list_files",
        "List direct visible children of folder at path (\"\" for scope root) with exact folder statistics (total, files, folders, total_size), filtering, sorting and pagination.",
        json!({
            "scope": scopes,
            "path": text,
            "type": file_types,
            "sort": {"type":"string","enum":["name","modified","size"]},
            "order": {"type":"string","enum":["asc","desc"]},
            "offset": {"type":"integer","minimum":0,"maximum":100000},
            "limit": {"type":"integer","minimum":1,"maximum":200}
        }),
    );

    add(
        "grep_files",
        "Full-text content search across readable text/code/markdown/log files under path. Returns matching file paths, 1-based line numbers, and snippets.",
        json!({
            "scope": scopes,
            "path": text,
            "pattern": text,
            "regex": {"type":"boolean"},
            "case_sensitive": {"type":"boolean"},
            "file_glob": text,
            "max_matches": {"type":"integer","minimum":1,"maximum":100}
        }),
    );

    add(
        "read_text_file",
        "Read a UTF-8 text file with line window (start_line >= 1, max_lines 1..500; default 1 and 200).",
        json!({
            "scope": scopes,
            "path": text,
            "start_line": {"type":"integer","minimum":1,"maximum":1000000},
            "max_lines": {"type":"integer","minimum":1,"maximum":500}
        }),
    );

    add(
        "read_document",
        "Extract text from rich documents (PDF, DOCX, XLSX, EPUB, CSV/TSV) or run on-device OCR on images.",
        json!({
            "scope": scopes,
            "path": text,
            "page": {"type":"integer","minimum":1,"maximum":1000},
            "max_chars": {"type":"integer","minimum":200,"maximum":32000},
            "ocr": {"type":"boolean"}
        }),
    );

    add(
        "media_metadata",
        "Inspect metadata of a local file: image dimensions/EXIF, audio/video duration/artist/album/bitrate, or PDF page count.",
        json!({"scope": scopes, "path": text}),
    );

    add(
        "find_duplicates",
        "Find exact duplicate files under path by size and content hash. Returns duplicate groups and reclaimable bytes.",
        json!({
            "scope": scopes,
            "path": text,
            "type": file_types,
            "min_size_bytes": {"type":"integer","minimum":1,"maximum":1073741824},
            "limit": {"type":"integer","minimum":1,"maximum":50}
        }),
    );

    add(
        "storage_breakdown",
        "Analyze storage usage under path: total files/bytes, breakdown by category, largest folders and top N largest files.",
        json!({
            "scope": scopes,
            "path": text,
            "top_n": {"type":"integer","minimum":1,"maximum":30}
        }),
    );

    add(
        "create_text_file",
        "Create a new UTF-8 text file (up to 64 KiB). Parent folder must exist. Never replaces an existing file.",
        json!({"scope":scopes,"path":text,"content":text}),
    );

    add(
        "edit_text_file",
        "Make a targeted replacement inside an existing UTF-8 text file by replacing one unique occurrence of old_text with new_text.",
        json!({"scope":scopes,"path":text,"old_text":text,"new_text":text}),
    );

    add(
        "overwrite_text_file",
        "Replace an existing UTF-8 text file (up to 64 KiB) with full new text. User confirms diff on device.",
        json!({"scope":scopes,"path":text,"content":text}),
    );

    add(
        "make_folder",
        "Create one new folder. Parent folder must exist.",
        json!({"scope":scopes,"path":text}),
    );

    add(
        "move_file",
        "Move or rename one file or folder in the same scope. Never replaces an existing item.",
        json!({"scope":scopes,"path":text,"to":text}),
    );

    add(
        "delete_file",
        "Delete one file or one empty folder after confirmation on device.",
        json!({"scope":scopes,"path":text}),
    );

    add(
        "batch_file_ops",
        "Propose 1-50 grouped file operations (make_folder, move_file, create_text_file, delete_file) under one review card with undo support.",
        json!({
            "scope": scopes,
            "operations": {
                "type": "array",
                "items": {
                    "type": "object",
                    "properties": {
                        "op": {"type":"string","enum":["make_folder","move_file","create_text_file","delete_file"]},
                        "path": text,
                        "to": text,
                        "content": text
                    },
                    "required": ["op", "path", "to", "content"],
                    "additionalProperties": false
                }
            }
        }),
    );

    add(
        "open_file",
        "Ask the user to open, preview, or play a local file using the phone's system app or QuickLook.",
        json!({"scope":scopes,"path":text}),
    );

    // === P1 记忆、联网与 OS Layer 1 原生工具 ===
    add(
        "save_memory",
        "Save a concise, stable user preference or phone habit (e.g. music directory path or summary style) across sessions.",
        json!({
            "key": text,
            "content": text,
            "kind": {"type":"string","enum":["auto_memory","user_rule"]}
        }),
    );

    add(
        "forget_memory",
        "Delete a previously saved memory entry by key.",
        json!({"key": text}),
    );

    add(
        "web_search",
        "Search the public web and return titles, URLs and snippets.",
        json!({
            "query": text,
            "limit": {"type":"integer","minimum":1,"maximum":10}
        }),
    );

    add(
        "web_fetch",
        "Fetch a public HTTPS webpage and extract clean readable text (up to max_chars).",
        json!({
            "url": text,
            "max_chars": {"type":"integer","minimum":500,"maximum":24000}
        }),
    );

    add(
        "clipboard_read",
        "Read current plain text from the phone clipboard after permission.",
        json!({}),
    );

    add(
        "clipboard_write",
        "Copy plain text to the phone clipboard after user confirmation.",
        json!({"text": text}),
    );

    add(
        "share_content",
        "Open the phone's system share sheet to share text to another app (e.g. WeChat, Notes, Mail).",
        json!({"title": text, "text": text}),
    );

    add(
        "calendar_query",
        "Query phone calendar events for a date window (days 1-60 starting offset_days from today, negative for past).",
        json!({
            "days": {"type":"integer","minimum":1,"maximum":60},
            "offset_days": {"type":"integer","minimum":-30,"maximum":365}
        }),
    );

    add(
        "calendar_create",
        "Create a new calendar event after user confirmation. Use ISO-8601 local timestamps like 2026-12-25T09:30.",
        json!({
            "title": text,
            "start_iso": text,
            "end_iso": text,
            "location": text,
            "notes": text
        }),
    );

    add(
        "set_alarm_timer",
        "Set an alarm (hour 0-23, minute 0-59), countdown timer (seconds > 0), or reminder after user confirmation.",
        json!({
            "kind": {"type":"string","enum":["alarm","timer","reminder"]},
            "title": text,
            "seconds": {"type":"integer","minimum":0,"maximum":86400},
            "hour": {"type":"integer","minimum":-1,"maximum":23},
            "minute": {"type":"integer","minimum":-1,"maximum":59}
        }),
    );

    add(
        "contacts_search",
        "Search phone contacts by name or phone number (read-only metadata).",
        json!({
            "query": text,
            "limit": {"type":"integer","minimum":1,"maximum":20}
        }),
    );

    add(
        "draft_message",
        "Open the system SMS, Email, or Phone dialer draft screen prefilled with recipient/body. Never sends automatically.",
        json!({
            "channel": {"type":"string","enum":["sms","email","tel"]},
            "recipient": text,
            "subject": text,
            "body": text
        }),
    );

    add(
        "query_media",
        "Query device media library (images, videos, audio) by time window, album keyword, minimum size and sort order.",
        json!({
            "kind": {"type":"string","enum":["image","video","audio"]},
            "days": {"type":"integer","minimum":0,"maximum":3650},
            "album": text,
            "min_size_bytes": {"type":"integer","minimum":0,"maximum":1073741824},
            "sort": {"type":"string","enum":["date","size"]},
            "limit": {"type":"integer","minimum":1,"maximum":100}
        }),
    );

    add(
        "search_photos",
        "Show phone photos locally for review or batch deletion. days is 1-31 local days ending offset days ago (0-3650). Ends this turn.",
        json!({
            "days": {"type":"integer","minimum":1,"maximum":31},
            "offset": {"type":"integer","minimum":0,"maximum":3650}
        }),
    );

    // === P2 零权限计算沙箱、Skills、Remote MCP 与跨应用深链 ===
    add(
        "run_data_query",
        "Run a zero-permission in-memory read-only SQLite SELECT/WITH query over a JSON array of objects (passed as rows_json, table name is `data`). Use for exact sums, grouping, deduplication, and sorting.",
        json!({
            "rows_json": text,
            "sql": text
        }),
    );

    add(
        "load_skill",
        "Load detailed instructions for an installed or built-in skill by name from the Available Skills list.",
        json!({"name": text}),
    );

    add(
        "mcp_call",
        "Call a tool on a user-connected Remote MCP server by server name, tool name and JSON arguments string. Requires confirmation.",
        json!({
            "server": text,
            "tool": text,
            "arguments_json": text
        }),
    );

    add(
        "open_url",
        "Ask the user to open a public HTTPS link in the phone's browser or associated app.",
        json!({"url": text}),
    );

    if android {
        add(
            "count_images",
            "Count images added in the last 1-31 local calendar days including today. Returns daily aggregate counts only.",
            json!({"days":{"type":"integer","minimum":1,"maximum":31}}),
        );
        add(
            "device_status",
            "Read battery percentage or available internal storage.",
            json!({"metric":{"type":"string","enum":["battery","storage"]}}),
        );
        add(
            "open_settings",
            "Ask to open a system settings page. Cannot change settings.",
            json!({"page":{"type":"string","enum":["wifi","bluetooth","storage","app"]}}),
        );
        add(
            "media_control",
            "Send a standard media playback key event (play_pause, next, previous, stop) on Android.",
            json!({"action":{"type":"string","enum":["play_pause","next","previous","stop"]}}),
        );
        add(
            "list_apps",
            "List installed launchable apps on Android filtered by optional query keyword.",
            json!({
                "query": text,
                "limit": {"type":"integer","minimum":1,"maximum":100}
            }),
        );
        add(
            "open_app",
            "Launch an installed Android app by exact package_name (obtained from list_apps) after confirmation.",
            json!({"package_name": text}),
        );
        add(
            "read_notifications",
            "Read recent non-sensitive cached notifications (requires user opt-in Notification Listener permission). Sensitive OTP/payment notifications are redacted.",
            json!({
                "query": text,
                "limit": {"type":"integer","minimum":1,"maximum":50}
            }),
        );

        // === P3 Android 可选高级混合 GUI Agent（默认关闭，仅实验室显式开启时注入）===
        if gui_agent_enabled {
            add(
                "ui_observe",
                "Observe the current Android foreground screen via compact numbered accessibility tree (and optional compressed screenshot). Blocked automatically on banking/payment/password/CAPTCHA screens.",
                json!({"include_screenshot": {"type":"boolean"}}),
            );
            add(
                "ui_act",
                "Perform one UI action on Android via AccessibilityService after user confirmation: tap/long_press/input_text by node_id or (x,y), swipe direction (up/down/left/right), back, home, or wait. Pass -1 for unused coordinates/node_id.",
                json!({
                    "action": {"type":"string","enum":["tap","long_press","input_text","swipe","back","home","wait"]},
                    "node_id": {"type":"integer","minimum":-1,"maximum":500},
                    "x": {"type":"integer","minimum":-1,"maximum":4000},
                    "y": {"type":"integer","minimum":-1,"maximum":4000},
                    "text": text,
                    "direction": {"type":"string","enum":["","up","down","left","right"]}
                }),
            );
            add(
                "shizuku_exec",
                "Execute a strictly whitelisted read-only or am-start Android command via Shizuku after user confirmation.",
                json!({"command": text}),
            );
        }
    } else {
        // iOS Layer 2 快捷指令桥
        add(
            "run_shortcut",
            "Trigger a user-installed Apple Shortcut by exact name with optional text input after user confirmation.",
            json!({
                "name": text,
                "input": text
            }),
        );
    }

    tools
}
