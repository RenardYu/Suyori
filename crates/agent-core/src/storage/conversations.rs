use rusqlite::{OptionalExtension, Row, Transaction};
use serde_json::{json, Value};

/// 原始持久化会话轮次（单源事实）。模型上下文由 Harness 动态装配，不直接等同于原始表记录。
#[derive(Clone, Debug)]
pub struct StoredTurn {
    pub id: i64,
    pub goal: String,
    pub reply: String,
    pub activity_labels: Vec<String>,
}

fn record(r: &Row<'_>) -> rusqlite::Result<Value> {
    Ok(json!({
        "id": r.get::<_,i64>("id")?,
        "thread": r.get::<_,i64>("thread")?,
        "title": r.get::<_,String>("title")?,
        "goal": r.get::<_,String>("goal")?,
        "model": r.get::<_,String>("model")?,
        "status": r.get::<_,String>("status")?,
        "text": r.get::<_,String>("body")?,
        "created": r.get::<_,i64>("created_at")?,
        "failure": r.get::<_,Option<String>>("failure")?,
        "kind": r.get::<_,String>("kind")?,
        "activity": r.get::<_,Option<String>>("activity")?
            .and_then(|raw| serde_json::from_str::<Vec<Value>>(&raw).ok())
            .unwrap_or_default(),
        "options": r.get::<_,Option<String>>("options")?
            .and_then(|s| serde_json::from_str::<Vec<String>>(&s).ok())
            .unwrap_or_default(),
        "plan": r.get::<_,Option<String>>("plan_json")?
            .and_then(|s| serde_json::from_str::<Vec<Value>>(&s).ok())
            .unwrap_or_default(),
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
         SELECT t.id,t.goal,t.model,t.status,t.created_at,t.failure,t.kind,coalesce(t.provider_ext,t.provider) AS provider,t.photo_count,t.options,t.activity,t.plan_json,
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
        "SELECT id,goal,model,status,created_at,failure,kind,coalesce(provider_ext,provider) AS provider,photo_count,options,activity,plan_json,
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

pub fn thread_of(tx: &Transaction<'_>, id: i64) -> rusqlite::Result<Option<i64>> {
    tx.query_row("SELECT conversation FROM tasks WHERE id=?", [id], |r| {
        r.get(0)
    })
    .optional()
}

/// 读取同会话最近 12 轮有效联网问答（按时间升序返回），供 Harness 上下文管理器做预算与话题治理。
pub fn raw_turns(
    tx: &Transaction<'_>,
    thread: i64,
    provider: &str,
    model: &str,
) -> rusqlite::Result<Option<Vec<StoredTurn>>> {
    // 只按联网轮次绑定服务，离线内容和本机相册统计永不参与云端上下文。
    let allowed = tx
        .query_row(
            "SELECT CASE WHEN coalesce(provider_ext, provider) IS NULL THEN model=? ELSE coalesce(provider_ext, provider)=? END
             FROM tasks WHERE conversation=? AND model<>'' ORDER BY id DESC LIMIT 1",
            (model, provider, thread),
            |r| r.get::<_, bool>(0),
        )
        .optional()?;
    if allowed == Some(false) {
        return Ok(None);
    }
    let mut query = tx.prepare(
        "SELECT id, goal, coalesce(artifact,draft) || coalesce(char(10) || options,'') AS reply, activity
         FROM tasks WHERE conversation=? AND model<>''
         AND photo_count=0 AND status IN ('saved','review') ORDER BY id DESC LIMIT 12",
    )?;
    let mut rows = query.query([thread])?;
    let mut turns = Vec::new();
    while let Some(row) = rows.next()? {
        let activity_raw: Option<String> = row.get(3)?;
        let activity_labels = activity_raw
            .and_then(|raw| serde_json::from_str::<Vec<Value>>(&raw).ok())
            .map(|items| {
                items
                    .into_iter()
                    .filter_map(|item| item["label"].as_str().map(str::to_owned))
                    .collect::<Vec<_>>()
            })
            .unwrap_or_default();
        turns.push(StoredTurn {
            id: row.get(0)?,
            goal: row.get(1)?,
            reply: row.get(2)?,
            activity_labels,
        });
    }
    turns.reverse();
    Ok(Some(turns))
}

/// 导出诊断时用的最近任务元数据摘要（不含文件正文与密钥）。
pub fn summary_for_logs(
    tx: &Transaction<'_>,
    thread: Option<i64>,
    limit: usize,
) -> rusqlite::Result<Vec<Value>> {
    let limit = limit.clamp(1, 100) as i64;
    let map_row = |r: &Row<'_>| -> rusqlite::Result<Value> {
        let goal: String = r.get("goal")?;
        let text: String = r.get("body")?;
        let activity: Option<String> = r.get("activity")?;
        let step_count = activity
            .as_deref()
            .and_then(|raw| serde_json::from_str::<Vec<Value>>(raw).ok())
            .map(|v| v.len())
            .unwrap_or(0);
        Ok(json!({
            "id": r.get::<_, i64>("id")?,
            "thread": r.get::<_, i64>("thread")?,
            "created": r.get::<_, i64>("created_at")?,
            "provider": r.get::<_, Option<String>>("provider")?,
            "model": r.get::<_, String>("model")?,
            "status": r.get::<_, String>("status")?,
            "failure": r.get::<_, Option<String>>("failure")?,
            "goalBytes": goal.len(),
            "goalPreview": crate::harness::telemetry::preview(&goal, 90),
            "replyBytes": text.len(),
            "steps": step_count,
        }))
    };
    let mut out = if let Some(tid) = thread {
        let mut stmt = tx.prepare(
            "SELECT id, conversation AS thread, created_at, coalesce(provider_ext, provider) AS provider, model, status, failure, goal,
                    coalesce(draft,artifact,preview,'') AS body, activity
             FROM tasks WHERE conversation=? ORDER BY id DESC LIMIT ?",
        )?;
        let collected = stmt
            .query_map((tid, limit), map_row)?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        collected
    } else {
        let mut stmt = tx.prepare(
            "SELECT id, conversation AS thread, created_at, coalesce(provider_ext, provider) AS provider, model, status, failure, goal,
                    coalesce(draft,artifact,preview,'') AS body, activity
             FROM tasks ORDER BY id DESC LIMIT ?",
        )?;
        let collected = stmt
            .query_map([limit], map_row)?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        collected
    };
    out.reverse();
    Ok(out)
}
