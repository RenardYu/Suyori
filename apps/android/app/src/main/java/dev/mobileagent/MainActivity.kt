package dev.mobileagent

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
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
class MainActivity : ComponentActivity() {
    private val store: Workspace by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleShareIntent(intent)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = accent, background = paper)) {
                Surface(color = paper) { Home(store) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    @Suppress("DEPRECATION")
    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
        val streamUri: Uri? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
        store.receiveSharedContent(sharedText, listOfNotNull(streamUri))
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
                    val color = when (item) {
                        Provider.OPENAI -> accent
                        Provider.DEEPSEEK -> Color(0xFF4066E8)
                        Provider.CUSTOM -> Color(0xFF1F7A5A)
                    }
                    val desc = if (configured) store.models.getValue(item) else when (item) {
                        Provider.OPENAI -> "OpenAI API"
                        Provider.DEEPSEEK -> "DeepSeek API"
                        Provider.CUSTOM -> "OpenAI 兼容端点（HTTPS）"
                    }
                    ServiceRow(item.label.take(1), color,
                        item.label, desc,
                        if (!configured) "＋ 添加" else if (store.selected == item) "使用中" else "切换",
                        { if (configured) applyChange { it.select(item) } else editing = item },
                        if (configured) ({ editing = item }) else null)
                    if (item != Provider.entries.last()) HorizontalDivider(color = paper)
                }
            } else {
                var draft by remember(provider) { mutableStateOf("") }
                var customUrl by remember(provider) { mutableStateOf(store.customBaseUrl) }
                var deleting by remember { mutableStateOf(false) }
                val token = draft.trim()
                val current = store.models.getValue(provider)
                var model by remember(provider, token) { mutableStateOf(current) }
                var choosing by remember { mutableStateOf(false) }
                val focus = LocalFocusManager.current
                val urlValid = provider != Provider.CUSTOM || customUrl.trim().startsWith("https://")
                val usable = urlValid && (if (token.isEmpty()) saved else token.all { it in '!'..'~' })
                Spacer(Modifier.height(10.dp))
                if (provider == Provider.CUSTOM) {
                    OutlinedTextField(customUrl, { customUrl = it }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("Base URL（如 https://openrouter.ai/api/v1）") })
                    Spacer(Modifier.height(8.dp))
                }
                OutlinedTextField(draft, { draft = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(if (saved) "已保存 API Key，留空沿用" else "API Key") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                TextButton(onClick = { uri.openUri(provider.keyPage) }) { Text("获取 API Key ↗") }
                if (provider == Provider.CUSTOM) {
                    OutlinedTextField(model, { model = it }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("模型 ID（可手填或下方拉取）") })
                    Spacer(Modifier.height(8.dp))
                }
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
                if (choosing) ModelPicker(store, provider, token, if (provider == Provider.CUSTOM) customUrl.trim() else null, model, { choosing = false }) {
                    model = it
                    choosing = false
                }
                Spacer(Modifier.height(12.dp))
                Text(when (provider) {
                    Provider.OPENAI -> "使用 OpenAI API，费用与 ChatGPT 订阅分开计算。"
                    Provider.DEEPSEEK -> "使用 DeepSeek API，按用量计费。"
                    Provider.CUSTOM -> "连接兼容 OpenAI Chat Completions 协议的公网 HTTPS 服务。"
                }, color = Color.DarkGray)
                Text("密钥加密保存在本机，用于获取模型和提交任务。", color = Color.DarkGray)
                Spacer(Modifier.height(24.dp))
                Button({ applyChange { it.save(provider, token, model.trim(), if (provider == Provider.CUSTOM) customUrl.trim() else null) } }, Modifier.fillMaxWidth(),
                    enabled = !store.busy && usable && validModelId(model.trim()) && (token.isNotEmpty() || model.trim() != current || (provider == Provider.CUSTOM && customUrl.trim() != store.customBaseUrl))) { Text("保存并使用") }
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
private fun ModelPicker(store: Workspace, provider: Provider, token: String, customBaseUrl: String?, selected: String,
                        close: () -> Unit, choose: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    var models by remember { mutableStateOf<List<String>?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(refresh) {
        models = null
        message = null
        try {
            models = store.loadModels(provider, token, customBaseUrl).sortedByDescending { it == selected }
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
