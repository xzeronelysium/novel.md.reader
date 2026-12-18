package com.mdreader.data.comics

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.json.JSONObject
import java.net.URI

/** Shared so the parser and the network source agree on hosts without either initializing the other. */
internal const val ASURA_ORIGIN = "https://asurascans.com"

private val bareHost = URI(ASURA_ORIGIN).host.removePrefix("www.")
private val originHosts = setOf(bareHost, "www.$bareHost")
private val cdnHost = URI("https://cdn.asurascans.com").host

/**
 * Pure parsing for Asura Scans: search comes from the site's own JSON API, while the series and
 * reader pages are server-rendered. No network, no Android — everything here is unit tested
 * against excerpts of the live responses.
 */
object AsuraParser {
    /** Cards per browse page; a page this full is followed by another. */
    private const val BROWSE_PAGE_SIZE = 20

    data class SearchResult(
        val hits: List<ComicHit>,
        val hasNext: Boolean,
        val total: Int?,
    )

    /** GET /api/search?q=...&limit=N&offset=N — the same endpoint the site's own search uses. */
    fun parseSearch(json: String, origin: String): SearchResult {
        val root = runCatching { JSONObject(json) }.getOrNull()
            ?: throw ComicException("Asura's search came back in an unexpected format.")
        val data = root.optJSONArray("data")
            ?: throw ComicException("Asura's search came back in an unexpected format.")
        val seen = LinkedHashSet<String>()
        val hits = (0 until data.length()).mapNotNull { i ->
            val item = data.optJSONObject(i) ?: return@mapNotNull null
            val title = item.optString("title").trim()
            val path = sitePath(item.optString("public_url"), origin) ?: return@mapNotNull null
            if (title.isEmpty() || !path.startsWith("/comics/") || !seen.add(path)) return@mapNotNull null
            val status = item.optString("status").trim()
            val chapters = item.optInt("chapter_count", 0)
            ComicHit(
                title = title,
                path = path,
                meta = listOf(
                    status.replaceFirstChar { it.uppercase() },
                    "$chapters chapters",
                ).filter { it.isNotBlank() }.joinToString(" · "),
                cover = item.optString("cover").trim(),
                remoteId = item.optString("id").ifEmpty { item.optString("series_id") },
            )
        }
        val meta = root.optJSONObject("meta")
        return SearchResult(
            hits = hits,
            hasNext = meta?.optBoolean("has_more") == true,
            total = meta?.optInt("total")?.takeIf { it > 0 },
        )
    }

    /**
     * One page of the browse grid (`/browse/comics?sort=...`), server-rendered cards in page
     * order. The rating badge is the card's only bare-number span; the count and status sit in
     * the caption under the title.
     */
    fun parseBrowse(html: String, origin: String, page: Int): ComicSearchPage {
        val doc = Jsoup.parse(html, origin)
        val seen = LinkedHashSet<String>()
        val hits = doc.select(".series-card").mapNotNull { card ->
            val link = card.selectFirst("a[href]") ?: return@mapNotNull null
            val path = sitePath(link.absUrl("href"), origin) ?: return@mapNotNull null
            if (!seen.add(path)) return@mapNotNull null
            val title = card.selectFirst("h3")?.text()?.trim().orEmpty()
            if (title.isEmpty()) return@mapNotNull null
            val rating = card.select("span").firstOrNull { span ->
                span.text().trim().matches(Regex("\\d+\\.\\d+"))
            }?.text()?.trim().orEmpty()
            // The caption's direct spans are the chapter count (with nested responsive labels,
            // so only its number is read) and the status.
            val caption = card.select("div.p-3 > div > span").map { it.text().trim() }
                .filter { it.isNotEmpty() }
            val chapters = caption.firstOrNull()
                ?.let { Regex("\\d+").find(it)?.value }
                ?.let { "$it chapters" }
                .orEmpty()
            ComicHit(
                title = title,
                path = path,
                meta = listOf(rating, chapters, caption.getOrNull(1).orEmpty())
                    .filter { it.isNotEmpty() }
                    .joinToString(" · "),
                cover = card.selectFirst("img")?.absUrl("src").orEmpty(),
                remoteId = card.attr("data-series-id"),
            )
        }
        // The pager links each page by its aria label; a full grid also implies a fuller one after.
        val hasNext = doc.select("a[aria-label]").any { it.attr("aria-label") == "Page ${page + 1}" } ||
            hits.size >= BROWSE_PAGE_SIZE
        return ComicSearchPage(hits = hits, hasNext = hasNext, page = page)
    }

