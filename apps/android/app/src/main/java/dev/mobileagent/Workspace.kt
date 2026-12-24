package dev.mobileagent

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

enum class AccessMode(val label: String, val detail: String) {
    ASK("请求批准", "查找、读取或更改文件和照片前都先问我。"),
    ASSISTED("帮我批准", "自动查找和列出工作区文件，读取正文、访问手机存储和更改前问我。"),
    FULL("完全访问权限", "自动查找、读取、新建和移动文件，含已授权的手机存储。覆盖和删除仍需确认。");

    // 只决定是否弹出应用内确认。系统权限始终由用户在系统界面授予。
    internal fun allows(action: DeviceAction) = when (action) {
        is DeviceAction.UpdatePlan, is DeviceAction.RunDataQuery, is DeviceAction.LoadSkill -> true
        is DeviceAction.Search -> this == FULL
        is DeviceAction.ListFiles, is DeviceAction.FindFiles, is DeviceAction.GrepFiles,
        is DeviceAction.MediaMetadata, is DeviceAction.FindDuplicates, is DeviceAction.StorageBreakdown,
        is DeviceAction.WebSearch, is DeviceAction.WebFetch, is DeviceAction.SaveMemory,
        is DeviceAction.ForgetMemory, is DeviceAction.ListApps ->
            this == FULL || (this == ASSISTED && (action !is DeviceAction.Files || action.scope == Scope.WORKSPACE))
        is DeviceAction.ReadFile, is DeviceAction.ReadDocument, is DeviceAction.CreateFile,
        is DeviceAction.MakeFolder, is DeviceAction.Move, is DeviceAction.CalendarQuery,
        is DeviceAction.ContactsSearch, is DeviceAction.QueryMedia, is DeviceAction.ClipboardRead,
        is DeviceAction.ReadNotifications, is DeviceAction.MediaControl, is DeviceAction.OpenApp,
        is DeviceAction.OpenUrl, is DeviceAction.OpenFile -> this == FULL
        else -> false
    }
}

// 点击发送时固定当前输入和目标。一次授权只能用于本条消息。
internal class Submission(val kind: String, val goal: String, val provider: Provider?, val model: String?, val thread: Long? = null,
                          val replace: Long? = null, val files: List<Attachment> = emptyList(),
                          private val agent: Boolean = kind == "work",
                          private val planMode: Boolean = false,
                          private val guiAgentEnabled: Boolean = false) {
    fun command(): JSONObject {
        val display = (listOf(goal.trim()) + files.map { "📎 " + it.name }).filter { it.isNotEmpty() }.joinToString("\n")
        val data = JSONObject().put("v", 1).put("op", "start").put("kind", kind).put("goal", display)
        if (thread != null) data.put("thread", thread)
        if (replace != null) data.put("replace", replace)
        requireNotNull(provider)
        return data.put("model", requireNotNull(model)).put("provider", provider.id)
            .put("today", java.time.LocalDate.now().toString())
            .put("plan_mode", planMode)
            .put("gui_agent_enabled", guiAgentEnabled)
            .put(if (agent) "agent" else "stream", true).put("grant", "once")
    }
}

