package dev.mobileagent

import android.Manifest.permission
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract as Documents
import android.provider.DocumentsContract.Document
import android.provider.MediaStore
import android.provider.Settings
import android.system.Os
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileDescriptor
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

// 与 Rust 核心一致：单次文本读写上限和每次发送的工具调用上限。
internal const val TEXT_LIMIT = 65536
internal const val AGENT_STEPS = 16

// 失败码直接作为工具回执交给模型，不附带系统异常文本。
internal class FileError(val code: String) : Exception(code)

internal enum class Scope(val key: String, val title: String) {
    WORKSPACE("workspace", "工作区"),
    DEVICE("device", "手机存储");

    companion object {
        fun of(key: Any?) = entries.single { it.key == key }
    }
}

internal enum class FileKind(val key: String, val title: String, private val extensions: Set<String> = emptySet()) {
    ANY("any", "文件或文件夹"),
    FOLDER("folder", "文件夹"),
    AUDIO("audio", "音频", setOf("mp3", "flac", "m4a", "aac", "wav", "ogg", "opus", "wma", "ape", "mflac", "mgg",
        "qmc0", "qmc3", "qmcflac", "kgm", "ncm")),
    IMAGE("image", "图片", setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "dng")),
    VIDEO("video", "视频", setOf("mp4", "mov", "m4v", "mkv", "avi", "webm", "3gp")),
    DOCUMENT("document", "文档", setOf("txt", "md", "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "csv",
        "json", "rtf", "epub", "pages", "numbers", "key"));

    fun matches(name: String, directory: Boolean) = when (this) {
        ANY -> true
        FOLDER -> directory
        else -> !directory && name.substringAfterLast('.', "").lowercase() in extensions
    }

    companion object {
        fun of(key: Any?) = entries.single { it.key == key }
    }
}

private val invalidName = Regex("""[/\\:\p{Cc}\u202a-\u202e\u2066-\u2069]""")

// 每段都必须是可见名称，不能是隐藏项、上级目录或带控制字符的名称。
internal fun validName(name: String) = name.isNotEmpty() && name == name.trim() && !name.startsWith('.') &&
    name.toByteArray().size <= 255 && !invalidName.containsMatchIn(name)

internal fun validPath(path: String, root: Boolean = false): Boolean =
    if (path.isEmpty()) root
    else path.toByteArray().size <= 1024 && path.split('/').let { it.size <= 32 && it.all(::validName) }

internal fun parentOf(path: String) = path.substringBeforeLast('/', "")
internal fun nameOf(path: String) = path.substringAfterLast('/')
private fun join(parent: String, name: String) = if (parent.isEmpty()) name else "$parent/$name"

private val blockedDirectories = listOf("Android/data", "Android/obb")
private fun blockedPath(path: String) = blockedDirectories.any {
    path.equals(it, ignoreCase = true) || path.startsWith("$it/", ignoreCase = true)
}

private val stampFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
private fun stamp(millis: Long?): String? =
    millis?.takeIf { it > 0 }?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(stampFormat) }

private fun describe(key: String, value: String, directory: Boolean, size: Long?, modified: Long?): JSONObject {
    val item = JSONObject().put(key, value).put("directory", directory)
    if (!directory && size != null) item.put("size", size)
    stamp(modified)?.let { item.put("modified", it) }
    return item
}

private fun found(matches: JSONArray, truncated: Boolean, scanned: Int, source: String) =
    JSONObject().put("matches", matches).put("truncated", truncated).put("scanned", scanned).put("source", source)

private val successes = setOf("created", "overwritten", "folder_created", "moved", "deleted")

// 成功回执带路径，其他状态作为错误码回传。
internal fun outcome(status: String, path: String, to: String? = null): JSONObject =
    if (status in successes) JSONObject().put("status", status).put("path", path).also { if (to != null) it.put("to", to) }
    else JSONObject().put("error", status)

// 最多读取 64 KiB。超出时只返回前缀并标记截断。
internal fun readLimited(open: () -> InputStream?): Pair<ByteArray, Boolean> {
    val buffer = ByteArray(TEXT_LIMIT + 1)
    var size = 0
    checkNotNull(open()).use { stream ->
        while (size < buffer.size) {
            val n = stream.read(buffer, size, buffer.size - size)
            if (n < 0) break
            size += n
        }
    }
    return if (size > TEXT_LIMIT) buffer.copyOf(TEXT_LIMIT) to true else buffer.copyOf(size) to false
}

