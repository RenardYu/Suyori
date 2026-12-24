package dev.mobileagent

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

private sealed class MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock()
    data class Paragraph(val text: String) : MdBlock()
    data class CodeBlock(val lang: String, val code: String) : MdBlock()
    data class Table(val headers: List<String>, val rows: List<List<String>>) : MdBlock()
    data class BulletList(val items: List<ListItem>) : MdBlock()
    data class Quote(val text: String) : MdBlock()
    data object Divider : MdBlock()
}

private data class ListItem(val marker: String, val text: String)

private val codeBg = Color(0xFFF3F4F6)
private val tableBorder = Color(0xFFE2E4E9)
private val tableHeaderBg = Color(0xFFF5F6F8)
private val inlineCodeBg = Color(0xFFECEEF2)

private fun isTableSeparator(line: String): Boolean {
    val trimmed = line.trim().removePrefix("|").removeSuffix("|")
    if (!trimmed.contains('-')) return false
    val cells = trimmed.split('|')
    return cells.isNotEmpty() && cells.all { cell ->
        val c = cell.trim()
        c.isNotEmpty() && c.all { it == '-' || it == ':' } && c.contains('-')
    }
}

private fun splitTableRow(line: String): List<String> {
    var trimmed = line.trim()
    if (trimmed.startsWith("|")) trimmed = trimmed.substring(1)
    if (trimmed.endsWith("|")) trimmed = trimmed.substring(0, trimmed.length - 1)
    return trimmed.split('|').map { it.trim() }
}

private val orderedPattern = Regex("""^(\d+)[.)]\s+(.+)$""")
private val headingPattern = Regex("""^(#{1,4})\s+(.+)$""")

private fun parseMarkdown(source: String): List<MdBlock> {
    val lines = source.replace("\r\n", "\n").split('\n')
    val blocks = mutableListOf<MdBlock>()
    var i = 0

    while (i < lines.size) {
        val raw = lines[i]
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            i++
            continue
        }

        // 代码块
        if (trimmed.startsWith("```")) {
            val lang = trimmed.removePrefix("```").trim()
            i++
            val buf = StringBuilder()
            while (i < lines.size && !lines[i].trim().startsWith("```")) {
                if (buf.isNotEmpty()) buf.append('\n')
                buf.append(lines[i])
                i++
            }
            if (i < lines.size) i++
            blocks.add(MdBlock.CodeBlock(lang, buf.toString()))
            continue
        }

        // 分割线
        if (trimmed == "---" || trimmed == "***" || trimmed == "___") {
            blocks.add(MdBlock.Divider)
            i++
            continue
        }

        // 标题
        val hMatch = headingPattern.matchEntire(trimmed)
        if (hMatch != null) {
            blocks.add(MdBlock.Heading(hMatch.groupValues[1].length, hMatch.groupValues[2]))
            i++
            continue
        }

        // GFM 表格（表头 + 分隔行 + 数据行）
        if (trimmed.contains('|') && i + 1 < lines.size && isTableSeparator(lines[i + 1])) {
            val headers = splitTableRow(trimmed)
            i += 2
            val rows = mutableListOf<List<String>>()
            while (i < lines.size) {
                val r = lines[i].trim()
                if (r.isEmpty() || !r.contains('|')) break
                val cells = splitTableRow(r)
                val normalized = List(headers.size) { idx -> cells.getOrElse(idx) { "" } }
                rows.add(normalized)
                i++
            }
            blocks.add(MdBlock.Table(headers, rows))
            continue
        }

        // 引用块
        if (trimmed.startsWith(">")) {
            val quoteLines = mutableListOf<String>()
            while (i < lines.size && lines[i].trim().startsWith(">")) {
                quoteLines.add(lines[i].trim().removePrefix(">").trimStart())
                i++
            }
            blocks.add(MdBlock.Quote(quoteLines.joinToString("\n")))
            continue
        }

        // 无序/有序/任务列表
        if (isListLine(trimmed)) {
            val items = mutableListOf<ListItem>()
            while (i < lines.size && isListLine(lines[i].trim())) {
                items.add(parseListLine(lines[i].trim()))
                i++
            }
            blocks.add(MdBlock.BulletList(items))
            continue
        }

        // 普通段落（合并连续非空普通行）
        val para = mutableListOf<String>()
        while (i < lines.size) {
            val l = lines[i].trim()
            if (l.isEmpty() || l.startsWith("```") || l.startsWith(">") ||
                headingPattern.matches(l) || isListLine(l) ||
                l == "---" || l == "***" || l == "___" ||
                (l.contains('|') && i + 1 < lines.size && isTableSeparator(lines[i + 1]))
            ) break
            para.add(lines[i])
            i++
        }
        if (para.isNotEmpty()) {
            blocks.add(MdBlock.Paragraph(para.joinToString("\n")))
        } else {
            i++
        }
    }
    return blocks
}

