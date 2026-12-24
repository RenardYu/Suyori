use rusqlite::{params, OptionalExtension, Transaction};
use serde_json::{json, Value};

pub struct BuiltinSkill {
    pub name: &'static str,
    pub description: &'static str,
    pub triggers: &'static str,
    pub body: &'static str,
}

pub const BUILTIN_SKILLS: &[BuiltinSkill] = &[
    BuiltinSkill {
        name: "file-organizer",
        description: "按月份/类型批量整理下载或工作区文件，支持先规划后一键批量移动与撤销",
        triggers: "整理,归档,按月,按类型,分类文件",
        body: "1. 先用 list_files/search_files 盘点目标目录全部文件（注意检查 total 与 has_more）。\n2. 调用 update_plan 列出分类方案（按 YYYY-MM 或文件类型分组）。\n3. 优先使用单次 batch_file_ops 创建目标子目录并移动文件，严禁逐个循环调用 move_file 耗尽步数。\n4. 完成后报告移动统计并提示用户可通过底部按钮一键撤销。",
    },
    BuiltinSkill {
        name: "bill-receipt-summary",
        description: "从 PDF/CSV/截图/文档中提取账单与发票信息，用数据沙箱精确求和与分类汇总",
        triggers: "账单,发票,报销,开销,消费汇总",
        body: "1. 用 search_files 定位目标发票/账单文件，再用 read_document/read_text_file 抽取金额、日期、商户和类别。\n2. 将结构化条目传入 run_data_query 用 SQL 精确计算总金额、分类小计与最大支出，严禁心算。\n3. 输出清晰的 Markdown 汇总表，按需保存为 workspace 下的 Markdown/CSV 报表。",
    },
    BuiltinSkill {
        name: "meeting-to-calendar",
        description: "从会议纪要或日程截图提取待办与排期，并写入手机日历/提醒",
        triggers: "会议纪要,排期,加日历,设提醒,待办",
        body: "1. 若用户附带文档/截图或指向文件，先读取完整正文。\n2. 拆解时间、地点、参与人和行动项，必要时查 calendar_query 避开冲突。\n3. 确认时间无误后调用 calendar_create 或 set_alarm_timer 写入手机日程，并把待办清单写入工作区。",
    },
    BuiltinSkill {
        name: "storage-cleanup",
        description: "排查手机大文件、重复歌曲与冗余下载，给出安全清理建议（只建议，不静默删除）",
        triggers: "清理,瘦身,重复文件,重复歌,空间不足,大文件",
        body: "1. 并行调用 storage_breakdown 与 find_duplicates 定位占用最大的目录、文件和精确重复组。\n2. 统计可释放空间总量，优先列出明显的重复下载副本（如带 (1) 后缀或相同哈希）。\n3. 给出分级清理清单，除非用户明确指定路径，否则绝不擅自发起 delete_file。",
    },
];

pub fn valid_skill_name(name: &str) -> bool {
    let n = name.trim();
    !n.is_empty()
        && n.len() <= 48
        && n.chars()
            .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '-' || c == '_')
}

pub fn list(tx: &Transaction<'_>) -> rusqlite::Result<Vec<Value>> {
    let mut out = Vec::new();
    for s in BUILTIN_SKILLS {
        out.push(json!({
            "name": s.name,
            "description": s.description,
            "triggers": s.triggers,
            "builtin": true,
            "enabled": true,
        }));
    }
    let mut stmt = tx.prepare(
        "SELECT name, description, triggers, enabled, updated_at FROM skills ORDER BY updated_at DESC",
    )?;
    let custom = stmt
        .query_map([], |r| {
            Ok(json!({
                "name": r.get::<_, String>(0)?,
                "description": r.get::<_, String>(1)?,
                "triggers": r.get::<_, String>(2)?,
                "builtin": false,
                "enabled": r.get::<_, i64>(3)? != 0,
                "updated": r.get::<_, i64>(4)?,
            }))
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    out.extend(custom);
    Ok(out)
}

pub fn load(tx: &Transaction<'_>, name: &str) -> rusqlite::Result<Option<Value>> {
    let key = name.trim();
    if let Some(s) = BUILTIN_SKILLS.iter().find(|b| b.name == key) {
        return Ok(Some(json!({
            "name": s.name,
            "description": s.description,
            "builtin": true,
            "instructions": s.body,
        })));
    }
    tx.query_row(
        "SELECT name, description, body FROM skills WHERE name=? AND enabled=1",
        [key],
        |r| {
            Ok(json!({
                "name": r.get::<_, String>(0)?,
                "description": r.get::<_, String>(1)?,
                "builtin": false,
                "instructions": r.get::<_, String>(2)?,
            }))
        },
    )
    .optional()
}

pub fn upsert(
    tx: &Transaction<'_>,
    name: &str,
    description: &str,
    triggers: &str,
    body: &str,
) -> rusqlite::Result<bool> {
    let name = name.trim();
    let desc = description.trim();
    let body = body.trim();
    if !valid_skill_name(name)
        || BUILTIN_SKILLS.iter().any(|b| b.name == name)
        || desc.is_empty()
        || desc.chars().count() > 200
        || body.is_empty()
        || body.len() > 16384
    {
        return Ok(false);
    }
    tx.execute(
        "INSERT INTO skills(name, description, triggers, body, enabled, updated_at)
         VALUES (?, ?, ?, ?, 1, unixepoch())
         ON CONFLICT(name) DO UPDATE SET
           description=excluded.description,
           triggers=excluded.triggers,
           body=excluded.body,
           enabled=1,
           updated_at=unixepoch()",
        params![name, desc, triggers.trim(), body],
    )?;
    Ok(true)
}

pub fn delete(tx: &Transaction<'_>, name: &str) -> rusqlite::Result<bool> {
    Ok(tx.execute("DELETE FROM skills WHERE name=?", [name.trim()])? > 0)
}

/// 生成极简技能目录注入系统提示词，按需由 load_skill 拉取正文。
pub fn catalog_prompt_block(tx: &Transaction<'_>) -> rusqlite::Result<String> {
    let items = list(tx)?;
    let mut out = String::from("\n\nAvailable Skills (call load_skill(name) only when relevant):");
    for item in items {
        if item["enabled"].as_bool() != Some(true) {
            continue;
        }
        let name = item["name"].as_str().unwrap_or("");
        let desc = item["description"].as_str().unwrap_or("");
        out.push_str(&format!("\n- {name}: {desc}"));
    }
    Ok(out)
}
