package dev.mobileagent

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DiagnosticsSheet(store: Workspace, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var currentOnly by remember { mutableStateOf(store.current != null) }
    var report by remember { mutableStateOf("正在读取日志…") }
    var loading by remember { mutableStateOf(true) }
    var status by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(currentOnly, store.current) {
        loading = true
        status = null
        try {
            report = store.exportDiagnosticLogs(currentOnly)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            report = "无法读取诊断日志，请稍后重试。"
        } finally {
            loading = false
        }
    }

    ModalBottomSheet(
        onDismissRequest = close,
        containerColor = Color.White,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            Modifier.fillMaxWidth().padding(start = 22.dp, end = 22.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("诊断日志", Modifier.weight(1f), fontSize = 21.sp, fontWeight = FontWeight.SemiBold, color = ink)
                TextButton(close) { Text("完成") }
            }
            Text(
                "仅包含上下文装配、工具调用与错误分类，已自动剔除 API Key、鉴权头和文件正文，可直接导出排查问题。",
                color = quiet,
                fontSize = 13.sp,
                lineHeight = 19.sp
            )
            if (store.current != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = currentOnly,
                        onClick = { currentOnly = true },
                        label = { Text("当前对话") }
                    )
                    FilterChip(
                        selected = !currentOnly,
                        onClick = { currentOnly = false },
                        label = { Text("全部记录") }
                    )
                }
            }
            Box(
                Modifier.fillMaxWidth()
                    .heightIn(min = 180.dp, max = 340.dp)
                    .background(Color(0xFFF6F7F9), RoundedCornerShape(12.dp))
                    .border(1.dp, mist, RoundedCornerShape(12.dp))
                    .verticalScroll(rememberScrollState())
                    .padding(12.dp)
            ) {
                SelectionContainer {
                    Text(report, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 18.sp, color = ink)
                }
            }
            status?.let { Text(it, color = accent, fontSize = 13.sp) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = {
                        scope.launch {
                            try {
                                val file = withContext(Dispatchers.IO) {
                                    val dir = File(context.cacheDir, "logs").apply { mkdirs() }
                                    val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                                    File(dir, "suyori-logs-$stamp.txt").apply { writeText(report) }
                                }
                                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                                val share = Intent(Intent.ACTION_SEND)
                                    .setType("text/plain")
                                    .putExtra(Intent.EXTRA_STREAM, uri)
                                    .putExtra(Intent.EXTRA_SUBJECT, "Suyori 诊断日志")
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                context.startActivity(Intent.createChooser(share, "导出诊断日志"))
                                status = "已生成日志文件，请选择导出方式。"
                            } catch (_: Exception) {
                                status = "导出文件失败，可尝试点击「复制日志」。"
                            }
                        }
                    },
                    enabled = !loading,
                    modifier = Modifier.weight(1f)
                ) { Text("导出日志文件") }
                OutlinedButton(
                    onClick = {
                        context.getSystemService(ClipboardManager::class.java)
                            ?.setPrimaryClip(ClipData.newPlainText("Suyori 诊断日志", report))
                        status = "已复制到剪贴板。"
                    },
                    enabled = !loading
                ) { Text("复制日志") }
            }
        }
    }
}
