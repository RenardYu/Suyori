use serde_json::{json, Map, Value};

/// 脱敏敏感字段和可能的密钥片段，严禁把 API Key、Authorization Header 或文件正文写入日志。
const REDACTED_KEYS: &[&str] = &[
    "content",
    "old_text",
    "new_text",
    "text",
    "api_key",
    "apikey",
    "token",
    "authorization",
    "secret",
    "password",
    "key",
];

fn truncate_chars(s: &str, max_chars: usize) -> String {
    let mut out = String::new();
    for (idx, ch) in s.chars().enumerate() {
        if idx >= max_chars {
            out.push('…');
            break;
        }
        out.push(ch);
    }
    out
}

/// 屏蔽文本中可能出现的 Bearer Token 或 sk- 前缀密钥。
pub fn redact_secrets(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut rest = input;
    while let Some(pos) = find_secret_marker(rest) {
        out.push_str(&rest[..pos]);
        let after = &rest[pos..];
        if after.to_ascii_lowercase().starts_with("bearer ") {
            out.push_str("Bearer [REDACTED]");
            let skipped = after[7..]
                .find(|c: char| c.is_whitespace() || matches!(c, '"' | '\'' | ',' | '}'))
                .map(|i| 7 + i)
                .unwrap_or(after.len());
            rest = &after[skipped..];
        } else {
            out.push_str("[REDACTED_KEY]");
            let skipped = after
                .find(|c: char| c.is_whitespace() || matches!(c, '"' | '\'' | ',' | '}' | ')'))
                .unwrap_or(after.len());
            rest = &after[skipped..];
        }
    }
    out.push_str(rest);
    out
}

fn find_secret_marker(s: &str) -> Option<usize> {
    let lower = s.to_ascii_lowercase();
    let bearer = lower.find("bearer ");
    let sk = lower.match_indices("sk-").find_map(|(idx, _)| {
        let tail = &s[idx + 3..];
        let token_len = tail
            .bytes()
            .take_while(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
            .count();
        (token_len >= 12).then_some(idx)
    });
    match (bearer, sk) {
        (Some(a), Some(b)) => Some(a.min(b)),
        (a, b) => a.or(b),
    }
}

pub fn sanitize_text(s: &str, max_chars: usize) -> String {
    let single_line: String = s
        .chars()
        .map(|c| if c.is_control() { ' ' } else { c })
        .collect();
    truncate_chars(&redact_secrets(single_line.trim()), max_chars)
}

pub fn preview(s: &str, max_chars: usize) -> String {
    sanitize_text(s, max_chars)
}

pub fn sanitize_value(value: Value) -> Value {
    match value {
        Value::Object(map) => {
            let mut clean = Map::new();
            for (k, v) in map {
                let lower = k.to_ascii_lowercase();
                if REDACTED_KEYS.iter().any(|bad| lower == *bad) {
                    if let Some(s) = v.as_str() {
                        clean.insert(k, json!(format!("[redacted:{}B]", s.len())));
                    } else {
                        clean.insert(k, json!("[redacted]"));
                    }
                } else {
                    clean.insert(k, sanitize_value(v));
                }
            }
            Value::Object(clean)
        }
        Value::Array(items) => {
            Value::Array(items.into_iter().take(20).map(sanitize_value).collect())
        }
        Value::String(s) => Value::String(sanitize_text(&s, 240)),
        other => other,
    }
}

/// 提取工具参数的脱敏元数据摘要，绝不记录文件正文。
pub fn tool_args_summary(name: &str, args: &Value) -> Value {
    let mut summary = sanitize_value(args.clone());
    if let Some(obj) = summary.as_object_mut() {
        obj.insert("tool".into(), json!(name));
    }
    summary
}

/// 生成用户可直接导出分享的可读诊断报告（已脱敏）。
pub fn format_export_report(thread: Option<i64>, tasks: &[Value], events: &[Value]) -> String {
    let mut out = String::new();
    out.push_str("# Suyori 诊断日志（已自动脱敏）\n");
    out.push_str(
        "说明：已自动剔除 API Key、鉴权头和文件正文，仅保留上下文装配、工具调用与错误分类。\n",
    );
    match thread {
        Some(tid) => out.push_str(&format!("导出范围：会话 #{tid}\n")),
        None => out.push_str("导出范围：全部最近记录\n"),
    }
    out.push_str(&format!(
        "统计：{} 条轮次摘要，{} 条诊断事件\n\n",
        tasks.len(),
        events.len()
    ));

    out.push_str("## 最近轮次摘要\n");
    if tasks.is_empty() {
        out.push_str("（无轮次记录）\n");
    } else {
        for task in tasks {
            let id = task["id"].as_i64().unwrap_or(0);
            let tid = task["thread"].as_i64().unwrap_or(0);
            let status = task["status"].as_str().unwrap_or("-");
            let provider = task["provider"].as_str().unwrap_or("-");
            let model = task["model"].as_str().unwrap_or("-");
            let steps = task["steps"].as_u64().unwrap_or(0);
            let goal = task["goalPreview"].as_str().unwrap_or("");
            let failure = task["failure"].as_str().unwrap_or("");
            out.push_str(&format!(
                "- [T{tid}/#{id}] {status} | {provider}/{model} | steps={steps} | goal=\"{goal}\""
            ));
            if !failure.is_empty() {
                out.push_str(&format!(" | failure=\"{failure}\""));
            }
            out.push('\n');
        }
    }

    out.push_str("\n## 诊断事件时间线\n");
    if events.is_empty() {
        out.push_str("（暂无事件）\n");
    } else {
        for ev in events {
            let id = ev["id"].as_i64().unwrap_or(0);
            let ts = ev["created"].as_i64().unwrap_or(0);
            let tid = ev["thread"]
                .as_i64()
                .map(|v| format!("T{v}"))
                .unwrap_or_else(|| "T-".into());
            let task = ev["task"]
                .as_i64()
                .map(|v| format!("#{v}"))
                .unwrap_or_else(|| "#-".into());
            let level = ev["level"].as_str().unwrap_or("info");
            let category = ev["category"].as_str().unwrap_or("event");
            let summary = ev["summary"].as_str().unwrap_or("");
            let detail = &ev["detail"];
            out.push_str(&format!(
                "[{id} @{ts}] [{tid}/{task}] [{level}/{category}] {summary}"
            ));
            if detail.is_object() && !detail.as_object().is_some_and(Map::is_empty) {
                out.push_str(&format!(" | {detail}"));
            }
            out.push('\n');
        }
    }

    redact_secrets(&out)
}
