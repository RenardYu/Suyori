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
    kind: Kind,
    thread: Option<i64>,
}

pub fn submit(tx: &Transaction<'_>, start: Start) -> rusqlite::Result<Submission> {
    let Start {
        goal,
        model,
        provider,
        grant,
        stream: streaming,
        kind,
        thread,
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
    if !chat && thread.is_some() {
        return Ok(Err("工作任务不能引用聊天会话"));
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
                return Ok(Err("请切回原服务或新建聊天。旧版会话需选择原模型。"));
            };
            history
        } else {
            Vec::new()
        };
        let (route, mut body) = provider::request(&provider, model, goal, chat, history);
        if streaming {
            body["stream"] = json!(true);
        }
        request = Some((route, body));
        ("planning", None)
    };
    let api = request.as_ref().map(|r| r.0);
    let state = (streaming && api.is_some()).then_some("{}");
    let inserted = tx.execute(
        "INSERT OR IGNORE INTO tasks(goal,model,status,draft,api,stream_state,kind,thread_id,provider) VALUES(?,?,?,?,?,?,?,?,?)",
        params![goal, model, status, draft, api, state, if chat {"chat"} else {"work"}, thread, chat.then(||provider.id())],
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
    let route: Option<(String, String)> = tx
        .query_row(
            "SELECT coalesce(api,'chat'), kind FROM tasks WHERE id=? AND status='planning'",
            [id],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )
        .optional()?;
    let Some((route, kind)) = route else {
        return Ok(0);
    };
    let (draft, error) = if let Some(failure) = failure {
        (None, Some(failure.message()))
    } else if kind == "chat" {
        if let Some(text) = provider::reply(&route, response) {
            return tx.execute("UPDATE tasks SET status='saved', artifact=?, stream_state=NULL, preview=NULL WHERE id=? AND status='planning'",params![text,id]);
        }
        (None, Some("未收到完整的文本回复。".into()))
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
