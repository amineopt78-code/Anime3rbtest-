package com.amine.anime3rbtest

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun mb(bytes: Long) = bytes / 1_048_576

@Composable
fun ZipMp4TestPanel() {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var shareUrl by remember { mutableStateOf("https://www.mediafire.com/file/qabvdy6ovledyjk/DBSB_EP_01_HD.zip/file") }
    var status by remember { mutableStateOf("أدخل الرابط ثم اضغط «فحص الرابط».") }
    var busy by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf<ZipMp4Inspection?>(null) }
    var streamUrl by remember { mutableStateOf(StreamSession.url) }
    var progress by remember { mutableStateOf("") }
    var firstFrame by remember { mutableStateOf("") }
    var startedAt by remember { mutableStateOf(0L) }

    fun stopStream(message: String) {
        StreamSession.stop()
        context.stopService(Intent(context, StreamService::class.java))
        streamUrl = null
        progress = ""
        status = message
    }

    val player = remember(streamUrl) {
        streamUrl?.let { url ->
            // Long read timeout: a forward seek in DEFLATE waits for the inflater to get there.
            val http = DefaultHttpDataSource.Factory().setReadTimeoutMs(10 * 60_000)
            ExoPlayer.Builder(context)
                .setMediaSourceFactory(DefaultMediaSourceFactory(context).setDataSourceFactory(http))
                .build().apply {
                    setMediaItem(MediaItem.fromUri(url))
                    prepare()
                    playWhenReady = true
                }
        }
    }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                status = "خطأ في التشغيل: ${error.errorCodeName}"
            }

            override fun onRenderedFirstFrame() {
                if (startedAt == 0L) return
                val seconds = (SystemClock.elapsedRealtime() - startedAt) / 1000.0
                val before = StreamSession.extractor?.let { if (it.finished) "لا" else "نعم" } ?: "STORE"
                firstFrame = "أول صورة بعد $seconds ث | قبل اكتمال الفك: $before"
                startedAt = 0L
            }
        }
        player?.addListener(listener)
        onDispose { player?.release() }
    }

    LaunchedEffect(streamUrl) {
        while (streamUrl != null) {
            if (StreamSession.url != streamUrl) {
                streamUrl = null
                status = "تم إيقاف الخدمة؛ الرابط لم يعد صالحًا."
                break
            }
            StreamSession.extractor?.let { e ->
                val total = info?.videoLength ?: e.available
                progress = buildString {
                    appendLine("فك الضغط: ${mb(e.available)} / ${mb(total)} MB${if (e.finished) " (اكتمل)" else ""}")
                    appendLine("نُزّل من البيانات المضغوطة: ${mb(e.downloaded)} MB")
                    appendLine("التخزين المؤقت: ${mb(e.output.length())} MB | إعادة الاتصال: ${e.reconnects}")
                    if (e.moovFirst() == false) appendLine("تنبيه: فهرس moov ليس في البداية؛ قد لا يبدأ التشغيل قبل اكتمال الفك.")
                    e.error?.let { append("خطأ: $it") }
                }
            }
            delay(500)
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("اختبار ZIP → MP4 (STORE و DEFLATE)", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(
                value = shareUrl,
                onValueChange = { shareUrl = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("رابط ملف ZIP على MediaFire") },
                singleLine = true
            )
            Button(
                onClick = {
                    busy = true
                    info = null
                    firstFrame = ""
                    stopStream("جارٍ الفحص...")
                    scope.launch {
                        try {
                            val report = withContext(Dispatchers.IO) { MediaFireZipRangeInspector.inspect(shareUrl) }
                            info = report
                            status = "${report.entryName}\n" +
                                "الضغط: ${if (report.isStored) "STORE" else "DEFLATE"} | الحجم: ${mb(report.videoLength)} MB | HTTP ${report.rangeStatus}" +
                                if (report.isStored) "" else "\nسيُنزّل ${mb(report.videoCompressedLength)} MB تدريجيًا ويُحفظ الفيديو مؤقتًا. التقديم لما لم يُفك بعد ينتظر."
                        } catch (error: Exception) {
                            status = "فشل الفحص: ${error.message}"
                        } finally {
                            busy = false
                        }
                    }
                },
                enabled = !busy && shareUrl.isNotBlank(),
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (busy) "..." else "فحص الرابط") }
            Button(
                onClick = {
                    val report = info ?: return@Button
                    busy = true
                    startedAt = SystemClock.elapsedRealtime()
                    scope.launch {
                        try {
                            val url = withContext(Dispatchers.IO) { StreamSession.start(context.applicationContext, report) }
                            val service = Intent(context, StreamService::class.java)
                            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(service)
                            else context.startService(service)
                            streamUrl = url
                        } catch (error: Exception) {
                            stopStream("تعذّر بدء التشغيل: ${error.message}")
                        } finally {
                            busy = false
                        }
                    }
                },
                enabled = !busy && info != null && streamUrl == null,
                modifier = Modifier.fillMaxWidth()
            ) { Text("بدء التشغيل") }
            Text(status, style = MaterialTheme.typography.bodySmall)
            if (firstFrame.isNotEmpty()) Text(firstFrame, style = MaterialTheme.typography.bodySmall)
            if (progress.isNotEmpty()) Text(progress, style = MaterialTheme.typography.bodySmall)
            streamUrl?.let { url ->
                AndroidView(
                    factory = { PlayerView(it) },
                    update = { it.player = player },
                    modifier = Modifier.fillMaxWidth().height(240.dp)
                )
                SelectionContainer { Text(url, style = MaterialTheme.typography.bodySmall) }
                Text("يعمل على هذا الهاتف فقط وما دامت الخدمة تعمل.", style = MaterialTheme.typography.bodySmall)
                Button(
                    onClick = { clipboard.setText(AnnotatedString(url)) },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("نسخ الرابط") }
                Button(
                    onClick = {
                        player?.pause()
                        val view = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(url), "video/mp4")
                        runCatching { context.startActivity(Intent.createChooser(view, "فتح بمشغل خارجي")) }
                            .onFailure { status = "لا يوجد مشغل خارجي مناسب." }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("فتح في مشغل خارجي") }
                Button(
                    onClick = { stopStream("توقفت الخدمة وحُذف الملف المؤقت؛ الرابط لم يعد صالحًا.") },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("إيقاف وحذف") }
            }
        }
    }
}
