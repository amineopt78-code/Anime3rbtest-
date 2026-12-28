// SourcesPanel.kt — source picker + search + details + episodes + playback for the three providers.
// One Compose card, dropped into MainActivity above the existing test panels.
// Every provider call is wrapped separately, so an error in one source only shows its own message.
package com.amine.anime3rbtest.sources

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private const val EPISODES_PREVIEW = 40

// Servers (by code) that show a copy button next to them. Only AnimeWitcher fills serverCode/copyUrl.
private val COPY_BUTTON_SERVERS = setOf("PD", "MF", "MF2", "GF")

@Composable
fun SourcesPanel() {
    val sources = SourceRegistry.all
    var selectedId by remember { mutableStateOf(sources.first().id) }
    var query by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("اختر مصدرًا ثم ابحث عن أنمي.") }
    var results by remember { mutableStateOf<List<SourceSearchItem>>(emptyList()) }
    var details by remember { mutableStateOf<SourceAnimeDetails?>(null) }
    var showAllEpisodes by remember { mutableStateOf(false) }
    var activeEpisode by remember { mutableStateOf<SourceEpisode?>(null) }
    var linksResult by remember { mutableStateOf<SourceLinksResult?>(null) }
    var playing by remember { mutableStateOf<SourcePlayLink?>(null) }
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    // Bumped on every new request or source switch; answers from older requests are dropped.
    val ticket = remember { intArrayOf(0) }
    val source = sources.first { it.id == selectedId }

    fun <T> runTask(startMessage: String, work: suspend () -> T, onDone: (T) -> Unit) {
        ticket[0] += 1
        val mine = ticket[0]
        busy = true
        message = startMessage
        scope.launch {
            try {
                val value = work()
                if (mine == ticket[0]) onDone(value)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (mine == ticket[0]) message = describeError(e)
            } finally {
                if (mine == ticket[0]) busy = false
            }
        }
    }

    fun resetForSource() {
        ticket[0] += 1
        busy = false
        results = emptyList()
        details = null
        showAllEpisodes = false
        activeEpisode = null
        linksResult = null
        playing = null
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
            Text("المصادر", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                sources.forEach { candidate ->
                    FilterChip(
                        selected = candidate.id == selectedId,
                        onClick = {
                            if (candidate.id != selectedId) {
                                selectedId = candidate.id
                                resetForSource()
                                message = "تم اختيار ${candidate.displayName}. ابحث عن أنمي."
                            }
                        },
                        label = { Text(candidate.displayName) }
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("اسم الأنمي") },
                singleLine = true
            )
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = {
                    val src = source
                    val q = query.trim()
                    details = null
                    activeEpisode = null
                    linksResult = null
                    playing = null
                    runTask("جارٍ البحث في ${src.displayName}...", { src.search(q) }) { found ->
                        results = found
                        message = if (found.isEmpty()) {
                            "لا توجد نتائج لـ «$q» في ${src.displayName}."
                        } else {
                            "${found.size} نتيجة من ${src.displayName}."
                        }
                    }
                },
                enabled = !busy && query.isNotBlank(),
                modifier = Modifier.fillMaxWidth()
            ) {
                if (busy) CircularProgressIndicator(modifier = Modifier.height(20.dp)) else Text("بحث")
            }
            Spacer(Modifier.height(8.dp))
            Text(message, style = MaterialTheme.typography.bodySmall)

            if (details == null && results.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                results.take(40).forEach { item ->
                    OutlinedButton(
                        onClick = {
                            val src = source
                            activeEpisode = null
                            linksResult = null
                            playing = null
                            showAllEpisodes = false
                            runTask("جارٍ تحميل تفاصيل «${item.title}»...", { src.details(item.url) }) { loaded ->
                                details = loaded
                                message = if (loaded.episodes.isEmpty()) {
                                    "لا توجد حلقات متاحة لهذا العنوان في ${src.displayName}."
                                } else {
                                    "${loaded.episodes.size} حلقة في ${src.displayName}."
                                }
                            }
                        },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(listOfNotNull(item.title, item.note).joinToString(" — "))
                    }
                }
            }

            val shown = details
            if (shown != null) {
                Spacer(Modifier.height(12.dp))
                TextButton(onClick = {
                    ticket[0] += 1
                    busy = false
                    details = null
                    activeEpisode = null
                    linksResult = null
                    playing = null
                    message = "${results.size} نتيجة من ${source.displayName}."
                }) { Text("← العودة إلى النتائج") }
                Text(shown.title, style = MaterialTheme.typography.titleMedium)
                val meta = listOfNotNull(shown.year?.toString(), shown.status).joinToString(" · ")
                if (meta.isNotEmpty()) Text(meta, style = MaterialTheme.typography.bodySmall)
                if (shown.tags.isNotEmpty()) {
                    Text(shown.tags.joinToString("، "), style = MaterialTheme.typography.bodySmall)
                }
                if (shown.plot.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(shown.plot, style = MaterialTheme.typography.bodySmall, maxLines = 8)
                }
                Spacer(Modifier.height(8.dp))
                Text("الحلقات", style = MaterialTheme.typography.titleSmall)
                val episodes = if (showAllEpisodes) shown.episodes else shown.episodes.take(EPISODES_PREVIEW)
                episodes.forEach { episode ->
                    TextButton(
                        onClick = {
                            val src = source
                            linksResult = null
                            playing = null
                            runTask("جارٍ جلب روابط «${episode.title}»...", { src.links(episode) }) { found ->
                                activeEpisode = episode
                                linksResult = found
                                message = if (found.links.isEmpty()) {
                                    "لم أحصل على أي رابط تشغيل لهذه الحلقة من ${src.displayName}."
                                } else {
                                    "${found.links.size} رابط تشغيل."
                                }
                            }
                        },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            listOfNotNull(episode.number?.toString(), episode.title)
                                .distinct().joinToString(" — ")
                        )
                    }
                }
                if (!showAllEpisodes && shown.episodes.size > EPISODES_PREVIEW) {
                    TextButton(onClick = { showAllEpisodes = true }) {
                        Text("عرض كل الحلقات (${shown.episodes.size})")
                    }
                }
            }

            val found = linksResult
            if (found != null) {
                Spacer(Modifier.height(12.dp))
                Text(
                    "روابط ${activeEpisode?.title.orEmpty()}",
                    style = MaterialTheme.typography.titleSmall
                )
                found.links.forEach { link ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(
                            onClick = { playing = link },
                            modifier = Modifier.weight(1f)
                        ) { Text("${link.label}  [${kindLabel(link.kind)}]") }
                        val copyUrl = link.copyUrl
                        if (copyUrl != null && link.serverCode in COPY_BUTTON_SERVERS) {
                            Button(onClick = {
                                clipboard.setText(AnnotatedString(copyUrl))
                                message = "تم نسخ رابط ${link.serverCode}."
                            }) { Text("نسخ") }
                        }
                    }
                }
                found.notes.forEach { note ->
                    Text("• $note", style = MaterialTheme.typography.bodySmall)
                }
            }

            val active = playing
            if (active != null) {
                Spacer(Modifier.height(12.dp))
                Button(onClick = { playing = null }, modifier = Modifier.fillMaxWidth()) {
                    Text("إغلاق المشغّل")
                }
                Spacer(Modifier.height(8.dp))
                SourcePlayerView(active)
            }
        }
    }
}

