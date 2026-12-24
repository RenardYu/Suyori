use crate::protocol::provider::Platform;
use serde_json::{json, Value};

/// 按平台与协议生成工具定义列表。
/// OpenAI strict 模式要求 required 包含全部属性；非严格模型（DeepSeek）省略可选字段时由 validate.rs 补齐默认值。
pub fn definitions(api: &str, platform: Platform, strict: bool) -> Vec<Value> {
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

    add(
        "ask_user",
        "Ask one necessary clarifying question only when missing user intent blocks progress. Never include a custom/other option.",
        json!({
            "question": text,
            "options": {"type":"array","items":{"type":"string"}}
        }),
    );

    add(
        "search_files",
        "Recursively search files and folders under path. Supports space-separated multi-keyword matching across file name and relative path (with common Chinese/English folder alias recall), type filter, modified_within_days (0=any, 1=today/24h, 7=last 7 days), sorting (relevance|modified|size|name), and pagination (offset, limit up to 100). Returns exact total_matches within scan budget, matches, has_more, next_offset, scanned and source.",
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
        "List direct visible children of folder at path (\"\" for scope root) with exact folder statistics (total, files, folders, total_size), filtering by type, sorting (name|modified|size, asc|desc), and pagination (offset, limit up to 200). Use this to count files accurately or browse large folders page by page.",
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
        "read_text_file",
        "Read a UTF-8 text file with optional line window (start_line >= 1, max_lines 1..500; pass 1 and 200 by default). Returns text, total_lines, start_line, end_line, has_more, size, and truncated (capped at 64 KiB per read).",
        json!({
            "scope": scopes,
            "path": text,
            "start_line": {"type":"integer","minimum":1,"maximum":1000000},
            "max_lines": {"type":"integer","minimum":1,"maximum":500}
        }),
    );

    add(
        "create_text_file",
        "Create a new UTF-8 text file (any extension, up to 64 KiB). The parent folder must exist. Never replaces an existing file.",
        json!({"scope":scopes,"path":text,"content":text}),
    );

    add(
        "edit_text_file",
        "Make a targeted replacement inside an existing UTF-8 text file (up to 64 KiB) by replacing one unique occurrence of old_text with new_text. Prefer this over overwrite_text_file for partial edits. Read the file first. User confirms the diff on device.",
        json!({"scope":scopes,"path":text,"old_text":text,"new_text":text}),
    );

    add(
        "overwrite_text_file",
        "Replace an existing UTF-8 text file (up to 64 KiB) with the full new text. Read it first. User reviews the change on device.",
        json!({"scope":scopes,"path":text,"content":text}),
    );

    add(
        "make_folder",
        "Create one new folder. The parent folder must exist.",
        json!({"scope":scopes,"path":text}),
    );

    add(
        "move_file",
        "Move or rename one file or folder to the new path to (including the final name) in the same scope. Destination parent must exist. Never replaces an existing item.",
        json!({"scope":scopes,"path":text,"to":text}),
    );

    add(
        "delete_file",
        "Delete one file or one empty folder after the user confirms on device. No bulk or recursive deletion.",
        json!({"scope":scopes,"path":text}),
    );

    add(
        "open_file",
        "Ask the user to open, preview, or play a local file using the phone's system viewer or player app. Does not send file contents to the model.",
        json!({"scope":scopes,"path":text}),
    );

    add(
        "search_photos",
        "Show phone photos locally for review or batch deletion. days is 1-31 local days ending offset days ago (0-3650). Today: days=1, offset=0. Yesterday: days=1, offset=1. User previews/selects photos on device. Ends this turn.",
        json!({
            "days": {"type":"integer","minimum":1,"maximum":31},
            "offset": {"type":"integer","minimum":0,"maximum":3650}
        }),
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
    }

    tools
}
