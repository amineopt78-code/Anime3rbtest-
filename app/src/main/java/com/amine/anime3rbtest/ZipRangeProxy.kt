package com.amine.anime3rbtest

import fi.iki.elonen.NanoHTTPD
import org.jsoup.Jsoup
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.util.Locale

internal data class ZipMp4Inspection(
    val shareUrl: String,
    val directUrl: URL,
    val archiveLength: Long,
    val entryName: String,
    val compressionMethod: Int,
    val videoLength: Long,
    val videoOffset: Long,
    val rangeStatus: Int,
    val crc32: Long = -1L,
    val videoCompressedLength: Long = videoLength
) {
    val isStored: Boolean get() = compressionMethod == 0
}

internal object MediaFireZipRangeInspector {
    private const val MAX_TAIL_BYTES = 65_557
    private const val MAX_CENTRAL_DIRECTORY_BYTES = 16L * 1024L * 1024L
    private const val MAX_VIDEO_BYTES = 0xfffffffeL
    private val contentRangePattern = Regex("bytes (\\d+)-(\\d+)/(\\d+)", RegexOption.IGNORE_CASE)

    fun inspect(rawShareUrl: String): ZipMp4Inspection {
        val share = validateShareUrl(rawShareUrl)
        return inspectDirect(share.toString(), resolvePublicDownloadUrl(share))
    }

