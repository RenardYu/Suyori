package dev.mobileagent

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray

internal const val releasesPage = "https://github.com/RenardYu/Suyori/releases"
private const val releasesApi = "https://api.github.com/repos/RenardYu/Suyori/releases?per_page=30"
private const val day = 86_400_000L
private val tagPattern = Regex("""v([0-9]+\.[0-9]+\.[0-9]+)(?:-preview\.([0-9]+))?""")
private val apkPattern = Regex("""suyori-([0-9]+\.[0-9]+\.[0-9]+)-([0-9]+)-android-debug\.apk""")

internal data class Release(val tag: String, val code: Int) {
    val page get() = "$releasesPage/tag/$tag"
    val label get() = "${tag.substringBefore('-')} · 构建 $code"
}

// GitHub 的 latest 忽略预发布。按可安装的 APK 构建号比较，跳转地址只由固定仓库和已校验的标签生成。
internal fun latestAndroid(rows: JSONArray): Release? {
    var best: Release? = null
    for (i in 0 until rows.length()) {
        val row = rows.optJSONObject(i) ?: continue
        if (row.optBoolean("draft", true)) continue
        val tag = row.optString("tag_name")
        val match = tagPattern.matchEntire(tag) ?: continue
        val assets = row.optJSONArray("assets") ?: continue
        for (j in 0 until assets.length()) {
            val asset = assets.optJSONObject(j) ?: continue
            if (asset.optString("state") != "uploaded" || asset.optLong("size") <= 0) continue
            val apk = apkPattern.matchEntire(asset.optString("name")) ?: continue
            if (apk.groupValues[1] != match.groupValues[1]) continue
            val build = apk.groupValues[2].toIntOrNull() ?: continue
            val preview = match.groupValues[2]
            if (preview.isNotEmpty() && preview != build.toString()) continue
            if (build > (best?.code ?: 0)) best = Release(tag, build)
        }
    }
    return best
}

private fun fetchRelease(): Release? {
    // 公开版本检查独立于模型传输，不能附带密钥、用户输入或设备数据。
    val connection = URL(releasesApi).openConnection() as HttpsURLConnection
    try {
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = 6000
        connection.readTimeout = 8000
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        connection.setRequestProperty("User-Agent", "Suyori-update-check")
        check(connection.responseCode == 200)
        val bytes = ByteArray(1024 * 1024 + 1)
        var size = 0
        connection.inputStream.use { input ->
            while (size < bytes.size) {
                val n = input.read(bytes, size, bytes.size - size)
                if (n < 0) break
                size += n
            }
        }
        check(size < bytes.size)
        return latestAndroid(JSONArray(String(bytes, 0, size, Charsets.UTF_8)))
    } finally {
        connection.disconnect()
    }
}

internal class Updates(private val prefs: SharedPreferences, private val load: () -> Release? = ::fetchRelease) {
    private var release by mutableStateOf(prefs.getString("tag", null)?.takeIf(tagPattern::matches)
        ?.let { Release(it, prefs.getInt("code", 0)) })
    val newer get() = release?.takeIf { it.code > BuildConfig.VERSION_CODE }
    var checking by mutableStateOf(false)
        private set
    private var failed by mutableStateOf(prefs.getBoolean("failed", false))
    val message get() = when {
        checking -> "正在检查更新…"
        failed -> "暂时无法检查更新，可以直接查看 GitHub。"
        newer != null -> "发现新版本 ${newer?.label}"
        release == null -> "GitHub 暂无 Suyori 安装包。"
        release!!.code < BuildConfig.VERSION_CODE -> "本机版本高于 GitHub 已发布版本。"
        else -> "已是最新版本。"
    }

    suspend fun checkNow(manual: Boolean = false, now: Long = System.currentTimeMillis()) {
        val age = now - prefs.getLong("attempt", 0L)
        if (checking || (!manual && prefs.contains("attempt") && age in 0 until day)) return
        checking = true
        prefs.edit().putLong("attempt", now).putBoolean("failed", true).apply()
        try {
            release = withContext(Dispatchers.IO) { load() }
            prefs.edit().putString("tag", release?.tag).putInt("code", release?.code ?: 0).putBoolean("failed", false).apply()
            failed = false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        } finally {
            checking = false
        }
    }
}
