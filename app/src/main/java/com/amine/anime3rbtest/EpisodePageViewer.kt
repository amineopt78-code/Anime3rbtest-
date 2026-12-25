package com.amine.anime3rbtest

import android.annotation.SuppressLint
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.net.URI

fun isAnime3rbPageUrl(url: String): Boolean = runCatching {
    val uri = URI(url)
    val host = uri.host.lowercase()
    uri.scheme.equals("https", true) && (host == "anime3rb.com" || host.endsWith(".anime3rb.com"))
}.getOrDefault(false)

/** يعرض صفحة الحلقة كما هي، فيعمل المشغّل داخل موقعه. لا يستخرج روابط ولا يعدّل الطلبات. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun EpisodePageViewer(pageUrl: String, onClose: () -> Unit) {
    val context = LocalContext.current
    var progress by remember { mutableStateOf(0) }
    var fullScreenView by remember { mutableStateOf<View?>(null) }
    var fullScreenCallback by remember { mutableStateOf<WebChromeClient.CustomViewCallback?>(null) }

    val webView = remember {
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = true
            settings.setSupportMultipleWindows(false)
            settings.javaScriptCanOpenWindowsAutomatically = false
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

            webViewClient = object : WebViewClient() {
                // يمنع الإعلانات من نقل الصفحة الرئيسية خارج الموقع.
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                    request.isForMainFrame && !isAnime3rbPageUrl(request.url.toString())
            }
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView, newProgress: Int) {
                    progress = newProgress
                }

                override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                    fullScreenView = view
                    fullScreenCallback = callback
                }

                override fun onHideCustomView() {
                    fullScreenView = null
                    fullScreenCallback = null
                }
            }
            loadUrl(pageUrl)
        }
    }

    DisposableEffect(webView) {
        onDispose {
            webView.stopLoading()
            webView.destroy()
        }
    }

    // زر الرجوع: يغلق ملء الشاشة أولًا، ثم يرجع داخل الموقع، ثم يغلق العارض.
    fun back() {
        when {
            fullScreenView != null -> fullScreenCallback?.onCustomViewHidden()
                .also { fullScreenView = null }
            webView.canGoBack() -> webView.goBack()
            else -> onClose()
        }
    }

    Dialog(
        onDismissRequest = { back() },
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)
    ) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Box {
                Column(modifier = Modifier.fillMaxSize()) {
                    Button(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text("إغلاق") }
                    if (progress < 100) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    AndroidView(factory = { webView }, modifier = Modifier.fillMaxWidth().weight(1f))
                }
                fullScreenView?.let { video ->
                    key(video) {
                        AndroidView(
                            factory = { viewContext -> FrameLayout(viewContext).apply { addView(video) } },
                            onRelease = { it.removeAllViews() },
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
            }
        }
    }
}
