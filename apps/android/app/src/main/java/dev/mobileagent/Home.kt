package dev.mobileagent

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal val ink = Color(0xFF181A1E)
internal val mist = Color(0xFFEFEFF1)
internal val quiet = Color(0xFF686A71)
internal val amber = Color(0xFFA34518)
internal enum class Panel { MODELS, ACCESS, CLEAR, UPDATES, FILES, ADVANCED, MEMORY }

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
        } else panel = next
    }
    LaunchedEffect(drawer.isOpen) {
        if (drawer.isOpen) store.checkUpdates()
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
                Text("Suyori", fontSize = 18.sp, color = ink, fontWeight = FontWeight.SemiBold)
                IconButton({ store.open(store.active); focus.clearFocus() }) { Glyph(if (store.active == null) "新建" else "当前任务") }
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                if (current != null) key(current.thread) { Conversation(store, current) }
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
        Panel.FILES -> FilePanel(store) { panel = null }
        Panel.UPDATES -> UpdateSheet(store) { panel = null }
        Panel.ACCESS -> AccessSheet(store) { panel = null }
        Panel.ADVANCED -> AdvancedHubSheet(store, AdvancedTab.SKILLS) { panel = null }
        Panel.MEMORY -> AdvancedHubSheet(store, AdvancedTab.MEMORY) { panel = null }
        Panel.CLEAR -> AlertDialog(onDismissRequest = { panel = null }, title = { Text("清空全部历史？") },
            text = { Text("所有已结束的对话记录都会从本机删除，包括最近 30 条以外的记录。") },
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
private fun CopyAction(text: String, description: String) {
    val context = LocalContext.current
    var copied by remember(text) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1500)
            copied = false
        }
    }
    Row(Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClickLabel = description) {
        context.getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText("Suyori", text))
        copied = true
    }.padding(horizontal = 6.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.size(18.dp)) { Glyph(if (copied) "已复制" else "复制", quiet) }
        if (copied) Text("已复制", color = quiet, fontSize = 12.sp)
    }
}

