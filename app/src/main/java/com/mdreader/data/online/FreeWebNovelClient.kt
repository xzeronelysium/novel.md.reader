package com.mdreader.data.online

import com.mdreader.data.BrowseSort
import com.mdreader.data.comics.readCappedBytes
import com.mdreader.md.Block
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.zip.GZIPInputStream

data class OnlineNovel(val details: NovelDetails, val chapters: List<ChapterRef>)

/**
 * The single online source. Requests are plain HTTPS with an honest user agent,
 * modest concurrency and a short pause between requests; if the site refuses us
 * (403/429/challenge page) the error is shown rather than worked around.
 */
object FreeWebNovelClient {

    private const val USER_AGENT = "novel.md.reader/1.1 (Android)"
    private const val TIMEOUT_MS = 15_000
    private const val MAX_BODY_BYTES = 4_000_000
    private const val MAX_COVER_BYTES = 3_000_000
    private const val LIST_PACE_MS = 300L
    private val RATE_LIMIT_BACKOFF_MS = listOf(2_000L, 5_000L, 12_000L)

    // Reopening a novel, or retyping the same search, should not cost a request.
    private const val PAGE_TTL_MS = 5 * 60_000L
    private const val SEARCH_TTL_MS = 2 * 60_000L
    private const val PAGE_CACHE_MAX = 24
    private const val SEARCH_CACHE_MAX = 32

    private class Memo<T>(val at: Long, val value: T)

    private val pages = LinkedHashMap<String, Memo<NovelDetails>>()
    private val searches = LinkedHashMap<String, Memo<List<NovelHit>>>()
    private val listings = LinkedHashMap<String, Memo<NovelBrowsePage>>()

    private fun <T> memo(cache: LinkedHashMap<String, Memo<T>>, key: String, ttl: Long): T? =
        synchronized(cache) {
            val hit = cache.remove(key) ?: return null
            if (System.currentTimeMillis() - hit.at > ttl) return null
            cache[key] = hit // freshen the LRU order
            hit.value
        }

    private fun <T> remember(cache: LinkedHashMap<String, Memo<T>>, key: String, value: T, max: Int) =
        synchronized(cache) {
            cache.remove(key)
            cache[key] = Memo(System.currentTimeMillis(), value)
            while (cache.size > max) {
                val oldest = cache.keys.firstOrNull() ?: break
                cache.remove(oldest)
            }
        }

    private val flights = ConcurrentHashMap<String, CompletableDeferred<Any?>>()

    /**
     * One fetch per key at a time: concurrent callers share its result instead of racing
     * duplicates to the site. The producer runs non-cancellably, so one caller leaving
     * mid-flight neither strands the joiners nor loses the result.
     */
    @Suppress("UNCHECKED_CAST")
    private suspend fun <T : Any> singleFlight(key: String, producer: suspend () -> T): T {
        val mine = CompletableDeferred<Any?>()
        flights.putIfAbsent(key, mine)?.let { return it.await() as T }
        try {
            val value = withContext(NonCancellable) { producer() }
            mine.complete(value)
            return value
        } catch (e: Throwable) {
            mine.completeExceptionally(e)
            throw e
        } finally {
            flights.remove(key, mine)
        }
    }

    suspend fun search(query: String, page: Int = 1, fresh: Boolean = false): List<NovelHit> {
        val term = query.trim()
        if (term.isEmpty()) return emptyList()
        val key = "$page\u0000$term"
        if (!fresh) memo(searches, key, SEARCH_TTL_MS)?.let { return it }
        return singleFlight("search|$key") {
            if (!fresh) memo(searches, key, SEARCH_TTL_MS)?.let { return@singleFlight it }
            val encoded = URLEncoder.encode(term, "UTF-8")
            val hits = FreeWebNovelParser.parseSearch(get("/search?keyword=$encoded&page=$page"))
            remember(searches, key, hits, SEARCH_CACHE_MAX)
            hits
        }
    }

