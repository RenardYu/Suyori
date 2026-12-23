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
    STANDARD("标准权限", "追问会携带本会话最近的完整问答，保存清单前需确认。"),
    LOCAL("仅本机", "离线整理清单，暂停聊天和模型查询。");

    fun effective(selected: Provider?) = selected.takeUnless { this == LOCAL }

    companion object {
        // 沿用旧版离线限制，合并两种联网选项。
        fun restore(value: String?) = if (value == LOCAL.name) LOCAL else STANDARD
    }
}

// 点击发送时固定当前输入和目标。一次授权只能用于本条消息。
internal class Submission(val kind: String, val goal: String, val provider: Provider?, val model: String?, val thread: Long? = null) {
    fun command(): JSONObject {
        val data = JSONObject().put("v", 1).put("op", "start").put("kind", kind).put("goal", goal)
        if (thread != null && kind == "chat") data.put("thread", thread)
        if (provider == null) {
            require(kind == "work")
            return data.put("model", "")
        }
        return data.put("model", requireNotNull(model)).put("provider", provider.id)
            .put("stream", true).put("grant", "once")
    }
}

class Workspace(app: Application) : AndroidViewModel(app) {
    private val engine = Engine(File(app.noBackupFilesDir, "agent.sqlite").absolutePath)
    private var operation: Job? = null
    private var network: Job? = null
    var tasks by mutableStateOf(emptyList<Record>())
        private set
    val active get() = tasks.firstOrNull { it.active }
    // 聊天草稿按会话隔离，新聊天与工作区保留各自的输入。
    private val drafts = androidx.compose.runtime.mutableStateMapOf<String, String>()
    private val draftKey get() = if (kind == "chat" && current != null) "chat-$current" else kind
    var input: String
        get() = drafts[draftKey].orEmpty()
        set(value) { drafts[draftKey] = value }
    var kind by mutableStateOf("work")
        private set
    var current by mutableStateOf<Long?>(null)
        private set
    private var lastChat: Long? = null

    fun switchTab(type: String) {
        val job = active?.takeIf { it.kind == type }
            ?: tasks.find { type == "chat" && it.thread == lastChat }
        open(job, type)
    }

    fun open(job: Record?, type: String = kind) {
        if (busy) return
        kind = job?.kind ?: type
        current = job?.thread
        if (kind == "chat") lastChat = current
    }

    internal suspend fun earlier(thread: Long, before: Long): List<Record> {
        val page = engine.execute(JSONObject().put("v", 1).put("op", "history")
            .put("thread", thread).put("before", before))
        check(page.error == null)
        return page.tasks
    }

    private val profiles = Profiles(app)
    private val permissions = app.getSharedPreferences("task-access", 0)
    var mode by mutableStateOf(AccessMode.restore(permissions.getString("mode", null)))
        private set
    var sharing by mutableStateOf(permissions.getBoolean("sharing", true))
        private set
    val effective get() = mode.effective(selected)

    fun setAccess(option: AccessMode) {
        if (busy || waiting) return
        mode = option
        permissions.edit().putString("mode", option.name).apply()
    }

    fun allowSharing(value: Boolean) {
        sharing = value
        permissions.edit().putBoolean("sharing", value).apply()
    }

    var selected by mutableStateOf(profiles.selected)
        private set
    var configured by mutableStateOf(Provider.entries.filter(profiles::has))
        private set
    var models by mutableStateOf(Provider.entries.associateWith(profiles::model))
        private set

    suspend fun loadModels(provider: Provider, draft: String): List<String> = withContext(Dispatchers.IO) {
        check(mode != AccessMode.LOCAL)
        val token = draft.ifEmpty {
            runCatching { profiles.read(provider) }.getOrNull() ?: throw ServiceError(0)
        }
        fetchModels(provider) { url -> requestJson(url, token) }
    }

    val cloud get() = effective != null
    suspend fun configure(action: (Profiles) -> Unit): Boolean {
        if (busy || active != null || mode == AccessMode.LOCAL) return false
        busy = true
        try {
            withContext(Dispatchers.IO) { action(profiles) }
            models = Provider.entries.associateWith(profiles::model)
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
    var preview by mutableStateOf("")
        private set
    var waiting by mutableStateOf(false)
        private set
    val ready get() = input.isNotBlank()

    init { execute("list") }

    fun clearHistory() = execute("clear")
    fun approve(id: Long) = execute("approve", id)
    fun cancel(id: Long) = execute("cancel", id)

    fun send() {
        if (active != null || !ready || waiting || busy) return
        val provider = effective
        if (kind == "chat" && provider == null) {
            error = "聊天需要选择联网模型"
            return
        }
        execute("start", message = Submission(kind, input, provider, provider?.let(models::getValue), current.takeIf { kind == "chat" }))
    }

    private fun execute(op: String, id: Long? = null, response: JSONObject? = null,
                        failure: JSONObject? = null, message: Submission? = null) {
        if (busy || (waiting && op != "cancel")) return
        val provider = message?.provider
        busy = true
        operation = viewModelScope.launch {
            try {
                val command = message?.command() ?: JSONObject().put("v", 1).put("op", op)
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
                    drafts.keys.filter { it.startsWith("chat-") }.forEach { drafts.remove(it) }
                    lastChat = null
                    current = active?.thread
                    active?.let { kind = it.kind }
                }
                if (op == "start" || (op == "list" && current == null && active != null)) {
                    val remaining = if (message != null && input != message.goal) input else ""
                    if (message != null) drafts.remove(draftKey)
                    current = tasks.first().thread
                    kind = tasks.first().kind
                    if (kind == "chat") lastChat = current
                    if (remaining.isNotEmpty()) input = remaining
                }
                preview = ""
                if (op == "cancel") {
                    network?.cancel()
                    waiting = false
                }
                snapshot.request?.let {
                    plan(it, snapshot.api, tasks.first().id, checkNotNull(provider), checkNotNull(token))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = "无法读取工作区，请重试"
            } finally {
                busy = false
            }
        }
    }

    private fun plan(request: JSONObject, api: String, id: Long, provider: Provider, token: String) {
        waiting = true
        network = viewModelScope.launch {
            var finished = false
            val reply = withContext(Dispatchers.IO) {
                runCatching {
                    requestJson(URL(provider.taskUrl(api)), token, request) { seq, frame ->
                        val result = engine.receive(id, seq, frame)
                        finished = result.finished
                        if (!finished) withContext(Dispatchers.Main) {
                            if (active?.id == id) preview = result.preview
                        }
                        finished
                    }
                }
            }
            // 取消后的响应不能覆盖下一个任务。
            operation?.join()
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
