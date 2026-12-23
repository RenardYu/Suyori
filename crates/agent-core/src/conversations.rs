use rusqlite::{OptionalExtension, Row, Transaction};
use serde_json::{json, Value};

fn record(r: &Row<'_>) -> rusqlite::Result<Value> {
    Ok(json!({
        "id": r.get::<_,i64>("id")?, "thread": r.get::<_,i64>("thread")?,
        "title": r.get::<_,String>("title")?, "goal": r.get::<_,String>("goal")?,
        "model": r.get::<_,String>("model")?, "status": r.get::<_,String>("status")?,
        "text": r.get::<_,String>("body")?, "created": r.get::<_,i64>("created_at")?,
        "failure": r.get::<_,Option<String>>("failure")?, "kind": r.get::<_,String>("kind")?,
        "activity": r.get::<_,Option<String>>("activity")?.and_then(|raw| serde_json::from_str::<Vec<Value>>(&raw).ok()).unwrap_or_default(),
        "options": r.get::<_,Option<String>>("options")?.and_then(|s| serde_json::from_str::<Vec<String>>(&s).ok()).unwrap_or_default(),
        "photoCount": r.get::<_,bool>("photo_count")?,
        "provider": r.get::<_,Option<String>>("provider")?
    }))
}

// 侧栏每个会话只取最新一轮，使用首问作标题。
pub fn recent(tx: &Transaction<'_>) -> rusqlite::Result<Vec<Value>> {
    let mut query = tx.prepare(
        "WITH recent AS (
           SELECT conversation AS thread, max(id) AS last_id
           FROM tasks GROUP BY conversation ORDER BY last_id DESC LIMIT 30
         )
         SELECT t.id,t.goal,t.model,t.status,t.created_at,t.failure,t.kind,t.provider,t.photo_count,t.options,t.activity,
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
        "SELECT id,goal,model,status,created_at,failure,kind,provider,photo_count,options,activity,
                coalesce(artifact,preview,'') AS body, conversation AS thread, goal AS title
         FROM tasks WHERE conversation=? AND id<?
         ORDER BY id DESC LIMIT 30",
    )?;
    let mut rows = query
        .query_map([thread, before], record)?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    rows.reverse();
    Ok(rows)
}

pub fn valid_thread(tx: &Transaction<'_>, thread: i64, kind: &str) -> rusqlite::Result<bool> {
    tx.query_row(
        "SELECT EXISTS(SELECT 1 FROM tasks WHERE id=? AND conversation=id AND kind=?)",
        (thread, kind),
        |r| r.get(0),
    )
}

// 仅在新一轮成功入库时替换当前待审稿，旧稿保留为只读预览，不能再审批。
pub fn replace_review(
    tx: &Transaction<'_>,
    thread: Option<i64>,
    replace: Option<i64>,
) -> rusqlite::Result<bool> {
    if let Some(id) = replace {
        return Ok(tx.execute(
            "UPDATE tasks SET preview=draft,draft=NULL,status='cancelled'
             WHERE id=? AND conversation=? AND kind='work' AND status='review'",
            (id, thread),
        )? == 1);
    }
    Ok(true)
}

pub fn context(
    tx: &Transaction<'_>,
    thread: i64,
    provider: &str,
    model: &str,
) -> rusqlite::Result<Option<Vec<Value>>> {
    // 只按联网轮次绑定服务，离线内容和本机相册统计永不参与云端上下文。
    let allowed = tx
        .query_row(
            "SELECT CASE WHEN provider IS NULL THEN model=? ELSE provider=? END
         FROM tasks WHERE conversation=? AND model<>'' ORDER BY id DESC LIMIT 1",
            (model, provider, thread),
            |r| r.get::<_, bool>(0),
        )
        .optional()?;
    if allowed == Some(false) {
        return Ok(None);
    }
    let mut query = tx.prepare(
        "SELECT goal,coalesce(artifact,draft) || coalesce(char(10) || options,'') FROM tasks WHERE conversation=? AND model<>''
         AND photo_count=0 AND status IN ('saved','review') ORDER BY id DESC LIMIT 12",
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
