package com.mdreader.data.comics

import com.mdreader.data.AccountStore
import com.mdreader.data.BrowseSort
import java.net.URLEncoder

/**
 * Asura Scans, at asurascans.com. Series and reader pages sit behind a managed Cloudflare
 * challenge, so they go through the shared [ChallengeSession]: one offscreen WebView clears it
 * for the host, the honest way Mihon does it. Search uses the site's own offset-paginated JSON
 * API; chapter lists and page images are server-rendered on the comic pages. All parsing lives
 * in [AsuraParser]; this object only fetches.
 */
object AsuraSource : ComicSource {
    override val id = AccountStore.SOURCE_ASURA
    override fun ownsPath(path: String): Boolean = path.startsWith("/comics/")
    override val name = "Asura Scans"
    override val origin = ASURA_ORIGIN

    private val gate = RateGate(600)
    private val session = ChallengeSession(origin = origin, label = "Asura Scans")
    private val pageSize = 24

    /** A site path (or an absolute http(s) URL) turned into a request URL. */
    private fun resolve(path: String): String = when {
        path.startsWith("https://", ignoreCase = true) ||
            path.startsWith("http://", ignoreCase = true) -> path

        path.startsWith("/") -> origin + path
        else -> "$origin/$path"
    }

    override suspend fun search(query: String, page: Int): ComicSearchPage {
        val offset = (page - 1) * pageSize
        val term = URLEncoder.encode(query.trim(), "UTF-8")
        val url = "$origin/api/search?q=$term&limit=$pageSize&offset=$offset"
        val answer = AsuraParser.parseSearch(session.get(url, gate), origin)
        return ComicSearchPage(hits = answer.hits, hasNext = answer.hasNext, page = page)
    }

    /** The site's browse grid: `sort=latest` follows the newest chapters, `sort=popular` its chart. */
    override suspend fun browse(sort: BrowseSort, page: Int): ComicSearchPage {
        val slug = if (sort == BrowseSort.Latest) "latest" else "popular"
        val query = if (page > 1) "sort=$slug&page=$page" else "sort=$slug"
        return AsuraParser.parseBrowse(session.get("$origin/browse/comics?$query", gate), origin, page)
    }

    /** The chapter's numeric id from its reader page, which the comments API targets. */
    suspend fun chapterId(chapterPath: String): String? =
        AsuraParser.chapterId(session.get(resolve(chapterPath), gate), origin)

    /** One memoized fetch per series page: details and chapters parse the same HTML. */
    private suspend fun seriesHtml(path: String): String =
        ComicMemo.remember("series-html|$id|$path", 10 * 60 * 1000L) {
            session.get(resolve(path), gate)
        }

    override suspend fun details(path: String): ComicDetails =
        AsuraParser.parseDetails(seriesHtml(path), origin)

    override suspend fun chapters(seriesPath: String): List<ComicChapter> {
        // The site ships the full list (300+ chapters included), newest first.
        val chapters = AsuraParser.parseChapters(seriesHtml(seriesPath), origin)
        if (chapters.isEmpty()) throw ComicException("That series has no chapters yet.")
        return chapters.asReversed()
    }

    override suspend fun pages(chapterPath: String): List<String> =
        AsuraParser.parsePages(session.get(resolve(chapterPath), gate))

    override fun imageHeaders(url: String): Map<String, String> = mapOf("Referer" to "$origin/")
}