    /** Reusable for any direct URL that honours Range; no MediaFire specifics here. */
    fun inspectDirect(shareUrl: String, direct: URL): ZipMp4Inspection {
        val tail = requestRange(direct, "bytes=-$MAX_TAIL_BYTES")
        val eocdIndex = findEocd(tail.bytes)
        val eocd = tail.bytes
        val diskNumber = u16(eocd, eocdIndex + 4)
        val centralDisk = u16(eocd, eocdIndex + 6)
        val entriesOnDisk = u16(eocd, eocdIndex + 8)
        val entryCount = u16(eocd, eocdIndex + 10)
        val centralSize = u32(eocd, eocdIndex + 12)
        val centralOffset = u32(eocd, eocdIndex + 16)

        require(diskNumber == 0 && centralDisk == 0 && entriesOnDisk == entryCount) {
            "الأرشيف متعدد الأجزاء غير مدعوم في هذا الاختبار."
        }
        require(entryCount != 0xffff && centralSize != 0xffffffffL && centralOffset != 0xffffffffL) {
            "هذا أرشيف ZIP64؛ لم نفعّل دعمه في النسخة التجريبية."
        }
        require(centralSize in 1L..MAX_CENTRAL_DIRECTORY_BYTES) {
            "حجم فهرس ZIP غير متوقع أو أكبر من الحد التجريبي."
        }
        require(centralOffset + centralSize <= tail.totalLength) {
            "فهرس ZIP يشير إلى موضع خارج حجم الأرشيف."
        }

        val directory = requestRange(
            direct,
            "bytes=$centralOffset-${centralOffset + centralSize - 1}",
            expectedTotal = tail.totalLength
        ).bytes
        val entries = parseCentralDirectory(directory, entryCount)
        val mp4 = entries.firstOrNull { it.name.lowercase(Locale.ROOT).endsWith(".mp4") }
            ?: error("لم يُعثر على ملف MP4 داخل فهرس ZIP.")

        require((mp4.flags and 1) == 0) { "ملف MP4 داخل ZIP مشفّر؛ لا يمكن فحصه بهذه الطريقة." }
        require(mp4.compressedSize in 1L..MAX_VIDEO_BYTES && mp4.uncompressedSize in 1L..MAX_VIDEO_BYTES) {
            "حجم MP4 المضغوط أو الأصلي غير صالح أو يتجاوز حد الاختبار."
        }
        require(mp4.compressedSize + mp4.localHeaderOffset <= centralOffset) {
            "بيانات MP4 تتداخل مع فهرس ZIP أو تتجاوز حدوده."
        }

        val localFixed = requestRange(
            direct,
            "bytes=${mp4.localHeaderOffset}-${mp4.localHeaderOffset + 29}",
            expectedTotal = tail.totalLength
        ).bytes
        require(u32(localFixed, 0) == 0x04034b50L) { "ترويسة ملف ZIP المحلية غير صالحة." }
        val localFlags = u16(localFixed, 6)
        val localMethod = u16(localFixed, 8)
        val nameLength = u16(localFixed, 26)
        val extraLength = u16(localFixed, 28)
        require(localMethod == mp4.method && localFlags == mp4.flags) {
            "بيانات الترويسة المحلية لا تطابق فهرس ZIP."
        }
        val localHeaderEnd = mp4.localHeaderOffset + 30L + nameLength + extraLength
        val localHeader = requestRange(
            direct,
            "bytes=${mp4.localHeaderOffset}-${localHeaderEnd - 1}",
            expectedTotal = tail.totalLength
        ).bytes
        val localName = decodeName(localHeader.copyOfRange(30, 30 + nameLength), localFlags)
        require(localName == mp4.name) { "اسم الملف في الترويسة المحلية لا يطابق الفهرس." }
        val videoOffset = localHeaderEnd
        var videoRangeStatus = tail.status
        require(videoOffset + mp4.compressedSize <= centralOffset) {
            "محتوى MP4 يتجاوز منطقة بيانات ZIP."
        }
        if (mp4.method == 0) {
            require(mp4.compressedSize == mp4.uncompressedSize) {
                "أحجام STORE غير متطابقة في فهرس ZIP."
            }
            val firstBytes = requestRange(
                direct,
                "bytes=$videoOffset-${videoOffset + 11}",
                expectedTotal = tail.totalLength
            )
            videoRangeStatus = firstBytes.status
            require(firstBytes.bytes.size >= 12 &&
                String(firstBytes.bytes, 4, 4, Charsets.US_ASCII) == "ftyp") {
                "المدخل المحدد لا يحمل ترويسة MP4 متوقعة."
            }
        } else {
            require(mp4.method == 8) {
                "طريقة ضغط ZIP غير مدعومة: ${mp4.method}."
            }
        }

        return ZipMp4Inspection(
            shareUrl = shareUrl,
            directUrl = direct,
            archiveLength = tail.totalLength,
            entryName = mp4.name,
            compressionMethod = mp4.method,
            videoLength = mp4.uncompressedSize,
            videoOffset = videoOffset,
            rangeStatus = videoRangeStatus,
            crc32 = mp4.crc32,
            videoCompressedLength = mp4.compressedSize
        )
    }

    private data class CentralEntry(
        val name: String,
        val flags: Int,
        val method: Int,
        val compressedSize: Long,
        val uncompressedSize: Long,
        val localHeaderOffset: Long,
        val crc32: Long
    )

    private fun parseCentralDirectory(bytes: ByteArray, expectedEntries: Int): List<CentralEntry> {
        val result = ArrayList<CentralEntry>()
        var cursor = 0
        while (cursor + 46 <= bytes.size && result.size < expectedEntries) {
            require(u32(bytes, cursor) == 0x02014b50L) {
                "تعذّرت قراءة سجل من فهرس ZIP المركزي."
            }
            val flags = u16(bytes, cursor + 8)
            val method = u16(bytes, cursor + 10)
            val compressed = u32(bytes, cursor + 20)
            val uncompressed = u32(bytes, cursor + 24)
            val nameLength = u16(bytes, cursor + 28)
            val extraLength = u16(bytes, cursor + 30)
            val commentLength = u16(bytes, cursor + 32)
            val diskStart = u16(bytes, cursor + 34)
            val localOffset = u32(bytes, cursor + 42)
            val recordEnd = cursor + 46 + nameLength + extraLength + commentLength
            require(recordEnd <= bytes.size) { "سجل ZIP المركزي مقطوع." }
            require(diskStart == 0) { "الأرشيف متعدد الأقراص غير مدعوم." }
            require(compressed != 0xffffffffL && uncompressed != 0xffffffffL && localOffset != 0xffffffffL) {
                "مدخل ZIP يستخدم ZIP64؛ غير مدعوم في هذا الاختبار."
            }
            val nameBytes = bytes.copyOfRange(cursor + 46, cursor + 46 + nameLength)
            val name = decodeName(nameBytes, flags)
            if (!name.endsWith("/") && name.lowercase(Locale.ROOT).endsWith(".mp4")) {
                result += CentralEntry(name, flags, method, compressed, uncompressed, localOffset, u32(bytes, cursor + 16))
            }
            cursor = recordEnd
        }
        require(result.isNotEmpty()) { "لا يوجد ملف MP4 في فهرس ZIP." }
        return result
    }

