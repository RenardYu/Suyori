use crate::harness::telemetry::{sanitize_text, sanitize_value};
use rusqlite::{params, Row, Transaction};
use serde_json::{json, Value};

const MAX_RETAINED_EVENTS: i64 = 2000;

/// 写入脱敏诊断事件并自动滚动保留最近 2000 条，避免日志膨胀。
pub fn record(
    tx: &Transaction<'_>,
    thread_id: Option<i64>,
    task_id: Option<i64>,
    category: &str,
    level: &str,
    summary: &str,
    detail: Value,
) -> rusqlite::Result<()> {
    let safe_summary = sanitize_text(summary, 512);
    let safe_detail = sanitize_value(detail);
    let mut detail_str = safe_detail.to_string();
    if detail_str.len() > 4096 {
        detail_str = json!({
            "truncated": true,
            "preview": sanitize_text(&detail_str, 512),
        })
        .to_string();
    }
    tx.execute(
        "INSERT INTO diagnostic_events(thread_id, task_id, category, level, summary, detail)
         VALUES (?, ?, ?, ?, ?, ?)",
        params![
            thread_id,
            task_id,
            sanitize_text(category, 48),
            sanitize_text(level, 16),
            safe_summary,
            detail_str,
        ],
    )?;
    // 环形裁剪旧事件
    tx.execute(
        "DELETE FROM diagnostic_events WHERE id <= (
            SELECT coalesce(max(id), 0) - ? FROM diagnostic_events
         )",
        [MAX_RETAINED_EVENTS],
    )?;
    Ok(())
}

fn map_event(r: &Row<'_>) -> rusqlite::Result<Value> {
    let raw_detail: String = r.get("detail")?;
    let detail = serde_json::from_str::<Value>(&raw_detail).unwrap_or_else(|_| json!({}));
    Ok(json!({
        "id": r.get::<_, i64>("id")?,
        "created": r.get::<_, i64>("created_at")?,
        "thread": r.get::<_, Option<i64>>("thread_id")?,
        "task": r.get::<_, Option<i64>>("task_id")?,
        "category": r.get::<_, String>("category")?,
        "level": r.get::<_, String>("level")?,
        "summary": r.get::<_, String>("summary")?,
        "detail": detail,
    }))
}

pub fn query(
    tx: &Transaction<'_>,
    thread_id: Option<i64>,
    limit: usize,
) -> rusqlite::Result<Vec<Value>> {
    let limit = limit.clamp(1, 500) as i64;
    let mut rows = if let Some(tid) = thread_id {
        let mut stmt = tx.prepare(
            "SELECT id, created_at, thread_id, task_id, category, level, summary, detail
             FROM diagnostic_events
             WHERE thread_id=? OR thread_id IS NULL
             ORDER BY id DESC LIMIT ?",
        )?;
        let collected = stmt
            .query_map((tid, limit), map_event)?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        collected
    } else {
        let mut stmt = tx.prepare(
            "SELECT id, created_at, thread_id, task_id, category, level, summary, detail
             FROM diagnostic_events
             ORDER BY id DESC LIMIT ?",
        )?;
        let collected = stmt
            .query_map([limit], map_event)?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        collected
    };
    rows.reverse();
    Ok(rows)
}

pub fn clear_old(tx: &Transaction<'_>) -> rusqlite::Result<()> {
    tx.execute("DELETE FROM diagnostic_events", [])?;
    Ok(())
}
