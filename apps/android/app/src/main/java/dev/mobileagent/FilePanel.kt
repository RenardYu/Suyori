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
        try { picker.launch(store.folder?.uri) }
        catch (_: android.content.ActivityNotFoundException) { store.error = "系统文件选择器不可用" }
    }) { Text(if (store.folder == null) "选择文件夹" else "更换文件夹") }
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
        if (folder == null) return@LaunchedEffect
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
                if (entry != null || folder?.parent != null) TextButton({
                    if (entry != null) preview = null else store.navigate(folder?.parent)
                }) { Text("返回") }
                Text(entry?.name ?: folder?.title ?: "本机文件", Modifier.weight(1f),
                    fontSize = 20.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                TextButton(close) { Text("完成") }
            }
            if (entry == null) {
                Text("工作时可在所选文件夹里查文件、读文本或新建 TXT。每次操作前都会询问你。", color = quiet, fontSize = 14.sp)
                Row {
                    FolderPicker(store)
                    if (folder != null) TextButton({ store.navigate(null) }) { Text("断开", color = quiet) }
                }
            }
            if (folder != null && message.isNotEmpty()) SelectionContainer {
                Text(message, Modifier.verticalScroll(rememberScrollState()).padding(vertical = 12.dp), color = ink)
            }
            if (folder != null && entry == null) LazyColumn {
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
    Text(action.label, fontWeight = FontWeight.SemiBold)
    store.folder?.let { Text("所在文件夹  " + it.title, color = quiet) }
    when (action) {
        is DeviceAction.CreateFile -> {
            SelectionContainer {
                Text(action.content.ifEmpty { "（空文件）" }, Modifier.fillMaxWidth().heightIn(max = 200.dp)
                    .verticalScroll(rememberScrollState()).padding(8.dp))
            }
            Text("只新建文件，不覆盖同名文件。", color = quiet, fontSize = 13.sp)
        }
        else -> Text("将" + (if (action is DeviceAction.ReadFile) "文件正文" else "最多 100 项名称及类型") +
            "发送给 " + prompt.provider.label + " 继续回答。", color = quiet, fontSize = 13.sp)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (store.folder != null) Button({ prompt.answer.complete(true) }) {
            Text(if (action is DeviceAction.CreateFile) "确认新建" else "允许一次")
        }
        FolderPicker(store)
        TextButton({ prompt.answer.complete(false) }) { Text("拒绝") }
    }
}
