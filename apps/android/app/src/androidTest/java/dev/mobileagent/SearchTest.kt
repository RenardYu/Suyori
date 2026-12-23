package dev.mobileagent

import android.content.Intent
import java.io.File
import java.nio.file.Files
import androidx.activity.compose.setContent
import androidx.test.platform.app.InstrumentationRegistry
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class SearchTest {
    private val runner get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = runner.targetContext

    @Test fun scopesAndPhotoDateBoundaries() {
        val photos = DeviceAction.FindPhotos(1, 1)
        val period = PhotoPeriod.of(photos, ZoneId.of("Asia/Shanghai"), LocalDate.of(2026, 1, 1))
        assertEquals("2025-12-31", period.label)
        for (mode in AccessMode.entries) {
            assertEquals(mode == AccessMode.FULL, mode.allows(photos))
        }
        for (goal in listOf("看看今天的照片", "查找最近三天的图片", "帮我删除今天的照片", "整理今天新增的照片")) {
            assertFalse(PhotoCount.matches(goal, null))
        }
        assertTrue(PhotoCount.matches("今天有多少张图片", null))
        assertTrue(runCatching { DeviceAction.parse("search_photos",
            JSONObject("""{"days":1,"offset":0,"delete":true}""")) }.isFailure)
    }

    @Test fun privateRootSkipsLinksAndHiddenEntries() = runBlocking {
        val dir = Files.createTempDirectory(context.cacheDir.toPath(), "agent").toFile()
        try {
            val root = FileRoot(context, dir, "测试", shared = false)
            File(dir, ".hidden").writeText("隐藏")
            File(dir, "bad:name").writeText("不能寻址")
            Files.createSymbolicLink(File(dir, "link").toPath(), dir.toPath())
            assertEquals(0, root.list("").getJSONArray("entries").length())
            assertEquals(0, root.search("", "", FileKind.ANY).getJSONArray("matches").length())
            assertFileError("unsupported") { root.read("link/name") }
            Files.delete(File(dir, "link").toPath())
            exerciseRoot(root) { path, bytes -> File(dir, path).writeBytes(bytes) }
            root.mkdir("hidden")
            File(dir, "hidden/.keep").writeText("保留")
            assertFileError("not_empty") { root.snapshot("hidden", false) }
            repeat(201) { File(dir, "item$it.md").createNewFile() }
            val list = root.list("")
            assertTrue(list.getBoolean("truncated"))
            assertEquals(200, list.getJSONArray("entries").length())
            val result = root.search("", "item", FileKind.DOCUMENT)
            assertTrue(result.getBoolean("truncated"))
            assertEquals(100, result.getJSONArray("matches").length())
        } finally {
            Files.deleteIfExists(File(dir, "link").toPath())
            dir.deleteRecursively()
        }
    }

    private fun photoCall() = JSONObject("""{"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[{"id":"photo","type":"function",
                "function":{"name":"search_photos","arguments":"{\"days\":1,\"offset\":0}"}}]}}]}""")

    @Test fun searchEndsTurnWithoutSendingHits() = runBlocking {
        var calls = 0
        runAgent("chat", JSONObject("""{"messages":[]}"""), {
            check(++calls == 1)
            photoCall()
        }) {
            assertEquals(DeviceAction.FindPhotos(1, 0), it)
            JSONObject().put("status", "viewed")
        }
        assertEquals(1, calls)
    }

    // 专用模拟器先拒绝查找，再验证完全访问只跳过第一步，关闭结果不触发删除。
    @Test fun fullAccessStillWaitsForPhotoSelection() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("photoTest") == "Suyori13" &&
            android.os.Build.FINGERPRINT.contains("sdk_phone64") && PhotoCount.available(context))
        var requests = 0
        val store = withContext(Dispatchers.Main) {
            Workspace(context.applicationContext as android.app.Application) { _, _, _, _ ->
                requests++
                photoCall()
            }
        }
        while (store.busy) delay(50)
        assumeTrue(store.configured.isEmpty() && store.active == null)
        try {
            withContext(Dispatchers.Main) {
                check(store.configure { it.save(Provider.DEEPSEEK, UUID.randomUUID().toString()) })
                for (mode in listOf(AccessMode.ASK, AccessMode.FULL)) {
                    store.setAccess(mode)
                    store.input = "帮我找今天的照片"
                    store.send({}, {})
                    withTimeout(5000) { while (store.tool == null) delay(20) }
                    val question = checkNotNull(store.tool)
                    assertEquals(mode == AccessMode.FULL, question.hits is SearchHits.Photos)
                    assertNull(question.system)
                    assertFalse(store.writing)
                    question.answer.complete(false)
                    withTimeout(5000) { while (store.waiting || store.busy) delay(20) }
                    assertTrue(store.tasks.first().text.contains("未删除"))
                }
                assertEquals(2, requests)
            }
        } finally {
            withContext(Dispatchers.Main) { store.configure { it.remove(Provider.DEEPSEEK) } }
        }
    }

    // 只在专用模拟器上显式运行，使用预先导入的测试图片，人工核对系统对话框。
    @Test fun interactivePhotoReview() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("photoTest") == "Suyori13" &&
            android.os.Build.FINGERPRINT.contains("sdk_phone64"))
        val activity = runner.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val store = withContext(Dispatchers.Main) {
            Workspace(activity.application) { _, _, _, _ ->
                photoCall()
            }.also { workspace -> activity.setContent { Home(workspace) } }
        }
        while (store.busy) delay(50)
        assumeTrue(store.configured.isEmpty() && store.tasks.isEmpty())
        try {
            withContext(Dispatchers.Main) {
                check(store.configure { it.save(Provider.DEEPSEEK, UUID.randomUUID().toString()) })
                store.input = "帮我删除今天的照片"
                store.send({}, {})
            }
            withTimeout(150000) {
                while (store.busy || store.waiting) delay(100)
            }
            assertTrue(store.tasks.first().text.contains("移到系统回收站"))
        } finally {
            withContext(Dispatchers.Main) {
                store.configure { it.remove(Provider.DEEPSEEK) }
                activity.finish()
            }
        }
    }
}

