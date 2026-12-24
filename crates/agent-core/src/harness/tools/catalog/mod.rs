//! 工具目录：按领域拆分声明，`all()` 汇总为稳定顺序。
//! 新增工具只需在对应领域文件追加一条 ToolSpec，并在 validate.rs 补参数校验。

mod android;
mod core;
mod files;
mod ios;
mod knowledge;
mod phone;

use super::registry::{ParamCtx, ToolSpec};
use serde_json::{json, Value};

pub(crate) fn all() -> Vec<ToolSpec> {
    let mut specs = Vec::with_capacity(64);
    // ask_user 必须保持第一位：既有宿主与测试以 tools[0] 判断 strict 模式。
    specs.extend(core::specs());
    specs.extend(files::specs());
    specs.extend(knowledge::specs());
    specs.extend(phone::specs());
    specs.extend(android::specs());
    specs.extend(ios::specs());
    specs
}

// === 共享参数片段 ===

pub(crate) fn text() -> Value {
    json!({"type":"string"})
}

pub(crate) fn int(min: i64, max: i64) -> Value {
    json!({"type":"integer","minimum":min,"maximum":max})
}

pub(crate) fn scopes(c: &ParamCtx) -> Value {
    if c.android {
        json!({"type":"string","enum":["workspace","device"]})
    } else {
        json!({"type":"string","enum":["workspace"]})
    }
}

pub(crate) fn file_types() -> Value {
    json!({"type":"string","enum":["any","folder","audio","image","video","document"]})
}
