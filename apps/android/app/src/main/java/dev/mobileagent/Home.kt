package dev.mobileagent

import android.content.Intent
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch

internal val ink = Color(0xFF181A1E)
internal val mist = Color(0xFFEFEFF1)
internal val quiet = Color(0xFF686A71)
internal val amber = Color(0xFFA34518)
internal enum class Panel { MODELS, ACCESS, CLEAR }

@Composable
internal fun Home(store: Workspace = viewModel()) {
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    var panel by remember { mutableStateOf<Panel?>(null) }
    val current = store.tasks.find { it.thread == store.current }
    fun close() { focus.clearFocus(); scope.launch { drawer.close() } }
    fun show(next: Panel) {
        close()
        if (next == Panel.MODELS && store.active != null) {
            store.error = "请先完成或取消当前任务，再切换模型。"
        } else panel = if (next == Panel.MODELS && store.mode == AccessMode.LOCAL) Panel.ACCESS else next
    }
    ModalNavigationDrawer(drawerState = drawer, drawerContent = {
        Sidebar(store, ::show, ::close)
    }) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                Surface(shape = CircleShape, shadowElevation = 2.dp, color = Color.White) {
                    IconButton({ focus.clearFocus(); scope.launch { drawer.open() } }) { Glyph("菜单") }
                }
                Row(Modifier.background(Color(0xFFE9E9EB), CircleShape).padding(4.dp)) {
                    listOf("chat" to "聊天", "work" to "工作").forEach { (id, label) ->
                        val selected = store.kind == id
                        Box(Modifier.clip(CircleShape).background(if (selected) Color.White else Color.Transparent)
                            .clickable { if (!selected) store.switchTab(id) }
                            .size(84.dp, 40.dp), contentAlignment = Alignment.Center) {
                            Text(label, color = ink, fontSize = 16.sp, fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal)
                        }
                    }
                }
                IconButton({ store.open(store.active); focus.clearFocus() }) { Glyph(if (store.active == null) "新建" else "当前任务") }
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                if (current != null) key(current.thread) { Conversation(store, current) }
                else if (!store.cloud && store.kind == "chat") {
                    TextButton({ show(Panel.MODELS) }) {
                        Text(if (store.mode == AccessMode.LOCAL) "仅本机模式 · 调整权限" else "选择模型，开始聊天")
                    }
                }
            }
            val active = store.active
            if (active != null && current != active) {
                TextButton({ store.open(active) }, Modifier.align(Alignment.CenterHorizontally)) {
                    Text("返回当前任务  ·  " + active.label + "  ›")
                }
            }
            Composer(store, ::show)
        }
    }
    when (panel) {
        Panel.MODELS -> Settings(store) { panel = null }
        Panel.ACCESS -> AccessSheet(store) { panel = null }
        Panel.CLEAR -> AlertDialog(onDismissRequest = { panel = null }, title = { Text("清空全部历史？") },
            text = { Text("所有已结束的聊天和工作记录都会从本机删除，包括最近 30 条以外的记录。") },
            confirmButton = { TextButton({ panel = null; store.clearHistory() }) { Text("清空历史", color = Color.Red) } },
            dismissButton = { TextButton({ panel = null }) { Text("取消") } })
        null -> Unit
    }
    store.error?.let { message ->
        AlertDialog(onDismissRequest = { store.error = null }, text = { Text(message) },
            confirmButton = { TextButton({ store.error = null }) { Text("知道了") } })
    }
}

@Composable
private fun Conversation(store: Workspace, job: Record) {
    if (job.kind == "work") {
        val scroll = rememberScrollState()
        LaunchedEffect(store.preview) {
            if (store.waiting && !scroll.isScrollInProgress) scroll.scrollTo(scroll.maxValue)
        }
        Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 6.dp, vertical = 20.dp)) {
            Turn(store, job)
        }
        return
    }
    val scroll = rememberLazyListState()
    var previous by remember { mutableStateOf(emptyList<Record>()) }
    var cursor by remember(job.id) { mutableLongStateOf(job.id) }
    var loading by remember(job.id) { mutableStateOf(job.id != job.thread) }
    LaunchedEffect(job.id, cursor, loading) {
        if (!loading) return@LaunchedEffect
        try {
            val page = store.earlier(job.thread, cursor)
            previous = if (cursor == job.id) page else page + previous
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            store.error = "无法读取较早的消息"
        }
        loading = false
    }
    LaunchedEffect(job.id) { scroll.scrollToItem(0) }
    LazyColumn(Modifier.fillMaxSize(), state = scroll, reverseLayout = true,
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(28.dp, Alignment.Top)) {
        item(key = job.id) { Turn(store, job) }
        items(previous.asReversed(), key = { it.id }) { Turn(store, it) }
        val first = previous.firstOrNull()?.id ?: job.id
        if (first != job.thread) item {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                TextButton({ cursor = first; loading = true }, enabled = !loading) {
                    Text(if (loading) "读取中…" else "查看更早的消息")
                }
            }
        }
    }
}

