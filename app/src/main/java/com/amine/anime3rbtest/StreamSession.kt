package com.amine.anime3rbtest

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import java.io.File
import java.util.UUID

/** Owns the proxy and temp file outside the UI, so the local link survives leaving the screen. */
internal object StreamSession {
    @Volatile var url: String? = null; private set
    @Volatile var extractor: DeflateExtractor? = null; private set
    private var server: ZipMp4RangeServer? = null

    @Synchronized
    fun start(context: Context, info: ZipMp4Inspection): String {
        stop()
        val dir = File(context.cacheDir, "zipstream").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val refresh = {
            MediaFireZipRangeInspector.resolvePublicDownloadUrl(
                MediaFireZipRangeInspector.validateShareUrl(info.shareUrl)
            )
        }
        val inflate = if (info.isStored) null else {
            require(dir.usableSpace > info.videoLength + 100L * 1024 * 1024) {
                "لا توجد مساحة كافية: يلزم ${info.videoLength / 1_048_576 + 100} MB."
            }
            DeflateExtractor(info, File(dir, "video.mp4"), refresh)
        }
        val path = "/${UUID.randomUUID()}/video.mp4"
        val local = ZipMp4RangeServer(info, refresh, inflate, path)
        local.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        inflate?.start()
        server = local
        extractor = inflate
        return "http://127.0.0.1:${local.listeningPort}$path".also { url = it }
    }

    @Synchronized
    fun stop() {
        url = null
        server?.stop()
        server = null
        extractor?.cancel()
        extractor = null
    }
}
