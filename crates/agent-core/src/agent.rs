use crate::provider::{reply, Question};
use rusqlite::{params, Transaction};
use serde::Deserialize;
use serde_json::{json, Value};

// 范围只决定根目录。workspace 是当前对话的工作区，device 是 Android 共享存储。
#[derive(Deserialize, Clone, Copy)]
#[serde(rename_all = "lowercase")]
enum Scope {
    Workspace,
    Device,
}

impl Scope {
    fn id(self) -> &'static str {
        match self {
            Self::Workspace => "workspace",
            Self::Device => "device",
        }
    }
}

#[derive(Deserialize, Clone, Copy, Default)]
#[serde(rename_all = "lowercase")]
enum FileType {
    #[default]
    Any,
    Folder,
    Audio,
    Image,
    Video,
    Document,
}

impl FileType {
    fn id(self) -> &'static str {
        match self {
            Self::Any => "any",
            Self::Folder => "folder",
            Self::Audio => "audio",
            Self::Image => "image",
            Self::Video => "video",
            Self::Document => "document",
        }
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Target {
    scope: Scope,
    #[serde(default)]
    path: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct TextFile {
    scope: Scope,
    path: String,
    content: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Moving {
    scope: Scope,
    path: String,
    to: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct FileSearch {
    scope: Scope,
    #[serde(default)]
    path: String,
    #[serde(default)]
    query: String,
    #[serde(rename = "type", default)]
    kind: FileType,
}

// 文本工具的单次读写上限。宿主按同一数值校验。
pub const TEXT_LIMIT: usize = 65536;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct PhotoSearch {
    days: u8,
    offset: u16,
}

// 路径中的每一段都必须是单个可见名称。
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

// 相对路径按 / 分段，每段都必须是可见名称。空串只在允许时表示范围根目录。
fn valid_path(path: &str, root: bool) -> bool {
    if path.is_empty() {
        return root;
    }
    path.len() <= 1024 && path.split('/').count() <= 32 && path.split('/').all(valid_name)
}

// 搜索词是名称片段，允许以扩展名开头，但不能包含路径或控制字符。
fn valid_query(query: &str) -> bool {
    query.is_empty()
        || (query.len() <= 255
            && !query.starts_with("..")
            && valid_name(query.strip_prefix('.').unwrap_or(query)))
}

fn valid_text(content: &str) -> bool {
    content.len() <= TEXT_LIMIT && !content.contains('\0')
}

// 两端共用同一套调用解析。只产生提案，权限和实际操作留在宿主。
pub fn inspect(api: &str, response: &Value) -> Option<Value> {
    if !matches!(api, "chat" | "responses") || !response["error"].is_null() {
        return None;
    }
    if reply(api, response).is_some() {
        return Some(json!({"done":true}));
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
        // DeepSeek 等非严格模式模型可能同时发出多个 tool_calls，这里只取第一条，其余丢弃不执行。
        let call = msg["tool_calls"].as_array()?.first()?;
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
    if Question::parse(api, response).is_some() {
        return Some(json!({"done":true,"question":true,"callId":id}));
    }
    let name = call["name"].as_str()?;
    let raw = call["arguments"].as_str()?;
    let args = match name {
        "search_photos" => {
            let range: PhotoSearch = serde_json::from_str(raw).ok()?;
            if !(1..=31).contains(&range.days) || range.offset > 3650 {
                return None;
            }
            json!({"days":range.days,"offset":range.offset})
        }
        "search_files" => {
            let mut search: FileSearch = serde_json::from_str(raw).ok()?;
            if matches!(search.path.as_str(), "." | "./") {
                search.path.clear();
            }
            if !valid_path(&search.path, true) || !valid_query(&search.query) {
                return None;
            }
            json!({"scope":search.scope.id(),"path":search.path,"query":search.query,"type":search.kind.id()})
        }
        "list_files" => {
            let mut target: Target = serde_json::from_str(raw).ok()?;
            if matches!(target.path.as_str(), "." | "./") {
                target.path.clear();
            }
            if !valid_path(&target.path, true) {
                return None;
            }
            json!({"scope":target.scope.id(),"path":target.path})
        }
        "read_text_file" | "delete_file" | "make_folder" => {
            let target: Target = serde_json::from_str(raw).ok()?;
            if !valid_path(&target.path, false) {
                return None;
            }
            json!({"scope":target.scope.id(),"path":target.path})
        }
        "move_file" => {
            let item: Moving = serde_json::from_str(raw).ok()?;
            // 不能原地移动，也不能把文件夹移进自身。
            if !valid_path(&item.path, false)
                || !valid_path(&item.to, false)
                || item.path == item.to
                || item.to.starts_with(&format!("{}/", item.path))
            {
                return None;
            }
            json!({"scope":item.scope.id(),"path":item.path,"to":item.to})
        }
        "create_text_file" | "overwrite_text_file" => {
            let file: TextFile = serde_json::from_str(raw).ok()?;
            if !valid_path(&file.path, false) || !valid_text(&file.content) {
                return None;
            }
            json!({"scope":file.scope.id(),"path":file.path,"content":file.content})
        }
        "count_images" | "open_settings" | "device_status" if raw.len() <= 256 => {
            let args: Value = serde_json::from_str(raw).ok()?;
            if args.as_object()?.len() != 1 {
                return None;
            }
            match name {
                "count_images" if (1..=31).contains(&args["days"].as_u64()?) => args,
                "device_status" if matches!(args["metric"].as_str()?, "battery" | "storage") => {
                    args
                }
                "open_settings"
                    if matches!(
                        args["page"].as_str()?,
                        "wifi" | "bluetooth" | "storage" | "app"
                    ) =>
                {
                    args
                }
                _ => return None,
            }
        }
        _ => return None,
    };
    Some(json!({"done":false,"name":name,"args":args,"callId":id,"items":items}))
}

#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum FileStatus {
    Created,
    Deleted,
    Moved,
    Overwritten,
    Changed,
    Unsupported,
    Restored,
    Exists,
    Denied,
    Unverified,
}

// 文件变更由宿主核验后直接结束本轮，拒绝也不能让模型重试。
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
        FileStatus::Deleted => format!("已删除「{name}」。"),
        FileStatus::Moved => format!("已将「{name}」移到你选择的目标文件夹。"),
        FileStatus::Overwritten => format!("已覆盖「{name}」，并核对了文件内容。"),
        FileStatus::Exists => format!("目标文件夹中已存在「{name}」，未覆盖。"),
        FileStatus::Denied => format!("已取消对「{name}」的操作。"),
        FileStatus::Changed => format!("「{name}」已变化或找不到，未执行操作。请重新核对文件。"),
        FileStatus::Unsupported => format!("文件提供方不支持对「{name}」执行此操作，未更改文件。"),
        FileStatus::Restored => format!("覆盖「{name}」失败，已核对原内容仍在。"),
        FileStatus::Unverified => {
            format!("无法确认「{name}」的操作结果，请先检查文件夹，避免重复操作。")
        }
    };
    tx.execute("UPDATE tasks SET status='saved', artifact=?, preview=NULL WHERE id=? AND status='planning' AND agent=1",params![text,id])
}

#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SearchStatus {
    Denied,
    NoAccess,
    Unavailable,
    Viewed,
    Changed,
    Trashed,
    Deleted,
    Unverified,
}

// 仅记录本机核验过的汇总，图像、标识符和文件列表不进入对话。
pub fn finish_search(
    tx: &Transaction<'_>,
    id: i64,
    photos: bool,
    status: SearchStatus,
    count: usize,
    partial: bool,
) -> rusqlite::Result<usize> {
    use SearchStatus::*;
    if count > 100 {
        return Ok(0);
    }
    let scope = if photos { "相册" } else { "文件夹" };
    let unit = if photos { "张照片" } else { "个文件" };
    let text = match status {
        Viewed => {
            let more = if partial {
                "仅显示部分结果，请检查授权范围或缩小查找范围。"
            } else {
                ""
            };
            format!("在可访问的{scope}中找到 {count} {unit}。{more}未删除任何内容。")
        }
        Trashed if photos && count > 0 => format!("已将选中的 {count} 张照片移到系统回收站。"),
        Deleted if count > 0 && (photos || count == 1) => format!("已删除选中的 {count} {unit}。"),
        Denied if count == 0 => "已取消，未删除任何内容。".into(),
        NoAccess if count == 0 => format!("无法访问{scope}，请检查系统授权后再试。"),
        Unavailable if count == 0 => format!("无法读取{scope}，请检查授权和所选范围。"),
        Changed if count == 0 => "所选内容已变化或无法访问，未删除。请重新查找。".into(),
        Unverified if count == 0 => format!("无法确认删除结果，请先检查{scope}，避免重复操作。"),
        _ => return Ok(0),
    };
    tx.execute("UPDATE tasks SET status='saved', artifact=?, preview=NULL WHERE id=? AND status='planning' AND agent=1", params![text,id])
}
