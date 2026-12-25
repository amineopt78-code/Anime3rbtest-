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

    private val iframeAttributes = listOf(
        "src", "data-src", "data-lazy-src", "data-url", "data-embed", "data-iframe"
    )

    private fun resolveHttps(baseUrl: String, rawValue: String): String? {
        val value = rawValue.trim()
        if (value.isBlank() || value.startsWith("javascript:", true) ||
            value.startsWith("data:", true) || value.startsWith("#")
        ) return null

        return runCatching {
            val resolved = URI(baseUrl).resolve(value)
            if (resolved.scheme.equals("https", true) && !resolved.host.isNullOrBlank()) {
                resolved.toString()
            } else null
        }.getOrNull()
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
                    setRequestProperty(
                        "User-Agent",
                        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"
                    )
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
                require(html.length <= 2_000_000) {
                    "حجم صفحة HTML أكبر من الحد التجريبي."
                }
                break
            }

            require(html.isNotBlank()) { "لم تصل استجابة HTML صالحة من الصفحة." }
            val document = Jsoup.parse(html, current.toString())
            val title = document.selectFirst("meta[property=og:title]")?.attr("content")
                ?.takeIf { it.isNotBlank() } ?: document.title().ifBlank { "بدون عنوان" }
            val description = document.selectFirst("meta[name=description]")?.attr("content")
                ?.takeIf { it.isNotBlank() }
                ?: document.selectFirst("meta[property=og:description]")?.attr("content").orEmpty()

            // Read ordinary iframe elements and common lazy-loading attributes.
            // This does not execute page scripts or bypass access controls.
            val frames = document.select("iframe, [data-iframe]")
                .flatMap { element ->
                    iframeAttributes.mapNotNull { attribute ->
                        if (element.hasAttr(attribute)) {
                            resolveHttps(current.toString(), element.attr(attribute))
                        } else null
                    }
                }
                .distinct()
                .take(12)

            val message = when {
                frames.isNotEmpty() ->
                    "تم تحميل الصفحة والعثور على ${frames.size} رابط إطار (بما فيها سمات التحميل الكسول)."
                document.select("script").isNotEmpty() ->
                    "تم تحميل HTML والعثور على العنوان، لكن لا توجد روابط iframe ثابتة. قد ينشئها JavaScript بعد تشغيل الصفحة؛ هذا الفاحص لا ينفّذ JavaScript."
                else ->
                    "تم تحميل الصفحة، لكن لم نعثر على روابط iframe أو سمات تضمين ظاهرة في HTML."
            }

            return PageInspection(
                finalUrl = current.toString(),
                title = title,
                description = description,
                iframeUrls = frames,
                message = message
            )
        } finally {
            connection?.disconnect()
        }
    }
}
