package dev.mobileagent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

object Core {
    init { System.loadLibrary("agent_core") }
    external fun call(path: String, input: String): String?
}

data class Record(val id: Long, val status: String, val goal: String, val model: String, val text: String, val failure: String,
                  val kind: String, val thread: Long, val title: String, val provider: String?) {
    val active get() = status == "review" || status == "planning"
    val label get() = when (status) {
        "review" -> "等待确认"
        "planning" -> if (kind == "chat") "回复中" else "规划中"
        "saved" -> if (kind == "chat") "已回复" else "已保存"
        "cancelled" -> "已取消"
        else -> "未完成"
    }
}

internal data class Snapshot(val tasks: List<Record>, val request: JSONObject?, val api: String, val error: String?)
internal data class StreamEvent(val finished: Boolean, val preview: String)

internal class Engine(private val path: String) {
    private suspend fun invoke(command: JSONObject) = withContext(Dispatchers.IO) {
        JSONObject(checkNotNull(Core.call(path, command.toString())))
    }

    suspend fun execute(command: JSONObject): Snapshot {
        val snapshot = invoke(command)
        val error = snapshot.opt("error") as? String
        if (error != null) return Snapshot(emptyList(), null, "", error)
        val rows = snapshot.getJSONArray("tasks")
        val tasks = List(rows.length()) { i ->
            val row = rows.getJSONObject(i)
            Record(row.getLong("id"), row.getString("status"), row.getString("goal"),
                row.getString("model"), row.getString("text"), (row.opt("failure") as? String).orEmpty(),
                row.getString("kind"), row.getLong("thread"), row.getString("title"), row.opt("provider") as? String)
        }
        return Snapshot(tasks, snapshot.optJSONObject("request"), snapshot.optString("api"), null)
    }

    suspend fun receive(id: Long, seq: Int, frame: String): StreamEvent {
        val event = JSONObject().put("v", 1).put("op", "event").put("id", id).put("seq", seq).put("frame", frame)
        val result = invoke(event)
        return StreamEvent(result.getBoolean("finished"), result.optString("preview"))
    }
}
