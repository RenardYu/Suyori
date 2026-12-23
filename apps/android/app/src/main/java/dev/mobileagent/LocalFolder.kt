package dev.mobileagent

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract as Documents
import android.provider.DocumentsContract.Document
import android.system.Os
import java.io.File
import java.io.FileDescriptor
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.ByteBuffer
import org.json.JSONArray
import org.json.JSONObject

internal data class FolderEntry(val uri: Uri, val name: String, val directory: Boolean,
                               val size: Long?, val modified: Long?, val flags: Int)
internal data class FileReview(val source: LocalFolder, val entry: FolderEntry, val original: String?)

// 外部目录只接受系统返回的树。私有工作区与数据库、附件分开存放。
internal data class LocalFolder(val uri: Uri, val title: String, val parent: LocalFolder? = null) {
    val isDefault get() = uri.scheme == ContentResolver.SCHEME_FILE
    val pickerUri get() = uri.takeUnless { isDefault }

    companion object {
        fun default(context: android.content.Context) =
            LocalFolder(Uri.fromFile(File(context.noBackupFilesDir, "workspace")), "默认工作区")

        fun selected(tree: Uri): LocalFolder {
            require(tree.scheme == ContentResolver.SCHEME_CONTENT && Documents.isTreeUri(tree))
            val id = Documents.getTreeDocumentId(tree)
            return LocalFolder(Documents.buildDocumentUriUsingTree(tree, id), id.substringAfterLast('/').substringAfterLast(':').ifEmpty { "所选文件夹" })
        }
    }

