use rusqlite::{params, Connection, Transaction};

#[derive(Clone)]
struct Migration {
    name: &'static str,
    digest: &'static str,
    sql: &'static str,
}

const SCRIPTS: &[Migration] = include!(concat!(env!("OUT_DIR"), "/migrations.rs"));
const INVALID: &str = "数据库结构或迁移记录不匹配，已停止写入";
const FAILED: &str = "数据库升级失败，已保留原库，请检查存储空间后重试";

fn objects(db: &Connection) -> rusqlite::Result<Vec<(String, String)>> {
    let mut query = db.prepare(
        "SELECT name, sql FROM sqlite_schema WHERE name NOT GLOB 'sqlite_*' ORDER BY name",
    )?;
    let rows = query.query_map([], |row| Ok((row.get(0)?, row.get(1)?)))?;
    rows.collect()
}

fn validate_history(tx: &Transaction<'_>, applied: &[Migration]) -> rusqlite::Result<bool> {
    let mut stmt =
        tx.prepare("SELECT version, script, sha256 FROM schema_migrations ORDER BY version")?;
    let mut rows = stmt.query([])?;
    for (index, migration) in applied.iter().enumerate() {
        let Some(row) = rows.next()? else {
            return Ok(false);
        };
        if row.get::<_, usize>(0)? != index + 1
            || row.get::<_, String>(1)? != migration.name
            || row.get::<_, String>(2)? != migration.digest
        {
            return Ok(false);
        }
    }
    Ok(rows.next()?.is_none())
}

