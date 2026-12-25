package com.mdreader.data.comics

import android.content.Context
import com.mdreader.data.AccountStore
import com.mdreader.data.BrowseSort
import com.mdreader.data.comments.CommentEntry
import org.jsoup.nodes.Element
import org.json.JSONObject
import java.net.URLEncoder

/**
 * BatCave is a DLE site behind a JavaScript challenge (Cloudflare's "Just a moment" today, the
 * older DLE Guard redirect at other times). Plain HTTP cannot pass either, so the shared
 * [ChallengeSession] clears it once per process with one offscreen WebView; the DLE quirks —
 * the __guard_trust gate cookie, the decoy 404 on a cold jar, the homepage prime — are its
 * configuration here.
 */
object BatCaveSource : ComicSource {
    override val id = AccountStore.SOURCE_BATCAVE
    override fun ownsPath(path: String): Boolean =
        path.startsWith("/comix/") || path.startsWith("/reader/")
    override val name = "BatCave"
    override val origin = "https://batcave.biz"

    private val gate = RateGate(1_200)
    private val session = ChallengeSession(
        origin = origin,
        extraGuardCookie = "__guard_trust",
        decoyNotFound = true,
        primeHomepage = true,
        label = "BatCave",
    )

    private fun url(path: String) = if (path.startsWith("http")) path else origin + path

    override suspend fun search(query: String, page: Int): ComicSearchPage {
        val path = "/search/" + URLEncoder.encode(query.trim(), "UTF-8") + if (page > 1) "/page/$page" else ""
        return BatCaveParser.parseSearchPage(session.get(url(path), gate), origin, page)
    }

    /** One memoized fetch per series page: details and chapters parse the same HTML. */
    private suspend fun seriesHtmlMemo(path: String): String =
        ComicMemo.remember("series-html|$id|$path", 10 * 60 * 1000L) {
            session.get(url(path), gate)
        }

    /**
     * Latest is the comics catalog itself, whose default sort is newest posts first. Popular is
     * the site's own "Popular now" page (`/watched/`): one poster grid, no paging.
     */
    override suspend fun browse(sort: BrowseSort, page: Int): ComicSearchPage = when (sort) {
        BrowseSort.Latest -> {
            val path = if (page > 1) "/comix/page/$page/" else "/comix/"
            BatCaveParser.parseBrowse(session.get(url(path), gate), origin, page)
        }

        BrowseSort.Popular ->
            BatCaveParser.parsePopular(session.get(url("/watched/"), gate), origin, page)
    }

    override suspend fun details(path: String): ComicDetails =
        BatCaveParser.parseDetails(seriesHtmlMemo(path), origin)

    override suspend fun chapters(seriesPath: String): List<ComicChapter> =
        BatCaveParser.parseChapters(seriesHtmlMemo(seriesPath))

    override suspend fun pages(chapterPath: String): List<String> {
        val (newsId, chapterId) = BatCaveParser.chapterIds(chapterPath)
            ?: throw ComicException("That chapter link is not a BatCave reader link.")
        val body = JSONObject()
            .put("news_id", newsId)
            .put("chapter_id", chapterId)
            .toString()
        val json = session.post(
            "$origin/engine/ajax/controller.php?mod=api&action=reader/getChapterData",
            body,
            gate,
        )
        return BatCaveParser.parsePageImages(json)
    }

    /** The series page as served (comments and their form live there), through the session. */
    suspend fun seriesHtml(seriesPath: String): String = session.get(url(seriesPath), gate)

    /** A form-encoded POST through the session (comment and login forms). */
    suspend fun postForm(targetUrl: String, formBody: String): String =
        session.postForm(targetUrl, formBody, gate)

