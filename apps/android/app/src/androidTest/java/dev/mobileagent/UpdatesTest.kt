package dev.mobileagent

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UpdatesTest {
    private fun row(code: Int, tag: String = "v0.1.0-preview.$code") =
        JSONObject().put("tag_name", tag).put("draft", false)
            .put("html_url", "https://example.invalid/")
            .put("assets", JSONArray().put(JSONObject().put("state", "uploaded").put("size", 123)
                .put("name", "suyori-0.1.0-$code-android-debug.apk")))

    @Test fun checksApksAndUsesNumericBuildOrderIncludingPreviews() {
        val rows = JSONArray().put(row(9)).put(row(11)).put(row(8)).put(row(99).put("draft", true))
            .put(row(22, "v0.1.0-preview.21")).put(row(88, "v0.1.0/../../other"))
            .put(row(66).put("assets", JSONArray()))
        assertEquals(Release("v0.1.0-preview.11", 11), latestAndroid(rows))
        assertEquals("https://github.com/RenardYu/Suyori/releases/tag/v0.1.0-preview.11",
            latestAndroid(rows)?.page)
        val legacy = JSONArray(rows.toString().replace("suyori-", "mobile-agent-"))
        assertNull(latestAndroid(legacy))
        assertEquals(12, latestAndroid(rows.put(row(12, "v0.1.0")))?.code)
        assertNull(latestAndroid(JSONArray().put(row(23, "v0.2.0"))))
    }

    @Test fun cacheSurvivesReopenAndManualCheckNeverOffersDowngrade() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = UUID.randomUUID().toString()
        val prefs = context.getSharedPreferences(name, 0)
        val next = BuildConfig.VERSION_CODE + 1
        var calls = 0
        try {
            val first = Updates(prefs) { calls++; Release("v0.1.0-preview.$next", next) }
            first.checkNow(now = 1000)
            assertEquals(next, first.newer?.code)
            val reopened = Updates(prefs) { calls++; error("断网") }
            reopened.checkNow(now = 2000)
            assertEquals(1, calls)
            reopened.checkNow(now = 86_401_000L)
            assertEquals(2, calls)
            assertEquals(next, reopened.newer?.code)
            assertTrue(reopened.message.contains("无法检查"))
            val older = Updates(prefs) { calls++; Release("v0.1.0-preview.8", 8) }
            older.checkNow(manual = true)
            assertEquals(3, calls)
            assertNull(older.newer)
            assertTrue(older.message.contains("高于"))
        } finally {
            context.deleteSharedPreferences(name)
        }
    }
}
