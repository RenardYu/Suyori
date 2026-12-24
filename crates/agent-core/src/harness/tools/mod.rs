pub mod schema;
pub mod truncator;
pub mod validate;

/// 工具风险等级，供 Harness 策略与诊断日志分类使用。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ToolRisk {
    ReadOnly,
    CreateOrMove,
    Destructive,
    SystemAction,
}

pub fn risk_of(name: &str) -> ToolRisk {
    match name {
        "list_files" | "search_files" | "read_text_file" | "search_photos" | "count_images"
        | "device_status" => ToolRisk::ReadOnly,
        "create_text_file" | "make_folder" | "move_file" => ToolRisk::CreateOrMove,
        "overwrite_text_file" | "edit_text_file" | "delete_file" => ToolRisk::Destructive,
        _ => ToolRisk::SystemAction,
    }
}