    /**
     * Logs in with the site's own form (username + password); the session cookies the site
     * sets are the session, kept by the shared cookie store. Verified by the username
     * turning up in the header, the way the site itself shows a signed-in member.
     */
    suspend fun login(username: String, password: String): Boolean {
        val body = "login_name=${URLEncoder.encode(username, "UTF-8")}" +
            "&login_password=${URLEncoder.encode(password, "UTF-8")}" +
            "&login=submit"
        session.postForm("$origin/index.php?do=login", body, gate)
        val home = runCatching { session.get("$origin/", gate) }.getOrDefault("")
        return home.contains("/user/$username/", ignoreCase = true)
    }

    /** The signed-in member's name from the header, or null when signed out (OAuth polling). */
    suspend fun homepageUsername(): String? {
        val home = runCatching { session.get("$origin/", gate) }.getOrNull() ?: return null
        return Regex("href=\"/user/([^\"]+)/\"").findAll(home)
            .firstOrNull { it.groupValues[1] !in setOf("login", "logout") }
            ?.groupValues?.get(1)
    }

    /** Logs out and drops this host's cookies only (the challenge re-clears itself). */
    suspend fun logout() {
        runCatching { session.get("$origin/index.php?action=logout", gate) }
        ComicOkHttp.clearHostCookies(origin)
    }

    override fun imageHeaders(url: String): Map<String, String> = mapOf("Referer" to "$origin/")

    override suspend fun imageBytes(url: String): ByteArray? =
        ComicOkHttp.bytes(url, imageHeaders(url))

    override suspend fun openImage(url: String): java.io.InputStream? =
        ComicOkHttp.openImage(url, imageHeaders(url))
}

/** The application context, set once from MainActivity so a data object can build a WebView. */
object AppContextHolder {
    @Volatile
    var context: Context? = null

    val requireContext: Context
        get() = context ?: throw ComicException("The comic session isn't initialised yet.")
}

/** Pure parsing for BatCave, testable against saved pages and JSON. */
object BatCaveParser {

    fun parseSearch(html: String, origin: String): List<ComicHit> =
        searchHits(org.jsoup.Jsoup.parse(html, origin), origin)

    /** One parse serves both the hits and the pager's next-link check. */
    fun parseSearchPage(html: String, origin: String, page: Int): ComicSearchPage {
        val doc = org.jsoup.Jsoup.parse(html, origin)
        return ComicSearchPage(
            hits = searchHits(doc, origin),
            hasNext = hasNextFrom(doc, page),
            page = page,
        )
    }

    private fun searchHits(doc: org.jsoup.nodes.Document, origin: String): List<ComicHit> {
        val seen = LinkedHashSet<String>()
        return doc.select("#dle-content .readed, #dle-content article.readed").mapNotNull { item ->
            val link = item.selectFirst(".readed__title a[href], a[href*=/comix/]") ?: return@mapNotNull null
            val href = link.attr("href")
            val path = path(href, origin) ?: return@mapNotNull null
            if (!seen.add(path)) return@mapNotNull null
            val title = link.text().trim().ifEmpty { link.attr("title").trim() }
            if (title.isEmpty()) return@mapNotNull null
            val id = path.substringAfterLast('/').substringBefore('-')
            val cover = item.selectFirst(".readed__img img, img")?.absUrl("src").orEmpty()
                .ifEmpty { "$origin/uploads/posts/hd/$id.webp" }
            ComicHit(title = title, path = path, cover = cover)
        }
    }

    /** Cards per catalog page; a page this full is followed by another. */
    private const val CATALOG_PAGE_SIZE = 10

