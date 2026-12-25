package com.mdreader.data.comics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * Reads [input] fully but refuses past [maxBytes], throwing whatever [overflow] builds.
 * The cap is counted as bytes arrive, so a compressed response can never expand unbounded.
 */
internal fun readCappedBytes(input: InputStream, maxBytes: Int, overflow: () -> Exception): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        out.write(buffer, 0, read)
        if (out.size() > maxBytes) throw overflow()
    }
    return out.toByteArray()
}

internal object ComicHttp {

    /** A real browser string: Cloudflare binds its clearance cookie to the user agent. */
    const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/124.0.0.0 Mobile Safari/537.36"

    /**
     * The device's real WebView UA once MainActivity has had its say. Cloudflare binds
     * cf_clearance to the UA string, and a challenge solved by a WebView claiming to be one
     * Chrome while its engine is another is the challenge that never clears — so the HTTP
     * client and the solver WebView both use exactly this string, and it's the honest one.
     */
    @Volatile
    var userAgent: String = BROWSER_UA

    private const val TIMEOUT_MS = 20_000
    private const val MAX_BYTES = 8_000_000

    /**
     * One image as a stream over plain HTTPS, gzip-aware; null on any failure. Closing the
     * stream disconnects, so the caller streams it to disk instead of holding the image in
     * the heap (Mihon's putImage does the same).
     */
    suspend fun openImage(url: String, headers: Map<String, String> = emptyMap()): InputStream? =
        withContext(Dispatchers.IO) {
            runCatching {
                val connection = open(url, headers)
                if (connection.responseCode !in 200..299) {
                    connection.disconnect()
                    null
                } else {
                    val raw = connection.inputStream
                    val stream = if (connection.contentEncoding?.contains("gzip", ignoreCase = true) == true) {
                        GZIPInputStream(raw)
                    } else {
                        raw
                    }
                    object : java.io.FilterInputStream(stream) {
                        override fun close() {
                            runCatching { super.close() }
                            connection.disconnect()
                        }
                    }
                }
            }.getOrNull()
        }

    /** One image over plain HTTPS, gzip-aware and size-capped; null on any failure. */
    suspend fun bytes(url: String, headers: Map<String, String> = emptyMap()): ByteArray? =
        withContext(Dispatchers.IO) {
            val connection = open(url, headers)
            try {
                if (connection.responseCode !in 200..299) return@withContext null
                connection.inputStream.use { raw ->
                    val gzipped = connection.contentEncoding?.contains("gzip", ignoreCase = true) == true
                    readCappedBytes(if (gzipped) GZIPInputStream(raw) else raw, MAX_BYTES) {
                        ComicException("The image was unexpectedly large.")
                    }
                }
            } catch (e: IOException) {
                null
            } catch (e: ComicException) {
                null
            } finally {
                connection.disconnect()
            }
        }

    private fun open(url: String, headers: Map<String, String>): HttpURLConnection {
        val parsed = URL(url)
        if (parsed.protocol != "https") throw ComicException("Only https is allowed.")
        val connection = parsed.openConnection() as HttpURLConnection
        connection.connectTimeout = TIMEOUT_MS
        connection.readTimeout = TIMEOUT_MS
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", userAgent)
        connection.setRequestProperty(
            "Accept",
            "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        )
        connection.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        connection.setRequestProperty("Accept-Encoding", "gzip")
        headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
        return connection
    }
}

/**
 * Paces requests to one site. Weeb Central's extension uses one request per two seconds; the same
 * gate serialises them here so two concurrent chapter prefetches cannot hit it together.
 */
internal class RateGate(private val intervalMs: Long) {
    private val mutex = Mutex()
    private var lastAt = 0L

    suspend fun pass() {
        mutex.withLock {
            val now = System.nanoTime() / 1_000_000
            val wait = intervalMs - (now - lastAt)
            if (lastAt != 0L && wait > 0) delay(wait)
            lastAt = System.nanoTime() / 1_000_000
        }
    }
}
