package com.amine.anime3rbtest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

private class FakeConnection(
    url: URL,
    private val status: Int,
    private val headers: Map<String, String>,
    private val body: String
) : HttpURLConnection(url) {
    val sent = mutableMapOf<String, String>()
    override fun connect() {}
    override fun disconnect() {}
    override fun usingProxy() = false
    override fun getResponseCode() = status
    override fun getResponseMessage() = "Test"
    override fun setRequestProperty(key: String, value: String) { sent[key] = value }
    override fun getHeaderFields(): Map<String, List<String>> = headers.mapValues { listOf(it.value) }
    override fun getHeaderField(name: String) = headers.entries.firstOrNull { it.key.equals(name, true) }?.value
    override fun getContentType() = getHeaderField("Content-Type")
    override fun getInputStream(): InputStream = ByteArrayInputStream(body.toByteArray())
    override fun getErrorStream(): InputStream = ByteArrayInputStream(body.toByteArray())
}

class Vid3rbPlayerInspectorTest {
    private val page = "https://video.vid3rb.com/player/abc?token=SECRET123&expires=999"

    @Test
    fun forbiddenKeepsHeadersAndBodyButHidesSecrets() {
        val report = Vid3rbPlayerInspector.inspect(page) { url ->
            FakeConnection(
                url, 403,
                mapOf(
                    "Content-Type" to "text/html; charset=UTF-8",
                    "Server" to "cloudflare",
                    "cf-mitigated" to "challenge",
                    "Set-Cookie" to "sess=TOPSECRET; Path=/"
                ),
                "<html><head><title>Just a moment...</title></head><body>Your IP 203.0.113.7 token=BODYSECRET</body></html>"
            )
        }
        val text = report.toDisplayText()
        assertEquals(403, report.statusCode)
        assertTrue(report.htmlReceived)
        assertEquals("cloudflare", report.server)
        assertEquals(listOf("sess"), report.cookieNames)
        assertTrue(text.contains("cf-mitigated"))
        assertTrue(text.contains("Just a moment"))
        listOf("SECRET123", "TOPSECRET", "BODYSECRET", "203.0.113.7").forEach {
            assertFalse("leaked $it", text.contains(it))
        }
    }

    @Test
    fun redirectOnSameHostSendsServerCookie() {
        val connections = mutableListOf<FakeConnection>()
        val report = Vid3rbPlayerInspector.inspect(page) { url ->
            val connection = if (connections.isEmpty()) {
                FakeConnection(url, 302, mapOf("Location" to "/player/next", "Set-Cookie" to "a=1; Path=/"), "")
            } else {
                FakeConnection(url, 200, mapOf("Content-Type" to "text/html"), "<html><body>ok</body></html>")
            }
            connection.also(connections::add)
        }
        assertEquals(200, report.statusCode)
        assertEquals(1, report.redirects.size)
        assertEquals("a=1", connections[1].sent["Cookie"])
        assertEquals("https://video.vid3rb.com/player/next", report.finalUrl)
    }

    @Test
    fun redirectToAnotherHostIsNotFollowed() {
        var requests = 0
        val report = Vid3rbPlayerInspector.inspect(page) { url ->
            requests++
            FakeConnection(url, 302, mapOf("Location" to "https://example.com/x?sig=HIDDENVALUE"), "")
        }
        assertEquals(1, requests)
        assertEquals("https://example.com/x?[REDACTED]", report.location)
        assertTrue(report.errorMessage!!.contains("video.vid3rb.com"))
    }

    @Test
    fun networkFailureIsReported() {
        val report = Vid3rbPlayerInspector.inspect(page) { throw IOException("no route") }
        assertEquals(-1, report.statusCode)
        assertTrue(report.errorMessage!!.contains("no route"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun otherHostsAreRejected() {
        Vid3rbPlayerInspector.inspect("https://video.vid3rb.com.evil.test/player/x")
    }

    @Test
    fun previewDropsScriptsAndResourceAttributes() {
        val summary = HtmlSummary.of(
            "<html><body><!--c0mment--><div id='player' data-k='D1' onclick='x()'></div>" +
                "<iframe src='/embed?token=T1'></iframe><script>var s='S1'</script>" +
                "<input value='V1'><a href='/h1'>link</a></body></html>",
            "https://video.vid3rb.com/player/abc"
        )
        listOf("c0mment", "D1", "x()", "T1", "S1", "V1", "/h1").forEach {
            assertFalse("leaked $it", summary.preview.contains(it))
        }
        assertEquals(1, summary.iframeCount)
        assertEquals(1, summary.inlineScriptCount)
        assertTrue(summary.preview.contains("id=\"player\""))
    }
}
