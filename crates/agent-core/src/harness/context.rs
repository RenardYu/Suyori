use crate::storage::conversations::StoredTurn;
use crate::storage::memory::CompactionRecord;
use serde_json::{json, Value};
use std::collections::HashSet;

/// 上下文装配总字节预算（与既有 128 KiB 契约对齐，但分层更紧凑，避免无关历史淹没最新提问）。
pub const TOTAL_CONTEXT_BUDGET: usize = 96 * 1024;
const RECENT_FULL_TURNS: usize = 2;
const RECENT_REPLY_LIMIT: usize = 3600;
const OLD_REPLY_LIMIT: usize = 600;
const SHIFTED_REPLY_LIMIT: usize = 160;
const SHIFTED_GOAL_LIMIT: usize = 120;

#[derive(Clone, Debug, Default)]
pub struct ContextTelemetry {
    pub raw_turns: usize,
    pub selected_turns: usize,
    pub compacted_turns: usize,
    pub dropped_turns: usize,
    pub topic_shifted: bool,
    pub current_domain: &'static str,
    pub recent_domain: &'static str,
    pub raw_bytes: usize,
    pub final_bytes: usize,
}

#[derive(Clone, Debug)]
pub struct AssembledContext {
    pub messages: Vec<Value>,
    pub telemetry: ContextTelemetry,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Domain {
    Music,
    Photo,
    Video,
    Document,
    Device,
    General,
}

impl Domain {
    fn id(self) -> &'static str {
        match self {
            Self::Music => "music",
            Self::Photo => "photo",
            Self::Video => "video",
            Self::Document => "document",
            Self::Device => "device",
            Self::General => "general",
        }
    }
}

fn contains_any(lower: &str, patterns: &[&str]) -> bool {
    patterns.iter().any(|p| lower.contains(p))
}

fn detect_domain(text: &str) -> Domain {
    let lower = text.to_lowercase();
    let music = contains_any(
        &lower,
        &[
            "音乐",
            "歌曲",
            "歌手",
            "歌单",
            "播放",
            "听歌",
            "音频",
            "qqmusic",
            "qq音乐",
            "网易云",
            "酷狗",
            "flac",
            "mp3",
            "mgg",
            "mflac",
            "ogg",
            "song",
            "music",
            "audio",
            "唱",
            "一首",
            "专辑",
        ],
    );
    let photo = contains_any(
        &lower,
        &[
            "图片", "照片", "相片", "相册", "截图", "dcim", "pictures", "image", "photo", "jpg",
            "jpeg", "png", "webp", "heic", "壁纸", "图库",
        ],
    );
    let video = contains_any(
        &lower,
        &[
            "视频", "录像", "电影", "mp4", "mkv", "mov", "movies", "video",
        ],
    );
    let document = contains_any(
        &lower,
        &[
            "文档", "笔记", "日记", "pdf", "docx", "xlsx", "txt", "markdown", "合同", "发票",
            "简历", "表格", "csv", "json", "代码", "日志",
        ],
    );
    let device = contains_any(
        &lower,
        &[
            "电量",
            "电池",
            "存储空间",
            "剩余空间",
            "内存",
            "wifi",
            "蓝牙",
            "设置",
            "battery",
            "storage",
        ],
    );

    // 按明确领域优先判定；若同时命中多个领域则归为通用混合请求。
    let hits = [
        (music, Domain::Music),
        (photo, Domain::Photo),
        (video, Domain::Video),
        (document, Domain::Document),
        (device, Domain::Device),
    ];
    let matched: Vec<Domain> = hits
        .into_iter()
        .filter_map(|(ok, d)| ok.then_some(d))
        .collect();
    if matched.len() == 1 {
        matched[0]
    } else {
        Domain::General
    }
}

/// 极短答复（回答 ask_user 选项、“好”、“继续”、“第3个”）通常承接上一轮。
fn is_short_reply(goal: &str) -> bool {
    goal.trim().chars().count() <= 6
}

/// 明确回指上文的强线索。“还有”“这些”“全部”“帮我打开”等泛化词不算，
/// 否则“还有今天有什么图片”会被误判为延续音乐话题。
fn has_back_reference(goal: &str) -> bool {
    let lower = goal.trim().to_lowercase();
    contains_any(
        &lower,
        &[
            "刚才",
            "刚刚",
            "上面",
            "前面",
            "上一",
            "之前",
            "上述",
            "它们",
            "打开它",
            "播放它",
            "删掉它",
            "移动它",
            "继续",
            "下一页",
            "换一",
        ],
    )
}

