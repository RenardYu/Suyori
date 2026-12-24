package dev.mobileagent

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.os.ParcelFileDescriptor
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.Inflater
import java.util.zip.ZipInputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

internal object DocumentTools {
    private val textExtensions = setOf(
        "txt", "md", "markdown", "json", "csv", "tsv", "xml", "yaml", "yml", "toml", "ini", "cfg",
        "conf", "log", "html", "htm", "css", "js", "ts", "jsx", "tsx", "py", "rs", "kt", "kts",
        "java", "swift", "c", "cpp", "h", "hpp", "go", "rb", "php", "sh", "zsh", "bash", "sql",
        "gradle", "properties", "env", "rtf"
    )

    private fun globToRegex(glob: String): Regex? {
        val g = glob.trim()
        if (g.isEmpty()) return null
        val sb = StringBuilder("^")
        for (ch in g) {
            when (ch) {
                '*' -> sb.append(".*")
                '?' -> sb.append('.')
                '.', '+', '(', ')', '[', ']', '{', '}', '^', '$', '|', '\\' -> sb.append('\\').append(ch)
                else -> sb.append(ch)
            }
        }
        sb.append('$')
        return Regex(sb.toString(), RegexOption.IGNORE_CASE)
    }

    internal fun isLikelyTextFile(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext.isEmpty() || ext in textExtensions
    }

    suspend fun grepDirectory(
        start: File,
        rootPath: String,
        relOf: (File) -> String,
        visible: (File) -> Boolean,
        isDir: (File) -> Boolean,
        isRegular: (File) -> Boolean,
        pattern: String,
        useRegex: Boolean,
        caseSensitive: Boolean,
        fileGlob: String,
        maxMatches: Int,
        shared: Boolean
    ): JSONObject {
        val globRegex = globToRegex(fileGlob)
        val matcher: (String) -> Boolean = if (useRegex) {
            val opts = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
            val rx = try { Regex(pattern, opts) } catch (_: Exception) { throw FileError("invalid") }
            { line -> rx.containsMatchIn(line) }
        } else {
            { line -> line.contains(pattern, ignoreCase = !caseSensitive) }
        }

        val queue = ArrayDeque<File>()
        queue.add(start)
        val matches = JSONArray()
        var scannedFiles = 0
        var totalMatches = 0
        var budget = if (shared) 20000 else 6000
        var folders = if (shared) 2000 else 400
        var truncated = false
        val maxFileBytes = 2L * 1024L * 1024L

        while (queue.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val dir = queue.removeFirst()
            val items = dir.listFiles() ?: continue
            for (child in items) {
                if (budget-- <= 0) {
                    truncated = true
                    break
                }
                if (!visible(child)) continue
                if (isDir(child)) {
                    if (folders-- > 0) queue.add(child) else truncated = true
                    continue
                }
                if (!isRegular(child)) continue
                if (globRegex != null && !globRegex.matches(child.name)) continue
                if (globRegex == null && !isLikelyTextFile(child.name)) continue
                if (child.length() > maxFileBytes || child.length() == 0L) continue
                scannedFiles++
                try {
                    child.bufferedReader(Charsets.UTF_8).use { reader ->
                        var lineNum = 0
                        while (true) {
                            val line = reader.readLine() ?: break
                            lineNum++
                            if ('\u0000' in line) break
                            if (matcher(line)) {
                                totalMatches++
                                if (matches.length() < maxMatches) {
                                    val preview = if (line.length > 220) line.take(220) + "…" else line
                                    matches.put(
                                        JSONObject()
                                            .put("path", relOf(child))
                                            .put("line", lineNum)
                                            .put("preview", preview)
                                    )
                                } else {
                                    truncated = true
                                }
                            }
                            if (lineNum >= 20000) break
                        }
                    }
                } catch (_: Exception) {
                    // 跳过不可读或非 UTF-8 文件
                }
            }
            if (budget <= 0) break
        }
        return JSONObject()
            .put("path", rootPath)
            .put("pattern", pattern)
            .put("total_matches", totalMatches)
            .put("returned", matches.length())
            .put("scanned_files", scannedFiles)
            .put("truncated", truncated || matches.length() < totalMatches)
            .put("matches", matches)
    }

