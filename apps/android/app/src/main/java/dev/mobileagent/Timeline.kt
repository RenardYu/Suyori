package dev.mobileagent

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

internal enum class TimelineKind { MESSAGE, THOUGHT, TOOL }

internal enum class TimelineStatus { RUNNING, WAITING_CONFIRM, DONE, SKIPPED, ERROR }

internal data class TimelineItem(
    val id: String,
    val kind: TimelineKind,
    val title: String,
    val toolTag: String = "",
    val inputPreview: String = "",
    val outputPreview: String = "",
    val badge: String = "",
    val status: TimelineStatus = TimelineStatus.RUNNING,
    val startedAt: Long = System.currentTimeMillis(),
    val elapsedMs: Long? = null
)

private val timelineDoneDot = Color(0xFF1F8F5F)
private val timelineWaitDot = Color(0xFFD97706)
private val timelineErrorDot = Color(0xFFD94A38)
private val timelineMutedDot = Color(0xFFA0A5AF)
private val timelineLineColor = Color(0xFFE5E7EB)
private val timelineCardBg = Color(0xFFF7F8FA)
private val timelineCardBorder = Color(0xFFE6E8EE)
private val timelineTagBg = Color(0xFFECEEF3)

private fun formatElapsed(ms: Long): String {
    val sec = ms / 1000.0
    return when {
        ms < 1000L -> "${ms}ms"
        sec < 10.0 -> String.format("%.1fs", sec)
        else -> "${ms / 1000}s"
    }
}

private fun formatBytesShort(bytes: Long): String {
    if (bytes < 1024L) return "${bytes}B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format("%.1fKB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format("%.1fMB", mb)
    return String.format("%.2fGB", mb / 1024.0)
}

internal fun toolDisplayTag(toolKey: String): String = when (toolKey) {
    "list_files" -> "List"
    "search_files" -> "Search"
    "grep_files" -> "Grep"
    "read_text_file" -> "Read"
    "read_document" -> "Doc"
    "query_media" -> "Media"
    "search_photos" -> "Photos"
    "trash_media" -> "Trash"
    "open_app" -> "App"
    "open_file" -> "Open"
    "open_url" -> "Web"
    "web_search" -> "WebSearch"
    "web_fetch" -> "Fetch"
    "run_data_query" -> "SQL"
    "batch_file_ops" -> "Batch"
    "storage_breakdown" -> "Storage"
    "find_duplicates" -> "Dedup"
    "update_plan" -> "Plan"
    "calendar_query", "calendar_create" -> "Calendar"
    "contacts_search" -> "Contacts"
    "mcp_call" -> "MCP"
    else -> toolKey.ifEmpty { "Tool" }
}

// 精简脱敏的工具入参摘要，用于时间线卡片的 IN 栏展示。
internal fun formatToolInput(action: DeviceAction, args: JSONObject): String {
    val parts = mutableListOf<String>()
    val keys = args.keys()
    while (keys.hasNext()) {
        val k = keys.next()
        if (k == "content" || k == "rows_json") {
            val len = args.optString(k).length
            parts.add("$k=(${len} chars)")
            continue
        }
        val v = args.opt(k)
        val rendered = when (v) {
            is String -> if (v.isEmpty()) continue else if (v.length > 72) v.take(72) + "…" else v
            is JSONArray -> "[${v.length()} 项]"
            else -> v?.toString().orEmpty()
        }
        if (rendered.isNotEmpty() && rendered != "0" && rendered != "false" && rendered != "-1") {
            parts.add("$k=$rendered")
        }
    }
    return parts.joinToString("  ·  ").ifEmpty { action.label }
}