    /**
     * One page of the comics catalog (`/comix/`), newest posts first. The cards lazy-load their
     * covers: the real URL is in `data-src` and `src` is a placeholder pixel, so `data-src` wins.
     */
    fun parseBrowse(html: String, origin: String, page: Int): ComicSearchPage {
        val doc = org.jsoup.Jsoup.parse(html, origin)
        val seen = LinkedHashSet<String>()
        val hits = doc.select("#dle-content .readed, #dle-content article.readed").mapNotNull { item ->
            // The cover link comes first in a card and carries no text; the title link owns both.
            val link = item.selectFirst(".readed__title a[href]") ?: item.selectFirst("a[href]")
                ?: return@mapNotNull null
            val href = link.attr("href")
            val path = path(href, origin) ?: return@mapNotNull null
            if (!seen.add(path)) return@mapNotNull null
            val title = item.selectFirst(".readed__title")?.text()?.trim().orEmpty()
                .ifEmpty { link.text().trim() }
                .ifEmpty { link.attr("title").trim() }
            if (title.isEmpty()) return@mapNotNull null
            val id = path.substringAfterLast('/').substringBefore('-')
            ComicHit(
                title = title,
                path = path,
                meta = item.select(".readed__meta-item").map { it.text().trim() }
                    .filter { it.isNotEmpty() }
                    .joinToString(" · "),
                cover = coverOf(item.selectFirst(".readed__img img, img"), origin)
                    .ifEmpty { "$origin/uploads/posts/hd/$id.webp" },
            )
        }
        val hasNext = doc.select(".pagination a[href]").any {
            it.absUrl("href").trimEnd('/').endsWith("/comix/page/${page + 1}")
        } || hits.size >= CATALOG_PAGE_SIZE
        return ComicSearchPage(hits = hits, hasNext = hasNext, page = page)
    }

    /** The "Popular now" page (`/watched/`): a poster grid with ratings, one page only. */
    fun parsePopular(html: String, origin: String, page: Int): ComicSearchPage {
        val doc = org.jsoup.Jsoup.parse(html, origin)
        val scoped = doc.select("#dle-content a.poster[href]")
        val posters = scoped.ifEmpty { doc.select("a.poster[href]") }
        val seen = LinkedHashSet<String>()
        val hits = posters.mapNotNull { poster ->
            val path = path(poster.attr("href"), origin) ?: return@mapNotNull null
            if (!seen.add(path)) return@mapNotNull null
            val title = poster.selectFirst(".poster__title")?.text()?.trim().orEmpty()
                .ifEmpty { poster.selectFirst("img")?.attr("alt")?.trim().orEmpty() }
            if (title.isEmpty()) return@mapNotNull null
            val rating = poster.selectFirst(".poster__label--rate")?.text()?.trim().orEmpty()
            val meta = (listOf(rating) + poster.select(".poster__subtitle li").map { it.text().trim() })
                .filter { it.isNotEmpty() }
                .joinToString(" · ")
            ComicHit(
                title = title,
                path = path,
                meta = meta,
                cover = coverOf(poster.selectFirst("img"), origin),
            )
        }
        return ComicSearchPage(hits = hits, hasNext = false, page = page)
    }

    /** A card's cover: the lazy `data-src` when there is one, made absolute on this origin. */
    private fun coverOf(img: org.jsoup.nodes.Element?, origin: String): String {
        if (img == null) return ""
        val raw = img.attr("data-src").ifBlank { img.attr("src") }.trim()
        if (raw.isEmpty() || raw.startsWith("data:")) return ""
        return when {
            raw.startsWith("http://", true) || raw.startsWith("https://", true) -> raw
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("/") -> origin + raw
            else -> "$origin/$raw"
        }
    }

    fun hasNextPage(html: String, page: Int): Boolean =
        hasNextFrom(org.jsoup.Jsoup.parse(html, "https://batcave.biz"), page)

    private fun hasNextFrom(doc: org.jsoup.nodes.Document, page: Int): Boolean {
        return doc.select("a[href*=/search/][href*=/page/]").any {
            it.attr("href").contains("/page/${page + 1}")
        } || doc.select(".pagination a, .navigation a").any {
            it.attr("href").contains("/page/${page + 1}")
        }
    }

