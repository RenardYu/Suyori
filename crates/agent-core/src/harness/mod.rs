pub mod context;
pub mod guard;
pub mod gui_guard;
pub mod mcp;
pub mod policy;
pub mod prompt;
pub mod sandbox;
pub mod session;
pub mod skills;
pub mod telemetry;
pub mod tools;

use crate::harness::tools::validate::valid_name;
use crate::protocol::provider::Platform;
use rusqlite::{params, Transaction};
use serde::Deserialize;
use serde_json::{json, Value};

pub use guard::AGENT_STEPS;
pub use session::inspect;

pub struct AgentOptions<'a> {
    pub platform: Platform,
    pub today: Option<&'a str>,
    pub topic_shifted: bool,
    pub plan_mode: bool,
    pub gui_agent_enabled: bool,
    pub extra_prompt_tail: String,
    /// 当前用户请求，用于尾段焦点回显。
    pub current_goal: Option<&'a str>,
}

/// 将普通请求升级为 Harness 管理的本机 Agent 请求（含分层提示词与平台工具表）。
pub fn enable_agent(body: &mut Value, api: &str, opts: AgentOptions<'_>) {
    let instructions = prompt::build_instructions(
        opts.platform,
        opts.today,
        opts.topic_shifted,
        opts.plan_mode,
        opts.gui_agent_enabled,
        &opts.extra_prompt_tail,
        opts.current_goal,
    );
    let responses = api == "responses";
    body["tool_choice"] = json!("auto");
    body["stream"] = json!(true);
    if responses {
        body["instructions"] = json!(&instructions);
        body["include"] = json!(["reasoning.encrypted_content"]);
        if let Some(goal) = body["input"].as_str() {
            body["input"] = json!([{"role": "user", "content": goal}]);
        }
    } else {
        body["messages"][0]["content"] = json!(instructions);
    }
    let strict = responses || body["tools"][0]["function"]["strict"] == true;
    body["tools"] = json!(tools::schema::definitions(
        api,
        opts.platform,
        strict,
        opts.gui_agent_enabled
    ));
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

// 文件变更由宿主核验后直接结束本轮，拒绝也不能让模型重试（保留供旧版宿主兼容）。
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
    tx.execute(
        "UPDATE tasks SET status='saved', artifact=?, preview=NULL WHERE id=? AND status='planning' AND agent=1",
        params![text, id],
    )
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
    tx.execute(
        "UPDATE tasks SET status='saved', artifact=?, preview=NULL WHERE id=? AND status='planning' AND agent=1",
        params![text, id],
    )
}