private fun kindLabel(kind: PlayKind): String = when (kind) {
    PlayKind.DIRECT -> "ملف مباشر"
    PlayKind.HLS -> "HLS"
    PlayKind.EMBED -> "صفحة ويب"
}

private fun describeError(e: Exception): String = when (e) {
    is SourceException -> e.message ?: "خطأ في المصدر."
    else -> "خطأ غير متوقع (${e.javaClass.simpleName}): ${e.message.orEmpty()}"
}

@Composable
private fun SourcePlayerView(link: SourcePlayLink) {
    if (link.kind == PlayKind.EMBED) EmbedPlayer(link) else MediaPlayer(link)
}

@Composable
private fun MediaPlayer(link: SourcePlayLink) {
    val context = LocalContext.current
    var playbackFailure by remember(link) { mutableStateOf<String?>(null) }
    val exoPlayer = remember(link) {
        val dataSourceFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(false)
            .setDefaultRequestProperties(link.headers)
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .build()
            .apply {
                setMediaItem(MediaItem.fromUri(link.url))
                prepare()
                playWhenReady = true
            }
    }
    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                playbackFailure = "تعذّر التشغيل (${error.errorCodeName}). قد يرفض الخادم الطلب أو يكون الرابط منتهيًا."
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
            exoPlayer.release()
        }
    }
    Text("مشغّل Media3 — ${link.label}", style = MaterialTheme.typography.titleSmall)
    AndroidView(
        factory = { PlayerView(it).apply { player = exoPlayer } },
        modifier = Modifier.fillMaxWidth().height(240.dp)
    )
    playbackFailure?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun EmbedPlayer(link: SourcePlayLink) {
    val context = LocalContext.current
    val webView = remember(link) {
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = true
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                // Stay on HTTPS only; anything else (intent:, http:) is blocked.
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                    !request.url.scheme.equals("https", ignoreCase = true)
            }
            val referer = link.headers["Referer"]
            if (referer != null) loadUrl(link.url, mapOf("Referer" to referer)) else loadUrl(link.url)
        }
    }
    DisposableEffect(webView) {
        onDispose {
            webView.stopLoading()
            webView.destroy()
        }
    }
    Text("صفحة المشغّل — ${link.label}", style = MaterialTheme.typography.titleSmall)
    AndroidView(
        factory = { webView },
        modifier = Modifier.fillMaxWidth().height(260.dp)
    )
}