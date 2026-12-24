use crate::harness::tools::registry::{self, ParamCtx};
use crate::protocol::provider::Platform;
use serde_json::{json, Value};

/// 从工具注册表生成模型可见的工具定义列表（平台与实验室开关过滤，顺序稳定）。
/// OpenAI strict 模式要求 required 包含全部属性；非严格模型（DeepSeek）省略可选字段时由 validate.rs 补齐默认值。
pub fn definitions(
    api: &str,
    platform: Platform,
    strict: bool,
    gui_agent_enabled: bool,
) -> Vec<Value> {
    let ctx = ParamCtx {
        android: matches!(platform, Platform::Android),
    };
    let responses = api == "responses";
    registry::visible(platform, gui_agent_enabled)
        .map(|spec| {
            let properties = (spec.params)(&ctx);
            let keys = properties
                .as_object()
                .map(|o| o.keys().cloned().collect::<Vec<_>>())
                .unwrap_or_default();
            let mut tool = json!({
                "name": spec.name,
                "description": spec.description,
                "parameters": {
                    "type": "object",
                    "properties": properties,
                    "required": keys,
                    "additionalProperties": false
                }
            });
            if strict {
                tool["strict"] = json!(true);
            }
            if responses {
                tool["type"] = json!("function");
                tool
            } else {
                json!({"type": "function", "function": tool})
            }
        })
        .collect()
}