@Composable
private fun Turn(store: Workspace, job: Record) {
    val context = LocalContext.current
    val live = job.status == "planning" && store.waiting
    val playing = store.playback.id == job.id
    val body = if (playing) store.playback.visible else job.text
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // 参考 ChatGPT 样式：用户气泡支持划选，下方附紧凑复制图标。
        Column(Modifier.align(Alignment.End), horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SelectionContainer {
                Text(job.goal, Modifier.widthIn(max = 300.dp)
                    .background(mist, RoundedCornerShape(22.dp)).padding(horizontal = 16.dp, vertical = 12.dp))
            }
            CopyAction(job.goal, "复制问题")
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (live) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            Text(job.model.ifEmpty { if (job.photoCount) "本机相册" else "历史记录" } + "  ·  " + if (job.status == "planning" && !live) "已中断" else if (live && store.tool != null) "等你选择" else job.label,
                Modifier.padding(start = if (live) 8.dp else 0.dp), color = quiet, fontSize = 13.sp)
        }
        val liveTimeline = if (live || (playing && job.status == "planning")) store.liveTimeline else store.timelineFor(job.id).orEmpty()
        val steps = if (live || (playing && job.status == "planning")) store.activity else job.activity
        val planSteps = if (live || (playing && job.status == "planning")) store.livePlan else job.plan
        if (planSteps.isNotEmpty()) {
            var expanded by remember(job.id) { mutableStateOf(true) }
            val doneCount = planSteps.count { it.status == "done" }
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Color(0xFFF6F7F9),
                border = BorderStroke(1.dp, mist),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        Modifier.fillMaxWidth().clickable { expanded = !expanded },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("执行计划（$doneCount/${planSteps.size}）", fontWeight = FontWeight.SemiBold, fontSize = 13.sp, color = ink)
                        Text(if (expanded) "收起" else "展开", fontSize = 12.sp, color = quiet)
                    }
                    if (expanded) {
                        planSteps.forEach { s ->
                            val mark = when (s.status) {
                                "done" -> "✓"
                                "in_progress" -> "▶"
                                "skipped" -> "–"
                                else -> "○"
                            }
                            val tint = when (s.status) {
                                "done" -> Color(0xFF1F7A5A)
                                "in_progress" -> accent
                                else -> quiet
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                                Text(mark, color = tint, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                Text(s.title, color = if (s.status == "done") quiet else ink, fontSize = 13.sp, lineHeight = 19.sp)
                            }
                        }
                    }
                }
            }
        }
        if (liveTimeline.isNotEmpty()) {
            LiveTimelineView(liveTimeline, live = live)
        } else if (steps.isNotEmpty()) {
            ActivityTimelineView(steps)
        }
        if (body.isNotEmpty()) SelectionContainer {
            if (job.status != "saved" && job.kind == "work" && body.startsWith("# ") && body.contains("\n- [ ] ")) Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(body.lineSequence().first().removePrefix("# "), fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                body.lineSequence().drop(1).filter { it.isNotBlank() }.forEach {
                    Row { Text("○   ", color = quiet); Text(it.removePrefix("- [ ] "), lineHeight = 25.sp) }
                }
            } else MarkdownText(body)
        }
        if (!live && !playing && job.status == "saved" && job.text.isNotEmpty()) {
            val citedPaths = remember(job.text) { extractCitedFilePaths(job.text) }
            if (citedPaths.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    citedPaths.forEach { rel ->
                        AssistChip(
                            onClick = { store.openPathFromReply(rel) },
                            label = {
                                Text(
                                    nameOf(rel),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.widthIn(max = 180.dp)
                                )
                            }
                        )
                    }
                }
            }
        }
        if (job.status == "failed") Text(job.failure.ifBlank { "未能完成这次请求。" }, color = amber)
        if (!live && !playing && !job.active) Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (job.text.isNotEmpty()) CopyAction(job.text, "复制回复")
            if (job.status == "saved" && job.text.isNotEmpty()) Box(Modifier.clip(RoundedCornerShape(8.dp))
                .clickable {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, job.text)
                    context.startActivity(Intent.createChooser(send, "分享"))
                }.padding(horizontal = 6.dp, vertical = 4.dp)) {
                Box(Modifier.size(18.dp)) { Glyph("分享", quiet) }
            }
            if (job.status == "failed" || (job.status == "cancelled" && job.text.isEmpty())) TextButton({
                store.input = job.goal
            }, enabled = store.active == null && store.input.isEmpty()) { Text("重新使用输入") }
        }
    }
}

