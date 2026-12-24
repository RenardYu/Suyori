use serde_json::{json, Value};

/// 单条工具回执允许注入模型上下文的最大字节数，避免单步大列表淹没对话窗口。
pub const RECEIPT_BUDGET_BYTES: usize = 24 * 1024;

/// 步内旧工具输出压缩后的目标预算。
const COMPACT_ARRAY_KEEP: usize = 5;
const COMPACT_TEXT_KEEP: usize = 400;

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

/// 保证单条工具回执合法 JSON 且不超过预算。
pub fn bound_receipt(mut receipt: Value, budget: usize) -> (String, bool) {
    let serialized = receipt.to_string();
    if serialized.len() <= budget {
        return (serialized, false);
    }

    // 优先裁剪列表类字段（entries / matches / groups / results / top_files），保留 total/has_more 等聚合统计。
    for key in ["entries", "matches", "groups", "results", "top_files"] {
        if receipt.get(key).and_then(Value::as_array).is_some() {
            while receipt[key].as_array().map_or(0, Vec::len) > 1
                && receipt.to_string().len() > budget
            {
                if let Some(arr) = receipt.get_mut(key).and_then(Value::as_array_mut) {
                    let half = (arr.len() / 2).max(1);
                    arr.truncate(half);
                }
            }
            if let Some(obj) = receipt.as_object_mut() {
                let returned = obj[key].as_array().map_or(0, Vec::len);
                obj.insert("receipt_truncated".into(), json!(true));
                obj.insert("returned".into(), json!(returned));
                // 分页结果被裁剪后必须同步续页游标，否则模型会跳过被裁掉的条目。
                if let Some(offset) = obj.get("offset").and_then(Value::as_u64) {
                    obj.insert("next_offset".into(), json!(offset + returned as u64));
                    obj.insert("has_more".into(), json!(true));
                    obj.insert(
                        "hint".into(),
                        json!("Result was trimmed to fit context. Call again with offset=next_offset and a smaller limit to see the rest."),
                    );
                }
            }
            let out = receipt.to_string();
            if out.len() <= budget {
                return (out, true);
            }
        }
    }

    // 其次裁剪正文类字段（text）。
    if let Some(text) = receipt
        .get("text")
        .and_then(Value::as_str)
        .map(str::to_owned)
    {
        let keep = budget.saturating_sub(512).max(256);
        let clipped = truncate_utf8(&text, keep);
        if let Some(obj) = receipt.as_object_mut() {
            obj.insert("text".into(), json!(clipped));
            obj.insert("truncated".into(), json!(true));
            obj.insert("receipt_truncated".into(), json!(true));
        }
        let out = receipt.to_string();
        if out.len() <= budget {
            return (out, true);
        }
    }

    // 兜底摘要，确保合法 JSON。
    let fallback = json!({
        "receipt_truncated": true,
        "summary": truncate_utf8(&serialized, budget.saturating_sub(64).max(128))
    })
    .to_string();
    (fallback, true)
}

/// 在单轮多步循环内压缩较早步骤的庞大工具输出，保留统计信息与少量样例，释放上下文注意力。
pub fn compact_old_receipt(raw: &str) -> Option<String> {
    if raw.len() <= 2048 {
        return None;
    }
    let mut val = serde_json::from_str::<Value>(raw).ok()?;
    let obj = val.as_object_mut()?;
    if obj.get("compacted").and_then(Value::as_bool) == Some(true) {
        return None;
    }
    let mut changed = false;
    for key in ["entries", "matches"] {
        if let Some(arr) = obj.get_mut(key).and_then(Value::as_array_mut) {
            if arr.len() > COMPACT_ARRAY_KEEP {
                let omitted = arr.len() - COMPACT_ARRAY_KEEP;
                arr.truncate(COMPACT_ARRAY_KEEP);
                obj.insert("compacted_omitted".into(), json!(omitted));
                obj.insert("compacted".into(), json!(true));
                changed = true;
            }
        }
    }
    if let Some(text) = obj.get("text").and_then(Value::as_str).map(str::to_owned) {
        if text.len() > COMPACT_TEXT_KEEP {
            let head = truncate_utf8(&text, COMPACT_TEXT_KEEP);
            obj.insert(
                "text".into(),
                json!(format!("{head}\n...[earlier read compacted]")),
            );
            obj.insert("compacted".into(), json!(true));
            changed = true;
        }
    }
    changed.then(|| val.to_string())
}
