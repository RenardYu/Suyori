use crate::conversations;
use crate::provider::{self, Checklist, Failure, Provider};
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
    kind: Kind,
    thread: Option<i64>,
    replace: Option<i64>,
}

pub fn submit(tx: &Transaction<'_>, start: Start) -> rusqlite::Result<Submission> {
    let Start {
        goal,
        model,
        provider,
        grant,
        stream: streaming,
        agent,
        kind,
        thread,
        replace,
    } = start;
    let (goal, model) = (goal.trim(), model.trim());
    if goal.is_empty()
        || goal.chars().count() > 8000
        || model.len() > 100
        || model.chars().any(char::is_control)
    {
        return Ok(Err("请检查模型名，目标须为 1 至 8000 字"));
    }
    let chat = kind == Kind::Chat;
    let kind = if chat { "chat" } else { "work" };
    if let Some(id) = thread {
        if !conversations::valid_thread(tx, id, kind)? {
            return Ok(Err("找不到同类型的会话，请重新打开"));
        }
    }
    if agent && (streaming || chat || model.is_empty()) {
        return Ok(Err("手机工具需要工作模式和已配置的模型"));
    }
    if chat && model.is_empty() {
        return Ok(Err("聊天需要先选择联网模型"));
    }
    let mut request = None;
    let (status, draft) = if model.is_empty() {
        let Some(plan) = Checklist::local(goal) else {
            return Ok(Err("请填写标题和 1 至 30 条待办，每条最多 240 字"));
        };
        ("review", Some(plan.render()))
    } else {
        if grant.is_none() {
            return Ok(Err("请先允许向所选模型发送本次输入"));
        }
        let history = if let Some(id) = thread {
            let Some(history) = conversations::context(tx, id, provider.id(), model)? else {
                return Ok(Err("请切回原服务或新建会话。旧版会话需选择原模型。"));
            };
            history
        } else {
            Vec::new()
        };
        let (route, mut body) = provider::request(&provider, model, goal, chat, history);
        if agent {
            provider::enable_device_tools(&mut body, route);
        }
        if streaming {
            body["stream"] = json!(true);
        }
        request = Some((route, body));
        ("planning", None)
    };
    let api = request.as_ref().map(|r| r.0);
    let state = (streaming && api.is_some()).then_some("{}");
    if !conversations::replace_review(tx, thread, replace)? {
        return Ok(Err("待审清单已变化，请重新查看"));
    }
    let inserted = tx.execute(
        "INSERT OR IGNORE INTO tasks(goal,model,status,draft,api,stream_state,kind,thread_id,work_thread,provider,agent) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
        params![goal, model, status, draft, api, state, kind, thread.filter(|_| chat), thread.filter(|_| !chat), api.map(|_|provider.id()),agent],
    )?;
    if inserted != 1 {
        return Ok(Err("已有任务正在处理，请先完成或取消"));
    }
    Ok(Ok(request))
}

pub fn complete(
    tx: &Transaction<'_>,
    id: i64,
    response: &Value,
    failure: Option<Failure>,
) -> rusqlite::Result<usize> {
    let route: Option<(String, String, bool)> = tx
        .query_row(
            "SELECT coalesce(api,'chat'), kind, agent FROM tasks WHERE id=? AND status='planning'",
            [id],
            |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
        )
        .optional()?;
    let Some((route, kind, agent)) = route else {
        return Ok(0);
    };
    let reply = (kind == "chat" || agent)
        .then(|| provider::reply(&route, response))
        .flatten();
    let (draft, error) = if let Some(failure) = failure {
        (None, Some(failure.message()))
    } else if kind == "chat" || reply.is_some() {
        if let Some(text) = reply {
            return tx.execute("UPDATE tasks SET status='saved', artifact=?, stream_state=NULL, preview=NULL WHERE id=? AND status='planning'",params![text,id]);
        }
        (None, Some("未收到完整的文本回复。".into()))
    } else if agent && !response["error"].is_null() {
        (None, Some("手机工具响应无效。".into()))
    } else if let Some(plan) = Checklist::from_completion(&route, response) {
        (Some(plan.render()), None)
    } else {
        (
            None,
            Some("未收到完整有效的清单工具调用，请换个模型或补充任务目标。".into()),
        )
    };
    let status = if draft.is_some() { "review" } else { "failed" };
    tx.execute(
        "UPDATE tasks SET status=?, draft=?, failure=?, stream_state=NULL,
        preview=CASE WHEN ?='failed' THEN preview END WHERE id=? AND status='planning'",
        params![status, draft, error, status, id],
    )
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
            || self.days.iter().any(|(date, _)| {
                date.len() != 10
                    || !date.bytes().enumerate().all(|(i, c)| {
                        if matches!(i, 4 | 7) {
                            c == b'-'
                        } else {
                            c.is_ascii_digit()
                        }
                    })
            })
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
