package dev.mobileagent

import android.Manifest.permission
import android.content.ActivityNotFoundException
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
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileDescriptor
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

// 与 Rust 核心一致：单次文本读写上限、局部补丁上限和每次发送的工具调用上限。
internal const val TEXT_LIMIT = 65536
internal const val PATCH_LIMIT = 32768
internal const val AGENT_STEPS = 20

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
    AUDIO("audio", "音频", setOf(
        "mp3", "flac", "m4a", "aac", "wav", "ogg", "opus", "wma", "ape", "aiff", "alac", "mid",
        "mflac", "mflac0", "mgg", "mgg0", "mgg1", "mgg2", "qmc0", "qmc2", "qmc3", "qmcflac",
        "qmcogg", "kgm", "kgma", "kwm", "ncm", "uc"
    )),
    IMAGE("image", "图片", setOf(
        "jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "dng", "avif", "svg",
        "tif", "tiff", "raw", "arw", "cr2", "nef"
    )),
    VIDEO("video", "视频", setOf("mp4", "mov", "m4v", "mkv", "avi", "webm", "3gp", "flv", "ts")),
    DOCUMENT("document", "文档", setOf(
        "txt", "md", "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "csv", "json", "rtf",
        "epub", "mobi", "azw3", "pages", "numbers", "key", "wps", "et", "dps", "log", "xml",
        "yaml", "yml", "toml", "ini", "html", "htm", "css", "js", "ts", "py", "rs", "kt",
        "java", "swift", "c", "cpp", "h", "sh", "sql"
    ));

    fun matches(name: String, directory: Boolean) = when (this) {
        ANY -> true
        FOLDER -> directory
        else -> !directory && name.substringAfterLast('.', "").lowercase() in extensions
    }

    companion object {
        fun of(key: Any?) = entries.single { it.key == key }
    }
}

private val encryptedAudioExtensions = setOf(
    "mgg", "mgg0", "mgg1", "mgg2", "mflac", "mflac0", "qmc0", "qmc2", "qmc3", "qmcflac",
    "qmcogg", "kgm", "kgma", "kwm", "ncm", "uc"
)

// 加密音乐的来源应用包名，与 Rust harness/tools/apps.rs 的映射保持一致。
internal fun preferredPackageFor(name: String): String {
    val lower = name.substringAfterLast('/').lowercase()
    val ext = lower.substringAfterLast('.', "")
    return when {
        lower.contains(".mgg") || lower.contains(".mflac") || lower.contains(".qmc") ||
            ext in setOf("tkm", "bkcmp3", "bkcflac", "mmp4") -> "com.tencent.qqmusic"
        ext == "ncm" || lower.endsWith(".uc!") -> "com.netease.cloudmusic"
        ext in setOf("kgm", "kgma", "vpr") -> "com.kugou.android"
        ext == "kwm" -> "cn.kuwo.player"
        else -> ""
    }
}

internal fun isEncryptedAudioName(name: String): Boolean {
    val lower = name.lowercase()
    val ext = lower.substringAfterLast('.', "")
    if (ext in encryptedAudioExtensions) return true
    return lower.contains(".mgg") || lower.contains(".mflac") || lower.contains(".qmc")
}

private val invalidName = Regex("""[/\\:\p{Cc}\u202a-\u202e\u2066-\u2069]""")

// 每段都必须是可见名称，不能是隐藏项、上级目录或带控制字符的名称。
internal fun validName(name: String) = name.isNotEmpty() && name == name.trim() && !name.startsWith('.') &&
    name.toByteArray().size <= 255 && !invalidName.containsMatchIn(name)

internal fun validPath(path: String, root: Boolean = false): Boolean =
    if (path.isEmpty()) root
    else path.toByteArray().size <= 1024 && path.split('/').let { it.size <= 32 && it.all(::validName) }

// 搜索词支持空格分隔的多关键词片段，允许单个前导点（如 .pdf），禁止控制字符与路径分隔符。
internal fun validQuery(query: String): Boolean {
    if (query.any { Character.isISOControl(it) || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }) return false
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return true
    if (trimmed.toByteArray().size > 255) return false
    return trimmed.split(Regex("\\s+")).all { token ->
        !token.startsWith("..") && validName(token.removePrefix("."))
    }
}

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

private val successes = setOf("created", "overwritten", "edited", "folder_created", "moved", "deleted", "opened")

// 成功回执带路径，其他状态作为错误码回传。
internal fun outcome(status: String, path: String, to: String? = null): JSONObject =
    if (status in successes) JSONObject().put("status", status).put("path", path).also { if (to != null) it.put("to", to) }
    else JSONObject().put("error", status)

