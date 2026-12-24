use crate::harness::{self, context, mcp, skills, telemetry};
use crate::protocol::provider::{self, Checklist, Failure, Platform, Provider};
use crate::storage::{conversations, diagnostics, memory};
use rusqlite::{params, OptionalExtension, Transaction};
use serde::Deserialize;
use serde_json::{json, Value};

// 用户授权由宿主提供。没有明确许可时不能生成联网请求。
#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Grant {
    Once,
    Direct,
}

#[derive(Default, Deserialize, PartialEq)]
#[serde(rename_all = "lowercase")]
pub enum Kind {
    #[default]
    Work,
    Chat,
}

type Submission = Result<Option<(&'static str, Value)>, &'static str>;

fn valid_iso_date(date: &str) -> bool {
    date.len() == 10
        && date.bytes().enumerate().all(|(i, c)| {
            if matches!(i, 4 | 7) {
                c == b'-'
            } else {
                c.is_ascii_digit()
            }
        })
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Start {
    goal: String,
    model: String,
    #[serde(default)]
    provider: Provider,
    grant: Option<Grant>,
    #[serde(default)]
    stream: bool,
    #[serde(default)]
    agent: bool,
    #[serde(default)]
    platform: Platform,
    #[serde(default)]
    kind: Kind,
    thread: Option<i64>,
    replace: Option<i64>,
    /// 宿主可选提供本机自然日（YYYY-MM-DD），便于模型准确理解「今天/昨天」。
    #[serde(default)]
    today: Option<String>,
    /// 是否开启只读规划模式（Plan Mode）：保留工具 Schema 命中缓存，策略层拦截写操作。
    #[serde(default)]
    plan_mode: bool,
    /// Android 实验室：是否显式开启跨应用混合 GUI Agent（默认关闭）。
    #[serde(default)]
    gui_agent_enabled: bool,
}

pub fn submit(tx: &Transaction<'_>, start: Start) -> rusqlite::Result<Submission> {
    let Start {
        goal,
        model,
        provider,
        grant,
        stream: streaming,
        agent,
        platform,
        kind,
        thread,
        replace,
        today,
        plan_mode,
        gui_agent_enabled,
    } = start;
    let (goal, model) = (goal.trim(), model.trim());
    if goal.is_empty()
        || goal.chars().count() > 8000
        || model.len() > 100
        || model.chars().any(char::is_control)
    {
        return Ok(Err("请检查模型名，目标须为 1 至 8000 字"));
    }
    let today = match today.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        Some(d) if valid_iso_date(d) => Some(d),
        Some(_) => return Ok(Err("请检查日期格式")),
        None => None,
    };
    let chat = kind == Kind::Chat;
    let kind = if chat { "chat" } else { "work" };
    if let Some(id) = thread {
        if !conversations::valid_thread(tx, id, kind)? {
            return Ok(Err("找不到同类型的会话，请重新打开"));
        }
    }
    // 已有聊天保留原会话键，追问走与新会话相同的工具循环。
    if agent && (streaming || (chat && thread.is_none()) || model.is_empty()) {
        return Ok(Err("请检查会话和模型配置"));
    }
    if model.is_empty() {
        return Ok(Err("请先选择模型"));
    }
    if grant.is_none() {
        return Ok(Err("请先允许向所选模型发送本次输入"));
    }

    let assembled = if let Some(id) = thread {
        let Some(turns) = conversations::raw_turns(tx, id, provider.id(), model)? else {
            return Ok(Err("请切回原模型或新建对话。"));
        };
        let comp = memory::latest_compaction(tx, id)?;
        context::assemble_with_compaction(&turns, comp.as_ref(), goal, agent)
    } else {
        context::assemble(&[], goal, agent)
    };

    let (route, mut body) =
        provider::request(&provider, model, goal, chat && !agent, assembled.messages);
    if agent {
        let mut tail = String::new();
        if let Some(mem_block) = memory::prompt_block(tx)? {
            tail.push_str(&mem_block);
        }
        tail.push_str(&skills::catalog_prompt_block(tx)?);
        if let Some(mcp_block) = mcp::prompt_block(tx)? {
            tail.push_str(&mcp_block);
        }
        harness::enable_agent(
            &mut body,
            route,
            harness::AgentOptions {
                platform,
                today,
                topic_shifted: assembled.telemetry.topic_shifted,
                plan_mode,
                gui_agent_enabled,
                extra_prompt_tail: tail,
                current_goal: Some(goal),
            },
        );
    }
    if streaming {
        body["stream"] = json!(true);
    }
    let state = streaming.then_some("{}");
    if !conversations::replace_review(tx, thread, replace)? {
        return Ok(Err("待审清单已变化，请重新查看"));
    }
    let (db_provider, db_provider_ext) = match provider {
        Provider::OpenAI => (Some("openai"), None),
        Provider::DeepSeek => (Some("deepseek"), None),
        Provider::Custom => (None, Some("custom")),
    };
    let inserted = tx.execute(
        "INSERT OR IGNORE INTO tasks(goal,model,status,draft,api,stream_state,kind,thread_id,work_thread,provider,provider_ext,agent) VALUES(?,?,'planning',NULL,?,?,?,?,?,?,?,?)",
        params![goal, model, route, state, kind, thread.filter(|_| chat), thread.filter(|_| !chat), db_provider, db_provider_ext, agent],
    )?;
    if inserted != 1 {
        return Ok(Err("已有任务正在处理，请先完成或取消"));
    }
    let task_id = tx.last_insert_rowid();
    let thread_id = thread.unwrap_or(task_id);
    let _ = diagnostics::record(
        tx,
        Some(thread_id),
        Some(task_id),
        "context",
        "info",
        &format!(
            "开始新一轮 ({}/{} · {})",
            provider.id(),
            model,
            platform.id()
        ),
        json!({
            "api": route,
            "agent": agent,
            "planMode": plan_mode,
            "today": today,
            "goalPreview": telemetry::preview(goal, 80),
            "rawTurns": assembled.telemetry.raw_turns,
            "selectedTurns": assembled.telemetry.selected_turns,
            "compactedTurns": assembled.telemetry.compacted_turns,
            "droppedTurns": assembled.telemetry.dropped_turns,
            "topicShifted": assembled.telemetry.topic_shifted,
            "currentDomain": assembled.telemetry.current_domain,
            "recentDomain": assembled.telemetry.recent_domain,
            "rawBytes": assembled.telemetry.raw_bytes,
            "finalBytes": assembled.telemetry.final_bytes,
        }),
    );
    Ok(Ok(Some((route, body))))
}

pub fn complete(
    tx: &Transaction<'_>,
    id: i64,
    response: &Value,
    failure: Option<Failure>,
) -> rusqlite::Result<usize> {
    let route: Option<(String, String, bool, i64)> = tx
        .query_row(
            "SELECT coalesce(api,'chat'), kind, agent, conversation FROM tasks WHERE id=? AND status='planning'",
            [id],
            |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?, row.get(3)?)),
        )
        .optional()?;
    let Some((route, kind, agent, thread_id)) = route else {
        return Ok(0);
    };
    let reply = (kind == "chat" || agent)
        .then(|| provider::reply(&route, response))
        .flatten();
    let failure_code = failure.as_ref().map(Failure::code);
    let (draft, error) = if let Some(failure) = failure {
        (None, Some(failure.message()))
    } else if (kind == "chat" && !agent) || reply.is_some() {
        if let Some(text) = reply {
            let rows = tx.execute(
                "UPDATE tasks SET status='saved', artifact=?, stream_state=NULL, preview=NULL WHERE id=? AND status='planning'",
                params![text, id],
            )?;
            if rows == 1 {
                let _ = diagnostics::record(
                    tx,
                    Some(thread_id),
                    Some(id),
                    "turn",
                    "info",
                    "本轮已完成",
                    json!({"status": "saved", "replyBytes": text.len()}),
                );
            }
            return Ok(rows);
        }
        (None, Some("未收到完整的文本回复。".into()))
    } else if agent {
        if let Some(q) = provider::Question::parse(&route, response) {
            let rows = tx.execute(
                "UPDATE tasks SET status='saved',artifact=?,options=?,preview=NULL WHERE id=? AND status='planning'",
                params![q.question, json!(q.options).to_string(), id],
            )?;
            if rows == 1 {
                let _ = diagnostics::record(
                    tx,
                    Some(thread_id),
                    Some(id),
                    "turn",
                    "info",
                    "模型发起追问",
                    json!({"status": "question", "options": q.options.len()}),
                );
            }
            return Ok(rows);
        }
        (None, Some("模型回复或操作格式无效，请重试。".into()))
    } else if let Some(plan) = Checklist::from_completion(&route, response) {
        (Some(plan.render()), None)
    } else {
        (
            None,
            Some("未收到完整有效的清单工具调用，请换个模型或补充任务目标。".into()),
        )
    };
    let status = if draft.is_some() { "review" } else { "failed" };
    let rows = tx.execute(
        "UPDATE tasks SET status=?, draft=?, failure=?, stream_state=NULL,
        preview=CASE WHEN ?='failed' THEN preview END WHERE id=? AND status='planning'",
        params![status, draft, error, status, id],
    )?;
    if rows == 1 {
        let _ = diagnostics::record(
            tx,
            Some(thread_id),
            Some(id),
            "turn",
            if status == "failed" { "error" } else { "info" },
            if status == "failed" {
                "本轮执行失败"
            } else {
                "生成待审清单"
            },
            json!({"status": status, "failureCode": failure_code}),
        );
    }
    Ok(rows)
}

