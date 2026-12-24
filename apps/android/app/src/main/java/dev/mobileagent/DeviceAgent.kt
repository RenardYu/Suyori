package dev.mobileagent

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.BatteryManager
import android.os.StatFs
import android.provider.Settings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

// 模型只能选择固定操作和相对路径，不能传入 Intent、包名、绝对路径或任意查询条件。
internal sealed class DeviceAction(val label: String) {
    data class Images(val days: Int) : DeviceAction("统计最近 ${days} 天的每日新增图片数")
    sealed class Search(label: String) : DeviceAction(label)
    data class FindPhotos(val days: Int, val offset: Int) : Search("查找相册中的照片") {
        init { require(days in 1..31 && offset in 0..3650) }
    }

    // 文件工具都在某个范围根目录下按相对路径操作。
    sealed class Files(label: String) : DeviceAction(label) {
        abstract val scope: Scope
        abstract val path: String
        val name get() = nameOf(path)
    }
    data class ListFiles(
        override val scope: Scope,
        override val path: String,
        val kind: FileKind = FileKind.ANY,
        val sort: String = "name",
        val order: String = "asc",
        val offset: Int = 0,
        val limit: Int = 100
    ) : Files("查看「" + path.ifEmpty { scope.title } + "」" + if (offset > 0) "（第 ${offset + 1} 项起）" else "")

    data class FindFiles(
        override val scope: Scope,
        override val path: String,
        val query: String,
        val kind: FileKind,
        val modifiedWithinDays: Int = 0,
        val sort: String = "relevance",
        val offset: Int = 0,
        val limit: Int = 50
    ) : Files(
        "查找" +
            (if (modifiedWithinDays > 0) "近 ${modifiedWithinDays} 天" else "") +
            (if (query.isEmpty()) "" else "「$query」") + kind.title +
            (if (scope == Scope.DEVICE) "（手机存储）" else "")
    )

    data class ReadFile(
        override val scope: Scope,
        override val path: String,
        val startLine: Int = 1,
        val maxLines: Int = 200
    ) : Files("读取「$path」" + if (startLine > 1) "（第 $startLine 行起）" else "")

    data class OpenFile(override val scope: Scope, override val path: String) :
        Files("打开「$path」")

    sealed class Write(val verb: String, label: String) : Files(label)
    data class CreateFile(override val scope: Scope, override val path: String, val content: String) :
        Write("新建", "新建「$path」")
    data class MakeFolder(override val scope: Scope, override val path: String) : Write("新建", "新建文件夹「$path」")
    data class Move(override val scope: Scope, override val path: String, val to: String) :
        Write("移动", "移动「$path」到「$to」")
    // 覆盖、局部编辑和删除需要先取快照，再由用户逐次确认。
    sealed class Existing(verb: String, label: String) : Write(verb, label)
    data class Overwrite(override val scope: Scope, override val path: String, val content: String) :
        Existing("覆盖", "覆盖「$path」")
    data class EditFile(override val scope: Scope, override val path: String, val oldText: String, val newText: String) :
        Existing("编辑", "编辑「$path」")
    data class Delete(override val scope: Scope, override val path: String) : Existing("删除", "删除「$path」")
    data object Battery : DeviceAction("读取当前电量")
    data object Storage : DeviceAction("读取内部存储可用空间")
    data class Open(val page: Page) : DeviceAction("打开${page.title}设置")

    enum class Page(val key: String, val title: String, val action: String) {
        WIFI("wifi", " Wi-Fi ", Settings.ACTION_WIFI_SETTINGS),
        BLUETOOTH("bluetooth", "蓝牙", Settings.ACTION_BLUETOOTH_SETTINGS),
        STORAGE("storage", "存储", Settings.ACTION_INTERNAL_STORAGE_SETTINGS),
        APP("app", "本应用", Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
    }

