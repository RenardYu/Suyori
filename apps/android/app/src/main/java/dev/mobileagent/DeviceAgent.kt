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

// 模型只能选择固定操作，不能传入 Intent、包名、路径或任意查询条件。
internal sealed class DeviceAction(val label: String) {
    data class Images(val days: Int) : DeviceAction("统计最近 ${days} 天的每日新增图片数")
    sealed class Search(label: String) : DeviceAction(label)
    data class FindFiles(val query: String) : Search(if (query.isEmpty()) "查找文件" else "查找名称包含「$query」的文件")
    data class FindPhotos(val days: Int, val offset: Int) : Search("查找相册中的照片") {
        init { require(days in 1..31 && offset in 0..3650) }
    }
    sealed class Files(label: String) : DeviceAction(label)
    data object ListFiles : Files("查看文件夹中的文件")
    data class ReadFile(val name: String) : Files("读取「${name}」")
    sealed class Write(open val name: String, val verb: String) : Files("$verb「$name」")
    data class CreateFile(override val name: String, val content: String) : Write(name, "新建")
    sealed class Existing(override val name: String, verb: String) : Write(name, verb)
    data class Overwrite(override val name: String, val content: String) : Existing(name, "覆盖")
    data class Move(override val name: String) : Existing(name, "移动")
    data class Delete(override val name: String) : Existing(name, "删除")
    data object Battery : DeviceAction("读取当前电量")
    data object Storage : DeviceAction("读取内部存储可用空间")
    data class Open(val page: Page) : DeviceAction("打开${page.title}设置")

    enum class Page(val key: String, val title: String, val action: String) {
        WIFI("wifi", " Wi-Fi ", Settings.ACTION_WIFI_SETTINGS),
        BLUETOOTH("bluetooth", "蓝牙", Settings.ACTION_BLUETOOTH_SETTINGS),
        STORAGE("storage", "存储", Settings.ACTION_INTERNAL_STORAGE_SETTINGS),
        APP("app", "本应用", Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
    }

    fun execute(context: Context, folder: LocalFolder? = null, review: FileReview? = null,
                destination: LocalFolder? = null): JSONObject {
        val result = JSONObject()
        return when (this) {
            is Search -> error("查找与删除必须分开授权")
            ListFiles -> checkNotNull(folder).list(context.contentResolver)
            is ReadFile -> result.put("text", checkNotNull(folder).read(context.contentResolver, name))
            is CreateFile -> result.put("status", checkNotNull(folder).create(context.contentResolver, this))
            is Existing -> result.put("status", checkNotNull(folder).change(context.contentResolver, this,
                checkNotNull(review), destination))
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
                "search_photos" -> 2
                "list_files" -> 0
                "create_text_file", "overwrite_text_file" -> 2
                else -> 1
            })
            return when (name) {
                "search_photos" -> FindPhotos(args.get("days") as Int, args.get("offset") as Int)
                "search_files" -> FindFiles(args.get("query") as String)
                "list_files" -> ListFiles
                "read_text_file" -> ReadFile(args.get("name") as String)
                "create_text_file" -> CreateFile(args.get("name") as String, args.get("content") as String)
                "overwrite_text_file" -> Overwrite(args.get("name") as String, args.get("content") as String)
                "move_file" -> Move(args.get("name") as String)
                "delete_file" -> Delete(args.get("name") as String)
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

internal class ToolPrompt(val action: DeviceAction, val provider: Provider,
                          val hits: SearchHits? = null, val system: android.content.IntentSender? = null,
                          val period: PhotoPeriod? = null, val automatic: Boolean = false) {
    var permissionDenied = false
    var selected: Set<Int> = emptySet()
        private set
    var launched = false

    fun choose(indices: Set<Int>) {
        val results = hits ?: return
        if (answer.isCompleted || indices.isEmpty() || indices.any { it !in 0 until results.size }) return
        if (results is SearchHits.Files && indices.size != 1) return
        selected = indices.toSet()
        answer.complete(true)
    }

    val answer = CompletableDeferred<Boolean>()
    var review: FileReview? = null
        private set
    var destination: LocalFolder? = null
        private set

    fun confirm(snapshot: FileReview?, target: LocalFolder?) {
        if (answer.isCompleted || (action is DeviceAction.Existing && snapshot == null) ||
            (action is DeviceAction.Move && target == null)) return
        review = snapshot
        destination = target
        answer.complete(true)
    }
}

internal fun inspect(api: String, response: JSONObject): JSONObject {
    val command = JSONObject().put("v", 1).put("op", "inspect").put("api", api).put("response", response)
    return JSONObject(checkNotNull(Core.call("", command.toString())))
}

// 一个工作轮次内复用原始请求，工具回执只回送发起调用的服务，不另建会话。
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
            require(request.optString("tool_choice") != "none" || !step.optBoolean("question"))
            return result
        }
        require(request.optString("tool_choice") != "none")
        val id = step.getString("callId")
        require(ids.add(id) && ids.size <= 3)
        val items = step.getJSONArray("items")
        for (i in 0 until items.length()) input.put(items.getJSONObject(i))
        val action = DeviceAction.parse(step.getString("name"), step.getJSONObject("args"))
        require(actions.add(action))
        val receipt = perform(action)
        if (action is DeviceAction.Write || action is DeviceAction.Search) return JSONObject()
        val output = receipt.toString()
        input.put(if (responses) JSONObject().put("type", "function_call_output").put("call_id", id).put("output", output)
            else JSONObject().put("role", "tool").put("tool_call_id", id).put("content", output))
        if (ids.size == 3 || !receipt.isNull("error")) request.put("tool_choice", "none")
    }
}
