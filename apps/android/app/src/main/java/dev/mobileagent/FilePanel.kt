package dev.mobileagent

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
            message = if (entry != null) "只能预览 32 KiB 以内的 UTF-8 文本，请检查文件和权限。" else "无法读取，请重新选择文件夹。"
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
                Text(if (folder.isDefault) "这里只显示 Suyori 保存的文件。查找手机文件可选择文件夹，查找相册照片可直接在对话里说。"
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

@Composable
internal fun FilePrompt(store: Workspace, prompt: ToolPrompt, action: DeviceAction.Files) {
    val folder = store.folder
    val resolver = LocalContext.current.contentResolver
    var review by remember(prompt, folder) { mutableStateOf<FileReview?>(null) }
    var error by remember(prompt, folder) { mutableStateOf<String?>(null) }
    var destination by remember(prompt, folder) { mutableStateOf<LocalFolder?>(null) }
    var locate by remember(prompt, folder) { mutableStateOf(action !is DeviceAction.Delete || store.mode == AccessMode.FULL) }
    if (!locate) {
        Text("允许查找「" + (action as DeviceAction.Delete).name + "」？", fontWeight = FontWeight.SemiBold)
        Text("仅在「" + folder.title + "」中查找，删除前会再问你。", color = quiet)
        Row {
            Button({ locate = true }) { Text("允许查找") }
            TextButton({ prompt.answer.complete(false) }) { Text("不查找") }
            FolderPicker(store)
        }
        return
    }
    LaunchedEffect(prompt, folder) {
        if (action !is DeviceAction.Existing) return@LaunchedEffect
        try {
            review = withContext(Dispatchers.IO) { folder.review(resolver, action) }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            error = if (action is DeviceAction.Overwrite) "请检查文件名和写入权限。仅支持 32 KiB 以内的 UTF-8 文本。"
                else "没有找到可操作的文件，请检查文件夹和权限。"
        }
    }
    Text(action.label + "？", fontWeight = FontWeight.SemiBold)
    Text("工作区  " + folder.title, color = quiet)
    if (action is DeviceAction.Existing && review == null) {
        Text(error ?: "正在核对文件…", color = quiet)
    }
    when (action) {
        is DeviceAction.CreateFile -> {
            FileText(action.content)
            Text("只新建文件，不覆盖同名文件。", color = quiet, fontSize = 13.sp)
        }
        is DeviceAction.Overwrite -> {
            review?.original?.let {
                Text("原文（仅本机预览）", color = quiet)
                FileText(it)
            }
            Text("覆盖后", color = quiet)
            FileText(action.content)
        }
        is DeviceAction.Delete -> {
            Text("删除后可能无法恢复。", color = MaterialTheme.colorScheme.error)
        }
        is DeviceAction.Move -> if (review != null) {
            val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
                if (uri != null) destination = runCatching { LocalFolder.selected(uri) }.getOrNull()
            }
            TextButton({
                try { picker.launch(destination?.pickerUri ?: folder.pickerUri) }
                catch (_: android.content.ActivityNotFoundException) { store.error = "系统文件选择器不可用" }
            }) { Text(destination?.let { "移至  " + it.title + "  ›" } ?: "选择目标文件夹") }
            Text("保留原文件名，遇到同名文件会停止。", color = quiet, fontSize = 13.sp)
        }
        else -> Text("将" + (if (action is DeviceAction.ReadFile) "文件正文" else "最多 100 项名称及类型") +
            "发送给 " + prompt.provider.label + " 继续回答。", color = quiet, fontSize = 13.sp)
    }
    val ready = (action !is DeviceAction.Existing || review != null) &&
        (action !is DeviceAction.Move || destination != null)
    val destructive = action is DeviceAction.Delete || action is DeviceAction.Overwrite
    val accept = when (action) {
        is DeviceAction.CreateFile -> "新建文件"
        is DeviceAction.Delete -> "确认删除"
        is DeviceAction.Move -> "移到这里"
        is DeviceAction.Overwrite -> "覆盖文件"
        is DeviceAction.ReadFile -> "发送正文"
        DeviceAction.ListFiles -> "发送列表"
    }
    val decline = if (action is DeviceAction.Write) "不" + action.verb else "不发送"
    Row(verticalAlignment = Alignment.CenterVertically) {
        Button({
            if (store.tool === prompt && store.folder == folder) prompt.confirm(review, destination)
        }, enabled = ready, colors = if (destructive) ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.error) else ButtonDefaults.buttonColors()) {
            Text(accept)
        }
        TextButton({ prompt.answer.complete(false) }) { Text(decline) }
        FolderPicker(store)
    }
}

@Composable
private fun FileText(content: String) {
    SelectionContainer {
        Text(content.ifEmpty { "（空文件）" }, Modifier.fillMaxWidth().heightIn(max = 160.dp)
            .verticalScroll(rememberScrollState()).padding(8.dp))
    }
}