    private fun privateRoot(): File {
        check(isDefault)
        val root = File(checkNotNull(uri.path))
        check(root.mkdirs() || Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS))
        return root
    }

    fun children(resolver: ContentResolver, limit: Int = Int.MAX_VALUE): List<FolderEntry> = buildList {
        if (isDefault) {
            val flags = Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_MOVE
            for (item in checkNotNull(privateRoot().listFiles())) {
                if (size >= limit) break
                if (!item.name.startsWith('.') && Files.isRegularFile(item.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    add(FolderEntry(Uri.fromFile(item), item.name, false, item.length(), item.lastModified(), flags))
                }
            }
            return@buildList
        }
        val query = Documents.buildChildDocumentsUriUsingTree(uri, Documents.getDocumentId(uri))
        val fields = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS)
        checkNotNull(resolver.query(query, fields, null, null, null)).use {
            // 云盘尚未列完整时不能据此判断目标不存在或删除成功。
            check(!it.extras.getBoolean(Documents.EXTRA_LOADING) && it.extras.getString(Documents.EXTRA_ERROR) == null)
            while (size < limit && it.moveToNext()) {
                val name = it.getString(1) ?: continue
                if (name.startsWith('.')) continue
                val mime = checkNotNull(it.getString(2))
                add(FolderEntry(Documents.buildDocumentUriUsingTree(uri, it.getString(0)), name,
                    mime == Document.MIME_TYPE_DIR, if (it.isNull(3)) null else it.getLong(3),
                    if (it.isNull(4)) null else it.getLong(4), it.getInt(5)))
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
        require(data.size <= 32768 && file.name.endsWith(".txt", ignoreCase = true) &&
            !file.name.startsWith('.') && file.name.none { it in "/\\:" || it.isISOControl() })
        val before = children(resolver)
        if (before.any { it.name.equals(file.name, ignoreCase = true) }) return "exists"
        if (isDefault) {
            val target = File(privateRoot(), file.name)
            try {
                Files.write(target.toPath(), data, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            } catch (_: java.nio.file.FileAlreadyExistsException) { return "exists" }
            check(bytes(resolver, Uri.fromFile(target)).contentEquals(data))
            return "created"
        }
        val created = checkNotNull(Documents.createDocument(resolver, uri, "text/plain", file.name))
        // 提供方可能自动重命名。写入前核对新条目的名称和身份，禁止复用已有文件。
        check(before.none { it.uri == created })
        val entry = children(resolver).single { it.name == file.name }
        check(!entry.directory && entry.uri == created)
        checkNotNull(resolver.openOutputStream(created, "w")).use { it.write(data) }
        check(bytes(resolver, created).contentEquals(data))
        return "created"
    }

    // 在本机准备确认信息。原文仅用于展示和复核，不作为模型回执。
    fun review(resolver: ContentResolver, action: DeviceAction.Existing): FileReview {
        val entry = children(resolver).single { it.name == action.name }
        require(!entry.directory && entry.uri != uri)
        val required = when (action) {
            is DeviceAction.Delete -> Document.FLAG_SUPPORTS_DELETE
            is DeviceAction.Move -> Document.FLAG_SUPPORTS_MOVE
            is DeviceAction.Overwrite -> Document.FLAG_SUPPORTS_WRITE
        }
        require(entry.flags and required != 0)
        val text = if (action is DeviceAction.Overwrite) decode(bytes(resolver, entry.uri)) else null
        return FileReview(this, entry, text)
    }

    fun change(resolver: ContentResolver, action: DeviceAction.Existing, review: FileReview,
               destination: LocalFolder?): String {
        val file = review.entry
        require(review.source == this && file.name == action.name && !file.directory && file.uri != uri)
        if (action is DeviceAction.Move) {
            val target = checkNotNull(destination)
            if (target.uri == uri) return "exists"
            if (!isDefault) {
                if (target.isDefault || target.uri.authority != uri.authority) return "unsupported"
                if (Documents.getDocumentId(target.uri) == Documents.getDocumentId(uri)) return "exists"
            }
            if (target.children(resolver).any { it.name.equals(file.name, ignoreCase = true) }) return "exists"
        }
        // 目录或文件在等待确认期间发生变化时，不能把同名替代品当成原文件。
        if (children(resolver).singleOrNull { it.name == file.name } != file) return "changed"
        return when (action) {
            is DeviceAction.Delete -> {
                val removed = if (isDefault) Files.deleteIfExists(File(privateRoot(), file.name).toPath())
                    else Documents.deleteDocument(resolver, file.uri)
                if (removed &&
                    children(resolver).none { it.uri == file.uri || it.name == file.name }) "deleted" else "unverified"
            }
            is DeviceAction.Move -> {
                val target = checkNotNull(destination)
                if (isDefault) {
                    // 私有区只产生小型 TXT。先独占新建并回读目标，最后复核源文件才移除。
                    val text = read(resolver, file.name)
                    val status = target.create(resolver, DeviceAction.CreateFile(file.name, text))
                    if (status != "created") return status
                    if (target.read(resolver, file.name) != text ||
                        children(resolver).singleOrNull { it.name == file.name } != file ||
                        read(resolver, file.name) != text) return "unverified"
                    return if (Files.deleteIfExists(File(privateRoot(), file.name).toPath())) "moved" else "unverified"
                }
                // 只允许提供方直接移动。跨卷失败时不降级为复制后删除。
                val moved = Documents.moveDocument(resolver, file.uri, uri, target.uri) ?: return "unverified"
                val newFile = target.children(resolver).singleOrNull { it.name == file.name } ?: return "unverified"
                if (!newFile.directory && Documents.getDocumentId(newFile.uri) == Documents.getDocumentId(moved) &&
                    (file.size == null || file.size == newFile.size) &&
                    children(resolver).none { it.name == file.name || it.uri == file.uri }) "moved" else "unverified"
            }
            is DeviceAction.Overwrite -> overwrite(resolver, file.uri,
                checkNotNull(review.original).toByteArray(), action.content.toByteArray())
        }
    }

    private fun overwrite(resolver: ContentResolver, target: Uri, original: ByteArray, data: ByteArray): String {
        require(data.size <= 32768 && 0.toByte() !in data)
        // 先以不截断的方式打开，在同一个描述符上核对原文。失败时尽量写回原字节。
        val descriptor = if (isDefault) android.os.ParcelFileDescriptor.open(
            File(checkNotNull(target.path)), android.os.ParcelFileDescriptor.MODE_READ_WRITE)
            else resolver.openFileDescriptor(target, "rw") ?: return "unsupported"
        val written = descriptor.use {
            val fd = it.fileDescriptor
            if (!matches(fd, original)) return "changed"
            try {
                replace(fd, data)
                true
            } catch (_: Exception) {
                if (!matches(fd, original)) replace(fd, original)
                false
            }
        }
        val actual = bytes(resolver, target)
        return when {
            written && actual.contentEquals(data) -> "overwritten"
            actual.contentEquals(original) -> "restored"
            else -> "unverified"
        }
    }

    private fun matches(fd: FileDescriptor, data: ByteArray): Boolean {
        if (Os.fstat(fd).st_size != data.size.toLong()) return false
        val result = ByteArray(data.size)
        var offset = 0
        while (offset < data.size) {
            val n = Os.pread(fd, result, offset, data.size - offset, offset.toLong())
            check(n > 0)
            offset += n
        }
        return result.contentEquals(data)
    }

    private fun replace(fd: FileDescriptor, data: ByteArray) {
        var offset = 0
        while (offset < data.size) {
            val n = Os.pwrite(fd, data, offset, data.size - offset, offset.toLong())
            check(n > 0)
            offset += n
        }
        Os.ftruncate(fd, data.size.toLong())
        Os.fsync(fd)
        check(matches(fd, data))
    }
}
