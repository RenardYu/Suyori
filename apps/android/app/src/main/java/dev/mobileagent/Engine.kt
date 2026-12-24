package dev.mobileagent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

object Core {
    init { System.loadLibrary("agent_core") }
    external fun call(path: String, input: String): String?
}

data class ActivityLine(val text: String, val label: String)

data class Record(val id: Long, val status: String, val goal: String, val model: String, val text: String, val failure: String,
                  val kind: String, val thread: Long, val title: String, val provider: String?, val photoCount: Boolean = false,
                  val options: List<String> = emptyList(), val activity: List<ActivityLine> = emptyList(),
                  val plan: List<PlanStep> = emptyList()) {
    val active get() = status == "review" || status == "planning"
    val label get() = if (photoCount) "已统计" else if (options.isNotEmpty()) "需要补充" else when (status) {
        "review" -> "等待确认"
        "planning" -> "回复中"
        "saved" -> "已回复"
        "cancelled" -> if (text.isEmpty()) "已取消" else "旧稿"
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
                row.getString("kind"), row.getLong("thread"), row.getString("title"), row.opt("provider") as? String, row.optBoolean("photoCount"),
                row.getJSONArray("options").let { values -> List(values.length()) { values.getString(it) } },
                row.getJSONArray("activity").let { values -> List(values.length()) {
                    val line = values.getJSONObject(it)
                    ActivityLine(line.getString("text"), line.getString("label"))
                } },
                row.optJSONArray("plan")?.let { values -> List(values.length()) {
                    val s = values.getJSONObject(it)
                    PlanStep(s.optString("title"), s.optString("status", "pending"))
                } }.orEmpty())
        }
        return Snapshot(tasks, snapshot.optJSONObject("request"), snapshot.optString("api"), null)
    }

    suspend fun progress(id: Long, index: Int, line: ActivityLine) {
        val command = JSONObject().put("v", 1).put("op", "progress").put("id", id)
            .put("index", index).put("text", line.text).put("label", line.label)
        check(invoke(command).getBoolean("recorded"))
    }

    suspend fun receive(id: Long, seq: Int, frame: String): StreamEvent {
        val event = JSONObject().put("v", 1).put("op", "event").put("id", id).put("seq", seq).put("frame", frame)
        val result = invoke(event)
        return StreamEvent(result.getBoolean("finished"), result.optString("preview"))
    }

    suspend fun logEvent(
        category: String, summary: String, level: String = "info",
        thread: Long? = null, task: Long? = null, detail: JSONObject = JSONObject()
    ) {
        val command = JSONObject()
            .put("v", 1)
            .put("op", "log_event")
            .put("category", category)
            .put("level", level)
            .put("summary", summary)
            .put("detail", detail)
        if (thread != null) command.put("thread", thread)
        if (task != null) command.put("task", task)
        runCatching { invoke(command) }
    }

    suspend fun exportLogs(thread: Long? = null, limit: Int = 300): String {
        val command = JSONObject().put("v", 1).put("op", "export_logs").put("limit", limit)
        if (thread != null) command.put("thread", thread)
        val result = invoke(command)
        val error = result.opt("error") as? String
        if (error != null) throw IllegalStateException(error)
        return result.getString("report")
    }

    suspend fun setPlan(id: Long, steps: List<PlanStep>) {
        val arr = org.json.JSONArray()
        steps.forEach { arr.put(JSONObject().put("title", it.title).put("status", it.status)) }
        val command = JSONObject().put("v", 1).put("op", "set_plan").put("id", id).put("steps", arr)
        runCatching { invoke(command) }
    }

    suspend fun recordUndo(
        task: Long?, thread: Long?, scope: String, action: String, path: String,
        targetPath: String?, backupKey: String?
    ): Long? {
        val command = JSONObject()
            .put("v", 1).put("op", "record_undo")
            .put("scope", scope).put("action", action).put("path", path)
        if (task != null) command.put("task", task)
        if (thread != null) command.put("thread", thread)
        if (targetPath != null) command.put("target_path", targetPath)
        if (backupKey != null) command.put("backup_key", backupKey)
        return runCatching { invoke(command).optLong("id", -1L).takeIf { it > 0 } }.getOrNull()
    }

    suspend fun markUndone(id: Long): Boolean {
        val command = JSONObject().put("v", 1).put("op", "mark_undone").put("id", id)
        return runCatching { invoke(command).optBoolean("undone", false) }.getOrDefault(false)
    }

    private fun jsonList(arr: org.json.JSONArray?): List<JSONObject> =
        if (arr == null) emptyList() else List(arr.length()) { arr.getJSONObject(it) }

    suspend fun listMemories(): List<JSONObject> =
        runCatching { jsonList(invoke(JSONObject().put("v", 1).put("op", "list_memories")).optJSONArray("items")) }
            .getOrDefault(emptyList())

    suspend fun upsertMemory(key: String, content: String, kind: String = "user_rule", thread: Long? = null): List<JSONObject> {
        val cmd = JSONObject().put("v", 1).put("op", "upsert_memory").put("key", key).put("content", content).put("kind", kind)
        if (thread != null) cmd.put("thread", thread)
        return runCatching { jsonList(invoke(cmd).optJSONArray("items")) }.getOrDefault(emptyList())
    }

    suspend fun deleteMemory(key: String): List<JSONObject> =
        runCatching { jsonList(invoke(JSONObject().put("v", 1).put("op", "delete_memory").put("key", key)).optJSONArray("items")) }
            .getOrDefault(emptyList())

    suspend fun compactThread(thread: Long, summary: String? = null): JSONObject {
        val cmd = JSONObject().put("v", 1).put("op", "compact_thread").put("thread", thread)
        if (!summary.isNullOrBlank()) cmd.put("summary", summary)
        return invoke(cmd)
    }

    suspend fun listSkills(): List<JSONObject> =
        runCatching { jsonList(invoke(JSONObject().put("v", 1).put("op", "list_skills")).optJSONArray("items")) }
            .getOrDefault(emptyList())

    suspend fun loadSkill(name: String): JSONObject =
        invoke(JSONObject().put("v", 1).put("op", "load_skill").put("name", name))

    suspend fun upsertSkill(name: String, description: String, body: String): List<JSONObject> {
        val cmd = JSONObject().put("v", 1).put("op", "upsert_skill")
            .put("name", name).put("description", description).put("body", body)
        return runCatching { jsonList(invoke(cmd).optJSONArray("items")) }.getOrDefault(emptyList())
    }

    suspend fun deleteSkill(name: String): List<JSONObject> =
        runCatching { jsonList(invoke(JSONObject().put("v", 1).put("op", "delete_skill").put("name", name)).optJSONArray("items")) }
            .getOrDefault(emptyList())

    suspend fun listMcpServers(): List<JSONObject> =
        runCatching { jsonList(invoke(JSONObject().put("v", 1).put("op", "list_mcp_servers")).optJSONArray("items")) }
            .getOrDefault(emptyList())

    suspend fun upsertMcpServer(name: String, url: String, tools: org.json.JSONArray = org.json.JSONArray()): JSONObject =
        invoke(JSONObject().put("v", 1).put("op", "upsert_mcp_server")
            .put("name", name).put("url", url).put("enabled", true).put("tools", tools))

    suspend fun deleteMcpServer(name: String): List<JSONObject> =
        runCatching { jsonList(invoke(JSONObject().put("v", 1).put("op", "delete_mcp_server").put("name", name)).optJSONArray("items")) }
            .getOrDefault(emptyList())

    suspend fun runDataQuery(rowsJson: String, sql: String): JSONObject = withContext(Dispatchers.IO) {
        val cmd = JSONObject().put("v", 1).put("op", "run_data_query").put("rows_json", rowsJson).put("sql", sql)
        JSONObject(checkNotNull(Core.call("", cmd.toString())))
    }

    suspend fun buildMcpRpc(id: Long, tool: String, argsJson: String): JSONObject = withContext(Dispatchers.IO) {
        val cmd = JSONObject().put("v", 1).put("op", "mcp_rpc_request")
            .put("id", id).put("tool", tool).put("arguments_json", argsJson)
        JSONObject(checkNotNull(Core.call("", cmd.toString())))
    }
}