    /**
     * One page of a sort listing: latest release follows the newest chapters across the site,
     * most popular is its chart. Page 1 is the bare listing path; later pages append the number.
     */
    suspend fun browse(sort: BrowseSort, page: Int, fresh: Boolean = false): NovelBrowsePage {
        require(page > 0)
        val base = if (sort == BrowseSort.Latest) "/sort/latest-release" else "/sort/most-popular"
        val key = "$sort\u0000$page"
        if (!fresh) memo(listings, key, PAGE_TTL_MS)?.let { return it }
        return singleFlight("browse|$key") {
            if (!fresh) memo(listings, key, PAGE_TTL_MS)?.let { return@singleFlight it }
            val path = if (page == 1) base else "$base/$page"
            val listing = FreeWebNovelParser.parseBrowse(get(path), base, page)
            remember(listings, key, listing, SEARCH_CACHE_MAX)
            listing
        }
    }

    suspend fun loadAuthor(path: String, page: Int = 1): AuthorListing {
        require(FreeWebNovelParser.isAuthorPath(path)) { "Not an author path" }
        require(page > 0)
        return FreeWebNovelParser.parseAuthorPage(get("$path?page=$page"), path, page)
    }

    /** Just the novel page (summary, author, status). Memoised for a few minutes. */
    suspend fun loadNovelPage(path: String, fresh: Boolean = false): NovelDetails {
        require(FreeWebNovelParser.isNovelPath(path)) { "Not a novel path: $path" }
        if (!fresh) memo(pages, path, PAGE_TTL_MS)?.let { return it }
        return singleFlight("page|$path") {
            if (!fresh) memo(pages, path, PAGE_TTL_MS)?.let { return@singleFlight it }
            val details = FreeWebNovelParser.parseNovelDetails(get(path))
            remember(pages, path, details, PAGE_CACHE_MAX)
            details
        }
    }

    /** Novel details plus its complete chapter list (about one request per 200 chapters). */
    suspend fun loadDetails(
        path: String,
        /** Called as soon as the summary is in. */
        onDetails: (NovelDetails) -> Unit = {},
        /** Called after each list page with that page and its 1-based number. */
        onPage: (ChapterPage, Int) -> Unit = { _, _ -> },
        /** Bypasses the memoised summary, for a deliberate refresh. */
        fresh: Boolean = false,
    ): OnlineNovel {
        require(FreeWebNovelParser.isNovelPath(path)) { "Not a novel path: $path" }
        val details = loadNovelPage(path, fresh)
        onDetails(details)
        val first = loadChapterPage(path, 1)
        onPage(first, 1)
        // List pages are independent once page 1 reports the count: fetch a few at a
        // time, paced inside the permit so the site still sees a polite rate.
        val rest: List<ChapterPage> = if (first.totalPages <= 1) {
            emptyList()
        } else {
            coroutineScope {
                val permits = Semaphore(3)
                (2..first.totalPages).map { page ->
                    async {
                        permits.withPermit {
                            delay(LIST_PACE_MS)
                            loadChapterPage(path, page).also { onPage(it, page) }
                        }
                    }
                }.awaitAll()
            }
        }
        return OnlineNovel(details, FreeWebNovelParser.assembleChapters(listOf(first) + rest))
    }

    /** One server page (40 chapters) of the list; the site's page number is verified. */
    suspend fun loadChapterPage(path: String, page: Int): ChapterPage {
        require(FreeWebNovelParser.isNovelPath(path)) { "Not a novel path: $path" }
        val json = get(
            "$path?ajax=chapters&page=$page&pageSize=${FreeWebNovelParser.PAGE_SIZE}",
            ajax = true,
        )
        val parsed = FreeWebNovelParser.parseChapterPage(json)
        // The site answers an out-of-range page with its last page.
        if (parsed.page != page) throw OnlineException("The site returned page ${parsed.page} instead of $page.")
        return parsed
    }

