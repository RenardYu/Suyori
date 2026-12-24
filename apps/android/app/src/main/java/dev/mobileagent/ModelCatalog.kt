package dev.mobileagent

import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

internal class ServiceError(val status: Int, val reason: String? = null) : Exception() {
    companion object {
        // 服务错误可能回显用户输入，跨桥只传已知类别。
        fun fromBody(status: Int, bytes: ByteArray): ServiceError {
            val detail = runCatching { JSONObject(String(bytes, Charsets.UTF_8)).optJSONObject("error") }.getOrNull()
            val reason = when {
                detail?.optString("code") == "insufficient_quota" -> "quota"
                detail?.optString("code") == "model_not_found" -> "model"
                detail?.optString("param") == "reasoning_effort" ||
                    detail?.optString("message")?.contains("reasoning_effort") == true -> "reasoning"
                else -> null
            }
            return ServiceError(status, reason)
        }
    }
    val hint get() = when (status) {
        0 -> "无法读取已保存的密钥，请重新填写。"
        401 -> "API Key 无效，请检查后再试。"
        403 -> "当前密钥没有读取模型列表的权限。"
        429 -> "请求过于频繁，请稍后重试。"
        else -> "服务暂时不可用，请稍后重试。"
    }
}

// 与核心的模型字段上限一致，阻止控制字符出现在历史记录中。
internal fun validModelId(id: String) = id.length in 1..100 && id.all { it in '!'..'~' }

private val nonChat = listOf("embedding", "moderation", "whisper", "dall-e", "tts", "transcribe",
    "realtime", "gpt-live-", "davinci", "babbage", "instruct", "audio", "image", "sora", "search-preview", "deep-research", "codex", "computer-use")

internal suspend fun fetchModels(provider: Provider, customBaseUrl: String? = null, get: suspend (URL) -> JSONObject): List<String> {
    val ids = linkedSetOf<String>()
    val cursors = mutableSetOf<String>()
    var cursor: String? = null
    // 兼容无分页响应，分页时只接受游标，地址始终由应用提供。
    repeat(20) {
        currentCoroutineContext().ensureActive()
        val query = if (provider == Provider.OPENAI) {
            "?limit=500" + (cursor?.let { "&after=" + URLEncoder.encode(it, "UTF-8") } ?: "")
        } else ""
        val page = get(URL(provider.modelsUrl(customBaseUrl) + query))
        val rows = page.getJSONArray("data")
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val id = row.opt("id") as? String ?: continue
            if (!validModelId(id)) continue
            if (provider == Provider.OPENAI && nonChat.any { id.contains(it, ignoreCase = true) }) continue
            if (listOf("input_modalities", "output_modalities").any { field ->
                val modes = row.optJSONArray(field)
                modes != null && (0 until modes.length()).none { modes.optString(it) == "text" }
            }) continue
            ids.add(id)
        }
        if (provider != Provider.OPENAI || !page.optBoolean("has_more")) {
            return ids.sortedBy {
                when {
                    it == provider.defaultModel -> 0
                    it.contains("healthcare") || it.startsWith("ft:") -> 2
                    else -> 1
                }
            }
        }
        val next = page.getString("last_id")
        check(next.isNotBlank() && next.length <= 512 && cursors.add(next))
        cursor = next
    }
    error("模型分页过多")
}
