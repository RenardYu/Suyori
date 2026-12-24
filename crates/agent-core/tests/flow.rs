use agent_core::dispatch;
use serde_json::{json, Value};
use std::sync::atomic::{AtomicUsize, Ordering};

struct Workspace(String);

impl Workspace {
    fn new() -> Self {
        static NEXT: AtomicUsize = AtomicUsize::new(0);
        let name = format!(
            "agent-{}-{}.sqlite",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        );
        Self(std::env::temp_dir().join(name).to_str().unwrap().into())
    }

    fn run(&self, mut request: Value) -> Value {
        request["v"] = json!(1);
        serde_json::from_str(&dispatch(&self.0, &request.to_string())).unwrap()
    }

    fn cloud(&self) -> Value {
        self.run(json!({"op":"start","goal":"准备汇报","grant":"once","model":"example-model"}))
    }
}

impl Drop for Workspace {
    fn drop(&mut self) {
        let _ = std::fs::remove_file(&self.0);
    }
}

fn completion() -> Value {
    json!({"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[{
        "type":"function","function":{"name":"save_checklist","arguments":
            json!({"title":"汇报","items":["确认时间，预留讨论","完成 PPT"]}).to_string()}
    }]}}]})
}

#[test]
fn empty_model_rejected_and_legacy_review_reopens() {
    let db = Workspace::new();
    let start = db.run(json!({"op":"start","goal":"出行：车票、住宿","model":""}));
    assert!(start["error"].is_string());
    assert_eq!(db.run(json!({"op":"list"}))["tasks"], json!([]));
    db.cloud();
    let start = db.run(json!({"op":"complete","id":1,"response":completion()}));
    assert_eq!(db.run(json!({"op":"list"})), start);
    assert!(db.cloud()["error"].is_string());
    assert!(db.run(json!({"op":"approve","id":1,"text":"替换"}))["error"].is_string());
    let saved = db.run(json!({"op":"approve","id":1}));
    assert_eq!(saved["tasks"][0]["status"], "saved");
    assert_eq!(saved["tasks"][0]["text"], start["tasks"][0]["text"]);
    assert!(db.run(json!({"op":"approve","id":1}))["error"].is_string());
    assert!(db.run(json!({"op":"cancel","id":1}))["error"].is_string());
}

#[test]
fn cancelled_callback_cannot_affect_next_task() {
    let db = Workspace::new();
    db.cloud();
    assert!(db.run(json!({"op":"approve","id":1}))["error"].is_string());
    assert_eq!(
        db.run(json!({"op":"cancel","id":1}))["tasks"][0]["status"],
        "cancelled"
    );
    db.run(json!({"op":"clear"}));
    db.cloud();
    let stale = db.run(json!({"op":"complete","id":1,"response":completion()}));
    assert!(stale["error"].is_string());
    let state = db.run(json!({"op":"clear"}));
    assert_eq!(state["tasks"][0]["id"], 2);
    assert_eq!(state["tasks"][0]["status"], "planning");
}

#[test]
fn provider_has_no_history_and_requires_review() {
    let db = Workspace::new();
    db.run(json!({"op":"start","goal":"private note","grant":"once","model":"example"}));
    db.run(json!({"op":"complete","id":1,"response":completion()}));
    db.run(json!({"op":"approve","id":1}));
    let req = db.cloud();
    assert!(!req["request"].to_string().contains("private note"));
    assert_eq!(
        req["request"]["tool_choice"]["function"]["name"],
        "save_checklist"
    );
    assert_eq!(req["request"]["parallel_tool_calls"], false);
    let result = db.run(json!({"op":"complete","id":2,"response":completion()}));
    assert_eq!(result["tasks"][0]["status"], "review");
    assert!(db.run(json!({"op":"complete","id":2,"response":completion()}))["error"].is_string());
    let saved = db.run(json!({"op":"approve","id":2}));
    let text = &saved["tasks"][0]["text"];
    let next = db.run(json!({"op":"start","goal":text,"model":""}));
    assert!(next["error"].is_string());
    assert_eq!(db.run(json!({"op":"list"}))["tasks"][0]["text"], *text);
}