    /** (articleId, chapterId) from a chapter page's config, for its comment thread. */
    suspend fun loadChapterConfig(path: String): Pair<Int, Int>? =
        FreeWebNovelParser.chapterConfig(get(path))

    suspend fun loadChapter(path: String): List<Block> {
        require(FreeWebNovelParser.isChapterPath(path)) { "Not a chapter path: $path" }
        return FreeWebNovelParser.parseChapter(get(path))
    }

    /** Raw bytes of a cover image; only same-site cover URLs are fetched. */
    suspend fun loadCover(url: String): ByteArray? {
        if (!FreeWebNovelParser.isCoverUrl(url)) return null
        return withContext(Dispatchers.IO) {
            val connection = URL(url).openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = TIMEOUT_MS
                connection.readTimeout = TIMEOUT_MS
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("User-Agent", USER_AGENT)
                if (connection.responseCode !in 200..299) return@withContext null
                runCatching {
                    connection.inputStream.use { input ->
                        readCappedBytes(input, MAX_COVER_BYTES) {
                            OnlineException("The response was unexpectedly large.")
                        }
                    }
                }.getOrNull()
            } catch (e: IOException) {
                null
            } finally {
                connection.disconnect()
            }
        }
    }

    /** Retries a rate-limited request a few times with growing pauses, then gives up visibly. */
    private suspend fun get(path: String, ajax: Boolean = false): String {
        var attempt = 0
        while (true) {
            try {
                return fetch(path, ajax)
            } catch (e: RateLimitedException) {
                val pause = RATE_LIMIT_BACKOFF_MS.getOrNull(attempt++) ?: throw OnlineException(e.message!!)
                delay(pause)
            }
        }
    }

    private class RateLimitedException : Exception("The site is rate limiting requests. Wait a minute and try again.")

    private suspend fun fetch(path: String, ajax: Boolean): String =
        withContext(Dispatchers.IO) {
            val connection = (URL(FreeWebNovelParser.ORIGIN + path).openConnection() as HttpURLConnection)
            try {
                connection.connectTimeout = TIMEOUT_MS
                connection.readTimeout = TIMEOUT_MS
                connection.instanceFollowRedirects = true
                connection.setRequestProperty("User-Agent", USER_AGENT)
                connection.setRequestProperty("Accept-Language", "en")
                // Setting it ourselves keeps the header honest: the platform would otherwise ask
                // for gzip and decompress it behind our back, with no size limit on the result.
                connection.setRequestProperty("Accept-Encoding", "gzip")
                if (ajax) connection.setRequestProperty("X-Requested-With", "XMLHttpRequest")

                val code = connection.responseCode
                if (connection.url.host != URL(FreeWebNovelParser.ORIGIN).host) {
                    throw OnlineException("The site redirected somewhere unexpected.")
                }
                when {
                    code == 429 -> throw RateLimitedException()
                    code == 403 -> throw OnlineException("The site refused the request (403). It may be blocking apps right now.")
                    code == 404 -> throw OnlineException("That page no longer exists on the site.")
                    code !in 200..299 -> throw OnlineException("The site returned an error ($code).")
                }
                connection.inputStream.use { raw ->
                    val encoding = connection.contentEncoding?.lowercase().orEmpty()
                    val body = if (encoding.contains("gzip")) GZIPInputStream(raw) else raw
                    // Read from the (possibly decompressed) stream, capped as it arrives, so a
                    // compressed response can never expand into an unbounded buffer.
                    readCappedBytes(body, MAX_BODY_BYTES) {
                        OnlineException("The response was unexpectedly large.")
                    }.toString(Charsets.UTF_8)
                }
            } catch (e: OnlineException) {
                throw e
            } catch (e: UnknownHostException) {
                throw OnlineException("No internet connection.", e)
            } catch (e: SocketTimeoutException) {
                throw OnlineException("The site took too long to respond.", e)
            } catch (e: IOException) {
                throw OnlineException("Couldn't reach the site. Check your connection.", e)
            } finally {
                connection.disconnect()
            }
        }
}
