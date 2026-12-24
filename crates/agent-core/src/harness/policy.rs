/// 工具并发与副作用策略（供 Harness 并行调度、Plan Mode 拦截和会话级权限记忆共用）。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ToolConcurrency {
    /// 纯只读或纯状态更新，同轮可并发执行。
    ReadOnlyParallel,
    /// 写操作、系统弹窗或外部副作用，必须串行执行。
    ExclusiveSerial,
}

pub fn concurrency(name: &str) -> ToolConcurrency {
    match name {
        "list_files" | "search_files" | "grep_files" | "read_text_file" | "read_document"
        | "media_metadata" | "find_duplicates" | "storage_breakdown" | "count_images"
        | "device_status" | "update_plan" | "web_search" | "web_fetch" | "calendar_query"
        | "contacts_search" | "query_media" | "clipboard_read" | "save_memory"
        | "forget_memory" | "run_data_query" | "load_skill" | "list_apps"
        | "read_notifications" => ToolConcurrency::ReadOnlyParallel,
        _ => ToolConcurrency::ExclusiveSerial,
    }
}

/// 在只读 Plan Mode 下禁止自动或手动执行的写/副作用工具。
pub fn blocked_in_plan_mode(name: &str) -> bool {
    matches!(
        name,
        "create_text_file"
            | "edit_text_file"
            | "overwrite_text_file"
            | "make_folder"
            | "move_file"
            | "delete_file"
            | "batch_file_ops"
            | "open_file"
            | "open_settings"
            | "search_photos"
            | "clipboard_write"
            | "share_content"
            | "calendar_create"
            | "set_alarm_timer"
            | "draft_message"
            | "media_control"
            | "open_app"
            | "open_url"
            | "run_shortcut"
            | "mcp_call"
            | "ui_act"
            | "shizuku_exec"
    )
}

/// 是否属于高危动作（禁止通过“本会话允许”静默跳过，必须每次确认）。
pub fn always_requires_confirm(name: &str) -> bool {
    matches!(
        name,
        "delete_file"
            | "overwrite_text_file"
            | "edit_text_file"
            | "batch_file_ops"
            | "open_file"
            | "clipboard_write"
            | "share_content"
            | "calendar_create"
            | "draft_message"
            | "run_shortcut"
            | "mcp_call"
            | "ui_act"
            | "shizuku_exec"
    )
}