// 截断时丢弃末尾不完整的 UTF-8 字符。二进制或无效编码不回传。
internal fun decodeText(data: ByteArray, truncated: Boolean): String {
    var end = data.size
    if (truncated && end > 0) {
        var i = end - 1
        var continuation = 0
        while (i > 0 && continuation < 3 && (data[i].toInt() and 0xC0) == 0x80) { i--; continuation++ }
        val lead = data[i].toInt() and 0xFF
        val need = when {
            lead >= 0xF0 -> 4
            lead >= 0xE0 -> 3
            lead >= 0xC0 -> 2
            else -> 1
        }
        if (need > end - i) end = i
    }
    val text = try { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data, 0, end)).toString() }
        catch (_: CharacterCodingException) { throw FileError("not_text") }
    if ('\u0000' in text) throw FileError("not_text")
    return text
}

internal fun fdMatches(fd: FileDescriptor, data: ByteArray): Boolean {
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

internal fun fdReplace(fd: FileDescriptor, data: ByteArray) {
    var offset = 0
    while (offset < data.size) {
        val n = Os.pwrite(fd, data, offset, data.size - offset, offset.toLong())
        check(n > 0)
        offset += n
    }
    Os.ftruncate(fd, data.size.toLong())
    Os.fsync(fd)
    check(fdMatches(fd, data))
}

// 在同一个描述符上核对原文再覆盖，失败时尽量写回原字节。
internal fun overwriteThrough(descriptor: ParcelFileDescriptor?, original: ByteArray, data: ByteArray,
                              readBack: () -> Pair<ByteArray, Boolean>): String {
    val pfd = descriptor ?: return "unsupported"
    val written = pfd.use {
        val fd = it.fileDescriptor
        if (!fdMatches(fd, original)) return "changed"
        try {
            fdReplace(fd, data)
            true
        } catch (_: Exception) {
            if (!fdMatches(fd, original)) fdReplace(fd, original)
            false
        }
    }
    val (actual, truncated) = readBack()
    if (truncated) return "unverified"
    return when {
        written && actual.contentEquals(data) -> "overwritten"
        actual.contentEquals(original) -> "restored"
        else -> "unverified"
    }
}

// 确认时的目标快照。执行前再次比对，期间被替换或改写就停止。
internal data class FileSnapshot(val path: String, val directory: Boolean, val size: Long?, val identity: String,
                             val original: String?)

// 工具的操作根目录。模型只提供相对路径，根目录由宿主在主线程固定。
internal abstract class AgentRoot(val title: String) {
    abstract fun list(path: String): JSONObject
    abstract suspend fun search(path: String, query: String, kind: FileKind): JSONObject
    abstract fun read(path: String): JSONObject
    abstract fun snapshot(path: String, text: Boolean): FileSnapshot
    abstract fun create(path: String, content: String): JSONObject
    abstract fun mkdir(path: String): JSONObject
    abstract fun move(path: String, to: String): JSONObject
    abstract fun overwrite(snapshot: FileSnapshot, content: String): JSONObject
    abstract fun delete(snapshot: FileSnapshot): JSONObject

    suspend fun run(action: DeviceAction.Files, snapshot: FileSnapshot?): JSONObject {
        val root = action is DeviceAction.ListFiles || action is DeviceAction.FindFiles
        if (!validPath(action.path, root)) throw FileError("invalid")
        return when (action) {
            is DeviceAction.ListFiles -> list(action.path)
            is DeviceAction.FindFiles -> search(action.path, action.query, action.kind)
            is DeviceAction.ReadFile -> read(action.path)
            is DeviceAction.CreateFile -> {
                if (action.content.toByteArray().size > TEXT_LIMIT) throw FileError("too_large")
                create(action.path, action.content)
            }
            is DeviceAction.MakeFolder -> mkdir(action.path)
            is DeviceAction.Move -> {
                if (!validPath(action.to) || action.to == action.path || action.to.startsWith(action.path + "/")) {
                    throw FileError("invalid")
                }
                move(action.path, action.to)
            }
            is DeviceAction.Overwrite -> {
                val target = checkNotNull(snapshot)
                check(target.path == action.path)
                if (action.content.toByteArray().size > TEXT_LIMIT) throw FileError("too_large")
                overwrite(target, action.content)
            }
            is DeviceAction.Delete -> {
                val target = checkNotNull(snapshot)
                check(target.path == action.path)
                delete(target)
            }
        }
    }

    companion object {
        fun of(context: Context, folder: LocalFolder): AgentRoot =
            if (folder.isDefault) FileRoot(context, File(checkNotNull(folder.uri.path)), folder.title, shared = false)
            else TreeRoot(context.contentResolver, folder)

        fun device(context: Context): AgentRoot = FileRoot(context, StorageAccess.root(), Scope.DEVICE.title, shared = true)
    }
}

// 私有工作区和共享存储都用普通文件接口，逐段拒绝符号链接。
internal class FileRoot(private val context: Context, base: File, title: String, private val shared: Boolean) :
    AgentRoot(title) {
    private val root: File = base.also {
        if (!shared) it.mkdirs()
        if (Files.isSymbolicLink(it.toPath())) throw FileError("unsupported")
    }.canonicalFile

    private fun resolve(path: String): File {
        if (!validPath(path, root = true)) throw FileError("invalid")
        if (shared && blockedPath(path)) throw FileError("no_access")
        var current = root
        if (path.isEmpty()) return current
        for (segment in path.split('/')) {
            if (exists(current) && !directory(current)) throw FileError("unsupported")
            if (!validName(segment)) throw FileError("invalid")
            current = File(current, segment)
            if (Files.isSymbolicLink(current.toPath())) throw FileError("unsupported")
        }
        return current
    }

    private fun relative(file: File) = file.path.removePrefix(root.path).trimStart('/')
    private fun exists(file: File) = Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
    private fun directory(file: File) = Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS)
    private fun requireDirectory(file: File) {
        if (!directory(file)) throw FileError(if (exists(file)) "unsupported" else "not_found")
    }
    private fun regular(file: File) = Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)
    private fun visible(file: File) = validPath(relative(file)) && !(shared && blockedPath(relative(file))) &&
        (directory(file) || regular(file))
    private fun identity(file: File) = Os.lstat(file.path).let { "${it.st_dev}:${it.st_ino}:${it.st_size}:${file.lastModified()}" }
    private fun item(file: File, key: String, value: String) =
        directory(file).let { describe(key, value, it, if (it) null else file.length(), file.lastModified()) }

    private fun scan(vararg files: File) {
        if (shared) runCatching { MediaScannerConnection.scanFile(context, files.map { it.path }.toTypedArray(), null, null) }
    }

    override fun list(path: String): JSONObject {
        val folder = resolve(path)
        requireDirectory(folder)
        val items = (folder.listFiles() ?: throw FileError("no_access")).filter(::visible)
            .sortedWith(compareBy<File>({ !directory(it) }, { it.name.lowercase() }))
        val entries = JSONArray()
        items.take(200).forEach { entries.put(item(it, "name", it.name)) }
        return JSONObject().put("path", path).put("entries", entries).put("truncated", items.size > 200)
    }

    override suspend fun search(path: String, query: String, kind: FileKind): JSONObject {
        val start = resolve(path)
        requireDirectory(start)
        val queue = ArrayDeque<File>()
        queue.add(start)
        val matches = JSONArray()
        var budget = if (shared) 20000 else 5000
        var folders = if (shared) 1999 else 255
        var scanned = 0
        var truncated = false
        while (queue.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val folder = queue.removeFirst()
            val items = folder.listFiles()
            if (items == null) {
                if (folder == start) throw FileError("no_access")
                truncated = true
                continue
            }
            for (child in items) {
                if (budget-- <= 0) return found(matches, true, scanned, "files")
                scanned++
                if (!visible(child)) continue
                val isDirectory = directory(child)
                if (isDirectory) {
                    if (folders-- > 0) queue.add(child) else truncated = true
                }
                if (child.name.contains(query, ignoreCase = true) && kind.matches(child.name, isDirectory)) {
                    if (matches.length() == 100) return found(matches, true, scanned, "files")
                    matches.put(item(child, "path", relative(child)))
                }
            }
        }
        return found(matches, truncated, scanned, "files")
    }

    override fun read(path: String): JSONObject {
        val file = resolve(path)
        if (!regular(file)) throw FileError(if (directory(file)) "unsupported" else "not_found")
        val (data, truncated) = readLimited { file.inputStream() }
        return JSONObject().put("path", path).put("text", decodeText(data, truncated))
            .put("size", file.length()).put("truncated", truncated)
    }

    override fun snapshot(path: String, text: Boolean): FileSnapshot {
        val file = resolve(path)
        if (!exists(file)) throw FileError("not_found")
        val isDirectory = directory(file)
        if (isDirectory && text) throw FileError("unsupported")
        if (!isDirectory && !regular(file)) throw FileError("unsupported")
        if (isDirectory && (file.list() ?: throw FileError("no_access")).isNotEmpty()) throw FileError("not_empty")
        val original = if (text) {
            val (data, truncated) = readLimited { file.inputStream() }
            if (truncated) throw FileError("too_large")
            decodeText(data, false)
        } else null
        return FileSnapshot(path, isDirectory, if (isDirectory) null else file.length(), identity(file), original)
    }

    override fun create(path: String, content: String): JSONObject {
        val data = content.toByteArray()
        val parent = resolve(parentOf(path))
        requireDirectory(parent)
        val target = resolve(path)
        try {
            Files.write(target.toPath(), data, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        } catch (_: FileAlreadyExistsException) { return outcome("exists", path) }
        val (back, truncated) = readLimited { target.inputStream() }
        scan(target)
        return outcome(if (!truncated && back.contentEquals(data)) "created" else "unverified", path)
    }

    override fun mkdir(path: String): JSONObject {
        val parent = resolve(parentOf(path))
        requireDirectory(parent)
        val target = resolve(path)
        try { Files.createDirectory(target.toPath()) }
        catch (_: FileAlreadyExistsException) { return outcome("exists", path) }
        scan(target)
        return outcome(if (directory(target)) "folder_created" else "unverified", path)
    }

    override fun move(path: String, to: String): JSONObject {
        if (to == path || to.startsWith("$path/")) throw FileError("invalid")
        val source = resolve(path)
        if (!exists(source)) throw FileError("not_found")
        val parent = resolve(parentOf(to))
        requireDirectory(parent)
        val target = resolve(to)
        if (exists(target)) return outcome("exists", path)
        // 不带替换选项，目标出现同名项时由系统拒绝。
        try { Files.move(source.toPath(), target.toPath()) }
        catch (_: FileAlreadyExistsException) { return outcome("exists", path) }
        catch (_: DirectoryNotEmptyException) { return outcome("unsupported", path) }
        val moved = exists(target) && !exists(source)
        scan(source, target)
        return outcome(if (moved) "moved" else "unverified", path, to)
    }

    override fun overwrite(snapshot: FileSnapshot, content: String): JSONObject {
        val file = resolve(snapshot.path)
        if (!regular(file) || identity(file) != snapshot.identity) return outcome("changed", snapshot.path)
        val status = overwriteThrough(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE),
            checkNotNull(snapshot.original).toByteArray(), content.toByteArray()) { readLimited { file.inputStream() } }
        scan(file)
        return outcome(status, snapshot.path)
    }

    override fun delete(snapshot: FileSnapshot): JSONObject {
        val file = resolve(snapshot.path)
        if (!exists(file) || directory(file) != snapshot.directory || identity(file) != snapshot.identity) {
            return outcome("changed", snapshot.path)
        }
        try { Files.delete(file.toPath()) }
        catch (_: DirectoryNotEmptyException) { return outcome("not_empty", snapshot.path) }
        scan(file)
        return outcome(if (exists(file)) "unverified" else "deleted", snapshot.path)
    }
}

