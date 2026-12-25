package com.mdreader.data.comics

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** SHA-1 hex cache-file name for a key string (page lists, images, covers). */
internal fun sha1Hex(value: String): String =
    MessageDigest.getInstance("SHA-1").digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }

/**
 * Decodes at most [maxWidth] wide by halving. With [guardHuge], a native decode that would
 * swallow the heap (over ~60MB of pixels) comes back to a 2048 ceiling instead.
 */
internal fun decodeSampled(bytes: ByteArray, maxWidth: Int, guardHuge: Boolean): Bitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= maxWidth) sample *= 2
    if (guardHuge && sample == 1 && bounds.outWidth.toLong() * bounds.outHeight * 4 > 60L * 1024 * 1024) {
        while (bounds.outWidth / (sample * 2) >= 2048) sample *= 2
    }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
}.getOrNull()

/**
 * A page's height over its width, for reserving its true space before the decode lands:
 * the strip's placeholder is this tall, so a page arriving never moves the pages around it.
 */
internal fun aspectRatioOf(width: Int, height: Int): Float? =
    if (width > 0 && height > 0) height.toFloat() / width else null

/** Height-over-width from a bounds-only decode: the header is read, no pixels are decoded. */
private fun boundsAspect(bytes: ByteArray): Float? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    aspectRatioOf(bounds.outWidth, bounds.outHeight)
}.getOrNull()

/** Keeps [dir] under [maxBytes], oldest files first, down to three quarters of the budget. */
internal fun pruneDir(dir: File, maxBytes: Long) {
    val files = dir.listFiles() ?: return
    var total = files.sumOf { it.length() }
    if (total <= maxBytes) return
    for (old in files.sortedBy { it.lastModified() }) {
        if (total <= maxBytes * 3 / 4) break
        total -= old.length()
        old.delete()
    }
}

/** Writes via a sibling temp file + rename (direct write as fallback), so readers never see half a file. */
internal fun writeAtomically(file: File, bytes: ByteArray) {
    val temp = File(file.parentFile, file.name + ".tmp")
    temp.writeBytes(bytes)
    if (!temp.renameTo(file)) {
        file.writeBytes(bytes)
        temp.delete()
    }
}

/**
 * Mihon's chapter cache, reduced to what the reader needs: page lists live for an hour (the site
 * rotates image URLs), images for a day, and the decoded bitmaps in memory are bounded by bytes.
 * Page lists stay out of the library files entirely; they are cache, never data.
 */
internal object ComicCache {
    private const val PAGE_TTL_MS = 60 * 60 * 1000L
    private const val IMAGE_TTL_MS = 24 * 60 * 60 * 1000L
    private const val DISK_MAX_BYTES = 150L * 1024 * 1024

    private val memory = object : LruCache<String, ImageBitmap>(
        (Runtime.getRuntime().maxMemory() / 6).coerceIn(16L * 1024 * 1024, 96L * 1024 * 1024).toInt(),
    ) {
        override fun sizeOf(key: String, value: ImageBitmap): Int = value.asAndroidBitmap().byteCount
    }

    private fun root(context: Context, kind: String): File =
        File(File(context.cacheDir, "comic_cache"), kind).apply { mkdirs() }

    private fun key(value: String): String = sha1Hex(value)

    private val writesSincePrune = AtomicInteger(0)

    private fun pruneThrottled(dir: File) {
        if (writesSincePrune.incrementAndGet() % 24 == 0) pruneDir(dir, DISK_MAX_BYTES)
    }

    /** One chapter-list fetch at a time: the reader and the prefetch share a flight, not a site hit. */
    private val pageFlights = ConcurrentHashMap<String, CompletableDeferred<List<String>>>()

    /** One image fetch at a time per URL+width; a restarted warm shares the flight. */
    private val bitmapFlights = ConcurrentHashMap<String, CompletableDeferred<ImageBitmap?>>()