#[test]
fn reject_invalid_tool_calls_and_transport_failures() {
    let mut unknown = completion();
    unknown["choices"][0]["message"]["tool_calls"][0]["function"]["name"] = json!("other");
    let mut batch = completion();
    let calls = batch["choices"][0]["message"]["tool_calls"]
        .as_array_mut()
        .unwrap();
    calls.push(calls[0].clone());
    let mut extra = completion();
    extra["choices"][0]["message"]["tool_calls"][0]["function"]["arguments"] =
        json!(r#"{"title":"X","items":["Y"],"path":"somewhere"}"#);
    let mut truncated = completion();
    truncated["choices"][0]["finish_reason"] = json!("length");
    for response in [Value::Null, json!({}), unknown, batch, extra, truncated] {
        let db = Workspace::new();
        db.cloud();
        let result = db.run(json!({"op":"complete","id":1,"response":response}));
        assert_eq!(result["tasks"][0]["status"], "failed");
        assert_eq!(result["tasks"][0]["text"], "");
        assert!(db.run(json!({"op":"approve","id":1}))["error"].is_string());
    }
}

#[test]
fn validate_version_fields_and_size() {
    let db = Workspace::new();
    for input in [
        "{",
        r#"{"op":"list","v":2}"#,
        r#"{"op":"clear","v":1,"key":"x"}"#,
        r#"{"op":"delete","v":1}"#,
    ] {
        assert!(dispatch(&db.0, input).contains("error"));
    }
    for goal in [
        " ".to_string(),
        "X：".to_string(),
        "目".repeat(241),
        "a,".repeat(31),
    ] {
        assert!(db.run(json!({"op":"start","goal":goal,"model":""}))["error"].is_string());
    }
    assert_eq!(db.run(json!({"op":"list"}))["tasks"], json!([]));
}

#[test]
fn concurrent_approvals_have_one_winner() {
    let db = Workspace::new();
    db.cloud();
    db.run(json!({"op":"complete","id":1,"response":completion()}));
    std::thread::scope(|pool| {
        let approve = || db.run(json!({"op":"approve","id":1}));
        let other = pool.spawn(approve);
        let responses = [approve(), other.join().unwrap()];
        assert_eq!(
            responses
                .iter()
                .filter(|r| r["tasks"][0]["status"] == "saved")
                .count(),
            1
        );
    });
}

#[test]
fn providers_keep_one_validated_tool_and_reject_unknown_routes() {
    let db = Workspace::new();
    let mut start = json!({"op":"start","goal":"准备汇报","grant":"once","model":"deepseek-flash","provider":"other"});
    assert!(db.run(start.clone())["error"].is_string());
    start["provider"] = json!("deepseek");
    let body = db.run(start)["request"].clone();
    assert_eq!(body["model"], "deepseek-flash");
    assert!(body.get("parallel_tool_calls").is_none());
    assert_eq!(body["thinking"]["type"], "disabled");
    assert!(body["tools"][0]["function"].get("strict").is_none());
    assert_eq!(body["tool_choice"]["function"]["name"], "save_checklist");
    let done = db.run(json!({"op":"complete","id":1,"response":completion()}));
    assert_eq!(done["tasks"][0]["status"], "review");

    let openai = Workspace::new()
        .run(json!({"op":"start","goal":"准备汇报","grant":"once","model":"gpt-5.4-mini","provider":"openai"}));
    assert_eq!(openai["request"]["tools"][0]["function"]["strict"], true);
    assert_eq!(openai["request"]["parallel_tool_calls"], false);
    assert!(openai["request"].get("thinking").is_none());
}

fn sol_start(db: &Workspace) -> Value {
    db.run(json!({"op":"start","goal":"你好","grant":"once","model":"gpt-6.2-sol","provider":"openai"}))
}

fn sol_reply() -> Value {
    json!({"status":"completed","output":[
        {"type":"reasoning","summary":[]},
        {"type":"function_call","name":"save_checklist","status":"completed",
        "arguments":json!({"title":"问候","items":["打个招呼"]}).to_string()}
    ]})
}

#[test]
fn sol_uses_stateless_responses_and_requires_review() {
    let db = Workspace::new();
    let started = sol_start(&db);
    let body = &started["request"];
    assert_eq!(started["api"], "responses");
    assert_eq!(body["input"], "你好");
    assert_eq!(body["model"], "gpt-6.2-sol");
    assert_eq!(body["store"], false);
    assert_eq!(body["parallel_tool_calls"], false);
    assert_eq!(body["tools"][0]["strict"], true);
    assert_eq!(body["tools"][0]["name"], "save_checklist");
    assert_eq!(
        body["tool_choice"],
        json!({"type":"function","name":"save_checklist"})
    );
    assert!(body.get("messages").is_none() && body.get("reasoning_effort").is_none());
    let got = db.run(json!({"op":"complete","id":1,"response":sol_reply()}));
    assert_eq!(got["tasks"][0]["status"], "review");
    assert_eq!(got["tasks"][0]["text"], "# 问候\n\n- [ ] 打个招呼");
    assert_eq!(
        db.run(json!({"op":"approve","id":1}))["tasks"][0]["status"],
        "saved"
    );
}

#[test]
fn sol_fails_closed_on_wrong_protocol_or_extra_actions() {
    let mut incomplete = sol_reply();
    incomplete["status"] = json!("incomplete");
    let mut mixed = sol_reply();
    let calls = mixed["output"].as_array_mut().unwrap();
    calls.push(calls[1].clone());
    let mut refused = sol_reply();
    refused["output"][0] = json!({"type":"message","content":[{"type":"refusal"}]});
    let mut extra = sol_reply();
    extra["output"][1]["arguments"] = json!(r#"{"title":"x","items":["y"],"approved":true}"#);
    let mut unknown = sol_reply();
    unknown["output"][1]["name"] = json!("other");
    for response in [incomplete, mixed, refused, extra, unknown, completion()] {
        let db = Workspace::new();
        sol_start(&db);
        let got = db.run(json!({"op":"complete","id":1,"response":response}));
        assert_eq!(got["tasks"][0]["status"], "failed");
        assert!(db.run(json!({"op":"approve","id":1}))["error"].is_string());
    }
    let db = Workspace::new();
    assert_eq!(db.cloud()["api"], "chat");
    let got = db.run(json!({"op":"complete","id":1,"response":sol_reply()}));
    assert_eq!(got["tasks"][0]["status"], "failed");
}

#[test]
fn only_known_error_categories_survive_restart() {
    let db = Workspace::new();
    sol_start(&db);
    let unknown = json!({"kind":"http","status":400,"message":"do not store"});
    assert!(
        db.run(json!({"op":"complete","id":1,"response":null,"failure":unknown}))["error"]
            .is_string()
    );
    let failure = json!({"kind":"http","status":400,"reason":"reasoning"});
    let done = db.run(json!({"op":"complete","id":1,"response":sol_reply(),"failure":failure}));
    assert_eq!(done["tasks"][0]["status"], "failed");
    let recovered = db.run(json!({"op":"list"}));
    let message = recovered["tasks"][0]["failure"].as_str().unwrap();
    assert!(message.contains("HTTP 400") && message.contains("推理"));
}

fn stream_start(db: &Workspace, model: &str) -> Value {
    db.run(json!({"op":"start","goal":"测试","model":model,"provider":"openai","grant":"once","stream":true}))
}

fn frame(db: &Workspace, seq: usize, data: Value) -> Value {
    db.run(json!({"op":"event","id":1,"seq":seq,"frame":format!("data: {data}\n\n")}))
}

#[test]
fn cloud_requires_grant_and_offline_never_makes_a_request() {
    let db = Workspace::new();
    let start = db.run(json!({"op":"start","model":"gpt-6.2-sol","goal":"测试"}));
    assert!(start["error"].is_string());
    let list = db.run(json!({"op":"list"}));
    assert!(list["tasks"].as_array().unwrap().is_empty());
    let local = stream_start(&db, "");
    assert!(local["request"].is_null() && local["api"].is_null());
}

#[test]
fn responses_preview_reopens_without_authorizing_a_partial_call() {
    let db = Workspace::new();
    assert_eq!(stream_start(&db, "gpt-6.2-sol")["request"]["stream"], true);
    let delta = json!({"type":"response.function_call_arguments.delta","delta":"{\"title\":\"问候\",\"items\":[\"打"});
    assert_eq!(frame(&db, 1, delta.clone())["preview"], "问候");
    assert!(frame(&db, 1, delta.clone())["error"].is_string());
    assert_eq!(db.run(json!({"op":"list"}))["tasks"][0]["text"], "问候");
    assert!(db.run(json!({"op":"approve","id":1}))["error"].is_string());
    assert_eq!(
        frame(
            &db,
            2,
            json!({"type":"response.completed","response":sol_reply()})
        )["finished"],
        true
    );
    assert_eq!(db.run(json!({"op":"list"}))["tasks"][0]["status"], "review");
    assert!(frame(&db, 3, delta)["error"].is_string());
}

#[test]
fn chat_stream_waits_for_done_and_rejects_extra_calls() {
    for extra in [false, true] {
        let db = Workspace::new();
        stream_start(&db, "gpt-5.4-mini");
        let start = json!({"choices":[{"delta":{"tool_calls":[{"index":0,"type":"function","function":{"name":"save_checklist","arguments":"{\"title\":\"一\","}}]}}]});
        assert_eq!(frame(&db, 1, start)["preview"], "一");
        let end = json!({"choices":[{"finish_reason":"tool_calls","delta":{"tool_calls":[{"index":if extra {1}else{0},"function":{"arguments":"\"items\":[\"二\"]}"}}]}}]});
        let got = frame(&db, 2, end);
        if !extra {
            assert_eq!(got["finished"], false);
            let done = db.run(json!({"op":"event","id":1,"seq":3,"frame":"data: [DONE]\r\n\r\n"}));
            assert_eq!(done["finished"], true);
        }
        assert_eq!(
            db.run(json!({"op":"list"}))["tasks"][0]["status"],
            if extra { "failed" } else { "review" }
        );
    }
}

#[test]
fn interrupted_preview_is_read_only_and_cancel_drops_it() {
    for cancel in [false, true] {
        let db = Workspace::new();
        stream_start(&db, "gpt-6.2-sol");
        let part = json!({"type":"response.function_call_arguments.delta","delta":"{\"title\":\"已收到\","});
        frame(&db, 1, part.clone());
        let op = if cancel {
            json!({"op":"cancel","id":1})
        } else {
            json!({"op":"complete","id":1,"response":null,"failure":{"kind":"network"}})
        };
        assert_eq!(
            db.run(op)["tasks"][0]["text"],
            if cancel { "" } else { "已收到" }
        );
        assert!(frame(&db, 2, part)["error"].is_string());
        assert!(db.run(json!({"op":"approve","id":1}))["error"].is_string());
    }
}

#[test]
fn chat_streams_without_actions_or_hidden_history() {
    let db = Workspace::new();
    assert!(
        db.run(json!({"op":"start","kind":"chat","goal":"问","model":""}))["error"].is_string()
    );
    for (id, model) in [(1, "gpt-6.2-sol"), (2, "example-model")] {
        let result=db.run(json!({"op":"start","goal":"问","model":model,"kind":"chat","grant":"once","stream":true}));
        assert!(result["request"]["tools"].is_null());
        assert_eq!(result["tasks"][0]["kind"], "chat");
        let send = |seq: u32, data: String| {
            db.run(json!({"op":"event","id":id,"seq":seq,"frame":format!("data: {data}")}))
        };
        let delta = if id == 1 {
            json!({"type":"response.output_text.delta","delta":"早安"})
        } else {
            json!({"choices":[{"delta":{"content":"早安"}}]})
        };
        assert_eq!(send(1, delta.to_string())["preview"], "早安");
        assert_eq!(db.run(json!({"op":"list"}))["tasks"][0]["text"], "早安");
        let end = if id == 1 {
            send(2,json!({"type":"response.completed","response":{"status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"早安🌤"}]}]}}).to_string())
        } else {
            assert_eq!(
                result["request"]["messages"],
                json!([{"role":"user","content":"问"}])
            );
            send(
                2,
                json!({"choices":[{"delta":{"content":"🌤"},"finish_reason":"stop"}]}).to_string(),
            );
            send(3, "[DONE]".into())
        };
        assert_eq!(end["finished"], true);
        let rows = db.run(json!({"op":"list"}));
        assert_eq!(rows["tasks"][0]["text"], "早安🌤");
        assert_eq!(rows["tasks"][0]["status"], "saved");
        assert!(db.run(json!({"op":"approve","id":id}))["error"].is_string());
    }
}

#[test]
fn chat_rejects_actions_and_partial_answers() {
    let truncated = json!({"choices":[{"finish_reason":"length","message":{"content":"半句"}}]});
    let mixed = json!({"choices":[{"finish_reason":"stop","message":{"content":"文字","tool_calls":[{}]}}]});
    for (model, reply) in [
        ("gpt-6.2-sol", sol_reply()),
        ("example", completion()),
        ("example", truncated),
        ("example", mixed),
    ] {
        let db = Workspace::new();
        let start = db.run(json!({
            "op":"start","kind":"chat","model":model,"goal":"测试","grant":"direct"
        }));
        assert!(start["request"]["tools"].is_null());
        let result = db.run(json!({"op":"complete","id":1,"response":reply}));
        assert_eq!(result["tasks"][0]["status"], "failed");
        assert_eq!(result["tasks"][0]["text"], "");
        assert!(db.run(json!({"op":"approve","id":1}))["error"].is_string());
    }
}

fn ask(db: &Workspace, thread: Option<i64>, goal: &str) -> Value {
    db.run(json!({"op":"start","kind":"chat","thread":thread,"model":"example","grant":"once","goal":goal}))
}

fn answer(db: &Workspace, start: &Value, text: &str) {
    let result = db.run(json!({"op":"complete","id":start["tasks"][0]["id"],
        "response":{"choices":[{"finish_reason":"stop","message":{"content":text}}]}}));
    assert_eq!(result["tasks"][0]["status"], "saved");
}

#[test]
fn conversations_resume_without_leaking_other_chats_or_partial_turns() {
    let db = Workspace::new();
    answer(&db, &ask(&db, None, "城市"), "成都");
    let other = ask(&db, None, "私密");
    assert_eq!(
        other["request"]["messages"],
        json!([{"role":"user","content":"私密"}])
    );
    answer(&db, &other, "无关");
    let cancel = ask(&db, Some(1), "取消");
    db.run(json!({"op":"cancel","id":cancel["tasks"][0]["id"]}));
    let failure = ask(&db, Some(1), "失败");
    db.run(json!({"op":"complete","id":failure["tasks"][0]["id"],"response":null}));
    let follow=db.run(json!({"op":"start","thread":1,"goal":"景点","kind":"chat","grant":"once","model":"gpt-6.2-sol","stream":true}));
    assert_eq!(
        follow["request"]["input"],
        json!([
            {"role":"user","content":"城市"},{"role":"assistant","content":"成都"},{"role":"user","content":"景点"}
        ])
    );
    assert_eq!(follow["request"]["store"], false);
    assert!(follow["request"]["tools"].is_null());
    assert_eq!(follow["tasks"].as_array().unwrap().len(), 2);
    assert_eq!(follow["tasks"][0]["title"], "城市");
    assert_eq!(follow["tasks"][0]["thread"], 1);
    assert_eq!(follow["tasks"][0]["goal"], "景点");
    let rows = db.run(json!({"op":"history","thread":1,"before":follow["tasks"][0]["id"]}));
    let states: Vec<_> = rows["tasks"]
        .as_array()
        .unwrap()
        .iter()
        .map(|row| row["status"].as_str().unwrap())
        .collect();
    assert_eq!(states, ["saved", "cancelled", "failed"]);
    let cleared = db.run(json!({"op":"clear"}));
    assert_eq!(cleared["tasks"][0]["thread"], follow["tasks"][0]["id"]);
    assert_eq!(cleared["tasks"][0]["title"], "景点");
}

#[test]
fn reject_unknown_work_cross_provider_and_ungranted_context() {
    let db = Workspace::new();
    answer(&db, &ask(&db, None, "私密"), "答");
    let work = db.cloud();
    db.run(json!({"op":"cancel","id":work["tasks"][0]["id"]}));
    for result in [
        ask(&db,Some(999),"未知"),ask(&db,Some(2),"工作"),
        db.run(json!({"op":"start","thread":1,"model":"","goal":"工作"})),
        db.run(json!({"op":"start","thread":1,"kind":"chat","goal":"未授权","model":"example"})),
        db.run(json!({"op":"start","thread":1,"kind":"chat","grant":"once","provider":"deepseek","goal":"跨服务","model":"example"})),
    ] {
        assert!(result["error"].is_string());
        assert!(result["request"].is_null());
    }
    assert_eq!(
        db.run(json!({"op":"list"}))["tasks"]
            .as_array()
            .unwrap()
            .len(),
        2
    );
}

#[test]
fn context_limit_does_not_truncate_visible_history() {
    let db = Workspace::new();
    for i in 1..=33 {
        let start = ask(&db, (i > 1).then_some(1), &i.to_string());
        answer(&db, &start, "好");
    }
    let next = ask(&db, Some(1), "继续");
    assert_eq!(next["tasks"].as_array().unwrap().len(), 1);
    let messages = next["request"]["messages"].as_array().unwrap();
    assert_eq!(messages.len(), 25);
    assert_eq!(messages[0]["content"], "22");
    assert_eq!(messages[24]["content"], "继续");
    let page = db.run(json!({"op":"history","thread":1,"before":next["tasks"][0]["id"]}));
    assert_eq!(page["tasks"].as_array().unwrap().len(), 30);
    assert_eq!(page["tasks"][0]["goal"], "4");
    let older = db.run(json!({"op":"history","thread":1,"before":page["tasks"][0]["id"]}));
    assert_eq!(older["tasks"].as_array().unwrap().len(), 3);
    assert_eq!(older["tasks"][0]["goal"], "1");
    answer(&db, &next, &"字".repeat(21845));
    answer(&db, &ask(&db, Some(1), "长文"), &"字".repeat(21845));
    let bounded = ask(&db, Some(1), "再问");
    assert_eq!(bounded["request"]["messages"].as_array().unwrap().len(), 3);
}

#[test]
fn follow_legacy_review_in_one_work_thread_and_clear_safely() {
    let db = Workspace::new();
    db.cloud();
    db.run(json!({"op":"complete","id":1,"response":completion()}));
    let mut next = json!({"op":"start","thread":1,"grant":"once","model":"example-model","goal":"加上演练","agent":true});
    assert!(db.run(next.clone())["error"].is_string());
    next["replace"] = json!(99);
    assert!(db.run(next.clone())["error"].is_string());
    next["replace"] = json!(1);
    let follow = db.run(next);
    let row = &follow["tasks"][0];
    assert_eq!(follow["tasks"].as_array().unwrap().len(), 1);
    assert_eq!(row["thread"], 1);
    assert_eq!(row["title"], "准备汇报");
    let body = &follow["request"];
    assert_eq!(body["tool_choice"], "auto");
    assert!(!body["tools"].to_string().contains("save_checklist"));
    assert_eq!(body["messages"][1]["content"], "准备汇报");
    assert!(body["messages"][2]["content"]
        .as_str()
        .unwrap()
        .contains("完成 PPT"));
    assert_eq!(body["messages"][3]["content"], "加上演练");
    assert!(db.run(json!({"op":"approve","id":1}))["error"].is_string());
    let history = db.run(json!({"op":"history","thread":1,"before":row["id"]}));
    assert_eq!(history["tasks"][0]["status"], "cancelled");
    assert!(history["tasks"][0]["text"]
        .as_str()
        .unwrap()
        .contains("完成 PPT"));
    let clear = db.run(json!({"op":"clear"}));
    assert_eq!(clear["tasks"][0]["thread"], row["id"]);
    let reply = db.run(json!({"op":"complete","id":row["id"],"response":{"choices":[{"finish_reason":"stop","message":{"content":"已加入演练"}}]}}));
    assert_eq!(reply["tasks"][0]["status"], "saved");
}

#[test]
fn local_photo_counts_never_leak_to_new_model_input() {
    for kind in ["work", "chat"] {
        let db = Workspace::new();
        let photos = json!({"op":"photo_count","kind":kind,"goal":"私有图片问题","limited":true,
            "days":[["2026-12-22",20],["2026-12-23",17]]});
        let local = db.run(photos);
        assert!(local["request"].is_null());
        let row = &local["tasks"][0];
        assert_eq!(row["photoCount"], true);
        let answer = row["text"].as_str().unwrap();
        assert!(answer.contains("37 张") && answer.contains("部分"));
        let start=db.run(json!({"op":"start","kind":kind,"thread":1,"goal":"其他问题","grant":"once","model":"gpt-6","agent":kind=="work"}));
        let body = start["request"].to_string();
        assert!(!body.contains("私有图片问题") && !body.contains("37 张"));
        assert_eq!(start["request"]["input"][0]["content"], "其他问题");
        let done=db.run(json!({"op":"complete","id":2,"response":{"status":"completed","output":[
            {"type":"message","role":"assistant","content":[{"type":"output_text","text":"回答"}]}]}}));
        assert_eq!(done["tasks"][0]["text"], "回答");
        assert_eq!(done["tasks"][0]["thread"], 1);
        assert_eq!(done["tasks"].as_array().unwrap().len(), 1);
        assert!(db.run(json!({"op":"start","kind":kind,"thread":1,"goal":"跨服务","grant":"once","model":"example","provider":"deepseek"}))["error"].is_string());
    }
}

#[test]
fn agent_only_accepts_approved_route_and_valid_results() {
    let db = Workspace::new();
    for item in [
        json!({"op":"start","agent":true,"model":"","goal":"离线"}),
        json!({"op":"start","agent":true,"model":"example","goal":"未授权"}),
        json!({"op":"start","agent":true,"kind":"chat","model":"example","grant":"once","goal":"聊天"}),
        json!({"op":"photo_count","kind":"work","goal":"错误","limited":false,"days":[]}),
    ] {
        assert!(db.run(item)["error"].is_string());
    }
    let start=db.run(json!({"op":"start","agent":true,"provider":"deepseek","grant":"once","model":"example","goal":"你好"}));
    assert_eq!(start["request"]["thinking"]["type"], "disabled");
    let done=db.run(json!({"op":"complete","id":1,"response":{"choices":[{"finish_reason":"stop","message":{"content":"你好呀"}}]}}));
    assert_eq!(done["tasks"][0]["status"], "saved");
    assert_eq!(done["tasks"][0]["text"], "你好呀");
    assert!(db.run(json!({"op":"approve","id":1}))["error"].is_string());
}

#[test]
fn question_is_a_finished_turn_with_choices_and_custom_reply() {
    for model in ["gpt-6", "example"] {
        let db = Workspace::new();
        let start = json!({"op":"start","model":model,"agent":true,"platform":"ios","goal":"帮我对比文件","grant":"once"});
        let body = &db.run(start.clone())["request"];
        assert!(!body.to_string().contains("save_checklist"));
        assert!(!body.to_string().contains("device_status"));
        assert!(!body.to_string().contains(r#""device""#));
        assert_eq!(body["tool_choice"], "auto");
        let args = json!({"question":"按什么比较？","options":["文件名","正文"]}).to_string();
        let response = if model == "gpt-6" {
            json!({"status":"completed","output":[{"type":"function_call","name":"ask_user","arguments":args}]})
        } else {
            json!({"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[{"type":"function","function":{"name":"ask_user","arguments":args}}]}}]})
        };
        db.run(json!({"op":"complete","id":1,"response":response}));
        let reopened = db.run(json!({"op":"list"}));
        assert_eq!(reopened["tasks"][0]["status"], "saved");
        assert_eq!(reopened["tasks"][0]["options"], json!(["文件名", "正文"]));
        assert!(db.run(json!({"op":"approve","id":1}))["error"].is_string());
        let mut next = start;
        next["thread"] = json!(1);
        next["goal"] = json!("按数量");
        let follow = db.run(next);
        assert_eq!(follow["tasks"][0]["thread"], 1);
        assert_eq!(follow["tasks"][0]["options"], json!([]));
        for snippet in ["按什么比较", "正文", "按数量"] {
            assert!(follow["request"].to_string().contains(snippet));
        }
        let bad = db.run(json!({"op":"complete","id":2,"response":completion()}));
        assert_eq!(bad["tasks"][0]["status"], "failed");
    }
}

#[test]
fn file_paths_are_relative_scoped_and_validated() {
    let db = Workspace::new();
    let inspect = |name: &str, args: Value| {
        db.run(json!({"op":"inspect","api":"responses","response":{
        "status":"completed","output":[{"type":"function_call","call_id":"x","name":name,"arguments":args.to_string()}]}}))
    };
    for path in [
        "",
        "/a.txt",
        ".env",
        "../a.txt",
        "a/../b.txt",
        "a//b.txt",
        "a/",
        "sub/.git/config",
        "file:a.txt",
        "a\\b.txt",
        "a\u{202e}.txt",
        "b.txt ",
    ] {
        let args = json!({"scope":"workspace","path":path,"content":"文字"});
        assert!(
            inspect("create_text_file", args)["error"].is_string(),
            "{path}"
        );
    }
    let deep = vec!["a"; 33].join("/");
    assert!(inspect("list_files", json!({"scope":"device","path":deep}))["error"].is_string());
    assert!(inspect(
        "ask_user",
        json!({"question":"类型？","options":["一"," 一 "]})
    )["error"]
        .is_string());
    for args in [
        json!({"path":"/"}),
        json!({"scope":"root","path":""}),
        json!({"scope":"workspace","path":"","recursive":true}),
    ] {
        assert!(inspect("list_files", args)["error"].is_string());
    }
    // 非严格模型（如 DeepSeek）省略可选字段或传 "." 时自动归一化为默认值。
    let default_list = json!({
        "scope":"workspace","path":"","type":"any","sort":"name","order":"asc","offset":0,"limit":100
    });
    for args in [
        json!({"scope":"workspace"}),
        json!({"scope":"workspace","path":"."}),
        json!({"scope":"workspace","path":"./"}),
    ] {
        assert_eq!(inspect("list_files", args)["args"], default_list);
    }
    let root = json!({"scope":"device","path":""});
    assert_eq!(
        inspect("list_files", root.clone())["args"],
        json!({"scope":"device","path":"","type":"any","sort":"name","order":"asc","offset":0,"limit":100})
    );
    assert!(inspect("read_text_file", root)["error"].is_string());
    assert!(inspect(
        "read_text_file",
        json!({"scope":"workspace","path":"a.txt","approved":true})
    )["error"]
        .is_string());
    assert!(inspect(
        "create_text_file",
        json!({"scope":"workspace","path":"a.txt","content":"x".repeat(65537)})
    )["error"]
        .is_string());
    let nested = json!({"scope":"workspace","path":"笔记/2026/日记.md","content":"好"});
    assert_eq!(inspect("create_text_file", nested.clone())["args"], nested);
    // 旧版 file_result 仍可结束本轮，供升级前的宿主使用。
    db.run(json!({"op":"start","grant":"once","agent":true,"goal":"新建文件","model":"example"}));
    let ack = json!({"op":"file_result","id":1,"name":"日记.txt","status":"created"});
    assert!(db.run(ack.clone())["tasks"][0]["text"]
        .as_str()
        .unwrap()
        .contains("日记.txt"));
    assert!(db.run(ack)["error"].is_string());
}

#[test]
fn file_changes_take_one_target_and_platform_scopes() {
    let db = Workspace::new();
    let inspect = |tool: &str, args: Value| {
        db.run(json!({"op":"inspect","api":"chat","response":{"choices":[{"finish_reason":"tool_calls",
        "message":{"tool_calls":[{"type":"function","id":"file","function":{"name":tool,"arguments":args.to_string()}}]}}]}}))
    };
    for tool in [
        "delete_file",
        "move_file",
        "overwrite_text_file",
        "make_folder",
    ] {
        let mut args = json!({"scope":"device","path":"Music/笔记.md"});
        if tool == "overwrite_text_file" {
            args["content"] = json!("改好");
        }
        if tool == "move_file" {
            args["to"] = json!("Documents/笔记.md");
        }
        assert_eq!(inspect(tool, args.clone())["args"], args);
        for bad in [
            "",
            "..",
            "../笔记.md",
            ".env",
            "/a",
            "a\\b",
            "注\u{202e}意",
            "x\n",
        ] {
            let mut invalid = args.clone();
            invalid["path"] = json!(bad);
            assert!(inspect(tool, invalid)["error"].is_string());
        }
        for key in ["name", "destination", "approved", "recursive"] {
            let mut extra = args.clone();
            extra[key] = json!("yes");
            assert!(inspect(tool, extra)["error"].is_string());
        }
        for platform in ["android", "ios"] {
            let start=db.run(json!({"op":"start","grant":"once","agent":true,"platform":platform,"goal":"文件","model":"example"}));
            let tools = start["request"]["tools"].to_string();
            assert!(tools.contains(tool));
            assert_eq!(tools.contains("\"device\""), platform == "android");
            db.run(json!({"op":"cancel","id":start["tasks"][0]["id"]}));
        }
    }
    for to in ["Music/笔记.md", "Music/笔记.md/子项", ""] {
        let args = json!({"scope":"workspace","path":"Music/笔记.md","to":to});
        assert!(inspect("move_file", args)["error"].is_string());
    }
    for content in ["好".repeat(22000), "x\0".to_string()] {
        let args = json!({"scope":"workspace","path":"x","content":content});
        assert!(inspect("overwrite_text_file", args)["error"].is_string());
    }
    for status in [
        "denied",
        "unverified",
        "changed",
        "restored",
        "exists",
        "unsupported",
    ] {
        let start = db
            .run(json!({"op":"start","grant":"once","agent":true,"goal":"测试","model":"example"}));
        let result = db.run(
            json!({"op":"file_result","id":start["tasks"][0]["id"],"name":"a","status":status}),
        );
        assert_eq!(result["tasks"][0]["status"], "saved");
        assert!(result["request"].is_null());
        assert!(!result["tasks"][0]["text"]
            .as_str()
            .unwrap()
            .contains("已删除"));
    }
}

#[test]
fn agent_activity_allows_one_line_per_step() {
    let db = Workspace::new();
    db.run(json!({"op":"start","agent":true,"model":"example","goal":"整理音乐","grant":"once"}));
    for index in 0..=20 {
        let line =
            json!({"op":"progress","id":1,"index":index,"text":"","label":"已完成 · 查找文件"});
        assert_eq!(db.run(line)["recorded"], true, "{index}");
    }
    let extra = json!({"op":"progress","id":1,"index":21,"text":"","label":"已完成 · 查找文件"});
    assert!(db.run(extra)["error"].is_string());
}

#[test]
fn streamed_agent_keeps_arguments_private_and_orders_activity() {
    let db = Workspace::new();
    let start = db
        .run(json!({"op":"start","agent":true,"model":"example","goal":"读取文件","grant":"once"}));
    assert_eq!(start["request"]["stream"], true);
    let mut state = Value::Null;
    let chunks = [
        json!({"content":"我先查看。","reasoning_content":"不可见"}),
        json!({"tool_calls":[{"index":0,"id":"r1","type":"function","function":{"name":"read_text_file","arguments":"{\"scope\":\"workspace\",\"path\":\""}}]}),
        json!({"tool_calls":[{"index":0,"function":{"arguments":"笔记.txt\"}"}}]}),
    ];
    for (i, delta) in chunks.into_iter().enumerate() {
        let choice =
            json!({"delta":delta,"finish_reason":if i==2{json!("tool_calls")}else{Value::Null}});
        let reply = db.run(
            json!({"op":"agent_frame","api":"chat","state":state,"seq":i+1,
            "frame":format!("data: {}",json!({"choices":[choice]}))}),
        );
        assert_eq!(reply["delta"], if i == 0 { "我先查看。" } else { "" });
        assert!(reply["response"].is_null());
        assert!(!reply.to_string().contains("不可见"));
        state = reply["state"].clone();
    }
    let end = json!({"op":"agent_frame","api":"chat","seq":4,"state":state,"frame":"data: [DONE]"});
    let step = db.run(json!({"op":"inspect","api":"chat","response":db.run(end)["response"]}));
    assert_eq!(step["args"]["path"], "笔记.txt");
    assert_eq!(step["callId"], "r1");
    let progress =
        json!({"op":"progress","id":1,"index":0,"text":"我先查看。","label":"已完成 · 读取文件"});
    assert_eq!(db.run(progress.clone())["recorded"], true);
    assert!(db.run(progress.clone())["error"].is_string());
    let final_text =
        json!({"choices":[{"finish_reason":"stop","message":{"content":"这里是结果。"}}]});
    db.run(json!({"op":"complete","id":1,"response":final_text}));
    assert!(db.run(progress)["error"].is_string());
    assert_eq!(
        db.run(json!({"op":"list"}))["tasks"][0]["activity"][0]["text"],
        "我先查看。"
    );
    let next=db.run(json!({"op":"start","agent":true,"thread":1,"model":"example","grant":"once","goal":"继续"}));
    assert!(!next["request"].to_string().contains("我先查看"));
}

#[test]
fn work_stream_rejects_missing_frames_and_hides_responses_arguments() {
    let db = Workspace::new();
    let frame = |seq, kind: &str| {
        db.run(json!({"op":"agent_frame","api":"responses","seq":seq,
        "frame":format!("event: {kind}\ndata: {}",json!({"type":kind,"delta":"正文"}))}))
    };
    assert_eq!(frame(1, "response.output_text.delta")["delta"], "正文");
    assert_eq!(
        frame(1, "response.function_call_arguments.delta")["delta"],
        ""
    );
    assert!(frame(2, "response.output_text.delta")["error"].is_string());
    assert!(frame(1, "response.failed")["error"].is_string());
    assert!(
        db.run(json!({"op":"agent_frame","api":"chat","seq":1,"frame":"data: [DONE]"}))["error"]
            .is_string()
    );
}

#[test]
fn existing_chat_can_use_the_same_agent_without_a_new_thread() {
    let db = Workspace::new();
    db.run(json!({"op":"start","kind":"chat","grant":"once","goal":"你好","model":"example"}));
    db.run(json!({"op":"complete","id":1,"response":{"choices":[{"finish_reason":"stop","message":{"content":"你好呀"}}]}}));
    let next = db.run(json!({"op":"start","kind":"chat","thread":1,"grant":"once","agent":true,"goal":"看看文件","model":"example"}));
    assert_eq!(next["tasks"][0]["thread"], 1);
    assert!(next["request"]["messages"].to_string().contains("你好呀"));
    assert!(next["request"]["tools"].to_string().contains("move_file"));
    let result = db.run(json!({"op":"file_result","id":2,"name":"笔记.md","status":"denied"}));
    assert_eq!(result["tasks"][0]["thread"], 1);
    assert_eq!(result["tasks"][0]["status"], "saved");
}

#[test]
fn local_search_accepts_filters_but_never_targets_or_approval() {
    let db = Workspace::new();
    let inspect = |name: &str, args: Value| {
        db.run(
            json!({"op":"inspect","api":"responses","response":{"status":"completed","output":[
            {"type":"function_call","name":name,"call_id":"find","arguments":args.to_string()}]}}),
        )
    };
    for filter in ["", ".pdf", "笔记", "周杰伦 flac"] {
        let args = json!({"scope":"device","path":"","query":filter,"type":"audio"});
        assert_eq!(
            inspect("search_files", args)["args"],
            json!({
                "scope":"device","path":"","query":filter,"type":"audio",
                "modified_within_days":0,"sort":"relevance","offset":0,"limit":50
            })
        );
    }
    for filter in ["../file", "a/b", "file:uri", "a\n", ".."] {
        let args = json!({"scope":"workspace","path":"","query":filter,"type":"any"});
        assert!(inspect("search_files", args)["error"].is_string());
    }
    for args in [
        json!({"query":"qq"}),
        json!({"scope":"workspace","path":"","query":"qq","type":"exe"}),
        json!({"scope":"workspace","path":"/","query":"qq","type":"any"}),
    ] {
        assert!(inspect("search_files", args)["error"].is_string());
    }
    // 非严格模型省略 path、query、type 或分页排序字段时补齐默认值。
    assert_eq!(
        inspect("search_files", json!({"scope":"device","query":"qq"}))["args"],
        json!({
            "scope":"device","path":"","query":"qq","type":"any",
            "modified_within_days":0,"sort":"relevance","offset":0,"limit":50
        })
    );
    assert_eq!(
        inspect("search_files", json!({"scope":"device","path":"."}))["args"],
        json!({
            "scope":"device","path":"","query":"","type":"any",
            "modified_within_days":0,"sort":"relevance","offset":0,"limit":50
        })
    );
    for (name, valid, invalid) in [
        ("count_images", json!({"days":31}), json!({"days":32})),
        (
            "device_status",
            json!({"metric":"battery"}),
            json!({"metric":"other"}),
        ),
        (
            "open_settings",
            json!({"page":"app"}),
            json!({"page":"other"}),
        ),
    ] {
        assert_eq!(inspect(name, valid.clone())["args"], valid);
        assert!(inspect(name, invalid)["error"].is_string());
        let mut extra = valid;
        extra["extra"] = json!(true);
        assert!(inspect(name, extra)["error"].is_string());
    }
    let today = json!({"days":1,"offset":0});
    assert_eq!(inspect("search_photos", today.clone())["args"], today);
    for args in [
        json!({"days":0,"offset":1}),
        json!({"days":32,"offset":0}),
        json!({"days":1,"offset":-1}),
        json!({"days":1,"offset":3651}),
        json!({"days":1,"offset":0,"delete":true}),
        json!({"days":1,"offset":0,"ids":[5]}),
    ] {
        assert!(inspect("search_photos", args)["error"].is_string());
    }
    for platform in ["ios", "android"] {
        let start=db.run(json!({"op":"start","agent":true,"platform":platform,"goal":"删除今天的照片","grant":"once","model":"example"}));
        for name in ["search_files", "search_photos"] {
            assert!(start["request"]["tools"].to_string().contains(name));
        }
        let id = &start["tasks"][0]["id"];
        let mut result = json!({"op":"search_result","id":id,"photos":true,"status":"trashed","count":0,"partial":false});
        assert!(db.run(result.clone())["error"].is_string());
        result["count"] = json!(3);
        let saved = db.run(result.clone());
        assert!(saved["tasks"][0]["text"]
            .as_str()
            .unwrap()
            .contains("3 张照片"));
        assert!(saved["request"].is_null());
        assert!(db.run(result)["error"].is_string());
    }
}

#[test]
fn deepseek_parallel_and_sparse_stream_keeps_first_tool_call() {
    let db = Workspace::new();
    let mut state = Value::Null;
    // 模拟 DeepSeek 同轮发出两条并行 tool_calls、续帧带空 id/type、以及 finish_reason 后的用量尾帧。
    let events = [
        json!({"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_0","type":"function","function":{"name":"search_files","arguments":"{\"scope\":\"device\","}}]}}]}),
        json!({"choices":[{"delta":{"tool_calls":[{"index":0,"id":"","type":"","function":{"arguments":"\"query\":\"qqmusic\"}"}}]}}]}),
        json!({"choices":[{"delta":{"tool_calls":[{"index":1,"id":"call_1","type":"function","function":{"name":"search_files","arguments":"{\"scope\":\"device\",\"type\":\"audio\"}"}}]}}]}),
        json!({"choices":[{"delta":{},"finish_reason":"tool_calls"}]}),
        json!({"choices":[{"delta":{},"finish_reason":null}],"usage":{"total_tokens":42}}),
    ];
    for (i, ev) in events.into_iter().enumerate() {
        let reply = db.run(json!({
            "op":"agent_frame","api":"chat","state":state,"seq":i + 1,
            "frame":format!("data: {ev}")
        }));
        assert!(reply["error"].is_null(), "frame {}: {reply}", i + 1);
        state = reply["state"].clone();
    }
    let done = db
        .run(json!({"op":"agent_frame","api":"chat","seq":6,"state":state,"frame":"data: [DONE]"}));
    let step = db.run(json!({"op":"inspect","api":"chat","response":done["response"]}));
    assert_eq!(step["callId"], "call_0");
    assert_eq!(step["name"], "search_files");
    assert_eq!(
        step["args"],
        json!({
            "scope":"device","path":"","query":"qqmusic","type":"any",
            "modified_within_days":0,"sort":"relevance","offset":0,"limit":50
        })
    );
    // 非流式多条 tool_calls 同样只保留第一条。
    let batch = db.run(json!({"op":"inspect","api":"chat","response":{"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[
        {"type":"function","id":"a","function":{"name":"list_files","arguments":"{\"scope\":\"device\"}"}},
        {"type":"function","id":"b","function":{"name":"list_files","arguments":"{\"scope\":\"workspace\"}"}}
    ]}}]}}));
    assert_eq!(batch["callId"], "a");
    assert_eq!(batch["items"][0]["tool_calls"].as_array().unwrap().len(), 1);
}

#[test]
fn topic_shift_compacts_old_music_context_for_new_photo_question() {
    let db = Workspace::new();
    let long_music_reply = format!(
        "我挑一首经典的给你 —— **Adele - Someone Like You**。\n\n| # | 文件名 | 大小 |\n|---|----|----|\n{}\n\n如果你想换一首、或者想看某个歌手的歌，告诉我就行。",
        (1..=25)
            .map(|i| format!("| {i} | Song {i} [mqms2].mgg2.flac | 5.7 MB |"))
            .collect::<Vec<_>>()
            .join("\n")
    );
    db.run(json!({"op":"start","agent":true,"model":"deepseek-flash","provider":"deepseek","goal":"我QQ音乐下载了多少首歌","grant":"once","today":"2026-12-24"}));
    db.run(json!({"op":"complete","id":1,"response":{"choices":[{"finish_reason":"stop","message":{"content":long_music_reply}}]}}));

    // 同会话内切换话题问“今天有什么图片”
    let photo_turn = db.run(json!({
        "op":"start","agent":true,"thread":1,"model":"deepseek-flash","provider":"deepseek",
        "goal":"今天有什么图片","grant":"once","today":"2026-12-24"
    }));
    let messages = photo_turn["request"]["messages"].as_array().unwrap();
    let system_prompt = messages[0]["content"].as_str().unwrap();
    assert!(system_prompt.contains("Local date: 2026-12-24"));
    assert!(system_prompt.contains("shifts to a new topic"));
    let old_assistant = messages[2]["content"].as_str().unwrap();
    assert!(old_assistant.contains("[早期无关话题摘要]"));
    assert!(!old_assistant.contains("如果你想换一首"));
    assert!(old_assistant.len() < 300);

    // 导出诊断日志应记录 topicShifted=true 且不泄露密钥
    let logs = db.run(json!({"op":"export_logs","thread":1}));
    assert!(logs["report"].as_str().unwrap().contains("Suyori 诊断日志"));
    assert!(logs["events"].to_string().contains("\"topicShifted\":true"));
}

#[test]
fn harness_step_and_append_enforce_dedup_truncation_and_circuit_breaker() {
    let db = Workspace::new();
    let tool_resp = |id: &str, name: &str, args: Value| {
        json!({"choices":[{"finish_reason":"tool_calls","message":{"content":"先查一下","tool_calls":[{
            "type":"function","id":id,"function":{"name":name,"arguments":args.to_string()}
        }]}}]})
    };
    let req =
        json!({"messages":[{"role":"system","content":"sys"},{"role":"user","content":"查歌"}]});

    // 第 1 步：正常调用 list_files，带分页和排序
    let s1 = db.run(json!({
        "op":"harness_step","api":"chat",
        "response": tool_resp("c1", "list_files", json!({"scope":"device","path":"Music","sort":"modified","order":"desc","offset":0,"limit":50}))
    }));
    assert_eq!(s1["done"], false);
    assert_eq!(s1["duplicate"], false);
    assert_eq!(s1["step"], 1);
    assert_eq!(s1["items"][0]["content"], "先查一下");

    // 构造超大回执（> 24 KiB），harness_append 自动裁剪并保持合法 JSON
    let huge_entries: Vec<Value> = (0..400)
        .map(|i| json!({"name": format!("VeryLongSongFileName_{i:04}_[mqms2].mgg2.flac"), "directory": false, "size": 5700000, "modified": "2026-12-24 03:48"}))
        .collect();
    let a1 = db.run(json!({
        "op":"harness_append","api":"chat","request":req,"state":s1["state"],
        "items":s1["items"],"callId":"c1","name":"list_files",
        "receipt":{"path":"Music","total":400,"files":400,"folders":0,"entries":huge_entries,"has_more":false,"truncated":false}
    }));
    assert_eq!(a1["receiptTruncated"], true);
    assert_eq!(a1["forceText"], false);
    let tool_content = a1["request"]["messages"]
        .as_array()
        .unwrap()
        .last()
        .unwrap()["content"]
        .as_str()
        .unwrap();
    let parsed_receipt: Value = serde_json::from_str(tool_content).unwrap();
    assert_eq!(parsed_receipt["total"], 400);
    assert_eq!(parsed_receipt["receipt_truncated"], true);

    // 第 2 步：完全相同的调用被检测为 duplicate
    let s2 = db.run(json!({
        "op":"harness_step","api":"chat","state":a1["state"],
        "response": tool_resp("c2", "list_files", json!({"scope":"device","path":"Music","sort":"modified","order":"desc","offset":0,"limit":50}))
    }));
    assert_eq!(s2["duplicate"], true);

    // 连续 3 次同一工具报错触发熔断 forceText=true
    let mut state = s2["state"].clone();
    let mut cur_req = a1["request"].clone();
    for i in 1..=3 {
        let step = db.run(json!({
            "op":"harness_step","api":"chat","state":state,
            "response": tool_resp(&format!("err{i}"), "read_text_file", json!({"scope":"workspace","path":format!("missing{i}.txt")}))
        }));
        let app = db.run(json!({
            "op":"harness_append","api":"chat","request":cur_req,"state":step["state"],
            "items":step["items"],"callId":format!("err{i}"),"name":"read_text_file",
            "receipt":{"error":"not_found"}
        }));
        state = app["state"].clone();
        cur_req = app["request"].clone();
        assert_eq!(app["forceText"], i == 3);
    }
    assert_eq!(cur_req["tool_choice"], "none");
}

#[test]
fn new_file_tools_and_log_redaction_work() {
    let db = Workspace::new();
    let inspect = |name: &str, args: Value| {
        db.run(json!({"op":"inspect","api":"chat","response":{"choices":[{"finish_reason":"tool_calls",
        "message":{"tool_calls":[{"type":"function","id":"t1","function":{"name":name,"arguments":args.to_string()}}]}}]}}))
    };

    // edit_text_file 校验
    let ok_edit = inspect(
        "edit_text_file",
        json!({"scope":"workspace","path":"todo.md","old_text":"旧","new_text":"新"}),
    );
    assert_eq!(ok_edit["name"], "edit_text_file");
    assert!(inspect(
        "edit_text_file",
        json!({"scope":"workspace","path":"todo.md","old_text":"","new_text":"新"})
    )["error"]
        .is_string());
    assert!(inspect(
        "edit_text_file",
        json!({"scope":"workspace","path":"todo.md","old_text":"同","new_text":"同"})
    )["error"]
        .is_string());

    // open_file 校验
    assert_eq!(
        inspect("open_file", json!({"scope":"device","path":"Music/a.mp3"}))["args"],
        json!({"scope":"device","path":"Music/a.mp3"})
    );
    assert!(inspect("open_file", json!({"scope":"device","path":""}))["error"].is_string());

    // 日志脱敏校验：绝不泄露 Bearer / sk- 密钥与文件正文
    db.run(json!({
        "op":"log_event","category":"network","level":"error",
        "summary":"请求失败 Bearer super_secret_token_value sk-1234567890abcdef1234",
        "detail":{"content":"隐私文件正文","api_key":"sk-abcdefghijkl123456","status":401}
    }));
    let exported = db.run(json!({"op":"export_logs"}));
    let report = exported["report"].as_str().unwrap();
    assert!(!report.contains("super_secret_token_value"));
    assert!(!report.contains("sk-1234567890abcdef1234"));
    assert!(!report.contains("sk-abcdefghijkl123456"));
    assert!(!report.contains("隐私文件正文"));
    assert!(report.contains("[REDACTED"));
}

#[test]
fn p0_parallel_batch_plan_mode_and_undo_work() {
    let db = Workspace::new();

    // 1. Plan Mode 启动保持工具表不变（保缓存），系统提示注入只读规划指令
    let started = db.run(json!({
        "op":"start","goal":"帮我整理下载目录的 PDF","model":"deepseek-flash","provider":"deepseek",
        "grant":"once","agent":true,"plan_mode":true,"today":"2026-12-24"
    }));
    let sys = started["request"]["messages"][0]["content"]
        .as_str()
        .unwrap();
    assert!(sys.contains("PLAN MODE ACTIVE"));
    let task_id = started["tasks"][0]["id"].as_i64().unwrap();

    // 2. 单轮多工具只读并发：同时调用 list_files + grep_files，harness_step 判定 parallel=true
    let multi_resp = json!({"choices":[{"finish_reason":"tool_calls","message":{
        "content":"同时排查两个目录",
        "tool_calls":[
            {"type":"function","id":"p1","function":{"name":"list_files","arguments":json!({"scope":"device","path":"Download"}).to_string()}},
            {"type":"function","id":"p2","function":{"name":"grep_files","arguments":json!({"scope":"workspace","path":"","pattern":"发票"}).to_string()}}
        ]
    }}]});
    let s1 =
        db.run(json!({"op":"harness_step","api":"chat","response":multi_resp,"plan_mode":true}));
    assert_eq!(s1["done"], false);
    assert_eq!(s1["parallel"], true);
    assert_eq!(s1["calls"].as_array().unwrap().len(), 2);
    assert_eq!(s1["calls"][0]["planBlocked"], false);
    assert_eq!(s1["calls"][1]["planBlocked"], false);

    // 批次拼装回执
    let app = db.run(json!({
        "op":"harness_append_batch","api":"chat","request":started["request"],"state":s1["state"],
        "items":s1["items"],"results":[
            {"callId":"p1","name":"list_files","receipt":{"path":"Download","total":3,"files":3,"folders":0,"entries":[]}},
            {"callId":"p2","name":"grep_files","receipt":{"path":"","pattern":"发票","total_matches":1,"matches":[]}}
        ]
    }));
    assert_eq!(app["forceText"], false);
    assert_eq!(app["state"]["steps"], 2);

    // 3. Plan Mode 下写操作 batch_file_ops 被策略层标记 planBlocked=true
    let batch_resp = json!({"choices":[{"finish_reason":"tool_calls","message":{
        "tool_calls":[{
            "type":"function","id":"b1","function":{
                "name":"batch_file_ops",
                "arguments":json!({"scope":"workspace","operations":[
                    {"op":"make_folder","path":"2026","to":"","content":""},
                    {"op":"move_file","path":"a.pdf","to":"2026/a.pdf","content":""}
                ]}).to_string()
            }
        }]
    }}]});
    let s2 = db.run(json!({"op":"harness_step","api":"chat","response":batch_resp,"state":app["state"],"plan_mode":true}));
    assert_eq!(s2["planBlocked"], true);
    assert_eq!(s2["calls"][0]["alwaysConfirm"], true);

    // 4. update_plan + set_plan 持久化并在任务列表返回
    let plan_steps = json!([
        {"title":"扫描下载目录","status":"done"},
        {"title":"按月份分组整理","status":"in_progress"}
    ]);
    assert_eq!(
        db.run(json!({"op":"set_plan","id":task_id,"steps":plan_steps}))["recorded"],
        true
    );
    let listed = db.run(json!({"op":"list"}));
    assert_eq!(listed["tasks"][0]["plan"].as_array().unwrap().len(), 2);

    // 5. 撤销记录写入、查询与标记已撤销
    let undo_rec = db.run(json!({
        "op":"record_undo","task":task_id,"scope":"workspace","action":"move_file",
        "path":"a.pdf","target_path":"2026/a.pdf","backup_key":"bk_1"
    }));
    let undo_id = undo_rec["id"].as_i64().unwrap();
    let undo_list = db.run(json!({"op":"list_undo","thread":task_id}));
    assert_eq!(undo_list["items"].as_array().unwrap().len(), 1);
    assert_eq!(undo_list["items"][0]["status"], "available");
    assert_eq!(
        db.run(json!({"op":"mark_undone","id":undo_id}))["undone"],
        true
    );
    assert_eq!(
        db.run(json!({"op":"mark_undone","id":undo_id}))["undone"],
        false
    );
}

#[test]
fn p1_p2_p3_memory_compaction_sandbox_skills_mcp_and_gui_guard_work() {
    let db = Workspace::new();

    // P1: 记忆与规则持久化并注入系统提示词尾段
    let mem = db.run(json!({
        "op":"upsert_memory","key":"music_dir","kind":"user_rule",
        "content":"我的歌曲默认放在 Music/qqmusic/song"
    }));
    assert_eq!(mem["saved"], true);
    assert_eq!(
        db.run(json!({"op":"list_memories"}))["items"]
            .as_array()
            .unwrap()
            .len(),
        1
    );

    // P1: custom OpenAI 兼容服务商 + 非破坏性会话压缩
    let t1 = db.run(json!({
        "op":"start","goal":"先记住这批账单","model":"qwen-plus","provider":"custom",
        "grant":"once","agent":true,"today":"2026-12-24"
    }));
    let sys = t1["request"]["messages"][0]["content"].as_str().unwrap();
    assert!(sys.contains("Music/qqmusic/song"));
    assert!(sys.contains("file-organizer"));
    assert!(!t1["request"]["tools"].to_string().contains("ui_observe"));

    let id1 = t1["tasks"][0]["id"].as_i64().unwrap();
    db.run(json!({
        "op":"complete","id":id1,
        "response":{"choices":[{"finish_reason":"stop","message":{"content":"好的，已记录 3 笔账单共 420 元。"}}]}
    }));
    let comp = db.run(json!({"op":"compact_thread","thread":id1}));
    assert_eq!(comp["compacted"], true);
    assert_eq!(comp["coveredTurns"], 1);
    let stats = db.run(json!({"op":"context_stats","thread":id1}));
    assert_eq!(stats["hasCompaction"], true);

    // P1: SSRF 防护 — web_fetch 拒绝私网/回环/非 HTTPS
    let inspect = |name: &str, args: Value| {
        db.run(json!({"op":"inspect","api":"chat","response":{"choices":[{"finish_reason":"tool_calls",
        "message":{"tool_calls":[{"type":"function","id":"x1","function":{"name":name,"arguments":args.to_string()}}]}}]}}))
    };
    assert!(inspect(
        "web_fetch",
        json!({"url":"http://example.com","max_chars":1000})
    )["error"]
        .is_string());
    assert!(inspect(
        "web_fetch",
        json!({"url":"https://127.0.0.1/admin","max_chars":1000})
    )["error"]
        .is_string());
    assert!(inspect(
        "web_fetch",
        json!({"url":"https://192.168.1.1/","max_chars":1000})
    )["error"]
        .is_string());
    assert_eq!(
        inspect(
            "web_fetch",
            json!({"url":"https://example.com/article","max_chars":2000})
        )["name"],
        "web_fetch"
    );

    // P2: 零权限 SQLite 内存计算沙箱（支持精确聚合，拦截写/PRAGMA 注入）
    let rows_json = json!([
        {"category":"餐饮","amount":45.5},
        {"category":"餐饮","amount":34.5},
        {"category":"交通","amount":20.0}
    ])
    .to_string();
    let dq = db.run(json!({
        "op":"run_data_query","rows_json":rows_json,
        "sql":"SELECT category, COUNT(*) AS cnt, SUM(amount) AS total FROM data GROUP BY category ORDER BY total DESC"
    }));
    assert_eq!(dq["row_count"], 2);
    assert_eq!(dq["rows"][0]["category"], "餐饮");
    assert_eq!(dq["rows"][0]["total"], 80.0);
    assert!(db.run(json!({
        "op":"run_data_query","rows_json":rows_json,
        "sql":"DELETE FROM data"
    }))["error"]
        .is_string());

    // P2: Skills 技能目录与按需加载 + 自定义技能保存
    let skill_loaded = db.run(json!({"op":"load_skill","name":"bill-receipt-summary"}));
    assert!(skill_loaded["skill"]["instructions"]
        .as_str()
        .unwrap()
        .contains("run_data_query"));
    assert_eq!(
        db.run(json!({
            "op":"upsert_skill","name":"my-daily-note","description":"每日晚间复盘",
            "triggers":"复盘","body":"1. 汇总今天笔记\n2. 写入 diary.md"
        }))["saved"],
        true
    );

    // P2: MCP Server 配置（拦截私网地址，允许公网 HTTPS）
    assert!(db.run(json!({
        "op":"upsert_mcp_server","name":"local","url":"https://10.0.0.1/mcp"
    }))["error"]
        .is_string());
    assert_eq!(
        db.run(json!({
            "op":"upsert_mcp_server","name":"notion","url":"https://mcp.example.com/v1",
            "tools":[{"name":"search_pages","description":"Search Notion"}]
        }))["saved"],
        true
    );

    // P3: 显式开启 gui_agent_enabled 才注入 GUI 工具；敏感界面与非法 Shizuku 命令强拦截
    let t_gui = db.run(json!({
        "op":"start","goal":"检查当前页面","model":"deepseek-flash","provider":"deepseek",
        "grant":"once","agent":true,"gui_agent_enabled":true
    }));
    assert!(t_gui["request"]["tools"].to_string().contains("ui_observe"));
    assert!(t_gui["request"]["tools"]
        .to_string()
        .contains("shizuku_exec"));
    assert_eq!(
        db.run(json!({"op":"check_gui_screen","package":"com.eg.android.AlipayGphone","summary":"首页"}))
            ["blocked"],
        true
    );
    assert_eq!(
        db.run(
            json!({"op":"check_gui_screen","package":"com.tencent.mm","summary":"请输入支付密码"})
        )["blocked"],
        true
    );
    assert_eq!(
        db.run(json!({"op":"check_gui_screen","package":"com.tencent.mm","summary":"聊天列表"}))
            ["blocked"],
        false
    );
    assert_eq!(
        inspect("shizuku_exec", json!({"command":"pm list packages"}))["name"],
        "shizuku_exec"
    );
    assert!(inspect(
        "shizuku_exec",
        json!({"command":"pm list packages; rm -rf /"})
    )["error"]
        .is_string());
    assert!(inspect("shizuku_exec", json!({"command":"rm -rf /sdcard"}))["error"].is_string());

    // P3: ui_observe 连续 3 次相同 screen_hash 自动熔断 forceText=true
    let mut state: Value = Value::Null;
    let mut req =
        json!({"messages":[{"role":"system","content":"sys"},{"role":"user","content":"看屏幕"}]});
    for i in 1..=3 {
        let resp = json!({"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[{
            "type":"function","id":format!("u{i}"),"function":{"name":"ui_observe","arguments":json!({"include_screenshot": i % 2 == 0}).to_string()}
        }]}}]});
        let step = if state.is_null() {
            db.run(json!({"op":"harness_step","api":"chat","response":resp}))
        } else {
            db.run(json!({"op":"harness_step","api":"chat","response":resp,"state":state}))
        };
        let app = db.run(json!({
            "op":"harness_append","api":"chat","request":req,"state":step["state"],
            "items":step["items"],"callId":format!("u{i}"),"name":"ui_observe",
            "receipt":{"package":"com.demo","screen_hash":"same_hash_123","nodes":[]}
        }));
        state = app["state"].clone();
        req = app["request"].clone();
        assert_eq!(app["forceText"], i == 3);
    }
    assert_eq!(req["tool_choice"], "none");
}

