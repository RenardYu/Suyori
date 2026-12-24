package dev.mobileagent

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun Glyph(name: String, tint: Color = ink) {
    Canvas(Modifier.size(24.dp).semantics { contentDescription = name }) {
        scale(size.width / 24f, pivot = Offset.Zero) {
            fun line(x: Int, y: Int, u: Int, v: Int) =
                drawLine(tint, Offset(x.toFloat(), y.toFloat()), Offset(u.toFloat(), v.toFloat()), 2f, StrokeCap.Round)
            when (name) {
                "菜单" -> { line(3,8,21,8); line(3,16,15,16) }
                "搜索" -> { drawCircle(tint, 7.5f, Offset(10f,10f), style = Stroke(2f)); line(16,16,22,22) }
                "发送" -> { line(12,4,12,20); line(5,11,12,4); line(12,4,19,11) }
                "停止" -> drawRoundRect(tint, Offset(6f,6f), Size(12f,12f), CornerRadius(2f))
                "模型配置" -> {
                    line(2,7,7,7); line(13,7,22,7); line(2,17,11,17); line(17,17,22,17)
                    drawCircle(tint,3f,Offset(10f,7f),style=Stroke(2f))
                    drawCircle(tint,3f,Offset(14f,17f),style=Stroke(2f))
                }
                "操作权限" -> {
                    line(3,6,12,2); line(12,2,21,6); line(21,6,20,16); line(20,16,12,22)
                    line(12,22,4,16); line(4,16,3,6); line(8,12,11,15); line(11,15,16,9)
                }
                "高级功能" -> {
                    drawRoundRect(tint, Offset(4f,4f), Size(6.5f,6.5f), CornerRadius(1.8f), style = Stroke(1.8f))
                    drawRoundRect(tint, Offset(13.5f,4f), Size(6.5f,6.5f), CornerRadius(1.8f), style = Stroke(1.8f))
                    drawRoundRect(tint, Offset(4f,13.5f), Size(6.5f,6.5f), CornerRadius(1.8f), style = Stroke(1.8f))
                    drawRoundRect(tint, Offset(13.5f,13.5f), Size(6.5f,6.5f), CornerRadius(1.8f), style = Stroke(1.8f))
                }
                "诊断日志" -> {
                    drawRoundRect(tint, Offset(5f,3f), Size(14f,18f), CornerRadius(2.5f), style = Stroke(1.8f))
                    line(8,9,16,9); line(8,13,16,13); line(8,17,13,17)
                }
                "当前任务" -> { line(4,7,20,7); line(4,12,20,12); line(4,17,14,17) }
                "新建" -> {
                    line(12,4,6,4); line(4,6,4,18); line(6,20,18,20); line(20,18,20,12)
                    line(10,14,21,3); line(10,14,13,13); line(13,13,22,4)
                }
                "复制" -> {
                    drawRoundRect(tint, Offset(9f,9f), Size(11f,11f), CornerRadius(2.5f), style = Stroke(1.8f))
                    line(5,15,4,15); line(4,15,4,5); line(4,5,14,5); line(14,5,14,6)
                }
                "已复制" -> { line(5,12,10,17); line(10,17,19,7) }
                "分享" -> {
                    line(12,4,12,15); line(8,8,12,4); line(12,4,16,8)
                    line(5,14,5,19); line(5,19,19,19); line(19,19,19,14)
                }
                else -> { line(3,12,21,12); line(12,3,12,21) }
            }
        }
    }
}

