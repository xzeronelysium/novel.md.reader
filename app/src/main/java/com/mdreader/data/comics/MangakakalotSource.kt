package com.mdreader.data.comics

import java.net.URLEncoder

/**
 * MangaKakalot, from its live home (mangakakalot.gg — the old .com is an ad redirect). Search
 * and series pages sit behind a managed Cloudflare challenge, so they go through the shared
 * [ChallengeSession]: one offscreen WebView clears it for the host, the honest way Mihon does
 * it. Chapters come from the site's own JSON API and the pages themselves from its satellite
 * reader (mangagoku.com), which serves plainly. All HTML/JSON parsing lives in
 * [MangakakalotParser]; this object only fetches and walks the network.
 */
object MangakakalotSource : ComicSource {
    override val id = "mangakakalot"
    override val name = "MangaKakalot"
    override val origin = MANGAKAKALOT_ORIGIN

    /** Where the chapters are actually read, served without a challenge. */
    const val SATELLITE_ORIGIN = MANGAKAKALOT_SATELLITE

    private val gate = RateGate(600)
    private val session = ChallengeSession(origin = origin, label = "MangaKakalot")

    /** A site path (or an absolute http(s) URL) turned into a request URL. */
    private fun resolve(path: String): String = when {
        path.startsWith("https://", ignoreCase = true) ||
            path.startsWith("http://", ignoreCase = true) -> path

        path.startsWith("/") -> origin + path
        else -> "$origin/$path"
    }

    override suspend fun search(query: String, page: Int): ComicSearchPage {
        // The engine's search path: words joined by underscores, pages as ?page=N.
        val term = query.trim().lowercase()
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
            .joinToString("_") { URLEncoder.encode(it, "UTF-8") }
        val url = resolve("/search/story/$term") + if (page > 1) "?page=$page" else ""
        val html = session.get(url, gate)
        return ComicSearchPage(
            hits = MangakakalotParser.parseSearch(html, origin),
            hasNext = MangakakalotParser.hasNextPage(html, page),
            page = page,
        )
    }

    override suspend fun details(path: String): ComicDetails =
        MangakakalotParser.parseDetails(session.get(resolve(path), gate), origin)

    /**
     * The series page ships only an empty container: chapters come from the site's JSON API,
     * fifty a page. Walk it until its own pagination says stop, advancing by the API's item
     * offset. A page that repeats what we already have ends the walk, so a stuck API cannot
     * spin here forever.
     */
    override suspend fun chapters(seriesPath: String): List<ComicChapter> {
        val slug = seriesPath.trimEnd('/').substringAfterLast('/')
        if (slug.isEmpty()) throw ComicException("That manga link has no series id.")

        val seen = LinkedHashSet<String>()
        val chapters = mutableListOf<ComicChapter>()
        var offset = 0
        while (true) {
            val answer = MangakakalotParser.parseChapterPage(
                session.get("$origin/api/manga/$slug/chapters?offset=$offset", gate),
                slug,
            )
            val fresh = answer.chapters.filter { seen.add(it.path) }
            chapters += fresh
            offset += answer.chapters.size
            if (!answer.hasMore || answer.chapters.isEmpty()) break
            if (fresh.isEmpty()) break
            if (answer.total?.let { offset >= it } == true) break
        }
        if (chapters.isEmpty()) throw ComicException("That manga has no chapters yet.")
        // The API answers newest first; reading order is oldest first.
        return chapters.asReversed()
    }

    override suspend fun pages(chapterPath: String): List<String> =
        MangakakalotParser.parsePages(session.get(resolve(chapterPath), gate))

    override fun imageHeaders(url: String): Map<String, String> = mapOf("Referer" to "$origin/")

    override suspend fun imageBytes(url: String): ByteArray? =
        ComicOkHttp.bytes(url, imageHeaders(url))
}