fn char_bigrams(text: &str) -> HashSet<(char, char)> {
    let chars: Vec<char> = text
        .chars()
        .filter(|c| !c.is_whitespace() && !c.is_ascii_punctuation())
        .map(|c| c.to_ascii_lowercase())
        .collect();
    chars.windows(2).map(|w| (w[0], w[1])).collect()
}

fn overlap_ratio(a: &str, b: &str) -> f32 {
    let sa = char_bigrams(a);
    let sb = char_bigrams(b);
    if sa.is_empty() || sb.is_empty() {
        return 0.0;
    }
    let inter = sa.intersection(&sb).count();
    inter as f32 / sa.len().min(sb.len()) as f32
}

fn truncate_utf8(s: &str, max_bytes: usize) -> &str {
    if s.len() <= max_bytes {
        return s;
    }
    let mut end = max_bytes;
    while end > 0 && !s.is_char_boundary(end) {
        end -= 1;
    }
    &s[..end]
}

/// 对过长的单条回复做结构化压缩：剥离冗长的 Markdown 表格行和尾部泛化追问，保留核心结论与关键路径。
fn compact_reply(reply: &str, max_bytes: usize, aggressive: bool) -> (String, bool) {
    if !aggressive && reply.len() <= max_bytes {
        return (reply.to_owned(), false);
    }

    let mut kept = Vec::new();
    let mut table_rows_skipped = 0usize;
    let mut total_bytes = 0usize;

    for raw_line in reply.lines() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }
        // 激进压缩时去掉模型结尾惯性引导词（如“如果你想换一首/看某个歌手…”），避免下一轮自我锚定。
        if aggressive
            && (line.starts_with("如果你想")
                || line.starts_with("如果你愿意")
                || line.starts_with("如果需要")
                || line.starts_with("告诉我"))
        {
            continue;
        }
        let is_table = line.starts_with('|') && line.ends_with('|');
        if is_table {
            // 保留表头最多 2 行，其余表格明细折叠计数。
            if table_rows_skipped > 0 || aggressive {
                table_rows_skipped += 1;
                continue;
            }
            if kept.iter().filter(|l: &&String| l.starts_with('|')).count() >= 2 {
                table_rows_skipped += 1;
                continue;
            }
        }
        if total_bytes + line.len() + 1 > max_bytes {
            let remain = max_bytes.saturating_sub(total_bytes + 12);
            if remain >= 24 && kept.is_empty() {
                kept.push(format!("{}…", truncate_utf8(line, remain)));
            }
            break;
        }
        total_bytes += line.len() + 1;
        kept.push(line.to_owned());
    }

    if table_rows_skipped > 0 && !aggressive {
        kept.push(format!("[已省略 {table_rows_skipped} 行旧表格明细]"));
    }

    let joined = if kept.is_empty() {
        format!(
            "{}…",
            truncate_utf8(reply.trim(), max_bytes.saturating_sub(4))
        )
    } else {
        kept.join(if aggressive { " " } else { "\n" })
    };
    let final_text = if joined.len() > max_bytes {
        format!("{}…", truncate_utf8(&joined, max_bytes.saturating_sub(4)))
    } else {
        joined
    };
    (final_text, true)
}

/// 生成立即可用的结构化离线摘要（支持零等待 /compact 或模型摘要失败时兜底）。
pub fn build_extractive_summary(turns: &[StoredTurn]) -> String {
    if turns.is_empty() {
        return String::new();
    }
    let mut lines = vec![format!("已压缩早期 {} 轮对话要点：", turns.len())];
    for (idx, t) in turns.iter().enumerate() {
        let g = truncate_utf8(t.goal.trim(), 120);
        let (r, _) = compact_reply(&t.reply, 200, true);
        lines.push(format!("{}. 问：{} | 答：{}", idx + 1, g, r));
        if lines.iter().map(String::len).sum::<usize>() > 4000 {
            break;
        }
    }
    lines.join("\n")
}

