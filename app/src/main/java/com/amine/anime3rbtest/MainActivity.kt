package com.amine.anime3rbtest

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.amine.anime3rbtest.sources.SourcesPanel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { Anime3rbTestApp() }
    }
}

private fun isSupportedPlayerUrl(url: String): Boolean = runCatching {
    val uri = java.net.URI(url)
    uri.scheme.equals("https", true) && uri.host.equals("video.vid3rb.com", true)
}.getOrDefault(false)

@Composable
private fun Anime3rbTestApp() {
    val context = LocalContext.current
    var episodeUrl by remember { mutableStateOf("") }
    var animeId by remember { mutableStateOf("anime3rb_test") }
    var episodeId by remember { mutableStateOf("episode_test") }
    var selectedQuality by remember { mutableStateOf("720p") }
    var result by remember { mutableStateOf("أدخل رابط صفحة حلقة Anime3rb ثم اضغط تحليل الصفحة.") }
    var isLoading by remember { mutableStateOf(false) }
    var isSaving by remember { mutableStateOf(false) }
    var inspectedPage by remember { mutableStateOf<PageInspection?>(null) }
    var playerUrl by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val qualities = listOf("1080p", "720p", "480p", "360p", "240p")

    MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.Top
            ) {
                Text("Anime3rb Test", style = MaterialTheme.typography.headlineMedium)
                Spacer(Modifier.height(12.dp))
                SourcesPanel()
                Spacer(Modifier.height(16.dp))
                Vid3rbInspectorPanel()
                Spacer(Modifier.height(16.dp))
                ZipMp4TestPanel()
                Spacer(Modifier.height(16.dp))
                Text("فحص صفحة الحلقة وحفظ بياناتها التجريبية في Firestore.")
                Spacer(Modifier.height(20.dp))
                OutlinedTextField(
                    value = episodeUrl,
                    onValueChange = { episodeUrl = it; inspectedPage = null },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("رابط صفحة الحلقة") },
                    placeholder = { Text("https://anime3rb.com/episode/...") },
                    singleLine = true
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = animeId,
                    onValueChange = { animeId = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("معرّف الأنمي في Firestore") },
                    singleLine = true
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = episodeId,
                    onValueChange = { episodeId = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("معرّف الحلقة في Firestore") },
                    singleLine = true
                )
                Spacer(Modifier.height(16.dp))
                Text("الجودة المطلوبة", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    qualities.take(3).forEach { quality ->
                        FilterChip(selectedQuality == quality, { selectedQuality = quality }, label = { Text(quality) })
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    qualities.drop(3).forEach { quality ->
                        FilterChip(selectedQuality == quality, { selectedQuality = quality }, label = { Text(quality) })
                    }
                }
                Spacer(Modifier.height(20.dp))
                Button(
                    onClick = {
                        if (!isLoading && !isSaving) {
                            isLoading = true
                            inspectedPage = null
                            playerUrl = null
                            result = "جارٍ تحميل صفحة الحلقة..."
                            scope.launch {
                                try {
                                    val page = withContext(Dispatchers.IO) {
                                        Anime3rbPageInspector.inspect(episodeUrl)
                                    }
                                    val rendered = withContext(Dispatchers.Main) {
                                        Anime3rbRenderedInspector.inspect(context, page.finalUrl)
                                    }
                                    inspectedPage = page
                                    playerUrl = rendered.iframeUrls.firstOrNull { isSupportedPlayerUrl(it) }
                                    result = buildString {
                                        appendLine(page.message)
                                        appendLine()
                                        appendLine("العنوان: ${page.title}")
                                        if (page.description.isNotBlank()) appendLine("الوصف: ${page.description}")
                                        appendLine("الجودة المختارة: $selectedQuality")
                                        appendLine("الرابط النهائي للصفحة: ${page.finalUrl}")
                                        appendLine()
                                        appendLine("نتيجة فحص DOM بعد تشغيل JavaScript:")
                                        appendLine(rendered.message)
                                        val allFrames = (page.iframeUrls + rendered.iframeUrls).distinct()
                                        appendLine()
                                        appendLine("روابط iframe الظاهرة:")
                                        if (allFrames.isEmpty()) appendLine("لم تظهر روابط iframe.")
                                        else allFrames.forEachIndexed { index, url ->
                                            appendLine("${index + 1}. $url")
                                        }
                                    }
                                } catch (error: Exception) {
                                    result = "فشل التحليل: ${error.message ?: "خطأ غير معروف"}"
                                } finally {
                                    isLoading = false
                                }
                            }
                        }
                    },
                    enabled = !isLoading && !isSaving && episodeUrl.isNotBlank(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (isLoading) CircularProgressIndicator()
                    else Text("تحليل صفحة الحلقة")
                }

                if (playerUrl != null) {
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = { playerUrl = null },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("إغلاق المشغّل والعودة") }
                    val activePlayerUrl = playerUrl!!
                    val playerWebView = remember(activePlayerUrl) {
                        WebView(context).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.loadsImagesAutomatically = true
                            settings.mediaPlaybackRequiresUserGesture = true
                            CookieManager.getInstance().setAcceptCookie(true)
                            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                            webChromeClient = WebChromeClient()
                            webViewClient = WebViewClient()
                            loadUrl(activePlayerUrl)
                        }
                    }
                    DisposableEffect(playerWebView) {
                        onDispose {
                            playerWebView.stopLoading()
                            playerWebView.destroy()
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("مشغّل الحلقة", style = MaterialTheme.typography.titleMedium)
                    AndroidView(
                        factory = { playerWebView },
                        modifier = Modifier.fillMaxWidth().height(260.dp)
                    )
                }

                if (inspectedPage != null && playerUrl == null) {
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = {
                            if (!isSaving) {
                                isSaving = true
                                scope.launch {
                                    try {
                                        withContext(Dispatchers.IO) {
                                            FirestoreEpisodeRepository(context).saveAnime3rbPage(
                                                animeId.trim(), episodeId.trim(), inspectedPage!!, selectedQuality
                                            )
                                        }
                                        result += "\\n\\nتم حفظ بيانات الحلقة والسيرفر في Firestore بنجاح."
                                    } catch (error: Exception) {
                                        result += "\\n\\nتعذّر الحفظ: ${error.message ?: "خطأ غير معروف"}"
                                    } finally {
                                        isSaving = false
                                    }
                                }
                            }
                        },
                        enabled = !isSaving && !isLoading && animeId.isNotBlank() && episodeId.isNotBlank(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (isSaving) CircularProgressIndicator()
                        else Text("حفظ بيانات الحلقة في Firestore")
                    }
                }
                Spacer(Modifier.height(16.dp))
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(result, modifier = Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.height(16.dp))
                Text(
                    "Firestore يحتاج ملف google-services.json من مشروع Firebase. لا تحفظ أي بيانات تشغيل محمية أو روابط تتطلب تجاوز قيود الوصول.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}


@Composable
private fun Vid3rbInspectorPanel() {
    var playerPageUrl by remember { mutableStateOf("") }
    var reportText by remember { mutableStateOf("هذا فاحص مستقل لصفحات video.vid3rb.com، ولا يغيّر فاحص Anime3rb.") }
    var isInspecting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
            Text("فاحص صفحة المشغّل (Vid3rb)", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = playerPageUrl,
                onValueChange = { playerPageUrl = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("رابط صفحة video.vid3rb.com") },
                placeholder = { Text("https://video.vid3rb.com/player/...") },
                singleLine = true
            )
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = {
                    if (!isInspecting) {
                        isInspecting = true
                        reportText = "جارٍ فحص صفحة المشغّل..."
                        scope.launch {
                            try {
                                val report = withContext(Dispatchers.IO) {
                                    Vid3rbPlayerInspector.inspect(playerPageUrl)
                                }
                                reportText = buildString {
                                    appendLine(report.message)
                                    appendLine("HTTP: ${report.statusCode}")
                                    appendLine("العنوان: ${report.title}")
                                    if (report.responseHeaders.isNotEmpty()) {
                                        appendLine()
                                        appendLine("ترويسات الاستجابة الآمنة:")
                                        report.responseHeaders.forEach { appendLine(it) }
                                    }
                                    if (report.responsePreview.isNotBlank()) {
                                        appendLine()
                                        appendLine("مقتطف من رد الخادم:")
                                        appendLine(report.responsePreview)
                                    }
                                    if (report.description.isNotBlank()) appendLine("الوصف: ${report.description}")
                                    appendLine("عناصر video: ${report.videoElementCount}")
                                    appendLine("عناصر source: ${report.sourceElementCount}")
                                    appendLine()
                                    appendLine("ملفات JavaScript الخارجية:")
                                    if (report.scriptUrls.isEmpty()) appendLine("لا توجد ملفات ظاهرة.")
                                    else report.scriptUrls.forEach { appendLine(it) }
                                    appendLine()
                                    appendLine("إطارات iframe الثابتة:")
                                    if (report.iframeUrls.isEmpty()) appendLine("لا توجد إطارات ظاهرة.")
                                    else report.iframeUrls.forEach { appendLine(it) }
                                    appendLine()
                                    appendLine("معاينة بنية HTML (بعد حذف السكربتات وروابط الموارد):")
                                    appendLine(report.htmlPreview)
                                }
                            } catch (error: Exception) {
                                reportText = "فشل فحص صفحة المشغّل: ${error.message ?: "خطأ غير معروف"}"
                            } finally {
                                isInspecting = false
                            }
                        }
                    }
                },
                enabled = !isInspecting && playerPageUrl.isNotBlank(),
                modifier = Modifier.fillMaxWidth()
            ) {
                if (isInspecting) CircularProgressIndicator()
                else Text("فحص صفحة المشغّل")
            }
            Spacer(Modifier.height(8.dp))
            Text(reportText, style = MaterialTheme.typography.bodySmall)
        }
    }
}
