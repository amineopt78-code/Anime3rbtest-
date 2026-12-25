package com.amine.anime3rbtest

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import org.json.JSONObject
import org.json.JSONTokener

/** يحمّل صفحة المشغّل في WebView ظاهر ويعرض ما حدث. لا يلتقط طلبات الفيديو ولا يتفاعل مع الصفحة. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun Vid3rbWebViewDiagnostic(pageUrl: String) {
    val context = LocalContext.current
    var progress by remember { mutableStateOf(0) }
    var finalUrl by remember { mutableStateOf("") }
    var mainStatus by remember { mutableStateOf("لم يُسجَّل خطأ HTTP للصفحة الرئيسية (WebView لا يكشف رمز النجاح).") }
    var domText by remember { mutableStateOf("لم يُفحص DOM بعد.") }
    var cookieNames by remember { mutableStateOf("") }
    val events = remember { mutableStateListOf<String>() }
    val handler = remember { Handler(Looper.getMainLooper()) }
    var disposed by remember { mutableStateOf(false) }

    fun log(message: String) {
        if (events.size < 20 && message !in events) events.add(message)
    }

    fun inspectDom(view: WebView) {
        if (disposed) return
        val url = view.url.orEmpty()
        if (!Vid3rbPlayerInspector.isAllowed(url)) return
        val script = "(function(){return JSON.stringify({ready:document.readyState," +
            "html:document.documentElement.outerHTML.slice(0,500000)});})();"
        view.evaluateJavascript(script) { raw ->
            if (disposed) return@evaluateJavascript
            domText = runCatching {
                val json = JSONObject(JSONTokener(raw).nextValue() as String)
                "readyState: ${json.getString("ready")}\n" +
                    HtmlSummary.of(json.getString("html"), url).toDisplayText()
            }.getOrElse { "تعذّرت قراءة DOM: ${it.javaClass.simpleName}" }
            cookieNames = CookieManager.getInstance().getCookie(url).orEmpty()
                .split(';')
                .map { it.substringBefore('=').trim() }
                .filter { it.isNotEmpty() }
                .joinToString()
        }
    }

    val webView = remember {
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = true
            settings.setSupportMultipleWindows(false)
            settings.javaScriptCanOpenWindowsAutomatically = false
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView, newProgress: Int) {
                    progress = newProgress
                }

                override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                    if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                        log("Console: ${Redactor.text(message.message()).take(200)}")
                    }
                    return true
                }
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (!request.isForMainFrame) return false
                    val target = request.url.toString()
                    val blocked = !Vid3rbPlayerInspector.isAllowed(target)
                    log((if (blocked) "مُنع الانتقال إلى " else "انتقال إلى ") + Redactor.url(target))
                    return blocked
                }

                override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                    finalUrl = Redactor.url(url)
                }

                override fun onPageFinished(view: WebView, url: String) {
                    finalUrl = Redactor.url(url)
                    // مهلة قصيرة حتى تضيف السكربتات عناصرها.
                    handler.removeCallbacksAndMessages(null)
                    handler.postDelayed({ inspectDom(view) }, 3000L)
                }

                override fun onReceivedHttpError(
                    view: WebView,
                    request: WebResourceRequest,
                    errorResponse: WebResourceResponse
                ) {
                    val label = Redactor.url(request.url.toString())
                    if (!request.isForMainFrame) {
                        log("HTTP ${errorResponse.statusCode} — $label")
                        return
                    }
                    val headers = Redactor.headers(
                        errorResponse.responseHeaders.orEmpty().entries.associate { it.key to listOf(it.value) }
                    )
                    mainStatus = "HTTP ${errorResponse.statusCode} ${errorResponse.reasonPhrase}\n" +
                        "Content-Type: ${errorResponse.mimeType}\n" +
                        headers.joinToString("\n") { "${it.first}: ${it.second}" }
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    log("خطأ ${error.errorCode} (${error.description}) — ${Redactor.url(request.url.toString())}")
                }
            }
            loadUrl(pageUrl)
        }
    }

    DisposableEffect(webView) {
        onDispose {
            disposed = true
            handler.removeCallbacksAndMessages(null)
            webView.stopLoading()
            webView.destroy()
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Text("— فحص WebView —", style = MaterialTheme.typography.titleMedium)
        AndroidView(factory = { webView }, modifier = Modifier.fillMaxWidth().height(260.dp))
        Button(onClick = { inspectDom(webView) }, modifier = Modifier.fillMaxWidth()) {
            Text("إعادة فحص DOM")
        }
        Text(
            buildString {
                appendLine("التحميل: $progress%")
                appendLine("العنوان النهائي: $finalUrl")
                appendLine("الصفحة الرئيسية: $mainStatus")
                appendLine("Cookies (الأسماء فقط): ${cookieNames.ifBlank { "لا يوجد" }}")
                appendLine("User-Agent: ${webView.settings.userAgentString}")
                appendLine()
                appendLine("أحداث التحميل:")
                if (events.isEmpty()) appendLine("لا توجد.") else events.forEach { appendLine(it) }
                appendLine()
                append(domText)
            },
            style = MaterialTheme.typography.bodySmall
        )
    }
}