    private data class RangeBytes(
        val bytes: ByteArray,
        val start: Long,
        val end: Long,
        val totalLength: Long,
        val status: Int
    )

    private fun requestRange(
        url: URL,
        range: String,
        expectedTotal: Long? = null
    ): RangeBytes {
        val connection = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Mozilla/5.0")
            setRequestProperty("Accept", "*/*")
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("Range", range)
        }
        try {
            val status = connection.responseCode
            require(status == HttpURLConnection.HTTP_PARTIAL) {
                if (status == HttpURLConnection.HTTP_OK) {
                    "MediaFire تجاهل Range وأعاد الملف كاملًا (HTTP 200, ${connection.contentType}). أوقفنا الطلب قبل تنزيل الأرشيف."
                } else {
                    "طلب Range إلى MediaFire فشل: HTTP $status."
                }
            }
            val header = connection.getHeaderField("Content-Range")
                ?: error("استجابة MediaFire لا تحتوي Content-Range.")
            val match = contentRangePattern.matchEntire(header.trim())
                ?: error("صيغة Content-Range غير صالحة: $header")
            val start = match.groupValues[1].toLong()
            val end = match.groupValues[2].toLong()
            val total = match.groupValues[3].toLong()
            require(total > 0 && end >= start && end < total) { "قيم Content-Range غير منطقية." }
            if (expectedTotal != null) require(total == expectedTotal) {
                "تغيّر حجم الملف بين طلبات Range؛ أوقفنا التشغيل لحماية سلامة البيانات."
            }
            val expectedBytes = end - start + 1
            require(expectedBytes <= MAX_CENTRAL_DIRECTORY_BYTES + MAX_TAIL_BYTES) {
                "الجزء المطلوب أكبر من حد الفحص."
            }
            val data = connection.inputStream.use { input ->
                val output = ByteArrayOutputStream(expectedBytes.toInt())
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    require(output.size().toLong() + count <= expectedBytes) { "أرسل الخادم بيانات أكثر من حجم Range المطلوب." }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            require(data.size.toLong() == expectedBytes) {
                "استجابة Range غير مكتملة: وصل ${data.size} بايت من أصل $expectedBytes."
            }
            if (range.startsWith("bytes=-")) {
                require(end == total - 1) { "طلب suffix لم يُرجع نهاية الأرشيف." }
            } else {
                val wanted = Regex("bytes=(\\d+)-(\\d+)").matchEntire(range)!!
                require(start == wanted.groupValues[1].toLong() && end == wanted.groupValues[2].toLong()) {
                    "MediaFire أعاد نطاقًا مختلفًا عن المطلوب."
                }
            }
            return RangeBytes(data, start, end, total, status)
        } finally {
            connection.disconnect()
        }
    }

    private fun findEocd(bytes: ByteArray): Int {
        for (i in bytes.size - 22 downTo 0) {
            if (u32(bytes, i) == 0x06054b50L) {
                val commentLength = u16(bytes, i + 20)
                if (i + 22 + commentLength == bytes.size) return i
            }
        }
        error("لم نعثر على نهاية فهرس ZIP في آخر 65,557 بايت.")
    }

