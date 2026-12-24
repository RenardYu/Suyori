package dev.mobileagent

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DeviceAgentTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    // 应用启动、加密音乐路由与 AI 选片删除的宿主解析须与 Rust 注册表契约一致。
    @Test fun appsMusicRoutingAndAiTrashParse() {
        val open = DeviceAction.parse("open_app", JSONObject().put("app", "QQ音乐").put("package_name", "com.tencent.qqmusic"))
        assertEquals(DeviceAction.OpenApp("QQ音乐", "com.tencent.qqmusic"), open)
        assertFalse(open.alwaysConfirm)
        assertTrue(runCatching { DeviceAction.parse("open_app", JSONObject().put("app", "x").put("package_name", "bad pkg")) }.isFailure)
        val file = DeviceAction.parse("open_file", JSONObject().put("scope", "device")
            .put("path", "Music/qqmusic/song/a [mqms2].mgg2.flac").put("app", "QQ音乐").put("package_name", "com.tencent.qqmusic"))
        assertEquals("com.tencent.qqmusic", (file as DeviceAction.OpenFile).packageName)
        assertEquals("com.tencent.qqmusic", preferredPackageFor("Music/qqmusic/song/a [mqms2].mgg2.flac"))
        assertEquals("com.netease.cloudmusic", preferredPackageFor("a.ncm"))
        assertEquals("", preferredPackageFor("a.mp3"))
        val trash = DeviceAction.parse("trash_media", JSONObject().put("ids", org.json.JSONArray(listOf(3, 1))).put("reason", "截图"))
        assertEquals(DeviceAction.TrashMedia(listOf(3L, 1L), "截图"), trash)
        assertTrue(trash.alwaysConfirm)
        assertTrue(runCatching { DeviceAction.parse("trash_media", JSONObject().put("ids", org.json.JSONArray(listOf(1, 1)))) }.isFailure)
        assertTrue(AccessMode.FULL.allows(DeviceAction.OpenApp("微信", "com.tencent.mm")))
        assertFalse(AccessMode.ASK.allows(DeviceAction.OpenApp("微信", "com.tencent.mm")))
    }

    // 回归测试：并行只读工具在互斥确认下不死锁，且完整触发实时时间线回调并脱敏 IN/OUT。
    @Test fun parallelReadOnlyBatchObserverAndFormatting() = runBlocking {
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val lock = kotlinx.coroutines.sync.Mutex()
        var turn = 0
        val initReq = JSONObject().put("model", "deepseek-flash").put("messages", org.json.JSONArray()
            .put(JSONObject().put("role", "system").put("content", "sys"))
            .put(JSONObject().put("role", "user").put("content", "看音乐")))
        val observer = object : AgentObserver {
            override suspend fun onModelStart(round: Int) { events.add("mStart:$round") }
            override suspend fun onModelDone(round: Int, elapsedMs: Long, hasToolCalls: Boolean) { events.add("mDone:$round:$hasToolCalls") }
            override suspend fun onToolStart(callId: String, action: DeviceAction, args: JSONObject) { events.add("tStart:$callId") }
            override suspend fun onToolDone(callId: String, action: DeviceAction, receipt: JSONObject, elapsedMs: Long) { events.add("tDone:$callId") }
        }
        val finalResp = runAgent("chat", initReq, {
            turn++
            if (turn == 1) {
                val c1 = JSONObject().put("type", "function").put("id", "c1").put(
                    "function",
                    JSONObject().put("name", "list_files").put("arguments", JSONObject().put("scope", "device").put("path", "Music").toString())
                )
                val c2 = JSONObject().put("type", "function").put("id", "c2").put(
                    "function",
                    JSONObject().put("name", "list_files").put("arguments", JSONObject().put("scope", "device").put("path", "Download").toString())
                )
                val msg = JSONObject().put("content", "我同时查看两个目录。").put("tool_calls", org.json.JSONArray().put(c1).put(c2))
                val choice = JSONObject().put("finish_reason", "tool_calls").put("message", msg)
                JSONObject().put("choices", org.json.JSONArray().put(choice))
            } else {
                val msg = JSONObject().put("content", "共查到 10 首")
                val choice = JSONObject().put("finish_reason", "stop").put("message", msg)
                JSONObject().put("choices", org.json.JSONArray().put(choice))
            }
        }, planMode = false, observer = observer) { _, action ->
            lock.withLock {
                kotlinx.coroutines.delay(10)
            }
            JSONObject().put("path", (action as DeviceAction.ListFiles).path).put("total", 5).put("entries", org.json.JSONArray())
        }
        assertEquals(2, turn)
        assertTrue(finalResp.toString().contains("共查到 10 首"))
        assertTrue(events.contains("mStart:1") && events.contains("mDone:1:true"))
        assertTrue(events.contains("tStart:c1") && events.contains("tStart:c2"))
        assertTrue(events.contains("tDone:c1") && events.contains("tDone:c2"))
        assertTrue(events.contains("mStart:2") && events.contains("mDone:2:false"))
        // 脱敏校验：create_text_file 的正文绝不直接出现在 IN 摘要里。
        val hidden = formatToolInput(
            DeviceAction.CreateFile(Scope.WORKSPACE, "note.txt", "TOP_SECRET_TEXT"),
            JSONObject().put("scope", "workspace").put("path", "note.txt").put("content", "TOP_SECRET_TEXT")
        )
        assertFalse(hidden.contains("TOP_SECRET_TEXT"))
        val outSummary = formatToolOutput(JSONObject().put("total", 629).put("total_size", 1048576L).put("returned", 2))
        assertTrue(outSummary.contains("629"))
    }

    @Test fun photoQuestionAndShortFollowUp() {
        val previous = Record(1,"saved","图片数量","","","", "work",1,"",null,true)
        assertTrue(PhotoCount.matches("你可以整理一下看看我最近一周有多少张图片吗", null))
        assertTrue(PhotoCount.matches("那昨天呢？", previous))
        assertFalse(PhotoCount.matches("今天呢？", null))
        assertFalse(PhotoCount.matches("# 图片数量\n- [ ] 统计最近一周照片", null))
        assertFalse(PhotoCount.matches("怎么写代码统计照片数量", null))
        val today = LocalDate.of(2026, 12, 23)
        assertEquals(today.minusDays(6), PhotoCount.dates("最近一周", today).first())
        assertEquals(listOf(today.minusDays(1)), PhotoCount.dates("昨天", today))
        assertEquals(today.minusDays(3), PhotoCount.dates("上周", today).last())
        assertTrue(runCatching { PhotoCount.dates("最近32天", today) }.isFailure)
    }

    private fun call(id: String) = JSONObject("""{"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[{
        "id":"$id","type":"function","function":{"name":"device_status","arguments":"{\"metric\":\"storage\"}"}}]}}]}""")

    @Test fun nativeStorageRoundTripUsesOneTask() = runBlocking {
        val db = File.createTempFile("agent-", ".sqlite", context.cacheDir)
        try {
            val engine = Engine(db.path)
            val start = engine.execute(Submission("work","剩余空间",Provider.DEEPSEEK,"example").command())
            val request = checkNotNull(start.request)
            assertEquals("auto", request.getString("tool_choice"))
            var calls = 0
            val result = runAgent("chat",request,{ body ->
                if (calls++ == 0) call("a") else {
                    val messages = body.getJSONArray("messages")
                    val output = messages.getJSONObject(messages.length()-1)
                    assertEquals("a", output.getString("tool_call_id"))
                    assertTrue(JSONObject(output.getString("content")).getLong("available_bytes") > 0)
                    JSONObject("""{"choices":[{"finish_reason":"stop","message":{"content":"已查询"}}]}""")
                }
            }, { it.execute(context) })
            assertEquals(2,calls)
            val latest = engine.execute(JSONObject().put("v",1).put("op","complete")
                .put("id",start.tasks.single().id).put("response",result)).tasks.single()
            assertEquals("已查询",latest.text)
            assertEquals("saved",latest.status)
        } finally { db.delete() }
    }

    @Test fun rejectsReplaysAndUnexpectedArguments() = runBlocking {
        var operations = 0
        val result = runCatching {
            runAgent("chat",JSONObject("""{"messages":[]}"""),{ call("same") }, {
                operations++
                JSONObject().put("available_bytes",1234)
            })
        }
        assertTrue(result.isFailure)
        assertEquals(1, operations)
        var round = 0
        val replay = runCatching {
            runAgent("chat", JSONObject("""{"messages":[]}"""), {
                if (round++ == 0) call("edit1")
                else fileCall(1, "ask_user", JSONObject("""{"question":"哪个？","options":["a","b"]}"""))
            }) { JSONObject() }
        }
        assertTrue(replay.isFailure)
        assertEquals(2, round)
        for (args in listOf("""{"page":"wifi","intent":"extra"}""","""{"page":"unknown"}""")) {
            assertTrue(runCatching { DeviceAction.parse("open_settings",JSONObject(args)) }.isFailure)
        }
        assertTrue(runCatching { DeviceAction.parse("count_images",JSONObject("""{"days":99}""")) }.isFailure)
    }

    @Test fun maxTwentyStepsInSameRequest() = runBlocking {
        var calls = 0
        var operations = 0
        runAgent("chat",JSONObject("""{"messages":[]}"""),{ body ->
            calls++
            if (calls == AGENT_STEPS + 1) {
                assertEquals("none",body.getString("tool_choice"))
                assertEquals(AGENT_STEPS * 2,body.getJSONArray("messages").length())
                JSONObject("""{"choices":[{"finish_reason":"stop","message":{"content":"完成"}}]}""")
            } else {
                val result = call("id$calls")
                val f = result.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
                    .getJSONArray("tool_calls").getJSONObject(0).getJSONObject("function")
                f.put("name","count_images").put("arguments",JSONObject().put("days",calls).toString())
                result
            }
        }, { operations++; JSONObject().put("count",1) })
        assertEquals(AGENT_STEPS,operations)
        assertEquals(AGENT_STEPS + 1,calls)
    }

    @Test fun responsesCarriesCallIdAndOnlyAggregate() = runBlocking {
        var count = 0
        runAgent("responses",JSONObject("""{"input":[]}"""),{ body ->
            if (count++ == 0) JSONObject("""{"status":"completed","output":[{"type":"function_call",
                "name":"count_images","call_id":"i","arguments":"{\"days\":7}"}]}""")
            else {
                assertEquals("none", body.getString("tool_choice"))
                val item = body.getJSONArray("input").getJSONObject(1)
                assertEquals("function_call_output",item.getString("type"))
                assertEquals("i",item.getString("call_id"))
                assertEquals("permission_denied",JSONObject(item.getString("output")).getString("error"))
                JSONObject("""{"status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"已拒绝"}]}]}""")
            }
        }, {
            assertEquals(DeviceAction.Images(7),it)
            JSONObject().put("error","permission_denied")
        })
        assertEquals(2,count)
    }

    @Test fun fileToolsAndClarificationAreDifferentSteps() = runBlocking {
        var count = 0
        fun proposal(name: String, args: String): JSONObject {
            val data = call("step$count")
            val f = data.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
                .getJSONArray("tool_calls").getJSONObject(0).getJSONObject("function")
            f.put("name",name).put("arguments",args)
            return data
        }
        val db = File.createTempFile("agent-", ".sqlite", context.cacheDir)
        try {
            val engine = Engine(db.path)
            val start = engine.execute(Submission("work","整理文件",Provider.DEEPSEEK,"example").command())
            val request = checkNotNull(start.request)
            assertFalse(request.toString().contains("save_checklist"))
            val reply = runAgent("chat", request, {
                if (count++ == 0) proposal("list_files", """{"scope":"workspace","path":""}""")
                else proposal("ask_user", """{"question":"按什么整理？","options":["日期","类型"]}""")
            }, {
                assertEquals(DeviceAction.ListFiles(Scope.WORKSPACE, ""), it)
                JSONObject().put("entries", org.json.JSONArray())
            })
            val saved = engine.execute(JSONObject().put("v",1).put("op","complete")
                .put("id",start.tasks.single().id).put("response",reply)).tasks.single()
            assertEquals(listOf("日期","类型"),saved.options)
            assertFalse(saved.active)
            val next = engine.execute(Submission("work","按大小",Provider.DEEPSEEK,"example",saved.thread).command())
            assertEquals(saved.thread, next.tasks.single().thread)
            assertTrue(checkNotNull(next.request).toString().contains("按什么整理"))
            assertTrue(inspect("chat", proposal("read_text_file", """{"scope":"workspace","path":"../a.txt"}""")).has("error"))
        } finally { db.delete() }
    }

    @Test fun fileArgumentsAreRevalidated() {
        fun args(path: String) = JSONObject().put("scope", "device").put("path", path)
        fun reject(tool: String, data: JSONObject) {
            assertTrue(data.toString(), runCatching { DeviceAction.parse(tool, data) }.isFailure)
        }
        assertEquals(DeviceAction.ReadFile(Scope.DEVICE, "a/笔记.md"),
            DeviceAction.parse("read_text_file", args("a/笔记.md")))
        for (path in listOf("", "/a", "..", "a/../b", "a/.b", "a//b", "a/", "a\\b", "a\u202eb",
            "界".repeat(86), "a/".repeat(32) + "a", ("x".repeat(255) + "/").repeat(4) + "x")) {
            reject("read_text_file", args(path))
        }
        reject("list_files", args("").put("scope", "other"))
        reject("list_files", args("").put("extra", true))
        reject("list_files", JSONObject().put("scope", "workspace"))
        reject("move_file", args("a").put("to", "a/b"))
        reject("move_file", args("a").put("to", "/b"))
        val search = args("").put("type", "audio").put("query", ".mp3")
        assertEquals(DeviceAction.FindFiles(Scope.DEVICE, "", ".mp3", FileKind.AUDIO),
            DeviceAction.parse("search_files", search))
        reject("search_files", search.put("query", "a/b"))
        reject("search_files", search.put("query", "").put("type", "music"))
    }

    private fun fileCall(id: Int, name: String, args: JSONObject): JSONObject {
        val response = call("edit$id")
        response.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
            .getJSONArray("tool_calls").getJSONObject(0).getJSONObject("function")
            .put("name", name).put("arguments", args.toString())
        return response
    }

    private fun lastOutput(body: JSONObject): JSONObject {
        val messages = body.getJSONArray("messages")
        return JSONObject(messages.getJSONObject(messages.length() - 1).getString("content"))
    }

    private fun done() = JSONObject("""{"choices":[{"finish_reason":"stop","message":{"content":"完成"}}]}""")

    @Test fun duplicateWriteReturnsReceiptAndContinues() = runBlocking {
        var calls = 0
        var operations = 0
        val args = JSONObject().put("scope", "workspace").put("path", "notes")
        runAgent("chat", JSONObject("""{"messages":[]}"""), { body ->
            when (++calls) {
                1 -> fileCall(calls, "make_folder", args)
                2 -> {
                    assertEquals("folder_created", lastOutput(body).getString("status"))
                    fileCall(calls, "make_folder", args)
                }
                3 -> {
                    assertEquals("duplicate_call", lastOutput(body).getString("error"))
                    fileCall(calls, "create_text_file", args.put("path", "notes/todo.md").put("content", "任务"))
                }
                else -> {
                    assertEquals("created", lastOutput(body).getString("status"))
                    done()
                }
            }
        }) {
            operations++
            val file = it as DeviceAction.Write
            outcome(if (file is DeviceAction.MakeFolder) "folder_created" else "created", file.path)
        }
        assertEquals(2, operations)
        assertEquals(4, calls)
    }

    @Test fun organizeDownloadsWithFileReceipts() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("downloads").toFile()
        try {
            val root = FileRoot(android.content.ContextWrapper(null), dir, "测试", shared = false)
            root.mkdir("Download")
            root.mkdir("Documents")
            root.create("Download/a.pdf", "a")
            root.create("Download/b.PDF", "b")
            root.create("Download/keep.txt", "保留")
            var step = 0
            fun args(path: String) = JSONObject().put("scope", "device").put("path", path)
            runAgent("chat", JSONObject("""{"messages":[]}"""), { body ->
                when (++step) {
                    1 -> fileCall(step, "search_files", args("Download").put("type", "document").put("query", ".pdf"))
                    2 -> {
                        assertEquals(2, lastOutput(body).getJSONArray("matches").length())
                        fileCall(step, "make_folder", args("Documents/PDF"))
                    }
                    3, 4 -> {
                        assertEquals(if (step == 3) "folder_created" else "moved", lastOutput(body).getString("status"))
                        val name = if (step == 3) "a.pdf" else "b.PDF"
                        fileCall(step, "move_file", args("Download/$name").put("to", "Documents/PDF/$name"))
                    }
                    else -> {
                        assertEquals("moved", lastOutput(body).getString("status"))
                        done()
                    }
                }
            }) { action ->
                assertTrue(AccessMode.FULL.allows(action))
                root.run(action as DeviceAction.Files, null)
            }
            assertEquals(5, step)
            assertEquals("a", File(dir, "Documents/PDF/a.pdf").readText())
            assertEquals("b", File(dir, "Documents/PDF/b.PDF").readText())
            assertEquals(listOf("keep.txt"), File(dir, "Download").list()?.toList())

            // 验证分页、精确总数与局部编辑
            val page = root.list("Documents/PDF", sort = "name", order = "asc", offset = 0, limit = 1)
            assertEquals(2, page.getInt("total"))
            assertEquals(1, page.getInt("returned"))
            assertTrue(page.getBoolean("has_more"))
            assertEquals(1, page.getInt("next_offset"))
            val snap = root.snapshot("Download/keep.txt", text = true)
            val edited = root.edit(snap, "保留", "已更新")
            assertEquals("edited", edited.getString("status"))
            assertEquals("已更新", File(dir, "Download/keep.txt").readText())
        } finally { dir.deleteRecursively() }
    }

    @Test fun deniedStorageForcesTextAndRejectsMoreTools() = runBlocking {
        var calls = 0
        var operations = 0
        val result = runCatching {
            runAgent("chat", JSONObject("""{"messages":[]}"""), { body ->
                if (++calls == 2) {
                    assertEquals("none", body.getString("tool_choice"))
                    assertEquals("no_access", lastOutput(body).getString("error"))
                }
                fileCall(calls, "search_files",
                    JSONObject("""{"scope":"device","path":"","query":"qqmusic","type":"folder"}"""))
            }) { action ->
                operations++
                assertEquals(DeviceAction.FindFiles(Scope.DEVICE, "", "qqmusic", FileKind.FOLDER), action)
                val prompt = ToolPrompt(action, Provider.DEEPSEEK, needsAccess = true)
                prompt.confirm()
                assertFalse(prompt.answer.isCompleted)
                JSONObject().put("error", "no_access")
            }
        }
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
        assertEquals(1, operations)
        assertEquals(2, calls)
    }

    @Test fun stopPreventsNextInference() = runBlocking {
        var calls = 0
        val job = launch {
            runAgent("chat", JSONObject("""{"messages":[]}"""), {
                calls++
                call("first")
            }) {
                cancel()
                JSONObject()
            }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(1, calls)
    }

    @Test fun deniedChangesRequireTextOnly() = runBlocking {
        for (name in listOf("overwrite_text_file", "move_file", "delete_file")) {
            var calls = 0
            val args = JSONObject().put("scope", "workspace").put("path", "check.txt")
            if (name == "overwrite_text_file") args.put("content", "新内容")
            if (name == "move_file") args.put("to", "b.txt")
            runAgent("chat", JSONObject("""{"messages":[]}"""), { body ->
                if (++calls == 1) fileCall(calls, name, args) else {
                    assertEquals("none", body.getString("tool_choice"))
                    assertEquals("permission_denied", lastOutput(body).getString("error"))
                    done()
                }
            }) { action ->
                if (action is DeviceAction.Existing) {
                    val prompt = ToolPrompt(action, Provider.DEEPSEEK)
                    prompt.confirm()
                    assertFalse(prompt.answer.isCompleted)
                }
                JSONObject().put("error", "permission_denied")
            }
            assertEquals(2, calls)
        }
    }

    @Test fun filesAndTextUseOneUserMessage() {
        val note = Attachment.read("笔记.md", "原文".byteInputStream())
        val image = Attachment.read("a.jpeg", byteArrayOf(-1,-40,-1,0).inputStream())
        val pdf = Attachment.read("说明.pdf", "%PDF-1.6".byteInputStream())
        val command = Submission("work","请比较",Provider.OPENAI,"example",files = listOf(note, image)).command()
        assertTrue(command.getString("goal").contains("笔记.md"))
        assertFalse(command.toString().contains("原文"))
        for (api in listOf("chat","responses")) {
            val user = JSONObject().put("role","user").put("content", command.getString("goal"))
            val body = JSONObject().put(if (api == "chat") "messages" else "input", org.json.JSONArray().put(user))
            attachParts(body, api, listOf(note,image,pdf))
            val parts = user.getJSONArray("content")
            assertEquals(4, parts.length())
            assertTrue(parts.getJSONObject(0).getString("text").contains("请比较"))
            assertTrue(parts.getJSONObject(1).getString("text").contains("原文"))
            assertEquals(if (api == "chat") "image_url" else "input_image",parts.getJSONObject(2).getString("type"))
            assertEquals(if (api == "chat") "file" else "input_file",parts.getJSONObject(3).getString("type"))
        }
        assertTrue(runCatching { Attachment.read("../name", "a".byteInputStream()) }.isFailure)
        assertTrue(runCatching { Attachment.read("a", "abc".byteInputStream(), 2) }.isFailure)
        assertTrue(runCatching { Attachment.read("b", byteArrayOf(0).inputStream()) }.isFailure)
    }
}