    fun execute(context: Context): JSONObject {
        val result = JSONObject()
        return when (this) {
            is Search -> error("查找与删除必须分开授权")
            is Files -> error("文件工具由 AgentRoot 执行")
            is Images -> {
                val counts = PhotoCount.query(context, "最近${days}天")
                result.put("daily_counts", counts.getJSONArray("days"))
                    .put("limited_access", counts.getBoolean("limited")).put("basis", "date_added")
            }
            Battery -> {
                val n = checkNotNull(context.getSystemService(BatteryManager::class.java))
                    .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                check(n in 0..100)
                result.put("battery_percent", n)
            }
            Storage -> result.put("available_bytes", StatFs(context.filesDir.path).availableBytes)
            is Open -> {
                val intent = Intent(page.action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (page == Page.APP) intent.data = Uri.fromParts("package", context.packageName, null)
                context.startActivity(intent)
                result.put("settings_requested", page.key).put("change_verified", false)
            }
        }
    }

    companion object {
        private val listSorts = setOf("name", "modified", "size")
        private val sortOrders = setOf("asc", "desc")
        private val searchSorts = setOf("relevance", "modified", "size", "name")

        fun parse(name: String, args: JSONObject): DeviceAction {
            fun text(key: String) = args.get(key) as String
            fun path(key: String = "path", root: Boolean = false) = text(key).also { require(validPath(it, root)) }
            fun content() = text("content").also { require(it.toByteArray().size <= TEXT_LIMIT && '\u0000' !in it) }
            fun checkKeys(allowed: Set<String>, required: Set<String>) {
                val actual = args.keys().asSequence().toSet()
                require(actual.containsAll(required) && allowed.containsAll(actual))
            }
            val scope by lazy { Scope.of(args.get("scope")) }
            return when (name) {
                "search_photos" -> {
                    checkKeys(setOf("days", "offset"), setOf("days", "offset"))
                    FindPhotos(args.get("days") as Int, args.get("offset") as Int)
                }
                "search_files" -> {
                    checkKeys(
                        setOf("scope", "path", "query", "type", "modified_within_days", "sort", "offset", "limit"),
                        setOf("scope", "path", "query", "type")
                    )
                    val query = text("query").also { require(validQuery(it)) }.trim()
                    val days = (args.opt("modified_within_days") as? Int ?: 0).also { require(it in 0..3650) }
                    val sort = (args.opt("sort") as? String ?: "relevance").also { require(it in searchSorts) }
                    val offset = (args.opt("offset") as? Int ?: 0).also { require(it in 0..100000) }
                    val limit = (args.opt("limit") as? Int ?: 50).also { require(it in 1..100) }
                    FindFiles(scope, path(root = true), query, FileKind.of(args.get("type")), days, sort, offset, limit)
                }
                "list_files" -> {
                    checkKeys(
                        setOf("scope", "path", "type", "sort", "order", "offset", "limit"),
                        setOf("scope", "path")
                    )
                    val kind = if (args.has("type")) FileKind.of(args.get("type")) else FileKind.ANY
                    val sort = (args.opt("sort") as? String ?: "name").also { require(it in listSorts) }
                    val order = (args.opt("order") as? String ?: "asc").also { require(it in sortOrders) }
                    val offset = (args.opt("offset") as? Int ?: 0).also { require(it in 0..100000) }
                    val limit = (args.opt("limit") as? Int ?: 100).also { require(it in 1..200) }
                    ListFiles(scope, path(root = true), kind, sort, order, offset, limit)
                }
                "read_text_file" -> {
                    checkKeys(setOf("scope", "path", "start_line", "max_lines"), setOf("scope", "path"))
                    val startLine = (args.opt("start_line") as? Int ?: 1).also { require(it in 1..1000000) }
                    val maxLines = (args.opt("max_lines") as? Int ?: 200).also { require(it in 1..500) }
                    ReadFile(scope, path(), startLine, maxLines)
                }
                "open_file" -> {
                    checkKeys(setOf("scope", "path"), setOf("scope", "path"))
                    OpenFile(scope, path())
                }
                "create_text_file" -> {
                    checkKeys(setOf("scope", "path", "content"), setOf("scope", "path", "content"))
                    CreateFile(scope, path(), content())
                }
                "overwrite_text_file" -> {
                    checkKeys(setOf("scope", "path", "content"), setOf("scope", "path", "content"))
                    Overwrite(scope, path(), content())
                }
                "edit_text_file" -> {
                    checkKeys(setOf("scope", "path", "old_text", "new_text"), setOf("scope", "path", "old_text", "new_text"))
                    val oldText = text("old_text").also {
                        require(it.isNotEmpty() && it.toByteArray().size <= PATCH_LIMIT && '\u0000' !in it)
                    }
                    val newText = text("new_text").also {
                        require(it.toByteArray().size <= PATCH_LIMIT && '\u0000' !in it && it != oldText)
                    }
                    EditFile(scope, path(), oldText, newText)
                }
                "make_folder" -> {
                    checkKeys(setOf("scope", "path"), setOf("scope", "path"))
                    MakeFolder(scope, path())
                }
                "move_file" -> {
                    checkKeys(setOf("scope", "path", "to"), setOf("scope", "path", "to"))
                    Move(scope, path(), path("to")).also { require(it.to != it.path && !it.to.startsWith(it.path + "/")) }
                }
                "delete_file" -> {
                    checkKeys(setOf("scope", "path"), setOf("scope", "path"))
                    Delete(scope, path())
                }
                "count_images" -> {
                    checkKeys(setOf("days"), setOf("days"))
                    Images((args.get("days") as Int).also { require(it in 1..31) })
                }
                "device_status" -> {
                    checkKeys(setOf("metric"), setOf("metric"))
                    when (args.get("metric")) {
                        "battery" -> Battery
                        "storage" -> Storage
                        else -> error("未知指标")
                    }
                }
                "open_settings" -> {
                    checkKeys(setOf("page"), setOf("page"))
                    Open(Page.entries.single { it.key == args.get("page") })
                }
                else -> error("未知操作")
            }
        }
    }
}

// 一个提示只接收一次答复。place 是确认时固定的范围名称，snapshot 是覆盖、编辑或删除前的目标快照。
internal class ToolPrompt(val action: DeviceAction, val provider: Provider,
                          val hits: SearchHits? = null, val system: android.content.IntentSender? = null,
                          val period: PhotoPeriod? = null, val automatic: Boolean = false,
                          val place: String = "", val snapshot: FileSnapshot? = null, val needsAccess: Boolean = false) {
    var permissionDenied = false
    var selected: Set<Int> = emptySet()
        private set
    var launched = false
    val answer = CompletableDeferred<Boolean>()

    fun choose(indices: Set<Int>) {
        val results = hits ?: return
        if (answer.isCompleted || indices.isEmpty() || indices.any { it !in 0 until results.size }) return
        selected = indices.toSet()
        answer.complete(true)
    }

    fun confirm() {
        if (answer.isCompleted || needsAccess || (action is DeviceAction.Existing && snapshot == null)) return
        answer.complete(true)
    }
}

internal fun inspect(api: String, response: JSONObject): JSONObject {
    val command = JSONObject().put("v", 1).put("op", "inspect").put("api", api).put("response", response)
    return JSONObject(checkNotNull(Core.call("", command.toString())))
}

private fun harnessStep(api: String, response: JSONObject, state: JSONObject?): JSONObject {
    val command = JSONObject().put("v", 1).put("op", "harness_step").put("api", api).put("response", response)
    if (state != null) command.put("state", state)
    val result = JSONObject(checkNotNull(Core.call("", command.toString())))
    require(!result.has("error")) { result.optString("error") }
    return result
}

private fun harnessAppend(
    api: String, request: JSONObject, state: JSONObject, items: JSONArray,
    callId: String, name: String, receipt: JSONObject
): JSONObject {
    val command = JSONObject()
        .put("v", 1)
        .put("op", "harness_append")
        .put("api", api)
        .put("request", request)
        .put("state", state)
        .put("items", items)
        .put("callId", callId)
        .put("name", name)
        .put("receipt", receipt)
    val result = JSONObject(checkNotNull(Core.call("", command.toString())))
    require(!result.has("error")) { result.optString("error") }
    return result
}

// 由 Rust Harness 统一驱动 Agent 工具循环：负责步数、去重、回执预算裁剪、步内历史压缩与连续失败熔断。
internal suspend fun runAgent(
    api: String, request: JSONObject, infer: suspend (JSONObject) -> JSONObject,
    perform: suspend (DeviceAction) -> JSONObject
): JSONObject {
    var currentRequest = request
    var state: JSONObject? = null
    while (true) {
        currentCoroutineContext().ensureActive()
        val result = infer(currentRequest)
        currentCoroutineContext().ensureActive()
        val step = harnessStep(api, result, state)
        state = step.getJSONObject("state")
        if (step.getBoolean("done")) {
            return result
        }
        val callId = step.getString("callId")
        val name = step.getString("name")
        val items = step.getJSONArray("items")
        val action = DeviceAction.parse(name, step.getJSONObject("args"))
        val duplicate = step.optBoolean("duplicate", false)
        val receipt = if (duplicate) JSONObject().put("error", "duplicate_call") else perform(action)
        if (!duplicate && action is DeviceAction.Search) return JSONObject()
        val updated = harnessAppend(api, currentRequest, state, items, callId, name, receipt)
        currentRequest = updated.getJSONObject("request")
        state = updated.getJSONObject("state")
    }
}
