use rusqlite::{params, OptionalExtension, Transaction};
use serde_json::{json, Value};

const MAX_MEMORIES: i64 = 100;
const MAX_PROMPT_MEMORY_BYTES: usize = 4096;

pub fn upsert(
    tx: &Transaction<'_>,
    kind: &str,
    key: &str,
    content: &str,
    source_thread: Option<i64>,
) -> rusqlite::Result<bool> {
    let key = key.trim();
    let content = content.trim();
    if !matches!(kind, "user_rule" | "auto_memory")
        || key.is_empty()
        || key.len() > 64
        || key.chars().any(char::is_control)
        || content.is_empty()
        || content.chars().count() > 600
    {
        return Ok(false);
    }
    tx.execute(
        "INSERT INTO memories(kind, mem_key, content, source_thread, updated_at)
         VALUES (?, ?, ?, ?, unixepoch())
         ON CONFLICT(mem_key) DO UPDATE SET
           kind=excluded.kind,
           content=excluded.content,
           source_thread=coalesce(excluded.source_thread, memories.source_thread),
           updated_at=unixepoch()",
        params![kind, key, content, source_thread],
    )?;
    tx.execute(
        "DELETE FROM memories WHERE id NOT IN (
            SELECT id FROM memories ORDER BY kind DESC, updated_at DESC LIMIT ?
        )",
        [MAX_MEMORIES],
    )?;
    Ok(true)
}

pub fn delete(tx: &Transaction<'_>, key: &str) -> rusqlite::Result<bool> {
    Ok(tx.execute("DELETE FROM memories WHERE mem_key=?", [key.trim()])? > 0)
}

pub fn list(tx: &Transaction<'_>) -> rusqlite::Result<Vec<Value>> {
    let mut stmt = tx.prepare(
        "SELECT id, kind, mem_key, content, source_thread, created_at, updated_at
         FROM memories ORDER BY CASE WHEN kind='user_rule' THEN 0 ELSE 1 END, updated_at DESC",
    )?;
    let rows = stmt
        .query_map([], |r| {
            Ok(json!({
                "id": r.get::<_, i64>(0)?,
                "kind": r.get::<_, String>(1)?,
                "key": r.get::<_, String>(2)?,
                "content": r.get::<_, String>(3)?,
                "sourceThread": r.get::<_, Option<i64>>(4)?,
                "created": r.get::<_, i64>(5)?,
                "updated": r.get::<_, i64>(6)?,
            }))
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(rows)
}

/// 生成注入系统提示词尾段的精简长期记忆块（最多 4 KiB）。
pub fn prompt_block(tx: &Transaction<'_>) -> rusqlite::Result<Option<String>> {
    let items = list(tx)?;
    if items.is_empty() {
        return Ok(None);
    }
    let mut out = String::from("\n\nPersistent user rules & device memories (editable by user):");
    for item in items {
        let kind = item["kind"].as_str().unwrap_or("auto_memory");
        let key = item["key"].as_str().unwrap_or("");
        let content = item["content"].as_str().unwrap_or("");
        let tag = if kind == "user_rule" { "RULE" } else { "MEM" };
        let line = format!("\n- [{tag}] {key}: {content}");
        if out.len() + line.len() > MAX_PROMPT_MEMORY_BYTES {
            break;
        }
        out.push_str(&line);
    }
    Ok(Some(out))
}

#[derive(Clone, Debug)]
pub struct CompactionRecord {
    pub up_to_task_id: i64,
    pub summary: String,
    pub covered_turns: usize,
}

pub fn save_compaction(
    tx: &Transaction<'_>,
    thread_id: i64,
    up_to_task_id: i64,
    summary: &str,
    covered_turns: usize,
) -> rusqlite::Result<()> {
    let trimmed = summary.trim();
    if trimmed.is_empty() || trimmed.len() > 16384 {
        return Ok(());
    }
    tx.execute(
        "INSERT INTO compaction_summaries(thread_id, up_to_task_id, summary, covered_turns)
         VALUES (?, ?, ?, ?)",
        params![thread_id, up_to_task_id, trimmed, covered_turns as i64],
    )?;
    Ok(())
}

pub fn latest_compaction(
    tx: &Transaction<'_>,
    thread_id: i64,
) -> rusqlite::Result<Option<CompactionRecord>> {
    tx.query_row(
        "SELECT up_to_task_id, summary, covered_turns
         FROM compaction_summaries
         WHERE thread_id=?
         ORDER BY up_to_task_id DESC, id DESC LIMIT 1",
        [thread_id],
        |r| {
            Ok(CompactionRecord {
                up_to_task_id: r.get(0)?,
                summary: r.get(1)?,
                covered_turns: usize::try_from(r.get::<_, i64>(2)?).unwrap_or(0),
            })
        },
    )
    .optional()
}

pub fn clear_compactions(tx: &Transaction<'_>) -> rusqlite::Result<()> {
    tx.execute("DELETE FROM compaction_summaries", [])?;
    Ok(())
}
