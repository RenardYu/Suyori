package dev.mobileagent

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

// 高级功能中心：把技能与 MCP、记忆与规则、高级实验室和诊断日志统一收口到同一 Tab 面板。
internal enum class AdvancedTab(val label: String) {
    SKILLS("技能与 MCP"),
    MEMORY("记忆管理"),
    LAB("实验室"),
    LOGS("诊断日志")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AdvancedHubSheet(store: Workspace, initialTab: AdvancedTab = AdvancedTab.SKILLS, close: () -> Unit) {
    var selected by remember(initialTab) { mutableStateOf(initialTab) }
    ModalBottomSheet(
        onDismissRequest = close,
        containerColor = Color.White,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            Modifier.fillMaxWidth().imePadding().padding(start = 22.dp, end = 22.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("高级功能", Modifier.weight(1f), fontSize = 21.sp, fontWeight = FontWeight.Bold, color = ink)
                TextButton(close) { Text("完成") }
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AdvancedTab.entries.forEach { tab ->
                    FilterChip(
                        selected = selected == tab,
                        onClick = { selected = tab },
                        label = { Text(tab.label, fontSize = 13.sp) }
                    )
                }
            }
            HorizontalDivider(color = mist)
            Column(
                Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                when (selected) {
                    AdvancedTab.SKILLS -> SkillsMcpContent(store)
                    AdvancedTab.MEMORY -> MemoryContent(store)
                    AdvancedTab.LAB -> LabContent(store)
                    AdvancedTab.LOGS -> DiagnosticsContent(store)
                }
            }
        }
    }
}

@Composable
internal fun MemoryContent(store: Workspace) {
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var key by remember { mutableStateOf("") }
    var content by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf("user_rule") }
    var status by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) { items = store.listMemories() }

    Text("这些规则与手机习惯会自动注入每次 Agent 对话，你可以随时编辑或删除。", color = quiet, fontSize = 13.sp)
    if (store.current != null) {
        Surface(shape = RoundedCornerShape(12.dp), color = Color(0xFFF6F7F9), border = BorderStroke(1.dp, mist)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(Modifier.weight(1f)) {
                    Text("当前会话上下文", fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = ink)
                    Text("手动压缩早期轮次为摘要（不删除可见历史）", fontSize = 12.sp, color = quiet)
                }
                TextButton(onClick = {
                    scope.launch {
                        status = store.compactCurrentThread()
                    }
                }) { Text("压缩上下文") }
            }
        }
    }
    OutlinedTextField(key, { key = it }, Modifier.fillMaxWidth(), singleLine = true,
        label = { Text("简短标识（如 music_dir / tone）") })
    OutlinedTextField(content, { content = it }, Modifier.fillMaxWidth(), minLines = 2, maxLines = 4,
        label = { Text("规则或习惯内容") })
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        FilterChip(selected = kind == "user_rule", onClick = { kind = "user_rule" }, label = { Text("用户规则") })
        FilterChip(selected = kind == "auto_memory", onClick = { kind = "auto_memory" }, label = { Text("设备记忆") })
        Spacer(Modifier.weight(1f))
        Button(
            enabled = key.isNotBlank() && content.isNotBlank(),
            onClick = {
                scope.launch {
                    items = store.saveMemory(key.trim(), content.trim(), kind)
                    key = ""; content = ""
                    status = "已保存记忆"
                }
            }
        ) { Text("保存") }
    }
    status?.let { Text(it, color = accent, fontSize = 13.sp) }
    HorizontalDivider(color = mist)
    if (items.isEmpty()) Text("暂无保存的记忆与规则。", color = quiet, fontSize = 14.sp)
    items.forEach { item ->
        val k = item.optString("key")
        val c = item.optString("content")
        val t = if (item.optString("kind") == "user_rule") "规则" else "记忆"
        Surface(shape = RoundedCornerShape(12.dp), color = Color(0xFFF6F7F9)) {
            Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("[$t] $k", fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = ink)
                    Text(c, fontSize = 13.sp, color = quiet)
                }
                TextButton({
                    scope.launch { items = store.deleteMemory(k) }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            }
        }
    }
}

