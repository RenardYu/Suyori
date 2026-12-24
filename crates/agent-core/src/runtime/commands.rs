use crate::harness::{self, context, gui_guard, mcp, sandbox, session, skills, telemetry};
use crate::protocol::{provider, stream};
use crate::runtime::messages;
use crate::storage::{conversations, diagnostics, memory, migrations, undo};
use rusqlite::{Connection, TransactionBehavior};
use serde::Deserialize;
use serde_json::{json, Value};

#[derive(Deserialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
enum Command {
    List {},
    Start(messages::Start),
    PhotoCount(messages::PhotoCount),
    Progress {
        id: i64,
        index: usize,
        text: String,
        label: String,
    },
    SearchResult {
        id: i64,
        photos: bool,
        status: harness::SearchStatus,
        count: usize,
        partial: bool,
    },
    FileResult {
        id: i64,
        name: String,
        status: harness::FileStatus,
    },
    History {
        thread: i64,
        before: i64,
    },
    Event {
        id: i64,
        seq: u32,
        frame: String,
    },
    Complete {
        id: i64,
        response: Value,
        failure: Option<provider::Failure>,
    },
    Approve {
        id: i64,
    },
    Cancel {
        id: i64,
    },
    Clear {},
    LogEvent {
        #[serde(default)]
        thread: Option<i64>,
        #[serde(default)]
        task: Option<i64>,
        category: String,
        #[serde(default = "default_level")]
        level: String,
        summary: String,
        #[serde(default)]
        detail: Value,
    },
    ExportLogs {
        #[serde(default)]
        thread: Option<i64>,
        #[serde(default = "default_log_limit")]
        limit: usize,
    },
    SetPlan {
        id: i64,
        steps: Vec<Value>,
    },
    RecordUndo {
        #[serde(default)]
        task: Option<i64>,
        #[serde(default)]
        thread: Option<i64>,
        scope: String,
        action: String,
        path: String,
        #[serde(default)]
        target_path: Option<String>,
        #[serde(default)]
        backup_key: Option<String>,
    },
    MarkUndone {
        id: i64,
    },
    ListUndo {
        #[serde(default)]
        thread: Option<i64>,
        #[serde(default = "default_undo_limit")]
        limit: usize,
    },
    ListMemories {},
    UpsertMemory {
        key: String,
        content: String,
        #[serde(default = "default_mem_kind")]
        kind: String,
        #[serde(default)]
        thread: Option<i64>,
    },
    DeleteMemory {
        key: String,
    },
    CompactThread {
        thread: i64,
        #[serde(default)]
        summary: Option<String>,
    },
    ContextStats {
        thread: i64,
    },
    ListSkills {},
    LoadSkill {
        name: String,
    },
    UpsertSkill {
        name: String,
        description: String,
        #[serde(default)]
        triggers: String,
        body: String,
    },
    DeleteSkill {
        name: String,
    },
    ListMcpServers {},
    UpsertMcpServer {
        name: String,
        url: String,
        #[serde(default = "default_true")]
        enabled: bool,
        #[serde(default)]
        tools: Value,
    },
    DeleteMcpServer {
        name: String,
    },
}

fn default_mem_kind() -> String {
    "user_rule".into()
}

fn default_true() -> bool {
    true
}

fn default_level() -> String {
    "info".into()
}

fn default_log_limit() -> usize {
    300
}

fn default_undo_limit() -> usize {
    50
}

