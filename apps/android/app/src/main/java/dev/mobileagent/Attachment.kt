package dev.mobileagent

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

// 选择时读入有界快照。仅在发送时归档到应用私有目录，外部 URI 不进入请求和会话库。
internal class Attachment private constructor(val name: String, private val mime: String, private val bytes: ByteArray) {
    val size get() = bytes.size
    val pdf get() = mime == "application/pdf"

    companion object {
        private const val MAX = 8 * 1024 * 1024

        fun pick(resolver: ContentResolver, uris: List<Uri>, selected: List<Attachment>): List<Attachment> {
            require(selected.size + uris.size <= 4) { "每条消息最多添加 4 个文件。" }
            var remaining = MAX - selected.sumOf { it.size }
            return uris.map { uri ->
                require(uri.scheme == ContentResolver.SCHEME_CONTENT) { "请从系统文件管理器选择文件。" }
                val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                } ?: "附件"
                checkNotNull(resolver.openInputStream(uri)).use { read(name, it, remaining) }.also { remaining -= it.size }
            }
        }

        fun read(name: String, input: InputStream, remaining: Int = MAX): Attachment {
            require(name.isNotBlank() && name.toByteArray().size <= 200 &&
                !name.contains(Regex("""[/\\:\p{Cc}\p{Cf}]""")) && name != "." && name != "..") { "请检查附件名称。" }
            val buffer = ByteArray(16384)
            val result = ByteArrayOutputStream()
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                require(n > 0 && result.size() + n <= remaining) { "每条消息的附件合计不能超过 8 MiB。" }
                result.write(buffer, 0, n)
            }
            val data = result.toByteArray()
            val head = String(data, 0, minOf(data.size, 12), Charsets.ISO_8859_1)
            val mime = when {
                head.startsWith("%PDF-") -> "application/pdf"
                head.startsWith("\u00ff\u00d8\u00ff") -> "image/jpeg"
                head.startsWith("\u0089PNG\r\n\u001a\n") -> "image/png"
                head.startsWith("RIFF") && head.endsWith("WEBP") -> "image/webp"
                else -> {
                    require(data.size <= 131072 && 0.toByte() !in data &&
                        runCatching { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)) }.isSuccess) {
                        "请选择 128 KiB 以内的 UTF-8 文本、PNG、JPG、WebP 或 PDF。"
                    }
                    "text/plain"
                }
            }
            return Attachment(name, mime, data)
        }
    }

    fun archive(folder: File) {
        val directory = File(folder, UUID.randomUUID().toString())
        check(directory.mkdirs())
        // 随机父目录避免同名覆盖，显示名只作为叶节点。
        File(directory, name).writeBytes(bytes)
    }

    fun part(responses: Boolean): JSONObject {
        if (mime == "text/plain") return JSONObject().put("type", if (responses) "input_text" else "text")
            .put("text", "附件「$name」\n" + bytes.toString(Charsets.UTF_8))
        val url = "data:$mime;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
        if (pdf) {
            val file = JSONObject().put("filename", name).put("file_data", url)
            return if (responses) file.put("type", "input_file") else JSONObject().put("type", "file").put("file", file)
        }
        return if (responses) JSONObject().put("type", "input_image").put("image_url", url)
        else JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", url))
    }
}

internal fun attachParts(request: JSONObject, api: String, files: List<Attachment>) {
    if (files.isEmpty()) return
    val responses = api == "responses"
    val messages = request.getJSONArray(if (responses) "input" else "messages")
    val last = messages.getJSONObject(messages.length() - 1)
    check(last.getString("role") == "user")
    val parts = JSONArray().put(JSONObject().put("type", if (responses) "input_text" else "text")
        .put("text", last.getString("content")))
    files.forEach { parts.put(it.part(responses)) }
    last.put("content", parts)
}