    fun readDocument(file: File, relPath: String, page: Int, maxChars: Int): JSONObject {
        val ext = file.name.substringAfterLast('.', "").lowercase()
        val limit = maxChars.coerceIn(200, 32000)
        return when (ext) {
            "pdf" -> readPdf(file, relPath, page, limit)
            "docx" -> readZipXml(file, relPath, "docx", page, limit) { it == "word/document.xml" }
            "xlsx" -> readXlsx(file, relPath, page, limit)
            "epub" -> readZipXml(file, relPath, "epub", page, limit) {
                val lower = it.lowercase()
                lower.endsWith(".xhtml") || lower.endsWith(".html") || lower.endsWith(".htm")
            }
            "odt" -> readZipXml(file, relPath, "odt", page, limit) { it == "content.xml" }
            "jpg", "jpeg", "png", "webp", "heic", "heif", "bmp", "gif" -> readImageInfo(file, relPath)
            else -> {
                val (data, trunc) = readLimited { file.inputStream() }
                val full = decodeText(data, trunc)
                paginateDocumentText(relPath, ext.ifEmpty { "text" }, full, page, limit, trunc)
            }
        }
    }

    fun readDocumentStream(open: () -> InputStream?, name: String, relPath: String, page: Int, maxChars: Int): JSONObject {
        val ext = name.substringAfterLast('.', "").lowercase()
        val limit = maxChars.coerceIn(200, 32000)
        return when (ext) {
            "docx" -> readZipXmlFromStream(checkNotNull(open()), relPath, "docx", page, limit) { it == "word/document.xml" }
            "xlsx" -> readXlsxFromStream(checkNotNull(open()), relPath, page, limit)
            "epub" -> readZipXmlFromStream(checkNotNull(open()), relPath, "epub", page, limit) {
                val lower = it.lowercase()
                lower.endsWith(".xhtml") || lower.endsWith(".html") || lower.endsWith(".htm")
            }
            "pdf" -> {
                val bytes = readCappedBytes(checkNotNull(open()), 8 * 1024 * 1024)
                val extracted = extractPdfTextHeuristic(bytes)
                paginateDocumentText(relPath, "pdf", extracted, page, limit, false)
            }
            else -> {
                val (data, trunc) = readLimited(open)
                val full = decodeText(data, trunc)
                paginateDocumentText(relPath, ext.ifEmpty { "text" }, full, page, limit, trunc)
            }
        }
    }