// 检索召回增强：常见手机目录与文件类型的中英文同义词映射，支持按多关键词在文件名与相对路径上打分召回。
private val folderAliases: Map<String, List<String>> = mapOf(
    "音乐" to listOf("music", "qqmusic", "netease", "cloudmusic", "kgmusic", "song", "audio"),
    "歌曲" to listOf("song", "music", "qqmusic", "netease", "audio"),
    "歌" to listOf("song", "music"),
    "qq音乐" to listOf("qqmusic", "music/qqmusic"),
    "网易云" to listOf("netease", "cloudmusic"),
    "网易云音乐" to listOf("netease", "cloudmusic"),
    "酷狗" to listOf("kgmusic", "kugou"),
    "微信" to listOf("wechat", "micromsg", "weixin"),
    "qq" to listOf("tencent/qqfile_recv", "qqfile", "mobileqq"),
    "下载" to listOf("download", "downloads"),
    "截图" to listOf("screenshot", "screenshots", "截屏"),
    "截屏" to listOf("screenshot", "screenshots"),
    "照片" to listOf("dcim", "pictures", "camera", "photo"),
    "图片" to listOf("pictures", "dcim", "images", "screenshots"),
    "相册" to listOf("dcim", "pictures", "camera"),
    "壁纸" to listOf("wallpaper", "wallpapers"),
    "视频" to listOf("movies", "video", "dcim"),
    "录音" to listOf("recordings", "record", "sounds", "录音"),
    "文档" to listOf("documents", "docs", "download"),
    "表格" to listOf(".xlsx", ".xls", ".csv"),
    "电子书" to listOf(".epub", ".mobi", ".azw3", "books"),
    "安装包" to listOf(".apk"),
    "压缩包" to listOf(".zip", ".rar", ".7z"),
    "发票" to listOf("invoice", "发票"),
    "简历" to listOf("resume", "cv", "简历")
)

// 统一全角半角与大小写，并去掉空格和常见分隔符，便于「someone like you」命中「Someone-Like_You」。
private fun foldText(s: String): String =
    java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC).lowercase()

private fun compact(s: String): String = s.filterNot { it.isWhitespace() || it in "-_.·&()[]【】（）,，'\"" }

private fun bigrams(s: String): Set<String> = if (s.length < 2) setOf(s) else s.windowed(2).toSet()

private data class QueryMatcher(val raw: String, val tokens: List<List<String>>, val cutoffMillis: Long?) {
    companion object {
        fun build(query: String, modifiedWithinDays: Int): QueryMatcher {
            val trimmed = foldText(query.trim())
            val tokens = if (trimmed.isEmpty()) emptyList() else trimmed.split(Regex("\\s+")).map { token ->
                val alts = mutableListOf(token)
                folderAliases[token]?.let { alts.addAll(it) }
                alts
            }
            val cutoff = if (modifiedWithinDays > 0) {
                System.currentTimeMillis() - modifiedWithinDays.toLong() * 86_400_000L
            } else null
            return QueryMatcher(trimmed, tokens, cutoff)
        }
    }

    fun score(name: String, relativePath: String, modified: Long?): Int {
        if (cutoffMillis != null) {
            val ts = modified ?: 0L
            if (ts < cutoffMillis) return -1
        }
        val lowerName = foldText(name)
        val lowerPath = foldText(relativePath)
        val compactName = compact(lowerName)
        val compactPath = compact(lowerPath)
        var score = 1
        if (tokens.isNotEmpty()) {
            for (alts in tokens) {
                val nameHit = alts.any { lowerName.contains(it) || (it.length > 1 && compactName.contains(compact(it))) }
                val pathHit = !nameHit && alts.any { lowerPath.contains(it) || (it.length > 1 && compactPath.contains(compact(it))) }
                score += when {
                    nameHit -> 30
                    pathHit -> 12
                    else -> {
                        // 模糊兜底：长关键词的字符二元组有 2/3 以上出现在文件名中（容忍错别字、漏字、顺序差异）。
                        val key = compact(alts[0])
                        if (key.length < 3) return -1
                        val grams = bigrams(key)
                        val nameGrams = bigrams(compactName)
                        val coverage = grams.count { it in nameGrams }.toDouble() / grams.size
                        if (coverage < 0.67) return -1
                        6
                    }
                }
            }
            if (lowerName == raw || compactName == compact(raw)) score += 100
            else if (lowerName.startsWith(raw)) score += 60
        }
        // 新鲜度加分：近 7 天 +15，近 30 天 +8
        if (modified != null && modified > 0) {
            val age = System.currentTimeMillis() - modified
            if (age <= 7L * 86_400_000L) score += 15
            else if (age <= 30L * 86_400_000L) score += 8
        }
        return score
    }
}

private data class ScoredHit(
    val path: String,
    val name: String,
    val directory: Boolean,
    val size: Long?,
    val modified: Long?,
    val score: Int
)