// 只能由原生端写入按天聚合的查询结果，模型响应没有此入口。
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub struct PhotoCount {
    goal: String,
    kind: Kind,
    thread: Option<i64>,
    replace: Option<i64>,
    limited: bool,
    days: Vec<(String, u32)>,
}

impl PhotoCount {
    pub fn record(self, tx: &Transaction<'_>) -> rusqlite::Result<Result<(), &'static str>> {
        let goal = self.goal.trim();
        let chat = self.kind == Kind::Chat;
        let kind = if chat { "chat" } else { "work" };
        if goal.is_empty()
            || goal.chars().count() > 8000
            || !(1..=31).contains(&self.days.len())
            || self.days.iter().any(|(date, _)| !valid_iso_date(date))
            || self.days.windows(2).any(|dates| dates[0].0 >= dates[1].0)
        {
            return Ok(Err("请检查图片统计范围"));
        }
        if let Some(thread) = self.thread {
            if !conversations::valid_thread(tx, thread, kind)? {
                return Ok(Err("找不到原会话"));
            }
        }
        if !conversations::replace_review(tx, self.thread, self.replace)?
            || tx.query_row(
                "SELECT EXISTS(SELECT 1 FROM tasks WHERE status IN ('review','planning'))",
                [],
                |r| r.get::<_, bool>(0),
            )?
        {
            return Ok(Err("当前任务已变化，请重新查看"));
        }
        let total: u64 = self.days.iter().map(|(_, n)| u64::from(*n)).sum();
        let scope = if self.limited {
            "仅统计已授权的部分图片，不代表全部相册。"
        } else {
            "统计本机媒体库中可访问的图片。"
        };
        let mut text = format!("新增图片共 {total} 张\n{scope}\n按加入媒体库的时间统计。");
        for (date, n) in self.days {
            text.push_str(&format!("\n{date}　{n} 张"));
        }
        tx.execute(
            "INSERT INTO tasks(goal,model,status,artifact,kind,thread_id,work_thread,photo_count)
             VALUES(?,'','saved',?,?,?,?,1)",
            params![
                goal,
                text,
                kind,
                self.thread.filter(|_| chat),
                self.thread.filter(|_| !chat)
            ],
        )?;
        Ok(Ok(()))
    }
}
