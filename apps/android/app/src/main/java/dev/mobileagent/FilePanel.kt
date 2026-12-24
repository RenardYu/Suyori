package dev.mobileagent

import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun FolderPicker(store: Workspace) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        if (it != null) store.pickFolder(it)
    }
    TextButton({
        try { picker.launch(store.folder.pickerUri) }
        catch (_: android.content.ActivityNotFoundException) { store.error = "系统文件选择器不可用" }
    }) { Text(if (store.folder.isDefault) "选择文件夹" else "更换文件夹") }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FilePanel(store: Workspace, close: () -> Unit) {
    val resolver = LocalContext.current.contentResolver
    val folder = store.folder
    var preview by remember(folder) { mutableStateOf<FolderEntry?>(null) }
    val entry = preview
    var message by remember(folder, entry) { mutableStateOf("读取中…") }
    var files by remember(folder, entry) { mutableStateOf(emptyList<FolderEntry>()) }
    LaunchedEffect(folder, entry) {
        try {
            if (entry != null) {
                message = withContext(Dispatchers.IO) { folder.read(resolver, entry.name) }.ifEmpty { "空文件" }
            } else {
                files = withContext(Dispatchers.IO) {
                    folder.children(resolver).sortedWith(compareBy({ !it.directory }, { it.name }))
                }
                message = if (files.isEmpty()) "文件夹为空" else ""
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            message = if (entry != null) "只能预览 64 KiB 以内的 UTF-8 文本，请检查文件和权限。" else "无法读取，请重新选择文件夹。"
        }
    }
    ModalBottomSheet(onDismissRequest = close, containerColor = Color.White,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.padding(start = 22.dp, end = 22.dp, bottom = 24.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (entry != null || folder.parent != null) TextButton({
                    if (entry != null) preview = null else store.navigate(folder.parent)
                }) { Text("返回") }
                Text(entry?.name ?: folder.title, Modifier.weight(1f),
                    fontSize = 20.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                TextButton(close) { Text("完成") }
            }
            if (entry == null) {
                Text(if (folder.isDefault) "这里是 Suyori 自己的文件。要找手机里的音乐、下载或文档，直接在对话里说，开启「所有文件访问权限」后会在整个手机存储中查找。"
                    else "此文件夹仅用于这段对话，重启后恢复默认工作区。", color = quiet, fontSize = 14.sp)
                Row {
                    FolderPicker(store)
                    if (!folder.isDefault) TextButton({ store.navigate(null) }) { Text("恢复默认", color = quiet) }
                }
            }
            if (message.isNotEmpty()) SelectionContainer {
                Text(message, Modifier.verticalScroll(rememberScrollState()).padding(vertical = 12.dp), color = ink)
            }
            if (entry == null) LazyColumn {
                items(files) { file ->
                    HorizontalDivider(color = mist)
                    Row(Modifier.fillMaxWidth().clickable {
                        if (file.directory) store.navigate(LocalFolder(file.uri, file.name, folder))
                        else preview = file
                    }.padding(vertical = 15.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(file.name, Modifier.weight(1f), color = ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(if (file.directory) "文件夹  ›" else "预览", color = quiet, fontSize = 13.sp)
                    }
                }
            }
        }
    }
}

// 开启所有文件访问权限。Android 11 起跳转系统设置，旧版本申请读写存储权限。
@Composable
internal fun rememberStorageAccess(onResult: (Boolean) -> Unit): () -> Unit {
    val context = LocalContext.current
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        onResult(StorageAccess.allFiles(context))
    }
    val legacy = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        onResult(StorageAccess.allFiles(context))
    }
    return {
        try {
            if (Build.VERSION.SDK_INT >= 30) settings.launch(StorageAccess.settings(context)) else legacy.launch(StorageAccess.legacy)
        } catch (_: android.content.ActivityNotFoundException) {
            try {
                if (Build.VERSION.SDK_INT >= 30) settings.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                else onResult(false)
            }
            catch (_: Exception) { onResult(false) }
        }
    }
}

@Composable
internal fun FilePrompt(store: Workspace, prompt: ToolPrompt, action: DeviceAction.Files) {
    val context = LocalContext.current
    val requestAccess = rememberStorageAccess { granted ->
        if (store.tool === prompt) {
            prompt.permissionDenied = !granted
            prompt.answer.complete(granted)
        }
    }
    val media = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (store.tool === prompt) {
            prompt.permissionDenied = action !is DeviceAction.FindFiles || !MediaIndex.available(context, action.kind)
            prompt.answer.complete(!prompt.permissionDenied)
        }
    }
    val model = prompt.provider.label
    Text(action.label + "？", fontWeight = FontWeight.SemiBold)
    Text(prompt.place + if (action.path.isEmpty()) "" else "  /  " + action.path, color = quiet, fontSize = 13.sp,
        maxLines = 3, overflow = TextOverflow.Ellipsis)
    when (action) {
        is DeviceAction.FindFiles -> Text("在子文件夹中查找，把匹配的相对路径、总数、大小和修改时间发给 $model。",
            color = quiet, fontSize = 13.sp)
        is DeviceAction.ListFiles -> Text("把这个文件夹的统计数量和本页条目的名称、大小、修改时间发给 $model。",
            color = quiet, fontSize = 13.sp)
        is DeviceAction.GrepFiles -> Text("在文本文件中全文检索「${action.pattern}」，把命中的路径、行号和片段发给 $model。",
            color = quiet, fontSize = 13.sp)
        is DeviceAction.ReadFile -> Text("把文件指定行范围（最多 64 KiB）的正文发给 $model。", color = quiet, fontSize = 13.sp)
        is DeviceAction.ReadDocument -> Text("在本机解析该文档（PDF/Office/EPUB/CSV）的第 ${action.page} 页文字并发送给 $model。",
            color = quiet, fontSize = 13.sp)
        is DeviceAction.MediaMetadata -> Text("仅读取文件尺寸、时长或歌手专辑等元数据发给 $model，不上传原始文件。",
            color = quiet, fontSize = 13.sp)
        is DeviceAction.FindDuplicates -> Text("在本机按大小和哈希查找重复文件，把分组结果和可释放空间发给 $model。",
            color = quiet, fontSize = 13.sp)
        is DeviceAction.StorageBreakdown -> Text("在本机汇总分类占用、最大文件夹和前 ${action.topN} 个大文件并发送给 $model。",
            color = quiet, fontSize = 13.sp)
        is DeviceAction.OpenFile -> Text(
            (if (action.app.isNotEmpty()) "使用「${action.app}」" else "使用手机已安装的系统应用") +
                "打开或播放此文件，不会把文件内容发给 $model。", color = quiet, fontSize = 13.sp)
        is DeviceAction.BatchFileOps -> {
            Text("将依次执行以下 ${action.operations.size} 项文件操作（支持完成后一键撤销）：", color = quiet, fontSize = 13.sp)
            val preview = action.operations.take(12).joinToString("\n") { op ->
                when (op.op) {
                    "make_folder" -> "• 新建文件夹 ${op.path}"
                    "move_file" -> "• 移动 ${op.path} → ${op.to}"
                    "create_text_file" -> "• 新建文件 ${op.path}"
                    "delete_file" -> "• 删除 ${op.path}"
                    else -> "• ${op.op} ${op.path}"
                }
            } + if (action.operations.size > 12) "\n…以及其余 ${action.operations.size - 12} 项" else ""
            FileText(preview)
        }
        is DeviceAction.CreateFile -> {
            FileText(action.content)
            Text("只新建，不覆盖同名文件。", color = quiet, fontSize = 13.sp)
        }
        is DeviceAction.MakeFolder -> Text("在上一级文件夹中新建这个文件夹。", color = quiet, fontSize = 13.sp)
        is DeviceAction.Move -> Text("移到「" + action.to + "」。遇到同名项目会停止，不覆盖。", color = quiet, fontSize = 13.sp)
        is DeviceAction.EditFile -> {
            Text("替换前", color = quiet)
            FileText(action.oldText)
            Text("替换后", color = quiet)
            FileText(action.newText)
        }
        is DeviceAction.Overwrite -> {
            prompt.snapshot?.original?.let {
                Text("原文（仅本机预览）", color = quiet)
                FileText(it)
            }
            Text("覆盖后", color = quiet)
            FileText(action.content)
        }
        is DeviceAction.Delete -> Text(if (prompt.snapshot?.directory == true) "删除这个空文件夹。" else "删除后可能无法恢复。",
            color = MaterialTheme.colorScheme.error)
    }
    if (prompt.needsAccess) {
        Text("需要在系统设置中开启「所有文件访问权限」，Suyori 才能在手机存储中查找和整理文件。" +
            if (action is DeviceAction.FindFiles) "也可以只允许查找系统媒体库中的音乐、照片和视频。" else "",
            color = quiet, fontSize = 13.sp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button({ requestAccess() }) { Text("去开启") }
            if (action is DeviceAction.FindFiles) TextButton({
                if (MediaIndex.available(context, action.kind)) prompt.answer.complete(true)
                else try { media.launch(MediaIndex.permissions) }
                catch (_: Exception) { prompt.permissionDenied = true; prompt.answer.complete(false) }
            }) { Text("仅媒体文件") }
            TextButton({ prompt.answer.complete(false) }) { Text("不允许") }
        }
        return
    }
    val destructive = action is DeviceAction.Existing || action is DeviceAction.BatchFileOps
    val accept = when (action) {
        is DeviceAction.CreateFile, is DeviceAction.MakeFolder -> "新建"
        is DeviceAction.Delete -> "确认删除"
        is DeviceAction.Move -> "移动"
        is DeviceAction.EditFile -> "应用修改"
        is DeviceAction.Overwrite -> "覆盖文件"
        is DeviceAction.BatchFileOps -> "批量执行"
        is DeviceAction.OpenFile -> "打开文件"
        is DeviceAction.ReadFile, is DeviceAction.ReadDocument -> "发送正文"
        is DeviceAction.ListFiles -> "发送列表"
        is DeviceAction.FindFiles, is DeviceAction.GrepFiles, is DeviceAction.FindDuplicates,
        is DeviceAction.StorageBreakdown, is DeviceAction.MediaMetadata -> "允许检查"
    }
    val decline = when (action) {
        is DeviceAction.Write -> "不" + action.verb
        is DeviceAction.OpenFile -> "不打开"
        else -> "不发送"
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Button({ if (store.tool === prompt) prompt.confirm(remember = false) }, colors = if (destructive) ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.error) else ButtonDefaults.buttonColors()) {
            Text(accept)
        }
        if (!action.alwaysConfirm) {
            TextButton({ if (store.tool === prompt) prompt.confirm(remember = true) }) {
                Text("本会话允许", fontSize = 13.sp)
            }
        }
        TextButton({ prompt.answer.complete(false) }) { Text(decline) }
    }
}

@Composable
private fun FileText(content: String) {
    SelectionContainer {
        Text(content.ifEmpty { "（空文件）" }, Modifier.fillMaxWidth().heightIn(max = 160.dp)
            .verticalScroll(rememberScrollState()).padding(8.dp))
    }
}
