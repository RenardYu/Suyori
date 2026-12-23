package dev.mobileagent

import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

// 原生只按空行划分 SSE 帧，事件内容由 Rust 判断。
internal suspend fun readEvents(input: java.io.InputStream, onFrame: suspend (Int, String) -> Boolean) {
    val frame = java.io.ByteArrayOutputStream()
    var seq = 0
    var lineEmpty = true
    var total = 0
    while (true) {
        val byte = input.read()
        if (byte < 0) throw java.io.EOFException()
        if (++total > 512 * 1024) throw org.json.JSONException("响应过大")
        if (byte == 13) continue
        if (byte == 10 && lineEmpty) {
            currentCoroutineContext().ensureActive()
            if (frame.size() > 0 && onFrame(++seq, frame.toString("UTF-8"))) return
            frame.reset()
        } else {
            frame.write(byte)
            lineEmpty = byte == 10
        }
    }
}

internal suspend fun requestJson(url: URL, key: String, request: JSONObject? = null,
                                 onFrame: (suspend (Int, String) -> Boolean)? = null): JSONObject {
    val http = url.openConnection() as HttpsURLConnection
    try {
        http.instanceFollowRedirects = false
        http.useCaches = false
        http.connectTimeout = 15000
        http.readTimeout = if (request == null) 15000 else 45000
        http.setRequestProperty("Authorization", "Bearer $key")
        if (request != null) {
            http.requestMethod = "POST"
            http.doOutput = true
            http.setRequestProperty("Content-Type", "application/json")
            http.outputStream.use { it.write(request.toString().toByteArray()) }
        }
        val status = http.responseCode
        if (status !in 100..599) throw java.io.IOException("无效的 HTTP 状态码")
        if (status != 200) {
            val bytes = ByteArray(16384)
            val count = runCatching {
                http.errorStream?.use { stream ->
                    var total = 0
                    while (total < bytes.size) {
                        val read = stream.read(bytes, total, bytes.size - total)
                        if (read <= 0) break
                        total += read
                    }
                    total
                }
            }.getOrNull() ?: 0
            throw ServiceError.fromBody(status, bytes.copyOf(count))
        }
        if (onFrame != null && http.contentType.orEmpty().startsWith("text/event-stream", true)) {
            http.inputStream.buffered().use { readEvents(it, onFrame) }
            return JSONObject()
        }
        val bytes = ByteArray(512 * 1024 + 1)
        var size = 0
        http.inputStream.use { input ->
            while (size < bytes.size) {
                val count = input.read(bytes, size, bytes.size - size)
                if (count < 0) break
                size += count
            }
        }
        if (size >= bytes.size) throw org.json.JSONException("响应过大")
        return JSONObject(String(bytes, 0, size, Charsets.UTF_8))
    } finally {
        http.disconnect()
    }
}
