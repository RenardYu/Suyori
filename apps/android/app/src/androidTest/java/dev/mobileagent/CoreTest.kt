package dev.mobileagent

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class CoreTest {
    @Test
    fun emptyModelCannotCreateWorkAcrossJni() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = File.createTempFile("review-", ".sqlite", context.cacheDir)
        fun run(op: String, data: JSONObject = JSONObject()): JSONObject {
            data.put("v", 1).put("op", op)
            return JSONObject(checkNotNull(Core.call(db.path, data.toString())))
        }
        try {
            val goal = "出行：车票、背包 🎒"
            assertTrue(run("start", JSONObject().put("goal", goal).put("model", "")).has("error"))
            assertEquals(0, run("list").getJSONArray("tasks").length())
        } finally {
            db.delete()
        }
    }
}

class ProfilesTest {
    @Test
    fun privateProfilesSurviveReopenAndRejectSwappedCiphertext() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "test-" + java.util.UUID.randomUUID()
        val prefs = context.getSharedPreferences(name, 0)
        val a = Provider.OPENAI
        val b = Provider.DEEPSEEK
        val value = java.util.UUID.randomUUID().toString()
        try {
            val profiles = Profiles(context, name)
            profiles.save(a, value)
            profiles.save(b, java.util.UUID.randomUUID().toString())
            assertEquals(b, Profiles(context, name).selected)
            profiles.select(a)
            assertEquals(a.defaultModel, profiles.model(a))
            profiles.save(a, "", "gpt-test")
            assertEquals("gpt-test", Profiles(context, name).model(a))
            assertEquals(b.defaultModel, profiles.model(b))
            assertEquals(value, Profiles(context, name).read(a))
            val encrypted = prefs.getString(a.id, null)
            assertTrue(encrypted != null && !encrypted.contains(value))
            prefs.edit().putString(b.id, encrypted).commit()
            assertTrue(runCatching { profiles.read(b) }.isFailure)
            profiles.remove(b)
            assertEquals(a, profiles.selected)
            profiles.remove(a)
            assertEquals(a.defaultModel, profiles.model(a))
            assertTrue(profiles.selected == null && !profiles.has(a))
        } finally {
            context.deleteSharedPreferences(name)
            java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(name) }
        }
    }
}

class ModelCatalogTest {
    @Test
    fun pagesStayOnProviderAndFilterUnsuitableModels() = kotlinx.coroutines.runBlocking {
        var calls = 0
        val models = fetchModels(Provider.OPENAI) { url ->
            assertEquals("api.openai.com", url.host)
            assertEquals("/v1/models", url.path)
            if (calls++ == 0) {
                JSONObject("""{"data":[{"id":"gpt-live-1.2"},{"id":"gpt-a"},{"id":"text-embedding-3"},{"id":"gpt-a"}],
                    "has_more":true,"last_id":"a&b"}""")
            } else {
                assertTrue(url.query.contains("after=a%26b"))
                JSONObject("""{"data":[{"id":"gpt-5.4-mini"},{"id":"a b"},{"id":"whisper-1"}]}""")
            }
        }
        assertEquals(listOf("gpt-5.4-mini", "gpt-a"), models)
        val deep = fetchModels(Provider.DEEPSEEK) { url ->
            assertEquals("https://api.deepseek.com/models", url.toString())
            JSONObject("""{"data":[{"id":"deepseek-flash"},{"id":"other","output_modalities":["image"]}]}""")
        }
        assertEquals(listOf("deepseek-flash"), deep)
        assertTrue(runCatching {
            fetchModels(Provider.OPENAI) { JSONObject("""{"data":[],"has_more":true,"last_id":"loop"}""") }
        }.isFailure)
    }
}

class ProtocolTest {
    @Test
    fun solHttpFailureSurvivesReopenViaJni() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = File.createTempFile("protocol-", ".sqlite", context.cacheDir)
        fun call(input: String) = JSONObject(checkNotNull(Core.call(db.path, input)))
        try {
            val start = call("""{"v":1,"op":"start","grant":"once","provider":"openai","model":"gpt-6.2-sol","goal":"你好"}""")
            assertEquals("responses", start.getString("api"))
            assertEquals(false, start.getJSONObject("request").getBoolean("store"))
            call("""{"v":1,"op":"complete","id":1,"response":null,"failure":{"kind":"http","status":400,"reason":"reasoning"}}""")
            val task = call("""{"v":1,"op":"list"}""").getJSONArray("tasks").getJSONObject(0)
            assertEquals("failed", task.getString("status"))
            assertTrue(task.getString("failure").contains("HTTP 400"))
        } finally {
            db.delete()
        }
    }

    @Test
    fun solRoutesToOpenAIAndNeverToDeepSeek() {
        assertEquals("https://api.openai.com/v1/responses", Provider.OPENAI.taskUrl("responses"))
        assertTrue(runCatching { Provider.DEEPSEEK.taskUrl("responses") }.isFailure)
        assertEquals(Provider.DEEPSEEK.endpoint, Provider.DEEPSEEK.taskUrl("chat"))
        val detail = """{"error":{"message":"function tools conflict with reasoning_effort"}}"""
        assertEquals("reasoning", ServiceError.fromBody(400, detail.toByteArray()).reason)
        assertTrue(ServiceError.fromBody(400, "untrusted".toByteArray()).reason == null)
    }
}

