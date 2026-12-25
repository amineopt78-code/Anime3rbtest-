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
    val responseHeaders: List<String>,
    val responsePreview: String,
    val message: String
)

object Vid3rbPlayerInspector {
    private fun isAllowed(uri: URI): Boolean =
        uri.scheme.equals("https", true) &&
            uri.host.equals("video.vid3rb.com", true)

    private fun redactSecrets(value: String): String =
        value.replace(
            Regex("(?i)(token|signature|expires|key|auth)=([^&\\\"'\\s<>]+)"),
            "$1=[REDACTED]"
        )

    private fun readBounded(connection: HttpURLConnection, maxChars: Int): String {
        val stream = try {
            if (connection.responseCode >= 400) connection.errorStream
            else connection.inputStream
        } catch (_: Exception) {
            connection.errorStream
        } ?: return ""

        return stream.bufferedReader(Charsets.UTF_8).use { reader ->
            val out = StringBuilder()
            val buffer = CharArray(1024)
            while (out.length < maxChars) {
                val count = reader.read(buffer, 0, minOf(buffer.size, maxChars - out.length))
                if (count <= 0) break
                out.append(buffer, 0, count)
            }
            out.toString()
        }
    }

    private fun safeHeaders(connection: HttpURLConnection): List<String> {
        val allowed = listOf("Content-Type", "Server", "Via", "Retry-After", "Location", "Cache-Control")
        return allowed.mapNotNull { name ->
            connection.getHeaderField(name)?.takeIf { it.isNotBlank() }?.let {
                "$name: ${redactSecrets(it)}"
            }
        }
    }

    fun inspect(rawUrl: String): PlayerPageReport {
        val initial = URI(rawUrl.trim())
        require(isAllowed(initial) && initial.path.startsWith("/player")) {
            "أدخل رابط HTTPS من video.vid3rb.com/player فقط."
        }

        var current = URL(initial.toString())
        var connection: HttpURLConnection? = null
        try {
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

                val status = connection!!.responseCode
                if (status in 300..399) {
                    val location = connection!!.getHeaderField("Location")
                        ?: return PlayerPageReport(
                            redactSecrets(current.toString()), status, "", "", emptyList(), emptyList(),
                            0, 0, "", safeHeaders(connection!!), "",
                            "أعاد الخادم تحويلًا بلا عنوان Location."
                        )
                    val next = URL(current, location)
                    if (!isAllowed(URI(next.toString()))) {
                        return PlayerPageReport(
                            redactSecrets(current.toString()), status, "", "", emptyList(), emptyList(),
                            0, 0, "", safeHeaders(connection!!), "",
                            "تم إيقاف التحويل لأنه يخرج من نطاق video.vid3rb.com."
                        )
                    }
                    connection!!.disconnect()
                    connection = null
                    current = next
                    if (attempt == 3) {
                        return PlayerPageReport(
                            redactSecrets(current.toString()), status, "", "", emptyList(), emptyList(),
                            0, 0, "", emptyList(), "", "تجاوزت الصفحة الحد المسموح للتحويلات."
                        )
                    }
                    continue
                }

                val headers = safeHeaders(connection!!)
                val body = readBounded(connection!!, if (status == 200) 2_000_000 else 8_000)
                if (status != HttpURLConnection.HTTP_OK) {
                    val contentType = connection!!.getHeaderField("Content-Type").orEmpty()
                    val readableBody = if (contentType.contains("html", true)) {
                        Jsoup.parse(body).text()
                    } else body
                    return PlayerPageReport(
                        finalUrl = redactSecrets(current.toString()),
                        statusCode = status,
                        title = "",
                        description = "",
                        scriptUrls = emptyList(),
                        iframeUrls = emptyList(),
                        videoElementCount = 0,
                        sourceElementCount = 0,
                        htmlPreview = "",
                        responseHeaders = headers,
                        responsePreview = redactSecrets(readableBody).take(4000),
                        message = "وصل رد HTTP $status من الخادم. لم يتم تحليل الصفحة لأن الاستجابة ليست 200."
                    )
                }

                require(body.isNotBlank()) { "استجابة 200 وصلت لكن HTML فارغ." }
                require(body.length <= 2_000_000) { "حجم HTML أكبر من الحد التجريبي." }

                val doc = Jsoup.parse(body, current.toString())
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
                    append("تم تحميل HTML الثابت بنجاح. هذا الفحص لا يشغّل JavaScript ولا يستخرج روابط الفيديو.")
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
                    responseHeaders = headers,
                    responsePreview = "",
                    message = message
                )
            }
            error("تعذّر إكمال فحص الصفحة.")
        } finally {
            connection?.disconnect()
        }
    }
}
