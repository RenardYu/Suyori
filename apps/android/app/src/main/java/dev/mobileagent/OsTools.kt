package dev.mobileagent

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.MediaStore
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.KeyEvent
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.TimeZone
import org.json.JSONArray
import org.json.JSONObject

// 可选开启的系统通知摘要监听器：仅本地内存环形缓存最近 200 条非敏感通知，自动屏蔽验证码与金融类消息。
class SuyoriNotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName.orEmpty()
        if (pkg == packageName) return
        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence("android.title")?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence("android.text")?.toString()?.trim().orEmpty()
        if (title.isEmpty() && text.isEmpty()) return
        NotificationBuffer.push(pkg, title, text, sbn.postTime)
    }
}

internal object NotificationBuffer {
    data class Entry(val pkg: String, val title: String, val text: String, val time: Long)

    private val lock = Any()
    private val items = ArrayDeque<Entry>()
    private val sensitivePackages = listOf("alipay", "bank", "unionpay", "wallet", "auth", "otp")
    private val otpRegex = Regex("""(验证码|校验码|动态码|verification code|otp|登录码)""", RegexOption.IGNORE_CASE)

    fun push(pkg: String, title: String, text: String, time: Long) {
        val lowerPkg = pkg.lowercase()
        val isSensitive = sensitivePackages.any { it in lowerPkg } ||
            otpRegex.containsMatchIn(title) || otpRegex.containsMatchIn(text)
        val safeText = if (isSensitive) "[已自动脱敏：涉及验证码或金融敏感通知]" else text.take(240)
        synchronized(lock) {
            items.addFirst(Entry(pkg, title.take(120), safeText, time))
            while (items.size > 200) items.removeLast()
        }
    }

    fun query(query: String, limit: Int): JSONObject {
        val q = query.trim().lowercase()
        val arr = JSONArray()
        val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        synchronized(lock) {
            for (e in items) {
                if (q.isNotEmpty() && !e.title.lowercase().contains(q) && !e.text.lowercase().contains(q) && !e.pkg.lowercase().contains(q)) {
                    continue
                }
                val ts = Instant.ofEpochMilli(e.time).atZone(ZoneId.systemDefault()).format(fmt)
                arr.put(
                    JSONObject()
                        .put("package", e.pkg)
                        .put("title", e.title)
                        .put("text", e.text)
                        .put("time", ts)
                )
                if (arr.length() >= limit) break
            }
        }
        return JSONObject().put("count", arr.length()).put("notifications", arr)
    }

    fun isListenerEnabled(context: Context): Boolean {
        val flat = android.provider.Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
        return flat.contains(context.packageName)
    }
}

internal object OsTools {
    private val dateTimeFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    private fun hasPerm(context: Context, perm: String) =
        context.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED

    fun clipboardRead(context: Context): JSONObject {
        val cm = context.getSystemService(ClipboardManager::class.java) ?: return JSONObject().put("error", "unavailable")
        val clip = cm.primaryClip
        val text = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(context)?.toString().orEmpty() else ""
        return JSONObject().put("text", text.take(16384)).put("empty", text.isEmpty())
    }

    fun clipboardWrite(context: Context, text: String): JSONObject {
        val cm = context.getSystemService(ClipboardManager::class.java) ?: return JSONObject().put("error", "unavailable")
        cm.setPrimaryClip(ClipData.newPlainText("Suyori", text))
        return JSONObject().put("status", "copied").put("length", text.length)
    }

