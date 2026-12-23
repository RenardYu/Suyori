use crate::provider::{reply, Question};
use rusqlite::{params, Transaction};
use serde::Deserialize;
use serde_json::{json, Value};

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct FileName {
    name: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct NewFile {
    name: String,
    content: String,
}

// 文件操作只接受选定目录下的一个可见名称，不能提供路径、URI 或隐藏扩展名。
fn valid_name(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 255
        && name.trim() == name
        && !name.starts_with('.')
        && !name.contains(['/', '\\', ':'])
        && !name.chars().any(|c| {
            c.is_control() || matches!(c, '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}')
        })
}

// 两端共用同一套调用解析。只产生提案，权限和实际操作留在宿主。
pub fn inspect(api: &str, response: &Value) -> Option<Value> {
    if !matches!(api, "chat" | "responses") || !response["error"].is_null() {
        return None;
    }
    if reply(api, response).is_some() {
        return Some(json!({"done":true}));
    }
    if Question::parse(api, response).is_some() {
        return Some(json!({"done":true,"question":true}));
    }
    let (call, id, items) = if api == "responses" {
        if response["status"] != "completed" || !response["incomplete_details"].is_null() {
            return None;
        }
        let output = &response["output"];
        for item in output.as_array()? {
            if item["type"] == "message" {
                reply(api, &json!({"status":"completed","output":[item]}))?;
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
        let [call] = msg["tool_calls"].as_array()?.as_slice() else {
            return None;
        };
        if call["type"] != "function" {
            return None;
        }
        (
            &call["function"],
            call["id"].as_str()?,
            json!([{"role":"assistant","tool_calls":[call]}]),
        )
    };
    if id.trim().is_empty() || id.len() > 256 || id.chars().any(char::is_control) {
        return None;
    }
    let name = call["name"].as_str()?;
    let raw = call["arguments"].as_str()?;
    let args = match name {
        "list_files" if serde_json::from_str::<Value>(raw).ok()? == json!({}) => json!({}),
        "read_text_file" => {
            let file: FileName = serde_json::from_str(raw).ok()?;
            if !valid_name(&file.name) {
                return None;
            }
            json!({"name":file.name})
        }
        "create_text_file" => {
            let file: NewFile = serde_json::from_str(raw).ok()?;
            if !valid_name(&file.name)
                || !file.name.to_ascii_lowercase().ends_with(".txt")
                || file.content.len() > 32768
                || file.content.contains('\0')
            {
                return None;
            }
            json!({"name":file.name,"content":file.content})
        }
        "count_images" | "open_settings" | "device_status" if raw.len() <= 256 => {
            serde_json::from_str(raw).ok()?
        }
        _ => return None,
    };
    Some(json!({"done":false,"name":name,"args":args,"callId":id,"items":items}))
}

#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum FileStatus {
    Created,
    Exists,
    Denied,
    Unverified,
}

// 写入后由宿主回读，结果直接结束本轮，避免再次推理导致重复写入。
pub fn finish_file(
    tx: &Transaction<'_>,
    id: i64,
    name: &str,
    status: FileStatus,
) -> rusqlite::Result<usize> {
    if !valid_name(name) {
        return Ok(0);
    }
    let text = match status {
        FileStatus::Created => format!("已在所选文件夹新建「{name}」，并核对了文件内容。"),
        FileStatus::Exists => format!("「{name}」已存在，未覆盖。"),
        FileStatus::Denied => "已取消新建文件。".into(),
        FileStatus::Unverified => format!("无法确认「{name}」是否写入完整，请先检查所选文件夹。"),
    };
    tx.execute("UPDATE tasks SET status='saved', artifact=?, preview=NULL WHERE id=? AND status='planning' AND agent=1",params![text,id])
}