// 用户选择的系统目录。逐段按可见名称查找，所有操作留在同一棵授权树内。
internal class TreeRoot(private val resolver: ContentResolver, private val base: LocalFolder) : AgentRoot(base.title) {
    private class Located(val parent: LocalFolder, val entry: FolderEntry)

    private fun locate(path: String): Located {
        var current = base
        val segments = path.split('/')
        segments.forEachIndexed { i, segment ->
            if (!validName(segment)) throw FileError("invalid")
            val entry = current.children(resolver).singleOrNull { it.name == segment } ?: throw FileError("not_found")
            if (i == segments.lastIndex) return Located(current, entry)
            if (!entry.directory) throw FileError("unsupported")
            current = LocalFolder(entry.uri, entry.name, current)
        }
        throw FileError("not_found")
    }

    private fun folderAt(path: String): LocalFolder {
        if (path.isEmpty()) return base
        val target = locate(path)
        if (!target.entry.directory) throw FileError("unsupported")
        return LocalFolder(target.entry.uri, target.entry.name, target.parent)
    }

    private fun item(entry: FolderEntry, key: String, value: String) =
        describe(key, value, entry.directory, entry.size, entry.modified)

    override fun list(path: String): JSONObject {
        val items = folderAt(path).children(resolver).filter { validName(it.name) && validPath(join(path, it.name)) }
            .sortedWith(compareBy<FolderEntry>({ !it.directory }, { it.name.lowercase() }))
        val entries = JSONArray()
        items.take(200).forEach { entries.put(item(it, "name", it.name)) }
        return JSONObject().put("path", path).put("entries", entries).put("truncated", items.size > 200)
    }