/// 结合非破坏性影子压缩记录（DeepSeek Harness surfaceOp 语义）装配上下文。
pub fn assemble_with_compaction(
    turns: &[StoredTurn],
    compaction: Option<&CompactionRecord>,
    current_goal: &str,
    agent: bool,
) -> AssembledContext {
    let Some(comp) = compaction else {
        return assemble(turns, current_goal, agent);
    };
    if !agent {
        return assemble(turns, current_goal, false);
    }
    let recent_turns: Vec<StoredTurn> = turns
        .iter()
        .filter(|t| t.id > comp.up_to_task_id)
        .cloned()
        .collect();
    let mut assembled = assemble(&recent_turns, current_goal, true);
    let summary_user = json!({"role": "user", "content": "[历史对话已压缩为摘要供参考]"});
    let summary_assistant = json!({
        "role": "assistant",
        "content": format!("[早期 {} 轮摘要]\n{}", comp.covered_turns, comp.summary)
    });
    assembled.messages.insert(0, summary_assistant);
    assembled.messages.insert(0, summary_user);
    assembled.telemetry.raw_turns = turns.len();
    assembled.telemetry.compacted_turns += comp.covered_turns;
    assembled.telemetry.final_bytes += comp.summary.len();
    assembled
}

/// 从持久化轮次动态装配模型上下文（DeepSeek Harness / Codex 风格：单源日志 -> 分层预算派生视图）。
/// 非 Agent 传统对话保持 128 KiB 整轮硬截断以兼容既有契约；Agent 模式启用分层压缩与话题切换保护。
pub fn assemble(turns: &[StoredTurn], current_goal: &str, agent: bool) -> AssembledContext {
    let raw_turns = turns.len();
    let raw_bytes: usize = turns.iter().map(|t| t.goal.len() + t.reply.len()).sum();

    if turns.is_empty() {
        return AssembledContext {
            messages: Vec::new(),
            telemetry: ContextTelemetry {
                current_domain: detect_domain(current_goal).id(),
                recent_domain: Domain::General.id(),
                ..ContextTelemetry::default()
            },
        };
    }

    if !agent {
        let mut budget = 128 * 1024usize;
        let mut selected = Vec::new();
        let mut dropped = 0usize;
        for turn in turns.iter().rev() {
            let size = turn.goal.len() + turn.reply.len();
            if size > budget {
                dropped += 1;
                break;
            }
            budget -= size;
            selected.push((turn.goal.clone(), turn.reply.clone()));
        }
        selected.reverse();
        let selected_turns = selected.len();
        let mut final_bytes = 0usize;
        let mut messages = Vec::with_capacity(selected_turns * 2);
        for (q, a) in selected {
            final_bytes += q.len() + a.len();
            messages.push(json!({"role": "user", "content": q}));
            messages.push(json!({"role": "assistant", "content": a}));
        }
        return AssembledContext {
            messages,
            telemetry: ContextTelemetry {
                raw_turns,
                selected_turns,
                compacted_turns: 0,
                dropped_turns: dropped,
                topic_shifted: false,
                current_domain: detect_domain(current_goal).id(),
                recent_domain: Domain::General.id(),
                raw_bytes,
                final_bytes,
            },
        };
    }

    let current_domain = detect_domain(current_goal);
    let recent_window = &turns[turns.len().saturating_sub(3)..];
    let recent_concat = recent_window
        .iter()
        .map(|t| format!("{} {}", t.goal, t.reply))
        .collect::<Vec<_>>()
        .join("\n");
    let recent_domain = match turns
        .last()
        .map(|t| detect_domain(&format!("{} {}", t.goal, t.reply)))
    {
        // 优先看最近一轮；最近一轮混合时再参考最近三轮。
        Some(d) if d != Domain::General => d,
        _ => detect_domain(&recent_concat),
    };
    let short_reply = is_short_reply(current_goal);
    let back_reference = has_back_reference(current_goal);
    let last_goal_overlap = turns
        .last()
        .map(|t| overlap_ratio(current_goal, &t.goal))
        .unwrap_or(0.0);

    // 当前消息明确点名了另一个领域（如从音乐切到图片）即判定为话题切换；
    // 只有极短答复或明确回指（“刚才那首”）才保留旧话题。
    let topic_shifted = !short_reply
        && !back_reference
        && current_domain != Domain::General
        && recent_domain != Domain::General
        && current_domain != recent_domain
        && last_goal_overlap < 0.25;

    let mut budget = TOTAL_CONTEXT_BUDGET;
    let mut selected_pairs: Vec<(String, String)> = Vec::new();
    let mut compacted_turns = 0usize;
    let mut dropped_turns = 0usize;

    // 从新往旧按层级配额筛选与压缩。
    for (rev_idx, turn) in turns.iter().rev().enumerate() {
        let turn_domain = detect_domain(&format!("{} {}", turn.goal, turn.reply));
        let conflicts_after_shift =
            topic_shifted && turn_domain != Domain::General && turn_domain != current_domain;

        let (goal_text, reply_text, was_compacted) = if conflicts_after_shift {
            // 话题已切换且该历史轮属于旧领域：仅保留极简背景索引，彻底阻断旧话题劫持。
            let g = if turn.goal.len() > SHIFTED_GOAL_LIMIT {
                format!("{}…", truncate_utf8(&turn.goal, SHIFTED_GOAL_LIMIT))
            } else {
                turn.goal.clone()
            };
            let (r, _) = compact_reply(&turn.reply, SHIFTED_REPLY_LIMIT, true);
            (g, format!("[早期无关话题摘要] {r}"), true)
        } else if rev_idx < RECENT_FULL_TURNS {
            let (r, c) = compact_reply(&turn.reply, RECENT_REPLY_LIMIT, false);
            (turn.goal.clone(), r, c)
        } else {
            let (r, c) = compact_reply(&turn.reply, OLD_REPLY_LIMIT, true);
            (turn.goal.clone(), r, c)
        };

        let size = goal_text.len() + reply_text.len();
        if size > budget {
            dropped_turns += 1;
            continue;
        }
        budget -= size;
        if was_compacted {
            compacted_turns += 1;
        }
        selected_pairs.push((goal_text, reply_text));
    }

    selected_pairs.reverse();
    let selected_turns = selected_pairs.len();
    let mut final_bytes = 0usize;
    let mut messages = Vec::with_capacity(selected_turns * 2);
    for (q, a) in selected_pairs {
        final_bytes += q.len() + a.len();
        messages.push(json!({"role": "user", "content": q}));
        messages.push(json!({"role": "assistant", "content": a}));
    }

    AssembledContext {
        messages,
        telemetry: ContextTelemetry {
            raw_turns,
            selected_turns,
            compacted_turns,
            dropped_turns,
            topic_shifted,
            current_domain: current_domain.id(),
            recent_domain: recent_domain.id(),
            raw_bytes,
            final_bytes,
        },
    }
}