    fun shareContent(context: Context, title: String, text: String): JSONObject {
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, title)
            .putExtra(Intent.EXTRA_TEXT, text)
        val chooser = Intent.createChooser(send, title.ifEmpty { "分享内容" }).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(chooser)
        return JSONObject().put("status", "share_opened")
    }

    fun calendarQuery(context: Context, days: Int, offsetDays: Int): JSONObject {
        if (!hasPerm(context, Manifest.permission.READ_CALENDAR)) {
            return JSONObject().put("error", "no_access").put("permission", "READ_CALENDAR")
        }
        val zone = ZoneId.systemDefault()
        val startMs = LocalDate.now().plusDays(offsetDays.toLong()).atStartOfDay(zone).toInstant().toEpochMilli()
        val endMs = LocalDate.now().plusDays(offsetDays.toLong() + days.toLong()).atStartOfDay(zone).toInstant().toEpochMilli()
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .appendPath(startMs.toString()).appendPath(endMs.toString()).build()
        val proj = arrayOf(
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.EVENT_LOCATION
        )
        val events = JSONArray()
        context.contentResolver.query(uri, proj, null, null, "${CalendarContract.Instances.BEGIN} ASC")?.use { c ->
            while (c.moveToNext() && events.length() < 60) {
                val title = c.getString(0).orEmpty()
                val begin = Instant.ofEpochMilli(c.getLong(1)).atZone(zone).format(dateTimeFmt)
                val end = Instant.ofEpochMilli(c.getLong(2)).atZone(zone).format(dateTimeFmt)
                val loc = c.getString(3).orEmpty()
                events.put(JSONObject().put("title", title).put("start", begin).put("end", end).put("location", loc))
            }
        }
        return JSONObject().put("count", events.length()).put("events", events)
    }

    private fun parseIsoToMillis(iso: String): Long? {
        val zone = ZoneId.systemDefault()
        val clean = iso.trim().replace(' ', 'T')
        return runCatching { Instant.parse(clean).toEpochMilli() }.getOrNull()
            ?: runCatching { LocalDateTime.parse(clean).atZone(zone).toInstant().toEpochMilli() }.getOrNull()
            ?: runCatching { LocalDate.parse(clean.take(10)).atStartOfDay(zone).toInstant().toEpochMilli() }.getOrNull()
    }

    fun calendarCreate(context: Context, title: String, startIso: String, endIso: String, location: String, notes: String): JSONObject {
        val startMs = parseIsoToMillis(startIso) ?: return JSONObject().put("error", "invalid_start_time")
        val endMs = parseIsoToMillis(endIso) ?: (startMs + 3600_000L)
        if (hasPerm(context, Manifest.permission.WRITE_CALENDAR)) {
            val calId = findPrimaryCalendarId(context)
            if (calId != null) {
                val values = ContentValues().apply {
                    put(CalendarContract.Events.CALENDAR_ID, calId)
                    put(CalendarContract.Events.TITLE, title)
                    put(CalendarContract.Events.DTSTART, startMs)
                    put(CalendarContract.Events.DTEND, endMs)
                    put(CalendarContract.Events.EVENT_LOCATION, location)
                    put(CalendarContract.Events.DESCRIPTION, notes)
                    put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
                }
                val inserted = runCatching { context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values) }.getOrNull()
                if (inserted != null) {
                    return JSONObject().put("status", "created").put("title", title)
                }
            }
        }
        // 无写日历权限时降级为拉起系统日历编辑页，让用户确认保存。
        val intent = Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI)
            .putExtra(CalendarContract.Events.TITLE, title)
            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, startMs)
            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, endMs)
            .putExtra(CalendarContract.Events.EVENT_LOCATION, location)
            .putExtra(CalendarContract.Events.DESCRIPTION, notes)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        return JSONObject().put("status", "calendar_composer_opened").put("title", title)
    }

    private fun findPrimaryCalendarId(context: Context): Long? {
        val proj = arrayOf(CalendarContract.Calendars._ID)
        context.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI, proj,
            "${CalendarContract.Calendars.VISIBLE}=1", null, null
        )?.use { c -> if (c.moveToFirst()) return c.getLong(0) }
        return null
    }

    fun setAlarmTimer(context: Context, kind: String, title: String, seconds: Int, hour: Int, minute: Int): JSONObject {
        val intent = when (kind) {
            "alarm" -> Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, hour)
                .putExtra(AlarmClock.EXTRA_MINUTES, minute)
                .putExtra(AlarmClock.EXTRA_MESSAGE, title)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            "timer" -> Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                .putExtra(AlarmClock.EXTRA_MESSAGE, title)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            else -> Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI)
                .putExtra(CalendarContract.Events.TITLE, title.ifEmpty { "提醒" })
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(intent)
            JSONObject().put("status", "requested").put("kind", kind)
        }.getOrElse { JSONObject().put("error", "unavailable") }
    }

    fun contactsSearch(context: Context, query: String, limit: Int): JSONObject {
        if (!hasPerm(context, Manifest.permission.READ_CONTACTS)) {
            return JSONObject().put("error", "no_access").put("permission", "READ_CONTACTS")
        }
        val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        val proj = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        val sel = "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ? OR ${ContactsContract.CommonDataKinds.Phone.NUMBER} LIKE ?"
        val arg = "%${query.trim()}%"
        val arr = JSONArray()
        val seen = HashSet<String>()
        context.contentResolver.query(uri, proj, sel, arrayOf(arg, arg), "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC")?.use { c ->
            while (c.moveToNext() && arr.length() < limit) {
                val name = c.getString(0).orEmpty()
                val num = c.getString(1).orEmpty()
                if (seen.add("$name|$num")) {
                    arr.put(JSONObject().put("name", name).put("phone", num))
                }
            }
        }
        return JSONObject().put("count", arr.length()).put("contacts", arr)
    }

    fun draftMessage(context: Context, channel: String, recipient: String, subject: String, body: String): JSONObject {
        val intent = when (channel) {
            "sms" -> Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(recipient)}"))
                .putExtra("sms_body", body)
            "email" -> Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:${Uri.encode(recipient)}"))
                .putExtra(Intent.EXTRA_SUBJECT, subject)
                .putExtra(Intent.EXTRA_TEXT, body)
            "tel" -> Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(recipient)}"))
            else -> return JSONObject().put("error", "invalid")
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(intent)
            JSONObject().put("status", "draft_opened").put("channel", channel)
        }.getOrElse { JSONObject().put("error", "no_app") }
    }

    fun queryMedia(context: Context, kind: String, days: Int, album: String, minSize: Long, sort: String, limit: Int): JSONObject {
        val fileKind = when (kind) {
            "image" -> FileKind.IMAGE
            "video" -> FileKind.VIDEO
            "audio" -> FileKind.AUDIO
            else -> FileKind.ANY
        }
        if (!StorageAccess.allFiles(context) && !MediaIndex.available(context, fileKind)) {
            return JSONObject().put("error", "no_access")
        }
        val uri = when (kind) {
            "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        }
        val proj = mutableListOf(
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED
        )
        if (Build.VERSION.SDK_INT >= 29) {
            proj.add(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
            proj.add(MediaStore.MediaColumns.RELATIVE_PATH)
        }
        proj.add(MediaStore.MediaColumns._ID)
        val selParts = mutableListOf<String>()
        val selArgs = mutableListOf<String>()
        if (days > 0) {
            val cutoff = (System.currentTimeMillis() - days.toLong() * 86_400_000L) / 1000L
            selParts.add("${MediaStore.MediaColumns.DATE_MODIFIED} >= ?")
            selArgs.add(cutoff.toString())
        }
        if (minSize > 0) {
            selParts.add("${MediaStore.MediaColumns.SIZE} >= ?")
            selArgs.add(minSize.toString())
        }
        if (album.isNotEmpty() && Build.VERSION.SDK_INT >= 29) {
            selParts.add("${MediaStore.MediaColumns.BUCKET_DISPLAY_NAME} LIKE ?")
            selArgs.add("%$album%")
        }
        val order = if (sort == "size") "${MediaStore.MediaColumns.SIZE} DESC" else "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
        val items = JSONArray()
        val zone = ZoneId.systemDefault()
        var total = 0
        var totalSize = 0L
        val folderCounts = HashMap<String, Int>()
        val folderSizes = HashMap<String, Long>()
        context.contentResolver.query(
            uri, proj.toTypedArray(),
            selParts.joinToString(" AND ").ifEmpty { null },
            selArgs.ifEmpty { null }?.toTypedArray(),
            order
        )?.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            while (c.moveToNext()) {
                val name = c.getString(0).orEmpty()
                val size = c.getLong(1)
                total++
                totalSize += size
                val folderKey = if (Build.VERSION.SDK_INT >= 29) {
                    c.getString(4).orEmpty().trimEnd('/').ifEmpty { c.getString(3).orEmpty().ifEmpty { "根目录" } }
                } else "媒体库"
                folderCounts[folderKey] = (folderCounts[folderKey] ?: 0) + 1
                folderSizes[folderKey] = (folderSizes[folderKey] ?: 0L) + size
                if (items.length() < limit) {
                    val obj = JSONObject()
                        .put("name", name)
                        .put("size", size)
                        .put("modified", Instant.ofEpochSecond(c.getLong(2)).atZone(zone).format(dateTimeFmt))
                    // 媒体库 ID 供 trash_media 精确指定要删除的照片。
                    if (kind != "audio") obj.put("id", c.getLong(idCol))
                    if (Build.VERSION.SDK_INT >= 29) {
                        obj.put("album", c.getString(3).orEmpty())
                        obj.put("path", c.getString(4).orEmpty().trimEnd('/') + "/" + name)
                    }
                    items.put(obj)
                }
            }
        }
        val folders = JSONArray()
        folderCounts.entries.sortedByDescending { it.value }.take(15).forEach { (folder, cnt) ->
            folders.put(
                JSONObject()
                    .put("folder", folder)
                    .put("count", cnt)
                    .put("size", folderSizes[folder] ?: 0L)
            )
        }
        val out = JSONObject()
            .put("kind", kind)
            .put("total", total)
            .put("total_size", totalSize)
            .put("returned", items.length())
            .put("count", items.length())
            .put("folders", folders)
            .put("items", items)
        if (kind == "audio") {
            out.put("note", "MediaStore 统计不含 .nomedia 目录或未被系统索引的加密下载格式（如 QQ 音乐 .mgg/.mflac），如需核对加密歌曲目录可对具体目录调用一次 list_files。")
        }
        return out
    }

    fun mediaControl(context: Context, action: String): JSONObject {
        val am = context.getSystemService(AudioManager::class.java) ?: return JSONObject().put("error", "unavailable")
        val keyCode = when (action) {
            "play_pause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> return JSONObject().put("error", "invalid")
        }
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        return JSONObject().put("status", "sent").put("action", action)
    }

    fun openUrl(context: Context, url: String): JSONObject {
        return runCatching {
            WebTools.checkPublicHttps(url)
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            JSONObject().put("status", "opened").put("url", url)
        }.getOrElse { JSONObject().put("error", "unavailable") }
    }

    fun listApps(context: Context, query: String, limit: Int): JSONObject {
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = pm.queryIntentActivities(mainIntent, 0)
        val q = query.trim().lowercase()
        val arr = JSONArray()
        val seen = HashSet<String>()
        for (ri in resolved) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (!seen.add(pkg)) continue
            val label = ri.loadLabel(pm)?.toString().orEmpty()
            if (q.isNotEmpty() && !label.lowercase().contains(q) && !pkg.lowercase().contains(q)) continue
            arr.put(JSONObject().put("name", label).put("package", pkg))
            if (arr.length() >= limit) break
        }
        return JSONObject().put("count", arr.length()).put("apps", arr)
    }

    private fun normalizeLabel(s: String) = s.lowercase().filterNot { it.isWhitespace() || it == '·' || it == '-' }

    // 按包名或显示名启动应用：先用 Rust 解析出的包名，再按已安装应用标签精确/包含匹配。
    fun openApp(context: Context, app: String, packageName: String): JSONObject {
        val pm = context.packageManager
        fun launch(pkg: String, label: String): JSONObject? {
            val intent = pm.getLaunchIntentForPackage(pkg) ?: return null
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return runCatching {
                context.startActivity(intent)
                JSONObject().put("status", "launched").put("app", label).put("package", pkg)
            }.getOrElse { JSONObject().put("error", "unavailable").put("package", pkg) }
        }
        if (packageName.isNotEmpty()) launch(packageName, app)?.let { return it }
        val key = normalizeLabel(app)
        if (key.isEmpty()) return JSONObject().put("error", "not_installed").put("app", app)
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val installed = pm.queryIntentActivities(launcher, 0).mapNotNull { ri ->
            val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
            pkg to ri.loadLabel(pm)?.toString().orEmpty()
        }.distinctBy { it.first }
        val exact = installed.filter { normalizeLabel(it.second) == key || it.first.lowercase() == key }
        val fuzzy = exact.ifEmpty {
            installed.filter { (pkg, label) ->
                val l = normalizeLabel(label)
                (l.length >= 2 && (l.contains(key) || key.contains(l))) || pkg.lowercase().contains(key)
            }
        }
        return when (fuzzy.size) {
            0 -> JSONObject().put("error", "not_installed").put("app", app)
                .put("hint", "未找到该应用，可调用 list_apps 查看已安装应用。")
            1 -> launch(fuzzy[0].first, fuzzy[0].second)
                ?: JSONObject().put("error", "unavailable").put("package", fuzzy[0].first)
            else -> JSONObject().put("error", "ambiguous").put("app", app).put("candidates", JSONArray().apply {
                fuzzy.take(8).forEach { put(JSONObject().put("name", it.second).put("package", it.first)) }
            })
        }
    }
}
