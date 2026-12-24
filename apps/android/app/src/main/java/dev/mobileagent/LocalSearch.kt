package dev.mobileagent

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

// 文件查找改为模型可读的工具回执，这里只保留相册的本机勾选结果。
internal sealed class SearchHits(val size: Int, val partial: Boolean) {
    class Photos(val items: List<PhotoItem>, val period: PhotoPeriod, val limited: Boolean, val more: Boolean) :
        SearchHits(items.size, limited || more)
    // AI 按 query_media ID 选出的照片。missing 为已不存在或无权访问的数量。
    class Picked(val items: List<PhotoItem>, val reason: String, val missing: Int, val zone: ZoneId) :
        SearchHits(items.size, missing > 0)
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

    // 按媒体库 ID 取回 AI 选中的照片，保持模型给出的顺序；不存在或无权访问的 ID 计入 missing。
    fun byIds(context: Context, ids: List<Long>, reason: String): SearchHits.Picked {
        if (!PhotoCount.available(context)) throw SecurityException()
        val fields = mutableListOf(MediaStore.Images.Media._ID, added, MediaStore.Images.Media.DATE_MODIFIED,
            MediaStore.Images.Media.SIZE)
        if (Build.VERSION.SDK_INT >= 30) fields.add(MediaStore.Images.Media.GENERATION_MODIFIED)
        val found = HashMap<Long, PhotoItem>()
        val args = ids.map(Long::toString).toTypedArray()
        context.contentResolver.query(collection, fields.toTypedArray(),
            "_id IN (" + ids.joinToString(",") { "?" } + ")", args, null)?.use {
            while (it.moveToNext()) {
                val id = it.getLong(0)
                found[id] = PhotoItem(ContentUris.withAppendedId(collection, id), it.getLong(1), it.getLong(2),
                    it.getLong(3), if (fields.size > 4) it.getLong(4) else 0)
            }
        }
        val items = ids.mapNotNull { found[it] }
        return SearchHits.Picked(items, reason, ids.size - items.size, ZoneId.systemDefault())
    }

    // 只把用户在卡片上确认过、且期间未被改动的照片交给系统回收站。
    fun trashPicked(context: Context, chosen: List<PhotoItem>): android.content.IntentSender? {
        if (Build.VERSION.SDK_INT < 30 || chosen.isEmpty()) return null
        val ids = chosen.map { ContentUris.parseId(it.uri) }
        val current = byIds(context, ids, "")
        if (current.items != chosen) return null
        return MediaStore.createTrashRequest(context.contentResolver, chosen.map { it.uri }, true).intentSender
    }

    fun verifyGone(context: Context, chosen: List<PhotoItem>): Boolean {
        if (!PhotoCount.available(context)) return false
        val ids = chosen.map { ContentUris.parseId(it.uri).toString() }.toTypedArray()
        val cursor = context.contentResolver.query(collection, arrayOf("_id"),
            "_id IN (" + ids.joinToString(",") { "?" } + ")", ids, null)
        return cursor?.use { !it.moveToFirst() } == true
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
