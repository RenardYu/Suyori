package dev.mobileagent

import android.Manifest.permission
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.MediaStore
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject

internal object PhotoCount {
    val permissions: Array<String>
        get() = when {
            Build.VERSION.SDK_INT >= 34 -> arrayOf(permission.READ_MEDIA_IMAGES, permission.READ_MEDIA_VISUAL_USER_SELECTED)
            Build.VERSION.SDK_INT >= 33 -> arrayOf(permission.READ_MEDIA_IMAGES)
            else -> arrayOf(permission.READ_EXTERNAL_STORAGE)
        }

    private fun Context.granted(name: String) = checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED
    fun available(context: Context) = permissions.any { context.granted(it) }

    fun limited(context: Context) = !context.granted(permissions.first())

    private val photo = Regex("图片|照片|相片|相册|图像|张图")
    private val count = Regex("多少|几张|数量|统计|数一数|数一下|总数")
    private val period = Regex("今天|昨天|这周|本周|上周|一周|1周|[0-9]+天|七天|三天|一个月|本月")
    private val followUp = Regex("(那|再查|换成|看看|改成)?(最近|过去|近|这)?(${period.pattern})(的|呢|有多少张|有几张|呢[？?])?[？?。！!]?")

    // 只拦截用户的统计请求，清单正文或模型输出不能触发系统权限。
    fun matches(input: String, previous: Record?): Boolean {
        val text = input.filterNot(Char::isWhitespace)
        if (text.startsWith("#") || text.contains("-[]") || Regex("不要|禁止|别读|无需|不允许").containsMatchIn(text)) return false
        if (previous?.photoCount == true && followUp.matches(text)) return true
        // 多个时间段或带分析要求的提问交给工作模型，不能用默认七天冒充结果。
        if (period.findAll(text).count() != 1) return false
        return photo.containsMatchIn(text) && count.containsMatchIn(text) &&
            !Regex("如何|怎么|教程|代码|清单|删|移到|移动|覆盖|清理|上传|发给|分析|比较|对比|筛选|查找|找出|搜|挑|预览|重复|模糊|截图|视频|微信|建议|占用|空间|分类|最多|最少").containsMatchIn(text)
    }

    fun dates(goal: String, today: LocalDate): List<LocalDate> {
        val days = goal.filterNot(Char::isWhitespace)
        val monday = today.minusDays(today.dayOfWeek.value - 1L)
        val end = when {
            "昨天" in days -> today.minusDays(1)
            "上周" in days -> monday.minusDays(1)
            else -> today
        }
        val start = when {
            "昨天" in days || "今天" in days -> end
            "上周" in days -> monday.minusWeeks(1)
            "这周" in days || "本周" in days -> monday
            "本月" in days -> today.withDayOfMonth(1)
            else -> {
                val n = Regex("([0-9]+)天").find(days)?.groupValues?.get(1)?.toIntOrNull()
                    ?: when {
                        "三天" in days -> 3
                        "一个月" in days -> 30
                        else -> 7
                    }
                require(n in 1..31)
                today.minusDays(n - 1L)
            }
        }
        return generateSequence(start) { it.plusDays(1) }.takeWhile { it <= end }.toList()
    }

    fun query(context: Context, goal: String): JSONObject {
        if (!available(context)) throw SecurityException()
        val limited = !context.granted(permissions.first())
        val zone = ZoneId.systemDefault()
        val now = Instant.now()
        val dates = dates(goal, now.atZone(zone).toLocalDate())
        val counts = dates.associateWith { 0 }.toMutableMap()
        val start = dates.first().atStartOfDay(zone).toEpochSecond()
        val end = minOf(dates.last().plusDays(1).atStartOfDay(zone).toEpochSecond(), now.epochSecond + 1)
        // 只读入库时间，不读取图片、路径或文件名。
        val added = MediaStore.Images.Media.DATE_ADDED
        val rows = context.contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(added), "$added >= ? AND $added < ?", arrayOf(start.toString(), end.toString()), null)
        checkNotNull(rows).use {
            while (it.moveToNext()) {
                val date = Instant.ofEpochSecond(it.getLong(0)).atZone(zone).toLocalDate()
                counts[date] = counts.getValue(date) + 1
            }
        }
        if (!available(context)) throw SecurityException()
        val days = JSONArray()
        counts.forEach { (date, n) -> days.put(JSONArray().put(date.toString()).put(n)) }
        return JSONObject().put("v", 1).put("op", "photo_count").put("goal", goal)
            .put("days", days).put("limited", limited || !context.granted(permissions.first()))
    }
}
