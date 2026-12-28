package com.amine.anime3rbtest

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.CRC32
import java.util.zip.Inflater

/**
 * Inflates one ZIP DEFLATE entry sequentially into [output] while it is being downloaded.
 * DEFLATE has no random access: a position can be read only after everything before it was inflated.
 * Pure Kotlin/Java, so it can be reused and tested outside Android.
 */
internal class DeflateExtractor(
    private val info: ZipMp4Inspection,
    val output: File,
    private val refreshUrl: () -> URL,
    private val maxRetries: Int = 12,
    private val retryDelayMs: Long = 1_000
) {
    private val lock = Object()
    @Volatile var available = 0L; private set
    @Volatile var downloaded = 0L; private set
    @Volatile var finished = false; private set
    @Volatile var error: String? = null; private set
    @Volatile var reconnects = 0; private set
    @Volatile private var cancelled = false
    @Volatile private var connection: HttpURLConnection? = null
    private var url = info.directUrl

    private val worker = Thread({ run() }, "zip-inflate")

    fun start() {
        RandomAccessFile(output, "rw").use { it.setLength(0) }
        worker.start()
    }

    fun cancel() {
        synchronized(lock) { cancelled = true; lock.notifyAll() }
        connection?.disconnect()
        worker.interrupt()
        output.delete()
    }

    private class Fatal(message: String) : Exception(message)

    private fun open(): InputStream {
        val from = info.videoOffset + downloaded
        val to = info.videoOffset + info.videoCompressedLength - 1
        fun connect() = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", "Mozilla/5.0")
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("Range", "bytes=$from-$to")
        }
        var c = connect()
        connection = c
        var code = c.responseCode
        if (code == 403 || code == 404 || code == 410) {
            c.disconnect()
            url = refreshUrl()
            c = connect()
            connection = c
            code = c.responseCode
        }
        if (code == 200) throw Fatal("الخادم تجاهل Range (HTTP 200).")
        if (code != 206) throw IOException("HTTP $code")
        if (c.getHeaderField("Content-Range") != "bytes $from-$to/${info.archiveLength}") {
            throw Fatal("Content-Range لا يطابق الطلب؛ ربما تغيّر الملف.")
        }
        return c.inputStream
    }

    private fun run() {
        val inflater = Inflater(true) // ZIP entries are raw DEFLATE (no zlib header).
        val crc = CRC32()
        val input = ByteArray(64 * 1024)
        val out = ByteArray(128 * 1024)
        try {
            RandomAccessFile(output, "rw").use { file ->
                fun drain() {
                    while (!inflater.finished() && !cancelled) {
                        val n = inflater.inflate(out)
                        if (n == 0) break
                        if (available + n > info.videoLength) throw Fatal("حجم البيانات المفكوكة أكبر من المعلن.")
                        try {
                            file.write(out, 0, n)
                        } catch (e: IOException) {
                            throw Fatal("تعذّرت الكتابة في التخزين المؤقت: ${e.message}")
                        }
                        crc.update(out, 0, n)
                        synchronized(lock) { available += n; lock.notifyAll() }
                    }
                }
                var failures = 0
                while (!cancelled && !inflater.finished() && downloaded < info.videoCompressedLength) {
                    try {
                        open().use { stream ->
                            while (!cancelled && !inflater.finished()) {
                                val count = stream.read(input)
                                if (count < 0) break
                                downloaded += count
                                failures = 0
                                inflater.setInput(input, 0, count)
                                drain()
                            }
                        }
                        if (!cancelled && !inflater.finished() && downloaded < info.videoCompressedLength) {
                            throw IOException("انقطع الاتصال قبل نهاية البيانات")
                        }
                    } catch (e: IOException) {
                        // Inflater state is kept, so the next request resumes at the same compressed byte.
                        if (cancelled) break
                        if (++failures > maxRetries) throw Fatal("انقطع الاتصال: ${e.message}")
                        reconnects++
                        Thread.sleep(retryDelayMs * minOf(failures, 10))
                    } finally {
                        connection?.disconnect()
                    }
                }
                if (!cancelled) {
                    if (!inflater.finished()) { inflater.setInput(ByteArray(1)); drain() }
                    if (available != info.videoLength) throw Fatal("بيانات DEFLATE ناقصة.")
                    if (info.crc32 >= 0 && crc.value != info.crc32) throw Fatal("فشل فحص CRC32: الملف تالف.")
                    finished = true
                }
            }
        } catch (e: InterruptedException) {
            // cancelled
        } catch (e: Exception) {
            if (!cancelled) error = e.message ?: e.javaClass.simpleName
        } finally {
            inflater.end()
            synchronized(lock) { lock.notifyAll() }
        }
    }

    /** A blocking view of bytes [start, start + length) of the inflated MP4. */
    fun stream(start: Long, length: Long): InputStream = object : InputStream() {
        private val file = RandomAccessFile(output, "r")
        private var position = start
        private val end = start + length

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (position >= end) return -1
            synchronized(lock) {
                while (available <= position && !cancelled && error == null && !finished) lock.wait(500)
                if (cancelled || available <= position) throw IOException(error ?: "تم إيقاف البث")
            }
            file.seek(position)
            val n = file.read(b, off, minOf(len.toLong(), end - position, available - position).toInt())
            if (n > 0) position += n
            return n
        }

        override fun close() = file.close()
    }

    /** true: moov precedes mdat (early playback possible). false: it does not. null: not known yet. */
    fun moovFirst(): Boolean? = runCatching {
        RandomAccessFile(output, "r").use { file ->
            var position = 0L
            while (position + 16 <= available) {
                file.seek(position)
                var size = file.readInt().toLong() and 0xffffffffL
                val type = ByteArray(4).also { file.readFully(it) }.toString(Charsets.US_ASCII)
                if (type == "moov") return true
                if (type == "mdat") return false
                if (size == 1L) size = file.readLong()
                if (size < 8) return null
                position += size
            }
            null
        }
    }.getOrNull()
}
