package dev.mobileagent

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.BatteryManager
import android.os.StatFs
import android.provider.Settings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

data class PlanStep(val title: String, val status: String)

// 模型只能选择固定操作和相对路径，不能传入 Intent、包名、绝对路径或任意查询条件。
internal sealed class DeviceAction(val label: String, val toolKey: String = "") {
    data class UpdatePlan(val steps: List<PlanStep>) : DeviceAction("更新任务计划（${steps.size} 步）", "update_plan")
    data class Images(val days: Int) : DeviceAction("统计最近 ${days} 天的每日新增图片数", "count_images")
    sealed class Search(label: String, key: String) : DeviceAction(label, key)
    data class FindPhotos(val days: Int, val offset: Int) : Search("查找相册中的照片", "search_photos") {
        init { require(days in 1..31 && offset in 0..3650) }
    }
    // AI 按条件选出的照片：只接受 query_media 返回的媒体库 ID，执行前由用户在同一张卡片确认或改为自己挑。
    data class TrashMedia(val ids: List<Long>, val reason: String) :
        Search("AI 选出 ${ids.size} 张照片待删除", "trash_media") {
        init { require(ids.size in 1..100 && ids.all { it > 0 } && ids.toSet().size == ids.size && reason.length <= 200) }
    }

    // 文件工具都在某个范围根目录下按相对路径操作。
    sealed class Files(label: String, key: String) : DeviceAction(label, key) {
        abstract val scope: Scope
        abstract val path: String
        val name get() = nameOf(path)
    }
    data class ListFiles(
        override val scope: Scope,
        override val path: String,
        val kind: FileKind = FileKind.ANY,
        val sort: String = "name",
        val order: String = "asc",
        val offset: Int = 0,
        val limit: Int = 100
    ) : Files("查看「" + path.ifEmpty { scope.title } + "」" + if (offset > 0) "（第 ${offset + 1} 项起）" else "", "list_files")

    data class FindFiles(
        override val scope: Scope,
        override val path: String,
        val query: String,
        val kind: FileKind,
        val modifiedWithinDays: Int = 0,
        val sort: String = "relevance",
        val offset: Int = 0,
        val limit: Int = 50
    ) : Files(
        "查找" +
            (if (modifiedWithinDays > 0) "近 ${modifiedWithinDays} 天" else "") +
            (if (query.isEmpty()) "" else "「$query」") + kind.title +
            (if (scope == Scope.DEVICE) "（手机存储）" else ""),
        "search_files"
    )

    data class GrepFiles(
        override val scope: Scope,
        override val path: String,
        val pattern: String,
        val regex: Boolean = false,
        val caseSensitive: Boolean = false,
        val fileGlob: String = "",
        val maxMatches: Int = 30
    ) : Files("全文检索「$pattern」", "grep_files")

    data class ReadFile(
        override val scope: Scope,
        override val path: String,
        val startLine: Int = 1,
        val maxLines: Int = 200
    ) : Files("读取「$path」" + if (startLine > 1) "（第 $startLine 行起）" else "", "read_text_file")

    data class ReadDocument(
        override val scope: Scope,
        override val path: String,
        val page: Int = 1,
        val maxChars: Int = 12000,
        val ocr: Boolean = true
    ) : Files("解析文档「$path」" + if (page > 1) "（第 $page 页）" else "", "read_document")

    data class MediaMetadata(override val scope: Scope, override val path: String) :
        Files("查看元数据「$path」", "media_metadata")

    data class FindDuplicates(
        override val scope: Scope,
        override val path: String,
        val kind: FileKind = FileKind.ANY,
        val minSizeBytes: Long = 1024,
        val limit: Int = 20
    ) : Files("排查重复文件（" + path.ifEmpty { scope.title } + "）", "find_duplicates")

    data class StorageBreakdown(
        override val scope: Scope,
        override val path: String,
        val topN: Int = 10
    ) : Files("分析存储占用（" + path.ifEmpty { scope.title } + "）", "storage_breakdown")