    /** Page image URLs for a chapter, from disk when fresh, otherwise from the source. */
    suspend fun pages(context: Context, source: ComicSource, chapterPath: String): List<String> {
        val file = File(root(context, "pages"), key("${source.id}|$chapterPath") + ".txt")
        val cached = withContext(Dispatchers.IO) { readPages(file) }
        if (cached != null) return cached

        val flightKey = "${source.id}|$chapterPath"
        val mine = CompletableDeferred<List<String>>()
        val running = pageFlights.putIfAbsent(flightKey, mine)
        if (running != null) return running.await()

        try {
            // NonCancellable: a cancelled warmer must not strand whoever else joined this flight.
            val pages = withContext(NonCancellable) {
                val fetched = source.pages(chapterPath)
                withContext(Dispatchers.IO) {
                    writeAtomically(
                        file,
                        buildString {
                            appendLine(System.currentTimeMillis() + PAGE_TTL_MS)
                            fetched.forEach { appendLine(it) }
                        }.toByteArray(),
                    )
                }
                fetched
            }
            pageFlights.remove(flightKey)
            mine.complete(pages)
            return pages
        } catch (e: Throwable) {
            pageFlights.remove(flightKey)
            mine.completeExceptionally(e)
            throw e
        }
    }

    private fun readPages(file: File): List<String>? {
        if (!file.isFile) return null
        return runCatching {
            val lines = file.readLines()
            val expiry = lines.firstOrNull()?.toLongOrNull() ?: return null
            if (System.currentTimeMillis() > expiry) return null
            lines.drop(1).filter { it.startsWith("https://") }.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    /**
     * One page or cover, decoded at no more than [maxWidth] pixels wide. Disk first (a day), then
     * the source; concurrent callers share one flight, a failed decode or download returns null so
     * the reader can show a placeholder. [onAspect] fires with the page's height over its width
     * once its bytes are in hand — before the decode — so the caller can reserve the page's true
     * height while pixels are still coming; a caller that joins another's flight instead reads
     * the ratio off the returned bitmap.
     */
    suspend fun bitmap(
        context: Context,
        source: ComicSource,
        url: String,
        maxWidth: Int,
        onAspect: ((Float) -> Unit)? = null,
    ): ImageBitmap? {
        val cacheKey = "$url@$maxWidth"
        memory.get(cacheKey)?.let { return it }
        val mine = CompletableDeferred<ImageBitmap?>()
        val running = bitmapFlights.putIfAbsent(cacheKey, mine)
        if (running != null) return running.await()

        try {
            // NonCancellable: a fling that restarts the warm window must not strand a visible
            // page waiting on this flight — the download finishes and lands in the caches.
            val bitmap = withContext(NonCancellable + Dispatchers.IO) {
                val file = File(root(context, "images"), key(url))
                val fresh = file.isFile && System.currentTimeMillis() - file.lastModified() < IMAGE_TTL_MS
                // A fetch that cannot happen — a bad URL, a dead host, a decode the device
                // can't do — is a placeholder, not a crash.
                val bytes = when {
                    fresh -> runCatching { file.readBytes() }.getOrNull()
                    else -> runCatching { source.imageBytes(url) }.getOrNull()?.also { downloaded ->
                        runCatching {
                            writeAtomically(file, downloaded)
                            pruneThrottled(file.parentFile!!)
                        }
                    }
                }
                bytes?.let { boundsAspect(it) }?.let { onAspect?.invoke(it) }
                bytes?.let { decode(it, maxWidth) }?.asImageBitmap()?.also { memory.put(cacheKey, it) }
            }
            bitmapFlights.remove(cacheKey)
            mine.complete(bitmap)
            return bitmap
        } catch (e: Throwable) {
            bitmapFlights.remove(cacheKey)
            mine.completeExceptionally(e)
            throw e
        }
    }

    /**
     * The reserved height ratio of a page whose bytes are already on disk (bounds only, no
     * network, no decode); null while the page has never been downloaded. Lets a page that is
     * about to be decoded take its true height from its first frame.
     */
    suspend fun cachedAspectRatio(context: Context, url: String): Float? = withContext(Dispatchers.IO) {
        val file = File(root(context, "images"), key(url))
        if (!file.isFile || System.currentTimeMillis() - file.lastModified() >= IMAGE_TTL_MS) {
            null
        } else {
            runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.path, bounds)
                aspectRatioOf(bounds.outWidth, bounds.outHeight)
            }.getOrNull()
        }
    }

    /** True source pixels: no downsampling at all (the memory guard below still applies). */
    const val NATIVE_WIDTH = Int.MAX_VALUE

    private fun decode(bytes: ByteArray, maxWidth: Int): Bitmap? = decodeSampled(bytes, maxWidth, guardHuge = true)
}
