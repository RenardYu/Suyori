use crate::harness::{self, session, telemetry};
use crate::protocol::{provider, stream};
use crate::runtime::messages;
use crate::storage::{conversations, diagnostics, migrations};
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
}

fn default_level() -> String {
    "info".into()
}

fn default_log_limit() -> usize {
    300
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