    data class OpenFile(override val scope: Scope, override val path: String,
                        val app: String = "", val packageName: String = "") :
        Files("打开「$path」" + if (app.isNotEmpty()) "（$app）" else "", "open_file")

    data class BatchOp(val op: String, val path: String, val to: String = "", val content: String = "")

    sealed class Write(val verb: String, label: String, key: String) : Files(label, key)
    data class CreateFile(override val scope: Scope, override val path: String, val content: String) :
        Write("新建", "新建「$path」", "create_text_file")
    data class MakeFolder(override val scope: Scope, override val path: String) :
        Write("新建", "新建文件夹「$path」", "make_folder")
    data class Move(override val scope: Scope, override val path: String, val to: String) :
        Write("移动", "移动「$path」到「$to」", "move_file")
    data class BatchFileOps(override val scope: Scope, val operations: List<BatchOp>) :
        Write("批量执行", "批量整理 ${operations.size} 项文件", "batch_file_ops") {
        override val path: String = ""
    }
    // 覆盖、局部编辑和删除需要先取快照，再由用户逐次确认。
    sealed class Existing(verb: String, label: String, key: String) : Write(verb, label, key)
    data class Overwrite(override val scope: Scope, override val path: String, val content: String) :
        Existing("覆盖", "覆盖「$path」", "overwrite_text_file")
    data class EditFile(override val scope: Scope, override val path: String, val oldText: String, val newText: String) :
        Existing("编辑", "编辑「$path」", "edit_text_file")
    data class Delete(override val scope: Scope, override val path: String) :
        Existing("删除", "删除「$path」", "delete_file")

    data object Battery : DeviceAction("读取当前电量", "device_status")
    data object Storage : DeviceAction("读取内部存储可用空间", "device_status")
    data class Open(val page: Page) : DeviceAction("打开${page.title}设置", "open_settings")

    // === P1 / P2 / P3 扩展动作 ===
    data class SaveMemory(val key: String, val content: String, val kind: String) : DeviceAction("保存记忆「$key」", "save_memory")
    data class ForgetMemory(val key: String) : DeviceAction("删除记忆「$key」", "forget_memory")
    data class WebSearch(val query: String, val limit: Int) : DeviceAction("联网搜索「$query」", "web_search")
    data class WebFetch(val url: String, val maxChars: Int) : DeviceAction("抓取网页「$url」", "web_fetch")
    data object ClipboardRead : DeviceAction("读取剪贴板", "clipboard_read")
    data class ClipboardWrite(val text: String) : DeviceAction("写入剪贴板", "clipboard_write")
    data class ShareContent(val title: String, val text: String) : DeviceAction("调用系统分享", "share_content")
    data class CalendarQuery(val days: Int, val offsetDays: Int) : DeviceAction("查询近 $days 天日历", "calendar_query")
    data class CalendarCreate(val title: String, val startIso: String, val endIso: String, val location: String, val notes: String) :
        DeviceAction("新建日历「$title」", "calendar_create")
    data class SetAlarmTimer(val kind: String, val title: String, val seconds: Int, val hour: Int, val minute: Int) :
        DeviceAction("设置$kind「${title.ifEmpty { "提醒" }}」", "set_alarm_timer")
    data class ContactsSearch(val query: String, val limit: Int) : DeviceAction("查询联系人「$query」", "contacts_search")
    data class DraftMessage(val channel: String, val recipient: String, val subject: String, val body: String) :
        DeviceAction("起草 $channel 给「$recipient」", "draft_message")
    data class QueryMedia(val kind: String, val days: Int, val album: String, val minSize: Long, val sort: String, val limit: Int) :
        DeviceAction("检索媒体库（$kind）", "query_media")
    data class MediaControl(val action: String) : DeviceAction("媒体控制（$action）", "media_control")
    data class RunDataQuery(val rowsJson: String, val sql: String) : DeviceAction("沙箱 SQL 数据计算", "run_data_query")
    data class LoadSkill(val name: String) : DeviceAction("载入技能「$name」", "load_skill")
    data class McpCall(val server: String, val tool: String, val argumentsJson: String) : DeviceAction("调用 MCP「$server/$tool」", "mcp_call")
    data class OpenUrl(val url: String) : DeviceAction("打开网页「$url」", "open_url")
    data class ListApps(val query: String, val limit: Int) : DeviceAction("查看已安装应用", "list_apps")
    data class OpenApp(val app: String, val packageName: String) :
        DeviceAction("打开应用「${app.ifEmpty { packageName }}」", "open_app")
    data class ReadNotifications(val query: String, val limit: Int) : DeviceAction("读取近期通知摘要", "read_notifications")
    data class UiObserve(val includeScreenshot: Boolean) : DeviceAction("读取当前屏幕无障碍树", "ui_observe")
    data class UiAct(val action: String, val nodeId: Int, val x: Int, val y: Int, val text: String, val direction: String) :
        DeviceAction("屏幕操作（$action）", "ui_act")
    data class ShizukuExec(val command: String) : DeviceAction("Shizuku 执行「$command」", "shizuku_exec")

