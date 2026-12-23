package dev.mobileagent

import android.content.Intent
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
            assertEquals(mode == AccessMode.FULL, mode.allows(DeviceAction.FindFiles(".txt")))
            assertFalse(mode.allows(DeviceAction.Delete("a.txt")))
        }
        for (goal in listOf("看看今天的照片", "查找最近三天的图片", "帮我删除今天的照片", "整理今天新增的照片")) {
            assertFalse(PhotoCount.matches(goal, null))
        }
        assertTrue(PhotoCount.matches("今天有多少张图片", null))
        assertTrue(runCatching { DeviceAction.parse("search_photos",
            JSONObject("""{"days":1,"offset":0,"delete":true}""")) }.isFailure)
    }

    @Test fun searchOnlyDeletesReviewedUnchangedItem() = runBlocking {
        val resolver = context.contentResolver
        val folder = LocalFolder.default(context)
        val key = UUID.randomUUID().toString()
        val name = "$key.txt"
        val delete = DeviceAction.Delete(name)
        assertEquals("created", folder.create(resolver, DeviceAction.CreateFile(name, "旧")))
        try {
            val hits = folder.findFiles(resolver, key.uppercase())
            val prompt = ToolPrompt(DeviceAction.FindFiles(key), Provider.OPENAI, hits)
            assertEquals(1, hits.size)
            assertEquals(name, hits.items.single().entry.name)
            prompt.choose(setOf(2))
            assertFalse(prompt.answer.isCompleted)
            prompt.choose(setOf(0))
            prompt.choose(emptySet())
            assertTrue(prompt.answer.await())
            assertEquals(setOf(0), prompt.selected)
            assertEquals("旧", folder.read(resolver, name))
            val overwrite = DeviceAction.Overwrite(name, "新内容")
            assertEquals("overwritten", folder.change(resolver, overwrite, folder.review(resolver, overwrite), null))
            assertEquals("changed", folder.change(resolver, delete, hits.items.single(), null))
            assertEquals("新内容", folder.read(resolver, name))
        } finally {
            assertEquals("deleted", folder.change(resolver, delete, folder.review(resolver, delete), null))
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