class AccessTest {
    @Test
    fun allModesSendOnceWithoutApprovingChanges() = kotlinx.coroutines.runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = File.createTempFile("send-", ".sqlite", context.cacheDir)
        val engine = Engine(db.path)
        try {
            for (mode in AccessMode.entries) {
                val provider = Provider.OPENAI
                assertFalse(mode.allows(DeviceAction.Delete(Scope.WORKSPACE, "a")))
                for (kind in listOf("chat", "work")) {
                    val cmd = Submission(kind, "测试", provider, "example").command()
                    assertEquals("once", cmd.getString("grant"))
                    val snapshot = engine.execute(cmd)
                    assertEquals("planning", snapshot.tasks.first().status)
                    assertTrue(checkNotNull(snapshot.request).optBoolean("stream"))
                    assertEquals(kind == "work", snapshot.request.has("tools"))
                    val id = snapshot.tasks.first().id
                    val action = JSONObject().put("v", 1).put("id", id)
                    assertTrue(engine.execute(action.put("op", "approve")).error != null)
                    engine.execute(action.put("op", "cancel"))
                }
            }
        } finally {
            db.delete()
        }
    }

    @Test
    fun approvalsOnlyCoverTheChosenActions() {
        for (mode in AccessMode.entries) {
            val full = mode == AccessMode.FULL
            for (scope in Scope.entries) {
                val browse = full || (mode == AccessMode.ASSISTED && scope == Scope.WORKSPACE)
                assertEquals(browse, mode.allows(DeviceAction.ListFiles(scope, "")))
                assertEquals(browse, mode.allows(DeviceAction.FindFiles(scope, "", "", FileKind.ANY)))
                assertEquals(full, mode.allows(DeviceAction.ReadFile(scope, "a")))
                assertEquals(full, mode.allows(DeviceAction.CreateFile(scope, "a", "b")))
                assertEquals(full, mode.allows(DeviceAction.MakeFolder(scope, "a")))
                assertEquals(full, mode.allows(DeviceAction.Move(scope, "a", "b")))
                assertFalse(mode.allows(DeviceAction.Overwrite(scope, "a", "b")))
                assertFalse(mode.allows(DeviceAction.Delete(scope, "a")))
            }
            assertEquals(full, mode.allows(DeviceAction.FindPhotos(1, 0)))
            assertFalse(mode.allows(DeviceAction.Images(1)))
            assertFalse(mode.allows(DeviceAction.Battery))
            assertFalse(mode.allows(DeviceAction.Storage))
            DeviceAction.Page.entries.forEach { assertFalse(mode.allows(DeviceAction.Open(it))) }
        }
    }

    @Test
    fun framesPreserveUnicodeAndOrder() = kotlinx.coroutines.runBlocking {
        val frames = mutableListOf<String>()
        val input = "data: 你好\r\n\r\ndata: [DONE]\n\n".byteInputStream()
        readEvents(input) { seq, text -> frames.add(text.trim()); seq == 2 }
        assertEquals(listOf("data: 你好", "data: [DONE]"), frames)
    }
}

class StreamTest {
    @Test
    fun chatPreviewAndFinalReplyAcrossJni() = kotlinx.coroutines.runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = File.createTempFile("chat-", ".sqlite", context.cacheDir)
        try {
            val engine = Engine(db.path)
            val request = JSONObject("""{"op":"start","v":1,"goal":"问","kind":"chat","grant":"once","stream":true,"model":"example"}""")
            val id = engine.execute(request).tasks.single().id
            val event = """data: {"choices":[{"delta":{"content":"答 🌤"},"finish_reason":"stop"}]}"""
            assertEquals("答 🌤", engine.receive(id, 1, event).preview)
            assertTrue(engine.receive(id, 2, "data: [DONE]").finished)
            val reply = Engine(db.path).execute(JSONObject("""{"v":1,"op":"list"}""")).tasks.single()
            assertEquals("答 🌤", reply.text)
            assertEquals("已回复", reply.label)
        } finally {
            db.delete()
        }
    }
}

class ConversationTest {
    @Test
    fun followUpAfterReopenAndNewChat() = kotlinx.coroutines.runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = File.createTempFile("conversation-", ".sqlite", context.cacheDir)
        try {
            val first = Submission("chat", "我的城市是成都", Provider.DEEPSEEK, "example")
            val start = Engine(db.path).execute(first.command()).tasks.single()
            val engine = Engine(db.path)
            val event = """data: {"choices":[{"delta":{"content":"记住了"},"finish_reason":"stop"}]}"""
            engine.receive(start.id, 1, event)
            assertTrue(engine.receive(start.id, 2, "data: [DONE]").finished)
            val next = Submission("chat", "哪里？", Provider.DEEPSEEK, "example", start.thread)
            val follow = Engine(db.path).execute(next.command())
            val latest = follow.tasks.single()
            assertEquals(start.thread, latest.thread)
            assertEquals(start.goal, latest.title)
            val messages = checkNotNull(follow.request).getJSONArray("messages")
            assertEquals(3, messages.length())
            assertEquals("记住了", messages.getJSONObject(1).getString("content"))
            val page = engine.execute(JSONObject().put("v", 1).put("op", "history")
                .put("thread", latest.thread).put("before", latest.id))
            assertEquals(start.id, page.tasks.single().id)
            engine.execute(JSONObject().put("v", 1).put("op", "cancel").put("id", latest.id))
            val fresh = engine.execute(first.command())
            assertEquals(2, fresh.tasks.size)
            assertEquals(1, checkNotNull(fresh.request).getJSONArray("messages").length())
        } finally {
            db.delete()
        }
    }
}