    fun validateShareUrl(raw: String): URL {
        val uri = URI(raw.trim())
        require(uri.scheme.equals("https", true)) { "استخدم رابط HTTPS." }
        require(uri.host.equals("mediafire.com", true) || uri.host.equals("www.mediafire.com", true)) {
            "أدخل رابط مشاركة MediaFire فقط."
        }
        require(Regex("^/file/[A-Za-z0-9]+(?:/.*)?$").matches(uri.path.orEmpty())) {
            "صيغة رابط مشاركة MediaFire غير معروفة."
        }
        return uri.toURL()
    }

    fun resolvePublicDownloadUrl(shareUrl: URL): URL {
        val document = Jsoup.connect(shareUrl.toString())
            .userAgent("Mozilla/5.0")
            .timeout(25_000)
            .followRedirects(true)
            .get()
        val anchor = document.selectFirst("a#downloadButton")
            ?: document.selectFirst("a[aria-label='Download file']")
            ?: document.selectFirst("#download_link a")
            ?: error("لم يظهر رابط تنزيل عام في صفحة MediaFire. لن نحاول تجاوز أي تحقق أو حماية.")
        val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }
        require(href.isNotBlank()) { "زر التنزيل لا يحتوي رابطًا ظاهرًا." }
        val direct = URL(shareUrl, href)
        val host = direct.host.lowercase(Locale.ROOT)
        require(direct.protocol.equals("https", true) &&
            (host == "mediafire.com" || host.endsWith(".mediafire.com"))) {
            "رابط التنزيل الظاهر ليس من نطاق MediaFire."
        }
        return direct
    }

    private fun decodeName(bytes: ByteArray, flags: Int): String {
        if ((flags and (1 shl 11)) != 0) return String(bytes, Charsets.UTF_8)
        // Many tools write UTF-8 (e.g. Arabic names) without setting the flag.
        return runCatching { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString() }
            .getOrElse { String(bytes, Charset.forName("IBM437")) }
    }

    private fun u16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)

    private fun u32(bytes: ByteArray, offset: Int): Long =
        (u16(bytes, offset).toLong()) or (u16(bytes, offset + 2).toLong() shl 16)
}