    override suspend fun search(path: String, query: String, kind: FileKind): JSONObject {
        val start = folderAt(path)
        val queue = ArrayDeque<Pair<LocalFolder, String>>()
        queue.add(start to path)
        val seen = mutableSetOf(start.uri)
        val matches = JSONArray()
        var budget = 5000
        var folders = 255
        var scanned = 0
        var truncated = false
        while (queue.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val (folder, prefix) = queue.removeFirst()
            val items = try { folder.children(resolver, budget + 1) } catch (e: Exception) {
                if (folder == start) throw e
                truncated = true
                continue
            }
            for (entry in items) {
                if (budget-- <= 0) return found(matches, true, scanned, "files")
                scanned++
                if (!validName(entry.name) || !seen.add(entry.uri)) continue
                val relative = join(prefix, entry.name)
                if (!validPath(relative)) { truncated = true; continue }
                if (entry.directory) {
                    if (folders-- > 0) queue.add(LocalFolder(entry.uri, entry.name, folder) to relative) else truncated = true
                }
                if (entry.name.contains(query, ignoreCase = true) && kind.matches(entry.name, entry.directory)) {
                    if (matches.length() == 100) return found(matches, true, scanned, "files")
                    matches.put(item(entry, "path", relative))
                }
            }
        }
        return found(matches, truncated, scanned, "files")
    }