#[test]
fn registry_drives_apps_media_and_policy() {
    let db = Workspace::new();
    let inspect = |tool: &str, args: Value| {
        db.run(json!({"op":"inspect","api":"chat","response":{"choices":[{"finish_reason":"tool_calls",
        "message":{"tool_calls":[{"type":"function","id":"x","function":{"name":tool,"arguments":args.to_string()}}]}}]}}))
    };
    // 加密音乐自动路由到来源 App；普通文件保持原样；显式 app 解析别名。
    let enc = inspect(
        "open_file",
        json!({"scope":"device","path":"Music/qqmusic/song/打扰一下乐团 - Hey Guys [mqms2].mgg2.flac","app":""}),
    );
    assert_eq!(enc["args"]["package_name"], "com.tencent.qqmusic");
    assert_eq!(enc["args"]["app"], "QQ音乐");
    assert_eq!(
        inspect(
            "open_file",
            json!({"scope":"device","path":"Music/a.mp3","app":""})
        )["args"],
        json!({"scope":"device","path":"Music/a.mp3"})
    );
    assert_eq!(
        inspect(
            "open_file",
            json!({"scope":"device","path":"Music/a.mp3","app":"网易云"})
        )["args"]["package_name"],
        "com.netease.cloudmusic"
    );
    // open_app 支持名称、包名与旧参数；拒绝空值和多余字段。
    assert_eq!(
        inspect("open_app", json!({"app":"QQ音乐"}))["args"],
        json!({"app":"QQ音乐","package_name":"com.tencent.qqmusic"})
    );
    assert_eq!(
        inspect("open_app", json!({"package_name":"com.tencent.mm"}))["args"]["app"],
        "微信"
    );
    assert_eq!(
        inspect("open_app", json!({"app":"小众应用"}))["args"]["package_name"],
        ""
    );
    assert!(inspect("open_app", json!({"app":""}))["error"].is_string());
    assert!(inspect("open_app", json!({"app":"微信","x":1}))["error"].is_string());
    // trash_media 只接受互异正整数 ID。
    assert_eq!(
        inspect("trash_media", json!({"ids":[3,1,2],"reason":"今天的截图"}))["args"]["ids"],
        json!([3, 1, 2])
    );
    for bad in [
        json!({"ids":[]}),
        json!({"ids":[0]}),
        json!({"ids":[1,1]}),
        json!({"ids":[1],"path":"a"}),
    ] {
        assert!(inspect("trash_media", bad)["error"].is_string());
    }
    // 注册表元数据：平台过滤与审批级别。
    let android = db.run(json!({"op":"tool_catalog","platform":"android"}));
    let find = |cat: &Value, name: &str| {
        cat["tools"]
            .as_array()
            .unwrap()
            .iter()
            .find(|t| t["name"] == name)
            .cloned()
    };
    assert_eq!(
        find(&android, "trash_media").unwrap()["alwaysConfirm"],
        true
    );
    assert_eq!(find(&android, "open_file").unwrap()["alwaysConfirm"], false);
    assert_eq!(find(&android, "open_file").unwrap()["planBlocked"], true);
    assert_eq!(find(&android, "list_files").unwrap()["parallel"], true);
    assert!(find(&android, "ui_observe").is_none());
    let ios = db.run(json!({"op":"tool_catalog","platform":"ios"}));
    assert!(find(&ios, "trash_media").is_none() && find(&ios, "run_shortcut").is_some());
    let lab = db.run(json!({"op":"tool_catalog","platform":"android","gui_agent_enabled":true}));
    assert!(find(&lab, "ui_observe").is_some());
    // 模型可见的工具名与注册表一致，ask_user 保持第一位。
    let start = db.run(json!({"op":"start","agent":true,"platform":"android","goal":"帮我打开QQ音乐","grant":"once","model":"example"}));
    let tools = start["request"]["tools"].as_array().unwrap();
    assert_eq!(tools[0]["function"]["name"], "ask_user");
    assert_eq!(tools.len(), android["tools"].as_array().unwrap().len());
    let system = start["request"]["messages"][0]["content"].as_str().unwrap();
    assert!(system.contains("Current focus") && system.contains("帮我打开QQ音乐"));
}