// 精简脱敏的工具回执摘要，用于时间线卡片的 OUT 栏展示（不泄露文件全文或敏感信息）。
internal fun formatToolOutput(receipt: JSONObject): String {
    val err = receipt.optString("error")
    if (err.isNotEmpty()) {
        val hint = receipt.optString("hint")
        return if (hint.isNotEmpty()) "error: $err\n$hint" else "error: $err"
    }
    val lines = mutableListOf<String>()
    val status = receipt.optString("status")
    if (status.isNotEmpty()) {
        val target = receipt.optString("path").ifEmpty { receipt.optString("app") }.ifEmpty { receipt.optString("package") }
        lines.add(if (target.isNotEmpty()) "$status · $target" else status)
    }
    if (receipt.has("total")) {
        val total = receipt.optInt("total")
        val returned = receipt.optInt("returned", -1)
        val size = receipt.optLong("total_size", -1L)
        val head = buildString {
            append("共 $total 项")
            if (size > 0L) append("（${formatBytesShort(size)}）")
            if (returned in 0 until total) append("，本次返回 $returned 项")
        }
        lines.add(head)
    } else if (receipt.has("total_matches")) {
        val total = receipt.optInt("total_matches")
        val plus = if (receipt.optBoolean("truncated")) "+" else ""
        val returned = receipt.optInt("returned", 0)
        lines.add("命中 $total$plus 项，本次返回 $returned 项")
    }
    receipt.optJSONArray("folders")?.let { folders ->
        val preview = (0 until minOf(folders.length(), 4)).mapNotNull { i ->
            val f = folders.optJSONObject(i) ?: return@mapNotNull null
            "${f.optString("folder")} (${f.optInt("count")})"
        }
        if (preview.isNotEmpty()) lines.add("目录分布: " + preview.joinToString(" · "))
    }
    val listKey = listOf("entries", "matches", "items", "apps", "results").firstOrNull { receipt.optJSONArray(it) != null }
    if (listKey != null) {
        val arr = receipt.getJSONArray(listKey)
        val sampleCount = minOf(arr.length(), 4)
        for (i in 0 until sampleCount) {
            val item = arr.optJSONObject(i) ?: continue
            val name = item.optString("path").ifEmpty { item.optString("name") }.ifEmpty { item.optString("title") }
            if (name.isNotEmpty()) lines.add("• $name")
        }
        if (arr.length() > sampleCount) lines.add("… 其余 ${arr.length() - sampleCount} 项")
    }
    val hint = receipt.optString("hint")
    if (hint.isNotEmpty()) lines.add(hint)
    if (lines.isEmpty()) {
        if (receipt.has("battery_percent")) lines.add("电量 ${receipt.optInt("battery_percent")}%")
        else if (receipt.has("available_bytes")) lines.add("可用空间 ${formatBytesShort(receipt.optLong("available_bytes"))}")
        else if (receipt.has("steps")) lines.add("计划已更新（${receipt.optInt("steps")} 步）")
        else if (receipt.has("rows")) lines.add("查询返回 ${receipt.optJSONArray("rows")?.length() ?: 0} 行")
        else lines.add("已完成")
    }
    return lines.joinToString("\n")
}