    override fun read(path: String): JSONObject {
        val target = locate(path).entry
        if (target.directory) throw FileError("unsupported")
        val (data, truncated) = readLimited { resolver.openInputStream(target.uri) }
        val result = JSONObject().put("path", path).put("text", decodeText(data, truncated)).put("truncated", truncated)
        result.put("size", target.size ?: if (truncated) JSONObject.NULL else data.size)
        return result
    }

    override fun snapshot(path: String, text: Boolean): FileSnapshot {
        val target = locate(path)
        val entry = target.entry
        if (entry.directory && text) throw FileError("unsupported")
        val required = if (text) Document.FLAG_SUPPORTS_WRITE else Document.FLAG_SUPPORTS_DELETE
        if (entry.flags and required == 0) throw FileError("unsupported")
        if (entry.directory &&
            LocalFolder(entry.uri, entry.name, target.parent).children(resolver, 1, hidden = true).isNotEmpty()) {
            throw FileError("not_empty")
        }
        val original = if (text) {
            val (data, truncated) = readLimited { resolver.openInputStream(entry.uri) }
            if (truncated) throw FileError("too_large")
            decodeText(data, false)
        } else null
        return FileSnapshot(path, entry.directory, entry.size, entry.toString(), original)
    }

    private fun createEntry(path: String, mime: String): Pair<Uri, FolderEntry>? {
        val parent = folderAt(parentOf(path))
        val name = nameOf(path)
        val before = parent.children(resolver, hidden = true)
        if (before.any { it.name.equals(name, ignoreCase = true) }) return null
        val created = Documents.createDocument(resolver, parent.uri, mime, name) ?: throw FileError("unsupported")
        // 提供方可能自动改名。名称或身份不符时删除刚建的空项。
        val entry = parent.children(resolver, hidden = true).singleOrNull { it.uri == created }
        if (entry == null || entry.name != name || before.any { it.uri == created }) {
            if (entry != null && before.none { it.uri == created }) runCatching { Documents.deleteDocument(resolver, created) }
            throw FileError("unverified")
        }
        return created to entry
    }

