package com.amine.anime3rbtest

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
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

    private const val MAX_WAIT_MS = 20000L
    private const val POLL_INTERVAL_MS = 1000L

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun inspect(context: Context, pageUrl: String): RenderedInspection =
        suspendCancellableCoroutine { continuation ->
            if (!allowedPage(pageUrl)) {
                continuation.resume(RenderedInspection(emptyList(), "رابط الصفحة ليس من نطاق Anime3rb المسموح."))
                return@suspendCancellableCoroutine
            }

            val mainHandler = Handler(Looper.getMainLooper())
            val webView = WebView(context)
            var finished = false
            var pageLoadedAt = 0L
            var lastDiagnostic = "لم يكتمل تحميل الصفحة داخل WebView."
            val requestDiagnostics = mutableListOf<String>()

            fun safeRequestLabel(url: String): String = runCatching {
                val uri = URI(url)
                val host = uri.host ?: "نطاق غير معروف"
                val pathOnly = uri.path.orEmpty().take(120)
                "$host$pathOnly"
            }.getOrDefault("عنوان طلب غير قابل للقراءة")

            fun addRequestDiagnostic(message: String) {
                if (requestDiagnostics.size < 12 && message !in requestDiagnostics) {
                    requestDiagnostics.add(message)
                }
            }

            fun diagnosticsText(): String =
                if (requestDiagnostics.isEmpty()) "\\nطلبات المشغّل: لم يُسجّل WebView أخطاء HTTP فرعية."
                else "\\nتشخيص طلبات المشغّل:\\n" + requestDiagnostics.joinToString("\\n")

            fun complete(result: RenderedInspection) {
                if (finished) return
                finished = true
                mainHandler.removeCallbacksAndMessages(null)
                webView.stopLoading()
                webView.destroy()
                if (continuation.isActive) continuation.resume(result)
            }

            continuation.invokeOnCancellation {
                mainHandler.post {
                    if (!finished) {
                        finished = true
                        mainHandler.removeCallbacksAndMessages(null)
                        webView.stopLoading()
                        webView.destroy()
                    }
                }
            }

            webView.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                loadsImagesAutomatically = true
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
            }
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

            val inspectScript = """
                (function() {
                  const frames = [];
                  const seen = new Set();
                  const attrs = ['src','data-src','data-lazy-src','data-url','data-embed','data-iframe','data-src-url'];
                  function addFrame(el) {
                    for (const a of attrs) {
                      const v = (el.getAttribute(a) || '').trim();
                      if (v && !v.startsWith('javascript:') && !v.startsWith('data:') && !seen.has(v)) {
                        seen.add(v); frames.push(v);
                      }
                    }
                    try {
                      const v = (el.src || '').trim();
                      if (v && !seen.has(v)) { seen.add(v); frames.push(v); }
                    } catch (_) {}
                  }
                  function walk(root) {
                    if (!root || !root.querySelectorAll) return;
                    root.querySelectorAll('iframe').forEach(addFrame);
                    root.querySelectorAll('*').forEach(el => {
                      if (el.shadowRoot) walk(el.shadowRoot);
                    });
                  }
                  walk(document);
                  const playerNodes = document.querySelectorAll(
                    '[id*="player" i],[class*="player" i],[id*="video" i],[class*="video" i]'
                  ).length;
                  const videos = document.querySelectorAll('video').length;
                  const sources = document.querySelectorAll('video source').length;
                  const scripts = document.scripts.length;
                  const ready = document.readyState;
                  return JSON.stringify({
                    frames: frames.slice(0, 20),
                    iframeCount: document.querySelectorAll('iframe').length,
                    videoCount: videos,
                    sourceCount: sources,
                    playerNodeCount: playerNodes,
                    scriptCount: scripts,
                    readyState: ready
                  });
                })();
            """.trimIndent()

            fun pollDom() {
                if (finished || !continuation.isActive) return
                val currentUrl = webView.url.orEmpty()
                if (!allowedPage(currentUrl)) {
                    complete(RenderedInspection(emptyList(), "توقّف الفحص لأن الصفحة الرئيسية انتقلت خارج نطاق Anime3rb."))
                    return
                }

                webView.evaluateJavascript(inspectScript) { raw ->
                    if (finished || !continuation.isActive) return@evaluateJavascript

                    val parsed = runCatching {
                        val jsonText = org.json.JSONTokener(raw).nextValue() as? String
                            ?: error("لم يرجع JavaScript نتيجة قابلة للقراءة.")
                        JSONObject(jsonText)
                    }.getOrNull()

                    if (parsed != null) {
                        val rawFrames = parsed.optJSONArray("frames") ?: JSONArray()
                        val urls = (0 until rawFrames.length()).mapNotNull { index ->
                            val value = rawFrames.optString(index).trim()
                            if (value.isBlank()) null else runCatching {
                                val resolved = URI(currentUrl).resolve(value)
                                if (resolved.scheme.equals("https", true) && !resolved.host.isNullOrBlank())
                                    resolved.toString()
                                else null
                            }.getOrNull()
                        }.distinct().take(20)

                        lastDiagnostic = "تشخيص الصفحة: iframe=${parsed.optInt("iframeCount")}, " +
                            "video=${parsed.optInt("videoCount")}, source=${parsed.optInt("sourceCount")}, " +
                            "عناصر player/video=${parsed.optInt("playerNodeCount")}, " +
                            "scripts=${parsed.optInt("scriptCount")}, readyState=${parsed.optString("readyState")}."

                        if (urls.isNotEmpty()) {
                            complete(RenderedInspection(urls, "ظهرت ${urls.size} روابط iframe عامة بعد انتظار تحميل المشغّل.\n$lastDiagnostic"))
                            return@evaluateJavascript
                        }
                    } else {
                        lastDiagnostic = "تعذّر قراءة DOM من WebView؛ قد يكون JavaScript لم يكتمل أو أن الصفحة تمنع الفحص."
                    }

                    val elapsed = android.os.SystemClock.elapsedRealtime() - pageLoadedAt
                    if (elapsed >= MAX_WAIT_MS) {
                        complete(RenderedInspection(
                            emptyList(),
                            "انتهت مهلة انتظار المشغّل (${MAX_WAIT_MS / 1000} ثانية) ولم يظهر iframe عام.\n" +
                                lastDiagnostic +
                                "\nقد يكون المشغّل داخل إطار محمي/مضمّن بطريقة لا تكشف عنوانه للصفحة، أو يتطلب تفاعلًا/جلسة متصفح."
                        ))
                    } else {
                        mainHandler.postDelayed({ pollDom() }, POLL_INTERVAL_MS)
                    }
                }
            }

            webView.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    return request.isForMainFrame && !allowedPage(request.url.toString())
                }

                override fun onPageFinished(view: WebView, url: String) {
                    val mainUrl = view.url.orEmpty()
                    if (!allowedPage(mainUrl)) return
                    if (pageLoadedAt == 0L) {
                        pageLoadedAt = android.os.SystemClock.elapsedRealtime()
                        // Give the initial scripts a short head start; polling below catches delayed DOM updates.
                        mainHandler.postDelayed({ pollDom() }, 1200L)
                    }
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: android.webkit.WebResourceError
                ) {
                    if (!request.isForMainFrame) {
                        addRequestDiagnostic("تعذّر تحميل مورد فرعي: ${safeRequestLabel(request.url.toString())} (رمز الخطأ ${error.errorCode}).")
                        return
                    }
                    if (request.isForMainFrame) {
                        complete(RenderedInspection(
                            emptyList(),
                            "تعذّر تحميل الصفحة داخل WebView: ${error.description}. تحقق من الاتصال أو جرّب لاحقًا."
                        ))
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView,
                    request: WebResourceRequest,
                    errorResponse: android.webkit.WebResourceResponse
                ) {
                    if (errorResponse.statusCode < 400) return

                    val label = safeRequestLabel(request.url.toString())
                    val mime = errorResponse.mimeType ?: "غير معروف"
                    if (!request.isForMainFrame) {
                        addRequestDiagnostic("HTTP ${errorResponse.statusCode} — $label — MIME: $mime")
                        return
                    }

                    complete(RenderedInspection(
                        emptyList(),
                        "رفض الخادم تحميل الصفحة الرئيسية داخل WebView (HTTP ${errorResponse.statusCode})." +
                            diagnosticsText()
                    ))
                }
            }

            webView.loadUrl(pageUrl)
        }
}