class Workspace @JvmOverloads constructor(
    app: Application,
    private val transport: suspend (URL, String, JSONObject?, (suspend (Int, String) -> Boolean)?) -> JSONObject = ::requestJson
) : AndroidViewModel(app) {
    private val engine = Engine(File(app.noBackupFilesDir, "agent.sqlite").absolutePath)
    private var operation: Job? = null
    private var network: Job? = null
    var tasks by mutableStateOf(emptyList<Record>())
        private set
    val active get() = tasks.firstOrNull { it.active }
    // 新会话和已有会话各自保留未发送的文字。
    private val drafts = androidx.compose.runtime.mutableStateMapOf<String, String>()
    private val draftKey get() = if (current != null) "$kind-$current" else kind
    var input: String
        get() = drafts[draftKey].orEmpty()
        set(value) { drafts[draftKey] = value }
    var kind by mutableStateOf("work")
        private set
    var current by mutableStateOf<Long?>(null)
        private set
    private val archive = File(app.noBackupFilesDir, "attachments")
    private val files = androidx.compose.runtime.mutableStateMapOf<String, List<Attachment>>()
    internal val attachments get() = files[draftKey].orEmpty()

    internal fun attach(uris: List<android.net.Uri>) {
        if (busy || waiting) return
        val key = draftKey
        val existing = attachments
        busy = true
        operation = viewModelScope.launch {
            try {
                val imported = withContext(Dispatchers.IO) {
                    Attachment.pick(getApplication<Application>().contentResolver, uris, existing)
                }
                files[key] = existing + imported
            } catch (e: CancellationException) { throw e }
            catch (e: IllegalArgumentException) { error = e.message }
            catch (_: Exception) { error = "文件读取失败，请重新选择。" }
            finally { busy = false }
        }
    }

    internal fun removeAttachment(item: Attachment) {
        if (!busy) files[draftKey] = attachments - item
    }

    fun open(job: Record?) {
        if (busy || writing) return
        if (current != job?.thread) {
            mode = AccessMode.ASK
            sessionAllowedTools.clear()
            lastUndo = null
        }
        kind = job?.kind ?: "work"
        current = job?.thread
    }

    var planMode by mutableStateOf(false)
        private set
    fun togglePlanMode() { if (!busy && !waiting) planMode = !planMode }

    private val labPrefs = app.getSharedPreferences("suyori-lab", 0)
    var guiAgentEnabled by mutableStateOf(labPrefs.getBoolean("gui_agent", false))
        private set
    fun updateGuiAgent(enabled: Boolean) {
        guiAgentEnabled = enabled
        labPrefs.edit().putBoolean("gui_agent", enabled).apply()
        if (!enabled) SuyoriAccessibilityService.emergencyPaused = false
    }

    internal fun receiveSharedContent(sharedText: String?, uris: List<android.net.Uri>) {
        if (!sharedText.isNullOrBlank()) {
            val prev = input
            input = if (prev.isBlank()) sharedText else "$prev\n$sharedText"
        }
        if (uris.isNotEmpty()) attach(uris)
    }

    internal suspend fun listMemories(): List<JSONObject> = engine.listMemories()
    internal suspend fun saveMemory(key: String, content: String, kind: String): List<JSONObject> =
        engine.upsertMemory(key, content, kind, current)
    internal suspend fun deleteMemory(key: String): List<JSONObject> = engine.deleteMemory(key)
    internal suspend fun compactCurrentThread(): String {
        val tid = current ?: return "当前无活跃会话"
        val res = engine.compactThread(tid)
        val err = res.optString("error")
        return if (err.isNotEmpty()) err else "已压缩前 ${res.optInt("coveredTurns")} 轮上下文"
    }

    internal suspend fun listSkills(): List<JSONObject> = engine.listSkills()
    internal suspend fun saveSkill(name: String, desc: String, body: String): List<JSONObject> =
        engine.upsertSkill(name, desc, body)
    internal suspend fun deleteSkill(name: String): List<JSONObject> = engine.deleteSkill(name)

    internal suspend fun listMcpServers(): List<JSONObject> = engine.listMcpServers()
    internal suspend fun saveMcpServer(name: String, url: String, token: String): Triple<Boolean, String, List<JSONObject>> {
        val tools = withContext(Dispatchers.IO) {
            val rpc = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/list").put("params", JSONObject())
            val resp = WebTools.mcpRpc(url, token.takeIf { it.isNotBlank() }, rpc)
            resp.optJSONObject("result")?.optJSONArray("tools") ?: org.json.JSONArray()
        }
        val res = engine.upsertMcpServer(name, url, tools)
        val err = res.optString("error")
        if (err.isNotEmpty()) return Triple(false, err, engine.listMcpServers())
        if (token.isNotBlank()) withContext(Dispatchers.IO) { profiles.saveSecret("mcp.$name", token) }
        return Triple(true, "已保存 $name（发现 ${tools.length()} 个工具）", engine.listMcpServers())
    }
    internal suspend fun deleteMcpServer(name: String): List<JSONObject> {
        withContext(Dispatchers.IO) { profiles.removeSecret("mcp.$name") }
        return engine.deleteMcpServer(name)
    }

    var livePlan by mutableStateOf(emptyList<PlanStep>())
        private set

    // 会话级细粒度授权记忆：仅限当前会话，切换会话/工作区/清空时重置，绝不绕过高危动作。
    private val sessionAllowedTools = mutableSetOf<String>()
    internal var lastUndo by mutableStateOf<UndoRecordItem?>(null)
        private set

    private fun allowsInSession(action: DeviceAction): Boolean {
        if (mode.allows(action)) return true
        if (action.alwaysConfirm || action.toolKey.isEmpty()) return false
        return action.toolKey in sessionAllowedTools
    }

    fun undoLastChange() {
        val item = lastUndo ?: return
        val key = item.backupKey ?: return
        if (busy || waiting || writing) return
        busy = true
        viewModelScope.launch {
            try {
                val (ok, msg) = withContext(Dispatchers.IO) {
                    UndoManager.restore(getApplication(), key, folder)
                }
                if (ok) {
                    engine.markUndone(item.id)
                    lastUndo = null
                }
                error = msg
            } finally {
                busy = false
            }
        }
    }

    // 回复里的相对路径芯片点击后直接通过系统应用打开或预览。
    fun openPathFromReply(relativePath: String) {
        if (!validPath(relativePath, false)) return
        viewModelScope.launch {
            val app = getApplication<Application>()
            val result = withContext(Dispatchers.IO) {
                val wsRoot = runCatching { AgentRoot.of(app, folder) }.getOrNull()
                val preferred = preferredPackageFor(relativePath)
                val wsRes = wsRoot?.let { runCatching { it.open(app, relativePath, preferred) }.getOrNull() }
                if (wsRes != null && wsRes.optString("status") in setOf("opened", "app_only")) wsRes
                else if (StorageAccess.allFiles(app)) {
                    runCatching { AgentRoot.device(app).open(app, relativePath, preferred) }.getOrNull()
                } else wsRes
            }
            if (result == null || result.has("error")) {
                error = result?.optString("hint")?.takeIf { it.isNotBlank() } ?: "无法直接打开「$relativePath」，请确认文件位置和存储权限。"
            }
        }
    }

    internal suspend fun earlier(thread: Long, before: Long): List<Record> {
        val page = engine.execute(JSONObject().put("v", 1).put("op", "history")
            .put("thread", thread).put("before", before))
        check(page.error == null)
        return page.tasks
    }

    // 导出时附带版本、设备与权限概况，便于用户把日志发来直接定位问题（不含任何密钥和文件正文）。
    internal suspend fun exportDiagnosticLogs(currentOnly: Boolean): String {
        val app = getApplication<Application>()
        val header = buildString {
            appendLine("Suyori ${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})")
            appendLine("设备：${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} · Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})")
            appendLine("访问模式：${mode.label} · 所有文件访问：${StorageAccess.allFiles(app)} · 照片权限：${PhotoCount.available(app)}" +
                (if (android.os.Build.VERSION.SDK_INT >= 31) " · 管理媒体：${android.provider.MediaStore.canManageMedia(app)}" else ""))
            appendLine("规划模式：$planMode · GUI 实验室：$guiAgentEnabled")
            appendLine()
        }
        return header + engine.exportLogs(thread = if (currentOnly) current else null, limit = 300)
    }

    internal val updates = Updates(app.getSharedPreferences("release-check", 0))
    private var versionJob: Job? = null

    fun checkUpdates(manual: Boolean = false) {
        if (versionJob?.isActive == true || (!manual && needsSelection)) return
        versionJob = viewModelScope.launch { updates.checkNow(manual) }
    }

    private val profiles = Profiles(app)
    private val permissions = app.getSharedPreferences("task-access", 0)
    // 曾明确暂停联网的设备需要重新选择服务，不能在升级后自动发送。
    private var needsSelection = permissions.getString("mode", null) == "LOCAL"
    var mode by mutableStateOf(AccessMode.ASK)
        private set
    val effective get() = selected

    fun setAccess(option: AccessMode) {
        if (!busy && !waiting) mode = option
    }

    var selected by mutableStateOf(profiles.selected.takeUnless { needsSelection })
        private set
    var configured by mutableStateOf(Provider.entries.filter(profiles::has))
        private set
    var models by mutableStateOf(Provider.entries.associateWith(profiles::model))
        private set
    var customBaseUrl by mutableStateOf(profiles.customBaseUrl())
        private set

    suspend fun loadModels(provider: Provider, draft: String, baseUrl: String? = null): List<String> = withContext(Dispatchers.IO) {
        val token = draft.ifEmpty {
            runCatching { profiles.read(provider) }.getOrNull() ?: throw ServiceError(0)
        }
        fetchModels(provider, baseUrl ?: customBaseUrl) { url -> requestJson(url, token) }
    }

    suspend fun configure(action: (Profiles) -> Unit): Boolean {
        if (busy || active != null) return false
        busy = true
        try {
            withContext(Dispatchers.IO) { action(profiles) }
            models = Provider.entries.associateWith(profiles::model)
            customBaseUrl = profiles.customBaseUrl()
            if (needsSelection) {
                needsSelection = false
                permissions.edit().remove("mode").apply()
            }
            if (selected != null) mode = AccessMode.ASK
            selected = profiles.selected
            configured = Provider.entries.filter(profiles::has)
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        } finally {
            busy = false
        }
    }
    var error by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
        private set
    internal val playback = Playback(viewModelScope)
    var activity by mutableStateOf(emptyList<ActivityLine>())
        private set
    private val defaultFolder = LocalFolder.default(app)
    // 目录授权跟随本次运行中的对话，不把临时系统授权写入历史记录。
    private val folders = androidx.compose.runtime.mutableStateMapOf<String, LocalFolder>()
    internal val folder get() = folders[draftKey] ?: defaultFolder

    // 工具执行期间不能切换工作区，避免同一个相对路径指向另一个目录。
    fun pickFolder(uri: android.net.Uri) {
        if (writing || busy || waiting) return
        val selected = try { LocalFolder.selected(uri) } catch (_: Exception) {
            error = "无法访问这个文件夹，请重新选择"
            return
        }
        selectFolder(selected)
    }

    private fun selectFolder(selected: LocalFolder?) {
        if (folder != (selected ?: defaultFolder)) {
            mode = AccessMode.ASK
            sessionAllowedTools.clear()
        }
        if (selected == null) folders.remove(draftKey) else folders[draftKey] = selected
    }

    internal fun navigate(folder: LocalFolder?) {
        if (!waiting && !busy) selectFolder(folder)
    }

    var writing by mutableStateOf(false)
        private set
    var waiting by mutableStateOf(false)
        private set
    val ready get() = input.isNotBlank() || attachments.isNotEmpty()

    init { execute("list") }

    fun clearHistory() = execute("clear")
    fun approve(id: Long) = execute("approve", id)
    fun cancel(id: Long) { if (!writing) execute("cancel", id) }

    private val review get() = active?.takeIf { it.thread == current && it.status == "review" }
    val canSend get() = ready && !busy && !waiting && (active == null || review != null)
    private var pendingPhoto: Submission? = null

    fun send(askPhotos: () -> Unit, chooseModel: () -> Unit, fromOption: Boolean = false) {
        if (!canSend || pendingPhoto != null) return
        if (attachments.isEmpty() && !fromOption && PhotoCount.matches(input, tasks.find { it.thread == current })) {
            val query = Submission(kind, input, null, null, current, review?.id)
            if (PhotoCount.available(getApplication())) {
                execute("photo_count", message = query)
            } else {
                pendingPhoto = query
                askPhotos()
            }
            return
        }
        val provider = effective
        if (provider == null) {
            chooseModel()
            return
        }
        if (provider != Provider.OPENAI && attachments.any { it.pdf }) {
            error = "当前服务不支持 PDF，请选择支持 PDF 的 OpenAI 模型，或发送文本。"
            return
        }
        execute("start", message = Submission(kind, input, provider, models.getValue(provider), current, review?.id, attachments, agent = true, planMode = planMode, guiAgentEnabled = guiAgentEnabled))
    }

    fun photosGranted() {
        val query = pendingPhoto ?: return
        pendingPhoto = null
        if (query.thread != current || query.kind != kind || query.goal != input || query.replace != review?.id) return
        if (PhotoCount.available(getApplication())) execute("photo_count", message = query)
        else error = "未获得照片权限，无法统计。可在系统设置中允许访问照片后重试。"
    }

    private fun execute(op: String, id: Long? = null, response: JSONObject? = null,
                        failure: JSONObject? = null, message: Submission? = null) {
        if (busy || (waiting && op != "cancel")) return
        val provider = message?.provider
        busy = true
        operation = viewModelScope.launch {
            try {
                val command = if (op == "photo_count" && message != null) {
                    val result = withContext(Dispatchers.IO) { PhotoCount.query(getApplication(), message.goal) }
                    result.put("kind", message.kind).put("thread", message.thread).put("replace", message.replace)
                } else message?.command() ?: JSONObject().put("v", 1).put("op", op)
                if (id != null) command.put("id", id)
                val token = if (provider != null) {
                    withContext(Dispatchers.IO) { runCatching { profiles.read(provider) }.getOrNull() }
                        ?: run { error = "无法读取密钥，请重新配置 ${provider.label}"; return@launch }
                } else null
                if (op == "complete") {
                    command.put("response", response ?: JSONObject.NULL)
                    failure?.let { command.put("failure", it) }
                }
                val snapshot = engine.execute(command)
                if (snapshot.error != null) {
                    if (op == "cancel") {
                        // 最后一帧可能先提交成功，按数据库实际状态刷新。
                        val latest = engine.execute(JSONObject().put("v", 1).put("op", "list"))
                        if (latest.error == null) {
                            tasks = latest.tasks
                            if (tasks.none { it.id == id && it.status == "planning" }) {
                                waiting = false
                                return@launch
                            }
                        }
                    }
                    error = snapshot.error
                    return@launch
                }
                tasks = snapshot.tasks
                if (op == "clear") {
                    drafts.keys.filter { "-" in it }.forEach { drafts.remove(it) }
                    folders.clear()
                    mode = AccessMode.ASK
                    files.keys.filter { "-" in it }.forEach { files.remove(it) }
                    if (!withContext(Dispatchers.IO) { archive.deleteRecursively() }) error = "部分附件副本未能清除。"
                    current = active?.thread
                    active?.let { kind = it.kind }
                }
                if (message != null || (op == "list" && current == null && active != null)) {
                    val newFolder = if (message != null && current == null) folders.remove(draftKey) else null
                    val remaining = if (message != null && input != message.goal) input else ""
                    if (message != null) {
                        drafts.remove(draftKey)
                        files.remove(draftKey)
                    }
                    current = tasks.first().thread
                    kind = tasks.first().kind
                    if (newFolder != null) folders[draftKey] = newFolder
                    if (remaining.isNotEmpty()) input = remaining
                }
                val playing = tasks.find { it.id == playback.id }
                if (playing != null && !playing.active) {
                    if (playing.status == "saved" && playing.options.isEmpty()) playback.update(playing.text, final = true)
                    else playback.start(null)
                }
                if (op == "clear") playback.start(null)
                if (op == "cancel") {
                    network?.cancel()
                    waiting = false
                }
                snapshot.request?.let {
                    plan(it, snapshot.api, tasks.first().id, checkNotNull(provider), checkNotNull(token), message?.files.orEmpty())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = when {
                    op != "photo_count" -> "无法读取工作区，请重试"
                    e is IllegalArgumentException -> "请指定最近 1 到 31 天的图片。"
                    else -> "无法读取本机媒体库，请检查照片权限后重试。"
                }
            } finally {
                busy = false
            }
        }
    }

    internal var tool by mutableStateOf<ToolPrompt?>(null)
        private set

    // 相册查找、勾选和系统回调分属不同提示。每个提示只接收一次当前会话的答复。
    private suspend fun search(id: Long, provider: Provider, action: DeviceAction.Search): JSONObject {
        val app = getApplication<Application>()
        if (action is DeviceAction.TrashMedia) return trashMedia(id, provider, action)
        val period = PhotoPeriod.of(action as DeviceAction.FindPhotos)
        fun result(status: String, count: Int = 0, partial: Boolean = false) =
            JSONObject().put("v", 1).put("op", "search_result").put("id", id).put("photos", true)
                .put("status", status).put("count", count).put("partial", partial)
        suspend fun ask(request: ToolPrompt) = withContext(Dispatchers.Main) {
            check(active?.id == id && waiting && !busy)
            tool = request
            try {
                val accepted = request.answer.await() && active?.id == id && active?.thread == current && waiting && !busy
                if (accepted && request.selected.isNotEmpty()) writing = true
                accepted
            } finally {
                if (tool === request) tool = null
            }
        }
        val automatic = withContext(Dispatchers.Main) {
            check(active?.id == id && waiting && !busy)
            active?.thread == current && mode.allows(action)
        }
        if (!automatic || !PhotoCount.available(app)) {
            val permission = ToolPrompt(action, provider, period = period, automatic = automatic)
            if (!ask(permission)) return result(if (permission.permissionDenied) "no_access" else "denied")
        }
        val hits = try { PhotoLibrary.find(app, period) }
            catch (e: CancellationException) { throw e }
            catch (_: SecurityException) { return result("no_access") }
            catch (_: Exception) { return result("unavailable") }
        if (hits.size == 0) return result("viewed", 0, hits.partial)
        val review = ToolPrompt(action, provider, hits)
        if (!ask(review) || review.selected.isEmpty()) return result("viewed", hits.size, hits.partial)
        val chosen = review.selected.map { hits.items[it] }
        val sender = try { PhotoLibrary.trash(app, hits, chosen) } catch (_: Exception) { null }
            ?: return result("changed")
        if (!ask(ToolPrompt(action, provider, system = sender))) return result("denied")
        val verified = runCatching { PhotoLibrary.verify(app, hits, chosen) }.getOrDefault(false)
        return if (verified) result("trashed", chosen.size) else result("unverified")
    }

    // AI 选片删除：同一张卡片里给出「AI 帮我删」与「我自己挑」两种模式，系统回收站可在 30 天内恢复。
    private suspend fun trashMedia(id: Long, provider: Provider, action: DeviceAction.TrashMedia): JSONObject {
        val app = getApplication<Application>()
        fun result(status: String, count: Int = 0, partial: Boolean = false) =
            JSONObject().put("v", 1).put("op", "search_result").put("id", id).put("photos", true)
                .put("status", status).put("count", count).put("partial", partial)
        suspend fun ask(request: ToolPrompt) = withContext(Dispatchers.Main) {
            check(active?.id == id && waiting && !busy)
            tool = request
            try {
                val accepted = request.answer.await() && active?.id == id && active?.thread == current && waiting && !busy
                if (accepted && request.selected.isNotEmpty()) writing = true
                accepted
            } finally {
                if (tool === request) tool = null
            }
        }
        if (!PhotoCount.available(app)) {
            val permission = ToolPrompt(action, provider)
            if (!ask(permission)) return result(if (permission.permissionDenied) "no_access" else "denied")
        }
        val hits = try { withContext(Dispatchers.IO) { PhotoLibrary.byIds(app, action.ids, action.reason) } }
            catch (e: CancellationException) { throw e }
            catch (_: SecurityException) { return result("no_access") }
            catch (_: Exception) { return result("unavailable") }
        if (hits.size == 0) return result("changed")
        val review = ToolPrompt(action, provider, hits)
        if (!ask(review) || review.selected.isEmpty()) return result("viewed", hits.size, hits.partial)
        val chosen = review.selected.sorted().map { hits.items[it] }
        val sender = try { withContext(Dispatchers.IO) { PhotoLibrary.trashPicked(app, chosen) } } catch (_: Exception) { null }
            ?: return result("changed")
        if (!ask(ToolPrompt(action, provider, system = sender))) return result("denied")
        val verified = runCatching { PhotoLibrary.verifyGone(app, chosen) }.getOrDefault(false)
        return if (verified) result("trashed", chosen.size) else result("unverified")
    }

    private suspend fun ask(id: Long, request: ToolPrompt): Boolean = withContext(Dispatchers.Main) {
        check(active?.id == id && waiting && !busy)
        tool = request
        try {
            request.answer.await() && active?.id == id && active?.thread == current && waiting && !busy
        } finally {
            if (tool === request) tool = null
        }
    }

    // 文件工具：在同一主线程回合固定批准模式和根目录。系统授权、目标快照和应用内确认依次检查。
    private suspend fun files(id: Long, provider: Provider, action: DeviceAction.Files): JSONObject {
        val app = getApplication<Application>()
        fun failure(code: String) = JSONObject().put("error", code)
        val (automatic, workspace) = withContext(Dispatchers.Main) {
            check(active?.id == id && waiting && !busy)
            (active?.thread == current && allowsInSession(action)) to folder
        }
        val device = action.scope == Scope.DEVICE
        fun locate(): AgentRoot? = when {
            !device -> AgentRoot.of(app, workspace)
            StorageAccess.allFiles(app) -> AgentRoot.device(app)
            else -> null
        }
        // 没有所有文件访问权限时，查找可退回系统媒体库，其他操作必须先开启权限。
        fun reachable(root: AgentRoot?) = root != null || (action is DeviceAction.FindFiles && MediaIndex.available(app, action.kind))
        val place = if (device) Scope.DEVICE.title else workspace.title
        var root = try { locate() } catch (e: FileError) { return failure(e.code) }
        var approved = automatic
        if (root == null && (!automatic || !reachable(root))) {
            val access = ToolPrompt(action, provider, place = place, needsAccess = true)
            if (!ask(id, access)) return failure(if (access.permissionDenied) "no_access" else "permission_denied")
            root = locate()
            if (!reachable(root)) return failure("no_access")
            // 用户在同一提示中看到了具体操作并开启权限，视为同意本次调用。
            approved = true
        }
        var snapshot: FileSnapshot? = null
        if (action is DeviceAction.Existing) {
            val target = root ?: return failure("no_access")
            snapshot = try {
                withContext(Dispatchers.IO) {
                    target.snapshot(action.path, action is DeviceAction.Overwrite || action is DeviceAction.EditFile)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: FileError) { return failure(e.code) }
            catch (_: SecurityException) { return failure("no_access") }
            catch (_: Exception) { return failure("unavailable") }
            approved = false
        }
        if (action is DeviceAction.BatchFileOps) approved = false
        val promptObj = ToolPrompt(action, provider, place = place, snapshot = snapshot)
        if (!approved && !ask(id, promptObj)) {
            return failure("permission_denied")
        }
        if (promptObj.rememberSession) {
            withContext(Dispatchers.Main) { sessionAllowedTools.add(action.toolKey) }
        }
        val writes = action is DeviceAction.Write
        if (writes) withContext(Dispatchers.Main) { writing = true }
        try {
            return withContext(Dispatchers.IO) {
                try {
                    val target = root
                    if (target != null) {
                        if (action is DeviceAction.BatchFileOps) {
                            val (res, bk) = target.batchOps(app, action.scope, action.operations)
                            if (bk != null) {
                                val undoId = engine.recordUndo(id, current, action.scope.key, "batch_file_ops", "", null, bk)
                                if (undoId != null) {
                                    withContext(Dispatchers.Main) {
                                        lastUndo = UndoRecordItem(undoId, action.scope.key, "batch_file_ops", "${action.operations.size} 项批量操作", null, bk, "available")
                                    }
                                }
                            }
                            res
                        } else {
                            val backupKey = if (action is DeviceAction.Write) {
                                target.backupForUndo(app, action.scope, action, snapshot)
                            } else null
                            val res = target.run(app, action, snapshot)
                            if (backupKey != null && !res.has("error")) {
                                val targetPath = (action as? DeviceAction.Move)?.to
                                val undoId = engine.recordUndo(id, current, action.scope.key, action.toolKey, action.path, targetPath, backupKey)
                                if (undoId != null) {
                                    withContext(Dispatchers.Main) {
                                        lastUndo = UndoRecordItem(undoId, action.scope.key, action.toolKey, action.path, targetPath, backupKey, "available")
                                    }
                                }
                            }
                            res
                        }
                    } else {
                        val find = action as DeviceAction.FindFiles
                        MediaIndex.search(app, find.path, find.query, find.kind, find.modifiedWithinDays,
                            find.sort, find.offset, find.limit)
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: FileError) { failure(e.code) }
                catch (_: SecurityException) { failure("no_access") }
                catch (_: Exception) { failure(if (writes) "unverified" else "unavailable") }
            }
        } finally {
            if (writes) withContext(NonCancellable + Dispatchers.Main) { writing = false }
        }
    }

    private suspend fun perform(id: Long, provider: Provider, action: DeviceAction): JSONObject {
        if (action is DeviceAction.UpdatePlan) {
            withContext(Dispatchers.Main) { livePlan = action.steps }
            engine.setPlan(id, action.steps)
            return JSONObject().put("status", "updated").put("steps", action.steps.size)
        }
        if (action is DeviceAction.RunDataQuery) {
            return engine.runDataQuery(action.rowsJson, action.sql)
        }
        if (action is DeviceAction.LoadSkill) {
            return engine.loadSkill(action.name)
        }
        if (action is DeviceAction.SaveMemory) {
            engine.upsertMemory(action.key, action.content, action.kind, current)
            return JSONObject().put("status", "saved").put("key", action.key)
        }
        if (action is DeviceAction.ForgetMemory) {
            engine.deleteMemory(action.key)
            return JSONObject().put("status", "deleted").put("key", action.key)
        }
        if (action is DeviceAction.Search) return search(id, provider, action)
        if (action is DeviceAction.Files) return files(id, provider, action)
        val automatic = withContext(Dispatchers.Main) {
            check(active?.id == id && waiting && !busy)
            active?.thread == current && allowsInSession(action)
        }
        val promptObj = ToolPrompt(action, provider)
        if (!automatic && !ask(id, promptObj)) return JSONObject().put("error", "permission_denied")
        if (promptObj.rememberSession) withContext(Dispatchers.Main) { sessionAllowedTools.add(action.toolKey) }
        if (action is DeviceAction.McpCall) {
            return withContext(Dispatchers.IO) {
                val server = engine.listMcpServers().firstOrNull {
                    it.optString("name") == action.server && it.optBoolean("enabled", true)
                } ?: return@withContext JSONObject().put("error", "not_found")
                val rpc = engine.buildMcpRpc(System.currentTimeMillis(), action.tool, action.argumentsJson)
                val token = profiles.readSecret("mcp.${action.server}")
                WebTools.mcpRpc(server.optString("url"), token, rpc)
            }
        }
        return try {
            withContext(Dispatchers.IO) { action.execute(getApplication()) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            JSONObject().put("error", "unavailable")
        }
    }

    private fun plan(request: JSONObject, api: String, id: Long, provider: Provider, token: String, attachments: List<Attachment>) {
        waiting = true
        playback.start(id)
        activity = emptyList()
        livePlan = emptyList()
        val activePlanMode = planMode
        network = viewModelScope.launch {
            var finished = false
            val reply = withContext(Dispatchers.IO) {
                runCatching {
                    if (attachments.isNotEmpty()) {
                        val dir = File(archive, id.toString())
                        attachments.forEach { it.archive(dir) }
                        attachParts(request, api, attachments)
                    }
                    val url = URL(provider.taskUrl(api, customBaseUrl))
                    if (request.has("tools")) {
                        runAgent(api, request, { body ->
                            val stream = WorkStream(api)
                            val result = transport(url, token, body) { seq, frame ->
                                stream.receive(seq, frame) { text ->
                                    withContext(Dispatchers.Main) { if (active?.id == id) playback.update(text) }
                                }
                            }
                            stream.response ?: result
                        }, planMode = activePlanMode) { action ->
                            val startedAt = System.currentTimeMillis()
                            val receipt = perform(id, provider, action)
                            val elapsedMs = System.currentTimeMillis() - startedAt
                            val statusCode = receipt.optString("error", receipt.optString("status"))
                            val status = when (statusCode) {
                                "denied", "permission_denied" -> "已拒绝"
                                "exists", "changed", "not_empty", "not_found_in_file", "ambiguous_match", "plan_mode_blocked" -> "已跳过"
                                "", "viewed", "trashed", "deleted", "created", "overwritten", "edited", "folder_created", "moved", "opened", "updated", "batch_done", "launched", "app_only", "sent" -> "已完成"
                                else -> "未完成"
                            }
                            engine.logEvent(
                                category = "tool_exec",
                                summary = "${action.toolKey.ifEmpty { action.javaClass.simpleName }} -> ${statusCode.ifEmpty { "ok" }} (${elapsedMs}ms)",
                                level = if (receipt.has("error")) "warn" else "info",
                                task = id,
                                detail = JSONObject()
                                    .put("elapsedMs", elapsedMs)
                                    .put("error", receipt.optString("error"))
                                    .put("total", receipt.optInt("total", receipt.optInt("total_matches", -1)))
                                    .put("returned", receipt.optInt("returned", -1))
                                    .put("truncated", receipt.optBoolean("truncated", false))
                                    .put("label", action.label.take(120))
                                    .put("hint", receipt.optString("hint").take(200))
                            )
                            // 查找和列目录在活动行显示精确总数或返回数。
                            val detail = when {
                                receipt.has("total_matches") -> "（共 " + receipt.getInt("total_matches") +
                                    (if (receipt.optBoolean("truncated")) "+" else "") + " 项）"
                                receipt.has("total") -> "（共 " + receipt.getInt("total") + " 项）"
                                receipt.optJSONArray("matches") != null -> "（" + receipt.getJSONArray("matches").length() +
                                    (if (receipt.optBoolean("truncated")) "+" else "") + " 项）"
                                else -> ""
                            }
                            withContext(Dispatchers.Main) {
                                check(active?.id == id)
                                // 完整路径保留在确认提示，活动行限制在核心的字节上限内。
                                val label = action.label.let {
                                    if (it.length <= 240) it else it.take(116).dropLastWhile(Char::isHighSurrogate) +
                                        "…" + it.takeLast(116).dropWhile(Char::isLowSurrogate)
                                }
                                val line = ActivityLine(playback.target, status + " · " + label + detail)
                                engine.progress(id, activity.size, line)
                                activity = activity + line
                                playback.start(id)
                            }
                            if (action is DeviceAction.Search) {
                                check(engine.execute(receipt).error == null)
                                finished = true
                            }
                            receipt
                        }
                    } else requestJson(url, token, request) { seq, frame ->
                        val result = engine.receive(id, seq, frame)
                        finished = result.finished
                        if (!finished) withContext(Dispatchers.Main) {
                            if (active?.id == id) playback.update(result.preview)
                        }
                        finished
                    }
                }
            }
            // 取消后的响应不能覆盖下一个任务。
            operation?.join()
            writing = false
            if (active?.id == id) {
                waiting = false
                if (finished) {
                    execute("list")
                    return@launch
                }
                val failure = reply.exceptionOrNull()?.let { error ->
                    val info = JSONObject()
                    when (error) {
                        is ServiceError -> info.put("kind", "http").put("status", error.status).put("reason", error.reason)
                        is java.net.SocketTimeoutException -> info.put("kind", "timeout")
                        is java.io.IOException -> info.put("kind", "network")
                        else -> info.put("kind", "invalid")
                    }
                }
                execute("complete", id, reply.getOrNull(), failure)
            }
        }
    }
}
