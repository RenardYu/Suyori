use rusqlite::{params, Transaction};
use serde_json::{json, Value};

const MAX_UNDO_RECORDS: i64 = 200;

pub struct UndoInput<'a> {
    pub task_id: Option<i64>,
    pub thread_id: Option<i64>,
    pub scope: &'a str,
    pub op: &'a str,
    pub path: &'a str,
    pub target_path: Option<&'a str>,
    pub backup_key: Option<&'a str>,
}

pub fn record(tx: &Transaction<'_>, input: UndoInput<'_>) -> rusqlite::Result<i64> {
    tx.execute(
        "INSERT INTO undo_records(task_id, thread_id, scope, op, path, target_path, backup_key, status)
         VALUES (?, ?, ?, ?, ?, ?, ?, 'available')",
        params![
            input.task_id,
            input.thread_id,
            input.scope,
            input.op,
            input.path,
            input.target_path,
            input.backup_key
        ],
    )?;
    let id = tx.last_insert_rowid();
    tx.execute(
        "DELETE FROM undo_records WHERE id NOT IN (
            SELECT id FROM undo_records ORDER BY id DESC LIMIT ?
        )",
        [MAX_UNDO_RECORDS],
    )?;
    Ok(id)
}

pub fn mark_undone(tx: &Transaction<'_>, id: i64) -> rusqlite::Result<bool> {
    Ok(tx.execute(
        "UPDATE undo_records SET status='undone' WHERE id=? AND status='available'",
        [id],
    )? == 1)
}

pub fn list(
    tx: &Transaction<'_>,
    thread_id: Option<i64>,
    limit: usize,
) -> rusqlite::Result<Vec<Value>> {
    let limit = limit.clamp(1, 100) as i64;
    let map_row = |r: &rusqlite::Row<'_>| -> rusqlite::Result<Value> {
        Ok(json!({
            "id": r.get::<_, i64>(0)?,
            "taskId": r.get::<_, Option<i64>>(1)?,
            "threadId": r.get::<_, Option<i64>>(2)?,
            "scope": r.get::<_, String>(3)?,
            "op": r.get::<_, String>(4)?,
            "path": r.get::<_, String>(5)?,
            "targetPath": r.get::<_, Option<String>>(6)?,
            "backupKey": r.get::<_, Option<String>>(7)?,
            "status": r.get::<_, String>(8)?,
            "created": r.get::<_, i64>(9)?,
        }))
    };
    if let Some(tid) = thread_id {
        let mut stmt = tx.prepare(
            "SELECT id, task_id, thread_id, scope, op, path, target_path, backup_key, status, created_at
             FROM undo_records WHERE thread_id=? ORDER BY id DESC LIMIT ?",
        )?;
        let rows = stmt
            .query_map((tid, limit), map_row)?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        Ok(rows)
    } else {
        let mut stmt = tx.prepare(
            "SELECT id, task_id, thread_id, scope, op, path, target_path, backup_key, status, created_at
             FROM undo_records ORDER BY id DESC LIMIT ?",
        )?;
        let rows = stmt
            .query_map([limit], map_row)?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        Ok(rows)
    }
}

pub fn clear_all(tx: &Transaction<'_>) -> rusqlite::Result<()> {
    tx.execute("DELETE FROM undo_records", [])?;
    Ok(())
}