fn apply(db: &mut Connection, command: Command) -> rusqlite::Result<Value> {
    let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
    if let Err(message) = migrations::migrate(&tx) {
        return Ok(json!({"error": message}));
    }
    let mut request = None;
    let mut api = None;
    let changed = match command {
        Command::List {} => 1,
        Command::Progress {
            id,
            index,
            text,
            label,
        } => {
            // 每次工具调用记一行，另留一行给相册查找等直接结束的操作。
            if index > harness::AGENT_STEPS
                || text.len() > 65536
                || label.is_empty()
                || label.len() > 1024
                || label.chars().any(char::is_control)
            {
                return Ok(json!({"error": "操作记录无效"}));
            }
            let rows = tx.execute(
                "UPDATE tasks SET activity=json_insert(coalesce(activity,'[]'),'$[#]',json_object('text',?,'label',?))
                WHERE id=? AND status='planning' AND agent=1 AND json_array_length(coalesce(activity,'[]'))=?",
                rusqlite::params![text, label, id, index],
            )?;
            if rows != 1 {
                return Ok(json!({"error": "任务状态已变化"}));
            }
            let thread_id = conversations::thread_of(&tx, id)?;
            let _ = diagnostics::record(
                &tx,
                thread_id,
                Some(id),
                "tool",
                "info",
                &label,
                json!({"stepIndex": index}),
            );
            tx.commit()?;
            return Ok(json!({"v": 1, "recorded": true}));
        }
        Command::SearchResult {
            id,
            photos,
            status,
            count,
            partial,
        } => {
            let thread_id = conversations::thread_of(&tx, id)?;
            let rows = harness::finish_search(&tx, id, photos, status, count, partial)?;
            if rows == 1 {
                let _ = diagnostics::record(
                    &tx,
                    thread_id,
                    Some(id),
                    "photo_search",
                    "info",
                    &format!("相册流程结束 (count={count}, partial={partial})"),
                    json!({"photos": photos, "count": count, "partial": partial}),
                );
            }
            rows
        }
        Command::FileResult { id, name, status } => harness::finish_file(&tx, id, &name, status)?,
        Command::History { thread, before } => {
            let tasks = conversations::earlier(&tx, thread, before)?;
            tx.commit()?;
            return Ok(json!({"v": 1, "tasks": tasks}));
        }
        Command::PhotoCount(count) => match count.record(&tx)? {
            Ok(()) => 1,
            Err(message) => return Ok(json!({"error": message})),
        },
        Command::Start(start) => {
            let result = match messages::submit(&tx, start)? {
                Ok(submission) => submission,
                Err(message) => return Ok(json!({"error": message})),
            };
            if let Some((route, body)) = result {
                api = Some(route);
                request = Some(body);
            }
            1
        }
        Command::Event { id, seq, frame } => {
            let reply = stream::receive(&tx, id, seq, &frame)?;
            tx.commit()?;
            return Ok(reply);
        }
        Command::Complete {
            id,
            response,
            failure,
        } => messages::complete(&tx, id, &response, failure)?,
        Command::Approve { id } => {
            // 直接提交已审阅内容，调用者不能在确认时替换参数。
            tx.execute(
                "UPDATE tasks SET artifact=draft, draft=NULL, status='saved'
                 WHERE id=? AND status='review'",
                [id],
            )?
        }
        Command::Cancel { id } => {
            let thread_id = conversations::thread_of(&tx, id)?;
            let rows = tx.execute(
                "UPDATE tasks SET draft=NULL, preview=NULL, stream_state=NULL, status='cancelled'
                 WHERE id=? AND status IN ('planning','review')",
                [id],
            )?;
            if rows == 1 {
                let _ = diagnostics::record(
                    &tx,
                    thread_id,
                    Some(id),
                    "turn",
                    "warn",
                    "用户取消了当前任务",
                    json!({}),
                );
            }
            rows
        }
        Command::Clear {} => {
            // 清空时，未完成的追问独立保留，不再引用已删除的首轮。
            tx.execute(
                "UPDATE tasks SET thread_id=NULL, work_thread=NULL WHERE status IN ('planning','review')",
                [],
            )?;
            tx.execute(
                "DELETE FROM tasks WHERE status IN ('saved','failed','cancelled')",
                [],
            )?;
            diagnostics::clear_old(&tx)?;
            undo::clear_all(&tx)?;
            memory::clear_compactions(&tx)?;
            1
        }
        Command::LogEvent {
            thread,
            task,
            category,
            level,
            summary,
            detail,
        } => {
            if category.trim().is_empty() || summary.trim().is_empty() {
                return Ok(json!({"error": "日志内容无效"}));
            }
            let resolved_thread = match (thread, task) {
                (Some(t), _) => Some(t),
                (None, Some(id)) => conversations::thread_of(&tx, id)?,
                (None, None) => None,
            };
            let normalized_level = match level.as_str() {
                "debug" | "info" | "warn" | "error" => level.as_str(),
                _ => "info",
            };
            diagnostics::record(
                &tx,
                resolved_thread,
                task,
                &category,
                normalized_level,
                &summary,
                if detail.is_null() { json!({}) } else { detail },
            )?;
            tx.commit()?;
            return Ok(json!({"v": 1, "recorded": true}));
        }
        Command::ExportLogs { thread, limit } => {
            let events = diagnostics::query(&tx, thread, limit)?;
            let tasks = conversations::summary_for_logs(&tx, thread, 50)?;
            let report = telemetry::format_export_report(thread, &tasks, &events);
            tx.commit()?;
            return Ok(json!({
                "v": 1,
                "report": report,
                "events": events,
                "tasks": tasks,
            }));
        }
        Command::SetPlan { id, steps } => {
            if steps.is_empty() || steps.len() > 12 {
                return Ok(json!({"error": "计划步骤数量无效"}));
            }
            let encoded = json!(steps).to_string();
            if encoded.len() > 8192 {
                return Ok(json!({"error": "计划内容过长"}));
            }
            let rows = tx.execute(
                "UPDATE tasks SET plan_json=? WHERE id=? AND status='planning' AND agent=1",
                rusqlite::params![encoded, id],
            )?;
            if rows != 1 {
                return Ok(json!({"error": "任务状态已变化"}));
            }
            tx.commit()?;
            return Ok(json!({"v": 1, "recorded": true}));
        }
        Command::RecordUndo {
            task,
            thread,
            scope,
            action,
            path,
            target_path,
            backup_key,
        } => {
            let resolved_thread = match (thread, task) {
                (Some(t), _) => Some(t),
                (None, Some(id)) => conversations::thread_of(&tx, id)?,
                (None, None) => None,
            };
            let undo_id = undo::record(
                &tx,
                undo::UndoInput {
                    task_id: task,
                    thread_id: resolved_thread,
                    scope: &scope,
                    op: &action,
                    path: &path,
                    target_path: target_path.as_deref(),
                    backup_key: backup_key.as_deref(),
                },
            )?;
            tx.commit()?;
            return Ok(json!({"v": 1, "id": undo_id}));
        }
        Command::MarkUndone { id } => {
            let updated = undo::mark_undone(&tx, id)?;
            tx.commit()?;
            return Ok(json!({"v": 1, "undone": updated}));
        }
        Command::ListUndo { thread, limit } => {
            let items = undo::list(&tx, thread, limit)?;
            tx.commit()?;
            return Ok(json!({"v": 1, "items": items}));
        }
        Command::ListMemories {} => {
            let items = memory::list(&tx)?;
            tx.commit()?;
            return Ok(json!({"v": 1, "items": items}));
        }
        Command::UpsertMemory {
            key,
            content,
            kind,
            thread,
        } => {
            let ok = memory::upsert(&tx, &kind, &key, &content, thread)?;
            if !ok {
                return Ok(json!({"error": "记忆键或内容无效"}));
            }
            let items = memory::list(&tx)?;
            tx.commit()?;
            return Ok(json!({"v": 1, "saved": true, "items": items}));
        }
        Command::DeleteMemory { key } => {
            let deleted = memory::delete(&tx, &key)?;
            let items = memory::list(&tx)?;
            tx.commit()?;
            return Ok(json!({"v": 1, "deleted": deleted, "items": items}));
        }
        Command::CompactThread { thread, summary } => {
            let mut stmt = tx.prepare(
                "SELECT id, goal, coalesce(artifact,draft) || coalesce(char(10) || options,'') AS reply, activity
                 FROM tasks WHERE conversation=? AND model<>'' AND photo_count=0 AND status IN ('saved','review')
                 ORDER BY id ASC",
            )?;
            let turns: Vec<conversations::StoredTurn> = stmt
                .query_map([thread], |r| {
                    Ok(conversations::StoredTurn {
                        id: r.get(0)?,
                        goal: r.get(1)?,
                        reply: r.get(2)?,
                        activity_labels: Vec::new(),
                    })
                })?
                .collect::<rusqlite::Result<Vec<_>>>()?;
            drop(stmt);
            let Some(last) = turns.last() else {
                return Ok(json!({"error": "当前会话没有可压缩的历史记录"}));
            };
            let text = summary
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned)
                .unwrap_or_else(|| context::build_extractive_summary(&turns));
            memory::save_compaction(&tx, thread, last.id, &text, turns.len())?;
            let _ = diagnostics::record(
                &tx,
                Some(thread),
                None,
                "context",
                "info",
                &format!("已压缩会话前 {} 轮上下文", turns.len()),
                json!({"coveredTurns": turns.len(), "summaryBytes": text.len()}),
            );
            tx.commit()?;
            return Ok(json!({
                "v": 1,
                "compacted": true,
                "coveredTurns": turns.len(),
                "summaryBytes": text.len(),
            }));
        }
        Command::ContextStats { thread } => {
            let mut stmt = tx.prepare(
                "SELECT id, length(goal) + length(coalesce(artifact,draft,''))
                 FROM tasks WHERE conversation=? AND model<>'' AND photo_count=0 AND status IN ('saved','review')
                 ORDER BY id ASC",
            )?;
            let rows: Vec<(i64, usize)> = stmt
                .query_map([thread], |r| {
                    Ok((r.get(0)?, usize::try_from(r.get::<_, i64>(1)?).unwrap_or(0)))
                })?
                .collect::<rusqlite::Result<Vec<_>>>()?;
            drop(stmt);
            let comp = memory::latest_compaction(&tx, thread)?;
            let up_to = comp.as_ref().map_or(0, |c| c.up_to_task_id);
            let active_bytes: usize = rows
                .iter()
                .filter(|(id, _)| *id > up_to)
                .map(|(_, b)| *b)
                .sum::<usize>()
                + comp.as_ref().map_or(0, |c| c.summary.len());
            let ratio = (active_bytes as f64 / context::TOTAL_CONTEXT_BUDGET as f64).min(1.0);
            tx.commit()?;
            return Ok(json!({
                "v": 1,
                "rawTurns": rows.len(),
                "activeBytes": active_bytes,
                "budgetBytes": context::TOTAL_CONTEXT_BUDGET,
                "usageRatio": ratio,
                "hasCompaction": comp.is_some(),
                "compactRecommended": ratio >= 0.65,
            }));
        }
        Command::ListSkills {} => {
            let items = skills::list(&tx)?;
            tx.commit()?;
            return Ok(json!({"v": 1, "items": items}));
        }
        Command::LoadSkill { name } => {
            let skill = skills::load(&tx, &name)?;
            tx.commit()?;
            return match skill {
                Some(s) => Ok(json!({"v": 1, "skill": s})),
                None => Ok(json!({"error": "未找到该技能"})),
            };
        }
        Command::UpsertSkill {
            name,
            description,
            triggers,
            body,
        } => {
            if !skills::upsert(&tx, &name, &description, &triggers, &body)? {
                return Ok(json!({"error": "技能名称或内容无效（不可覆盖内置技能）"}));
            }
            let items = skills::list(&tx)?;
            tx.commit()?;
            return Ok(json!({"v": 1, "saved": true, "items": items}));
        }
        Command::DeleteSkill { name } => {
            let deleted = skills::delete(&tx, &name)?;
            let items = skills::list(&tx)?;
            tx.commit()?;
            return Ok(json!({"v": 1, "deleted": deleted, "items": items}));
        }
        Command::ListMcpServers {} => {
            let items = mcp::list_servers(&tx)?;
            tx.commit()?;
            return Ok(json!({"v": 1, "items": items}));
        }
        Command::UpsertMcpServer {
            name,
            url,
            enabled,
            tools,
        } => {
            if !mcp::upsert_server(&tx, &name, &url, enabled, &tools)? {
                return Ok(json!({"error": "MCP 服务名称或公网 HTTPS 地址无效"}));
            }
            let items = mcp::list_servers(&tx)?;
            tx.commit()?;
            return Ok(json!({"v": 1, "saved": true, "items": items}));
        }
        Command::DeleteMcpServer { name } => {
            let deleted = mcp::delete_server(&tx, &name)?;
            let items = mcp::list_servers(&tx)?;
            tx.commit()?;
            return Ok(json!({"v": 1, "deleted": deleted, "items": items}));
        }
    };
    if changed != 1 {
        return Ok(json!({"error": "任务状态已变化，请检查当前任务"}));
    }
    let tasks = conversations::recent(&tx)?;
    tx.commit()?;
    Ok(json!({"v": 1, "tasks": tasks, "request": request, "api": api}))
}

