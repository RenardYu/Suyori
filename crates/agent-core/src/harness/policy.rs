//! 工具调度策略：全部从工具注册表派生，供 Harness 并行调度、Plan Mode 拦截和会话级权限记忆共用。
//! 未注册的工具名一律按最保守策略处理（串行、Plan Mode 拦截、每次确认）。

use crate::harness::tools::registry;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ToolConcurrency {
    /// 纯只读或纯状态更新，同轮可并发执行。
    ReadOnlyParallel,
    /// 写操作、系统弹窗或外部副作用，必须串行执行。
    ExclusiveSerial,
}

pub fn concurrency(name: &str) -> ToolConcurrency {
    match registry::find(name) {
        Some(spec) if spec.parallel_safe() => ToolConcurrency::ReadOnlyParallel,
        _ => ToolConcurrency::ExclusiveSerial,
    }
}

/// 在只读 Plan Mode 下禁止执行的写/副作用工具。
pub fn blocked_in_plan_mode(name: &str) -> bool {
    registry::find(name).is_none_or(|spec| spec.blocked_in_plan_mode())
}

/// 是否属于高危动作（禁止通过“本会话允许”或完全访问静默跳过，必须每次确认）。
pub fn always_requires_confirm(name: &str) -> bool {
    registry::find(name).is_none_or(|spec| spec.always_confirm())
}
