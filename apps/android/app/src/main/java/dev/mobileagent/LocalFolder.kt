package dev.mobileagent

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract as Documents
import android.provider.DocumentsContract.Document
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

internal data class FolderEntry(val uri: Uri, val name: String, val directory: Boolean,
                               val size: Long?, val modified: Long?, val flags: Int)

// 外部目录只接受系统返回的树。私有工作区与数据库、附件分开存放。
// Agent 的读写由 AgentFiles.kt 按相对路径执行，这里只负责浏览和预览。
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

    // hidden 只用于删除和新建前的完整核对，不向模型或界面展示隐藏项。
    fun children(resolver: ContentResolver, limit: Int = Int.MAX_VALUE, hidden: Boolean = false): List<FolderEntry> = buildList {
        if (isDefault) {
            val flags = Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_MOVE or
                Document.FLAG_SUPPORTS_RENAME
            for (item in checkNotNull(privateRoot().listFiles())) {
                if (size >= limit) break
                if (!hidden && item.name.startsWith('.')) continue
                val path = item.toPath()
                if (Files.isSymbolicLink(path)) continue
                val directory = Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                if (directory || Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    add(FolderEntry(Uri.fromFile(item), item.name, directory, if (directory) null else item.length(),
                        item.lastModified(), flags))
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
                // 无名条目也会阻止删除，不能当作空目录。
                val name = it.getString(1) ?: if (hidden) "" else continue
                if (!hidden && name.startsWith('.')) continue
                val mime = checkNotNull(it.getString(2))
                add(FolderEntry(Documents.buildDocumentUriUsingTree(uri, it.getString(0)), name,
                    mime == Document.MIME_TYPE_DIR, if (it.isNull(3)) null else it.getLong(3),
                    if (it.isNull(4)) null else it.getLong(4), it.getInt(5)))
            }
        }
    }

    // 工作区面板的本机预览。只显示 64 KiB 以内的 UTF-8 文本。
    fun read(resolver: ContentResolver, name: String): String {
        val file = children(resolver).single { !it.directory && it.name == name }
        val (data, truncated) = readLimited { resolver.openInputStream(file.uri) }
        require(!truncated)
        return decodeText(data, false)
    }
}