    fun parseDetails(html: String, origin: String): ComicDetails {
        val doc = org.jsoup.Jsoup.parse(html, origin)
        val title = doc.selectFirst("header.page__header h1")?.text()?.trim()
            ?: doc.selectFirst("h1")?.text()?.trim().orEmpty()
        if (title.isEmpty()) throw ComicException("That page doesn't look like a comic page.")
        val info = doc.select("div.page__info li, ul.page__info li").map { it.text().trim() }
        val status = info.firstOrNull { it.startsWith("Release type", ignoreCase = true) }
            ?.substringAfter(':', "")?.trim().orEmpty()
            .ifEmpty { info.firstOrNull { it.startsWith("Status", ignoreCase = true) }?.substringAfter(':', "")?.trim().orEmpty() }
        val text = doc.selectFirst("div.page__text")?.text()?.trim().orEmpty()
        val extra = info.filterNot { it.startsWith("Release type", true) || it.startsWith("Status", true) }
            .joinToString(" · ")
        return ComicDetails(
            title = title,
            author = "",
            status = status,
            description = text.ifEmpty { extra },
            genres = doc.select("div.page__tags a").map { it.text().trim() }.filter { it.isNotEmpty() },
            cover = doc.selectFirst("div.page__poster img")?.absUrl("src").orEmpty(),
        )
    }

    /** Chapters come from `window.__DATA__`, newest first there; return reading order. */
    fun parseChapters(html: String): List<ComicChapter> {
        val json = dataObject(html) ?: throw ComicException("The chapter list wasn't on that page.")
        val newsId = json.optString("news_id")
        val chapters = json.optJSONArray("chapters") ?: return emptyList()
        val xhash = json.optString("xhash")
        val list = (0 until chapters.length()).mapNotNull { i ->
            val chapter = chapters.optJSONObject(i) ?: return@mapNotNull null
            val id = chapter.optString("id")
            if (id.isEmpty()) return@mapNotNull null
            ComicChapter(
                title = chapter.optString("title").ifEmpty { "Chapter ${chapter.optString("posi")}" },
                path = "/reader/$newsId/$id$xhash",
                date = chapter.optString("date"),
            )
        }
        return list.asReversed()
    }

    /** `{data:{images:[...]}}` from the reader AJAX endpoint. */
    fun parsePageImages(json: String): List<String> {
        val root = runCatching { JSONObject(json) }.getOrNull()
            ?: throw ComicException("The page list came back in an unexpected format.")
        val data = root.optJSONObject("data") ?: root
        val images = data.optJSONArray("images") ?: throw ComicException("That chapter has no pages.")
        val list = (0 until images.length()).mapNotNull { i ->
            images.optString(i).takeIf { it.startsWith("http") }
        }
        if (list.isEmpty()) throw ComicException("That chapter has no pages.")
        return list
    }

    /** `/reader/123/456abc` → 123, 456abc. */
    fun chapterIds(path: String): Pair<String, String>? {
        val parts = path.trimEnd('/').split('/')
        if (parts.size < 4 || parts[1] != "reader") return null
        val chapter = parts.last()
        val news = parts[parts.size - 2]
        if (news.isEmpty() || chapter.isEmpty()) return null
        return news to chapter
    }

