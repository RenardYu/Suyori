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
                if (folder != null) break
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
        } finally { runner.runOnMainSync { activity.finish() } }
    }
}