    // 与 Rust 工具注册表的 Approval::EveryTime 保持一致；打开文件/应用/网页按访问模式审批。
    val alwaysConfirm: Boolean
        get() = this is Existing || this is BatchFileOps || this is TrashMedia ||
            this is ClipboardWrite || this is ShareContent || this is CalendarCreate ||
            this is DraftMessage || this is McpCall || this is UiAct || this is ShizukuExec

    enum class Page(val key: String, val title: String, val action: String) {
        WIFI("wifi", " Wi-Fi ", Settings.ACTION_WIFI_SETTINGS),
        BLUETOOTH("bluetooth", "蓝牙", Settings.ACTION_BLUETOOTH_SETTINGS),
        STORAGE("storage", "存储", Settings.ACTION_INTERNAL_STORAGE_SETTINGS),
        APP("app", "本应用", Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
    }

    fun execute(context: Context): JSONObject {
        val result = JSONObject()
        return when (this) {
            is UpdatePlan -> JSONObject().put("status", "updated").put("steps", steps.size)
            is Search -> error("查找与删除必须分开授权")
            is Files -> error("文件工具由 AgentRoot 执行")
            is Images -> {
                val counts = PhotoCount.query(context, "最近${days}天")
                result.put("daily_counts", counts.getJSONArray("days"))
                    .put("limited_access", counts.getBoolean("limited")).put("basis", "date_added")
            }
            Battery -> {
                val n = checkNotNull(context.getSystemService(BatteryManager::class.java))
                    .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                check(n in 0..100)
                result.put("battery_percent", n)
            }
            Storage -> result.put("available_bytes", StatFs(context.filesDir.path).availableBytes)
            is Open -> {
                val intent = Intent(page.action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (page == Page.APP) intent.data = Uri.fromParts("package", context.packageName, null)
                context.startActivity(intent)
                result.put("settings_requested", page.key).put("change_verified", false)
            }
            is WebSearch -> WebTools.webSearch(query, limit)
            is WebFetch -> WebTools.webFetch(url, maxChars)
            ClipboardRead -> OsTools.clipboardRead(context)
            is ClipboardWrite -> OsTools.clipboardWrite(context, text)
            is ShareContent -> OsTools.shareContent(context, title, text)
            is CalendarQuery -> OsTools.calendarQuery(context, days, offsetDays)
            is CalendarCreate -> OsTools.calendarCreate(context, title, startIso, endIso, location, notes)
            is SetAlarmTimer -> OsTools.setAlarmTimer(context, kind, title, seconds, hour, minute)
            is ContactsSearch -> OsTools.contactsSearch(context, query, limit)
            is DraftMessage -> OsTools.draftMessage(context, channel, recipient, subject, body)
            is QueryMedia -> OsTools.queryMedia(context, kind, days, album, minSize, sort, limit)
            is MediaControl -> OsTools.mediaControl(context, action)
            is OpenUrl -> OsTools.openUrl(context, url)
            is ListApps -> OsTools.listApps(context, query, limit)
            is OpenApp -> OsTools.openApp(context, app, packageName)
            is ReadNotifications -> {
                if (!NotificationBuffer.isListenerEnabled(context)) {
                    JSONObject().put("error", "no_access").put("hint", "未开启通知监听权限，请在侧栏「高级实验室」中前往系统设置启用。")
                } else NotificationBuffer.query(query, limit)
            }
            is UiObserve -> SuyoriAccessibilityService.observe()
            is UiAct -> SuyoriAccessibilityService.act(action, nodeId, x, y, text, direction)
            is ShizukuExec -> ShizukuBridge.executeWhitelisted(context, command)
            is SaveMemory, is ForgetMemory, is RunDataQuery, is LoadSkill, is McpCall ->
                error("该工具由 Workspace/Engine 执行")
        }
    }

    companion object {
        private val listSorts = setOf("name", "modified", "size")
        private val sortOrders = setOf("asc", "desc")
        private val searchSorts = setOf("relevance", "modified", "size", "name")
        private val planStatuses = setOf("pending", "in_progress", "done", "skipped")
        private val packagePattern = Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$""")
        internal fun validPackage(pkg: String) = pkg.length <= 128 && packagePattern.matches(pkg)

        fun parse(name: String, args: JSONObject): DeviceAction {
            fun text(key: String) = args.get(key) as String
            fun path(key: String = "path", root: Boolean = false) = text(key).also { require(validPath(it, root)) }
            fun content() = text("content").also { require(it.toByteArray().size <= TEXT_LIMIT && '\u0000' !in it) }
            fun checkKeys(allowed: Set<String>, required: Set<String>) {
                val actual = args.keys().asSequence().toSet()
                require(actual.containsAll(required) && allowed.containsAll(actual))
            }
            val scope by lazy { Scope.of(args.get("scope")) }
            return when (name) {
                "update_plan" -> {
                    checkKeys(setOf("steps"), setOf("steps"))
                    val arr = args.getJSONArray("steps")
                    require(arr.length() in 1..12)
                    val list = List(arr.length()) { i ->
                        val item = arr.getJSONObject(i)
                        val title = item.getString("title").trim()
                        val status = item.getString("status")
                        require(title.isNotEmpty() && title.length <= 120 && status in planStatuses)
                        PlanStep(title, status)
                    }
                    UpdatePlan(list)
                }
                "search_photos" -> {
                    checkKeys(setOf("days", "offset"), setOf("days", "offset"))
                    FindPhotos(args.get("days") as Int, args.get("offset") as Int)
                }
                "trash_media" -> {
                    checkKeys(setOf("ids", "reason"), setOf("ids"))
                    val arr = args.getJSONArray("ids")
                    TrashMedia(List(arr.length()) { arr.getLong(it) }, args.optString("reason", ""))
                }
                "search_files" -> {
                    checkKeys(
                        setOf("scope", "path", "query", "type", "modified_within_days", "sort", "offset", "limit"),
                        setOf("scope", "path", "query", "type")
                    )
                    val query = text("query").also { require(validQuery(it)) }.trim()
                    val days = (args.opt("modified_within_days") as? Int ?: 0).also { require(it in 0..3650) }
                    val sort = (args.opt("sort") as? String ?: "relevance").also { require(it in searchSorts) }
                    val offset = (args.opt("offset") as? Int ?: 0).also { require(it in 0..100000) }
                    val limit = (args.opt("limit") as? Int ?: 50).also { require(it in 1..100) }
                    FindFiles(scope, path(root = true), query, FileKind.of(args.get("type")), days, sort, offset, limit)
                }
                "list_files" -> {
                    checkKeys(
                        setOf("scope", "path", "type", "sort", "order", "offset", "limit"),
                        setOf("scope", "path")
                    )
                    val kind = if (args.has("type")) FileKind.of(args.get("type")) else FileKind.ANY
                    val sort = (args.opt("sort") as? String ?: "name").also { require(it in listSorts) }
                    val order = (args.opt("order") as? String ?: "asc").also { require(it in sortOrders) }
                    val offset = (args.opt("offset") as? Int ?: 0).also { require(it in 0..100000) }
                    val limit = (args.opt("limit") as? Int ?: 100).also { require(it in 1..200) }
                    ListFiles(scope, path(root = true), kind, sort, order, offset, limit)
                }
                "grep_files" -> {
                    checkKeys(
                        setOf("scope", "path", "pattern", "regex", "case_sensitive", "file_glob", "max_matches"),
                        setOf("scope", "pattern")
                    )
                    val pat = text("pattern").also { require(it.isNotEmpty() && it.length <= 200) }
                    val p = args.optString("path", "").also { require(validPath(it, true)) }
                    val maxM = (args.opt("max_matches") as? Int ?: 30).also { require(it in 1..100) }
                    GrepFiles(
                        scope, p, pat,
                        args.optBoolean("regex", false),
                        args.optBoolean("case_sensitive", false),
                        args.optString("file_glob", ""),
                        maxM
                    )
                }
                "read_text_file" -> {
                    checkKeys(setOf("scope", "path", "start_line", "max_lines"), setOf("scope", "path"))
                    val startLine = (args.opt("start_line") as? Int ?: 1).also { require(it in 1..1000000) }
                    val maxLines = (args.opt("max_lines") as? Int ?: 200).also { require(it in 1..500) }
                    ReadFile(scope, path(), startLine, maxLines)
                }
                "read_document" -> {
                    checkKeys(setOf("scope", "path", "page", "max_chars", "ocr"), setOf("scope", "path"))
                    val page = (args.opt("page") as? Int ?: 1).also { require(it in 1..1000) }
                    val maxChars = (args.opt("max_chars") as? Int ?: 12000).also { require(it in 200..32000) }
                    ReadDocument(scope, path(), page, maxChars, args.optBoolean("ocr", true))
                }
                "media_metadata" -> {
                    checkKeys(setOf("scope", "path"), setOf("scope", "path"))
                    MediaMetadata(scope, path())
                }
                "find_duplicates" -> {
                    checkKeys(setOf("scope", "path", "type", "min_size_bytes", "limit"), setOf("scope"))
                    val p = args.optString("path", "").also { require(validPath(it, true)) }
                    val kind = if (args.has("type")) FileKind.of(args.get("type")) else FileKind.ANY
                    val minSize = (args.optLong("min_size_bytes", 1024L)).also { require(it in 1L..1_073_741_824L) }
                    val limit = (args.opt("limit") as? Int ?: 20).also { require(it in 1..50) }
                    FindDuplicates(scope, p, kind, minSize, limit)
                }
                "storage_breakdown" -> {
                    checkKeys(setOf("scope", "path", "top_n"), setOf("scope"))
                    val p = args.optString("path", "").also { require(validPath(it, true)) }
                    val topN = (args.opt("top_n") as? Int ?: 10).also { require(it in 1..30) }
                    StorageBreakdown(scope, p, topN)
                }
                "open_file" -> {
                    checkKeys(setOf("scope", "path", "app", "package_name"), setOf("scope", "path"))
                    val app = args.optString("app", "").also { require(it.length <= 60) }
                    val pkg = args.optString("package_name", "").also { require(it.isEmpty() || validPackage(it)) }
                    OpenFile(scope, path(), app, pkg)
                }
                "create_text_file" -> {
                    checkKeys(setOf("scope", "path", "content"), setOf("scope", "path", "content"))
                    CreateFile(scope, path(), content())
                }
                "overwrite_text_file" -> {
                    checkKeys(setOf("scope", "path", "content"), setOf("scope", "path", "content"))
                    Overwrite(scope, path(), content())
                }
                "edit_text_file" -> {
                    checkKeys(setOf("scope", "path", "old_text", "new_text"), setOf("scope", "path", "old_text", "new_text"))
                    val oldText = text("old_text").also {
                        require(it.isNotEmpty() && it.toByteArray().size <= PATCH_LIMIT && '\u0000' !in it)
                    }
                    val newText = text("new_text").also {
                        require(it.toByteArray().size <= PATCH_LIMIT && '\u0000' !in it && it != oldText)
                    }
                    EditFile(scope, path(), oldText, newText)
                }
                "make_folder" -> {
                    checkKeys(setOf("scope", "path"), setOf("scope", "path"))
                    MakeFolder(scope, path())
                }
                "move_file" -> {
                    checkKeys(setOf("scope", "path", "to"), setOf("scope", "path", "to"))
                    Move(scope, path(), path("to")).also { require(it.to != it.path && !it.to.startsWith(it.path + "/")) }
                }
                "delete_file" -> {
                    checkKeys(setOf("scope", "path"), setOf("scope", "path"))
                    Delete(scope, path())
                }
                "batch_file_ops" -> {
                    checkKeys(setOf("scope", "operations"), setOf("scope", "operations"))
                    val arr = args.getJSONArray("operations")
                    require(arr.length() in 1..50)
                    val ops = List(arr.length()) { i ->
                        val o = arr.getJSONObject(i)
                        val op = o.getString("op")
                        val p = o.getString("path").also { require(validPath(it, false)) }
                        val to = o.optString("to", "")
                        val c = o.optString("content", "")
                        BatchOp(op, p, to, c)
                    }
                    BatchFileOps(scope, ops)
                }
                "count_images" -> {
                    checkKeys(setOf("days"), setOf("days"))
                    Images((args.get("days") as Int).also { require(it in 1..31) })
                }
                "device_status" -> {
                    checkKeys(setOf("metric"), setOf("metric"))
                    when (args.get("metric")) {
                        "battery" -> Battery
                        "storage" -> Storage
                        else -> error("未知指标")
                    }
                }
                "open_settings" -> {
                    checkKeys(setOf("page"), setOf("page"))
                    Open(Page.entries.single { it.key == args.get("page") })
                }
                "save_memory" -> SaveMemory(text("key"), text("content"), args.optString("kind", "auto_memory"))
                "forget_memory" -> ForgetMemory(text("key"))
                "web_search" -> WebSearch(text("query"), args.optInt("limit", 5).coerceIn(1, 10))
                "web_fetch" -> WebFetch(text("url"), args.optInt("max_chars", 10000).coerceIn(500, 24000))
                "clipboard_read" -> ClipboardRead
                "clipboard_write" -> ClipboardWrite(text("text"))
                "share_content" -> ShareContent(args.optString("title", ""), text("text"))
                "calendar_query" -> CalendarQuery(args.optInt("days", 7), args.optInt("offset_days", 0))
                "calendar_create" -> CalendarCreate(
                    text("title"), text("start_iso"), text("end_iso"),
                    args.optString("location", ""), args.optString("notes", "")
                )
                "set_alarm_timer" -> SetAlarmTimer(
                    text("kind"), args.optString("title", ""),
                    args.optInt("seconds", 0), args.optInt("hour", -1), args.optInt("minute", -1)
                )
                "contacts_search" -> ContactsSearch(text("query"), args.optInt("limit", 10))
                "draft_message" -> DraftMessage(
                    text("channel"), text("recipient"),
                    args.optString("subject", ""), args.optString("body", "")
                )
                "query_media" -> QueryMedia(
                    text("kind"), args.optInt("days", 30), args.optString("album", ""),
                    args.optLong("min_size_bytes", 0L), args.optString("sort", "date"), args.optInt("limit", 30)
                )
                "media_control" -> MediaControl(text("action"))
                "run_data_query" -> RunDataQuery(text("rows_json"), text("sql"))
                "load_skill" -> LoadSkill(text("name"))
                "mcp_call" -> McpCall(text("server"), text("tool"), args.optString("arguments_json", "{}"))
                "open_url" -> OpenUrl(text("url"))
                "list_apps" -> ListApps(args.optString("query", ""), args.optInt("limit", 40))
                "open_app" -> {
                    checkKeys(setOf("app", "package_name"), setOf("app"))
                    val app = text("app").trim().also { require(it.isNotEmpty() && it.length <= 60) }
                    val pkg = args.optString("package_name", "").also { require(it.isEmpty() || validPackage(it)) }
                    OpenApp(app, pkg)
                }
                "read_notifications" -> ReadNotifications(args.optString("query", ""), args.optInt("limit", 20))
                "ui_observe" -> UiObserve(args.optBoolean("include_screenshot", false))
                "ui_act" -> UiAct(
                    text("action"), args.optInt("node_id", -1), args.optInt("x", -1),
                    args.optInt("y", -1), args.optString("text", ""), args.optString("direction", "")
                )
                "shizuku_exec" -> ShizukuExec(text("command"))
                else -> error("未知操作")
            }
        }
    }
}

// 一个提示只接收一次答复。place 是确认时固定的范围名称，snapshot 是覆盖、编辑或删除前的目标快照。
internal class ToolPrompt(val action: DeviceAction, val provider: Provider,
                          val hits: SearchHits? = null, val system: android.content.IntentSender? = null,
                          val period: PhotoPeriod? = null, val automatic: Boolean = false,
                          val place: String = "", val snapshot: FileSnapshot? = null, val needsAccess: Boolean = false) {
    var permissionDenied = false
    var rememberSession = false
    var selected: Set<Int> = emptySet()
        private set
    var launched = false
    val answer = CompletableDeferred<Boolean>()

    fun choose(indices: Set<Int>) {
        val results = hits ?: return
        if (answer.isCompleted || indices.isEmpty() || indices.any { it !in 0 until results.size }) return
        selected = indices.toSet()
        answer.complete(true)
    }

    fun confirm(remember: Boolean = false) {
        if (answer.isCompleted || needsAccess || (action is DeviceAction.Existing && snapshot == null)) return
        rememberSession = remember && !action.alwaysConfirm
        answer.complete(true)
    }
}

internal fun inspect(api: String, response: JSONObject): JSONObject {
    val command = JSONObject().put("v", 1).put("op", "inspect").put("api", api).put("response", response)
    return JSONObject(checkNotNull(Core.call("", command.toString())))
}

private fun harnessStep(api: String, response: JSONObject, state: JSONObject?, planMode: Boolean): JSONObject {
    val command = JSONObject()
        .put("v", 1)
        .put("op", "harness_step")
        .put("api", api)
        .put("response", response)
        .put("plan_mode", planMode)
    if (state != null) command.put("state", state)
    val result = JSONObject(checkNotNull(Core.call("", command.toString())))
    require(!result.has("error")) { result.optString("error") }
    return result
}

private fun harnessAppendBatch(
    api: String, request: JSONObject, state: JSONObject, items: JSONArray,
    results: JSONArray
): JSONObject {
    val command = JSONObject()
        .put("v", 1)
        .put("op", "harness_append_batch")
        .put("api", api)
        .put("request", request)
        .put("state", state)
        .put("items", items)
        .put("results", results)
    val result = JSONObject(checkNotNull(Core.call("", command.toString())))
    require(!result.has("error")) { result.optString("error") }
    return result
}

// Agent 循环生命周期回调，用于驱动实时时间线（思考计时、工具先上屏后更新、IN/OUT 摘要）。
internal interface AgentObserver {
    suspend fun onModelStart(round: Int) {}
    suspend fun onModelDone(round: Int, elapsedMs: Long, hasToolCalls: Boolean) {}
    suspend fun onToolStart(callId: String, action: DeviceAction, args: JSONObject) {}
    suspend fun onToolDone(callId: String, action: DeviceAction, receipt: JSONObject, elapsedMs: Long) {}
    companion object {
        val Noop = object : AgentObserver {}
    }
}

// 由 Rust Harness 统一驱动 Agent 工具循环：支持同轮只读并行批次、Plan Mode 拦截、步数去重、24 KiB 回执裁剪与连续失败熔断。
internal suspend fun runAgent(
    api: String, request: JSONObject, infer: suspend (JSONObject) -> JSONObject,
    perform: suspend (DeviceAction) -> JSONObject
): JSONObject = runAgent(api, request, infer, false, AgentObserver.Noop) { _, action -> perform(action) }

internal suspend fun runAgent(
    api: String, request: JSONObject, infer: suspend (JSONObject) -> JSONObject,
    planMode: Boolean,
    perform: suspend (DeviceAction) -> JSONObject
): JSONObject = runAgent(api, request, infer, planMode, AgentObserver.Noop) { _, action -> perform(action) }

internal suspend fun runAgent(
    api: String, request: JSONObject, infer: suspend (JSONObject) -> JSONObject,
    planMode: Boolean,
    observer: AgentObserver,
    perform: suspend (callId: String, action: DeviceAction) -> JSONObject
): JSONObject {
    var currentRequest = request
    var state: JSONObject? = null
    var round = 0
    while (true) {
        round++
        currentCoroutineContext().ensureActive()
        val inferStart = System.currentTimeMillis()
        observer.onModelStart(round)
        val result = infer(currentRequest)
        currentCoroutineContext().ensureActive()
        val step = harnessStep(api, result, state, planMode)
        state = step.getJSONObject("state")
        val done = step.getBoolean("done")
        observer.onModelDone(round, System.currentTimeMillis() - inferStart, !done)
        if (done) {
            return result
        }
        val items = step.getJSONArray("items")
        val callsArr = step.getJSONArray("calls")
        val parallel = step.optBoolean("parallel", false)

        data class CallSpec(val callId: String, val name: String, val args: JSONObject, val action: DeviceAction, val duplicate: Boolean, val planBlocked: Boolean)
        val specs = List(callsArr.length()) { i ->
            val c = callsArr.getJSONObject(i)
            val name = c.getString("name")
            val args = c.getJSONObject("args")
            CallSpec(
                c.getString("callId"),
                name,
                args,
                DeviceAction.parse(name, args),
                c.optBoolean("duplicate", false),
                c.optBoolean("planBlocked", false)
            )
        }

        suspend fun runOne(spec: CallSpec): JSONObject {
            val startedAt = System.currentTimeMillis()
            observer.onToolStart(spec.callId, spec.action, spec.args)
            val receipt = when {
                spec.duplicate -> JSONObject().put("error", "duplicate_call")
                spec.planBlocked -> JSONObject()
                    .put("error", "plan_mode_blocked")
                    .put("hint", "当前处于只读规划模式（Plan Mode），已阻止写/外部操作。请先输出完整方案，待用户关闭规划模式后再执行。")
                else -> perform(spec.callId, spec.action)
            }
            observer.onToolDone(spec.callId, spec.action, receipt, System.currentTimeMillis() - startedAt)
            return receipt
        }

        // 只读无弹窗场景并行执行，其他场景严格串行并支持 Search 提前结束本轮。
        val receipts: List<JSONObject> = if (parallel && specs.none { it.action is DeviceAction.Search }) {
            coroutineScope {
                specs.map { spec -> async { runOne(spec) } }.awaitAll()
            }
        } else {
            val out = ArrayList<JSONObject>(specs.size)
            for (spec in specs) {
                val r = runOne(spec)
                if (!spec.duplicate && !spec.planBlocked && spec.action is DeviceAction.Search) return JSONObject()
                out.add(r)
            }
            out
        }

        val batchResults = JSONArray()
        specs.forEachIndexed { idx, spec ->
            batchResults.put(
                JSONObject()
                    .put("callId", spec.callId)
                    .put("name", spec.name)
                    .put("receipt", receipts[idx])
            )
        }
        val updated = harnessAppendBatch(api, currentRequest, state, items, batchResults)
        currentRequest = updated.getJSONObject("request")
        state = updated.getJSONObject("state")
    }
}