private fun buildSearchResponse(
    hits: MutableList<ScoredHit>,
    totalMatches: Int,
    sort: String,
    offset: Int,
    limit: Int,
    truncated: Boolean,
    scanned: Int,
    source: String
): JSONObject {
    val comparator = when (sort) {
        "modified" -> compareByDescending<ScoredHit> { it.modified ?: 0L }.thenBy { it.path.lowercase() }
        "size" -> compareByDescending<ScoredHit> { it.size ?: -1L }.thenBy { it.path.lowercase() }
        "name" -> compareBy<ScoredHit> { it.name.lowercase() }.thenBy { it.path.lowercase() }
        else -> compareByDescending<ScoredHit> { it.score }
            .thenByDescending { it.modified ?: 0L }
            .thenBy { it.path.lowercase() }
    }
    hits.sortWith(comparator)
    val page = if (offset >= hits.size) emptyList() else hits.subList(offset, minOf(offset + limit, hits.size))
    val matches = JSONArray()
    page.forEach { matches.put(describe("path", it.path, it.directory, it.size, it.modified)) }
    val hasMore = offset + page.size < hits.size || truncated
    val result = JSONObject()
        .put("total_matches", totalMatches)
        .put("offset", offset)
        .put("limit", limit)
        .put("returned", page.size)
        .put("has_more", hasMore)
        .put("truncated", truncated || offset + page.size < totalMatches)
        .put("scanned", scanned)
        .put("source", source)
        .put("matches", matches)
    if (offset + page.size < hits.size) result.put("next_offset", offset + page.size)
    return result
}

private fun formatLinesPage(path: String, text: String, size: Long?, rawTruncated: Boolean, startLine: Int, maxLines: Int): JSONObject {
    val lines = if (text.isEmpty()) emptyList() else text.split('\n')
    val totalLines = lines.size
    val from = (startLine - 1).coerceAtLeast(0)
    val slice = if (from >= totalLines) emptyList() else lines.subList(from, minOf(from + maxLines, totalLines))
    val endLine = if (slice.isEmpty()) from else from + slice.size
    val hasMore = endLine < totalLines || rawTruncated
    val out = JSONObject()
        .put("path", path)
        .put("text", slice.joinToString("\n"))
        .put("start_line", startLine)
        .put("end_line", endLine)
        .put("total_lines", totalLines)
        .put("has_more", hasMore)
        .put("truncated", rawTruncated || hasMore)
    if (size != null) out.put("size", size)
    return out
}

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

private fun applyPatch(original: String, oldText: String, newText: String): String {
    val first = original.indexOf(oldText)
    if (first < 0) throw FileError("not_found_in_file")
    if (original.indexOf(oldText, first + 1) >= 0) throw FileError("ambiguous_match")
    val updated = original.substring(0, first) + newText + original.substring(first + oldText.length)
    if (updated.toByteArray().size > TEXT_LIMIT) throw FileError("too_large")
    return updated
}

private fun mimeOf(name: String): String {
    val ext = name.substringAfterLast('.', "").lowercase()
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: when {
        ext in encryptedAudioExtensions -> "audio/*"
        else -> "*/*"
    }
}

// 打开文件：有首选应用（显式指定或加密音乐来源 App）时定向投递，投递失败再退回启动该应用或系统默认。
private fun launchViewer(context: Context, uri: Uri, name: String, path: String, preferredPackage: String = ""): JSONObject {
    val mime = mimeOf(name)
    fun view() = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, mime)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    val encrypted = isEncryptedAudioName(name)
    val pm = context.packageManager
    val installed = preferredPackage.isNotEmpty() && pm.getLaunchIntentForPackage(preferredPackage) != null
    if (installed) {
        try {
            context.startActivity(view().setPackage(preferredPackage))
            return JSONObject().put("status", "opened").put("path", path).put("mime", mime).put("package", preferredPackage)
        } catch (_: ActivityNotFoundException) {
            // 目标应用不接受外部文件（常见于加密下载格式），直接启动该应用让用户在应用内播放。
        } catch (_: SecurityException) { }
        val launch = pm.getLaunchIntentForPackage(preferredPackage)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (launch != null && runCatching { context.startActivity(launch) }.isSuccess) {
            return JSONObject().put("status", "app_only").put("path", path).put("package", preferredPackage)
                .put("hint", "已打开该应用，但它不接受直接传入文件。请在应用的「本地/下载」中找到这首歌播放。")
        }
    }
    if (encrypted && !installed) {
        return JSONObject().put("error", "no_app").put("path", path).put("encrypted_audio", true)
            .put("hint", "该文件为音乐 App 加密下载格式，需要安装来源音乐 App 才能播放，系统播放器无法解码。")
    }
    return try {
        context.startActivity(view())
        JSONObject().put("status", "opened").put("path", path).put("mime", mime)
            .apply { if (preferredPackage.isNotEmpty()) put("preferred_app_missing", preferredPackage) }
    } catch (_: ActivityNotFoundException) {
        JSONObject().put("error", "no_app").put("path", path).put("mime", mime)
    }
}

// 确认时的目标快照。执行前再次比对，期间被替换或改写就停止。
internal data class FileSnapshot(val path: String, val directory: Boolean, val size: Long?, val identity: String,
                             val original: String?)

