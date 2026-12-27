package com.amine.anime3rbtest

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
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ZipMp4TestPanel() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var shareUrl by remember { mutableStateOf("https://www.mediafire.com/file/qabvdy6ovledyjk/DBSB_EP_01_HD.zip/file") }
    var status by remember {
        mutableStateOf(
            "اختبار Range مباشر: لا يتم تنزيل ZIP أو MP4 إلى ذاكرة الهاتف. سيُقرأ فهرس ZIP وأجزاء الفيديو المطلوبة فقط."
        )
    }
    var busy by remember { mutableStateOf(false) }
    var streamUrl by remember { mutableStateOf<String?>(null) }
    var inspection by remember { mutableStateOf<ZipMp4Inspection?>(null) }
    var server by remember { mutableStateOf<ZipMp4RangeServer?>(null) }

    DisposableEffect(server) {
        onDispose { server?.stop() }
    }

    val player = remember(streamUrl) {
        streamUrl?.let { url ->
            ExoPlayer.Builder(context).build().apply {
                setMediaItem(MediaItem.fromUri(url))
                prepare()
                playWhenReady = true
            }
        }
    }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                status = "خطأ في التشغيل (${error.errorCodeName}): تحقق من الاتصال ثم أعد فحص الرابط."
            }
        }
        player?.addListener(listener)
        onDispose { player?.release() }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("اختبار ZIP → MP4 عبر HTTP Range", style = MaterialTheme.typography.titleMedium)
            Text(
                "يقرأ التطبيق نهاية ZIP وفهرسه فقط، ويتحقق من أن MP4 مخزّن بطريقة STORE وأن MediaFire يعيد HTTP 206. بعد ذلك يحوّل طلبات ExoPlayer إلى Range على ملف ZIP الأصلي.",
                style = MaterialTheme.typography.bodySmall
            )
            OutlinedTextField(
                value = shareUrl,
                onValueChange = { shareUrl = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("رابط ملف ZIP على MediaFire") },
                placeholder = { Text("https://www.mediafire.com/file/...") },
                singleLine = true
            )
            Button(
                onClick = {
                    if (!busy) {
                        busy = true
                        streamUrl = null
                        inspection = null
                        server?.stop()
                        server = null
                        status = "جارٍ فحص رابط MediaFire وطلبات Range وفهرس ZIP..."
                        scope.launch {
                            try {
                                val report = withContext(Dispatchers.IO) {
                                    MediaFireZipRangeInspector.inspect(shareUrl)
                                }
                                inspection = report
                                if (!report.isStored) {
                                    status = buildString {
                                        appendLine("تم الوصول إلى الأرشيف وقراءة فهرسه بنجاح.")
                                        appendLine("ملف الفيديو: ${report.entryName}")
                                        appendLine("طريقة الضغط: DEFLATE (${report.compressionMethod})")
                                        appendLine("الحجم: ${report.videoLength / (1024 * 1024)} MB")
                                        appendLine("Range: HTTP ${report.rangeStatus}")
                                        appendLine()
                                        append("لا يمكن تمرير بيانات DEFLATE مباشرة إلى ExoPlayer. لم يتم تنزيل الفيديو.")
                                    }
                                } else {
                                    status = buildString {
                                        appendLine("نجح الفحص الأولي.")
                                        appendLine("ملف ZIP يدعم Range: نعم (HTTP ${report.rangeStatus})")
                                        appendLine("ملف MP4: ${report.entryName}")
                                        appendLine("طريقة الضغط: STORE (0)")
                                        appendLine("حجم الأرشيف: ${report.archiveLength / (1024 * 1024)} MB")
                                        appendLine("حجم الفيديو: ${report.videoLength / (1024 * 1024)} MB")
                                        appendLine("موضع الفيديو داخل ZIP: ${report.videoOffset}")
                                        appendLine()
                                        append("اضغط «بدء التشغيل».")
                                    }
                                }
                            } catch (error: Exception) {
                                status = "فشل فحص Range/ZIP: ${error.message ?: "خطأ غير معروف"}"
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
                else Text("فحص الرابط")
            }
            Button(
                onClick = {
                    val report = inspection ?: return@Button
                    busy = true
                    scope.launch {
                        try {
                            val localServer = ZipMp4RangeServer(report)
                            withContext(Dispatchers.IO) {
                                localServer.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
                            }
                            server = localServer
                            streamUrl = "http://127.0.0.1:${localServer.listeningPort}/video.mp4"
                        } catch (error: Exception) {
                            status = "تعذّر بدء الوسيط المحلي: ${error.message}"
                        } finally {
                            busy = false
                        }
                    }
                },
                enabled = !busy && streamUrl == null && inspection?.isStored == true,
                modifier = Modifier.fillMaxWidth()
            ) { Text("بدء التشغيل") }
            Text(status, style = MaterialTheme.typography.bodySmall)
            inspection?.let { report ->
                Text(
                    "نتيجة الفحص: ${if (report.isStored) "STORE" else "DEFLATE"} | HTTP ${report.rangeStatus} | ${report.entryName}",
                    style = MaterialTheme.typography.labelMedium
                )
            }
            player?.let { activePlayer ->
                Text("مشغّل Media3 ExoPlayer", style = MaterialTheme.typography.titleSmall)
                AndroidView(
                    factory = { PlayerView(context).apply { this.player = activePlayer } },
                    update = { it.player = activePlayer },
                    modifier = Modifier.fillMaxWidth().height(240.dp)
                )
                Button(
                    onClick = {
                        activePlayer.pause()
                        streamUrl = null
                        server?.stop()
                        server = null
                        status = "تم إيقاف الوسيط المحلي."
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("إيقاف الاختبار") }
            }
            Text(
                "مهم: الرابط المحلي يعمل داخل الهاتف فقط. لا يتم حفظ ZIP أو MP4 في التخزين؛ لكن Media3 قد يطلب أجزاء متفرقة حسب التشغيل والتقديم.",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}
