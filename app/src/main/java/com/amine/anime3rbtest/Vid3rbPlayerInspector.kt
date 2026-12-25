package com.amine.anime3rbtest

import org.jsoup.Jsoup
import org.jsoup.nodes.Comment
import org.jsoup.nodes.Node
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/** حجب القيم الحساسة قبل عرض أي شيء على الشاشة. */
object Redactor {
    private const val HIDDEN = "[REDACTED]"
    private val sensitiveHeader = Regex("(?i)cookie|authori[sz]|authenticat|token|session|signature|secret|api-?key")
    private val urlPattern = Regex("(?i)(?:https?:)?//[^\\s\"'<>\\\\)]+")
    private val keyValue = Regex("(?i)\\b([\\w-]*(?:token|signature|sig|expires|key|session|auth|password|secret))(\\s*[=:]\\s*)[^&\\s\"'<>;,]+")
    private val ipv4 = Regex("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b")
    private val ipv6 = Regex("(?i)\\b(?:[0-9a-f]{1,4}:){3,7}[0-9a-f:]*[0-9a-f]\\b")
    private val email = Regex("[\\w.+-]+@[\\w-]+\\.[\\w.]+")
    private val longToken = Regex("[A-Za-z0-9_+=.-]{32,}")

    /** يحذف الاستعلام والجزء بعد # وبيانات المستخدم، ويحجب أجزاء المسار الطويلة. */
    fun url(value: String): String {
        val noFragment = value.substringBefore('#')
        val base = noFragment.substringBefore('?')
        val query = if ('?' in noFragment) "?$HIDDEN" else ""
        val cleaned = base.replace(Regex("//[^/]*@"), "//")
        val start = cleaned.indexOf("//").let { if (it < 0) 0 else cleaned.indexOf('/', it + 2) }
        if (start < 0) return cleaned + query
        val path = cleaned.substring(start).split('/').joinToString("/") { segment ->
            if (segment.length >= 32) HIDDEN else segment
        }
        return cleaned.substring(0, start) + path + query
    }

    fun text(value: String): String = value
        .replace(urlPattern) { url(it.value) }
        .replace(keyValue) { "${it.groupValues[1]}${it.groupValues[2]}$HIDDEN" }
        .replace(email, HIDDEN)
        .replace(ipv4, "[IP]")
        .replace(ipv6, "[IP]")
        .replace(longToken) { match ->
            // أسماء الملفات والأصناف الطويلة لا تحوي عادةً أرقامًا وحروفًا معًا بلا فواصل.
            if (match.value.any(Char::isDigit) && match.value.any(Char::isLetter)) HIDDEN else match.value
        }

    fun headers(raw: Map<String?, List<String>?>): List<Pair<String, String>> =
        raw.entries.mapNotNull { (name, values) ->
            if (name == null) return@mapNotNull null
            val joined = values.orEmpty().joinToString(", ")
            val shown = when {
                sensitiveHeader.containsMatchIn(name) -> HIDDEN
                name.equals("Location", true) -> url(joined)
                name.equals("cf-ray", true) || name.equals("Date", true) -> joined
                else -> text(joined).take(300)
            }
            name to shown
        }.sortedBy { it.first.lowercase() }
}

/** تحليل HTML، ويُستعمل لنتيجة HTTP المباشر ولـ DOM المأخوذ من WebView. */
data class HtmlSummary(
    val title: String,
    val description: String,
    val visibleText: String,
    val scriptUrls: List<String>,
    val inlineScriptCount: Int,
    val iframeCount: Int,
    val iframeUrls: List<String>,
    val videoElementCount: Int,
    val sourceElementCount: Int,
    val preview: String
) {
    companion object {
        private val keptAttributes = setOf("id", "class", "lang", "dir", "role", "type")

        fun of(html: String, baseUrl: String): HtmlSummary {
            val doc = Jsoup.parse(html, baseUrl)
            val safe = doc.clone()
            safe.select("script, style, video, source, track, svg").remove()
            val comments = mutableListOf<Node>()
            safe.traverse { node, _ -> if (node is Comment) comments.add(node) }
            comments.forEach { it.remove() }
            safe.allElements.forEach { element ->
                element.attributes().asList().map { it.key }
                    .filter { it.lowercase() !in keptAttributes }
                    .forEach { element.removeAttr(it) }
            }

            fun sources(selector: String) = doc.select(selector)
                .map { it.absUrl("src") }
                .filter { it.isNotBlank() }
                .map(Redactor::url)
                .distinct()
                .take(30)

            return HtmlSummary(
                title = Redactor.text(doc.title()),
                description = Redactor.text(doc.selectFirst("meta[name=description]")?.attr("content").orEmpty()),
                visibleText = Redactor.text(safe.body().text()).take(600),
                scriptUrls = sources("script[src]"),
                inlineScriptCount = doc.select("script:not([src])").size,
                iframeCount = doc.select("iframe").size,
                iframeUrls = sources("iframe[src]"),
                videoElementCount = doc.select("video").size,
                sourceElementCount = doc.select("source").size,
                preview = Redactor.text(safe.outerHtml()).take(8000)
            )
        }
    }

    fun toDisplayText(): String = buildString {
        appendLine("عنوان الصفحة: ${title.ifBlank { "بدون عنوان" }}")
        if (description.isNotBlank()) appendLine("الوصف: $description")
        appendLine("iframe: $iframeCount | scripts خارجية: ${scriptUrls.size} | scripts داخلية: $inlineScriptCount")
        appendLine("video: $videoElementCount | source: $sourceElementCount")
        iframeUrls.forEach { appendLine("iframe ← $it") }
        scriptUrls.forEach { appendLine("script ← $it") }
        appendLine()
        appendLine("النص الظاهر: ${visibleText.ifBlank { "لا يوجد" }}")
        appendLine()
        appendLine("معاينة HTML منقحة:")
        appendLine(preview)
    }
}