    fun parseDetails(html: String, origin: String): ComicDetails {
        val doc = Jsoup.parse(html, origin)
        val title = doc.selectFirst("article h1")?.text()?.trim().orEmpty()
        if (title.isEmpty()) throw ComicException("That page doesn't look like a comic page.")

        val series = jsonLdSeries(doc)
        val description = doc.selectFirst("#description-text")?.text()?.trim().orEmpty()
            .ifEmpty { series?.optString("description").orEmpty().let(::plainText) }
        val cover = doc.selectFirst("meta[property=og:image]")?.attr("content").orEmpty()
            .ifEmpty { series?.optString("image").orEmpty() }
            .ifEmpty { doc.selectFirst("img[src*=/asura-images/covers/]")?.absUrl("src").orEmpty() }
        val author = series?.optJSONObject("author")?.optString("name").orEmpty()
            .ifEmpty { astroValue(doc, "author").orEmpty() }
        val status = astroValue(doc, "status").orEmpty().replaceFirstChar { it.uppercase() }
        val genres = series?.optJSONArray("genre")?.let { array ->
            (0 until array.length()).mapNotNull { i ->
                array.optJSONObject(i)?.optString("name")?.trim()?.takeIf { it.isNotEmpty() }
            }
        }.orEmpty().distinct()

        return ComicDetails(
            title = title,
            author = author,
            status = status,
            description = description,
            genres = genres,
            cover = cover,
            remoteId = astroValue(doc, "seriesId").orEmpty(),
        )
    }

    /** The chapter's numeric id from its reader island props, for the comments API. */
    fun chapterId(html: String, origin: String): String? {
        val doc = Jsoup.parse(html, origin)
        return astroValue(doc, "chapterId")?.takeIf { it.isNotEmpty() && it != "0" }
    }

    /**
     * The whole chapter list is server-rendered, newest first, including 300+ chapter series.
     * Hero buttons above the list ("First Chapter", "Continue reading") link to chapters too,
     * so when a chapter is linked more than once the LAST anchor wins: it sits at the chapter's
     * list position carrying its title/date spans, while an early hero link would otherwise
     * claim the slot and bury chapter 1 at the end of reading order once reversed.
     */
    fun parseChapters(html: String, origin: String): List<ComicChapter> {
        val doc = Jsoup.parse(html, origin)
        val byPath = LinkedHashMap<String, ComicChapter>()
        for (link in doc.select("a[href*=/chapter/]")) {
            // "Continue reading" points at the same chapter with #resume; the list below owns it.
            if (link.attr("href").contains("#")) continue
            val path = sitePath(link.absUrl("href"), origin) ?: continue
            if (!path.contains("/chapter/")) continue
            val spans = link.select("span")
            val title = spans.firstOrNull()?.text()?.trim().orEmpty()
                .ifEmpty { "Chapter ${path.substringAfterLast('/')}" }
            val date = spans.lastOrNull()?.text()?.trim()?.takeIf { it != title }.orEmpty()
            byPath.remove(path)
            byPath[path] = ComicChapter(title = title, path = path, date = date)
        }
        return byPath.values.toList()
    }

    fun parsePages(html: String): List<String> {
        val doc = Jsoup.parse(html, ASURA_ORIGIN)
        val pages = doc.select("img[src]")
            .map { it.absUrl("src") }
            .filter { it.startsWith("https://") && "/asura-images/chapters/" in it }
            .distinct()
        if (pages.isEmpty()) throw ComicException("That chapter has no pages.")
        return pages
    }

    /** Covers and pages live on Asura's own origin or its CDN; data URIs are handled by the shell. */
    fun isImageUrl(url: String): Boolean = runCatching {
        val parsed = URI(url)
        parsed.scheme?.equals("https", ignoreCase = true) == true && when (val host = parsed.host?.lowercase()) {
            in originHosts, cdnHost -> true
            else -> host?.endsWith(".asurascans.com", ignoreCase = true) == true
        }
    }.getOrDefault(false)

    /** Same-site comic paths only; absolute URLs from other hosts are refused. */
    internal fun sitePath(href: String, origin: String): String? {
        val value = href.trim()
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        val givenHost = runCatching { URI(origin).host?.lowercase() }.getOrNull()?.removePrefix("www.")
            ?: return null
        val allowed = setOf(givenHost, "www.$givenHost")
        val path = when {
            uri.host == null && value.startsWith("/") -> value
            else -> {
                val host = uri.host?.lowercase() ?: return null
                if (host !in allowed) return null
                uri.path.orEmpty()
            }
        }
        return path.substringBefore('?').substringBefore('#').trimEnd('/')
            .takeIf { it.startsWith("/comics/") }
    }

    /** The site's ComicSeries JSON-LD block, when the page carries one. */
    private fun jsonLdSeries(doc: Element): JSONObject? = doc.select("""script[type="application/ld+json"]""")
        .asSequence()
        .mapNotNull { block -> runCatching { JSONObject(block.data()) }.getOrNull() }
        .firstOrNull { it.optString("@type") == "ComicSeries" }

    /** Astro serialises island props as [type, value]; read the value of a plain string prop. */
    private fun astroValue(doc: Element, key: String): String? = doc.select("astro-island[props]")
        .asSequence()
        .mapNotNull { island -> runCatching { JSONObject(island.attr("props")) }.getOrNull() }
        .firstNotNullOfOrNull { props -> props.optJSONArray(key)?.optString(1)?.takeIf { it.isNotEmpty() } }

    private fun plainText(html: String): String = Jsoup.parse(html).text().trim()
}