// 工具的操作根目录。模型只提供相对路径，根目录由宿主在主线程固定。
internal abstract class AgentRoot(val title: String) {
    abstract fun list(path: String, kind: FileKind = FileKind.ANY, sort: String = "name",
                      order: String = "asc", offset: Int = 0, limit: Int = 100): JSONObject
    abstract suspend fun search(path: String, query: String, kind: FileKind,
                                modifiedWithinDays: Int = 0, sort: String = "relevance",
                                offset: Int = 0, limit: Int = 50): JSONObject
    abstract fun read(path: String, startLine: Int = 1, maxLines: Int = 200): JSONObject
    abstract fun snapshot(path: String, text: Boolean): FileSnapshot
    abstract fun create(path: String, content: String): JSONObject
    abstract fun mkdir(path: String): JSONObject
    abstract fun move(path: String, to: String): JSONObject
    abstract fun overwrite(snapshot: FileSnapshot, content: String): JSONObject
    abstract fun edit(snapshot: FileSnapshot, oldText: String, newText: String): JSONObject
    abstract fun delete(snapshot: FileSnapshot): JSONObject
    abstract fun open(context: Context, path: String, preferredPackage: String = ""): JSONObject
    open suspend fun grep(path: String, pattern: String, useRegex: Boolean, caseSensitive: Boolean,
                          fileGlob: String, maxMatches: Int): JSONObject = throw FileError("unsupported")
    open fun readDocument(path: String, page: Int, maxChars: Int): JSONObject = throw FileError("unsupported")
    open fun mediaMetadata(path: String): JSONObject = throw FileError("unsupported")
    open suspend fun findDuplicates(path: String, kind: FileKind, minSizeBytes: Long, limit: Int): JSONObject =
        throw FileError("unsupported")
    open suspend fun storageBreakdown(path: String, topN: Int): JSONObject = throw FileError("unsupported")
    open fun backupForUndo(context: Context, scope: Scope, action: DeviceAction.Write, snapshot: FileSnapshot?): String? = null
    open fun batchOps(context: Context, scope: Scope, ops: List<DeviceAction.BatchOp>): Pair<JSONObject, String?> {
        val results = JSONArray()
        var succeeded = 0
        var failed = 0
        for (op in ops) {
            val res = runCatching {
                when (op.op) {
                    "make_folder" -> mkdir(op.path)
                    "move_file" -> move(op.path, op.to)
                    "create_text_file" -> create(op.path, op.content)
                    "delete_file" -> delete(snapshot(op.path, false))
                    else -> JSONObject().put("error", "invalid")
                }
            }.getOrElse { e -> JSONObject().put("error", if (e is FileError) e.code else "unavailable") }
            if (res.has("error")) failed++ else succeeded++
            res.put("op", op.op).put("path", op.path)
            if (op.to.isNotEmpty()) res.put("to", op.to)
            results.put(res)
        }
        val out = JSONObject()
            .put("status", if (failed == 0) "batch_done" else "batch_partial")
            .put("total", ops.size)
            .put("succeeded", succeeded)
            .put("failed", failed)
            .put("results", results)
        return out to null
    }

    suspend fun run(context: Context, action: DeviceAction.Files, snapshot: FileSnapshot?): JSONObject {
        val root = action is DeviceAction.ListFiles || action is DeviceAction.FindFiles ||
            action is DeviceAction.GrepFiles || action is DeviceAction.FindDuplicates ||
            action is DeviceAction.StorageBreakdown || action is DeviceAction.BatchFileOps
        if (!validPath(action.path, root)) throw FileError("invalid")
        return when (action) {
            is DeviceAction.ListFiles -> list(action.path, action.kind, action.sort, action.order, action.offset, action.limit)
            is DeviceAction.FindFiles -> search(action.path, action.query, action.kind, action.modifiedWithinDays,
                action.sort, action.offset, action.limit)
            is DeviceAction.GrepFiles -> grep(action.path, action.pattern, action.regex, action.caseSensitive,
                action.fileGlob, action.maxMatches)
            is DeviceAction.ReadFile -> read(action.path, action.startLine, action.maxLines)
            is DeviceAction.ReadDocument -> readDocument(action.path, action.page, action.maxChars)
            is DeviceAction.MediaMetadata -> mediaMetadata(action.path)
            is DeviceAction.FindDuplicates -> findDuplicates(action.path, action.kind, action.minSizeBytes, action.limit)
            is DeviceAction.StorageBreakdown -> storageBreakdown(action.path, action.topN)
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
            is DeviceAction.EditFile -> {
                val target = checkNotNull(snapshot)
                check(target.path == action.path)
                edit(target, action.oldText, action.newText)
            }
            is DeviceAction.Delete -> {
                val target = checkNotNull(snapshot)
                check(target.path == action.path)
                delete(target)
            }
            is DeviceAction.BatchFileOps -> batchOps(context, action.scope, action.operations).first
            is DeviceAction.OpenFile -> open(context, action.path, action.packageName)
        }
    }

