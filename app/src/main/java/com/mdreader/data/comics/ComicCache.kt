package com.mdreader.data.comics

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest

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

/** [decodeSampled] from a file: the reader's pages decode where they were downloaded, not via the heap. */
internal fun decodeSampledFile(path: String, maxWidth: Int, guardHuge: Boolean): Bitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= maxWidth) sample *= 2
    if (guardHuge && sample == 1 && bounds.outWidth.toLong() * bounds.outHeight * 4 > 60L * 1024 * 1024) {
        while (bounds.outWidth / (sample * 2) >= 2048) sample *= 2
    }
    BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
}.getOrNull()

/**
 * A page's height over its width, for reserving its true space before the decode lands:
 * the strip's placeholder is this tall, so a page arriving never moves the pages around it.
 */
internal fun aspectRatioOf(width: Int, height: Int): Float? =
    if (width > 0 && height > 0) height.toFloat() / width else null

/** Height-over-width from a bounds-only decode of [file]: the header is read, no pixels are decoded. */
private fun boundsAspectOfFile(path: String): Float? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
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
 * rotates image URLs), images for a day — both in [TtlDiskCache], inherited from Mihon — and the
 * decoded bitmaps in a byte-bounded memory cache. Page lists stay out of the library files
 * entirely; they are cache, never data.
 *
 * Downloads stream from the source straight into the disk cache (no whole image in the heap),
 * decode reads the file, and a failure throws instead of returning a null the reader would
 * spin on forever: the page shows an error and its tap retries, force-refetching past a
 * corrupt entry. Flights are cancellable — a caller retargeting its preload cancels cleanly
 * while joiners of the same flight see the cancellation and simply re-queue next pass.
 */
internal object ComicCache {
    private const val PAGE_TTL_MS = 60 * 60 * 1000L
    private const val IMAGE_TTL_MS = 24 * 60 * 60 * 1000L
    private const val MAX_IMAGE_BYTES = 12L * 1024 * 1024

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val memory = object : LruCache<String, ImageBitmap>(
        (Runtime.getRuntime().maxMemory() / 6).coerceIn(16L * 1024 * 1024, 96L * 1024 * 1024).toInt(),
    ) {
        override fun sizeOf(key: String, value: ImageBitmap): Int = value.asAndroidBitmap().byteCount
    }

    @Volatile
    private var pageLists: TtlDiskCache? = null

    @Volatile
    private var images: TtlDiskCache? = null

    private fun caches(context: Context): Pair<TtlDiskCache, TtlDiskCache> {
        pageLists?.let { pages -> images?.let { imgs -> return pages to imgs } }
        return synchronized(this) {
            val app = context.applicationContext
            val root = File(app.cacheDir, "comic_cache")
            // Out of the cache directory, so the system clearing that leaves the indexes.
            val indexes = File(app.noBackupFilesDir, "comic_cache")
            var created = false
            val pages = pageLists ?: TtlDiskCache(File(root, "pages"), File(indexes, "pages.index"), PAGE_TTL_MS, scope)
                .also { pageLists = it; created = true }
            val imgs = images ?: TtlDiskCache(File(root, "images"), File(indexes, "images.index"), IMAGE_TTL_MS, scope)
                .also { images = it; created = true }
            if (created) scope.launch { pages.warmUp(); imgs.warmUp() }
            pages to imgs
        }
    }

    /** One chapter-list fetch at a time: the reader and the prefetch share a flight, not a site hit. */
    private val pageFlights = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<List<String>>>()

    /** One image fetch at a time per URL+width; a restarted warm shares the flight. */
    private val bitmapFlights = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<ImageBitmap?>>()

