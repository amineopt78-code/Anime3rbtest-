package com.amine.anime3rbtest

import org.jsoup.Jsoup
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

data class PlayerPageReport(
    val finalUrl: String,
    val statusCode: Int,
    val title: String,
    val description: String,
    val scriptUrls: List<String>,
    val iframeUrls: List<String>,
    val videoElementCount: Int,
    val sourceElementCount: Int,
    val htmlPreview: String,
    val message: String
)

object Vid3rbPlayerInspector {
    private fun isAllowed(uri: URI): Boolean =
        uri.scheme.equals("https", true) &&
            uri.host.equals("video.vid3rb.com", true)

    private fun redactSecrets(value: String): String =
        value.replace(
            Regex("(?i)(token|signature)=([^&\\\"'\\s<>]+)"),
            "$1=[REDACTED]"
        )

    fun inspect(rawUrl: String): PlayerPageReport {
        val initial = URI(rawUrl.trim())
        require(isAllowed(initial)) {
            "أدخل رابط HTTPS من video.vid3rb.com/player فقط."
        }

        var current = URL(initial.toString())
        var connection: HttpURLConnection? = null
        try {
            var html = ""
            var status = -1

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

                status = connection!!.responseCode
                if (status in 300..399) {
                    val location = connection!!.getHeaderField("Location")
                        ?: error("الصفحة أعادت تحويلًا بلا عنوان.")
                    val next = URL(current, location)
                    require(isAllowed(URI(next.toString()))) {
                        "تم إيقاف تحويل خارج video.vid3rb.com."
                    }
                    connection!!.disconnect()
                    connection = null
                    current = next
                    if (attempt == 3) error("تجاوزت الصفحة الحد المسموح للتحويلات.")
                    continue
                }

                require(status == HttpURLConnection.HTTP_OK) {
                    "تعذّر تحميل الصفحة (HTTP $status)."
                }
                html = connection!!.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                require(html.length <= 2_000_000) {
                    "حجم HTML أكبر من الحد التجريبي."
                }
                break
            }

            require(html.isNotBlank()) { "لم تصل استجابة HTML صالحة." }
            val doc = Jsoup.parse(html, current.toString())
            val title = doc.title().ifBlank { "بدون عنوان" }
            val description = doc.selectFirst("meta[name=description]")?.attr("content").orEmpty()

            val scripts = doc.select("script[src]")
                .mapNotNull { element -> element.absUrl("src").takeIf { it.isNotBlank() } }
                .map(::redactSecrets)
                .distinct()
                .take(30)

            val frames = doc.select("iframe[src]")
                .mapNotNull { element -> element.absUrl("src").takeIf { it.isNotBlank() } }
                .map(::redactSecrets)
                .distinct()
                .take(20)

            // Return a bounded structural preview only; do not expose media source URLs or inline script bodies.
            val preview = doc.clone().apply {
                select("script, style, video, source, track").remove()
                select("*").forEach { element ->
                    val attrs = element.attributes().asList().map { it.key }
                    attrs.filter {
                        it.equals("src", true) || it.equals("href", true) ||
                            it.contains("token", true) || it.contains("signature", true) ||
                            it.startsWith("data-", true)
                    }.forEach(element::removeAttr)
                }
            }.outerHtml().take(12000)

            val message = buildString {
                append("تم تحميل HTML الثابت بنجاح. ")
                append("هذا الفحص لا يشغّل JavaScript ولا يستخرج روابط الفيديو المحمية.")
                if (scripts.isNotEmpty()) append(" عُثر على ${scripts.size} ملفات JavaScript خارجية.")
                if (frames.isNotEmpty()) append(" عُثر على ${frames.size} إطارات iframe ثابتة.")
            }

            return PlayerPageReport(
                finalUrl = redactSecrets(current.toString()),
                statusCode = status,
                title = title,
                description = description,
                scriptUrls = scripts,
                iframeUrls = frames,
                videoElementCount = doc.select("video").size,
                sourceElementCount = doc.select("source").size,
                htmlPreview = preview,
                message = message
            )
        } finally {
            connection?.disconnect()
        }
    }
}
