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
            require(args.length() == 1)
            return when (name) {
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

internal class ToolPrompt(val action: DeviceAction, val provider: Provider) {
    val answer = CompletableDeferred<Boolean>()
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
        require(result.isNull("error"))
        val call: JSONObject
        val id: String
        if (responses) {
            require(result.getString("status") == "completed" && result.isNull("incomplete_details"))
            val output = result.getJSONArray("output")
            val items = (0 until output.length()).map { output.getJSONObject(it) }
            val calls = items.filter { it.getString("type") == "function_call" }
            if (calls.isEmpty()) return result
            require(request.optString("tool_choice") != "none")
            call = calls.single()
            require(items.all { it === call || it.getString("type") == "reasoning" })
            require(call.optString("status", "completed") == "completed")
            if (call.getString("name") == "save_checklist") return result
            id = call.get("call_id") as String
            items.forEach { input.put(it) }
        } else {
            val choices = result.getJSONArray("choices")
            require(choices.length() == 1)
            val choice = choices.getJSONObject(0)
            if (choice.getString("finish_reason") != "tool_calls") return result
            require(request.optString("tool_choice") != "none")
            val message = choice.getJSONObject("message")
            require(message.isNull("refusal") && message.isNull("function_call"))
            val calls = message.getJSONArray("tool_calls")
            require(calls.length() == 1)
            val item = calls.getJSONObject(0)
            require(item.getString("type") == "function")
            call = item.getJSONObject("function")
            if (call.getString("name") == "save_checklist") return result
            id = item.get("id") as String
            input.put(JSONObject().put("role", "assistant").put("tool_calls", calls))
        }
        require(id.length in 1..256 && ids.add(id) && ids.size <= 3)
        val raw = call.get("arguments") as String
        require(raw.length <= 256)
        val action = DeviceAction.parse(call.getString("name"), JSONObject(raw))
        require(actions.add(action))
        val receipt = perform(action)
        val output = receipt.toString()
        input.put(if (responses) JSONObject().put("type", "function_call_output").put("call_id", id).put("output", output)
            else JSONObject().put("role", "tool").put("tool_call_id", id).put("content", output))
        if (ids.size == 3 || !receipt.isNull("error")) request.put("tool_choice", "none")
    }
}
