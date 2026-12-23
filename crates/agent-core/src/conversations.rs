use rusqlite::{OptionalExtension, Row, Transaction};
use serde_json::{json, Value};

fn record(r: &Row<'_>) -> rusqlite::Result<Value> {
    Ok(json!({
        "id": r.get::<_,i64>("id")?, "thread": r.get::<_,i64>("thread")?,
        "title": r.get::<_,String>("title")?, "goal": r.get::<_,String>("goal")?,
        "model": r.get::<_,String>("model")?, "status": r.get::<_,String>("status")?,
        "text": r.get::<_,String>("body")?, "created": r.get::<_,i64>("created_at")?,
        "failure": r.get::<_,Option<String>>("failure")?, "kind": r.get::<_,String>("kind")?,
        "provider": r.get::<_,Option<String>>("provider")?
    }))
}

// 侧栏每个会话只取最新一轮，使用首问作标题，工作任务仍各占一项。
pub fn recent(tx: &Transaction<'_>) -> rusqlite::Result<Vec<Value>> {
    let mut query = tx.prepare(
        "WITH recent AS (
           SELECT coalesce(thread_id,id) AS thread, max(id) AS last_id
           FROM tasks GROUP BY coalesce(thread_id,id) ORDER BY last_id DESC LIMIT 30
         )
         SELECT t.id,t.goal,t.model,t.status,t.created_at,t.failure,t.kind,t.provider,
                coalesce(t.draft,t.artifact,t.preview,'') AS body, recent.thread, root.goal AS title
         FROM recent JOIN tasks t ON t.id=recent.last_id JOIN tasks root ON root.id=recent.thread
         ORDER BY t.id DESC",
    )?;
    let rows = query.query_map([], record)?;
    rows.collect()
}

// 历史展示与模型上下文分开分页，失败和取消仍可在本机查看。
pub fn earlier(tx: &Transaction<'_>, thread: i64, before: i64) -> rusqlite::Result<Vec<Value>> {
    let mut query = tx.prepare(
        "SELECT id,goal,model,status,created_at,failure,kind,provider,
                coalesce(artifact,preview,'') AS body, coalesce(thread_id,id) AS thread, goal AS title
         FROM tasks WHERE kind='chat' AND coalesce(thread_id,id)=? AND id<?
         ORDER BY id DESC LIMIT 30",
    )?;
    let mut rows = query
        .query_map([thread, before], record)?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    rows.reverse();
    Ok(rows)
}

pub fn context(
    tx: &Transaction<'_>,
    thread: i64,
    provider: &str,
    model: &str,
) -> rusqlite::Result<Option<Vec<Value>>> {
    // 旧版没有服务标识，仅允许原模型接续。后续以最近一次已绑定的服务为准。
    let allowed = tx
        .query_row(
            "SELECT CASE WHEN provider IS NULL THEN model=? ELSE provider=? END
         FROM tasks WHERE kind='chat' AND coalesce(thread_id,id)=? ORDER BY id DESC LIMIT 1",
            (model, provider, thread),
            |r| r.get::<_, bool>(0),
        )
        .optional()?;
    if allowed != Some(true) {
        return Ok(None);
    }
    let mut query = tx.prepare(
        "SELECT goal,artifact FROM tasks WHERE kind='chat' AND coalesce(thread_id,id)=?
         AND status='saved' ORDER BY id DESC LIMIT 12",
    )?;
    let mut rows = query.query([thread])?;
    let mut messages = Vec::new();
    let mut budget = 128 * 1024;
    while let Some(row) = rows.next()? {
        let question: String = row.get(0)?;
        let reply: String = row.get(1)?;
        let size = question.len() + reply.len();
        if size > budget {
            break;
        }
        budget -= size;
        messages.push(json!({"role":"assistant","content":reply}));
        messages.push(json!({"role":"user","content":question}));
    }
    messages.reverse();
    Ok(Some(messages))
}
