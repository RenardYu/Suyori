use crate::harness::tools::apps;
use crate::harness::{gui_guard, mcp, skills};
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

fn default_grep_max() -> u32 {
    30
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct GrepFilesArgs {
    scope: Scope,
    #[serde(default)]
    path: String,
    pattern: String,
    #[serde(default)]
    regex: bool,
    #[serde(default)]
    case_sensitive: bool,
    #[serde(default)]
    file_glob: String,
    #[serde(default = "default_grep_max")]
    max_matches: u32,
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

fn default_doc_page() -> u32 {
    1
}

fn default_doc_chars() -> u32 {
    12000
}

fn default_true() -> bool {
    true
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ReadDocumentArgs {
    scope: Scope,
    path: String,
    #[serde(default = "default_doc_page")]
    page: u32,
    #[serde(default = "default_doc_chars")]
    max_chars: u32,
    #[serde(default = "default_true")]
    ocr: bool,
}

fn default_min_size() -> u64 {
    1024
}

fn default_dup_limit() -> u32 {
    20
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct FindDuplicatesArgs {
    scope: Scope,
    #[serde(default)]
    path: String,
    #[serde(rename = "type", default)]
    kind: FileType,
    #[serde(default = "default_min_size")]
    min_size_bytes: u64,
    #[serde(default = "default_dup_limit")]
    limit: u32,
}

fn default_top_n() -> u32 {
    10
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct StorageBreakdownArgs {
    scope: Scope,
    #[serde(default)]
    path: String,
    #[serde(default = "default_top_n")]
    top_n: u32,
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
struct BatchOpItem {
    op: String,
    path: String,
    #[serde(default)]
    to: String,
    #[serde(default)]
    content: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct BatchFileOpsArgs {
    scope: Scope,
    operations: Vec<BatchOpItem>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct PlanStep {
    title: String,
    status: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct UpdatePlanArgs {
    steps: Vec<PlanStep>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct PhotoSearch {
    days: u8,
    offset: u16,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct SaveMemoryArgs {
    key: String,
    content: String,
    #[serde(default = "default_mem_kind")]
    kind: String,
}

fn default_mem_kind() -> String {
    "auto_memory".into()
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct WebSearchArgs {
    query: String,
    #[serde(default = "default_web_limit")]
    limit: u32,
}

fn default_web_limit() -> u32 {
    5
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct WebFetchArgs {
    url: String,
    #[serde(default = "default_fetch_chars")]
    max_chars: u32,
}

fn default_fetch_chars() -> u32 {
    10000
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct CalendarQueryArgs {
    #[serde(default = "default_cal_days")]
    days: u16,
    #[serde(default)]
    offset_days: i32,
}

fn default_cal_days() -> u16 {
    7
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct CalendarCreateArgs {
    title: String,
    start_iso: String,
    end_iso: String,
    #[serde(default)]
    location: String,
    #[serde(default)]
    notes: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct AlarmTimerArgs {
    kind: String,
    #[serde(default)]
    title: String,
    #[serde(default)]
    seconds: u32,
    #[serde(default = "default_neg_one")]
    hour: i32,
    #[serde(default = "default_neg_one")]
    minute: i32,
}

fn default_neg_one() -> i32 {
    -1
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ContactsSearchArgs {
    query: String,
    #[serde(default = "default_contacts_limit")]
    limit: u32,
}

fn default_contacts_limit() -> u32 {
    10
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct DraftMessageArgs {
    channel: String,
    recipient: String,
    #[serde(default)]
    subject: String,
    #[serde(default)]
    body: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct QueryMediaArgs {
    kind: String,
    #[serde(default = "default_media_days")]
    days: u16,
    #[serde(default)]
    album: String,
    #[serde(default)]
    min_size_bytes: u64,
    #[serde(default = "default_media_sort")]
    sort: String,
    #[serde(default = "default_media_limit")]
    limit: u32,
}

fn default_media_days() -> u16 {
    30
}

fn default_media_sort() -> String {
    "date".into()
}

fn default_media_limit() -> u32 {
    30
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct DataQueryArgs {
    rows_json: String,
    sql: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct McpCallArgs {
    server: String,
    tool: String,
    #[serde(default = "default_empty_obj")]
    arguments_json: String,
}

fn default_empty_obj() -> String {
    "{}".into()
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ListAppsArgs {
    #[serde(default)]
    query: String,
    #[serde(default = "default_apps_limit")]
    limit: u32,
}

fn default_apps_limit() -> u32 {
    40
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct NotificationsArgs {
    #[serde(default)]
    query: String,
    #[serde(default = "default_notif_limit")]
    limit: u32,
}

fn default_notif_limit() -> u32 {
    20
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ShortcutArgs {
    name: String,
    #[serde(default)]
    input: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct UiActArgs {
    action: String,
    #[serde(default = "default_neg_one")]
    node_id: i32,
    #[serde(default = "default_neg_one")]
    x: i32,
    #[serde(default = "default_neg_one")]
    y: i32,
    #[serde(default)]
    text: String,
    #[serde(default)]
    direction: String,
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

fn valid_glob(glob: &str) -> bool {
    glob.len() <= 64 && !glob.contains(['/', '\\', ':']) && !glob.chars().any(char::is_control)
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct OpenFileArgs {
    scope: Scope,
    #[serde(default)]
    path: String,
    #[serde(default)]
    app: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct TrashMediaArgs {
    ids: Vec<i64>,
    #[serde(default)]
    reason: String,
}

fn normalize_root(path: &mut String) {
    if matches!(path.as_str(), "." | "./") {
        path.clear();
    }
}

/// 校验并规范化单个工具调用参数。不合法时返回 None，宿主不执行。
pub fn validate_tool_args(name: &str, raw: &str) -> Option<Value> {
    match name {
        "update_plan" => {
            let plan: UpdatePlanArgs = serde_json::from_str(raw).ok()?;
            if plan.steps.is_empty() || plan.steps.len() > 12 {
                return None;
            }
            let mut normalized = Vec::with_capacity(plan.steps.len());
            for step in plan.steps {
                let title = step.title.trim();
                if title.is_empty()
                    || title.chars().count() > 120
                    || title.chars().any(char::is_control)
                    || !matches!(
                        step.status.as_str(),
                        "pending" | "in_progress" | "done" | "skipped"
                    )
                {
                    return None;
                }
                normalized.push(json!({"title": title, "status": step.status}));
            }
            Some(json!({"steps": normalized}))
        }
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
        "grep_files" => {
            let mut grep: GrepFilesArgs = serde_json::from_str(raw).ok()?;
            normalize_root(&mut grep.path);
            if !valid_path(&grep.path, true)
                || grep.pattern.is_empty()
                || grep.pattern.len() > 200
                || grep.pattern.chars().any(char::is_control)
                || !valid_glob(grep.file_glob.trim())
                || !(1..=100).contains(&grep.max_matches)
            {
                return None;
            }
            Some(json!({
                "scope": grep.scope.id(),
                "path": grep.path,
                "pattern": grep.pattern,
                "regex": grep.regex,
                "case_sensitive": grep.case_sensitive,
                "file_glob": grep.file_glob.trim(),
                "max_matches": grep.max_matches,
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
        "read_document" => {
            let doc: ReadDocumentArgs = serde_json::from_str(raw).ok()?;
            if !valid_path(&doc.path, false)
                || !(1..=1000).contains(&doc.page)
                || !(200..=32000).contains(&doc.max_chars)
            {
                return None;
            }
            Some(json!({
                "scope": doc.scope.id(),
                "path": doc.path,
                "page": doc.page,
                "max_chars": doc.max_chars,
                "ocr": doc.ocr,
            }))
        }
        "open_file" => {
            let target: OpenFileArgs = serde_json::from_str(raw).ok()?;
            if !valid_path(&target.path, false)
                || (!target.app.trim().is_empty() && !apps::valid_app_query(&target.app))
            {
                return None;
            }
            let mut out = json!({"scope": target.scope.id(), "path": target.path});
            // 显式指定优先；未指定时为音乐 App 加密格式推断来源应用，避免被系统播放器接管。
            let (label, package) = if target.app.trim().is_empty() {
                match apps::preferred_package_for_path(&target.path) {
                    Some(pkg) => (
                        apps::display_name(pkg).unwrap_or(pkg).to_owned(),
                        pkg.to_owned(),
                    ),
                    None => (String::new(), String::new()),
                }
            } else {
                apps::resolve(&target.app)
            };
            if !label.is_empty() {
                out["app"] = json!(label);
            }
            if !package.is_empty() {
                out["package_name"] = json!(package);
            }
            Some(out)
        }
        "trash_media" => {
            let t: TrashMediaArgs = serde_json::from_str(raw).ok()?;
            let mut seen = std::collections::HashSet::new();
            if t.ids.is_empty()
                || t.ids.len() > 100
                || t.ids.iter().any(|&id| id < 1 || !seen.insert(id))
                || t.reason.chars().count() > 200
                || t.reason.chars().any(char::is_control)
            {
                return None;
            }
            Some(json!({"ids": t.ids, "reason": t.reason.trim()}))
        }
        "media_metadata" | "delete_file" | "make_folder" => {
            let target: Target = serde_json::from_str(raw).ok()?;
            if !valid_path(&target.path, false) {
                return None;
            }
            Some(json!({"scope": target.scope.id(), "path": target.path}))
        }
        "find_duplicates" => {
            let mut dup: FindDuplicatesArgs = serde_json::from_str(raw).ok()?;
            normalize_root(&mut dup.path);
            if !valid_path(&dup.path, true)
                || dup.min_size_bytes == 0
                || dup.min_size_bytes > 1_073_741_824
                || !(1..=50).contains(&dup.limit)
            {
                return None;
            }
            Some(json!({
                "scope": dup.scope.id(),
                "path": dup.path,
                "type": dup.kind.id(),
                "min_size_bytes": dup.min_size_bytes,
                "limit": dup.limit,
            }))
        }
        "storage_breakdown" => {
            let mut sb: StorageBreakdownArgs = serde_json::from_str(raw).ok()?;
            normalize_root(&mut sb.path);
            if !valid_path(&sb.path, true) || !(1..=30).contains(&sb.top_n) {
                return None;
            }
            Some(json!({
                "scope": sb.scope.id(),
                "path": sb.path,
                "top_n": sb.top_n,
            }))
        }
        "move_file" => {
            let item: Moving = serde_json::from_str(raw).ok()?;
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
        "batch_file_ops" => {
            let batch: BatchFileOpsArgs = serde_json::from_str(raw).ok()?;
            if batch.operations.is_empty() || batch.operations.len() > 50 {
                return None;
            }
            let mut normalized = Vec::with_capacity(batch.operations.len());
            let mut total_content_bytes = 0usize;
            for item in batch.operations {
                if !valid_path(&item.path, false) {
                    return None;
                }
                match item.op.as_str() {
                    "make_folder" | "delete_file" => {
                        if !item.to.is_empty() || !item.content.is_empty() {
                            return None;
                        }
                    }
                    "move_file" => {
                        if !valid_path(&item.to, false)
                            || !item.content.is_empty()
                            || item.path == item.to
                            || item.to.starts_with(&format!("{}/", item.path))
                        {
                            return None;
                        }
                    }
                    "create_text_file" => {
                        if !item.to.is_empty() || !valid_text(&item.content) {
                            return None;
                        }
                        total_content_bytes += item.content.len();
                        if total_content_bytes > TEXT_LIMIT * 2 {
                            return None;
                        }
                    }
                    _ => return None,
                }
                normalized.push(json!({
                    "op": item.op,
                    "path": item.path,
                    "to": item.to,
                    "content": item.content,
                }));
            }
            Some(json!({
                "scope": batch.scope.id(),
                "operations": normalized,
            }))
        }
        // === P1 工具校验 ===
        "save_memory" => {
            let m: SaveMemoryArgs = serde_json::from_str(raw).ok()?;
            let key = m.key.trim();
            let content = m.content.trim();
            if key.is_empty()
                || key.len() > 64
                || key.chars().any(char::is_control)
                || content.is_empty()
                || content.chars().count() > 600
                || !matches!(m.kind.as_str(), "auto_memory" | "user_rule")
            {
                return None;
            }
            Some(json!({"key": key, "content": content, "kind": m.kind}))
        }
        "forget_memory" => {
            let args: Value = serde_json::from_str(raw).ok()?;
            if args.as_object()?.len() != 1 {
                return None;
            }
            let key = args["key"].as_str()?.trim();
            if key.is_empty() || key.len() > 64 || key.chars().any(char::is_control) {
                return None;
            }
            Some(json!({"key": key}))
        }
        "web_search" => {
            let s: WebSearchArgs = serde_json::from_str(raw).ok()?;
            let q = s.query.trim();
            if q.is_empty()
                || q.len() > 256
                || q.chars().any(char::is_control)
                || !(1..=10).contains(&s.limit)
            {
                return None;
            }
            Some(json!({"query": q, "limit": s.limit}))
        }
        "web_fetch" => {
            let f: WebFetchArgs = serde_json::from_str(raw).ok()?;
            if !mcp::valid_public_https_url(&f.url) || !(500..=24000).contains(&f.max_chars) {
                return None;
            }
            Some(json!({"url": f.url.trim(), "max_chars": f.max_chars}))
        }
        "clipboard_read" => {
            let args: Value = serde_json::from_str(raw).ok()?;
            if !args.as_object()?.is_empty() {
                return None;
            }
            Some(json!({}))
        }
        "clipboard_write" => {
            let args: Value = serde_json::from_str(raw).ok()?;
            if args.as_object()?.len() != 1 {
                return None;
            }
            let text = args["text"].as_str()?;
            if text.is_empty() || text.len() > 16384 || text.contains('\0') {
                return None;
            }
            Some(json!({"text": text}))
        }
        "share_content" => {
            let args: Value = serde_json::from_str(raw).ok()?;
            if args.as_object()?.len() != 2 {
                return None;
            }
            let title = args["title"].as_str()?.trim();
            let text = args["text"].as_str()?;
            if title.len() > 120
                || title.chars().any(char::is_control)
                || text.is_empty()
                || text.len() > 32768
                || text.contains('\0')
            {
                return None;
            }
            Some(json!({"title": title, "text": text}))
        }
        "calendar_query" => {
            let q: CalendarQueryArgs = serde_json::from_str(raw).ok()?;
            if !(1..=60).contains(&q.days) || !(-30..=365).contains(&q.offset_days) {
                return None;
            }
            Some(json!({"days": q.days, "offset_days": q.offset_days}))
        }
        "calendar_create" => {
            let c: CalendarCreateArgs = serde_json::from_str(raw).ok()?;
            let title = c.title.trim();
            if title.is_empty()
                || title.chars().count() > 120
                || title.chars().any(char::is_control)
                || c.start_iso.trim().len() < 10
                || c.start_iso.len() > 32
                || c.end_iso.trim().len() < 10
                || c.end_iso.len() > 32
                || c.location.chars().count() > 200
                || c.notes.chars().count() > 2000
            {
                return None;
            }
            Some(json!({
                "title": title,
                "start_iso": c.start_iso.trim(),
                "end_iso": c.end_iso.trim(),
                "location": c.location.trim(),
                "notes": c.notes.trim(),
            }))
        }
        "set_alarm_timer" => {
            let a: AlarmTimerArgs = serde_json::from_str(raw).ok()?;
            if !matches!(a.kind.as_str(), "alarm" | "timer" | "reminder")
                || a.title.chars().count() > 120
                || a.title.chars().any(char::is_control)
                || a.seconds > 86400
                || !(-1..=23).contains(&a.hour)
                || !(-1..=59).contains(&a.minute)
            {
                return None;
            }
            if a.kind == "timer" && a.seconds == 0 {
                return None;
            }
            if a.kind == "alarm" && (a.hour < 0 || a.minute < 0) {
                return None;
            }
            Some(json!({
                "kind": a.kind,
                "title": a.title.trim(),
                "seconds": a.seconds,
                "hour": a.hour,
                "minute": a.minute,
            }))
        }
        "contacts_search" => {
            let c: ContactsSearchArgs = serde_json::from_str(raw).ok()?;
            let q = c.query.trim();
            if q.is_empty()
                || q.len() > 100
                || q.chars().any(char::is_control)
                || !(1..=20).contains(&c.limit)
            {
                return None;
            }
            Some(json!({"query": q, "limit": c.limit}))
        }
        "draft_message" => {
            let d: DraftMessageArgs = serde_json::from_str(raw).ok()?;
            let recipient = d.recipient.trim();
            if !matches!(d.channel.as_str(), "sms" | "email" | "tel")
                || recipient.is_empty()
                || recipient.len() > 160
                || recipient.chars().any(char::is_control)
                || d.subject.chars().count() > 200
                || d.body.len() > 16384
                || d.body.contains('\0')
            {
                return None;
            }
            Some(json!({
                "channel": d.channel,
                "recipient": recipient,
                "subject": d.subject.trim(),
                "body": d.body,
            }))
        }
        "query_media" => {
            let m: QueryMediaArgs = serde_json::from_str(raw).ok()?;
            if !matches!(m.kind.as_str(), "image" | "video" | "audio")
                || m.days > 3650
                || m.album.len() > 120
                || m.album.chars().any(char::is_control)
                || m.min_size_bytes > 1_073_741_824
                || !matches!(m.sort.as_str(), "date" | "size")
                || !(1..=100).contains(&m.limit)
            {
                return None;
            }
            Some(json!({
                "kind": m.kind,
                "days": m.days,
                "album": m.album.trim(),
                "min_size_bytes": m.min_size_bytes,
                "sort": m.sort,
                "limit": m.limit,
            }))
        }
        "media_control" => {
            let args: Value = serde_json::from_str(raw).ok()?;
            if args.as_object()?.len() != 1 {
                return None;
            }
            let act = args["action"].as_str()?;
            if !matches!(act, "play_pause" | "next" | "previous" | "stop") {
                return None;
            }
            Some(json!({"action": act}))
        }
        // === P2 工具校验 ===
        "run_data_query" => {
            let dq: DataQueryArgs = serde_json::from_str(raw).ok()?;
            if dq.rows_json.is_empty()
                || dq.rows_json.len() > 262_144
                || dq.sql.trim().is_empty()
                || dq.sql.len() > 4096
            {
                return None;
            }
            Some(json!({"rows_json": dq.rows_json, "sql": dq.sql}))
        }
        "load_skill" => {
            let args: Value = serde_json::from_str(raw).ok()?;
            if args.as_object()?.len() != 1 {
                return None;
            }
            let skill_name = args["name"].as_str()?.trim();
            if !skills::valid_skill_name(skill_name) {
                return None;
            }
            Some(json!({"name": skill_name}))
        }
        "mcp_call" => {
            let mc: McpCallArgs = serde_json::from_str(raw).ok()?;
            if !mcp::valid_server_name(&mc.server)
                || mc.tool.trim().is_empty()
                || mc.tool.len() > 128
                || mc.tool.chars().any(char::is_control)
                || mc.arguments_json.len() > 65536
                || serde_json::from_str::<Value>(&mc.arguments_json).is_err()
            {
                return None;
            }
            Some(json!({
                "server": mc.server.trim(),
                "tool": mc.tool.trim(),
                "arguments_json": mc.arguments_json,
            }))
        }
        "open_url" => {
            let args: Value = serde_json::from_str(raw).ok()?;
            if args.as_object()?.len() != 1 {
                return None;
            }
            let url = args["url"].as_str()?.trim();
            if !mcp::valid_public_https_url(url) {
                return None;
            }
            Some(json!({"url": url}))
        }
        "list_apps" => {
            let la: ListAppsArgs = serde_json::from_str(raw).ok()?;
            if la.query.len() > 100
                || la.query.chars().any(char::is_control)
                || !(1..=100).contains(&la.limit)
            {
                return None;
            }
            Some(json!({"query": la.query.trim(), "limit": la.limit}))
        }
        "open_app" => {
            let args: Value = serde_json::from_str(raw).ok()?;
            if args.as_object()?.len() != 1 {
                return None;
            }
            // 新契约传 app（名称或包名），兼容旧版 package_name。
            let raw_app = args
                .get("app")
                .or_else(|| args.get("package_name"))?
                .as_str()?;
            if !apps::valid_app_query(raw_app) {
                return None;
            }
            let (label, package) = apps::resolve(raw_app);
            Some(json!({"app": label, "package_name": package}))
        }
        "read_notifications" => {
            let n: NotificationsArgs = serde_json::from_str(raw).ok()?;
            if n.query.len() > 100
                || n.query.chars().any(char::is_control)
                || !(1..=50).contains(&n.limit)
            {
                return None;
            }
            Some(json!({"query": n.query.trim(), "limit": n.limit}))
        }
        "run_shortcut" => {
            let s: ShortcutArgs = serde_json::from_str(raw).ok()?;
            let name = s.name.trim();
            if name.is_empty()
                || name.chars().count() > 120
                || name.chars().any(char::is_control)
                || s.input.len() > 8192
                || s.input.contains('\0')
            {
                return None;
            }
            Some(json!({"name": name, "input": s.input}))
        }
        // === P3 Android GUI Agent 工具校验 ===
        "ui_observe" => {
            let args: Value = serde_json::from_str(raw).ok()?;
            if args.as_object()?.len() > 1 {
                return None;
            }
            let include = args
                .get("include_screenshot")
                .and_then(Value::as_bool)
                .unwrap_or(false);
            Some(json!({"include_screenshot": include}))
        }
        "ui_act" => {
            let u: UiActArgs = serde_json::from_str(raw).ok()?;
            if !matches!(
                u.action.as_str(),
                "tap" | "long_press" | "input_text" | "swipe" | "back" | "home" | "wait"
            ) || !(-1..=500).contains(&u.node_id)
                || !(-1..=4000).contains(&u.x)
                || !(-1..=4000).contains(&u.y)
                || u.text.len() > 2000
                || u.text.contains('\0')
                || !matches!(u.direction.as_str(), "" | "up" | "down" | "left" | "right")
            {
                return None;
            }
            Some(json!({
                "action": u.action,
                "node_id": u.node_id,
                "x": u.x,
                "y": u.y,
                "text": u.text,
                "direction": u.direction,
            }))
        }
        "shizuku_exec" => {
            let args: Value = serde_json::from_str(raw).ok()?;
            if args.as_object()?.len() != 1 {
                return None;
            }
            let cmd = args["command"].as_str()?.trim();
            if !gui_guard::valid_shizuku_command(cmd) {
                return None;
            }
            Some(json!({"command": cmd}))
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
