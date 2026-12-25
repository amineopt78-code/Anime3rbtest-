package com.amine.anime3rbtest

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import java.net.URI
import kotlin.coroutines.resume

data class RenderedInspection(
    val iframeUrls: List<String>,
    val message: String
)

object Anime3rbRenderedInspector {
    private fun allowedPage(url: String): Boolean = runCatching {
        val uri = URI(url)
        uri.scheme.equals("https", true) &&
            (uri.host.equals("anime3rb.com", true) ||
             uri.host.equals("www.anime3rb.com", true) ||
             uri.host.lowercase().endsWith(".anime3rb.com"))
    }.getOrDefault(false)

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun inspect(context: Context, pageUrl: String): RenderedInspection =
        suspendCancellableCoroutine { continuation ->
            if (!allowedPage(pageUrl)) {
                continuation.resume(RenderedInspection(emptyList(), "رابط الصفحة ليس من نطاق Anime3rb المسموح."))
                return@suspendCancellableCoroutine
            }

            val webView = WebView(context)
            var finished = false

            fun complete(result: RenderedInspection) {
                if (finished) return
                finished = true
                (webView.parent as? android.view.ViewGroup)?.removeView(webView)
                webView.stopLoading()
                webView.destroy()
                if (continuation.isActive) continuation.resume(result)
            }

            continuation.invokeOnCancellation {
                webView.post {
                    if (!finished) {
                        finished = true
                        webView.stopLoading()
                        (webView.parent as? android.view.ViewGroup)?.removeView(webView)
                        webView.destroy()
                    }
                }
            }

            webView.settings.javaScriptEnabled = true
            webView.settings.domStorageEnabled = true
            webView.settings.loadsImagesAutomatically = false
            webView.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    return request.isForMainFrame && !allowedPage(request.url.toString())
                }

                override fun onPageFinished(view: WebView, url: String) {
                    if (!allowedPage(url)) {
                        complete(RenderedInspection(emptyList(), "تم إيقاف تحويل الصفحة خارج نطاق Anime3rb."))
                        return
                    }

                    val script = """
                        (function() {
                          const nodes = Array.from(document.querySelectorAll('iframe'));
                          return JSON.stringify(nodes.map(function(e) {
                            return e.getAttribute('src') ||
                                   e.getAttribute('data-src') ||
                                   e.getAttribute('data-lazy-src') ||
                                   e.getAttribute('data-url') || '';
                          }).filter(Boolean));
                        })();
                    """.trimIndent()

                    view.evaluateJavascript(script) { raw ->
                        val decoded = runCatching {
                            val jsonText = org.json.JSONTokener(raw).nextValue() as? String ?: "[]"
                            val array = JSONArray(jsonText)
                            (0 until array.length()).mapNotNull { index ->
                                val value = array.optString(index).trim()
                                if (value.isBlank()) null else runCatching {
                                    val resolved = URI(url).resolve(value)
                                    if (resolved.scheme.equals("https", true) && !resolved.host.isNullOrBlank())
                                        resolved.toString()
                                    else null
                                }.getOrNull()
                            }.distinct().take(12)
                        }.getOrDefault(emptyList())

                        val message = if (decoded.isEmpty()) {
                            "اكتمل فحص DOM بعد تشغيل JavaScript، لكن لم تظهر عناصر iframe عامة في الصفحة."
                        } else {
                            "بعد تشغيل JavaScript ظهرت ${decoded.size} عناصر iframe في DOM."
                        }
                        complete(RenderedInspection(decoded, message))
                    }
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: android.webkit.WebResourceError
                ) {
                    if (request.isForMainFrame) {
                        complete(RenderedInspection(emptyList(), "تعذّر تحميل الصفحة داخل WebView: ${error.description}"))
                    }
                }
            }

            webView.loadUrl(pageUrl)
        }
}
