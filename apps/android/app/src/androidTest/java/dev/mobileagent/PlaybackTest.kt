package dev.mobileagent

import android.content.Intent
import android.provider.DocumentsContract as Documents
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
        val root = AgentRoot.of(context, home)
        val name = "local-" + java.util.UUID.randomUUID() + ".txt"
        assertEquals("created", root.create(name, "初稿").getString("status"))
        try {
            assertEquals("初稿", AgentRoot.of(context, LocalFolder.default(context)).read(name).getString("text"))
            assertEquals("overwritten", root.overwrite(root.snapshot(name, true), "第二版").getString("status"))
            assertEquals("第二版", home.read(context.contentResolver, name))
        } finally {
            assertEquals("deleted", root.delete(root.snapshot(name, false)).getString("status"))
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
            val resolver = context.contentResolver
            val base = TreeRoot(resolver, selected)
            assertTrue(base.list("").toString().contains("check.txt"))
            assertTrue(base.read("check.txt").getString("text").contains("Suyori"))
            val name = "test-" + java.util.UUID.randomUUID()
            assertEquals("folder_created", base.mkdir(name).getString("status"))
            val dir = selected.children(resolver).single { it.name == name }
            val folderUnderTest = LocalFolder(dir.uri, name, selected)
            val root = TreeRoot(resolver, folderUnderTest)
            runBlocking {
                exerciseRoot(root) { path, bytes ->
                    val uri = folderUnderTest.children(resolver).single { it.name == path }.uri
                    checkNotNull(resolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
                }
            }
            val files = mutableListOf<android.net.Uri>()
            try {
                repeat(201) {
                    files.add(checkNotNull(Documents.createDocument(resolver, dir.uri, "text/plain", "item$it.txt")))
                }
                val listing = root.list("")
                assertTrue(listing.getBoolean("truncated"))
                assertEquals(200, listing.getJSONArray("entries").length())
                val search = runBlocking { root.search("", "item", FileKind.DOCUMENT) }
                assertTrue(search.getBoolean("truncated"))
                assertEquals(100, search.getJSONArray("matches").length())
            } finally {
                files.forEach { assertTrue(Documents.deleteDocument(resolver, it)) }
            }
            // 由测试提供方创建隐藏项，验证列表过滤和非空保护。
            val hidden = checkNotNull(Documents.createDocument(
                resolver, dir.uri, "text/plain", ".keep.txt"))
            try {
                assertTrue(folderUnderTest.children(resolver, hidden = true).single().name.startsWith('.'))
                assertEquals(0, root.list("").getJSONArray("entries").length())
                val error = runCatching { base.snapshot(name, false) }.exceptionOrNull()
                assertEquals("not_empty", (error as? FileError)?.code)
            } finally {
                assertTrue(Documents.deleteDocument(resolver, hidden))
            }
            assertEquals("deleted", base.delete(base.snapshot(name, false)).getString("status"))
        } finally { runner.runOnMainSync { activity.finish() } }
    }
}