// Claude Code 风格实时执行时间线：支持思考秒表、工具实时执行状态、等待确认提示、以及可展开的 IN / OUT 卡片。
@Composable
internal fun LiveTimelineView(items: List<TimelineItem>, live: Boolean) {
    val hasRunning = live && items.any { it.status == TimelineStatus.RUNNING }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(hasRunning) {
        while (hasRunning) {
            now = System.currentTimeMillis()
            delay(500L)
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items.forEachIndexed { idx, item ->
            val hasNext = idx < items.lastIndex
            when (item.kind) {
                TimelineKind.MESSAGE -> {
                    if (item.title.isNotBlank()) {
                        SelectionContainer { MarkdownText(item.title) }
                    }
                }
                TimelineKind.THOUGHT -> {
                    val elapsed = item.elapsedMs ?: (now - item.startedAt).coerceAtLeast(0L)
                    val label = if (item.status == TimelineStatus.RUNNING && live) {
                        "思考中 · ${(elapsed / 1000L).coerceAtLeast(1L)}s"
                    } else {
                        "已思考 ${formatElapsed(elapsed)}"
                    }
                    TimelineRow(status = item.status, showConnector = hasNext) {
                        Text(label, color = quiet, fontSize = 13.sp)
                    }
                }
                TimelineKind.TOOL -> {
                    val elapsed = item.elapsedMs ?: (now - item.startedAt).coerceAtLeast(0L)
                    // 运行中/等待确认或报错时默认展开，已完成时默认紧凑可点开，避免长对话刷屏。
                    var expanded by remember(item.id) {
                        mutableStateOf(item.status != TimelineStatus.DONE)
                    }
                    LaunchedEffect(item.status) {
                        if (item.status == TimelineStatus.ERROR) expanded = true
                    }
                    TimelineRow(status = item.status, showConnector = hasNext) {
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { expanded = !expanded }.padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                if (item.toolTag.isNotEmpty()) {
                                    Text(
                                        item.toolTag,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        fontFamily = FontFamily.Monospace,
                                        color = ink,
                                        modifier = Modifier.background(timelineTagBg, RoundedCornerShape(5.dp)).padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                                Text(
                                    item.title,
                                    color = if (item.status == TimelineStatus.RUNNING) ink else quiet,
                                    fontSize = 13.sp,
                                    fontWeight = if (item.status == TimelineStatus.RUNNING) FontWeight.Medium else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                val rightNote = when (item.status) {
                                    TimelineStatus.RUNNING -> "${(elapsed / 1000L).coerceAtLeast(1L)}s"
                                    TimelineStatus.WAITING_CONFIRM -> "待确认"
                                    else -> listOf(item.badge, formatElapsed(elapsed)).filter { it.isNotEmpty() }.joinToString(" · ")
                                }
                                if (rightNote.isNotEmpty()) {
                                    Text(
                                        rightNote,
                                        color = if (item.status == TimelineStatus.WAITING_CONFIRM) timelineWaitDot else quiet,
                                        fontSize = 12.sp
                                    )
                                }
                            }
                            if (expanded && (item.inputPreview.isNotEmpty() || item.outputPreview.isNotEmpty())) {
                                ToolIoCard(item.inputPreview, item.outputPreview, item.status == TimelineStatus.RUNNING)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TimelineRow(status: TimelineStatus, showConnector: Boolean, content: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.Top) {
        Column(
            Modifier.width(18.dp).fillMaxHeight(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(Modifier.height(20.dp), contentAlignment = Alignment.Center) {
                if (status == TimelineStatus.RUNNING) {
                    CircularProgressIndicator(Modifier.size(11.dp), strokeWidth = 1.6.dp, color = accent)
                } else {
                    val dotColor = when (status) {
                        TimelineStatus.DONE -> timelineDoneDot
                        TimelineStatus.WAITING_CONFIRM -> timelineWaitDot
                        TimelineStatus.ERROR -> timelineErrorDot
                        TimelineStatus.SKIPPED -> timelineMutedDot
                        TimelineStatus.RUNNING -> accent
                    }
                    Box(Modifier.size(7.dp).clip(CircleShape).background(dotColor))
                }
            }
            if (showConnector) {
                Box(Modifier.width(1.dp).weight(1f).background(timelineLineColor))
            }
        }
        Spacer(Modifier.width(6.dp))
        Box(Modifier.weight(1f)) { content() }
    }
}

@Composable
private fun ToolIoCard(inputPreview: String, outputPreview: String, running: Boolean) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = timelineCardBg,
        border = BorderStroke(1.dp, timelineCardBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (inputPreview.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                    Text("IN", color = quiet, fontSize = 11.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, modifier = Modifier.width(26.dp))
                    Text(inputPreview, color = ink, fontSize = 12.sp, lineHeight = 17.sp, fontFamily = FontFamily.Monospace, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            }
            if (outputPreview.isNotEmpty()) {
                if (inputPreview.isNotEmpty()) HorizontalDivider(color = timelineCardBorder)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                    Text("OUT", color = quiet, fontSize = 11.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, modifier = Modifier.width(26.dp))
                    Text(outputPreview, color = quiet, fontSize = 12.sp, lineHeight = 17.sp, fontFamily = FontFamily.Monospace, maxLines = 6, overflow = TextOverflow.Ellipsis)
                }
            } else if (running) {
                if (inputPreview.isNotEmpty()) HorizontalDivider(color = timelineCardBorder)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("OUT", color = quiet, fontSize = 11.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, modifier = Modifier.width(26.dp))
                    Text("正在执行…", color = quiet, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                }
            }
        }
    }
}

// 历史已保存任务的活动记录也用同款竖向时间线圆点展示。
@Composable
internal fun ActivityTimelineView(steps: List<ActivityLine>) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        steps.forEachIndexed { idx, step ->
            if (step.text.isNotEmpty()) {
                SelectionContainer { MarkdownText(step.text) }
            }
            val status = when {
                step.label.startsWith("已完成") -> TimelineStatus.DONE
                step.label.startsWith("已拒绝") || step.label.startsWith("未完成") -> TimelineStatus.ERROR
                else -> TimelineStatus.SKIPPED
            }
            TimelineRow(status = status, showConnector = idx < steps.lastIndex) {
                Text(step.label, color = quiet, fontSize = 13.sp, lineHeight = 19.sp)
            }
        }
    }
}