    private fun readCappedBytes(input: InputStream, cap: Int): ByteArray = input.use { stream ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16384)
        var total = 0
        while (total < cap) {
            val n = stream.read(buf, 0, minOf(buf.size, cap - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        out.toByteArray()
    }

    private fun readPdf(file: File, relPath: String, page: Int, maxChars: Int): JSONObject {
        val pageCount = runCatching {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { it.pageCount }
            }
        }.getOrNull()
        val bytes = readCappedBytes(file.inputStream(), 12 * 1024 * 1024)
        val extracted = extractPdfTextHeuristic(bytes)
        val res = paginateDocumentText(relPath, "pdf", extracted, page, maxChars, false)
        if (pageCount != null) res.put("pdf_pages", pageCount)
        if (extracted.isBlank()) {
            res.put("hint", "该 PDF 可能是扫描图片版或使用自定义字体编码，本机文本流提取为空；可尝试在对话中通过「＋」→「添加文件」用支持 PDF 的模型直接阅读。")
        }
        return res
    }

    // 轻量离线 PDF 文本流提取（支持未压缩与 FlateDecode 流中的 Tj / TJ 字符串操作符）。
    private fun extractPdfTextHeuristic(bytes: ByteArray): String {
        val latin = String(bytes, Charsets.ISO_8859_1)
        val sb = StringBuilder()
        var idx = 0
        var streamCount = 0
        while (idx < latin.length && sb.length < 200_000 && streamCount < 256) {
            val start = latin.indexOf("stream", idx)
            if (start < 0) break
            var bodyStart = start + 6
            if (bodyStart < latin.length && latin[bodyStart] == '\r') bodyStart++
            if (bodyStart < latin.length && latin[bodyStart] == '\n') bodyStart++
            val end = latin.indexOf("endstream", bodyStart)
            if (end < 0) break
            idx = end + 9
            streamCount++
            if (end <= bodyStart || end - bodyStart > 2 * 1024 * 1024) continue
            val rawSlice = bytes.copyOfRange(bodyStart, end)
            val decoded = tryInflate(rawSlice) ?: rawSlice
            val content = String(decoded, Charsets.ISO_8859_1)
            if ("Tj" !in content && "TJ" !in content) continue
            extractPdfOperators(content, sb)
        }
        return sb.toString().replace(Regex("\\s{3,}"), "\n").trim()
    }

    private fun tryInflate(input: ByteArray): ByteArray? {
        if (input.size < 2) return null
        val inflater = Inflater()
        return try {
            inflater.setInput(input)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (!inflater.finished() && total < 2 * 1024 * 1024) {
                val n = inflater.inflate(buf)
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else {
                    out.write(buf, 0, n)
                    total += n
                }
            }
            if (total > 0) out.toByteArray() else null
        } catch (_: Exception) {
            null
        } finally {
            inflater.end()
        }
    }

    private fun extractPdfOperators(content: String, out: StringBuilder) {
        var i = 0
        while (i < content.length && out.length < 200_000) {
            if (content[i] == '(') {
                val text = StringBuilder()
                i++
                var depth = 1
                while (i < content.length && depth > 0) {
                    val c = content[i++]
                    when (c) {
                        '\\' -> if (i < content.length) {
                            val next = content[i++]
                            when (next) {
                                'n' -> text.append('\n')
                                'r' -> text.append('\r')
                                't' -> text.append('\t')
                                '(', ')', '\\' -> text.append(next)
                                else -> text.append(next)
                            }
                        }
                        '(' -> { depth++; text.append(c) }
                        ')' -> { depth--; if (depth > 0) text.append(c) }
                        else -> if (c.code in 32..126 || c == '\n' || c == '\t') text.append(c)
                    }
                }
                val cleaned = text.toString().trim()
                if (cleaned.isNotEmpty()) {
                    out.append(cleaned).append(' ')
                }
            } else {
                i++
            }
        }
        if (out.isNotEmpty() && !out.endsWith("\n")) out.append('\n')
    }

    private fun readZipXml(
        file: File, relPath: String, format: String, page: Int, maxChars: Int,
        entryFilter: (String) -> Boolean
    ): JSONObject = readZipXmlFromStream(file.inputStream(), relPath, format, page, maxChars, entryFilter)

    private fun readZipXmlFromStream(
        stream: InputStream, relPath: String, format: String, page: Int, maxChars: Int,
        entryFilter: (String) -> Boolean
    ): JSONObject {
        val sb = StringBuilder()
        ZipInputStream(stream).use { zis ->
            var entry = zis.nextEntry
            while (entry != null && sb.length < 240_000) {
                if (!entry.isDirectory && entryFilter(entry.name)) {
                    val xml = String(readCappedBytesNoClose(zis, 1024 * 1024), Charsets.UTF_8)
                    val plain = stripXml(xml)
                    if (plain.isNotEmpty()) {
                        if (sb.isNotEmpty()) sb.append("\n\n")
                        sb.append(plain)
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return paginateDocumentText(relPath, format, sb.toString(), page, maxChars, false)
    }

    private fun readXlsx(file: File, relPath: String, page: Int, maxChars: Int): JSONObject =
        readXlsxFromStream(file.inputStream(), relPath, page, maxChars)

    private fun readXlsxFromStream(stream: InputStream, relPath: String, page: Int, maxChars: Int): JSONObject {
        val sharedStrings = mutableListOf<String>()
        val sheets = mutableListOf<Pair<String, String>>()
        ZipInputStream(stream).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val name = entry.name
                if (!entry.isDirectory) {
                    if (name == "xl/sharedStrings.xml") {
                        val xml = String(readCappedBytesNoClose(zis, 2 * 1024 * 1024), Charsets.UTF_8)
                        Regex("<si[^>]*>(.*?)</si>", RegexOption.DOT_MATCHES_ALL).findAll(xml).forEach { m ->
                            sharedStrings.add(stripXml(m.groupValues[1]))
                        }
                    } else if (name.startsWith("xl/worksheets/sheet") && name.endsWith(".xml") && sheets.size < 10) {
                        val xml = String(readCappedBytesNoClose(zis, 2 * 1024 * 1024), Charsets.UTF_8)
                        sheets.add(name.substringAfterLast('/') to xml)
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        val sb = StringBuilder()
        val rowRx = Regex("<row[^>]*>(.*?)</row>", RegexOption.DOT_MATCHES_ALL)
        val cellRx = Regex("<c([^>]*)>(.*?)</c>", RegexOption.DOT_MATCHES_ALL)
        val valRx = Regex("<v>(.*?)</v>", RegexOption.DOT_MATCHES_ALL)
        for ((sheetName, xml) in sheets.sortedBy { it.first }) {
            sb.append("### ").append(sheetName).append('\n')
            var rowCount = 0
            for (rowMatch in rowRx.findAll(xml)) {
                if (rowCount++ >= 400 || sb.length >= 200_000) break
                val cells = mutableListOf<String>()
                for (cMatch in cellRx.findAll(rowMatch.groupValues[1])) {
                    val attrs = cMatch.groupValues[1]
                    val inner = cMatch.groupValues[2]
                    val rawVal = valRx.find(inner)?.groupValues?.get(1)?.trim()
                    val text = if (rawVal != null && attrs.contains("t=\"s\"")) {
                        rawVal.toIntOrNull()?.let { sharedStrings.getOrNull(it) } ?: rawVal
                    } else rawVal ?: stripXml(inner)
                    cells.add(text.replace('\n', ' '))
                }
                if (cells.any { it.isNotEmpty() }) {
                    sb.append(cells.joinToString("\t")).append('\n')
                }
            }
            sb.append('\n')
        }
        return paginateDocumentText(relPath, "xlsx", sb.toString().trim(), page, maxChars, false)
    }

    private fun readCappedBytesNoClose(stream: InputStream, cap: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16384)
        var total = 0
        while (total < cap) {
            val n = stream.read(buf, 0, minOf(buf.size, cap - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    private fun stripXml(xml: String): String = xml
        .replace(Regex("</(p|div|tr|li|h[1-6]|br|w:p|text:p)[^>]*>", RegexOption.IGNORE_CASE), "\n")
        .replace(Regex("<[^>]+>"), " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace(Regex("[ \\t]+"), " ")
        .replace(Regex("\\n{3,}"), "\n\n")
        .trim()

    private fun readImageInfo(file: File, relPath: String): JSONObject {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, opts)
        return JSONObject()
            .put("path", relPath)
            .put("format", "image")
            .put("width", opts.outWidth)
            .put("height", opts.outHeight)
            .put("size", file.length())
            .put("text", "")
            .put("hint", "Android 离线端侧未内置视觉 OCR 引擎；如需识别图片中的文字或内容，可点「＋」→「添加文件」附带图片交由视觉模型直接查看。")
    }

    private fun paginateDocumentText(
        relPath: String, format: String, full: String, page: Int, maxChars: Int, rawTruncated: Boolean
    ): JSONObject {
        val totalChars = full.length
        val totalPages = if (totalChars == 0) 1 else (totalChars + maxChars - 1) / maxChars
        val start = ((page - 1) * maxChars).coerceAtLeast(0)
        val slice = if (start >= totalChars) "" else full.substring(start, minOf(start + maxChars, totalChars))
        val hasMore = start + slice.length < totalChars || rawTruncated
        return JSONObject()
            .put("path", relPath)
            .put("format", format)
            .put("page", page)
            .put("total_pages", totalPages)
            .put("total_chars", totalChars)
            .put("has_more", hasMore)
            .put("truncated", hasMore)
            .put("text", slice)
    }

    fun inspectMediaMetadata(file: File, relPath: String): JSONObject {
        val out = JSONObject()
            .put("path", relPath)
            .put("name", file.name)
            .put("size", file.length())
            .put("modified", file.lastModified())
        val ext = file.name.substringAfterLast('.', "").lowercase()
        out.put("extension", ext)
        when {
            FileKind.IMAGE.matches(file.name, false) -> {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.path, opts)
                out.put("kind", "image")
                    .put("width", opts.outWidth)
                    .put("height", opts.outHeight)
                    .put("mime", opts.outMimeType ?: "image/*")
            }
            FileKind.AUDIO.matches(file.name, false) || FileKind.VIDEO.matches(file.name, false) -> {
                out.put("kind", if (FileKind.AUDIO.matches(file.name, false)) "audio" else "video")
                if (isEncryptedAudioName(file.name)) {
                    out.put("encrypted_audio", true)
                } else {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(file.path)
                        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                            ?.let { out.put("duration_ms", it) }
                        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                            ?.takeIf { it.isNotBlank() }?.let { out.put("title", it) }
                        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                            ?.takeIf { it.isNotBlank() }?.let { out.put("artist", it) }
                        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                            ?.takeIf { it.isNotBlank() }?.let { out.put("album", it) }
                        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()
                            ?.let { out.put("bitrate", it) }
                        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
                            ?.let { out.put("width", it) }
                        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
                            ?.let { out.put("height", it) }
                    } catch (_: Exception) {
                        out.put("metadata_partial", true)
                    } finally {
                        runCatching { retriever.release() }
                    }
                }
            }
            ext == "pdf" -> {
                out.put("kind", "pdf")
                runCatching {
                    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                        PdfRenderer(pfd).use { out.put("pages", it.pageCount) }
                    }
                }
            }
            else -> out.put("kind", "file")
        }
        return out
    }

    // 快速分段哈希：文件 <= 192 KiB 全量哈希，大文件采样头/中/尾各 64 KiB + 精确大小。
    private fun quickHash(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val len = file.length()
        md.update(len.toString().toByteArray())
        val chunk = 65536
        RandomAccessFile(file, "r").use { raf ->
            val buf = ByteArray(chunk)
            if (len <= chunk * 3L) {
                while (true) {
                    val n = raf.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            } else {
                val offsets = longArrayOf(0L, (len / 2L) - (chunk / 2L), len - chunk)
                for (off in offsets) {
                    raf.seek(off)
                    val n = raf.read(buf)
                    if (n > 0) md.update(buf, 0, n)
                }
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }.take(24)
    }

    suspend fun findDuplicates(
        start: File,
        rootPath: String,
        relOf: (File) -> String,
        visible: (File) -> Boolean,
        isDir: (File) -> Boolean,
        isRegular: (File) -> Boolean,
        kind: FileKind,
        minSizeBytes: Long,
        limit: Int,
        shared: Boolean
    ): JSONObject {
        val bySize = HashMap<Long, MutableList<File>>()
        val queue = ArrayDeque<File>()
        queue.add(start)
        var budget = if (shared) 50000 else 10000
        var folders = if (shared) 4000 else 512
        var scanned = 0
        var truncated = false

        while (queue.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val dir = queue.removeFirst()
            val items = dir.listFiles() ?: continue
            for (child in items) {
                if (budget-- <= 0) { truncated = true; break }
                if (!visible(child)) continue
                if (isDir(child)) {
                    if (folders-- > 0) queue.add(child) else truncated = true
                    continue
                }
                if (!isRegular(child)) continue
                scanned++
                if (!kind.matches(child.name, false)) continue
                val size = child.length()
                if (size < minSizeBytes) continue
                bySize.getOrPut(size) { mutableListOf() }.add(child)
            }
            if (budget <= 0) break
        }

        data class DupGroup(val size: Long, val hash: String, val paths: List<String>)
        val groups = mutableListOf<DupGroup>()
        for ((size, candidates) in bySize) {
            if (candidates.size < 2) continue
            currentCoroutineContext().ensureActive()
            val byHash = HashMap<String, MutableList<String>>()
            for (f in candidates) {
                val h = runCatching { quickHash(f) }.getOrNull() ?: continue
                byHash.getOrPut(h) { mutableListOf() }.add(relOf(f))
            }
            for ((h, paths) in byHash) {
                if (paths.size >= 2) {
                    paths.sort()
                    groups.add(DupGroup(size, h, paths))
                }
            }
        }
        groups.sortByDescending { it.size * (it.paths.size - 1) }
        val reclaimableTotal = groups.sumOf { it.size * (it.paths.size - 1) }
        val arr = JSONArray()
        groups.take(limit).forEach { g ->
            val paths = JSONArray()
            g.paths.forEach { paths.put(it) }
            arr.put(
                JSONObject()
                    .put("size", g.size)
                    .put("count", g.paths.size)
                    .put("reclaimable_bytes", g.size * (g.paths.size - 1))
                    .put("hash", g.hash)
                    .put("paths", paths)
            )
        }
        return JSONObject()
            .put("path", rootPath)
            .put("scanned", scanned)
            .put("total_groups", groups.size)
            .put("reclaimable_bytes", reclaimableTotal)
            .put("truncated", truncated || groups.size > limit)
            .put("groups", arr)
    }

    suspend fun storageBreakdown(
        start: File,
        rootPath: String,
        relOf: (File) -> String,
        visible: (File) -> Boolean,
        isDir: (File) -> Boolean,
        isRegular: (File) -> Boolean,
        topN: Int,
        shared: Boolean
    ): JSONObject {
        val queue = ArrayDeque<Pair<File, String>>()
        queue.add(start to "")
        var budget = if (shared) 50000 else 10000
        var folders = if (shared) 4000 else 512
        var totalFiles = 0
        var totalBytes = 0L
        var truncated = false
        val categoryBytes = mutableMapOf("audio" to 0L, "image" to 0L, "video" to 0L, "document" to 0L, "other" to 0L)
        val categoryCounts = mutableMapOf("audio" to 0, "image" to 0, "video" to 0, "document" to 0, "other" to 0)
        val topFolderBytes = HashMap<String, Long>()
        val topFolderCounts = HashMap<String, Int>()
        val largestFiles = mutableListOf<Pair<String, Long>>()

        while (queue.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val (dir, topBucket) = queue.removeFirst()
            val items = dir.listFiles() ?: continue
            for (child in items) {
                if (budget-- <= 0) { truncated = true; break }
                if (!visible(child)) continue
                val bucket = topBucket.ifEmpty { child.name }
                if (isDir(child)) {
                    if (folders-- > 0) queue.add(child to bucket) else truncated = true
                    continue
                }
                if (!isRegular(child)) continue
                val size = child.length()
                totalFiles++
                totalBytes += size
                val cat = when {
                    FileKind.AUDIO.matches(child.name, false) -> "audio"
                    FileKind.IMAGE.matches(child.name, false) -> "image"
                    FileKind.VIDEO.matches(child.name, false) -> "video"
                    FileKind.DOCUMENT.matches(child.name, false) -> "document"
                    else -> "other"
                }
                categoryBytes[cat] = (categoryBytes[cat] ?: 0L) + size
                categoryCounts[cat] = (categoryCounts[cat] ?: 0) + 1
                topFolderBytes[bucket] = (topFolderBytes[bucket] ?: 0L) + size
                topFolderCounts[bucket] = (topFolderCounts[bucket] ?: 0) + 1
                if (largestFiles.size < topN * 4) {
                    largestFiles.add(relOf(child) to size)
                } else {
                    val minIdx = largestFiles.indices.minByOrNull { largestFiles[it].second } ?: 0
                    if (size > largestFiles[minIdx].second) largestFiles[minIdx] = relOf(child) to size
                }
            }
            if (budget <= 0) break
        }

        val categories = JSONObject()
        for (cat in listOf("audio", "image", "video", "document", "other")) {
            categories.put(cat, JSONObject().put("files", categoryCounts[cat] ?: 0).put("bytes", categoryBytes[cat] ?: 0L))
        }
        val topFolders = JSONArray()
        topFolderBytes.entries.sortedByDescending { it.value }.take(topN).forEach { (name, bytes) ->
            topFolders.put(JSONObject().put("name", name).put("bytes", bytes).put("files", topFolderCounts[name] ?: 0))
        }
        val topFiles = JSONArray()
        largestFiles.sortedByDescending { it.second }.take(topN).forEach { (path, bytes) ->
            topFiles.put(JSONObject().put("path", path).put("bytes", bytes))
        }
        return JSONObject()
            .put("path", rootPath)
            .put("total_files", totalFiles)
            .put("total_bytes", totalBytes)
            .put("truncated", truncated)
            .put("categories", categories)
            .put("top_folders", topFolders)
            .put("top_files", topFiles)
    }
}
