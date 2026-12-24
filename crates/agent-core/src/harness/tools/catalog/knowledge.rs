//! 知识与计算：长期记忆、联网检索、零权限 SQL 沙箱、技能与远程 MCP。

use super::{int, text, ToolSpec};
use crate::harness::tools::registry::{Approval::*, Availability::*, Effect::*};
use serde_json::json;

pub(super) fn specs() -> Vec<ToolSpec> {
    vec![
        ToolSpec {
            name: "save_memory",
            availability: All,
            effect: State,
            approval: ByAccessMode,
            description: "Save a concise, stable user preference or phone habit (e.g. music directory path or summary style) across sessions.",
            params: |_| {
                json!({
                    "key": text(),
                    "content": text(),
                    "kind": {"type":"string","enum":["auto_memory","user_rule"]}
                })
            },
        },
        ToolSpec {
            name: "forget_memory",
            availability: All,
            effect: State,
            approval: ByAccessMode,
            description: "Delete a previously saved memory entry by key.",
            params: |_| json!({"key": text()}),
        },
        ToolSpec {
            name: "web_search",
            availability: All,
            effect: Read,
            approval: ByAccessMode,
            description: "Search the public web and return titles, URLs and snippets.",
            params: |_| json!({"query": text(), "limit": int(1, 10)}),
        },
        ToolSpec {
            name: "web_fetch",
            availability: All,
            effect: Read,
            approval: ByAccessMode,
            description: "Fetch a public HTTPS webpage and extract clean readable text (up to max_chars).",
            params: |_| json!({"url": text(), "max_chars": int(500, 24000)}),
        },
        ToolSpec {
            name: "run_data_query",
            availability: All,
            effect: Read,
            approval: ByAccessMode,
            description: "Run a zero-permission in-memory read-only SQLite SELECT/WITH query over a JSON array of objects (passed as rows_json, table name is `data`). Use for exact sums, grouping, deduplication, and sorting.",
            params: |_| json!({"rows_json": text(), "sql": text()}),
        },
        ToolSpec {
            name: "load_skill",
            availability: All,
            effect: Read,
            approval: ByAccessMode,
            description: "Load detailed instructions for an installed or built-in skill by name from the Available Skills list.",
            params: |_| json!({"name": text()}),
        },
        ToolSpec {
            name: "mcp_call",
            availability: All,
            effect: External,
            approval: EveryTime,
            description: "Call a tool on a user-connected Remote MCP server by server name, tool name and JSON arguments string. Requires confirmation.",
            params: |_| json!({"server": text(), "tool": text(), "arguments_json": text()}),
        },
    ]
}