private fun isListLine(trimmed: String): Boolean =
    trimmed.startsWith("- ") || trimmed.startsWith("* ") || trimmed.startsWith("• ") ||
        orderedPattern.matches(trimmed)

private fun parseListLine(trimmed: String): ListItem {
    if (trimmed.startsWith("- [ ] ")) return ListItem("○", trimmed.removePrefix("- [ ] "))
    if (trimmed.startsWith("- [x] ") || trimmed.startsWith("- [X] ")) return ListItem("✓", trimmed.drop(6))
    if (trimmed.startsWith("- ") || trimmed.startsWith("* ") || trimmed.startsWith("• ")) {
        return ListItem("•", trimmed.drop(2))
    }
    val ordered = orderedPattern.matchEntire(trimmed)
    if (ordered != null) return ListItem("${ordered.groupValues[1]}.", ordered.groupValues[2])
    return ListItem("•", trimmed)
}

private fun renderInline(text: String): AnnotatedString = buildAnnotatedString {
    var i = 0
    val n = text.length
    while (i < n) {
        // 行内代码 `...`
        if (text[i] == '`') {
            val end = text.indexOf('`', i + 1)
            if (end > i + 1) {
                pushStyle(SpanStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 14.sp,
                    background = inlineCodeBg,
                    color = ink
                ))
                append(" ")
                append(text.substring(i + 1, end))
                append(" ")
                pop()
                i = end + 1
                continue
            }
        }
        // 加粗 **...** 或 __...__
        if (i + 1 < n && ((text[i] == '*' && text[i + 1] == '*') || (text[i] == '_' && text[i + 1] == '_'))) {
            val marker = text.substring(i, i + 2)
            val end = text.indexOf(marker, i + 2)
            if (end > i + 2) {
                pushStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = ink))
                append(renderInline(text.substring(i + 2, end)))
                pop()
                i = end + 2
                continue
            }
        }
        // 删除线 ~~...~~
        if (i + 1 < n && text[i] == '~' && text[i + 1] == '~') {
            val end = text.indexOf("~~", i + 2)
            if (end > i + 2) {
                pushStyle(SpanStyle(textDecoration = TextDecoration.LineThrough, color = quiet))
                append(renderInline(text.substring(i + 2, end)))
                pop()
                i = end + 2
                continue
            }
        }
        // 斜体 *...*
        if (text[i] == '*' && (i + 1 >= n || text[i + 1] != '*')) {
            val end = text.indexOf('*', i + 1)
            if (end > i + 1 && !text.substring(i + 1, end).contains('\n')) {
                pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
                append(text.substring(i + 1, end))
                pop()
                i = end + 1
                continue
            }
        }
        // 链接 [text](url)
        if (text[i] == '[') {
            val closeBracket = text.indexOf("](", i + 1)
            if (closeBracket > i + 1) {
                val closeParen = text.indexOf(')', closeBracket + 2)
                if (closeParen > closeBracket + 2) {
                    pushStyle(SpanStyle(color = accent, textDecoration = TextDecoration.Underline))
                    append(text.substring(i + 1, closeBracket))
                    pop()
                    i = closeParen + 1
                    continue
                }
            }
        }
        append(text[i])
        i++
    }
}