@Composable
private fun Turn(store: Workspace, job: Record) {
    val context = LocalContext.current
    val live = job.status == "planning" && store.waiting
    val body = if (live) store.preview.ifEmpty { job.text } else job.text
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(job.goal, Modifier.align(Alignment.End).widthIn(max = 300.dp)
            .background(mist, RoundedCornerShape(22.dp)).padding(horizontal = 16.dp, vertical = 12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (live) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            Text(job.model.ifEmpty { "离线整理" } + "  ·  " + if (job.status == "planning" && !live) "已中断" else job.label,
                Modifier.padding(start = if (live) 8.dp else 0.dp), color = quiet, fontSize = 13.sp)
        }
        if (body.isNotEmpty()) SelectionContainer {
            if (job.kind == "work" && body.startsWith("# ")) Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(body.lineSequence().first().removePrefix("# "), fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                body.lineSequence().drop(1).filter { it.isNotBlank() }.forEach {
                    Row { Text("○   ", color = quiet); Text(it.removePrefix("- [ ] "), lineHeight = 25.sp) }
                }
            } else Text(body, lineHeight = 26.sp)
        }
        if (job.status == "failed") Text(job.failure.ifBlank { "旧版未记录具体失败原因。" }, color = amber)
        if (job.status == "review") Text("确认后保存到本机工作区", color = quiet, fontSize = 13.sp)
        if (job.status == "planning" && !live) Text("仅保留已收到的预览。取消后可重新使用输入。")
        if (!live) Row(verticalAlignment = Alignment.CenterVertically) {
            if (job.active) {
                if (job.status == "review") Button({ store.approve(job.id) }, enabled = !store.busy) { Text("确认保存") }
                TextButton({ store.cancel(job.id) }, enabled = !store.busy) { Text("取消任务", color = quiet) }
            } else {
                val edit = job.status == "saved" && job.kind == "work"
                if (job.kind == "work" || job.status != "saved") TextButton({
                    store.input = if (edit) job.text else job.goal
                    if (job.kind == "work") store.open(null)
                },
                    enabled = store.active == null && store.input.isEmpty()) { Text(if (edit) "基于清单继续修改" else "重新使用输入") }
                if (job.status == "saved" && store.sharing) TextButton({
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, job.text)
                    context.startActivity(Intent.createChooser(send, "分享"))
                }) { Text("分享") }
            }
        }
    }
}

@Composable
private fun Composer(store: Workspace, show: (Panel) -> Unit) {
    val focus = LocalFocusManager.current
    var examples by remember { mutableStateOf(false) }
    val chat = store.kind == "chat"
    val canSend = store.ready && !store.busy && store.active == null
    val live = store.waiting
    Surface(Modifier.fillMaxWidth().padding(vertical = 12.dp), color = Color.White,
        shape = RoundedCornerShape(28.dp), shadowElevation = 6.dp) {
        Column(Modifier.padding(6.dp)) {
            BasicTextField(store.input, { store.input = it }, Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = ink, fontSize = 17.sp),
                maxLines = 5, decorationBox = { field ->
                    Box {
                        if (store.input.isEmpty()) Text(when {
                            chat && store.current != null -> "继续追问…"
                            chat -> "想问点什么？"
                            store.cloud -> "描述你想完成的事…"
                            else -> "整理清单，例如出行：订票、收拾行李"
                        }, color = Color(0xFF87898F), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        field()
                    }
                })
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box {
                    IconButton({ examples = true }) { Glyph("添加") }
                    DropdownMenu(examples, { examples = false }) {
                        val options = if (chat) listOf("解释一个概念", "帮我润色这段话", "总结以下内容") else samples
                        options.forEach { text ->
                            DropdownMenuItem({ Text(text.substringBefore("：")) }, onClick = {
                                store.input += (if (store.input.isBlank()) "" else "\n") + text
                                examples = false
                            })
                        }
                    }
                }
                Text(store.mode.label, Modifier.clickable { show(Panel.ACCESS) }.padding(vertical = 6.dp).background(mist, CircleShape)
                    .padding(horizontal = 10.dp, vertical = 7.dp), color = ink, fontSize = 13.sp)
                Spacer(Modifier.width(6.dp))
                Text((store.effective?.let(store.models::getValue) ?: if (chat) "选择模型" else "离线整理") + " ﹀",
                    Modifier.weight(1f).clickable { show(Panel.MODELS) }.padding(vertical = 10.dp, horizontal = 4.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.End, color = ink, fontSize = 13.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                IconButton({
                    focus.clearFocus()
                    if (live) store.active?.let { store.cancel(it.id) }
                    else if (chat && !store.cloud) show(Panel.MODELS) else store.send()
                }, enabled = live || canSend) {
                    Box(Modifier.size(38.dp).background(if (live || canSend) ink else Color(0xFFC7C9CF), CircleShape),
                        contentAlignment = Alignment.Center) { Glyph(if (live) "停止" else "发送", Color.White) }
                }
            }
        }
    }
}
