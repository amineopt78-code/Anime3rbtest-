package com.amine.anime3rbtest

import org.jsoup.Jsoup
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

data class PageInspection(
    val finalUrl: String,
    val title: String,
    val description: String,
    val iframeUrls: List<String>,
    val message: String
)

object Anime3rbPageInspector {
    private fun isAnime3rbHost(host: String?): Boolean {
        val value = host?.lowercase().orEmpty()
        return value == "anime3rb.com" || value == "www.anime3rb.com" ||
            value.endsWith(".anime3rb.com")
    }

    fun inspect(rawUrl: String): PageInspection {
        val initial = URI(rawUrl.trim())
        require(initial.scheme.equals("https", true) && isAnime3rbHost(initial.host)) {
            "أدخل رابط HTTPS من anime3rb.com فقط."
        }

        var current = URL(initial.toString())
        var connection: HttpURLConnection? = null
        try {
            var html = ""
            for (attempt in 0..3) {
                connection = (current.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 12000
                    readTimeout = 15000
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
                    setRequestProperty("Accept", "text/html,application/xhtml+xml")
                }
                val code = connection!!.responseCode
                if (code in 300..399) {
                    val location = connection!!.getHeaderField("Location")
                        ?: error("الصفحة أعادت تحويلًا بلا عنوان.")
                    val next = URL(current, location)
                    require(next.protocol.equals("https", true) && isAnime3rbHost(next.host)) {
                        "تم إيقاف تحويل خارج نطاق anime3rb.com."
                    }
                    connection!!.disconnect()
                    connection = null
                    current = next
                    if (attempt == 3) error("تجاوزت الصفحة الحد المسموح للتحويلات.")
                    continue
                }
                require(code == HttpURLConnection.HTTP_OK) {
                    "تعذّر تحميل الصفحة (HTTP $code)."
                }
                html = connection!!.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                require(html.length <= 2_000_000) { "حجم صفحة HTML أكبر من الحد التجريبي." }
                break
            }
            require(html.isNotBlank()) { "لم تصل استجابة HTML صالحة من الصفحة." }
            val document = Jsoup.parse(html, current.toString())
            val title = document.selectFirst("meta[property=og:title]")?.attr("content")
                ?.takeIf { it.isNotBlank() } ?: document.title().ifBlank { "بدون عنوان" }
            val description = document.selectFirst("meta[name=description]")?.attr("content")
                ?.takeIf { it.isNotBlank() }
                ?: document.selectFirst("meta[property=og:description]")?.attr("content").orEmpty()
            val frames = document.select("iframe[src], iframe[data-src]")
                .mapNotNull { element ->
                    val value = element.attr("src").ifBlank { element.attr("data-src") }
                    runCatching { URI(current.toString()).resolve(value).toString() }.getOrNull()
                }
                .filter { runCatching { URI(it).scheme == "https" }.getOrDefault(false) }
                .distinct()
                .take(12)

            return PageInspection(
                finalUrl = current.toString(),
                title = title,
                description = description,
                iframeUrls = frames,
                message = if (frames.isEmpty()) {
                    "تم تحميل الصفحة، لكن لم نعثر على روابط iframe ظاهرة في HTML."
                } else {
                    "تم تحميل الصفحة والعثور على ${frames.size} إطار تضمين."
                }
            )
        } finally {
            connection?.disconnect()
        }
    }
}