#[test]
fn trimmed_page_keeps_cursor_and_topic_shift_ignores_generic_words() {
    let db = Workspace::new();
    let started = db.run(json!({"op":"start","agent":true,"provider":"deepseek","platform":"android","goal":"列出音乐","grant":"once","model":"deepseek-flash"}));
    let resp = json!({"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[
        {"type":"function","id":"l1","function":{"name":"list_files","arguments":json!({"scope":"device","path":"Music/qqmusic/song"}).to_string()}}]}}]});
    let step = db.run(json!({"op":"harness_step","api":"chat","response":resp}));
    let entries: Vec<Value> = (0..200)
        .map(|i| json!({"name":format!("Artist {i} - A Very Long Song Title Number {i} [mqms2].mgg2.flac"),"directory":false,"size":5_700_000,"modified":"2026-12-24 10:00"}))
        .collect();
    let out = db.run(json!({
        "op":"harness_append_batch","api":"chat","request":started["request"],"state":step["state"],"items":step["items"],
        "results":[{"callId":"l1","name":"list_files","receipt":{"path":"Music/qqmusic/song","total":629,"offset":0,"limit":200,"returned":200,"has_more":true,"next_offset":200,"entries":entries}}]
    }));
    assert_eq!(out["receiptTruncated"], true);
    let msgs = out["request"]["messages"].as_array().unwrap();
    let receipt: Value =
        serde_json::from_str(msgs.last().unwrap()["content"].as_str().unwrap()).unwrap();
    let returned = receipt["returned"].as_u64().unwrap();
    assert!(returned < 200);
    assert_eq!(receipt["next_offset"].as_u64().unwrap(), returned);
    assert_eq!(receipt["total"], 629);

    // 「还有今天有什么图片」含泛化词「还有」，仍应判定为从音乐切到图片。
    let db2 = Workspace::new();
    db2.run(json!({"op":"start","agent":true,"model":"deepseek-flash","provider":"deepseek","goal":"我QQ音乐下载了多少首歌","grant":"once"}));
    db2.run(json!({"op":"complete","id":1,"response":{"choices":[{"finish_reason":"stop","message":{"content":"QQ音乐下载了 629 首歌，最近一首是 Adele 的歌曲。"}}]}}));
    let turn = db2.run(json!({"op":"start","agent":true,"thread":1,"model":"deepseek-flash","provider":"deepseek","goal":"还有今天有什么图片","grant":"once"}));
    let system = turn["request"]["messages"][0]["content"].as_str().unwrap();
    assert!(system.contains("shifts to a new topic"));
}