@Composable
internal fun Sidebar(store: Workspace, show: (Panel) -> Unit, close: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var search by remember { mutableStateOf(false) }
    val matches = store.tasks.filter { it.title.contains(query.trim(), true) || it.goal.contains(query.trim(), true) || it.text.contains(query.trim(), true) }
    ModalDrawerSheet(Modifier.fillMaxWidth(.83f), drawerContainerColor = Color.White, drawerShape = RoundedCornerShape(0.dp)) {
        Column(Modifier.fillMaxSize().imePadding().padding(horizontal = 22.dp, vertical = 12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).clickable(onClickLabel = "版本更新") { show(Panel.UPDATES) },
                    verticalAlignment = Alignment.CenterVertically) {
                    Image(painterResource(R.drawable.suyori), contentDescription = null,
                        modifier = Modifier.size(46.dp).clip(RoundedCornerShape(12.dp)))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.padding(vertical = 4.dp)) {
                        Text(stringResource(R.string.app_name), fontSize = 21.sp, fontWeight = FontWeight.SemiBold, color = ink)
                        val update = store.updates.newer
                        Text(if (update == null) "v${BuildConfig.VERSION_NAME} · 构建 ${BuildConfig.VERSION_CODE}  ›" else "有新版本 · 构建 ${update.code}  ›",
                            color = if (update == null) quiet else accent, fontSize = 13.sp)
                    }
                }
                Surface(shape = CircleShape, color = Color.White, shadowElevation = 2.dp) {
                    IconButton({ search = !search; query = "" }) { if (search) Text("关闭") else Glyph("搜索") }
                }
            }
            if (search) OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(top = 12.dp),
                placeholder = { Text("搜索最近 30 条") }, shape = CircleShape, singleLine = true)
            LazyColumn(Modifier.weight(1f).padding(top = 16.dp)) {
                if (!search) {
                    items(listOf(
                        "模型配置" to Panel.MODELS,
                        "操作权限" to Panel.ACCESS,
                        "高级功能" to Panel.ADVANCED
                    )) { (label, panel) ->
                        Row(Modifier.fillMaxWidth().clickable { show(panel) }.heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                            Glyph(label)
                            Text(label, Modifier.padding(start = 14.dp).weight(1f), fontSize = 16.sp, color = ink)
                            Text(when (panel) {
                                Panel.MODELS -> store.effective?.label ?: "选择模型"
                                Panel.ACCESS -> store.mode.label
                                else -> if (store.guiAgentEnabled) "实验室已开" else "技能 · 记忆 · 日志"
                            }, color = quiet, fontSize = 13.sp)
                        }
                    }
                    item { HorizontalDivider(Modifier.padding(vertical = 18.dp), color = mist) }
                }
                item { Text(if (search) "搜索结果" else "最近记录", color = quiet, fontSize = 13.sp) }
                if (matches.isEmpty()) item { Text(if (search) "没有匹配的记录" else "暂无记录", Modifier.padding(vertical = 18.dp), color = quiet) }
                items(matches, key = { it.thread }) { task ->
                    Row(Modifier.fillMaxWidth().clickable { store.open(task); close() }.heightIn(min = 52.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(task.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = if (store.current == task.thread) accent else ink)
                        if (task.active) Text(task.label, color = accent, fontSize = 12.sp)
                    }
                }
                if (!search && store.tasks.any { !it.active }) item {
                    TextButton({ show(Panel.CLEAR) }, enabled = !store.busy && !store.waiting) { Text("清空历史", color = quiet) }
                }
            }
            Button({ store.open(store.active); close() }, Modifier.heightIn(min = 52.dp)) {
                Glyph(if (store.active == null) "新建" else "当前任务", Color.White)
                Text(if (store.active == null) "  新建" else "  当前任务", fontSize = 16.sp)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AccessSheet(store: Workspace, close: () -> Unit) {
    ModalBottomSheet(onDismissRequest = close, containerColor = Color.White,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 10.dp)) {
            Text("何时需要你批准？", fontWeight = FontWeight.Bold, fontSize = 22.sp, modifier = Modifier.padding(12.dp))
            if (store.waiting) Text("停止接收后可更改权限。", Modifier.padding(12.dp), color = quiet)
            var confirmFull by remember { mutableStateOf(false) }
            if (confirmFull) AlertDialog(onDismissRequest = { confirmFull = false },
                title = { Text("允许自动读写？") },
                text = { Text("模型可自动查找、列出和读取工作区及已授权手机存储中的文件，并把路径和正文发给所选模型，也可自动新建和移动文件。覆盖和删除始终单独确认。") },
                confirmButton = { TextButton({ store.setAccess(AccessMode.FULL); confirmFull = false; close() }) {
                    Text("允许", color = amber)
                } },
                dismissButton = { TextButton({ confirmFull = false }) { Text("取消") } })
            AccessMode.entries.forEach { mode ->
                val selected = mode == store.mode
                val tint = if (mode == AccessMode.FULL) amber else ink
                Row(Modifier.fillMaxWidth().background(if (selected) mist else Color.Transparent, RoundedCornerShape(18.dp))
                    .clickable(enabled = !store.waiting && !store.busy) {
                        if (mode == AccessMode.FULL && !selected) confirmFull = true
                        else { store.setAccess(mode); close() }
                    }.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(mode.label, color = tint, fontWeight = FontWeight.SemiBold)
                        Text(mode.detail, fontSize = 13.sp, color = quiet)
                    }
                    if (selected) Text("✓", color = if (mode == AccessMode.FULL) amber else accent)
                }
            }
            // 系统级文件权限独立于上面的批准模式，只能由用户在系统设置中开关。
            val context = androidx.compose.ui.platform.LocalContext.current
            var storage by remember { mutableStateOf(StorageAccess.allFiles(context)) }
            val requestStorage = rememberStorageAccess { storage = it }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp).clickable { requestStorage() }.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("手机存储", color = ink, fontWeight = FontWeight.SemiBold)
                    Text(if (storage) "已开启所有文件访问权限。Suyori 可在整个手机存储中查找和整理文件，可在系统设置中关闭。"
                        else "未开启。开启后可自己找到 Download、Music、QQ 音乐等文件夹里的文件。",
                        fontSize = 13.sp, color = quiet)
                }
                Text(if (storage) "已开启" else "去开启  ›", color = if (storage) quiet else accent, fontSize = 13.sp)
            }
            Text("照片和手机存储由系统单独授权。覆盖和删除始终要你确认。切换对话、工作区或重启后恢复逐次询问。",
                Modifier.padding(12.dp), color = quiet, fontSize = 13.sp)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun UpdateSheet(store: Workspace, close: () -> Unit) {
    val updates = store.updates
    val uri = LocalUriHandler.current
    val newer = updates.newer
    var openFailed by remember { mutableStateOf(false) }
    val page = newer?.page ?: releasesPage
    ModalBottomSheet(onDismissRequest = close, containerColor = Color.White,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.app_name), fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
            Text("当前版本 v${BuildConfig.VERSION_NAME} · 构建 ${BuildConfig.VERSION_CODE}", color = quiet)
            Text(updates.message)
            Text("在 GitHub 下载以 suyori- 开头的新版 APK，打开后选择「更新」。无需卸载。", color = quiet, fontSize = 14.sp)
            if (openFailed) SelectionContainer { Text(page, color = accent) }
            Button({ openFailed = runCatching { uri.openUri(page) }.isFailure }, Modifier.fillMaxWidth()) {
                Text(if (newer == null) "查看 GitHub 发布页" else "前往 GitHub · 构建 ${newer.code}")
            }
            TextButton({ store.checkUpdates(manual = true) }, Modifier.fillMaxWidth(),
                enabled = !updates.checking) { Text("检查更新") }
        }
    }
}