data class PlayerPageReport(
    val finalUrl: String,
    val statusCode: Int,
    val statusMessage: String,
    val contentType: String?,
    val server: String?,
    val location: String?,
    val requestHeaders: List<Pair<String, String>>,
    val responseHeaders: List<Pair<String, String>>,
    val redirects: List<String>,
    val cookieNames: List<String>,
    val bodyLength: Int,
    val htmlReceived: Boolean,
    val summary: HtmlSummary?,
    val errorMessage: String?,
    val findings: List<String>
) {
    fun toDisplayText(): String = buildString {
        appendLine("— طلب HTTP المباشر (بلا JavaScript) —")
        appendLine("HTTP status: ${if (statusCode < 0) "لم يصل رد" else "$statusCode $statusMessage"}")
        appendLine("Content-Type: ${contentType ?: "غير موجود"}")
        appendLine("Server: ${server ?: "غير موجود"}")
        appendLine("Location: ${location ?: "لا يوجد تحويل"}")
        appendLine("العنوان النهائي: $finalUrl")
        redirects.forEach { appendLine("تحويل: $it") }
        appendLine("هل وصلت HTML؟ ${if (htmlReceived) "نعم" else "لا"} (حجم النص: $bodyLength حرفًا)")
        appendLine("Cookies (الأسماء فقط): ${cookieNames.joinToString().ifBlank { "لا يوجد" }}")
        errorMessage?.let { appendLine("رسالة الخطأ: $it") }
        appendLine()
        appendLine("ما تدل عليه الأدلة:")
        findings.forEach { appendLine("• $it") }
        appendLine()
        appendLine("ترويسات الطلب:")
        requestHeaders.forEach { appendLine("${it.first}: ${it.second}") }
        appendLine()
        appendLine("ترويسات الاستجابة:")
        responseHeaders.forEach { appendLine("${it.first}: ${it.second}") }
        summary?.let {
            appendLine()
            append(it.toDisplayText())
        }
    }
}

object Vid3rbPlayerInspector {
    private const val MAX_BODY_BYTES = 2_000_000
    private const val MAX_REDIRECTS = 5