    override fun create(path: String, content: String): JSONObject {
        val data = content.toByteArray()
        val extension = nameOf(path).substringAfterLast('.', "").lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
        val (created, entry) = createEntry(path, mime) ?: return outcome("exists", path)
        if (entry.directory) return outcome("unverified", path)
        checkNotNull(resolver.openOutputStream(created, "w")).use { it.write(data) }
        val (back, truncated) = readLimited { resolver.openInputStream(created) }
        return outcome(if (!truncated && back.contentEquals(data)) "created" else "unverified", path)
    }

    override fun mkdir(path: String): JSONObject {
        val (_, entry) = createEntry(path, Document.MIME_TYPE_DIR) ?: return outcome("exists", path)
        return outcome(if (entry.directory) "folder_created" else "unverified", path)
    }

    override fun move(path: String, to: String): JSONObject {
        if (to == path || to.startsWith("$path/")) throw FileError("invalid")
        val source = locate(path)
        val target = folderAt(parentOf(to))
        val name = nameOf(to)
        val entries = target.children(resolver, hidden = true)
        if (entries.any { it.name.equals(name, ignoreCase = true) }) {
            return outcome("exists", path)
        }
        var uri = source.entry.uri
        val relocate = Documents.getDocumentId(target.uri) != Documents.getDocumentId(source.parent.uri)
        if (name != source.entry.name && source.entry.flags and Document.FLAG_SUPPORTS_RENAME == 0) {
            return outcome("unsupported", path)
        }
        if (relocate) {
            if (entries.any { it.name.equals(source.entry.name, ignoreCase = true) }) {
                return outcome("exists", path)
            }
            if (source.entry.flags and Document.FLAG_SUPPORTS_MOVE == 0) return outcome("unsupported", path)
            // 只请求提供方直接移动，跨提供方失败时不降级为复制后删除。
            uri = Documents.moveDocument(resolver, uri, source.parent.uri, target.uri) ?: return outcome("unverified", path)
        }
        if (name != source.entry.name) {
            uri = Documents.renameDocument(resolver, uri, name) ?: uri
        }
        val moved = target.children(resolver).singleOrNull { it.name == name && it.uri == uri }
        val gone = source.parent.children(resolver, hidden = true).none { it.name == source.entry.name }
        return outcome(if (moved != null && moved.directory == source.entry.directory && gone) "moved" else "unverified",
            path, to)
    }

    override fun overwrite(snapshot: FileSnapshot, content: String): JSONObject {
        val target = runCatching { locate(snapshot.path) }.getOrNull()
        if (target == null || target.entry.toString() != snapshot.identity) return outcome("changed", snapshot.path)
        val uri = target.entry.uri
        val status = overwriteThrough(resolver.openFileDescriptor(uri, "rw"), checkNotNull(snapshot.original).toByteArray(),
            content.toByteArray()) { readLimited { resolver.openInputStream(uri) } }
        return outcome(status, snapshot.path)
    }

    override fun delete(snapshot: FileSnapshot): JSONObject {
        val target = runCatching { locate(snapshot.path) }.getOrNull()
        if (target == null || target.entry.toString() != snapshot.identity) return outcome("changed", snapshot.path)
        val entry = target.entry
        // 提供方删除文件夹会递归，执行前再确认其中没有任何项目，包括隐藏项。
        if (entry.directory &&
            LocalFolder(entry.uri, entry.name, target.parent).children(resolver, 1, hidden = true).isNotEmpty()) {
            return outcome("not_empty", snapshot.path)
        }
        val removed = Documents.deleteDocument(resolver, entry.uri)
        val gone = target.parent.children(resolver, hidden = true).none { it.uri == entry.uri || it.name == entry.name }
        return outcome(if (removed && gone) "deleted" else "unverified", snapshot.path)
    }
}

// 所有文件访问权限由用户在系统设置中开启。Android 10 及以下使用旧版读写权限。
internal object StorageAccess {
    val legacy = arrayOf(permission.READ_EXTERNAL_STORAGE, permission.WRITE_EXTERNAL_STORAGE)

    fun allFiles(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else legacy.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    @Suppress("DEPRECATION")
    fun root(): File = Environment.getExternalStorageDirectory()

    fun settings(context: Context): Intent =
        if (Build.VERSION.SDK_INT >= 30) Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.fromParts("package", context.packageName, null))
        else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
}

