package com.amine.anime3rbtest

import android.annotation.SuppressLint
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.zip.ZipFile

private data class ExtractedVideo(val file: File, val entryName: String)

@Composable
fun ZipMp4TestPanel() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var shareUrl by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("اختبار ZIP مستقل: أدخل رابط مشاركة MediaFire لملف تملك حق استخدامه.") }
    var busy by remember { mutableStateOf(false) }
    var streamUrl by remember { mutableStateOf<String?>(null) }
    var server by remember { mutableStateOf<LocalMp4Server?>(null) }

    DisposableEffect(server) {
        onDispose { server?.stop() }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("اختبار ZIP → MP4", style = MaterialTheme.typography.titleMedium)
            Text(
                "ينزّل الأرشيف كاملًا إلى مساحة التطبيق، يستخرج أول MP4 صالح، ثم يقدّمه عبر رابط محلي يدعم طلبات Range.",
                style = MaterialTheme.typography.bodySmall
            )
            OutlinedTextField(
                value = shareUrl,
                onValueChange = { shareUrl = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("رابط مشاركة MediaFire") },
                placeholder = { Text("https://www.mediafire.com/file/...") },
                singleLine = true
            )
            Button(
                onClick = {
                    if (!busy) {
                        busy = true
                        streamUrl = null
                        status = "جارٍ التحقق من رابط المشاركة..."
                        scope.launch {
                            try {
                                val extracted = withContext(Dispatchers.IO) {
                                    MediaFireZipExtractor.downloadAndExtract(shareUrl, context.cacheDir)
                                }
                                server?.stop()
                                val localServer = LocalMp4Server(extracted.file)
                                withContext(Dispatchers.IO) { localServer.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false) }
                                server = localServer
                                streamUrl = "http://127.0.0.1:${localServer.listeningPort}/video.mp4"
                                status = "تم استخراج الملف: ${extracted.entryName}\nالحجم: ${extracted.file.length() / (1024 * 1024)} MB\nالرابط المحلي جاهز للتشغيل."
                            } catch (error: Exception) {
                                status = "تعذّر إكمال الاختبار: ${error.message ?: "خطأ غير معروف"}"
                            } finally {
                                busy = false
                            }
                        }
                    }
                },
                enabled = !busy && shareUrl.isNotBlank(),
                modifier = Modifier.fillMaxWidth()
            ) {
                if (busy) CircularProgressIndicator()
                else Text("استخراج MP4 وإنشاء رابط تشغيل محلي")
            }
            Text(status, style = MaterialTheme.typography.bodySmall)
            streamUrl?.let { url ->
                Text("رابط البث المحلي: $url", style = MaterialTheme.typography.bodySmall)
                Text("هذا الرابط يعمل داخل الهاتف فقط، وليس رابطًا عامًا على الإنترنت.", style = MaterialTheme.typography.bodySmall)
                val activeUrl = url
                val player = remember(activeUrl) {
                    WebView(context).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.mediaPlaybackRequiresUserGesture = true
                        webChromeClient = WebChromeClient()
                        webViewClient = WebViewClient()
                        loadUrl(activeUrl)
                    }
                }
                DisposableEffect(player) {
                    onDispose {
                        player.stopLoading()
                        player.destroy()
                    }
                }
                AndroidView(
                    factory = { player },
                    modifier = Modifier.fillMaxWidth().height(240.dp)
                )
            }
        }
    }
}

private object MediaFireZipExtractor {
    private const val MAX_ARCHIVE_BYTES = 1_500L * 1024L * 1024L
    private const val MAX_VIDEO_BYTES = 2_000L * 1024L * 1024L

    private fun validateShareUrl(raw: String): URL {
        val uri = URI(raw.trim())
        require(uri.scheme.equals("https", true)) { "استخدم رابط HTTPS." }
        val host = uri.host?.lowercase().orEmpty()
        require(host == "mediafire.com" || host == "www.mediafire.com") {
            "هذا الاختبار يقبل روابط مشاركة MediaFire فقط."
        }
        require(Regex("^/file/[A-Za-z0-9]+(?:/.*)?$").matches(uri.path.orEmpty())) {
            "صيغة رابط المشاركة غير معروفة."
        }
        return uri.toURL()
    }