    // لم نغيّر هذه القيم عن النسخة السابقة حتى يعيد الفاحص إنتاج الطلب نفسه الذي رُفض.
    private val baseHeaders = listOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml"
    )

    fun isAllowed(url: String): Boolean = runCatching {
        val uri = URI(url)
        uri.scheme.equals("https", true) && uri.host.equals("video.vid3rb.com", true)
    }.getOrDefault(false)

    fun inspect(
        rawUrl: String,
        open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }
    ): PlayerPageReport {
        val start = rawUrl.trim()
        require(isAllowed(start)) { "أدخل رابط HTTPS من video.vid3rb.com/player فقط." }

        // جلسة مؤقتة لهذا الفحص فقط: تعيد إرسال ما يضعه الخادم نفسه أثناء التحويلات.
        val jar = CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER)
        val redirects = mutableListOf<String>()
        val cookieNames = linkedSetOf<String>()
        var current = URL(start)
        var sent = baseHeaders

        while (true) {
            var connection: HttpURLConnection? = null
            try {
                val cookie = jar.get(current.toURI(), emptyMap())["Cookie"].orEmpty().joinToString("; ")
                sent = if (cookie.isBlank()) baseHeaders else baseHeaders + ("Cookie" to cookie)
                connection = open(current).apply {
                    requestMethod = "GET"
                    connectTimeout = 12000
                    readTimeout = 15000
                    instanceFollowRedirects = false
                    sent.forEach { setRequestProperty(it.first, it.second) }
                }

                val status = connection.responseCode
                val raw: Map<String?, List<String>?> = connection.headerFields
                jar.put(current.toURI(), raw.entries.mapNotNull { (k, v) -> if (k != null && v != null) k to v else null }.toMap())
                raw.entries.filter { it.key.equals("Set-Cookie", true) }
                    .flatMap { it.value.orEmpty() }
                    .forEach { cookieNames.add(it.substringBefore('=').trim()) }

                val location = connection.getHeaderField("Location")
                var stopReason: String? = null
                if (status in 300..399 && location != null) {
                    val next = URL(current, location)
                    redirects.add("$status → ${Redactor.url(next.toString())}")
                    when {
                        !isAllowed(next.toString()) -> stopReason = "تم إيقاف تحويل خارج video.vid3rb.com."
                        redirects.size > MAX_REDIRECTS -> stopReason = "تجاوزت الصفحة حد التحويلات ($MAX_REDIRECTS)."
                        else -> {
                            current = next
                            continue
                        }
                    }
                }

                val contentType = connection.contentType
                var body = ""
                var bodyProblem: String? = null
                try {
                    val stream = if (status >= 400) connection.errorStream else connection.inputStream
                    body = stream?.use { readLimited(it, contentType) }.orEmpty()
                } catch (error: Exception) {
                    bodyProblem = "تعذّرت قراءة نص الرد: ${error.javaClass.simpleName}"
                }

                val head = body.trimStart().take(200).lowercase()
                val isHtml = body.isNotBlank() &&
                    (contentType?.contains("html", true) == true ||
                        head.startsWith("<!doctype html") || head.startsWith("<html"))
                val summary = if (isHtml) HtmlSummary.of(body, current.toString()) else null
                val shownText = summary?.visibleText ?: Redactor.text(body).take(600)

                val errorMessage = stopReason ?: bodyProblem ?: when {
                    status >= 400 -> shownText.ifBlank { "الرد $status بلا نص." }
                    else -> null
                }

                return PlayerPageReport(
                    finalUrl = Redactor.url(current.toString()),
                    statusCode = status,
                    statusMessage = connection.responseMessage.orEmpty(),
                    contentType = contentType,
                    server = connection.getHeaderField("Server"),
                    location = location?.let(Redactor::url),
                    requestHeaders = shownRequestHeaders(sent),
                    responseHeaders = Redactor.headers(raw),
                    redirects = redirects,
                    cookieNames = cookieNames.toList(),
                    bodyLength = body.length,
                    htmlReceived = isHtml,
                    summary = summary,
                    errorMessage = errorMessage,
                    findings = findings(status, connection.getHeaderField("Server"), connection.getHeaderField("cf-mitigated"), body, summary)
                )
            } catch (error: Exception) {
                return PlayerPageReport(
                    finalUrl = Redactor.url(current.toString()),
                    statusCode = -1, statusMessage = "", contentType = null, server = null, location = null,
                    requestHeaders = shownRequestHeaders(sent), responseHeaders = emptyList(),
                    redirects = redirects, cookieNames = cookieNames.toList(),
                    bodyLength = 0, htmlReceived = false, summary = null,
                    errorMessage = "${error.javaClass.simpleName}: ${Redactor.text(error.message.orEmpty())}",
                    findings = listOf("خطأ شبكة أو اتصال قبل اكتمال الرد.")
                )
            } finally {
                connection?.disconnect()
            }
        }
    }

    private fun shownRequestHeaders(sent: List<Pair<String, String>>): List<Pair<String, String>> =
        sent.map { if (it.first == "Cookie") it.first to "[REDACTED]" else it } +
            ("Referer" to "لم يُرسل")

    private fun readLimited(stream: InputStream, contentType: String?): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (output.size() < MAX_BODY_BYTES) {
            val count = stream.read(buffer, 0, minOf(buffer.size, MAX_BODY_BYTES - output.size()))
            if (count < 0) break
            output.write(buffer, 0, count)
        }
        val charset = contentType?.substringAfter("charset=", "")?.substringBefore(';')?.trim('"', ' ')
            ?.let { runCatching { charset(it) }.getOrNull() } ?: Charsets.UTF_8
        return String(output.toByteArray(), charset)
    }

    private fun findings(
        status: Int,
        server: String?,
        mitigated: String?,
        body: String,
        summary: HtmlSummary?
    ): List<String> = buildList {
        val lower = body.lowercase()
        if (mitigated.equals("challenge", true)) {
            add("الترويسة cf-mitigated: challenge تعني أن Cloudflare طلب تحقق متصفح. HttpURLConnection لا ينفّذ JavaScript فلا يمكنه اجتيازه.")
        } else if (status == 403 && server?.contains("cloudflare", true) == true) {
            add("الرد 403 مرّ عبر Cloudflare دون cf-mitigated. الرد وحده لا يحدد إن كان الرفض من قاعدة Cloudflare أم من الخادم الأصلي.")
        } else if (status == 403) {
            add("الخادم رفض الطلب (403). راجع رسالة الخطأ والترويسات؛ لا دليل قاطعًا على السبب من الحالة وحدها.")
        }
        if ("captcha" in lower || "turnstile" in lower) add("نص الرد يشير إلى CAPTCHA. التطبيق لا يحلّها ولا يتجاوزها.")
        if ("enable javascript" in lower || "just a moment" in lower) add("نص الرد يطلب JavaScript أو يعرض صفحة انتظار تحقق.")
        if (status in 200..299 && summary != null && summary.iframeCount == 0 && summary.scriptUrls.isNotEmpty()) {
            add("الصفحة وصلت دون iframe ثابت؛ قد ينشئ JavaScript المشغّل لاحقًا. قارن بنتيجة WebView.")
        }
        if (isEmpty()) add("لا توجد علامة خاصة في الرد.")
    }
}