    private fun dataObject(html: String): JSONObject? {
        val start = html.indexOf("window.__DATA__")
        if (start < 0) return null
        val brace = html.indexOf('{', start)
        if (brace < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        var end = -1
        for (i in brace until html.length) {
            val c = html[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            end = i + 1
                            break
                        }
                    }
                }
            }
        }
        if (end < 0) return null
        return runCatching { JSONObject(html.substring(brace, end)) }.getOrNull()
    }

    /** The series page comment form's hidden state, scraped fresh before posting. */
    data class CommentForm(val postId: String, val userHash: String, val question: String?)

    fun commentForm(html: String): CommentForm? {
        val doc = org.jsoup.Jsoup.parse(html)
        val form = doc.selectFirst("#dle-comments-form") ?: return null
        val postId = form.selectFirst("input[name=post_id]")?.attr("value").orEmpty()
        if (postId.isEmpty()) return null
        return CommentForm(
            postId = postId,
            userHash = form.selectFirst("input[name=user_hash]")?.attr("value").orEmpty(),
            question = doc.selectFirst("#dle-question")?.text()?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    /**
     * The series page's server-rendered comment tree. Replies nest as items inside their
     * parent item, so each entry's replies are the items whose nearest item ancestor is it.
     */
    fun parseComments(html: String, origin: String): List<CommentEntry> {
        val doc = org.jsoup.Jsoup.parse(html, origin)
        val scoped = doc.select("#dle-comments-list li.comments-tree-item")
        val items = scoped.ifEmpty { doc.select("li.comments-tree-item") }
        fun nearestItemAncestor(el: Element): Element? =
            el.parents().firstOrNull { it.tagName() == "li" && it.hasClass("comments-tree-item") }
        fun build(item: Element): CommentEntry {
            val own = item.selectFirst(".comment-item") ?: item
            val main = own.selectFirst(".comment-item__main")
            val avatarRaw = own.selectFirst(".js-comm-avatar img")?.let {
                it.attr("data-src").ifBlank { it.attr("src") }
            }.orEmpty()
            return CommentEntry(
                id = item.id().substringAfterLast('-'),
                author = own.selectFirst(".js-comm-author a")?.text()?.trim().orEmpty(),
                avatarUrl = when {
                    avatarRaw.isEmpty() || avatarRaw.startsWith("data:") -> null
                    avatarRaw.startsWith("//") -> "https:$avatarRaw"
                    avatarRaw.startsWith("/") -> origin + avatarRaw
                    else -> avatarRaw
                },
                text = main?.text()?.trim().orEmpty(),
                createdLabel = own.selectFirst(".comment-item__date")?.text()?.trim().orEmpty(),
                upvotes = own.selectFirst(".ratingplus")?.text()?.trim()?.removePrefix("+")?.toIntOrNull() ?: 0,
                spoiler = main?.selectFirst("[class*=spoiler]") != null,
                replies = items.filter { nearestItemAncestor(it) == item }.map { build(it) },
            )
        }
        return items.filter { nearestItemAncestor(it) == null }.map { build(it) }
    }

    /**
     * The anti-bot question DLE puts to guest commenters ("How many days are in a week?
     * (in numbers)", small sums). Answers the shapes that admit one; null when unsure —
     * guessing wrong just earns the site's rejection, so only confident answers are offered.
     */
    fun solveQuestion(text: String): String? {
        val lower = text.lowercase()
        val knownRegex = listOf(
            Regex("days?[^.]*\\bweek\\b") to "7",
            Regex("months?[^.]*\\byear\\b") to "12",
            Regex("hours?[^.]*\\bday\\b") to "24",
            Regex("minutes?[^.]*\\bhour\\b") to "60",
            Regex("seconds?[^.]*\\bminute\\b") to "60",
        )
        knownRegex.firstOrNull { it.first.containsMatchIn(lower) }?.let { return it.second }
        val known = listOf(
            "legs on a spider" to "8",
            "colors of the rainbow" to "7",
            "continents" to "7",
            "planets" to "8",
        )
        known.firstOrNull { lower.contains(it.first) }?.let { return it.second }
        val match = Regex("(\\d+)\\s*([+\\-*/x×])\\s*(\\d+)").find(lower) ?: return null
        val a = match.groupValues[1].toDoubleOrNull() ?: return null
        val b = match.groupValues[3].toDoubleOrNull() ?: return null
        val result = when (match.groupValues[2]) {
            "+" -> a + b
            "-" -> a - b
            "*", "x", "×" -> a * b
            "/" -> if (b == 0.0) return null else a / b
            else -> return null
        }
        return if (result == result.toLong().toDouble()) result.toLong().toString() else null
    }

    private fun path(href: String, origin: String): String? = when {
        href.startsWith("$origin/") -> href.removePrefix(origin)
        href.startsWith("/") && !href.startsWith("//") -> href
        else -> null
    }?.substringBefore('?')?.substringBefore('#')?.trimEnd('/')
}