// 调用方已取得写事务，版本读取、全部增量和历史登记一起提交或回滚。
pub fn migrate(tx: &Transaction<'_>) -> Result<(), &'static str> {
    upgrade(tx, SCRIPTS)
}

fn upgrade(tx: &Transaction<'_>, scripts: &[Migration]) -> Result<(), &'static str> {
    let version: i64 = tx
        .pragma_query_value(None, "user_version", |r| r.get(0))
        .map_err(|_| INVALID)?;
    let current = usize::try_from(version).map_err(|_| INVALID)?;
    if current > scripts.len() {
        return Err("数据库来自更高版本，请更新 Suyori 后再打开");
    }

    // V1 尚无历史表，仅在旧表和唯一索引与出厂结构相同时接管。
    if current < 2 {
        let baseline = Connection::open_in_memory().map_err(|_| FAILED)?;
        if current == 1 {
            baseline.execute_batch(scripts[0].sql).map_err(|_| FAILED)?;
        }
        if objects(tx).map_err(|_| INVALID)? != objects(&baseline).map_err(|_| FAILED)? {
            return Err(INVALID);
        }
    } else if !validate_history(tx, &scripts[..current]).map_err(|_| INVALID)? {
        return Err(INVALID);
    }
    if current == scripts.len() {
        return Ok(());
    }

    for migration in &scripts[current..] {
        tx.execute_batch(migration.sql).map_err(|_| FAILED)?;
    }
    // 历史表从 V2 开始存在，首次升级需同时登记 V1。
    let recorded = if current < 2 { 0 } else { current };
    for (index, migration) in scripts.iter().enumerate().skip(recorded) {
        tx.execute(
            "INSERT INTO schema_migrations(version, script, sha256) VALUES (?, ?, ?)",
            params![index + 1, migration.name, migration.digest],
        )
        .map_err(|_| FAILED)?;
    }
    if !validate_history(tx, scripts).map_err(|_| FAILED)? {
        return Err(FAILED);
    }
    tx.pragma_update(None, "user_version", scripts.len())
        .map_err(|_| FAILED)
}

#[cfg(test)]
mod tests {
    use super::*;
    use rusqlite::TransactionBehavior;

    fn run(db: &mut Connection, scripts: &[Migration]) -> Result<(), &'static str> {
        let tx = db
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .unwrap();
        upgrade(&tx, scripts)?;
        tx.commit().unwrap();
        Ok(())
    }

    fn version(db: &Connection) -> usize {
        db.pragma_query_value(None, "user_version", |row| row.get(0))
            .unwrap()
    }

    #[test]
    fn empty_and_legacy_converge_without_replaying_history() {
        let mut fresh = Connection::open_in_memory().unwrap();
        run(&mut fresh, SCRIPTS).unwrap();
        let mut old = Connection::open_in_memory().unwrap();
        old.execute_batch(SCRIPTS[0].sql).unwrap();
        old.execute_batch(
            "INSERT INTO tasks(goal, model, status, draft) VALUES ('保留', '', 'review', '旧草稿')",
        )
        .unwrap();
        run(&mut old, SCRIPTS).unwrap();
        assert_eq!(objects(&fresh).unwrap(), objects(&old).unwrap());
        assert_eq!(version(&old), SCRIPTS.len());
        let changes = old.total_changes();
        run(&mut old, SCRIPTS).unwrap();
        assert_eq!(old.total_changes(), changes);
        assert_eq!(
            old.query_row("SELECT draft FROM tasks WHERE id=1", [], |r| r
                .get::<_, String>(0))
                .unwrap(),
            "旧草稿"
        );
    }

    #[test]
    fn version_two_keeps_history_without_inventing_failure_reasons() {
        let mut db = Connection::open_in_memory().unwrap();
        run(&mut db, &SCRIPTS[..2]).unwrap();
        db.execute_batch(
            "INSERT INTO tasks(goal,model,status) VALUES ('历史','gpt-6.2-sol','failed')",
        )
        .unwrap();
        run(&mut db, SCRIPTS).unwrap();
        let row: (String, Option<String>) = db
            .query_row("SELECT goal,failure FROM tasks", [], |r| {
                Ok((r.get(0)?, r.get(1)?))
            })
            .unwrap();
        assert_eq!(row, ("历史".into(), None));
    }

    #[test]
    fn invalid_history_and_unknown_schemas_are_never_reset() {
        for edit in [
            "UPDATE schema_migrations SET sha256=printf('%064d', 0) WHERE version=1",
            "DELETE FROM schema_migrations WHERE version=2",
            "UPDATE schema_migrations SET script='unknown.sql' WHERE version=1",
            "PRAGMA user_version=9999",
            "PRAGMA user_version=0",
        ] {
            let mut db = Connection::open_in_memory().unwrap();
            run(&mut db, SCRIPTS).unwrap();
            db.execute_batch(edit).unwrap();
            let before = (version(&db), db.total_changes());
            assert!(run(&mut db, SCRIPTS).is_err());
            assert_eq!((version(&db), db.total_changes()), before);
        }
        let mut old = Connection::open_in_memory().unwrap();
        old.execute_batch(SCRIPTS[0].sql).unwrap();
        old.execute_batch("DROP INDEX one_active").unwrap();
        assert_eq!(run(&mut old, SCRIPTS), Err(INVALID));
        assert_eq!(version(&old), 1);
    }

    #[test]
    fn later_failure_rolls_back_all_pending_versions_and_data() {
        let mut db = Connection::open_in_memory().unwrap();
        db.execute_batch(SCRIPTS[0].sql).unwrap();
        db.execute_batch("INSERT INTO tasks(goal,model,status) VALUES ('旧记录','','cancelled')")
            .unwrap();
        let before = objects(&db).unwrap();
        let mut steps = SCRIPTS.to_vec();
        steps.push(Migration {
            name: "broken.sql",
            digest: "unused",
            sql: "DELETE FROM tasks; CREATE TABLE partial(id); INSERT INTO missing VALUES (1);",
        });
        assert_eq!(run(&mut db, &steps), Err(FAILED));
        assert_eq!(objects(&db).unwrap(), before);
        assert_eq!(version(&db), 1);
        assert_eq!(
            db.query_row("SELECT goal FROM tasks", [], |r| r.get::<_, String>(0))
                .unwrap(),
            "旧记录"
        );
        run(&mut db, SCRIPTS).unwrap();
    }

    #[test]
    fn v4_chats_remain_separate_and_resumable_with_original_model() {
        let mut db = Connection::open_in_memory().unwrap();
        run(&mut db, &SCRIPTS[..4]).unwrap();
        db.execute_batch("INSERT INTO tasks(kind,goal,model,status,artifact)
          VALUES ('chat','你好','example','saved','第一条'),('chat','你好','example','saved','第二条')").unwrap();
        run(&mut db, SCRIPTS).unwrap();
        let tx = db.transaction().unwrap();
        let recent = crate::storage::conversations::recent(&tx).unwrap();
        assert_eq!(recent.len(), 2);
        assert_ne!(recent[0]["thread"], recent[1]["thread"]);
        let history = crate::storage::conversations::raw_turns(&tx, 1, "openai", "example")
            .unwrap()
            .unwrap();
        assert_eq!(history.len(), 1);
        assert_eq!(history[0].reply, "第一条");
        assert!(
            crate::storage::conversations::raw_turns(&tx, 1, "openai", "other")
                .unwrap()
                .is_none()
        );
    }
}
