package dev.mobileagent

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

internal val accent = Color(0xFF3262ED)
internal val paper = Color(0xFFFAFAFA)
internal val samples = listOf(
    "周末出行：订车票、确认住宿、带充电器",
    "项目发布：跑回归测试、核对版本号、整理更新说明",
    "采购清单：牛奶、咖啡豆、全麦面包"
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = accent, background = paper)) {
                Surface(color = paper) { Home() }
            }
        }
    }
}

@Composable
private fun ServiceRow(letter: String, color: Color, name: String, description: String, action: String,
                       onClick: (() -> Unit)?, edit: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
        .padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(42.dp).background(color, RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
            Text(letter, color = Color.White, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        }
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(name, style = MaterialTheme.typography.titleMedium)
            Text(description, color = Color.DarkGray, style = MaterialTheme.typography.bodySmall)
        }
        Text(action, color = if (onClick == null) Color.Gray else accent, style = MaterialTheme.typography.labelLarge)
        if (edit != null) TextButton(onClick = edit) { Text("管理") }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Settings(store: Workspace, close: () -> Unit) {
    var editing by remember { mutableStateOf<Provider?>(null) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val uri = LocalUriHandler.current
    fun applyChange(action: (Profiles) -> Unit) {
        if (!store.busy) scope.launch { if (store.configure(action)) close() else failed = true }
    }
    ModalBottomSheet(onDismissRequest = { if (!store.busy) close() }, containerColor = Color.White,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
            .padding(start = 24.dp, end = 24.dp, bottom = 28.dp)) {
            val provider = editing
            val saved = provider in store.configured
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(provider?.label ?: "选择模型", Modifier.weight(1f),
                    style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                TextButton(enabled = !store.busy, onClick = {
                    if (provider == null) close() else { editing = null; failed = false }
                }) { Text(if (provider == null) "完成" else "返回") }
            }
            if (provider == null) {
                Text("首次添加只需 API Key，之后点名称即可切换。", color = Color.DarkGray,
                    style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(14.dp))
                Provider.entries.forEach { item ->
                    val configured = item in store.configured
                    ServiceRow(item.label.take(1), if (item == Provider.OPENAI) accent else Color(0xFF4066E8),
                        item.label, if (configured) store.models.getValue(item) else if (item == Provider.OPENAI) "OpenAI API" else "DeepSeek API",
                        if (!configured) "＋ 添加" else if (store.selected == item) "使用中" else "切换",
                        { if (configured) applyChange { it.select(item) } else editing = item },
                        if (configured) ({ editing = item }) else null)
                    HorizontalDivider(color = paper)
                }
                ServiceRow("W", Color(0xFF8054CE), "WorkBuddy", "需要官方应用授权", "待接入", null)
                Spacer(Modifier.height(12.dp))
                Surface(shape = RoundedCornerShape(18.dp), color = paper) {
                    Box(Modifier.padding(horizontal = 12.dp)) {
                        ServiceRow("✓", Color(0xFF62766F), "离线整理", "按标点或换行拆分，不调用 AI",
                            if (!store.cloud) "使用中" else "切换", { applyChange { it.select(null) } })
                    }
                }
            } else {
                var draft by remember(provider) { mutableStateOf("") }
                var deleting by remember { mutableStateOf(false) }
                val token = draft.trim()
                val current = store.models.getValue(provider)
                var model by remember(provider, token) { mutableStateOf(current) }
                var choosing by remember { mutableStateOf(false) }
                val focus = LocalFocusManager.current
                val usable = if (token.isEmpty()) saved else token.all { it in '!'..'~' }
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(draft, { draft = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(if (saved) "已保存 API Key，留空沿用" else "API Key") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                TextButton(onClick = { uri.openUri(provider.keyPage) }) { Text("获取 API Key ↗") }
                Surface(shape = RoundedCornerShape(16.dp), color = paper) {
                    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("任务模型", style = MaterialTheme.typography.bodySmall, color = Color.DarkGray)
                            Text(model, fontWeight = FontWeight.Medium)
                        }
                        TextButton({
                            focus.clearFocus()
                            choosing = true
                        }, enabled = usable && !store.busy) { Text("获取可用模型") }
                    }
                }
                if (choosing) ModelPicker(store, provider, token, model, { choosing = false }) {
                    model = it
                    choosing = false
                }
                Spacer(Modifier.height(12.dp))
                Text(if (provider == Provider.OPENAI) "使用 OpenAI API，费用与 ChatGPT 订阅分开计算。"
                    else "使用 DeepSeek API，按用量计费。", color = Color.DarkGray)
                Text("密钥加密保存在本机，用于获取模型和提交任务。", color = Color.DarkGray)
                Spacer(Modifier.height(24.dp))
                Button({ applyChange { it.save(provider, token, model) } }, Modifier.fillMaxWidth(),
                    enabled = !store.busy && usable && (token.isNotEmpty() || model != current)) { Text("保存并使用") }
                if (saved) TextButton({ deleting = true }, Modifier.fillMaxWidth()) {
                    Text("移除配置", color = MaterialTheme.colorScheme.error)
                }
                if (deleting) AlertDialog(onDismissRequest = { deleting = false },
                    title = { Text("移除 ${provider.label} 配置？") }, text = { Text("本机密钥会被删除，任务历史会保留。") },
                    confirmButton = { TextButton({ deleting = false; applyChange { it.remove(provider) } }) { Text("移除") } },
                    dismissButton = { TextButton({ deleting = false }) { Text("取消") } })
            }
            if (failed) Text("无法更新本机配置，请重试。", color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun ModelPicker(store: Workspace, provider: Provider, token: String, selected: String,
                        close: () -> Unit, choose: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    var models by remember { mutableStateOf<List<String>?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(refresh) {
        models = null
        message = null
        try {
            models = store.loadModels(provider, token).sortedByDescending { it == selected }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ServiceError) {
            message = e.hint
        } catch (_: Exception) {
            message = "无法获取模型，请检查网络后重试。"
        }
    }
    AlertDialog(onDismissRequest = close, containerColor = Color.White,
        title = { Text("可用模型") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val all = models
                when {
                    message != null -> Text(message.orEmpty())
                    all == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    all.isEmpty() -> Text("没有找到可选的文本模型，请检查账号权限。")
                    else -> {
                        Text("来自 ${provider.label}，部分模型可能不支持工具调用。")
                        OutlinedTextField(query, { query = it }, singleLine = true,
                            label = { Text("搜索模型") }, modifier = Modifier.fillMaxWidth())
                        val matches = all.filter { it.contains(query.trim(), ignoreCase = true) }
                        if (matches.isEmpty()) Text("没有匹配的模型")
                        LazyColumn(Modifier.heightIn(max = 320.dp)) {
                            items(matches, key = { it }) { id ->
                                Row(Modifier.fillMaxWidth().clickable { choose(id) }.padding(vertical = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Text(id, Modifier.weight(1f), color = if (id == selected) accent else Color.Black)
                                    if (id == selected) Text("✓", color = accent)
                                }
                                HorizontalDivider(color = paper)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton({ refresh++ }, enabled = models != null || message != null) {
                Text(if (message == null) "刷新" else "重试")
            }
        },
        dismissButton = { TextButton(close) { Text("取消") } })
}
