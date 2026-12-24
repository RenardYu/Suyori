package dev.mobileagent

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection
import org.json.JSONArray
import org.json.JSONObject

internal object WebTools {
    private const val MAX_HTML_BYTES = 1024 * 1024

    // 严格校验公网 HTTPS 且解析 DNS 拦截私网/回环/链路本地 IP，防 SSRF。
    fun checkPublicHttps(rawUrl: String): URL {
        val url = URL(rawUrl.trim())
        require(url.protocol.equals("https", ignoreCase = true)) { "仅支持 HTTPS" }
        val host = url.host.lowercase()
        require(host.isNotEmpty() && '.' in host && host != "localhost" && !host.endsWith(".local") && !host.endsWith(".internal")) {
            "禁止访问内网或本地地址"
        }
        val addrs = InetAddress.getAllByName(host)
        require(addrs.isNotEmpty()) { "无法解析域名" }
        for (addr in addrs) {
            if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
                addr.isSiteLocalAddress || addr.isMulticastAddress
            ) {
                throw SecurityException("禁止访问私网地址")
            }
            val b = addr.address
            if (b.size == 4) {
                val b0 = b[0].toInt() and 0xFF
                val b1 = b[1].toInt() and 0xFF
                // 拦截 CGNAT 100.64.0.0/10 与云元数据 169.254.x.x
                if ((b0 == 100 && b1 in 64..127) || (b0 == 169 && b1 == 254)) {
                    throw SecurityException("禁止访问保留网段")
                }
            }
        }
        return url
    }

    private fun readTextBody(http: HttpsURLConnection, cap: Int): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16384)
        var total = 0
        http.inputStream.use { input ->
            while (total < cap) {
                val n = input.read(buf, 0, minOf(buf.size, cap - total))
                if (n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
        }
        return out.toString("UTF-8")
    }

    fun webFetch(rawUrl: String, maxChars: Int): JSONObject {
        val url = try { checkPublicHttps(rawUrl) } catch (_: Exception) {
            return JSONObject().put("error", "blocked_url")
        }
        val http = url.openConnection() as HttpsURLConnection
        return try {
            http.instanceFollowRedirects = false
            http.connectTimeout = 15000
            http.readTimeout = 20000
            http.setRequestProperty("User-Agent", "Suyori/0.1 (Mobile Agent)")
            val code = http.responseCode
            if (code in 300..399) {
                return JSONObject().put("error", "redirect_blocked").put("status", code)
            }
            if (code != 200) {
                return JSONObject().put("error", "http_$code").put("status", code)
            }
            val raw = readTextBody(http, MAX_HTML_BYTES)
            val ct = http.contentType.orEmpty().lowercase()
            val title = Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                .find(raw)?.groupValues?.get(1)?.let(::decodeHtmlEntities)?.trim().orEmpty()
            val extracted = if (ct.contains("html") || raw.contains("<html", true)) htmlToReadable(raw) else raw.trim()
            val limit = maxChars.coerceIn(500, 24000)
            val truncated = extracted.length > limit
            val text = if (truncated) extracted.take(limit) else extracted
            JSONObject()
                .put("url", rawUrl)
                .put("title", title)
                .put("truncated", truncated)
                .put("total_chars", extracted.length)
                .put("text", text)
        } catch (_: Exception) {
            JSONObject().put("error", "network_error")
        } finally {
            http.disconnect()
        }
    }

    fun webSearch(query: String, limit: Int): JSONObject {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val url = URL("https://html.duckduckgo.com/html/?q=$encoded")
        val http = url.openConnection() as HttpsURLConnection
        return try {
            http.instanceFollowRedirects = false
            http.connectTimeout = 15000
            http.readTimeout = 20000
            http.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) Suyori/0.1")
            val code = http.responseCode
            if (code != 200) return JSONObject().put("error", "http_$code")
            val html = readTextBody(http, 512 * 1024)
            val results = JSONArray()
            val linkRx = Regex(
                """<a[^>]*class="[^"]*result__a[^"]*"[^>]*href="([^"]+)"[^>]*>(.*?)</a>""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
            )
            val snippetRx = Regex(
                """class="[^"]*result__snippet[^"]*"[^>]*>(.*?)</(?:a|div|span)>""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
            )
            val snippets = snippetRx.findAll(html).map { decodeHtmlEntities(stripTags(it.groupValues[1])).trim() }.toList()
            linkRx.findAll(html).take(limit.coerceIn(1, 10)).forEachIndexed { idx, m ->
                val href = decodeDuckDuckGoUrl(decodeHtmlEntities(m.groupValues[1]))
                val title = decodeHtmlEntities(stripTags(m.groupValues[2])).trim()
                if (title.isNotEmpty() && href.startsWith("https://")) {
                    results.put(
                        JSONObject()
                            .put("title", title)
                            .put("url", href)
                            .put("snippet", snippets.getOrElse(idx) { "" })
                    )
                }
            }
            JSONObject().put("query", query).put("count", results.length()).put("results", results)
        } catch (_: Exception) {
            JSONObject().put("error", "search_unavailable")
        } finally {
            http.disconnect()
        }
    }

    fun mcpRpc(rawUrl: String, bearerToken: String?, payload: JSONObject): JSONObject {
        val url = try { checkPublicHttps(rawUrl) } catch (_: Exception) {
            return JSONObject().put("error", "blocked_url")
        }
        val http = url.openConnection() as HttpsURLConnection
        return try {
            http.instanceFollowRedirects = false
            http.connectTimeout = 15000
            http.readTimeout = 30000
            http.requestMethod = "POST"
            http.doOutput = true
            http.setRequestProperty("Content-Type", "application/json")
            http.setRequestProperty("Accept", "application/json, text/event-stream")
            if (!bearerToken.isNullOrBlank()) {
                http.setRequestProperty("Authorization", "Bearer $bearerToken")
            }
            http.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val code = http.responseCode
            if (code !in 200..299) return JSONObject().put("error", "mcp_http_$code")
            val body = readTextBody(http, 256 * 1024).trim()
            // 兼容 Streamable HTTP 直接 JSON 或 SSE data: 行返回
            val jsonLine = if (body.startsWith("{")) body
            else body.lines().lastOrNull { it.startsWith("data:") }?.removePrefix("data:")?.trim().orEmpty()
            if (jsonLine.isEmpty()) return JSONObject().put("error", "mcp_empty_response")
            JSONObject(jsonLine)
        } catch (_: Exception) {
            JSONObject().put("error", "mcp_network_error")
        } finally {
            http.disconnect()
        }
    }

    private fun decodeDuckDuckGoUrl(raw: String): String {
        val uddg = Regex("""[?&]uddg=([^&]+)""").find(raw)?.groupValues?.get(1)
        return if (uddg != null) runCatching { java.net.URLDecoder.decode(uddg, "UTF-8") }.getOrDefault(raw)
        else if (raw.startsWith("//")) "https:$raw" else raw
    }

    private fun stripTags(html: String) = html.replace(Regex("<[^>]+>"), " ")

    private fun decodeHtmlEntities(s: String): String = s
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&nbsp;", " ")

    private fun htmlToReadable(html: String): String {
        var s = html
        for (tag in listOf("script", "style", "noscript", "svg", "nav", "footer", "header")) {
            s = s.replace(Regex("<$tag[^>]*>.*?</$tag>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), " ")
        }
        s = s.replace(Regex("</(p|div|li|tr|h[1-6]|br|article|section)[^>]*>", RegexOption.IGNORE_CASE), "\n")
        s = stripTags(s)
        s = decodeHtmlEntities(s)
        return s.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
    }
}