pub fn dispatch(path: &str, input: &str) -> String {
    let error = |message| json!({"error": message}).to_string();
    // harness_append 会携带单轮请求体，给予 4 MiB 安全上限。
    if input.len() > 4_194_304 {
        return error("请求过大");
    }
    let Ok(Value::Object(mut data)) = serde_json::from_str::<Value>(input) else {
        return error("请求格式错误");
    };
    if data.remove("v") != Some(json!(1)) {
        return error("协议版本不匹配");
    }
    match data.get("op").and_then(Value::as_str) {
        Some("agent_frame") => {
            data.remove("op");
            return serde_json::from_value::<stream::Frame>(Value::Object(data))
                .ok()
                .and_then(stream::Frame::decode)
                .map(|event| event.to_string())
                .unwrap_or_else(|| error("模型流式响应无效"));
        }
        Some("inspect") => {
            if data.len() != 3 {
                return error("指令格式错误");
            }
            return data
                .get("api")
                .and_then(Value::as_str)
                .and_then(|api| harness::inspect(api, data.get("response")?))
                .map(|step| step.to_string())
                .unwrap_or_else(|| error("模型回复或操作格式无效"));
        }
        Some("harness_step") => {
            data.remove("op");
            return serde_json::from_value::<session::StepInput>(Value::Object(data))
                .ok()
                .and_then(session::step)
                .map(|step| step.to_string())
                .unwrap_or_else(|| error("模型回复或操作格式无效"));
        }
        Some("harness_append") => {
            data.remove("op");
            return serde_json::from_value::<session::AppendInput>(Value::Object(data))
                .ok()
                .and_then(session::append_tool_result)
                .map(|out| out.to_string())
                .unwrap_or_else(|| error("工具回执拼装失败"));
        }
        Some("harness_append_batch") => {
            data.remove("op");
            return serde_json::from_value::<session::AppendBatchInput>(Value::Object(data))
                .ok()
                .and_then(session::append_batch)
                .map(|out| out.to_string())
                .unwrap_or_else(|| error("批次工具回执拼装失败"));
        }
        Some("run_data_query") => {
            let rows_raw = data.get("rows_json").and_then(Value::as_str).unwrap_or("");
            let sql = data.get("sql").and_then(Value::as_str).unwrap_or("");
            let Ok(Value::Array(rows)) = serde_json::from_str::<Value>(rows_raw) else {
                return error("rows_json 必须是合法的 JSON 对象数组");
            };
            return match sandbox::run_data_query(&rows, sql) {
                Ok(out) => out.to_string(),
                Err(msg) => error(msg),
            };
        }
        Some("tool_catalog") => {
            // 宿主读取注册表元数据（副作用、并发、Plan Mode、确认级别），与模型可见工具保持一致。
            let platform = match data.get("platform").and_then(Value::as_str) {
                Some("ios") => crate::protocol::provider::Platform::Ios,
                _ => crate::protocol::provider::Platform::Android,
            };
            let gui = data
                .get("gui_agent_enabled")
                .and_then(Value::as_bool)
                .unwrap_or(false);
            return harness::tools::registry::describe(platform, gui).to_string();
        }
        Some("check_gui_screen") => {
            let pkg = data.get("package").and_then(Value::as_str).unwrap_or("");
            let summary = data.get("summary").and_then(Value::as_str).unwrap_or("");
            let reason = gui_guard::sensitive_screen_reason(pkg, summary);
            return json!({
                "v": 1,
                "blocked": reason.is_some(),
                "reason": reason.unwrap_or(""),
            })
            .to_string();
        }
        Some("mcp_rpc_request") => {
            let tool = data.get("tool").and_then(Value::as_str).unwrap_or("");
            let args_raw = data
                .get("arguments_json")
                .and_then(Value::as_str)
                .unwrap_or("{}");
            let id = data.get("id").and_then(Value::as_u64).unwrap_or(1);
            let Ok(args_val) = serde_json::from_str::<Value>(args_raw) else {
                return error("MCP 参数 JSON 无效");
            };
            return mcp::build_call_rpc(id, tool, &args_val).to_string();
        }
        _ => {}
    }
    if input.len() > 1_048_576 {
        return error("请求过大");
    }
    let Ok(command) = serde_json::from_value(Value::Object(data)) else {
        return error("指令格式错误");
    };
    match Connection::open(path).and_then(|mut db| apply(&mut db, command)) {
        Ok(out) => out.to_string(),
        Err(_) => error("工作区读写失败"),
    }
}