    // 兼容旧测试签名。
    suspend fun run(action: DeviceAction.Files, snapshot: FileSnapshot?): JSONObject =
        run(android.content.ContextWrapper(null), action, snapshot)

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

    override fun list(path: String, kind: FileKind, sort: String, order: String, offset: Int, limit: Int): JSONObject {
        val folder = resolve(path)
        requireDirectory(folder)
        val allVisible = (folder.listFiles() ?: throw FileError("no_access")).filter(::visible)
        val filtered = allVisible.filter { kind.matches(it.name, directory(it)) }
        var folderCount = 0
        var fileCount = 0
        var totalSize = 0L
        for (f in filtered) {
            if (directory(f)) folderCount++
            else {
                fileCount++
                totalSize += f.length()
            }
        }
        val desc = order == "desc"
        val baseComparator = when (sort) {
            "modified" -> compareBy<File> { it.lastModified() }.thenBy { it.name.lowercase() }
            "size" -> compareBy<File> { if (directory(it)) -1L else it.length() }.thenBy { it.name.lowercase() }
            else -> compareBy<File> { it.name.lowercase() }
        }
        val sorted = filtered.sortedWith(
            compareBy<File> { !directory(it) }.then(if (desc) baseComparator.reversed() else baseComparator)
        )
        val clampedLimit = limit.coerceIn(1, 200)
        val page = if (offset >= sorted.size) emptyList() else sorted.subList(offset, minOf(offset + clampedLimit, sorted.size))
        val entries = JSONArray()
        page.forEach { entries.put(item(it, "name", it.name)) }
        val hasMore = offset + page.size < sorted.size
        val result = JSONObject()
            .put("path", path)
            .put("total", sorted.size)
            .put("files", fileCount)
            .put("folders", folderCount)
            .put("total_size", totalSize)
            .put("offset", offset)
            .put("limit", clampedLimit)
            .put("returned", page.size)
            .put("has_more", hasMore)
            .put("truncated", hasMore)
            .put("sort", sort)
            .put("order", order)
            .put("entries", entries)
        if (hasMore) result.put("next_offset", offset + page.size)
        return result
    }

