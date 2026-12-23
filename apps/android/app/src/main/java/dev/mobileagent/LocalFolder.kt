package dev.mobileagent

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract as Documents
import android.provider.DocumentsContract.Document
import java.nio.ByteBuffer
import org.json.JSONArray
import org.json.JSONObject

internal data class FolderEntry(val uri: Uri, val name: String, val directory: Boolean)

// 仅使用系统返回的树和当前目录的直接子项。模型提供的名称不能拼接为地址。
internal data class LocalFolder(val uri: Uri, val title: String, val parent: LocalFolder? = null) {
    companion object {
        fun selected(tree: Uri): LocalFolder {
            require(tree.scheme == ContentResolver.SCHEME_CONTENT && Documents.isTreeUri(tree))
            val id = Documents.getTreeDocumentId(tree)
            return LocalFolder(Documents.buildDocumentUriUsingTree(tree, id), id.substringAfterLast('/').substringAfterLast(':').ifEmpty { "所选文件夹" })
        }
    }

    fun children(resolver: ContentResolver, limit: Int = Int.MAX_VALUE): List<FolderEntry> = buildList {
        val query = Documents.buildChildDocumentsUriUsingTree(uri, Documents.getDocumentId(uri))
        val fields = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
        checkNotNull(resolver.query(query, fields, null, null, null)).use {
            while (size < limit && it.moveToNext()) {
                val name = it.getString(1) ?: continue
                if (name.startsWith('.')) continue
                add(FolderEntry(Documents.buildDocumentUriUsingTree(uri, it.getString(0)), name, it.getString(2) == Document.MIME_TYPE_DIR))
            }
        }
    }

    fun list(resolver: ContentResolver): JSONObject {
        val files = children(resolver, 101)
        val entries = JSONArray()
        files.take(100).forEach {
            entries.put(JSONObject().put("name", it.name).put("directory", it.directory))
        }
        return JSONObject().put("entries", entries).put("truncated", files.size > 100)
    }

    fun read(resolver: ContentResolver, name: String): String {
        val file = children(resolver).single { !it.directory && it.name == name }
        return decode(bytes(resolver, file.uri))
    }

    private fun bytes(resolver: ContentResolver, target: Uri): ByteArray {
        val buffer = ByteArray(32769)
        var size = 0
        checkNotNull(resolver.openInputStream(target)).use { stream ->
            while (size < buffer.size) {
                val n = stream.read(buffer, size, buffer.size - size)
                if (n < 0) break
                check(n > 0)
                size += n
            }
        }
        check(size < buffer.size)
        return buffer.copyOf(size)
    }

    private fun decode(data: ByteArray): String =
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString().also { require('\u0000' !in it) }

    fun create(resolver: ContentResolver, file: DeviceAction.CreateFile): String {
        val data = file.content.toByteArray()
        require(data.size <= 32768)
        val before = children(resolver)
        if (before.any { it.name.equals(file.name, ignoreCase = true) }) return "exists"
        val created = checkNotNull(Documents.createDocument(resolver, uri, "text/plain", file.name))
        // 提供方可能自动重命名。写入前核对新条目的名称和身份，禁止复用已有文件。
        check(before.none { it.uri == created })
        val entry = children(resolver).single { it.name == file.name }
        check(!entry.directory && entry.uri == created)
        checkNotNull(resolver.openOutputStream(created, "w")).use { it.write(data) }
        check(bytes(resolver, created).contentEquals(data))
        return "created"
    }
}
