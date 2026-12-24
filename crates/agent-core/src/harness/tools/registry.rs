//! 工具注册表：每个工具只在 catalog 中声明一次（名称、平台、副作用、审批级别、描述、参数）。
//! 模型可见的 schema、并发调度、Plan Mode 拦截、确认策略和宿主元数据全部从这里派生，
//! 避免多处手写列表互相漂移（参考 Codex ToolRouter / Claude Code Tool 定义的单一事实来源）。

use crate::harness::tools::catalog;
use crate::protocol::provider::Platform;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::sync::OnceLock;

/// 工具在哪些平台、哪些开关下对模型可见。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Availability {
    All,
    Android,
    Ios,
    /// 仅 Android 且用户在实验室显式开启 GUI Agent。
    AndroidGuiLab,
}

/// 工具副作用。决定并发、Plan Mode 和默认审批。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Effect {
    /// 只读查询：同轮可并发。
    Read,
    /// 只改会话内状态（计划、记忆）：可并发，Plan Mode 允许。
    State,
    /// 需要与用户交互或读取前台界面：串行，Plan Mode 允许。
    Interact,
    /// 唤起外部应用或系统界面：串行，Plan Mode 拦截。
    External,
    /// 改写用户数据：串行，Plan Mode 拦截。
    Mutating,
}

/// 审批级别。宿主据此决定能否用访问模式或“本会话允许”跳过确认。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Approval {
    /// 按宿主访问模式（请求批准 / 帮我批准 / 完全访问）决定。
    ByAccessMode,
    /// 每次都必须在设备上确认，不能被会话记忆或完全访问跳过。
    EveryTime,
}

/// 参数生成上下文（部分枚举随平台变化）。
pub struct ParamCtx {
    pub android: bool,
}

pub struct ToolSpec {
    pub name: &'static str,
    pub availability: Availability,
    pub effect: Effect,
    pub approval: Approval,
    pub description: &'static str,
    pub params: fn(&ParamCtx) -> Value,
}

impl ToolSpec {
    pub fn parallel_safe(&self) -> bool {
        matches!(self.effect, Effect::Read | Effect::State)
    }

    pub fn blocked_in_plan_mode(&self) -> bool {
        matches!(self.effect, Effect::External | Effect::Mutating)
    }

    pub fn always_confirm(&self) -> bool {
        self.approval == Approval::EveryTime
    }

    pub fn available(&self, platform: Platform, gui_agent_enabled: bool) -> bool {
        let android = matches!(platform, Platform::Android);
        match self.availability {
            Availability::All => true,
            Availability::Android => android,
            Availability::Ios => !android,
            Availability::AndroidGuiLab => android && gui_agent_enabled,
        }
    }
}

struct Registry {
    specs: Vec<ToolSpec>,
    index: HashMap<&'static str, usize>,
}

fn registry() -> &'static Registry {
    static REGISTRY: OnceLock<Registry> = OnceLock::new();
    REGISTRY.get_or_init(|| {
        let specs = catalog::all();
        let mut index = HashMap::with_capacity(specs.len());
        for (i, spec) in specs.iter().enumerate() {
            // 名称重复属于编程错误，测试中会立即暴露。
            assert!(
                index.insert(spec.name, i).is_none(),
                "重复的工具名：{}",
                spec.name
            );
        }
        Registry { specs, index }
    })
}

/// 按声明顺序返回全部工具（顺序稳定，便于命中 Prompt Cache）。
pub fn all() -> &'static [ToolSpec] {
    &registry().specs
}

pub fn find(name: &str) -> Option<&'static ToolSpec> {
    let reg = registry();
    reg.index.get(name).map(|&i| &reg.specs[i])
}

/// 当前平台与开关下可见的工具。
pub fn visible(
    platform: Platform,
    gui_agent_enabled: bool,
) -> impl Iterator<Item = &'static ToolSpec> {
    all()
        .iter()
        .filter(move |s| s.available(platform, gui_agent_enabled))
}

fn effect_id(effect: Effect) -> &'static str {
    match effect {
        Effect::Read => "read",
        Effect::State => "state",
        Effect::Interact => "interact",
        Effect::External => "external",
        Effect::Mutating => "mutating",
    }
}

/// 宿主可读的工具元数据（不含参数 schema），用于确认卡片、权限面板和诊断。
pub fn describe(platform: Platform, gui_agent_enabled: bool) -> Value {
    let tools: Vec<Value> = visible(platform, gui_agent_enabled)
        .map(|s| {
            json!({
                "name": s.name,
                "effect": effect_id(s.effect),
                "parallel": s.parallel_safe(),
                "planBlocked": s.blocked_in_plan_mode(),
                "alwaysConfirm": s.always_confirm(),
            })
        })
        .collect();
    json!({"v": 1, "platform": platform.id(), "tools": tools})
}
