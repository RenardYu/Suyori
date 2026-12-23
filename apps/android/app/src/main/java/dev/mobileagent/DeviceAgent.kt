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
    data class ListFiles(override val scope: Scope, override val path: String) :
        Files("查看「" + path.ifEmpty { scope.title } + "」")
    data class FindFiles(override val scope: Scope, override val path: String, val query: String, val kind: FileKind) :
        Files("查找" + (if (query.isEmpty()) "" else "名称包含「$query」的") + kind.title +
            (if (scope == Scope.DEVICE) "（手机存储）" else ""))
    data class ReadFile(override val scope: Scope, override val path: String) : Files("读取「$path」")
    sealed class Write(val verb: String, label: String) : Files(label)
    data class CreateFile(override val scope: Scope, override val path: String, val content: String) :
        Write("新建", "新建「$path」")
    data class MakeFolder(override val scope: Scope, override val path: String) : Write("新建", "新建文件夹「$path」")
    data class Move(override val scope: Scope, override val path: String, val to: String) :
        Write("移动", "移动「$path」到「$to」")
    // 覆盖和删除需要先取快照，再由用户逐次确认。
    sealed class Existing(verb: String, label: String) : Write(verb, label)
    data class Overwrite(override val scope: Scope, override val path: String, val content: String) :
        Existing("覆盖", "覆盖「$path」")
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
        fun parse(name: String, args: JSONObject): DeviceAction {
            require(args.length() == when (name) {
                "search_photos", "list_files", "read_text_file", "delete_file", "make_folder" -> 2
                "create_text_file", "overwrite_text_file", "move_file" -> 3
                "search_files" -> 4
                else -> 1
            })
            fun text(key: String) = args.get(key) as String
            // Rust 已校验一次，这里再按宿主规则复核。
            fun path(key: String = "path", root: Boolean = false) = text(key).also { require(validPath(it, root)) }
            fun content() = text("content").also { require(it.toByteArray().size <= TEXT_LIMIT && '\u0000' !in it) }
            val scope by lazy { Scope.of(args.get("scope")) }
            return when (name) {
                "search_photos" -> FindPhotos(args.get("days") as Int, args.get("offset") as Int)
                "search_files" -> FindFiles(scope, path(root = true), text("query").also {
                    require(it.isEmpty() || (it.toByteArray().size <= 255 && validName(it.removePrefix("."))))
                }, FileKind.of(args.get("type")))
                "list_files" -> ListFiles(scope, path(root = true))
                "read_text_file" -> ReadFile(scope, path())
                "create_text_file" -> CreateFile(scope, path(), content())
                "overwrite_text_file" -> Overwrite(scope, path(), content())
                "make_folder" -> MakeFolder(scope, path())
                "move_file" -> Move(scope, path(), path("to")).also { require(it.to != it.path && !it.to.startsWith(it.path + "/")) }
                "delete_file" -> Delete(scope, path())
                "count_images" -> Images((args.get("days") as Int).also { require(it in 1..31) })
                "device_status" -> when (args.get("metric")) {
                    "battery" -> Battery
                    "storage" -> Storage
                    else -> error("未知指标")
                }
                "open_settings" -> Open(Page.entries.single { it.key == args.get("page") })
                else -> error("未知操作")
            }
        }
    }
}

// 一个提示只接收一次答复。place 是确认时固定的范围名称，snapshot 是覆盖或删除前的目标快照。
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

// 一个工作轮次内复用原始请求，工具回执只回送发起调用的服务，不另建会话。
// 最多执行 AGENT_STEPS 次工具调用。读写回执都交回模型，只有相册查找由本机界面结束本轮。
internal suspend fun runAgent(
    api: String, request: JSONObject, infer: suspend (JSONObject) -> JSONObject,
    perform: suspend (DeviceAction) -> JSONObject
): JSONObject {
    val responses = api == "responses"
    val input = request.getJSONArray(if (responses) "input" else "messages")
    val ids = mutableSetOf<String>()
    val actions = mutableSetOf<DeviceAction>()
    while (true) {
        currentCoroutineContext().ensureActive()
        val result = infer(request)
        currentCoroutineContext().ensureActive()
        val step = inspect(api, result)
        if (step.getBoolean("done")) {
            if (step.optBoolean("question")) {
                require(request.optString("tool_choice") != "none" && ids.add(step.getString("callId")))
            }
            return result
        }
        require(request.optString("tool_choice") != "none")
        val id = step.getString("callId")
        require(ids.add(id) && ids.size <= AGENT_STEPS)
        val items = step.getJSONArray("items")
        for (i in 0 until items.length()) input.put(items.getJSONObject(i))
        val action = DeviceAction.parse(step.getString("name"), step.getJSONObject("args"))
        // 完全相同的调用不再执行，写操作绝不重放。
        val fresh = actions.add(action)
        val receipt = if (fresh) perform(action) else JSONObject().put("error", "duplicate_call")
        if (fresh && action is DeviceAction.Search) return JSONObject()
        val output = receipt.toString()
        input.put(if (responses) JSONObject().put("type", "function_call_output").put("call_id", id).put("output", output)
            else JSONObject().put("role", "tool").put("tool_call_id", id).put("content", output))
        val error = receipt.optString("error")
        if (ids.size == AGENT_STEPS || error == "permission_denied" || error == "no_access") request.put("tool_choice", "none")
    }
}
