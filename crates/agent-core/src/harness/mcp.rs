use rusqlite::{params, Transaction};
use serde_json::{json, Value};

/// 严格校验公网 HTTPS URL（用于 web_fetch 与 Remote MCP Server），阻断内网/回环/元数据 SSRF。
pub fn valid_public_https_url(raw: &str) -> bool {
    let url = raw.trim();
    if url.len() < 12 || url.len() > 2048 || url.chars().any(char::is_control) {
        return false;
    }
    let Some(rest) = url.strip_prefix("https://") else {
        return false;
    };
    let authority = rest.split(['/', '?', '#']).next().unwrap_or("");
    if authority.is_empty() || authority.contains('@') {
        return false;
    }
    let host_port = if authority.starts_with('[') {
        // 拒绝字面 IPv6 地址，简化私网/ULA 判定并防止绕过。
        return false;
    } else {
        authority
    };
    let host = host_port
        .split(':')
        .next()
        .unwrap_or("")
        .to_ascii_lowercase();
    if host.is_empty()
        || !host.contains('.')
        || host == "localhost"
        || host.ends_with(".local")
        || host.ends_with(".internal")
        || host.ends_with(".localhost")
    {
        return false;
    }
    // 检查 IPv4 字面量，拦截私网/回环/链路本地/云元数据网段。
    if let Ok(ip) = host.parse::<std::net::Ipv4Addr>() {
        if ip.is_loopback()
            || ip.is_private()
            || ip.is_link_local()
            || ip.is_unspecified()
            || ip.is_broadcast()
            || ip.octets()[0] == 100 && (64..=127).contains(&ip.octets()[1])
        {
            return false;
        }
    }
    true
}

pub fn valid_server_name(name: &str) -> bool {
    let n = name.trim();
    !n.is_empty()
        && n.len() <= 32
        && n.chars()
            .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '_' || c == '-')
}

pub fn list_servers(tx: &Transaction<'_>) -> rusqlite::Result<Vec<Value>> {
    let mut stmt = tx.prepare(
        "SELECT id, name, url, enabled, tools_json, updated_at FROM mcp_servers ORDER BY id ASC",
    )?;
    let rows = stmt
        .query_map([], |r| {
            let tools_raw: String = r.get(4)?;
            let tools: Value = serde_json::from_str(&tools_raw).unwrap_or_else(|_| json!([]));
            Ok(json!({
                "id": r.get::<_, i64>(0)?,
                "name": r.get::<_, String>(1)?,
                "url": r.get::<_, String>(2)?,
                "enabled": r.get::<_, i64>(3)? != 0,
                "tools": tools,
                "updated": r.get::<_, i64>(5)?,
            }))
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(rows)
}

pub fn upsert_server(
    tx: &Transaction<'_>,
    name: &str,
    url: &str,
    enabled: bool,
    tools: &Value,
) -> rusqlite::Result<bool> {
    let name = name.trim();
    let url = url.trim();
    if !valid_server_name(name) || !valid_public_https_url(url) {
        return Ok(false);
    }
    let tools_str = if tools.is_array() {
        tools.to_string()
    } else {
        "[]".into()
    };
    if tools_str.len() > 65536 {
        return Ok(false);
    }
    tx.execute(
        "INSERT INTO mcp_servers(name, url, enabled, tools_json, updated_at)
         VALUES (?, ?, ?, ?, unixepoch())
         ON CONFLICT(name) DO UPDATE SET
           url=excluded.url,
           enabled=excluded.enabled,
           tools_json=CASE WHEN excluded.tools_json='[]' THEN mcp_servers.tools_json ELSE excluded.tools_json END,
           updated_at=unixepoch()",
        params![name, url, i64::from(enabled), tools_str],
    )?;
    Ok(true)
}

pub fn delete_server(tx: &Transaction<'_>, name: &str) -> rusqlite::Result<bool> {
    Ok(tx.execute("DELETE FROM mcp_servers WHERE name=?", [name.trim()])? > 0)
}

/// 生成供宿主调用的 MCP JSON-RPC 2.0 `tools/call` 请求体。
pub fn build_call_rpc(id: u64, tool_name: &str, arguments: &Value) -> Value {
    json!({
        "jsonrpc": "2.0",
        "id": id,
        "method": "tools/call",
        "params": {
            "name": tool_name,
            "arguments": arguments
        }
    })
}

/// 生成供宿主拉取远端 MCP 工具目录的提示词摘要（模型通过 mcp_call 统一调用并经审批）。
pub fn prompt_block(tx: &Transaction<'_>) -> rusqlite::Result<Option<String>> {
    let servers = list_servers(tx)?;
    let active: Vec<&Value> = servers
        .iter()
        .filter(|s| s["enabled"].as_bool() == Some(true))
        .collect();
    if active.is_empty() {
        return Ok(None);
    }
    let mut out = String::from(
        "\n\nConnected Remote MCP Servers (call via mcp_call(server, tool, arguments_json)):",
    );
    for s in active {
        let name = s["name"].as_str().unwrap_or("");
        let tools = s["tools"].as_array().map(|a| a.as_slice()).unwrap_or(&[]);
        let tool_names: Vec<&str> = tools
            .iter()
            .filter_map(|t| t["name"].as_str())
            .take(12)
            .collect();
        out.push_str(&format!(
            "\n- {name}: {}",
            if tool_names.is_empty() {
                "(tools not synced yet)".into()
            } else {
                tool_names.join(", ")
            }
        ));
    }
    Ok(Some(out))
}