@Composable
internal fun MarkdownText(content: String, modifier: Modifier = Modifier) {
    val blocks = remember(content) { parseMarkdown(content) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        blocks.forEach { block ->
            when (block) {
                is MdBlock.Heading -> {
                    val size = when (block.level) {
                        1 -> 21.sp
                        2 -> 18.sp
                        3 -> 16.sp
                        else -> 15.sp
                    }
                    Text(
                        renderInline(block.text),
                        fontSize = size,
                        fontWeight = FontWeight.SemiBold,
                        color = ink,
                        lineHeight = (size.value + 7).sp,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
                is MdBlock.Paragraph -> {
                    Text(renderInline(block.text), color = ink, fontSize = 16.sp, lineHeight = 25.sp)
                }
                is MdBlock.BulletList -> {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        block.items.forEach { item ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                                Text(
                                    item.marker,
                                    color = quiet,
                                    fontSize = 15.sp,
                                    lineHeight = 24.sp,
                                    modifier = Modifier.widthIn(min = 22.dp)
                                )
                                Text(
                                    renderInline(item.text),
                                    color = ink,
                                    fontSize = 16.sp,
                                    lineHeight = 24.sp,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
                is MdBlock.Quote -> {
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                        Box(Modifier.width(3.dp).fillMaxHeight().background(tableBorder, RoundedCornerShape(2.dp)))
                        Spacer(Modifier.width(10.dp))
                        Text(renderInline(block.text), color = quiet, fontSize = 15.sp, lineHeight = 24.sp)
                    }
                }
                is MdBlock.Divider -> HorizontalDivider(color = tableBorder)
                is MdBlock.CodeBlock -> CodeBlockView(block.lang, block.code)
                is MdBlock.Table -> TableView(block.headers, block.rows)
            }
        }
    }
}

@Composable
private fun CodeBlockView(lang: String, code: String) {
    val context = LocalContext.current
    var copied by remember(code) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1500)
            copied = false
        }
    }
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(codeBg)
            .border(1.dp, tableBorder, RoundedCornerShape(12.dp))
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(lang.ifEmpty { "text" }, color = quiet, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
            Text(
                if (copied) "已复制" else "复制",
                color = if (copied) accent else quiet,
                fontSize = 12.sp,
                modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable {
                    context.getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText("Suyori", code))
                    copied = true
                }.padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }
        HorizontalDivider(color = tableBorder)
        Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(12.dp)) {
            Text(code, fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 20.sp, color = ink)
        }
    }
}

@Composable
private fun TableView(headers: List<String>, rows: List<List<String>>) {
    // 根据内容估算每列宽度，保证表头与数据列严格对齐且横向可平滑滚动。
    val widths = remember(headers, rows) {
        List(headers.size) { col ->
            val maxLen = maxOf(
                headers[col].length,
                rows.maxOfOrNull { it.getOrElse(col) { "" }.length } ?: 0
            )
            when {
                maxLen <= 3 -> 48.dp
                maxLen <= 8 -> 88.dp
                maxLen <= 16 -> 136.dp
                maxLen <= 28 -> 200.dp
                else -> 250.dp
            }
        }
    }
    Box(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .border(1.dp, tableBorder, RoundedCornerShape(12.dp))
            .horizontalScroll(rememberScrollState())
    ) {
        Column {
            Row(Modifier.background(tableHeaderBg)) {
                headers.forEachIndexed { idx, cell ->
                    Text(
                        renderInline(cell),
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        color = ink,
                        modifier = Modifier.width(widths[idx]).padding(horizontal = 10.dp, vertical = 9.dp)
                    )
                }
            }
            rows.forEach { row ->
                HorizontalDivider(color = tableBorder)
                Row {
                    headers.indices.forEach { idx ->
                        Text(
                            renderInline(row.getOrElse(idx) { "" }),
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                            color = ink,
                            modifier = Modifier.width(widths[idx]).padding(horizontal = 10.dp, vertical = 8.dp)
                        )
                    }
                }
            }
        }
    }
}

private val backtickPathRegex = Regex("""`([^`\n]{2,240})`""")

// 从回复正文的行内代码片段中提取合法的本机相对文件路径（用于底部可点开芯片）。
internal fun extractCitedFilePaths(text: String): List<String> {
    val found = LinkedHashSet<String>()
    for (m in backtickPathRegex.findAll(text)) {
        val candidate = m.groupValues[1].trim().trimStart('/').trimEnd('/')
        if (candidate.isEmpty() || candidate.contains("://") || candidate.startsWith(".")) continue
        val last = candidate.substringAfterLast('/')
        val hasExt = '.' in last && last.substringAfterLast('.').length in 1..10
        if (hasExt && validPath(candidate, false)) {
            found.add(candidate)
            if (found.size >= 6) break
        }
    }
    return found.toList()
}