    override suspend fun search(path: String, query: String, kind: FileKind,
                                modifiedWithinDays: Int, sort: String, offset: Int, limit: Int): JSONObject {
        val start = resolve(path)
        requireDirectory(start)
        val matcher = QueryMatcher.build(query, modifiedWithinDays)
        val queue = ArrayDeque<File>()
        queue.add(start)
        val hits = mutableListOf<ScoredHit>()
        var budget = if (shared) 50000 else 10000
        var folders = if (shared) 3999 else 511
        var scanned = 0
        var totalMatches = 0
        var truncated = false
        val maxRetained = 2000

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
                if (budget-- <= 0) {
                    truncated = true
                    return buildSearchResponse(hits, totalMatches, sort, offset, limit, true, scanned, "files")
                }
                scanned++
                if (!visible(child)) continue
                val isDirectory = directory(child)
                if (isDirectory) {
                    if (folders-- > 0) queue.add(child) else truncated = true
                }
                if (!kind.matches(child.name, isDirectory)) continue
                val rel = relative(child)
                val mod = child.lastModified()
                val score = matcher.score(child.name, rel, mod)
                if (score >= 0) {
                    totalMatches++
                    if (hits.size < maxRetained) {
                        hits.add(ScoredHit(rel, child.name, isDirectory, if (isDirectory) null else child.length(), mod, score))
                    } else {
                        truncated = true
                    }
                }
            }
        }
        return buildSearchResponse(hits, totalMatches, sort, offset, limit, truncated, scanned, "files")
    }

    override fun read(path: String, startLine: Int, maxLines: Int): JSONObject {
        val file = resolve(path)
        if (!regular(file)) throw FileError(if (directory(file)) "unsupported" else "not_found")
        val (data, truncated) = readLimited { file.inputStream() }
        val text = decodeText(data, truncated)
        return formatLinesPage(path, text, file.length(), truncated, startLine, maxLines)
    }

    override suspend fun grep(path: String, pattern: String, useRegex: Boolean, caseSensitive: Boolean,
                              fileGlob: String, maxMatches: Int): JSONObject {
        val start = resolve(path)
        requireDirectory(start)
        return DocumentTools.grepDirectory(
            start, path, ::relative, ::visible, ::directory, ::regular,
            pattern, useRegex, caseSensitive, fileGlob, maxMatches, shared
        )
    }

    override fun readDocument(path: String, page: Int, maxChars: Int): JSONObject {
        val file = resolve(path)
        if (!regular(file)) throw FileError(if (directory(file)) "unsupported" else "not_found")
        return DocumentTools.readDocument(file, path, page, maxChars)
    }

    override fun mediaMetadata(path: String): JSONObject {
        val file = resolve(path)
        if (!regular(file)) throw FileError(if (directory(file)) "unsupported" else "not_found")
        return DocumentTools.inspectMediaMetadata(file, path)
    }

    override suspend fun findDuplicates(path: String, kind: FileKind, minSizeBytes: Long, limit: Int): JSONObject {
        val start = resolve(path)
        requireDirectory(start)
        return DocumentTools.findDuplicates(
            start, path, ::relative, ::visible, ::directory, ::regular, kind, minSizeBytes, limit, shared
        )
    }

    override suspend fun storageBreakdown(path: String, topN: Int): JSONObject {
        val start = resolve(path)
        requireDirectory(start)
        return DocumentTools.storageBreakdown(
            start, path, ::relative, ::visible, ::directory, ::regular, topN, shared
        )
    }

    override fun backupForUndo(context: Context, scope: Scope, action: DeviceAction.Write, snapshot: FileSnapshot?): String? {
        return runCatching {
            val (key, dir) = UndoManager.newSessionDir(context)
            val entries = JSONArray()
            val entry = JSONObject().put("path", action.path)
            when (action) {
                is DeviceAction.CreateFile -> entry.put("op", "create_text_file")
                is DeviceAction.MakeFolder -> entry.put("op", "make_folder")
                is DeviceAction.Move -> entry.put("op", "move_file").put("to", action.to)
                is DeviceAction.EditFile -> {
                    val bak = UndoManager.saveTextBackup(dir, 0, checkNotNull(snapshot?.original))
                    entry.put("op", "edit_text_file").put("backup", bak)
                }
                is DeviceAction.Overwrite -> {
                    val bak = UndoManager.saveTextBackup(dir, 0, checkNotNull(snapshot?.original))
                    entry.put("op", "overwrite_text_file").put("backup", bak)
                }
                is DeviceAction.Delete -> {
                    val src = resolve(action.path)
                    if (src.isDirectory) return null
                    val bak = UndoManager.saveFileBackup(dir, 0, src) ?: return null
                    entry.put("op", "delete_file").put("backup", bak)
                }
                is DeviceAction.BatchFileOps -> return null
            }
            entries.put(entry)
            UndoManager.saveManifest(dir, scope.key, entries)
            key
        }.getOrNull()
    }

    override fun batchOps(context: Context, scope: Scope, ops: List<DeviceAction.BatchOp>): Pair<JSONObject, String?> {
        val (backupKey, backupDir) = UndoManager.newSessionDir(context)
        val undoEntries = JSONArray()
        val results = JSONArray()
        var succeeded = 0
        var failed = 0
        ops.forEachIndexed { idx, op ->
            val res = runCatching {
                when (op.op) {
                    "make_folder" -> {
                        val r = mkdir(op.path)
                        if (!r.has("error")) undoEntries.put(JSONObject().put("op", "make_folder").put("path", op.path))
                        r
                    }
                    "move_file" -> {
                        val r = move(op.path, op.to)
                        if (!r.has("error")) undoEntries.put(JSONObject().put("op", "move_file").put("path", op.path).put("to", op.to))
                        r
                    }
                    "create_text_file" -> {
                        val r = create(op.path, op.content)
                        if (!r.has("error")) undoEntries.put(JSONObject().put("op", "create_text_file").put("path", op.path))
                        r
                    }
                    "delete_file" -> {
                        val snap = snapshot(op.path, false)
                        val bak = if (!snap.directory) UndoManager.saveFileBackup(backupDir, idx, resolve(op.path)) else null
                        val r = delete(snap)
                        if (!r.has("error") && bak != null) {
                            undoEntries.put(JSONObject().put("op", "delete_file").put("path", op.path).put("backup", bak))
                        }
                        r
                    }
                    else -> JSONObject().put("error", "invalid")
                }
            }.getOrElse { e -> JSONObject().put("error", if (e is FileError) e.code else "unavailable") }
            if (res.has("error")) failed++ else succeeded++
            res.put("op", op.op).put("path", op.path)
            if (op.to.isNotEmpty()) res.put("to", op.to)
            results.put(res)
        }
        val finalKey = if (undoEntries.length() > 0) {
            UndoManager.saveManifest(backupDir, scope.key, undoEntries)
            backupKey
        } else {
            backupDir.deleteRecursively()
            null
        }
        val out = JSONObject()
            .put("status", if (failed == 0) "batch_done" else "batch_partial")
            .put("total", ops.size)
            .put("succeeded", succeeded)
            .put("failed", failed)
            .put("undo_available", finalKey != null)
            .put("results", results)
        return out to finalKey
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

    override fun edit(snapshot: FileSnapshot, oldText: String, newText: String): JSONObject {
        val updated = applyPatch(checkNotNull(snapshot.original), oldText, newText)
        val file = resolve(snapshot.path)
        if (!regular(file) || identity(file) != snapshot.identity) return outcome("changed", snapshot.path)
        val status = overwriteThrough(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE),
            snapshot.original.toByteArray(), updated.toByteArray()) { readLimited { file.inputStream() } }
        scan(file)
        return outcome(if (status == "overwritten") "edited" else status, snapshot.path)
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

    override fun open(context: Context, path: String, preferredPackage: String): JSONObject {
        val file = resolve(path)
        if (!regular(file)) throw FileError(if (directory(file)) "unsupported" else "not_found")
        val authority = "${context.packageName}.fileprovider"
        val shareable = if (shared) {
            file
        } else {
            // 私有工作区不直接暴露 noBackupFilesDir，复制只读副本到缓存预览目录再生成安全 URI。
            val previewDir = File(context.cacheDir, "preview/${UUID.randomUUID()}").apply { mkdirs() }
            val copy = File(previewDir, file.name)
            Files.copy(file.toPath(), copy.toPath(), StandardCopyOption.REPLACE_EXISTING)
            copy
        }
        val uri = try { FileProvider.getUriForFile(context, authority, shareable) }
            catch (_: Exception) { throw FileError("unsupported") }
        return launchViewer(context, uri, file.name, path, preferredPackage)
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

    override fun list(path: String, kind: FileKind, sort: String, order: String, offset: Int, limit: Int): JSONObject {
        val items = folderAt(path).children(resolver)
            .filter { validName(it.name) && validPath(join(path, it.name)) && kind.matches(it.name, it.directory) }
        var folderCount = 0
        var fileCount = 0
        var totalSize = 0L
        for (e in items) {
            if (e.directory) folderCount++
            else {
                fileCount++
                totalSize += e.size ?: 0L
            }
        }
        val desc = order == "desc"
        val baseComparator = when (sort) {
            "modified" -> compareBy<FolderEntry> { it.modified ?: 0L }.thenBy { it.name.lowercase() }
            "size" -> compareBy<FolderEntry> { it.size ?: -1L }.thenBy { it.name.lowercase() }
            else -> compareBy<FolderEntry> { it.name.lowercase() }
        }
        val sorted = items.sortedWith(
            compareBy<FolderEntry> { !it.directory }.then(if (desc) baseComparator.reversed() else baseComparator)
        )
        val clampedLimit = limit.coerceIn(1, 200)
        val page = if (offset >= sorted.size) emptyList() else sorted.subList(offset, minOf(offset + clampedLimit, sorted.size))
        val entries = JSONArray()
        page.forEach { entries.put(item(it, "name", it.name)) }
        val hasMore = offset + page.size < sorted.size
        val result = JSONObject()
            .put("path", path)
            .put("total", sorted.size)
            .put("files", fileCount)
            .put("folders", folderCount)
            .put("total_size", totalSize)
            .put("offset", offset)
            .put("limit", clampedLimit)
            .put("returned", page.size)
            .put("has_more", hasMore)
            .put("truncated", hasMore)
            .put("sort", sort)
            .put("order", order)
            .put("entries", entries)
        if (hasMore) result.put("next_offset", offset + page.size)
        return result
    }

    override suspend fun search(path: String, query: String, kind: FileKind,
                                modifiedWithinDays: Int, sort: String, offset: Int, limit: Int): JSONObject {
        val start = folderAt(path)
        val matcher = QueryMatcher.build(query, modifiedWithinDays)
        val queue = ArrayDeque<Pair<LocalFolder, String>>()
        queue.add(start to path)
        val seen = mutableSetOf(start.uri)
        val hits = mutableListOf<ScoredHit>()
        var budget = 10000
        var folders = 511
        var scanned = 0
        var totalMatches = 0
        var truncated = false
        val maxRetained = 2000

        while (queue.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val (folder, prefix) = queue.removeFirst()
            val items = try { folder.children(resolver, budget + 1) } catch (e: Exception) {
                if (folder == start) throw e
                truncated = true
                continue
            }
            for (entry in items) {
                if (budget-- <= 0) {
                    return buildSearchResponse(hits, totalMatches, sort, offset, limit, true, scanned, "files")
                }
                scanned++
                if (!validName(entry.name) || !seen.add(entry.uri)) continue
                val relative = join(prefix, entry.name)
                if (!validPath(relative)) { truncated = true; continue }
                if (entry.directory) {
                    if (folders-- > 0) queue.add(LocalFolder(entry.uri, entry.name, folder) to relative) else truncated = true
                }
                if (!kind.matches(entry.name, entry.directory)) continue
                val score = matcher.score(entry.name, relative, entry.modified)
                if (score >= 0) {
                    totalMatches++
                    if (hits.size < maxRetained) {
                        hits.add(ScoredHit(relative, entry.name, entry.directory, entry.size, entry.modified, score))
                    } else {
                        truncated = true
                    }
                }
            }
        }
        return buildSearchResponse(hits, totalMatches, sort, offset, limit, truncated, scanned, "files")
    }

    override fun read(path: String, startLine: Int, maxLines: Int): JSONObject {
        val target = locate(path).entry
        if (target.directory) throw FileError("unsupported")
        val (data, truncated) = readLimited { resolver.openInputStream(target.uri) }
        val text = decodeText(data, truncated)
        val size = target.size ?: if (truncated) null else data.size.toLong()
        return formatLinesPage(path, text, size, truncated, startLine, maxLines)
    }

    override fun readDocument(path: String, page: Int, maxChars: Int): JSONObject {
        val target = locate(path).entry
        if (target.directory) throw FileError("unsupported")
        return DocumentTools.readDocumentStream({ resolver.openInputStream(target.uri) }, target.name, path, page, maxChars)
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

    override fun edit(snapshot: FileSnapshot, oldText: String, newText: String): JSONObject {
        val updated = applyPatch(checkNotNull(snapshot.original), oldText, newText)
        val target = runCatching { locate(snapshot.path) }.getOrNull()
        if (target == null || target.entry.toString() != snapshot.identity) return outcome("changed", snapshot.path)
        val uri = target.entry.uri
        val status = overwriteThrough(resolver.openFileDescriptor(uri, "rw"), snapshot.original.toByteArray(),
            updated.toByteArray()) { readLimited { resolver.openInputStream(uri) } }
        return outcome(if (status == "overwritten") "edited" else status, snapshot.path)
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

    override fun open(context: Context, path: String, preferredPackage: String): JSONObject {
        val entry = locate(path).entry
        if (entry.directory) throw FileError("unsupported")
        return launchViewer(context, entry.uri, entry.name, path, preferredPackage)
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

    suspend fun search(context: Context, path: String, query: String, kind: FileKind,
                       modifiedWithinDays: Int = 0, sort: String = "relevance",
                       offset: Int = 0, limit: Int = 50): JSONObject {
        val types = when (kind) {
            FileKind.AUDIO -> listOf(MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO)
            FileKind.IMAGE -> listOf(MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE)
            FileKind.VIDEO -> listOf(MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO)
            FileKind.DOCUMENT -> return buildSearchResponse(mutableListOf(), 0, sort, offset, limit, false, 0, "media_index")
            else -> listOf(MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE, MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO,
                MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO)
        }
        val matcher = QueryMatcher.build(query, modifiedWithinDays)
        val relativeColumn = Build.VERSION.SDK_INT >= 29
        @Suppress("DEPRECATION")
        val location = if (Build.VERSION.SDK_INT >= 29) MediaStore.MediaColumns.RELATIVE_PATH else MediaStore.MediaColumns.DATA
        val base = StorageAccess.root().path.trimEnd('/') + "/"
        val selection = StringBuilder(MediaStore.Files.FileColumns.MEDIA_TYPE + " IN (" + types.joinToString(",") + ")")
        val args = mutableListOf<String>()
        if (modifiedWithinDays > 0) {
            val cutoffSec = (System.currentTimeMillis() - modifiedWithinDays.toLong() * 86_400_000L) / 1000L
            selection.append(" AND " + MediaStore.MediaColumns.DATE_MODIFIED + " >= ?")
            args += cutoffSec.toString()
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
        val hits = mutableListOf<ScoredHit>()
        val folders = linkedSetOf<String>()
        val depth = if (path.isEmpty()) 0 else path.count { it == '/' } + 1
        var scanned = 0
        var totalMatches = 0
        var truncated = false
        cursor.use {
            while (it.moveToNext()) {
                currentCoroutineContext().ensureActive()
                if (scanned >= 15000) { truncated = true; break }
                scanned++
                val name = it.getString(0) ?: continue
                val raw = it.getString(1) ?: continue
                val folder = if (relativeColumn) raw.trimEnd('/') else raw.removePrefix(base).substringBeforeLast('/', "")
                if (!relativeColumn && !raw.startsWith(base)) continue
                val file = join(folder, name)
                if (!validName(name) || !validPath(file) || blockedPath(file)) continue
                val modified = it.getLong(3) * 1000L
                if (kind == FileKind.FOLDER) {
                    val segments = folder.split('/')
                    for (i in depth until segments.size) {
                        val candidate = segments.subList(0, i + 1).joinToString("/")
                        if (segments[i].isNotEmpty() && matcher.score(segments[i], candidate, modified) >= 0) {
                            folders.add(candidate)
                        }
                    }
                    continue
                }
                val score = matcher.score(name, file, modified)
                if (score >= 0) {
                    totalMatches++
                    if (hits.size < 2000) {
                        hits.add(ScoredHit(file, name, false, it.getLong(2), modified, score))
                    } else {
                        truncated = true
                    }
                }
            }
        }
        if (kind == FileKind.FOLDER) {
            totalMatches = folders.size
            folders.take(2000).forEach { dir ->
                hits.add(ScoredHit(dir, nameOf(dir), true, null, null, matcher.score(nameOf(dir), dir, null).coerceAtLeast(1)))
            }
        }
        return buildSearchResponse(hits, totalMatches, sort, offset, limit, truncated, scanned, "media_index")
    }
}
