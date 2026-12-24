use serde::Deserialize;
use serde_json::{json, Value};

// 文本工具的单次读写上限。宿主按同一数值校验。
pub const TEXT_LIMIT: usize = 65536;
pub const PATCH_LIMIT: usize = 32768;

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

#[derive(Deserialize, Clone, Copy, Default)]
#[serde(rename_all = "lowercase")]
enum ListSort {
    #[default]
    Name,
    Modified,
    Size,
}

impl ListSort {
    fn id(self) -> &'static str {
        match self {
            Self::Name => "name",
            Self::Modified => "modified",
            Self::Size => "size",
        }
    }
}

#[derive(Deserialize, Clone, Copy, Default)]
#[serde(rename_all = "lowercase")]
enum SortOrder {
    #[default]
    Asc,
    Desc,
}

impl SortOrder {
    fn id(self) -> &'static str {
        match self {
            Self::Asc => "asc",
            Self::Desc => "desc",
        }
    }
}

#[derive(Deserialize, Clone, Copy, Default)]
#[serde(rename_all = "lowercase")]
enum SearchSort {
    #[default]
    Relevance,
    Modified,
    Size,
    Name,
}

impl SearchSort {
    fn id(self) -> &'static str {
        match self {
            Self::Relevance => "relevance",
            Self::Modified => "modified",
            Self::Size => "size",
            Self::Name => "name",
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

fn default_list_limit() -> u32 {
    100
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ListFilesArgs {
    scope: Scope,
    #[serde(default)]
    path: String,
    #[serde(rename = "type", default)]
    kind: FileType,
    #[serde(default)]
    sort: ListSort,
    #[serde(default)]
    order: SortOrder,
    #[serde(default)]
    offset: u32,
    #[serde(default = "default_list_limit")]
    limit: u32,
}

fn default_search_limit() -> u32 {
    50
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct SearchFilesArgs {
    scope: Scope,
    #[serde(default)]
    path: String,
    #[serde(default)]
    query: String,
    #[serde(rename = "type", default)]
    kind: FileType,
    #[serde(default)]
    modified_within_days: u16,
    #[serde(default)]
    sort: SearchSort,
    #[serde(default)]
    offset: u32,
    #[serde(default = "default_search_limit")]
    limit: u32,
}

fn default_start_line() -> u32 {
    1
}

fn default_max_lines() -> u32 {
    200
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ReadTextArgs {
    scope: Scope,
    path: String,
    #[serde(default = "default_start_line")]
    start_line: u32,
    #[serde(default = "default_max_lines")]
    max_lines: u32,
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
struct EditTextFile {
    scope: Scope,
    path: String,
    old_text: String,
    new_text: String,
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
struct PhotoSearch {
    days: u8,
    offset: u16,
}

// 路径中的每一段都必须是单个可见名称。
pub fn valid_name(name: &str) -> bool {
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
pub fn valid_path(path: &str, root: bool) -> bool {
    if path.is_empty() {
        return root;
    }
    path.len() <= 1024 && path.split('/').count() <= 32 && path.split('/').all(valid_name)
}

// 搜索词支持空格分隔的多关键词片段，允许单个前导点（如 .pdf），不能包含路径分隔符、.. 或控制字符。
pub fn valid_query(query: &str) -> bool {
    if query
        .chars()
        .any(|c| c.is_control() || matches!(c, '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}'))
    {
        return false;
    }
    let trimmed = query.trim();
    if trimmed.is_empty() {
        return true;
    }
    if trimmed.len() > 255 {
        return false;
    }
    trimmed.split_whitespace().all(|token| {
        !token.starts_with("..")
            && !token.contains(['/', '\\', ':'])
            && valid_name(token.strip_prefix('.').unwrap_or(token))
    })
}

pub fn valid_text(content: &str) -> bool {
    content.len() <= TEXT_LIMIT && !content.contains('\0')
}

fn normalize_root(path: &mut String) {
    if matches!(path.as_str(), "." | "./") {
        path.clear();
    }
}

/// 校验并规范化单个工具调用参数。不合法时返回 None，宿主不执行。
pub fn validate_tool_args(name: &str, raw: &str) -> Option<Value> {
    match name {
        "search_photos" => {
            let range: PhotoSearch = serde_json::from_str(raw).ok()?;
            if !(1..=31).contains(&range.days) || range.offset > 3650 {
                return None;
            }
            Some(json!({"days": range.days, "offset": range.offset}))
        }
        "search_files" => {
            let mut search: SearchFilesArgs = serde_json::from_str(raw).ok()?;
            normalize_root(&mut search.path);
            if !valid_path(&search.path, true)
                || !valid_query(&search.query)
                || search.modified_within_days > 3650
                || search.offset > 100_000
                || !(1..=100).contains(&search.limit)
            {
                return None;
            }
            let query = search.query.trim().to_owned();
            Some(json!({
                "scope": search.scope.id(),
                "path": search.path,
                "query": query,
                "type": search.kind.id(),
                "modified_within_days": search.modified_within_days,
                "sort": search.sort.id(),
                "offset": search.offset,
                "limit": search.limit,
            }))
        }
        "list_files" => {
            let mut list: ListFilesArgs = serde_json::from_str(raw).ok()?;
            normalize_root(&mut list.path);
            if !valid_path(&list.path, true)
                || list.offset > 100_000
                || !(1..=200).contains(&list.limit)
            {
                return None;
            }
            Some(json!({
                "scope": list.scope.id(),
                "path": list.path,
                "type": list.kind.id(),
                "sort": list.sort.id(),
                "order": list.order.id(),
                "offset": list.offset,
                "limit": list.limit,
            }))
        }
        "read_text_file" => {
            let read: ReadTextArgs = serde_json::from_str(raw).ok()?;
            if !valid_path(&read.path, false)
                || !(1..=1_000_000).contains(&read.start_line)
                || !(1..=500).contains(&read.max_lines)
            {
                return None;
            }
            Some(json!({
                "scope": read.scope.id(),
                "path": read.path,
                "start_line": read.start_line,
                "max_lines": read.max_lines,
            }))
        }
        "delete_file" | "make_folder" | "open_file" => {
            let target: Target = serde_json::from_str(raw).ok()?;
            if !valid_path(&target.path, false) {
                return None;
            }
            Some(json!({"scope": target.scope.id(), "path": target.path}))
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
            Some(json!({"scope": item.scope.id(), "path": item.path, "to": item.to}))
        }
        "create_text_file" | "overwrite_text_file" => {
            let file: TextFile = serde_json::from_str(raw).ok()?;
            if !valid_path(&file.path, false) || !valid_text(&file.content) {
                return None;
            }
            Some(json!({"scope": file.scope.id(), "path": file.path, "content": file.content}))
        }
        "edit_text_file" => {
            let edit: EditTextFile = serde_json::from_str(raw).ok()?;
            if !valid_path(&edit.path, false)
                || edit.old_text.is_empty()
                || edit.old_text.len() > PATCH_LIMIT
                || edit.new_text.len() > PATCH_LIMIT
                || edit.old_text == edit.new_text
                || edit.old_text.contains('\0')
                || edit.new_text.contains('\0')
            {
                return None;
            }
            Some(json!({
                "scope": edit.scope.id(),
                "path": edit.path,
                "old_text": edit.old_text,
                "new_text": edit.new_text,
            }))
        }
        "count_images" | "open_settings" | "device_status" if raw.len() <= 256 => {
            let args: Value = serde_json::from_str(raw).ok()?;
            if args.as_object()?.len() != 1 {
                return None;
            }
            match name {
                "count_images" if (1..=31).contains(&args["days"].as_u64()?) => Some(args),
                "device_status" if matches!(args["metric"].as_str()?, "battery" | "storage") => {
                    Some(args)
                }
                "open_settings"
                    if matches!(
                        args["page"].as_str()?,
                        "wifi" | "bluetooth" | "storage" | "app"
                    ) =>
                {
                    Some(args)
                }
                _ => None,
            }
        }
        _ => None,
    }
}
