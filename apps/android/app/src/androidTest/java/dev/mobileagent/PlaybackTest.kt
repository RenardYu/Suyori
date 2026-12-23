package dev.mobileagent

import android.content.Intent
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class PlaybackTest {
    @Test fun chunksArriveBeforeFinishAndBurstDrainsGradually() = runBlocking {
        val stream = WorkStream("chat")
        val texts = mutableListOf<String>()
        val frame = """data: {"choices":[{"delta":{"content":"你好🌤","reasoning_content":"不显示"},"finish_reason":"stop"}]}"""
        assertFalse(stream.receive(1, frame) { texts.add(it) })
        assertEquals(listOf("你好🌤"), texts)
        assertTrue(stream.receive(2, "data: [DONE]") { fail() })
        assertEquals(true, inspect("chat",checkNotNull(stream.response)).getBoolean("done"))
        val playback = Playback(this)
        val target = "你好🌤".repeat(150)
        playback.start(42)
        playback.update(target, final = true)
        delay(80)
        assertTrue(playback.visible.isNotEmpty() && playback.visible.length < target.length)
        assertFalse(playback.visible.last().isHighSurrogate())
        for (i in 1..60) { if (playback.id == null) break; delay(32) }
        assertNull(playback.id)
        assertEquals(target, playback.visible)
    }

    @Test fun defaultWorkspaceIsPrivateAndUsableWithoutPicker() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val home = LocalFolder.default(context)
        assertTrue(home.isDefault)
        assertNull(home.pickerUri)
        val resolver = context.contentResolver
        val name = "local-" + java.util.UUID.randomUUID() + ".txt"
        val create = DeviceAction.CreateFile(name, "初稿")
        assertTrue(runCatching { home.create(resolver, create.copy(name = "../" + name)) }.isFailure)
        assertEquals("created", home.create(resolver, create))
        try {
            assertEquals("exists", home.create(resolver, create))
            assertEquals("初稿", LocalFolder.default(context).read(resolver, name))
            val edit = DeviceAction.Overwrite(name, "第二版")
            assertEquals("overwritten", home.change(resolver, edit, home.review(resolver, edit), null))
            assertEquals("第二版", home.read(resolver, name))
        } finally {
            val delete = DeviceAction.Delete(name)
            assertEquals("deleted", home.change(resolver, delete, home.review(resolver, delete), null))
        }
    }

    @Test fun switchingConversationsDoesNotTransferAccess() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val activity = runner.startActivitySync(Intent(runner.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            lateinit var store: Workspace
            runner.runOnMainSync { store = ViewModelProvider(activity)[Workspace::class.java] }
            for (step in 1..100) {
                if (!store.busy) break
                Thread.sleep(50)
            }
            runner.runOnMainSync {
                val job = Record(1, "saved", "文件", "", "", "", "work", 1, "", null)
                store.open(job)
                val chosen = LocalFolder(android.net.Uri.parse("content://example/folder"), "测试")
                store.navigate(chosen)
                store.setAccess(AccessMode.FULL)
                assertEquals(AccessMode.FULL, store.mode)
                store.open(null)
                assertTrue(store.folder.isDefault)
                assertEquals(AccessMode.ASK, store.mode)
                store.open(job)
                assertEquals(chosen, store.folder)
                store.navigate(null)
                assertTrue(store.folder.isDefault)
            }
        } finally { runner.runOnMainSync { activity.finish() } }
    }

    // 仅在指定的测试模拟器手动选择空白测试目录，不能自动访问真实用户文件。
    @Test fun selectedTestDirectoryRoundTrip() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("folderTest") == "Suyori11")
        val runner = InstrumentationRegistry.getInstrumentation()
        val activity = runner.startActivitySync(Intent(runner.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        var folder: LocalFolder? = null
        try {
            for (step in 1..120) {
                runner.runOnMainSync { folder = ViewModelProvider(activity)[Workspace::class.java].folder }
                if (folder?.title == "Suyori11") break
                Thread.sleep(500)
            }
            val selected = checkNotNull(folder)
            check(selected.title == "Suyori11")
            val context = runner.targetContext
            assertTrue(DeviceAction.ListFiles.execute(context, selected).toString().contains("check.txt"))
            assertTrue(DeviceAction.ReadFile("check.txt").execute(context, selected).getString("text").contains("Suyori"))
            val name = "verified-" + System.currentTimeMillis() + ".txt"
            val create = DeviceAction.CreateFile(name, "已核对")
            assertEquals("created",create.execute(context, selected).getString("status"))
            assertEquals("exists",create.copy(content = "不应覆盖").execute(context, selected).getString("status"))
            assertEquals("已核对",selected.read(context.contentResolver, name))
            // 只改动刚新建的随机文件，不操作用户提供的检查文件。
            val resolver = context.contentResolver
            val edit = DeviceAction.Overwrite(name, "短")
            val review = selected.review(resolver, edit)
            assertEquals("已核对", review.original)
            val stale = selected.review(resolver, DeviceAction.Delete(name))
            assertEquals("overwritten", selected.change(resolver, edit, review, null))
            assertEquals("短", selected.read(resolver, name))
            assertEquals("changed", selected.change(resolver, DeviceAction.Delete(name), stale, null))
            val move = DeviceAction.Move(name)
            val current = selected.review(resolver, move)
            assertEquals("exists", selected.change(resolver, move, current, selected))
            val dir = checkNotNull(android.provider.DocumentsContract.createDocument(resolver, selected.uri,
                android.provider.DocumentsContract.Document.MIME_TYPE_DIR, "test-" + java.util.UUID.randomUUID()))
            val target = LocalFolder(dir, "测试目标", selected)
            assertTrue(runCatching { selected.review(resolver, DeviceAction.Delete(
                selected.children(resolver).single { it.uri == dir }.name)) }.isFailure)
            assertEquals("moved", selected.change(resolver, move, current, target))
            assertEquals("短", target.read(resolver, name))
            val delete = DeviceAction.Delete(name)
            assertEquals("deleted", target.change(resolver, delete, target.review(resolver, delete), null))
            val home = LocalFolder.default(context)
            assertEquals("created", home.create(resolver, create))
            assertEquals("moved", home.change(resolver, move, home.review(resolver, move), target))
            assertEquals("已核对", target.read(resolver, name))
            assertEquals("deleted", target.change(resolver, delete, target.review(resolver, delete), null))
            assertTrue(target.children(resolver).isEmpty())
            assertTrue(android.provider.DocumentsContract.deleteDocument(resolver, dir))
        } finally { runner.runOnMainSync { activity.finish() } }
    }
}