@Composable
private fun ApprovalMenu(store: Workspace) {
    val job = store.active?.takeIf { it.thread == store.current } ?: return
    val prompt = store.tool
    if (prompt == null && (store.waiting || store.busy)) return
    val focus = LocalFocusManager.current
    LaunchedEffect(job.id, prompt) { focus.clearFocus() }
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp), color = Color.White,
        shadowElevation = 5.dp) {
        key(job.id, prompt) {
            Column(Modifier.heightIn(max = 350.dp).verticalScroll(rememberScrollState()).padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (prompt == null) {
                    val draft = job.status == "review"
                    Text(if (draft) "要把这份清单保存在本机吗？" else "上次回复中断了，已收到的文字会保留。")
                    Row {
                        if (draft) Button({ store.approve(job.id) }) { Text("保留清单") }
                        TextButton({ store.cancel(job.id) }) { Text(if (draft) "放弃保存" else "结束这次回复") }
                    }
                } else if (prompt.action is DeviceAction.Search) SearchMenu(store, prompt, prompt.action)
                else if (prompt.action is DeviceAction.Files) FilePrompt(store, prompt, prompt.action)
                else {
                    val context = LocalContext.current
                    val photos = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
                        prompt.answer.complete(PhotoCount.available(context))
                    }
                    val opening = prompt.action is DeviceAction.Open || prompt.action is DeviceAction.OpenApp ||
                        prompt.action is DeviceAction.OpenUrl || prompt.action is DeviceAction.DraftMessage ||
                        prompt.action is DeviceAction.ShareContent
                    Text(prompt.action.label + "？", fontWeight = FontWeight.SemiBold)
                    Text(when {
                        prompt.action is DeviceAction.UiAct -> "将通过无障碍服务在屏幕上执行操作；银行/支付/密码/验证码界面会自动拦截。"
                        prompt.action is DeviceAction.ShizukuExec -> "将在 Shizuku 白名单下执行该命令并把结果返回给 ${prompt.provider.label}。"
                        prompt.action is DeviceAction.McpCall -> "将调用你连接的 Remote MCP 工具并把返回结果交给 ${prompt.provider.label}。"
                        opening -> "仅打开系统页面或草稿，最终提交或发送由你确认。"
                        else -> "仅将这次查询或操作的结果交给 ${prompt.provider.label} 继续回答。"
                    }, color = quiet, fontSize = 13.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Button({
                            if (prompt.action is DeviceAction.Images && !PhotoCount.available(context)) {
                                photos.launch(PhotoCount.permissions)
                            } else prompt.confirm(remember = false)
                        }) { Text(if (opening) "允许打开" else "允许") }
                        if (!prompt.action.alwaysConfirm) {
                            TextButton({ prompt.confirm(remember = true) }) { Text("本会话允许", fontSize = 13.sp) }
                        }
                        TextButton({ prompt.answer.complete(false) }) { Text("拒绝") }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Composer(store: Workspace, show: (Panel) -> Unit) {
    val focus = LocalFocusManager.current
    val fieldFocus = remember { FocusRequester() }
    val question = store.tasks.find { it.thread == store.current && it.options.isNotEmpty() }
    var showOptions by remember(question?.id) { mutableStateOf(question != null && store.input.isEmpty()) }
    if (question != null && !store.waiting && !store.busy) {
        if (!showOptions) TextButton({ showOptions = true }) { Text("查看选项") }
        else ModalBottomSheet(onDismissRequest = { showOptions = false }, containerColor = Color.White,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 22.dp, end = 22.dp, bottom = 24.dp)) {
                Text(question.text, fontSize = 19.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 12.dp))
                question.options.forEach { answer ->
                    HorizontalDivider(color = mist)
                    Text(answer, Modifier.fillMaxWidth().clickable(enabled = store.input.isEmpty() && store.attachments.isEmpty() && store.active == null) {
                        showOptions = false
                        store.input = answer
                        store.send({}, { show(Panel.MODELS) }, fromOption = true)
                    }.padding(vertical = 16.dp), color = if (store.input.isEmpty()) ink else quiet)
                }
                HorizontalDivider(color = mist)
                Text("自己输入…", Modifier.fillMaxWidth().clickable {
                    showOptions = false
                    fieldFocus.requestFocus()
                }.padding(vertical = 16.dp), color = accent)
            }
        }
    }
    ApprovalMenu(store)
    if (store.guiAgentEnabled && store.waiting) {
        Surface(
            Modifier.fillMaxWidth().padding(bottom = 6.dp),
            shape = RoundedCornerShape(14.dp),
            color = Color(0xFFFFF4ED),
            border = BorderStroke(1.dp, amber.copy(alpha = 0.35f))
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("混合 GUI Agent 运行中", color = amber, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                TextButton({
                    SuyoriAccessibilityService.emergencyPaused = true
                    store.active?.let { store.cancel(it.id) }
                }) { Text("紧急接管/停止", color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }
            }
        }
    }
    store.lastUndo?.let { undo ->
        if (!store.waiting && !store.busy) {
            Surface(
                Modifier.fillMaxWidth().padding(bottom = 6.dp),
                shape = RoundedCornerShape(14.dp),
                color = Color(0xFFF6F7F9),
                border = BorderStroke(1.dp, mist)
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("已改动：${undo.path.ifEmpty { undo.op }}", color = quiet, fontSize = 13.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    TextButton({ store.undoLastChange() }) { Text("撤销改动", fontSize = 13.sp) }
                }
            }
        }
    }
    val canSend = store.canSend
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        store.photosGranted()
    }
    val live = store.waiting
    val scope = rememberCoroutineScope()
    var adding by remember { mutableStateOf(false) }
    var compactNotice by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(compactNotice) {
        if (compactNotice != null) {
            delay(3500)
            compactNotice = null
        }
    }
    compactNotice?.let { msg ->
        Surface(
            Modifier.fillMaxWidth().padding(bottom = 6.dp).clickable { compactNotice = null },
            shape = RoundedCornerShape(14.dp),
            color = Color(0xFFF2F6FF),
            border = BorderStroke(1.dp, accent.copy(alpha = 0.25f))
        ) {
            Text(msg, color = accent, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp))
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty()) store.attach(it)
    }
    Surface(Modifier.fillMaxWidth().padding(vertical = 12.dp), color = Color.White,
        shape = RoundedCornerShape(28.dp), shadowElevation = 6.dp) {
        Column(Modifier.padding(6.dp)) {
            if (store.attachments.isNotEmpty()) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                .padding(start = 10.dp, top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                store.attachments.forEach { file ->
                    InputChip(selected = false, onClick = { store.removeAttachment(file) }, enabled = !store.busy,
                        label = { Text(file.name, Modifier.widthIn(max = 175.dp), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        trailingIcon = { Text("×", fontSize = 18.sp) })
                }
            }
            BasicTextField(store.input, { store.input = it }, Modifier.fillMaxWidth().focusRequester(fieldFocus).padding(horizontal = 14.dp, vertical = 12.dp),
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = ink, fontSize = 17.sp),
                maxLines = 5, decorationBox = { field ->
                    Box {
                        if (store.input.isEmpty()) Text(when {
                            store.current != null -> "继续追问…"
                            else -> "问点什么，或描述想做的事…"
                        }, color = Color(0xFF87898F), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        field()
                    }
                })
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box {
                    IconButton({ adding = true }, enabled = !store.busy && !live) { Glyph("添加") }
                    DropdownMenu(expanded = adding, onDismissRequest = { adding = false }) {
                        DropdownMenuItem(text = { Text("添加文件") }, onClick = {
                            adding = false
                            try { picker.launch(arrayOf("*/*")) }
                            catch (_: android.content.ActivityNotFoundException) { store.error = "系统文件选择器不可用" }
                        })
                        DropdownMenuItem(text = { Text("工作区") }, onClick = { adding = false; show(Panel.FILES) })
                        if (store.current != null) {
                            DropdownMenuItem(text = { Text("压缩上下文") }, onClick = {
                                adding = false
                                scope.launch { compactNotice = store.compactCurrentThread() }
                            })
                        }
                        DropdownMenuItem(text = { Text("记忆管理") }, onClick = { adding = false; show(Panel.MEMORY) })
                    }
                }
                Text(store.mode.label, Modifier.clickable { show(Panel.ACCESS) }.padding(vertical = 6.dp).background(mist, CircleShape)
                    .padding(horizontal = 10.dp, vertical = 7.dp), color = ink, fontSize = 13.sp)
                Spacer(Modifier.width(6.dp))
                Text(
                    if (store.planMode) "规划中" else "规划",
                    Modifier.clickable(enabled = !store.busy && !live) { store.togglePlanMode() }
                        .padding(vertical = 6.dp)
                        .background(if (store.planMode) accent.copy(alpha = 0.14f) else mist, CircleShape)
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    color = if (store.planMode) accent else quiet,
                    fontSize = 13.sp,
                    fontWeight = if (store.planMode) FontWeight.SemiBold else FontWeight.Normal
                )
                Spacer(Modifier.width(6.dp))
                Text((store.effective?.let(store.models::getValue) ?: "选择模型") + " ﹀",
                    Modifier.weight(1f).clickable { show(Panel.MODELS) }.padding(vertical = 10.dp, horizontal = 4.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.End, color = ink, fontSize = 13.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                IconButton({
                    focus.clearFocus()
                    if (live) store.active?.let { store.cancel(it.id) }
                    else store.send({ photos.launch(PhotoCount.permissions) }, { show(Panel.MODELS) })
                }, enabled = !store.writing && (live || canSend)) {
                    Box(Modifier.size(38.dp).background(if (live || canSend) ink else Color(0xFFC7C9CF), CircleShape),
                        contentAlignment = Alignment.Center) { Glyph(if (live) "停止" else "发送", Color.White) }
                }
            }
        }
    }
}