    /** Page image URLs for a chapter, from disk when fresh, otherwise from the source. */
    suspend fun pages(context: Context, source: ComicSource, chapterPath: String): List<String> {
        val (pageLists, _) = caches(context)
        val key = "${source.id}|$chapterPath"
        pageLists.get(key)?.let { file ->
            val urls = withContext(Dispatchers.IO) {
                runCatching { file.readLines() }.getOrNull()
                    ?.filter { it.startsWith("https://") }
                    ?.takeIf { it.isNotEmpty() }
            }
            if (urls != null) return urls
            pageLists.remove(key)
        }

        val mine = CompletableDeferred<List<String>>()
        val running = pageFlights.putIfAbsent(key, mine)
        if (running != null) return running.await()

        try {
            val fetched = source.pages(chapterPath)
            runCatching {
                pageLists.put(key) { out ->
                    fetched.forEach { out.write("$it\n".toByteArray()) }
                }
            }
            pageFlights.remove(key, mine)
            mine.complete(fetched)
            return fetched
        } catch (e: Throwable) {
            pageFlights.remove(key, mine)
            mine.completeExceptionally(e)
            throw e
        }
    }

    /**
     * Streaming download of one page into the disk cache (the file is the cache entry), or the
     * cached file when fresh. [force] drops the entry first — a retry after a corrupt decode
     * must not read the same bad bytes again.
     */
    private suspend fun imageFile(context: Context, source: ComicSource, url: String, force: Boolean): File {
        val (_, images) = caches(context)
        if (force) images.remove(url) else images.get(url)?.let { return it }
        val stream = source.openImage(url)
            ?: throw ComicException("Couldn't download that page.")
        try {
            return images.put(url) { out ->
                stream.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_IMAGE_BYTES) throw IOException("The image was unexpectedly large.")
                        out.write(buffer, 0, read)
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: IOException) {
            throw ComicException("Couldn't download that page.", e)
        }
    }

    /**
     * One page or cover, decoded at no more than [maxWidth] pixels wide. Disk first (a day),
     * streamed from the source on a miss; concurrent callers share one flight. [onAspect] fires
     * with the page's height over its width once its bytes are on disk — before the decode —
     * so the caller can reserve the page's true height while pixels are still coming; a caller
     * that joins another's flight instead reads the ratio off the returned bitmap.
     *
     * Throws on failure (download or decode) so the reader can show an error and retry —
     * never a null to spin on. Cancellation propagates as-is: the caller re-queues the page.
     */
    suspend fun bitmap(
        context: Context,
        source: ComicSource,
        url: String,
        maxWidth: Int,
        force: Boolean = false,
        onAspect: ((Float) -> Unit)? = null,
    ): ImageBitmap? {
        val cacheKey = "$url@$maxWidth"
        if (!force) memory.get(cacheKey)?.let { return it }
        val mine = CompletableDeferred<ImageBitmap?>()
        val running = bitmapFlights.putIfAbsent(cacheKey, mine)
        if (running != null) return running.await()

        try {
            val file = imageFile(context, source, url, force)
            currentCoroutineContext().ensureActive()
            withContext(Dispatchers.IO) { boundsAspectOfFile(file.path) }?.let { onAspect?.invoke(it) }
            val bitmap = withContext(Dispatchers.IO) { decodeSampledFile(file.path, maxWidth, guardHuge = true) }
            if (bitmap == null) {
                // Corrupt entry: drop it so the next attempt refetches instead of failing forever.
                caches(context).second.remove(url)
                throw ComicException("That page couldn't be read.")
            }
            val image = bitmap.asImageBitmap().also { memory.put(cacheKey, it) }
            bitmapFlights.remove(cacheKey, mine)
            mine.complete(image)
            return image
        } catch (e: Throwable) {
            bitmapFlights.remove(cacheKey, mine)
            mine.completeExceptionally(e)
            throw e
        }
    }

    /**
     * The reserved height ratio of a page whose bytes are already on disk (bounds only, no
     * network, no decode); null while the page has never been downloaded. Lets a page that is
     * about to be decoded take its true height from its first frame.
     */
    suspend fun cachedAspectRatio(context: Context, url: String): Float? {
        val file = caches(context).second.get(url) ?: return null
        return withContext(Dispatchers.IO) { boundsAspectOfFile(file.path) }
    }

    /** True source pixels: no downsampling at all (the memory guard below still applies). */
    const val NATIVE_WIDTH = Int.MAX_VALUE
}