internal class ZipMp4RangeServer(
    private val inspection: ZipMp4Inspection,
    private val refreshUrl: () -> URL = {
        MediaFireZipRangeInspector.resolvePublicDownloadUrl(
            MediaFireZipRangeInspector.validateShareUrl(inspection.shareUrl)
        )
    },
    private val extractor: DeflateExtractor? = null,
    private val path: String = "/video.mp4"
) : NanoHTTPD("127.0.0.1", 0) {

    @Volatile private var directUrl: URL = inspection.directUrl

    private fun openRange(url: URL, start: Long, end: Long): HttpURLConnection =
        (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 45_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Mozilla/5.0")
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("Range", "bytes=$start-$end")
        }

    override fun serve(session: IHTTPSession): Response {
        if (session.method != Method.GET && session.method != Method.HEAD) {
            return newFixedLengthResponse(Response.Status.METHOD_NOT_ALLOWED, "text/plain", "Method not allowed")
        }
        if (session.uri != path) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found")
        }
        val total = inspection.videoLength
        val requested = session.headers["range"]
        val range = parseRange(requested, total)
            ?: if (requested.isNullOrBlank()) (0L to (total - 1L)) else {
                return newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, "text/plain", "").apply {
                    addHeader("Content-Range", "bytes */$total")
                }
            }
        val (start, end) = range
        val length = end - start + 1L
        val partial = !requested.isNullOrBlank()
        if (session.method == Method.HEAD) {
            return newFixedLengthResponse(
                if (partial) Response.Status.PARTIAL_CONTENT else Response.Status.OK,
                "video/mp4",
                // Empty stream, not null: null makes NanoHTTPD report Content-Length 0.
                java.io.ByteArrayInputStream(ByteArray(0)),
                length
            ).apply {
                addHeader("Accept-Ranges", "bytes")
                if (partial) addHeader("Content-Range", "bytes $start-$end/$total")
            }
        }

        if (extractor != null) {
            // DEFLATE: serve from the growing temp file; reads block until the bytes exist.
            if (extractor.error != null && extractor.available <= start) {
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", extractor.error)
            }
            return newFixedLengthResponse(
                if (partial) Response.Status.PARTIAL_CONTENT else Response.Status.OK,
                "video/mp4",
                extractor.stream(start, length),
                length
            ).apply {
                addHeader("Accept-Ranges", "bytes")
                addHeader("Cache-Control", "no-store")
                if (partial) addHeader("Content-Range", "bytes $start-$end/$total")
            }
        }

        return try {
            val upstreamStart = inspection.videoOffset + start
            val upstreamEnd = inspection.videoOffset + end
            var connection = openRange(directUrl, upstreamStart, upstreamEnd)
            var code = connection.responseCode
            if (code == 403 || code == 404 || code == 410) {
                // The temporary direct link expired: resolve the public share page once more.
                connection.disconnect()
                directUrl = refreshUrl()
                connection = openRange(directUrl, upstreamStart, upstreamEnd)
                code = connection.responseCode
            }
            if (code != HttpURLConnection.HTTP_PARTIAL) {
                connection.disconnect()
                error("مصدر MediaFire لم يُرجع HTTP 206 أثناء البث (HTTP $code).")
            }
            val contentRange = connection.getHeaderField("Content-Range")
            val match = contentRange?.let { Regex("bytes (\\d+)-(\\d+)/(\\d+)", RegexOption.IGNORE_CASE).matchEntire(it.trim()) }
                ?: run { connection.disconnect(); error("استجابة البث لا تحتوي Content-Range صالحًا.") }
            require(match.groupValues[1].toLong() == upstreamStart &&
                match.groupValues[2].toLong() == upstreamEnd &&
                match.groupValues[3].toLong() == inspection.archiveLength) {
                connection.disconnect()
                "تغيّر نطاق الاستجابة أو حجم الأرشيف أثناء البث."
            }
            val source = object : FilterInputStream(connection.inputStream) {
                override fun close() {
                    // Disconnect first so an abandoned seek does not drain the rest of the range.
                    connection.disconnect()
                    runCatching { super.close() }
                }
            }
            newFixedLengthResponse(
                if (partial) Response.Status.PARTIAL_CONTENT else Response.Status.OK,
                "video/mp4",
                source,
                length
            ).apply {
                addHeader("Accept-Ranges", "bytes")
                addHeader("Content-Disposition", "inline; filename=video.mp4")
                addHeader("Cache-Control", "no-store")
                if (partial) addHeader("Content-Range", "bytes $start-$end/$total")
            }
        } catch (error: Exception) {
            newFixedLengthResponse(
                Response.Status.INTERNAL_ERROR,
                "text/plain; charset=utf-8",
                "Upstream Range error: ${error.message ?: "unknown"}"
            )
        }
    }

    private fun parseRange(value: String?, total: Long): Pair<Long, Long>? {
        if (value.isNullOrBlank()) return null
        val match = Regex("^bytes=(\\d*)-(\\d*)$").matchEntire(value.trim()) ?: return null
        val left = match.groupValues[1]
        val right = match.groupValues[2]
        if (left.isBlank()) {
            val suffix = right.toLongOrNull() ?: return null
            if (suffix <= 0L) return null
            return (total - suffix).coerceAtLeast(0L) to (total - 1L)
        }
        val start = left.toLongOrNull() ?: return null
        val end = if (right.isBlank()) total - 1L else (right.toLongOrNull() ?: return null).coerceAtMost(total - 1L)
        if (start < 0L || start >= total || end < start) return null
        return start to end
    }
}
