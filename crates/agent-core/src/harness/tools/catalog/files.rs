//! 文件与文档：浏览、检索、读取、富文档解析、去重、空间分析、写入、批处理与打开。

use super::{file_types, int, scopes, text, ToolSpec};
use crate::harness::tools::registry::{Approval::*, Availability::*, Effect::*};
use serde_json::json;

pub(super) fn specs() -> Vec<ToolSpec> {
    vec![
        ToolSpec {
            name: "search_files",
            availability: All,
            effect: Read,
            approval: ByAccessMode,
            description: "Recursively search files and folders under path with multi-keyword matching (all keywords must match name or path), Chinese/English folder and app aliases (e.g. QQ音乐 -> qqmusic), type filter, modified_within_days, sorting and pagination. Returns total_matches and next_offset.",
            params: |c| {
                json!({
                    "scope": scopes(c),
                    "path": text(),
                    "query": text(),
                    "type": file_types(),
                    "modified_within_days": int(0, 3650),
                    "sort": {"type":"string","enum":["relevance","modified","size","name"]},
                    "offset": int(0, 100000),
                    "limit": int(1, 100)
                })
            },
        },
        ToolSpec {
            name: "list_files",
            availability: All,
            effect: Read,
            approval: ByAccessMode,
            description: "List direct visible children of folder at path (\"\" for scope root) with exact folder statistics (total, files, folders, total_size), filtering, sorting and pagination. total is always exact; when has_more is true call again with offset=next_offset.",
            params: |c| {
                json!({
                    "scope": scopes(c),
                    "path": text(),
                    "type": file_types(),
                    "sort": {"type":"string","enum":["name","modified","size"]},
                    "order": {"type":"string","enum":["asc","desc"]},
                    "offset": int(0, 100000),
                    "limit": int(1, 200)
                })
            },
        },
        ToolSpec {
            name: "grep_files",
            availability: All,
            effect: Read,
            approval: ByAccessMode,
            description: "Full-text content search across readable text/code/markdown/log files under path. Returns matching file paths, 1-based line numbers, and snippets.",
            params: |c| {
                json!({
                    "scope": scopes(c),
                    "path": text(),
                    "pattern": text(),
                    "regex": {"type":"boolean"},
                    "case_sensitive": {"type":"boolean"},
                    "file_glob": text(),
                    "max_matches": int(1, 100)
                })
            },
        },
        ToolSpec {
            name: "read_text_file",
            availability: All,
            effect: Read,
            approval: ByAccessMode,
            description: "Read a UTF-8 text file with line window (start_line >= 1, max_lines 1..500; default 1 and 200).",
            params: |c| {
                json!({
                    "scope": scopes(c),
                    "path": text(),
                    "start_line": int(1, 1_000_000),
                    "max_lines": int(1, 500)
                })
            },
        },
        ToolSpec {
            name: "read_document",
            availability: All,
            effect: Read,
            approval: ByAccessMode,
            description: "Extract text from rich documents (PDF, DOCX, XLSX, EPUB, CSV/TSV) or run on-device OCR on images.",
            params: |c| {
                json!({
                    "scope": scopes(c),
                    "path": text(),
                    "page": int(1, 1000),
                    "max_chars": int(200, 32000),
                    "ocr": {"type":"boolean"}
                })
            },
        },
        ToolSpec {
            name: "media_metadata",
            availability: All,
            effect: Read,
            approval: ByAccessMode,
            description: "Inspect metadata of a local file: image dimensions/EXIF, audio/video duration/artist/album/bitrate, or PDF page count.",
            params: |c| json!({"scope": scopes(c), "path": text()}),
        },
        ToolSpec {
            name: "find_duplicates",
            availability: All,
            effect: Read,
            approval: ByAccessMode,
            description: "Find exact duplicate files under path by size and content hash. Returns duplicate groups and reclaimable bytes.",
            params: |c| {
                json!({
                    "scope": scopes(c),
                    "path": text(),
                    "type": file_types(),
                    "min_size_bytes": int(1, 1_073_741_824),
                    "limit": int(1, 50)
                })
            },
        },
        ToolSpec {
            name: "storage_breakdown",
            availability: All,
            effect: Read,
            approval: ByAccessMode,
            description: "Analyze storage usage under path: total files/bytes, breakdown by category, largest folders and top N largest files.",
            params: |c| {
                json!({
                    "scope": scopes(c),
                    "path": text(),
                    "top_n": int(1, 30)
                })
            },
        },
        ToolSpec {
            name: "create_text_file",
            availability: All,
            effect: Mutating,
            approval: ByAccessMode,
            description: "Create a new UTF-8 text file (up to 64 KiB). Parent folder must exist. Never replaces an existing file.",
            params: |c| json!({"scope": scopes(c), "path": text(), "content": text()}),
        },
        ToolSpec {
            name: "edit_text_file",
            availability: All,
            effect: Mutating,
            approval: EveryTime,
            description: "Make a targeted replacement inside an existing UTF-8 text file by replacing one unique occurrence of old_text with new_text.",
            params: |c| {
                json!({"scope": scopes(c), "path": text(), "old_text": text(), "new_text": text()})
            },
        },
        ToolSpec {
            name: "overwrite_text_file",
            availability: All,
            effect: Mutating,
            approval: EveryTime,
            description: "Replace an existing UTF-8 text file (up to 64 KiB) with full new text. User confirms diff on device.",
            params: |c| json!({"scope": scopes(c), "path": text(), "content": text()}),
        },
        ToolSpec {
            name: "make_folder",
            availability: All,
            effect: Mutating,
            approval: ByAccessMode,
            description: "Create one new folder. Parent folder must exist.",
            params: |c| json!({"scope": scopes(c), "path": text()}),
        },
        ToolSpec {
            name: "move_file",
            availability: All,
            effect: Mutating,
            approval: ByAccessMode,
            description: "Move or rename one file or folder in the same scope. Never replaces an existing item.",
            params: |c| json!({"scope": scopes(c), "path": text(), "to": text()}),
        },
        ToolSpec {
            name: "delete_file",
            availability: All,
            effect: Mutating,
            approval: EveryTime,
            description: "Delete one file or one empty folder after confirmation on device.",
            params: |c| json!({"scope": scopes(c), "path": text()}),
        },
        ToolSpec {
            name: "batch_file_ops",
            availability: All,
            effect: Mutating,
            approval: EveryTime,
            description: "Propose 1-50 grouped file operations (make_folder, move_file, create_text_file, delete_file) under one review card with undo support. Prefer this over repeated single calls when deleting or organizing several files.",
            params: |c| {
                json!({
                    "scope": scopes(c),
                    "operations": {
                        "type": "array",
                        "items": {
                            "type": "object",
                            "properties": {
                                "op": {"type":"string","enum":["make_folder","move_file","create_text_file","delete_file"]},
                                "path": text(),
                                "to": text(),
                                "content": text()
                            },
                            "required": ["op", "path", "to", "content"],
                            "additionalProperties": false
                        }
                    }
                })
            },
        },
        ToolSpec {
            name: "open_file",
            availability: All,
            effect: External,
            approval: ByAccessMode,
            description: "Open, preview or play a local file in another app. app is an optional preferred app display name or package (e.g. QQ音乐); pass \"\" for the system default. Encrypted music downloads (.mgg/.mflac/.qmc*/.ncm/.kgm) are routed to their source app automatically.",
            params: |c| json!({"scope": scopes(c), "path": text(), "app": text()}),
        },
    ]
}
