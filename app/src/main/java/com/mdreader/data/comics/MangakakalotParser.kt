package com.mdreader.data.comics

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.json.JSONObject
import java.net.URI

/** Shared so the parser and the network source agree on hosts without either initializing the other. */
internal const val MANGAKAKALOT_ORIGIN = "https://www.mangakakalot.gg"
internal const val MANGAKAKALOT_SATELLITE = "https://www.mangagoku.com"

private val originHost = URI(MANGAKAKALOT_ORIGIN).host
private val satelliteHost = URI(MANGAKAKALOT_SATELLITE).host

/**
 * Pure parsing for MangaKakalot: search results in panel_story_list, the info list on the series
 * page, chapters from the site's JSON API, and pages as the satellite reader's page images.
 * No network, no Android — everything here is exercised by unit tests against real-page excerpts.
 */
object MangakakalotParser {
    private const val IMAGE_HOST = "2xstorage.com"

    /** One answer from the chapters API, newest first exactly as the site serves it. */
    data class ChapterPage(
        val chapters: List<ComicChapter>,
        val hasMore: Boolean,
        /** Total chapters the API reports, when it reports one. */
        val total: Int?,
    )

    fun parseSearch(html: String, origin: String): List<ComicHit> {
        val doc = Jsoup.parse(html, origin)
        val seen = LinkedHashSet<String>()
        return doc.select(".panel_story_list .story_item").mapNotNull { item ->
            val link = item.selectFirst(".story_name a[href]") ?: return@mapNotNull null
            val path = sitePath(link.absUrl("href"), origin) ?: return@mapNotNull null
            if (!path.startsWith("/manga/") || !seen.add(path)) return@mapNotNull null
            ComicHit(
                title = link.text().trim(),
                path = path,
                cover = imageUrl(item.select("img")),
            )
        }
    }

    /**
     * Exact next-page link, not a loose substring: `page=2` must not match `page=20`.
     */
    fun hasNextPage(html: String, page: Int): Boolean {
        val wanted = page + 1
        return Jsoup.parse(html)
            .select(".panel_page_number a[href], .group_page a[href]")
            .any { link -> pageNumber(link.attr("href")) == wanted }
    }

    private fun pageNumber(href: String): Int? = href.substringAfter('?', "")
        .split('&')
        .firstOrNull { it.startsWith("page=") }
        ?.substringAfter('=')
        ?.toIntOrNull()

    fun parseDetails(html: String, origin: String): ComicDetails {
        val doc = Jsoup.parse(html, origin)
        val info = doc.selectFirst("ul.manga-info-text")
            ?: throw ComicException("That page doesn't look like a manga page.")
        val title = info.selectFirst("h1")?.text()?.trim().orEmpty()
        if (title.isEmpty()) throw ComicException("That page doesn't look like a manga page.")

        val lines = info.select("li").map { it.text().trim() }
        fun after(label: String): String {
            val marker = Regex("^${Regex.escape(label)}\\s*:\\s*(.*)$", RegexOption.IGNORE_CASE)
            return lines.firstNotNullOfOrNull { line ->
                marker.find(line)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
            }.orEmpty()
        }

        val summary = doc.selectFirst("#contentBox")?.let { box ->
            box.select("h2").remove()
            box.text().trim()
        }.orEmpty()

        return ComicDetails(
            title = title,
            author = after("Author(s)"),
            status = after("Status"),
            description = summary,
            genres = info.select("li.genres a")
                .map { it.text().trim() }
                .filter { it.isNotEmpty() }
                .distinct(),
            cover = imageUrl(doc.select(".manga-info-pic img")),
        )
    }

    /**
     * One page of the chapters API. Both the chapter list and its pagination come from the same
     * answer, so callers parse the JSON once and get the `total` they need to bound the walk.
     */
    fun parseChapterPage(json: String, slug: String): ChapterPage {
        val data = runCatching { JSONObject(json).getJSONObject("data") }.getOrNull()
            ?: throw ComicException("That manga's chapter list came back in an unexpected format.")
        val array = data.optJSONArray("chapters")
            ?: throw ComicException("That manga has no chapters yet.")
        val chapters = (0 until array.length()).mapNotNull { i ->
            val item = array.optJSONObject(i) ?: return@mapNotNull null
            val chapterSlug = item.optString("chapter_slug")
            if (chapterSlug.isBlank()) return@mapNotNull null
            ComicChapter(
                title = item.optString("chapter_name").ifBlank { "Chapter ${item.optInt("chapter_num")}" },
                path = "$MANGAKAKALOT_SATELLITE/manga/$slug/$chapterSlug",
                date = item.optString("updated_at"),
            )
        }
        val pagination = data.optJSONObject("pagination")
        return ChapterPage(
            chapters = chapters,
            hasMore = pagination?.optBoolean("has_more") == true,
            total = pagination?.optInt("total")?.takeIf { it > 0 },
        )
    }

    fun parsePages(html: String): List<String> {
        // The reader's page images carry "... Chapter N page M - MangaGoku" alts; covers don't.
        val doc = Jsoup.parse(html, MANGAKAKALOT_SATELLITE)
        val pages = doc.select("img[src][alt]")
            .filter { img ->
                img.attr("alt").contains(" page ", ignoreCase = true) &&
                    img.absUrl("src").let { it.startsWith("https://") && IMAGE_HOST in it }
            }
            .map { it.absUrl("src") }
            .distinct()
        if (pages.isEmpty()) throw ComicException("That chapter has no pages.")
        return pages
    }

    /** Covers and pages live on the site, its satellite reader or its image host. */
    fun isImageUrl(url: String): Boolean = runCatching {
        val parsed = URI(url)
        parsed.scheme?.equals("https", ignoreCase = true) == true && when (parsed.host?.lowercase()) {
            originHost, satelliteHost -> true
            else -> parsed.host?.endsWith(".2xstorage.com", ignoreCase = true) == true
        }
    }.getOrDefault(false)

    /** Same-site paths only; absolute URLs from other hosts are refused. */
    internal fun sitePath(href: String, origin: String): String? {
        val value = href.trim()
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        val originHost = runCatching { URI(origin).host?.lowercase() }.getOrNull() ?: return null
        val path = when {
            uri.host == null && value.startsWith("/") -> value
            else -> {
                val host = uri.host?.lowercase() ?: return null
                if (host != originHost && host != originHost.removePrefix("www.")) return null
                uri.path.orEmpty()
            }
        }
        return path.substringBefore('?').substringBefore('#').trimEnd('/')
            .takeIf { it.startsWith("/manga/") || it.startsWith("/chapter/") }
    }

    /** First non-blank src/data-src on the given images, resolved against the page's base URI. */
    private fun imageUrl(images: Iterable<Element>): String = images.firstNotNullOfOrNull { image ->
        listOf("src", "data-src").firstNotNullOfOrNull { key ->
            image.attr(key).takeIf { it.isNotBlank() }?.let { image.absUrl(key) }
        }
    }.orEmpty()
}