    private fun resolvePublicDownloadUrl(shareUrl: URL): URL {
        val document = Jsoup.connect(shareUrl.toString())
            .userAgent("Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
            .timeout(30_000)
            .followRedirects(true)
            .get()

        val button = document.selectFirst("a#downloadButton")
            ?: document.selectFirst("a[aria-label='Download file']")
            ?: document.selectFirst("#download_link a")
            ?: error("لم يظهر زر تنزيل عام في الصفحة. قد تتطلب الصفحة تفاعلًا أو تحققًا؛ لن نحاول تجاوزه.")

        val raw = button.absUrl("href").ifBlank { button.attr("href") }
        require(raw.isNotBlank()) { "زر التنزيل لا يحتوي على رابط مباشر ظاهر." }
        val resolved = URL(shareUrl, raw)
        val host = resolved.host.lowercase()
        require(resolved.protocol.equals("https", true) && host.endsWith(".mediafire.com")) {
            "عنوان التنزيل الناتج ليس من نطاق MediaFire."
        }
        return resolved
    }

    fun downloadAndExtract(rawShareUrl: String, cacheDir: File): ExtractedVideo {
        val shareUrl = validateShareUrl(rawShareUrl)
        val downloadUrl = resolvePublicDownloadUrl(shareUrl)
        val archive = File.createTempFile("mf-archive-", ".zip", cacheDir)
        try {
            val connection = (downloadUrl.openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 60_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            try {
                val code = connection.responseCode
                require(code == HttpURLConnection.HTTP_OK) { "خادم التنزيل أعاد HTTP $code." }
                val length = connection.contentLengthLong
                require(length <= 0L || length <= MAX_ARCHIVE_BYTES) {
                    "حجم الأرشيف يتجاوز حد الاختبار (1.5 GB)."
                }
                BufferedInputStream(connection.inputStream).use { input ->
                    FileOutputStream(archive).use { output ->
                        val buffer = ByteArray(128 * 1024)
                        var total = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            require(total <= MAX_ARCHIVE_BYTES) { "تجاوز الأرشيف حد الحجم المسموح." }
                            output.write(buffer, 0, count)
                        }
                    }
                }
            } finally {
                connection.disconnect()
            }

            FileInputStream(archive).use { input ->
                val signature = ByteArray(4)
                require(input.read(signature) == 4 && signature[0] == 'P'.code.toByte() &&
                    signature[1] == 'K'.code.toByte()) {
                    "الاستجابة ليست ملف ZIP صالحًا؛ قد تكون صفحة HTML أو رسالة رفض."
                }
            }

            ZipFile(archive).use { zip ->
                val candidates = zip.entries().asSequence()
                    .filter { !it.isDirectory && it.name.lowercase().endsWith(".mp4") }
                    .filter { !it.name.startsWith("/") && !it.name.split('/').any { part -> part == ".." } }
                    .toList()
                require(candidates.isNotEmpty()) { "لم يتم العثور على ملف MP4 داخل الأرشيف." }
                val entry = candidates.first()
                require(entry.size in 1L..MAX_VIDEO_BYTES) { "حجم ملف MP4 غير صالح أو أكبر من حد الاختبار." }
                require(entry.compressedSize > 0L && entry.size / entry.compressedSize.coerceAtLeast(1L) <= 200L) {
                    "نسبة ضغط الملف مرتفعة بشكل غير آمن."
                }

                val outputFile = File.createTempFile("extracted-video-", ".mp4", cacheDir)
                try {
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(outputFile).use { output ->
                            val buffer = ByteArray(128 * 1024)
                            var total = 0L
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                total += count
                                require(total <= MAX_VIDEO_BYTES) { "تجاوز الفيديو حد الحجم المسموح." }
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                    RandomAccessFileHeader.verifyMp4(outputFile)
                    return ExtractedVideo(outputFile, entry.name)
                } catch (error: Exception) {
                    outputFile.delete()
                    throw error
                }
            }
        } finally {
            archive.delete()
        }
    }
}

private object RandomAccessFileHeader {
    fun verifyMp4(file: File) {
        require(file.length() >= 12L) { "ملف الفيديو أقصر من أن يكون MP4 صالحًا." }
        FileInputStream(file).use { input ->
            val header = ByteArray(12)
            require(input.read(header) == header.size && String(header, 4, 4, Charsets.US_ASCII) == "ftyp") {
                "الملف الذي انتهى بـ .mp4 لا يحمل ترويسة MP4 متوقعة."
            }
        }
    }
}

private class LocalMp4Server(private val videoFile: File) : NanoHTTPD("127.0.0.1", 0) {
    override fun serve(session: IHTTPSession): Response {
        if (session.method != Method.GET && session.method != Method.HEAD) {
            return newFixedLengthResponse(Response.Status.METHOD_NOT_ALLOWED, "text/plain", "Method not allowed")
        }
        if (session.uri != "/video.mp4" || !videoFile.isFile) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found")
        }

        val total = videoFile.length()
        val range = session.headers["range"]
        if (range.isNullOrBlank()) {
            val body = if (session.method == Method.HEAD) null else FileInputStream(videoFile)
            return newFixedLengthResponse(Response.Status.OK, "video/mp4", body, if (body == null) 0L else total).apply {
                addHeader("Accept-Ranges", "bytes")
                addHeader("Content-Length", total.toString())
                addHeader("Content-Disposition", "inline; filename=video.mp4")
                addHeader("Cache-Control", "no-store")
            }
        }

        val match = Regex("^bytes=(\\d*)-(\\d*)$").matchEntire(range.trim())
            ?: return newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, "text/plain", "")
        val first = match.groupValues[1]
        val last = match.groupValues[2]
        val start: Long
        val end: Long
        if (first.isBlank()) {
            val suffix = last.toLongOrNull() ?: 0L
            if (suffix <= 0L) return newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, "text/plain", "")
            start = (total - suffix).coerceAtLeast(0L)
            end = total - 1L
        } else {
            start = first.toLongOrNull() ?: total
            end = if (last.isBlank()) total - 1L else (last.toLongOrNull() ?: -1L).coerceAtMost(total - 1L)
        }
        if (start < 0L || start >= total || end < start) {
            return newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, "text/plain", "").apply {
                addHeader("Content-Range", "bytes */$total")
            }
        }

        val length = end - start + 1L
        val body = if (session.method == Method.HEAD) null else FileInputStream(videoFile).apply {
            var skipped = 0L
            while (skipped < start) {
                val count = skip(start - skipped)
                if (count <= 0L) break
                skipped += count
            }
            if (skipped != start) close()
        }
        if (session.method == Method.GET && body == null) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", "Unable to seek file")
        }
        return newFixedLengthResponse(Response.Status.PARTIAL_CONTENT, "video/mp4", body, if (body == null) 0L else length).apply {
            addHeader("Accept-Ranges", "bytes")
            addHeader("Content-Range", "bytes $start-$end/$total")
            addHeader("Content-Length", length.toString())
            addHeader("Content-Disposition", "inline; filename=video.mp4")
            addHeader("Cache-Control", "no-store")
        }
    }
}
