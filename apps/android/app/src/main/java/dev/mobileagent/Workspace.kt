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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

enum class AccessMode(val label: String, val detail: String) {
    ASK("请求批准", "查找照片、查看或更改文件前都问我。"),
    ASSISTED("帮我批准", "自动把文件名和类型发给模型，其他操作先问我。"),
    FULL("完全访问权限", "自动查找照片和文件，可发送工作区文本给模型并新建 TXT。");

    internal fun allows(action: DeviceAction) = when (action) {
        is DeviceAction.Search -> this == FULL
        DeviceAction.ListFiles -> this != ASK
        is DeviceAction.ReadFile, is DeviceAction.CreateFile -> this == FULL
        else -> false
    }
}

// 点击发送时固定当前输入和目标。一次授权只能用于本条消息。
internal class Submission(val kind: String, val goal: String, val provider: Provider?, val model: String?, val thread: Long? = null,
                          val replace: Long? = null, val files: List<Attachment> = emptyList(),
                          private val agent: Boolean = kind == "work") {
    fun command(): JSONObject {
        val display = (listOf(goal.trim()) + files.map { "📎 " + it.name }).filter { it.isNotEmpty() }.joinToString("\n")
        val data = JSONObject().put("v", 1).put("op", "start").put("kind", kind).put("goal", display)
        if (thread != null) data.put("thread", thread)
        if (replace != null) data.put("replace", replace)
        requireNotNull(provider)
        return data.put("model", requireNotNull(model)).put("provider", provider.id)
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
        if (current != job?.thread) mode = AccessMode.ASK
        kind = job?.kind ?: "work"
        current = job?.thread
    }

    internal suspend fun earlier(thread: Long, before: Long): List<Record> {
        val page = engine.execute(JSONObject().put("v", 1).put("op", "history")
            .put("thread", thread).put("before", before))
        check(page.error == null)
        return page.tasks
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

    suspend fun loadModels(provider: Provider, draft: String): List<String> = withContext(Dispatchers.IO) {
        val token = draft.ifEmpty {
            runCatching { profiles.read(provider) }.getOrNull() ?: throw ServiceError(0)
        }
        fetchModels(provider) { url -> requestJson(url, token) }
    }

    suspend fun configure(action: (Profiles) -> Unit): Boolean {
        if (busy || active != null) return false
        busy = true
        try {
            withContext(Dispatchers.IO) { action(profiles) }
            models = Provider.entries.associateWith(profiles::model)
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

    fun pickFolder(uri: android.net.Uri) {
        val request = tool
        if (writing || busy || (waiting && ((request?.action !is DeviceAction.Files &&
                request?.action !is DeviceAction.FindFiles) || active?.thread != current))) return
        val selected = try { LocalFolder.selected(uri) } catch (_: Exception) {
            error = "无法访问这个文件夹，请重新选择"
            return
        }
        selectFolder(selected)
        if (request?.hits is SearchHits.Files && request.hits.root != selected) request.answer.complete(false)
    }

    private fun selectFolder(selected: LocalFolder?) {
        if (folder != (selected ?: defaultFolder)) mode = AccessMode.ASK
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
        execute("start", message = Submission(kind, input, provider, models.getValue(provider), current, review?.id, attachments, agent = true))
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

    // 搜索、勾选和系统回调分属不同提示。每个提示只接收一次当前会话的答复。
    private suspend fun search(id: Long, provider: Provider, action: DeviceAction.Search): JSONObject {
        val app = getApplication<Application>()
        val photos = action is DeviceAction.FindPhotos
        val period = (action as? DeviceAction.FindPhotos)?.let { PhotoPeriod.of(it) }
        fun result(status: String, count: Int = 0, partial: Boolean = false) =
            JSONObject().put("v", 1).put("op", "search_result").put("id", id).put("photos", photos)
                .put("status", status).put("count", count).put("partial", partial)
        var root = defaultFolder
        suspend fun ask(request: ToolPrompt) = withContext(Dispatchers.Main) {
            check(active?.id == id && waiting && !busy)
            tool = request
            try {
                val accepted = request.answer.await() && active?.id == id && active?.thread == current && waiting && !busy
                if (accepted && request.hits == null && request.system == null) root = folder
                if (accepted && request.selected.isNotEmpty()) writing = true
                accepted
            } finally {
                if (tool === request) tool = null
            }
        }
        while (true) {
            val automatic = withContext(Dispatchers.Main) {
                check(active?.id == id && waiting && !busy)
                // 在同一个主线程回合固定权限和目录，切换会话不能替换操作目标。
                root = folder
                active?.thread == current && mode.allows(action)
            }
            if (!automatic || (photos && !PhotoCount.available(app))) {
                val permission = ToolPrompt(action, provider, period = period, automatic = automatic)
                if (!ask(permission)) return result(if (permission.permissionDenied) "no_access" else "denied")
            }
            val hits = try {
                when (action) {
                    is DeviceAction.FindFiles -> root.findFiles(app.contentResolver, action.query)
                    is DeviceAction.FindPhotos -> PhotoLibrary.find(app, checkNotNull(period))
                }
            } catch (e: CancellationException) { throw e }
            catch (_: SecurityException) { return result("no_access") }
            catch (_: Exception) { return result("unavailable") }
            if (photos && hits.size == 0) return result("viewed", 0, hits.partial)
            val review = ToolPrompt(action, provider, hits)
            val accepted = ask(review)
            if (hits is SearchHits.Files && !accepted && withContext(Dispatchers.Main) { active?.thread == current && folder != root }) continue
            if (!accepted || review.selected.isEmpty()) return result("viewed", hits.size, hits.partial)
            return when (hits) {
                is SearchHits.Files -> {
                    val file = hits.items[review.selected.single()]
                    if (!file.canDelete) return result("changed")
                    val status = try {
                        file.source.change(app.contentResolver, DeviceAction.Delete(file.entry.name), file, null)
                    } catch (_: Exception) { "unverified" }
                    result(status, if (status == "deleted") 1 else 0)
                }
                is SearchHits.Photos -> {
                    val chosen = review.selected.map { hits.items[it] }
                    val sender = try { PhotoLibrary.trash(app, hits, chosen) } catch (_: Exception) { null }
                        ?: return result("changed")
                    if (!ask(ToolPrompt(action, provider, system = sender))) return result("denied")
                    val verified = runCatching { PhotoLibrary.verify(app, hits, chosen) }.getOrDefault(false)
                    if (verified) result("trashed", chosen.size) else result("unverified")
                }
            }
        }
    }

    private suspend fun perform(id: Long, provider: Provider, action: DeviceAction): JSONObject {
        if (action is DeviceAction.Search) return search(id, provider, action)
        val prompt = ToolPrompt(action, provider)
        var selectedFolder: LocalFolder? = null
        val allowed = withContext(Dispatchers.Main) {
            check(active?.id == id && waiting && !busy)
            if (active?.thread == current && mode.allows(action)) {
                selectedFolder = folder
                if (action is DeviceAction.Write) writing = true
                return@withContext true
            }
            tool = prompt
            try {
                val approved = prompt.answer.await() && active?.id == id && active?.thread == current && waiting && !busy
                if (approved && action is DeviceAction.Files) selectedFolder = folder
                if (action is DeviceAction.Write) writing = true
                approved
            } finally {
                if (tool === prompt) tool = null
            }
        }
        if (action is DeviceAction.Write) {
            val status = if (!allowed) "denied" else try {
                action.execute(getApplication(), selectedFolder, prompt.review, prompt.destination).getString("status")
            } catch (_: Exception) { "unverified" }
            return JSONObject().put("op", "file_result").put("v", 1).put("id", id)
                .put("name", action.name).put("status", status)
        }
        if (!allowed) {
            return JSONObject().put("error", "permission_denied")
        }
        return try {
            action.execute(getApplication(), selectedFolder)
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
        network = viewModelScope.launch {
            var finished = false
            val reply = withContext(Dispatchers.IO) {
                runCatching {
                    if (attachments.isNotEmpty()) {
                        val dir = File(archive, id.toString())
                        attachments.forEach { it.archive(dir) }
                        attachParts(request, api, attachments)
                    }
                    val url = URL(provider.taskUrl(api))
                    if (request.has("tools")) {
                        runAgent(api, request, { body ->
                            val stream = WorkStream(api)
                            val result = transport(url, token, body) { seq, frame ->
                                stream.receive(seq, frame) { text ->
                                    withContext(Dispatchers.Main) { if (active?.id == id) playback.update(text) }
                                }
                            }
                            stream.response ?: result
                        }) { action ->
                            val receipt = perform(id, provider, action)
                            val status = when (receipt.optString("error", receipt.optString("status"))) {
                                "denied", "permission_denied" -> "已拒绝"
                                "unavailable", "no_access", "unverified", "restored", "unsupported" -> "未完成"
                                "exists", "changed" -> "已跳过"
                                else -> "已完成"
                            }
                            withContext(Dispatchers.Main) {
                                check(active?.id == id)
                                val line = ActivityLine(playback.target, status + " · " + action.label)
                                engine.progress(id, activity.size, line)
                                activity = activity + line
                                playback.start(id)
                            }
                            if (action is DeviceAction.Write || action is DeviceAction.Search) {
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
