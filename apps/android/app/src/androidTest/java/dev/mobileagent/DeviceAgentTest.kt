package dev.mobileagent

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DeviceAgentTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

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
        for (args in listOf("""{"page":"wifi","intent":"extra"}""","""{"page":"unknown"}""")) {
            assertTrue(runCatching { DeviceAction.parse("open_settings",JSONObject(args)) }.isFailure)
        }
        assertTrue(runCatching { DeviceAction.parse("count_images",JSONObject("""{"days":99}""")) }.isFailure)
    }

    @Test fun maxThreeStepsInSameRequest() = runBlocking {
        var calls = 0
        var operations = 0
        runAgent("chat",JSONObject("""{"messages":[]}"""),{ body ->
            calls++
            if (calls == 4) {
                assertEquals("none",body.getString("tool_choice"))
                assertEquals(6,body.getJSONArray("messages").length())
                JSONObject("""{"choices":[{"finish_reason":"stop","message":{"content":"完成"}}]}""")
            } else {
                val result = call("id$calls")
                val f = result.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
                    .getJSONArray("tool_calls").getJSONObject(0).getJSONObject("function")
                f.put("name","count_images").put("arguments",JSONObject().put("days",calls).toString())
                result
            }
        }, { operations++; JSONObject().put("count",1) })
        assertEquals(3,operations)
        assertEquals(4,calls)
    }

    @Test fun responsesCarriesCallIdAndOnlyAggregate() = runBlocking {
        var count = 0
        runAgent("responses",JSONObject("""{"input":[]}"""),{ body ->
            if (count++ == 0) JSONObject("""{"status":"completed","output":[{"type":"function_call",
                "name":"count_images","call_id":"i","arguments":"{\"days\":7}"}]}""")
            else {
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
                if (count++ == 0) proposal("list_files", "{}")
                else proposal("ask_user", """{"question":"按什么整理？","options":["日期","类型"]}""")
            }, {
                assertEquals(DeviceAction.ListFiles, it)
                JSONObject().put("entries", org.json.JSONArray())
            })
            val saved = engine.execute(JSONObject().put("v",1).put("op","complete")
                .put("id",start.tasks.single().id).put("response",reply)).tasks.single()
            assertEquals(listOf("日期","类型"),saved.options)
            assertFalse(saved.active)
            val next = engine.execute(Submission("work","按大小",Provider.DEEPSEEK,"example",saved.thread).command())
            assertEquals(saved.thread, next.tasks.single().thread)
            assertTrue(checkNotNull(next.request).toString().contains("按什么整理"))
            assertTrue(inspect("chat", proposal("read_text_file", """{"name":"../a.txt"}""")).has("error"))
        } finally { db.delete() }
    }
}
