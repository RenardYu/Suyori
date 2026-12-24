use rusqlite::{params_from_iter, types::Value as SqlValue, Connection};
use serde_json::{json, Value};
use std::collections::BTreeSet;

const MAX_INPUT_ROWS: usize = 2000;
const MAX_OUTPUT_ROWS: usize = 200;
const MAX_COLUMNS: usize = 40;

fn valid_ident(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 64
        && name.chars().all(|c| c.is_ascii_alphanumeric() || c == '_')
        && !name.starts_with(|c: char| c.is_ascii_digit())
}

fn is_safe_select(sql: &str) -> bool {
    let trimmed = sql.trim();
    if trimmed.is_empty() || trimmed.len() > 4096 {
        return false;
    }
    // 禁止多语句、注释绕过和任何写/系统指令。
    if trimmed.contains(';') || trimmed.contains("--") || trimmed.contains("/*") {
        return false;
    }
    let upper = trimmed.to_ascii_uppercase();
    if !(upper.starts_with("SELECT ") || upper.starts_with("WITH ")) {
        return false;
    }
    for forbidden in [
        "INSERT ",
        "UPDATE ",
        "DELETE ",
        "DROP ",
        "ALTER ",
        "CREATE ",
        "ATTACH ",
        "DETACH ",
        "PRAGMA ",
        "VACUUM",
        "REPLACE ",
        "LOAD_EXTENSION",
    ] {
        if upper.contains(forbidden) {
            return false;
        }
    }
    true
}

/// 零权限内存 SQLite 数据计算沙箱：仅对传入的 JSON 行数组执行只读 SELECT 聚合/筛选/排序/去重。
pub fn run_data_query(rows: &[Value], sql: &str) -> Result<Value, &'static str> {
    if rows.is_empty() || rows.len() > MAX_INPUT_ROWS {
        return Err("数据行数需在 1 至 2000 之间");
    }
    if !is_safe_select(sql) {
        return Err("仅支持单条只读 SELECT / WITH 查询语句");
    }

    let mut col_set = BTreeSet::new();
    for row in rows {
        let Some(obj) = row.as_object() else {
            return Err("rows 的每一项必须是 JSON 对象");
        };
        for key in obj.keys() {
            if !valid_ident(key) {
                return Err("字段名仅支持字母、数字与下划线，且不能以数字开头");
            }
            col_set.insert(key.clone());
            if col_set.len() > MAX_COLUMNS {
                return Err("列数不能超过 40");
            }
        }
    }
    if col_set.is_empty() {
        return Err("rows 至少包含一列");
    }
    let cols: Vec<String> = col_set.into_iter().collect();

    let conn = Connection::open_in_memory().map_err(|_| "沙箱初始化失败")?;
    // 关闭磁盘/扩展能力，限制执行范围。
    let _ = conn.execute_batch("PRAGMA query_only = OFF; PRAGMA temp_store = MEMORY;");
    let col_defs = cols
        .iter()
        .map(|c| format!("\"{c}\""))
        .collect::<Vec<_>>()
        .join(", ");
    let create_sql = format!("CREATE TABLE data ({col_defs})");
    conn.execute(&create_sql, []).map_err(|_| "沙箱建表失败")?;

    let placeholders = vec!["?"; cols.len()].join(", ");
    let insert_sql = format!("INSERT INTO data ({col_defs}) VALUES ({placeholders})");
    {
        let mut stmt = conn.prepare(&insert_sql).map_err(|_| "沙箱写入准备失败")?;
        for row in rows {
            let obj = row.as_object().unwrap();
            let vals: Vec<SqlValue> = cols
                .iter()
                .map(|c| match obj.get(c) {
                    None | Some(Value::Null) => SqlValue::Null,
                    Some(Value::Bool(b)) => SqlValue::Integer(i64::from(*b)),
                    Some(Value::Number(n)) => {
                        if let Some(i) = n.as_i64() {
                            SqlValue::Integer(i)
                        } else if let Some(f) = n.as_f64() {
                            SqlValue::Real(f)
                        } else {
                            SqlValue::Text(n.to_string())
                        }
                    }
                    Some(Value::String(s)) => SqlValue::Text(s.clone()),
                    Some(other) => SqlValue::Text(other.to_string()),
                })
                .collect();
            stmt.execute(params_from_iter(vals))
                .map_err(|_| "沙箱写入行失败")?;
        }
    }
    let _ = conn.execute_batch("PRAGMA query_only = ON;");

    let mut stmt = conn
        .prepare(sql)
        .map_err(|_| "SQL 语法无效或引用了不存在的列")?;
    let out_cols: Vec<String> = stmt.column_names().into_iter().map(str::to_owned).collect();
    let mut query_rows = stmt.query([]).map_err(|_| "SQL 查询执行失败")?;
    let mut out_rows = Vec::new();
    let mut truncated = false;
    while let Some(r) = query_rows.next().map_err(|_| "读取查询结果失败")? {
        if out_rows.len() >= MAX_OUTPUT_ROWS {
            truncated = true;
            break;
        }
        let mut obj = serde_json::Map::new();
        for (idx, col) in out_cols.iter().enumerate() {
            let v = match r.get_ref(idx).map_err(|_| "读取列值失败")? {
                rusqlite::types::ValueRef::Null => Value::Null,
                rusqlite::types::ValueRef::Integer(i) => json!(i),
                rusqlite::types::ValueRef::Real(f) => json!(f),
                rusqlite::types::ValueRef::Text(b) => {
                    json!(String::from_utf8_lossy(b).into_owned())
                }
                rusqlite::types::ValueRef::Blob(b) => json!(format!("<{} bytes>", b.len())),
            };
            obj.insert(col.clone(), v);
        }
        out_rows.push(Value::Object(obj));
    }

    Ok(json!({
        "columns": out_cols,
        "row_count": out_rows.len(),
        "truncated": truncated,
        "rows": out_rows,
    }))
}