@Composable
internal fun SkillsMcpContent(store: Workspace) {
    val scope = rememberCoroutineScope()
    var tab by remember { mutableIntStateOf(0) }
    var skills by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var servers by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var mcpName by remember { mutableStateOf("") }
    var mcpUrl by remember { mutableStateOf("") }
    var mcpToken by remember { mutableStateOf("") }
    var skillName by remember { mutableStateOf("") }
    var skillDesc by remember { mutableStateOf("") }
    var skillBody by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        skills = store.listSkills()
        servers = store.listMcpServers()
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = tab == 0, onClick = { tab = 0 }, label = { Text("Skills 技能 (${skills.size})") })
        FilterChip(selected = tab == 1, onClick = { tab = 1 }, label = { Text("Remote MCP (${servers.size})") })
    }
    msg?.let { Text(it, color = accent, fontSize = 13.sp) }

    if (tab == 0) {
        skills.forEach { s ->
            val builtin = s.optBoolean("builtin", false)
            val name = s.optString("name")
            Surface(shape = RoundedCornerShape(12.dp), color = Color(0xFFF6F7F9)) {
                Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(name + if (builtin) " · 内置" else "", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Text(s.optString("description"), fontSize = 12.sp, color = quiet)
                    }
                    if (!builtin) {
                        TextButton({ scope.launch { skills = store.deleteSkill(name) } }) {
                            Text("删除", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
        HorizontalDivider(color = mist)
        Text("添加自定义技能（仅指令，不执行原生代码）", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        OutlinedTextField(skillName, { skillName = it }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text("英文标识（如 daily-review）") })
        OutlinedTextField(skillDesc, { skillDesc = it }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text("一句话说明") })
        OutlinedTextField(skillBody, { skillBody = it }, Modifier.fillMaxWidth(), minLines = 3, maxLines = 6,
            label = { Text("步骤与规则说明（Markdown）") })
        Button(
            enabled = skillName.isNotBlank() && skillDesc.isNotBlank() && skillBody.isNotBlank(),
            onClick = {
                scope.launch {
                    skills = store.saveSkill(skillName.trim(), skillDesc.trim(), skillBody.trim())
                    skillName = ""; skillDesc = ""; skillBody = ""
                    msg = "技能已保存"
                }
            }
        ) { Text("保存技能") }
    } else {
        Text("支持标准公网 HTTPS Remote MCP（JSON-RPC 2.0），工具调用统一经过设备审批。", color = quiet, fontSize = 13.sp)
        OutlinedTextField(mcpName, { mcpName = it }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text("服务名称（如 notion / nas）") })
        OutlinedTextField(mcpUrl, { mcpUrl = it }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text("公网 HTTPS 地址") })
        OutlinedTextField(mcpToken, { mcpToken = it }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text("可选 Bearer Token（加密存本机）") })
        Button(
            enabled = mcpName.isNotBlank() && mcpUrl.isNotBlank(),
            onClick = {
                scope.launch {
                    val (ok, info, updated) = store.saveMcpServer(mcpName.trim(), mcpUrl.trim(), mcpToken.trim())
                    servers = updated
                    msg = info
                    if (ok) { mcpName = ""; mcpUrl = ""; mcpToken = "" }
                }
            }
        ) { Text("添加并拉取工具") }
        HorizontalDivider(color = mist)
        if (servers.isEmpty()) Text("尚未连接 Remote MCP 服务。", color = quiet, fontSize = 13.sp)
        servers.forEach { s ->
            val name = s.optString("name")
            val toolsCount = (s.optJSONArray("tools") ?: JSONArray()).length()
            Surface(shape = RoundedCornerShape(12.dp), color = Color(0xFFF6F7F9)) {
                Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("$name · $toolsCount 个工具", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Text(s.optString("url"), fontSize = 12.sp, color = quiet)
                    }
                    TextButton({ scope.launch { servers = store.deleteMcpServer(name) } }) {
                        Text("移除", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}

@Composable
internal fun LabContent(store: Workspace) {
    val context = LocalContext.current
    val a11yEnabled = remember { mutableStateOf(SuyoriAccessibilityService.isEnabled(context)) }
    val notifEnabled = remember { mutableStateOf(NotificationBuffer.isListenerEnabled(context)) }
    val shizukuInstalled = remember { ShizukuBridge.isInstalled(context) }
    var showGuide by remember { mutableStateOf(false) }

    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text("进阶跨应用能力默认关闭，敏感界面受硬熔断保护。", color = quiet, fontSize = 13.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = { showGuide = true }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
            Text("功能说明 ›", fontSize = 13.sp)
        }
    }

    if (showGuide) {
        AlertDialog(
            onDismissRequest = { showGuide = false },
            containerColor = Color.White,
            title = { Text("实验室功能说明", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = ink) },
            text = {
                Column(
                    Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        "实验室收录了一组默认关闭的进阶能力，用于突破普通应用沙箱限制。日常文件整理、音乐播放、删图、日历和联网不依赖此处开关。",
                        fontSize = 13.sp, color = quiet, lineHeight = 19.sp
                    )
                    LabGuideItem(
                        "1. 混合 GUI Agent（总开关）",
                        "开启后，遇到没有开放接口的第三方 App，AI 可读取紧凑无障碍控件树，经你逐次确认后完成点击、输入、滑动或返回。遇到银行、支付、密码框、验证码与系统授权弹窗会自动硬熔断，底部常驻「紧急接管/停止」。"
                    )
                    LabGuideItem(
                        "2. 无障碍语义树服务",
                        "为混合 GUI Agent 提供屏幕控件读取与手势能力的系统开关，需你在系统设置中手动启用；不开启则不会触发任何屏幕操作。"
                    )
                    LabGuideItem(
                        "3. 系统通知摘要监听（可单独开）",
                        "仅在本机内存临时缓存近期通知（重启即清空），方便让 AI 汇总漏看消息。短信验证码、银行动账与支付类通知会自动脱敏剔除，不会发给模型。"
                    )
                    LabGuideItem(
                        "4. Shizuku 高级命令桥（极客可选）",
                        "若手机已安装并激活 Shizuku，可经你确认执行严格白名单内的只读查询或页面拉起命令（禁止任意 Shell 注入）。未安装完全不影响其他功能。"
                    )
                }
            },
            confirmButton = { TextButton(onClick = { showGuide = false }) { Text("知道了") } }
        )
    }

    Surface(shape = RoundedCornerShape(14.dp), color = Color(0xFFF6F7F9)) {
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("启用混合 GUI Agent（Layer 3）", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Text("允许模型在确认后观察紧凑无障碍树并执行点击/滑动，或调用白名单 Shizuku 命令。", fontSize = 12.sp, color = quiet)
            }
            Switch(checked = store.guiAgentEnabled, onCheckedChange = { store.updateGuiAgent(it) })
        }
    }

    Surface(shape = RoundedCornerShape(14.dp), color = Color(0xFFF6F7F9)) {
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("无障碍语义树服务", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Text(if (a11yEnabled.value) "已启用" else "未启用 · 点击前往系统设置", fontSize = 12.sp, color = quiet)
            }
            TextButton({
                runCatching { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }) { Text("去设置") }
        }
    }

    Surface(shape = RoundedCornerShape(14.dp), color = Color(0xFFF6F7F9)) {
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("系统通知摘要监听", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Text(if (notifEnabled.value) "已启用（验证码与金融通知自动脱敏）" else "未启用 · 开启后可汇总漏看通知", fontSize = 12.sp, color = quiet)
            }
            TextButton({
                runCatching { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }) { Text("去设置") }
        }
    }

    Surface(shape = RoundedCornerShape(14.dp), color = Color(0xFFF6F7F9)) {
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Shizuku 高级命令桥", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Text(if (shizukuInstalled) "已检测到 Shizuku（仅放行只读与 am start 白名单）" else "未安装 Shizuku（可选）", fontSize = 12.sp, color = quiet)
            }
        }
    }

    if (store.guiAgentEnabled) {
        OutlinedButton(
            onClick = { SuyoriAccessibilityService.emergencyPaused = !SuyoriAccessibilityService.emergencyPaused },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (SuyoriAccessibilityService.emergencyPaused) "恢复 GUI Agent 执行" else "紧急暂停 GUI Agent")
        }
    }
}

@Composable
private fun LabGuideItem(title: String, body: String) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = ink)
        Text(body, fontSize = 13.sp, color = quiet, lineHeight = 19.sp)
    }
}