// 没有所有文件访问权限时，只读查询系统媒体库中的音频、图片和视频。
internal object MediaIndex {
    val permissions: Array<String>
        get() = if (Build.VERSION.SDK_INT >= 33)
            arrayOf(permission.READ_MEDIA_AUDIO, permission.READ_MEDIA_IMAGES, permission.READ_MEDIA_VIDEO)
        else arrayOf(permission.READ_EXTERNAL_STORAGE)

    fun available(context: Context, kind: FileKind): Boolean {
        if (Build.VERSION.SDK_INT < 33) return PhotoCount.available(context)
        fun granted(key: String) = context.checkSelfPermission(key) == PackageManager.PERMISSION_GRANTED
        val partial = Build.VERSION.SDK_INT >= 34 && granted(permission.READ_MEDIA_VISUAL_USER_SELECTED)
        return when (kind) {
            FileKind.AUDIO -> granted(permission.READ_MEDIA_AUDIO)
            FileKind.IMAGE -> granted(permission.READ_MEDIA_IMAGES) || partial
            FileKind.VIDEO -> granted(permission.READ_MEDIA_VIDEO) || partial
            else -> permissions.any(::granted) || partial
        }
    }

    private fun escape(text: String) = text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    suspend fun search(context: Context, path: String, query: String, kind: FileKind): JSONObject {
        val types = when (kind) {
            FileKind.AUDIO -> listOf(MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO)
            FileKind.IMAGE -> listOf(MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE)
            FileKind.VIDEO -> listOf(MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO)
            FileKind.DOCUMENT -> return found(JSONArray(), false, 0, "media_index")
            else -> listOf(MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE, MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO,
                MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO)
        }
        val relativeColumn = Build.VERSION.SDK_INT >= 29
        @Suppress("DEPRECATION")
        val location = if (Build.VERSION.SDK_INT >= 29) MediaStore.MediaColumns.RELATIVE_PATH else MediaStore.MediaColumns.DATA
        val base = StorageAccess.root().path.trimEnd('/') + "/"
        val selection = StringBuilder(MediaStore.Files.FileColumns.MEDIA_TYPE + " IN (" + types.joinToString(",") + ")")
        val args = mutableListOf<String>()
        if (query.isNotEmpty()) {
            selection.append(" AND (" + MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ? ESCAPE '\\' OR $location LIKE ? ESCAPE '\\')")
            val like = "%" + escape(query) + "%"
            args += like
            args += like
        }
        if (path.isNotEmpty()) {
            selection.append(" AND $location LIKE ? ESCAPE '\\'")
            args += (if (relativeColumn) "" else escape(base)) + escape(path) + "/%"
        }
        val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, location, MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED)
        val cursor = context.contentResolver.query(MediaStore.Files.getContentUri("external"), projection,
            selection.toString(), args.toTypedArray(), MediaStore.MediaColumns.DATE_MODIFIED + " DESC")
            ?: throw FileError("unavailable")
        val matches = JSONArray()
        val folders = linkedSetOf<String>()
        val depth = if (path.isEmpty()) 0 else path.count { it == '/' } + 1
        var scanned = 0
        var truncated = false
        cursor.use {
            while (it.moveToNext()) {
                currentCoroutineContext().ensureActive()
                if (scanned >= 5000) { truncated = true; break }
                scanned++
                val name = it.getString(0) ?: continue
                val raw = it.getString(1) ?: continue
                val folder = if (relativeColumn) raw.trimEnd('/') else raw.removePrefix(base).substringBeforeLast('/', "")
                if (!relativeColumn && !raw.startsWith(base)) continue
                val file = join(folder, name)
                if (!validName(name) || !validPath(file) || blockedPath(file)) continue
                if (kind == FileKind.FOLDER) {
                    // 媒体库没有目录记录，从文件所在路径推出名称匹配的文件夹。
                    val segments = folder.split('/')
                    for (i in depth until segments.size) {
                        if (segments[i].isNotEmpty() && segments[i].contains(query, ignoreCase = true)) {
                            folders.add(segments.subList(0, i + 1).joinToString("/"))
                        }
                    }
                    if (folders.size > 100) { truncated = true; break }
                    continue
                }
                if (matches.length() == 100) { truncated = true; break }
                matches.put(describe("path", file, false, it.getLong(2), it.getLong(3) * 1000))
            }
        }
        folders.take(100).forEach { matches.put(describe("path", it, true, null, null)) }
        return found(matches, truncated, scanned, "media_index")
    }
}