private inline fun assertFileError(code: String, block: () -> Unit) {
    val failure = runCatching(block).exceptionOrNull()
    assertEquals(failure.toString(), code, (failure as? FileError)?.code)
}

// 两种根目录共用同一组协议断言，仅在新建的测试目录内操作。
internal suspend fun exerciseRoot(root: AgentRoot, write: (String, ByteArray) -> Unit) {
    fun remove(path: String) = assertEquals("deleted", root.delete(root.snapshot(path, false)).getString("status"))
    val file = "notes/todo.txt"
    assertEquals("folder_created", root.mkdir("notes").getString("status"))
    assertEquals("created", root.create(file, "初稿").getString("status"))
    assertEquals("exists", root.create(file, "重复").getString("error"))
    assertEquals("初稿", root.read(file).getString("text"))
    assertFileError("unsupported") { root.list(file) }
    assertFileError("unsupported") { root.read("notes") }
    assertFileError("not_found") { root.read("missing.txt") }
    assertFileError("not_empty") { root.snapshot("notes", false) }
    assertFileError("invalid") { root.run(DeviceAction.Move(Scope.WORKSPACE, "notes", "notes/sub"), null) }
    val entry = root.list("notes").getJSONArray("entries").getJSONObject(0)
    assertEquals("todo.txt", entry.getString("name"))
    assertTrue(entry.getString("modified").matches(Regex("""[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}""")))
    val found = root.search("", "TODO", FileKind.DOCUMENT)
    assertEquals("files", found.getString("source"))
    assertEquals(file, found.getJSONArray("matches").getJSONObject(0).getString("path"))
    assertEquals(0, root.search("", "todo", FileKind.AUDIO).getJSONArray("matches").length())
    assertEquals(1, root.search("", "", FileKind.FOLDER).getJSONArray("matches").length())
    val old = root.snapshot(file, true)
    val stale = root.snapshot(file, false)
    assertEquals("overwritten", root.overwrite(old, "短").getString("status"))
    assertEquals("changed", root.overwrite(old, "重写").getString("error"))
    assertEquals("changed", root.delete(stale).getString("error"))
    assertEquals("短", root.read(file).getString("text"))
    root.create("todo.txt", "保留")
    assertEquals("exists", root.move(file, "todo.txt").getString("error"))
    assertEquals("保留", root.read("todo.txt").getString("text"))
    remove("todo.txt")
    val moved = root.move(file, "todo.txt")
    assertEquals("moved", moved.getString("status"))
    assertEquals("todo.txt", moved.getString("to"))
    remove("notes")
    val prefix = "x".repeat(65535)
    write("todo.txt", (prefix + "你").toByteArray())
    val read = root.read("todo.txt")
    assertEquals(prefix, read.getString("text"))
    assertTrue(read.getBoolean("truncated"))
    assertEquals(65538, read.getInt("size"))
    write("todo.txt", byteArrayOf(0))
    assertFileError("not_text") { root.read("todo.txt") }
    remove("todo.txt")
}