/// 单轮多步工具循环内的上下文压缩：当累计工具回执体积超过阈值时，压缩较早步骤的大列表/大文本。
pub fn compact_in_turn_messages(api: &str, request: &mut Value) -> usize {
    let key = if api == "responses" {
        "input"
    } else {
        "messages"
    };
    let Some(items) = request.get_mut(key).and_then(Value::as_array_mut) else {
        return 0;
    };

    // 找出所有工具回执条目索引。
    let tool_indices: Vec<usize> = items
        .iter()
        .enumerate()
        .filter_map(|(idx, item)| {
            let is_tool = if api == "responses" {
                item["type"] == "function_call_output"
            } else {
                item["role"] == "tool"
            };
            is_tool.then_some(idx)
        })
        .collect();

    if tool_indices.len() <= 2 {
        return 0;
    }

    let total_tool_bytes: usize = tool_indices
        .iter()
        .map(|&idx| {
            let field = if api == "responses" {
                "output"
            } else {
                "content"
            };
            items[idx][field].as_str().map_or(0, str::len)
        })
        .sum();

    if total_tool_bytes <= 36 * 1024 {
        return 0;
    }

    // 保留最近 2 次工具回执完整原文，压缩更早的大回执。
    let mut compacted_count = 0usize;
    let field = if api == "responses" {
        "output"
    } else {
        "content"
    };
    for &idx in &tool_indices[..tool_indices.len() - 2] {
        if let Some(raw) = items[idx][field].as_str() {
            if let Some(smaller) = crate::harness::tools::truncator::compact_old_receipt(raw) {
                items[idx][field] = json!(smaller);
                compacted_count += 1;
            }
        }
    }
    compacted_count
}

#[cfg(test)]
mod focus_tests {
    use super::*;

    #[test]
    fn generic_words_do_not_mask_topic_shift() {
        assert!(!has_back_reference("还有今天有什么图片"));
        assert!(!has_back_reference("那今天的照片全部给我看看"));
        assert!(has_back_reference("刚才那首歌帮我打开"));
        assert_eq!(detect_domain("今天有什么图片"), Domain::Photo);
    }
}
