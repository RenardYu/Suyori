package dev.mobileagent

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract.Document
import android.provider.MediaStore
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal sealed class SearchHits(val size: Int, val partial: Boolean) {
    class Files(val items: List<FileReview>, val root: LocalFolder, partial: Boolean) : SearchHits(items.size, partial)
    class Photos(val items: List<PhotoItem>, val period: PhotoPeriod, val limited: Boolean, val more: Boolean) :
        SearchHits(items.size, limited || more)
}

internal val FileReview.canDelete get() = entry.flags and Document.FLAG_SUPPORTS_DELETE != 0
internal val LocalFolder.location: String get() = parent?.let { it.location + " / " + title } ?: title

// 只遍历用户选定的树，限制提供方访问次数，避免循环目录或超大云盘阻塞对话。
internal suspend fun LocalFolder.findFiles(resolver: ContentResolver, query: String): SearchHits.Files {
    val queue = ArrayDeque<LocalFolder>()
    queue.add(this)
    val seen = mutableSetOf(uri)
    val matches = mutableListOf<FileReview>()
    var budget = 5000
    var seenFolders = 1
    var partial = false
    val invalid = Regex("""[/\\:\p{Cc}\u202a-\u202e\u2066-\u2069]""")
    while (queue.isNotEmpty()) {
        currentCoroutineContext().ensureActive()
        val folder = queue.removeFirst()
        val children = try { folder.children(resolver, budget + 1) }
        catch (e: Exception) {
            if (folder == this) throw e
            partial = true
            continue
        }
        for (entry in children) {
            if (budget-- == 0) return SearchHits.Files(matches, this, true)
            if (entry.name.isBlank() || entry.name != entry.name.trim() || entry.name.toByteArray().size > 255 ||
                invalid.containsMatchIn(entry.name) || !seen.add(entry.uri)) continue
            if (entry.directory) {
                if (seenFolders++ < 128) queue.add(LocalFolder(entry.uri, entry.name, folder)) else partial = true
            } else if (entry.name.contains(query, ignoreCase = true)) {
                if (matches.size == 100) return SearchHits.Files(matches, this, true)
                matches.add(FileReview(folder, entry, null))
            }
        }
    }
    return SearchHits.Files(matches, this, partial)
}

internal data class PhotoPeriod(val start: LocalDate, val end: LocalDate, val zone: ZoneId) {
    val label get() = if (start == end) start.toString() else "$start 至 $end"
    companion object {
        fun of(action: DeviceAction.FindPhotos, zone: ZoneId = ZoneId.systemDefault(),
               today: LocalDate = LocalDate.now(zone)): PhotoPeriod {
            val end = today.minusDays(action.offset.toLong())
            return PhotoPeriod(end.minusDays(action.days - 1L), end, zone)
        }
    }
}

internal data class PhotoItem(val uri: Uri, val added: Long, val modified: Long, val size: Long, val generation: Long)

internal object PhotoLibrary {
    private val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    private const val added = MediaStore.Images.Media.DATE_ADDED

    fun find(context: Context, period: PhotoPeriod): SearchHits.Photos {
        if (!PhotoCount.available(context)) throw SecurityException()
        val limited = PhotoCount.limited(context)
        val start = period.start.atStartOfDay(period.zone).toEpochSecond()
        val end = minOf(period.end.plusDays(1).atStartOfDay(period.zone).toEpochSecond(), Instant.now().epochSecond + 1)
        val fields = mutableListOf(MediaStore.Images.Media._ID, added, MediaStore.Images.Media.DATE_MODIFIED,
            MediaStore.Images.Media.SIZE)
        if (Build.VERSION.SDK_INT >= 30) fields.add(MediaStore.Images.Media.GENERATION_MODIFIED)
        val items = mutableListOf<PhotoItem>()
        val cursor = context.contentResolver.query(collection, fields.toTypedArray(),
            "$added >= ? AND $added < ?", arrayOf(start.toString(), end.toString()), "$added DESC, _id DESC")
        checkNotNull(cursor).use {
            while (items.size < 101 && it.moveToNext()) {
                items.add(PhotoItem(ContentUris.withAppendedId(collection, it.getLong(0)), it.getLong(1),
                    it.getLong(2), it.getLong(3), if (fields.size > 4) it.getLong(4) else 0))
            }
        }
        if (!PhotoCount.available(context)) throw SecurityException()
        return SearchHits.Photos(items.take(100), period, limited || PhotoCount.limited(context), items.size > 100)
    }

    // 只将刚才勾选并复核过的单项 URI 交给系统，禁止用日期条件直接执行删除。
    fun trash(context: Context, hits: SearchHits.Photos, chosen: List<PhotoItem>): android.content.IntentSender? {
        if (Build.VERSION.SDK_INT < 30 || chosen.isEmpty() || !hits.items.containsAll(chosen)) return null
        val current = find(context, hits.period)
        if (!current.items.containsAll(chosen) || current.limited != hits.limited) return null
        return MediaStore.createTrashRequest(context.contentResolver, chosen.map { it.uri }, true).intentSender
    }

    fun verify(context: Context, hits: SearchHits.Photos, chosen: List<PhotoItem>): Boolean {
        if (!PhotoCount.available(context) || hits.limited != PhotoCount.limited(context)) return false
        // 系统已返回成功，还需确认原记录不再出现在正常媒体列表中。
        val ids = chosen.map { ContentUris.parseId(it.uri).toString() }.toTypedArray()
        val cursor = context.contentResolver.query(collection, arrayOf("_id"),
            "_id IN (" + ids.joinToString(",") { "?" } + ")", ids, null)
        return cursor?.use { !it.moveToFirst() } == true && PhotoCount.available(context)
    }
}
