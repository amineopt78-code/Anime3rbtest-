// SourceHttp.kt — minimal HTTPS client shared by the providers (one instance per provider).
// HttpURLConnection only (no new dependency). Standard TLS verification stays on.
// If a site answers with a bot-protection challenge the call fails with
// SourceBlockedException; this client never tries to solve or evade it.
package com.amine.anime3rbtest.sources

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap

internal class HttpReply(
    val code: Int,
    val headers: Map<String, List<String>>,
    val body: String,
    val url: String
) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()

    fun requireOk(what: String): HttpReply {
        if (code == 429) {
            throw SourceException("$what: الموقع يحدّ عدد الطلبات حاليًا (HTTP 429). أعد المحاولة بعد قليل.")
        }
        if (code !in 200..299) {
            throw SourceException("$what: ردّ الموقع بـ HTTP $code.")
        }
        return this
    }
}

internal class SourceHttp(private val userAgent: String) {
    private val cookieStore = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()

    fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        followRedirects: Boolean = true,
        readBody: Boolean = true
    ): HttpReply = request("GET", url, headers, null, null, followRedirects, readBody)

    fun post(
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String = "",
        contentType: String? = null
    ): HttpReply = request("POST", url, headers, body, contentType, true, true)

    fun request(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
        contentType: String?,
        followRedirects: Boolean,
        readBody: Boolean
    ): HttpReply {
        var currentUrl = url
        var verb = method
        var payload = body
        for (hop in 0..MAX_REDIRECTS) {
            val reply = execute(verb, currentUrl, headers, payload, contentType, readBody)
            val isRedirect = reply.code == 301 || reply.code == 302 || reply.code == 303 ||
                reply.code == 307 || reply.code == 308
            if (!isRedirect || !followRedirects) return reply
            val location = reply.header("Location") ?: return reply
            currentUrl = try {
                URL(URL(currentUrl), location).toString()
            } catch (e: MalformedURLException) {
                throw SourceException("تحويل بعنوان غير صالح: $location", e)
            }
            if (reply.code != 307 && reply.code != 308) {
                verb = "GET"
                payload = null
            }
        }
        throw SourceException("عدد التحويلات أكبر من الحد المسموح ($MAX_REDIRECTS).")
    }

    private fun execute(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
        contentType: String?,
        readBody: Boolean
    ): HttpReply {
        val target = try {
            URL(url)
        } catch (e: MalformedURLException) {
            throw SourceException("رابط غير صالح: $url", e)
        }
        if (!target.protocol.equals("https", ignoreCase = true)) {
            throw SourceException("تم رفض رابط غير مشفّر (HTTPS فقط): $url")
        }

        val connection = target.openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("User-Agent", userAgent)
            connection.setRequestProperty("Accept-Language", "ar,en-US;q=0.9,en;q=0.8")
            for ((name, value) in headers) connection.setRequestProperty(name, value)
            if (headers.keys.none { it.equals("Cookie", ignoreCase = true) }) {
                cookieHeader(target.host)?.let { connection.setRequestProperty("Cookie", it) }
            }
            if (body != null) {
                connection.doOutput = true
                if (contentType != null) connection.setRequestProperty("Content-Type", contentType)
                val bytes = body.toByteArray(Charsets.UTF_8)
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }

            val code = connection.responseCode
            val responseHeaders = HashMap<String, List<String>>()
            val setCookies = ArrayList<String>()
            for ((key, value) in connection.headerFields) {
                if (key == null) continue
                responseHeaders[key] = value
                if (key.equals("Set-Cookie", ignoreCase = true)) setCookies.addAll(value)
            }
            storeCookies(target.host, setCookies)

            val text = if (readBody) {
                val stream: InputStream? = if (code >= 400) connection.errorStream else connection.inputStream
                if (stream == null) "" else stream.use { readLimited(it) }
            } else ""

            val reply = HttpReply(code, responseHeaders, text, url)
            if (looksLikeChallenge(reply)) {
                throw SourceBlockedException(
                    "${target.host} يعرض تحدّي حماية (Cloudflare). التطبيق لا يتجاوز هذه الحماية عمدًا، " +
                        "لذلك لا يتوفر هذا المصدر الآن من هذه الشبكة أو هذا الجهاز."
                )
            }
            return reply
        } catch (e: SourceException) {
            throw e
        } catch (e: SocketTimeoutException) {
            throw SourceException("انتهت مهلة الاتصال بـ ${target.host}.", e)
        } catch (e: UnknownHostException) {
            throw SourceException("تعذّر الوصول إلى ${target.host} (لا يوجد اتصال أو النطاق غير معروف).", e)
        } catch (e: IOException) {
            throw SourceException("خطأ اتصال مع ${target.host}: ${e.message ?: e.javaClass.simpleName}", e)
        } finally {
            connection.disconnect()
        }
    }

    private fun looksLikeChallenge(reply: HttpReply): Boolean {
        if (reply.code != 403 && reply.code != 503) return false
        val mitigated = reply.header("cf-mitigated")
        if (mitigated != null && mitigated.contains("challenge", ignoreCase = true)) return true
        val body = reply.body
        return body.contains("Just a moment", ignoreCase = true) ||
            body.contains("challenge-platform") ||
            body.contains("cf-chl")
    }

    private fun readLimited(input: InputStream): String {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        var total = 0
        while (total < MAX_BODY_BYTES) {
            val read = input.read(chunk, 0, minOf(chunk.size, MAX_BODY_BYTES - total))
            if (read < 0) break
            buffer.write(chunk, 0, read)
            total += read
        }
        return buffer.toString("UTF-8")
    }

    private fun storeCookies(host: String, rawCookies: List<String>) {
        if (rawCookies.isEmpty()) return
        val jar = cookieStore.getOrPut(host.lowercase()) { ConcurrentHashMap() }
        for (line in rawCookies) {
            val pair = line.substringBefore(';')
            if (!pair.contains('=')) continue
            val name = pair.substringBefore('=').trim()
            val value = pair.substringAfter('=').trim()
            if (name.isEmpty()) continue
            if (value.isEmpty()) jar.remove(name) else jar[name] = value
        }
    }

    private fun cookieHeader(host: String): String? =
        cookieStore[host.lowercase()]
            ?.entries
            ?.joinToString("; ") { "${it.key}=${it.value}" }
            ?.takeIf { it.isNotEmpty() }

    private companion object {
        const val MAX_REDIRECTS = 5
        const val CONNECT_TIMEOUT_MS = 12_000
        const val READ_TIMEOUT_MS = 20_000
        const val MAX_BODY_BYTES = 4_000_000
    }
}

// Accept only HTTPS URLs whose host is one of the given domains (or a subdomain).
internal fun requireHostIn(url: String, vararg domains: String): String {
    val uri = try {
        java.net.URI(url.trim())
    } catch (e: java.net.URISyntaxException) {
        throw SourceException("رابط غير صالح.", e)
    }
    val host = uri.host?.lowercase().orEmpty()
    val ok = uri.scheme.equals("https", ignoreCase = true) &&
        domains.any { host == it || host.endsWith(".$it") }
    if (!ok) throw SourceException("الرابط لا يتبع هذا المصدر: ${domains.joinToString(" / ")}")
    return uri.toString()
}