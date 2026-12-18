package com.mdreader

import com.mdreader.data.comics.AsuraParser
import com.mdreader.data.comics.BatCaveParser
import com.mdreader.data.comics.ComicOkHttp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The two comic parsers against excerpts of the real responses, copied from what the sites serve.
 * Pure functions, no network.
 */
class ComicParserTest {

    @Test
    fun `asura search reads the API hits and its pagination`() {
        val json = """
            {"data":[
              {"title":"The Shepherd Wizard","public_url":"/comics/the-shepherd-wizard-a2cee785",
               "cover":"https://cdn.asurascans.com/asura-images/covers/the-shepherd-wizard.a5606e.webp",
               "status":"ongoing","chapter_count":47},
              {"title":"The Former Pastor’s Otherworldly Life","public_url":"/comics/the-former-pastor-s-otherworldly-life-a2cee785",
               "cover":"https://cdn.asurascans.com/asura-images/covers/the-former-pastor.e338a2.webp",
               "status":"ongoing","chapter_count":8},
              {"title":"Elsewhere","public_url":"https://elsewhere.example/comics/nope","cover":"","status":"","chapter_count":0}
            ],"meta":{"has_more":true,"per_page":24,"total":418}}
        """.trimIndent()

        val result = AsuraParser.parseSearch(json, "https://asurascans.com")

        assertEquals(2, result.hits.size)
        assertEquals("The Shepherd Wizard", result.hits[0].title)
        assertEquals("/comics/the-shepherd-wizard-a2cee785", result.hits[0].path)
        assertEquals("https://cdn.asurascans.com/asura-images/covers/the-shepherd-wizard.a5606e.webp",
            result.hits[0].cover)
        assertEquals("Ongoing · 47 chapters", result.hits[0].meta)
        assertTrue(result.hasNext)
        assertEquals(418, result.total)
    }

    @Test
    fun `asura details read JSON-LD, island props and the rendered description`() {
        val html = """
            <article>
              <h1>The Former Pastor’s Otherworldly Life</h1>
              <div id="description-text"><p>Kim Gwang-oh had it all.</p><p>Until a truck.</p></div>
              <astro-island props="{&quot;status&quot;:[0,&quot;ongoing&quot;],&quot;author&quot;:[0,&quot;MammothXM&quot;]}"></astro-island>
            </article>
            <script type="application/ld+json">
              {"@context":"https://schema.org","@type":"ComicSeries",
               "name":"The Former Pastor’s Otherworldly Life",
               "image":"https://cdn.asurascans.com/asura-images/covers/the-former-pastor.e338a2.webp",
               "genre":[{"name":"Action"},{"name":"Fantasy"}],
               "author":{"@type":"Person","name":"MammothXM"}}
            </script>
        """.trimIndent()

        val details = AsuraParser.parseDetails(html, "https://asurascans.com")

        assertEquals("The Former Pastor’s Otherworldly Life", details.title)
        assertEquals("Kim Gwang-oh had it all. Until a truck.", details.description)
        assertEquals("MammothXM", details.author)
        assertEquals("Ongoing", details.status)
        assertEquals(listOf("Action", "Fantasy"), details.genres)
        assertEquals("https://cdn.asurascans.com/asura-images/covers/the-former-pastor.e338a2.webp",
            details.cover)
    }

    @Test
    fun `asura chapters read newest first and hero links do not steal chapter 1`() {
        // The page leads with "First Chapter" hero buttons (no spans) before the list;
        // the list row for chapter 1 must own its slot at the end, not the hero's at the top.
        val html = """
            <a href="/comics/x-a2cee785/chapter/1">First Chapter</a>
            <a href="/comics/x-a2cee785/chapter/1">First Chapter</a>
            <a data-continue-link href="https://asurascans.com/comics/x-a2cee785/chapter/8#resume">Continue Reading</a>
            <a href="/comics/x-a2cee785/chapter/8"><div><span>Chapter <!-- -->8</span></div><span>23 hours ago</span></a>
            <a href="/comics/x-a2cee785/chapter/7"><div><span>Chapter <!-- -->7</span></div><span>1 day ago</span></a>
            <a href="/comics/x-a2cee785/chapter/1"><div><span>Chapter <!-- -->1</span></div><span>Aug 21, 2022</span></a>
            <a href="/novels/y/chapter/1"><span>Chapter 1</span></a>
        """.trimIndent()

        val chapters = AsuraParser.parseChapters(html, "https://asurascans.com")

        assertEquals(3, chapters.size)
        assertEquals("Chapter 8", chapters[0].title)
        assertEquals("/comics/x-a2cee785/chapter/8", chapters[0].path)
        assertEquals("23 hours ago", chapters[0].date)
        assertEquals("Chapter 7", chapters[1].title)
        assertEquals("Chapter 1", chapters[2].title)
        assertEquals("/comics/x-a2cee785/chapter/1", chapters[2].path)
        assertEquals("Aug 21, 2022", chapters[2].date)
    }

    @Test
    fun `asura pages keep only chapter images and their cache query`() {
        val html = """
            <img src="https://cdn.asurascans.com/asura-images/covers/x.a1-400.webp" alt="Cover">
            <img src="https://cdn.asurascans.com/asura-images/chapters/x/1/abc123.webp?v=1797180498" alt="Page 1 - Chapter 1 - X">
            <img src="https://cdn.asurascans.com/asura-images/chapters/x/1/abc123.webp?v=1797180498" alt="Page 1">
            <img src="https://cdn.asurascans.com/asura-images/chapters/x/1/def456.webp?v=1797180498" alt="Page 2 - Chapter 1 - X">
        """.trimIndent()

        assertEquals(
            listOf(
                "https://cdn.asurascans.com/asura-images/chapters/x/1/abc123.webp?v=1797180498",
                "https://cdn.asurascans.com/asura-images/chapters/x/1/def456.webp?v=1797180498",
            ),
            AsuraParser.parsePages(html),
        )
    }

    @Test
    fun `asura keeps only its own comic links`() {
        val origin = "https://asurascans.com"
        assertEquals("/comics/some-title-a2cee785", AsuraParser.sitePath("/comics/some-title-a2cee785", origin))
        assertEquals(
            "/comics/some-title-a2cee785",
            AsuraParser.sitePath("https://www.asurascans.com/comics/some-title-a2cee785?x=1", origin),
        )
        assertNull(AsuraParser.sitePath("https://elsewhere.example/comics/x", origin))
        assertNull(AsuraParser.sitePath("/novels/y", origin))
        assertNull(AsuraParser.sitePath("//elsewhere.example/comics/x", origin))
    }

    @Test
    fun `asura image urls stay on its hosts`() {
        assertTrue(AsuraParser.isImageUrl("https://cdn.asurascans.com/asura-images/covers/x.webp"))
        assertTrue(AsuraParser.isImageUrl("https://asurascans.com/images/logo.webp"))
        assertFalse(AsuraParser.isImageUrl("http://cdn.asurascans.com/x.webp"))
        assertFalse(AsuraParser.isImageUrl("https://elsewhere.example/a/0.webp"))
        assertFalse(AsuraParser.isImageUrl("data:image/png;base64,AAAA"))
    }

    @Test
    fun `batcave chapters come from window data`() {
        val html = """
            <script>
              window.__DATA__ = {"news_id":"4211","chapters":[
                {"id":"98765abc","posi":2,"title":"Chapter 2","date":"2024-02-02"},
                {"id":"98764def","posi":1,"title":"Chapter 1","date":"2024-01-01"}
              ],"xhash":"-x9"};
            </script>
        """.trimIndent()
        val chapters = BatCaveParser.parseChapters(html)
        // Reader order: oldest first.
        assertEquals(listOf("Chapter 1", "Chapter 2"), chapters.map { it.title })
        assertEquals("/reader/4211/98764def-x9", chapters[0].path)
    }

    @Test
    fun `batcave page images read the ajax payload`() {
        val json = """{"success":true,"data":{"images":["https://img.batcave.biz/a/1.jpg","https://img.batcave.biz/a/2.jpg"]}}"""
        assertEquals(
            listOf("https://img.batcave.biz/a/1.jpg", "https://img.batcave.biz/a/2.jpg"),
            BatCaveParser.parsePageImages(json),
        )
    }

    @Test
    fun `batcave reader path splits into news and chapter ids`() {
        assertEquals("4211" to "98764def-x9", BatCaveParser.chapterIds("/reader/4211/98764def-x9"))
        assertEquals(null, BatCaveParser.chapterIds("/comix/some-comic"))
    }

    @Test
    fun `batcave search reads readed cards`() {
        val html = """
            <div id="dle-content">
              <div class="readed">
                <div class="readed__title"><a href="https://batcave.biz/comix/4211-some-comic.html">Some Comic</a></div>
                <div class="readed__img"><img src="https://batcave.biz/uploads/posts/4211.jpg"></div>
              </div>
            </div>
        """.trimIndent()
        val hits = BatCaveParser.parseSearch(html, "https://batcave.biz")
        assertEquals(1, hits.size)
        assertEquals("Some Comic", hits[0].title)
        assertEquals("/comix/4211-some-comic.html", hits[0].path)
    }

    @Test
    fun `asura browse reads grid cards and its pager`() {
        val html = """
            <div id="series-grid">
              <div class="series-card group" data-series-id="1948">
                <a href="/comics/damn-reincarnation-a2cee785">
                  <img src="https://cdn.asurascans.com/asura-images/covers/damn-reincarnation.d3e33a-400.webp" alt="Damn Reincarnation">
                  <div><span>9.6</span></div>
                </a>
                <div class="p-3">
                  <a href="/comics/damn-reincarnation-a2cee785"><h3>Damn Reincarnation</h3></a>
                  <div><span>105<!-- --> <span>Chs.</span><span>Chapters</span></span><span>ongoing</span></div>
                </div>
              </div>
              <div class="series-card">
                <a href="https://elsewhere.example/comics/nope"><img src="https://elsewhere.example/x.webp"></a>
                <div class="p-3"><a href="https://elsewhere.example/comics/nope"><h3>Elsewhere</h3></a></div>
              </div>
            </div>
            <a href="/browse/comics?sort=popular&page=2" aria-label="Page 2">2</a>
        """.trimIndent()

        val page = AsuraParser.parseBrowse(html, "https://asurascans.com", 1)

        assertEquals(1, page.page)
        assertEquals(1, page.hits.size)
        assertEquals("Damn Reincarnation", page.hits[0].title)
        assertEquals("/comics/damn-reincarnation-a2cee785", page.hits[0].path)
        assertEquals(
            "https://cdn.asurascans.com/asura-images/covers/damn-reincarnation.d3e33a-400.webp",
            page.hits[0].cover,
        )
        assertEquals("9.6 · 105 chapters · ongoing", page.hits[0].meta)
        assertTrue(page.hasNext)
        // Without the next-page link (and a short page) the listing ends.
        assertFalse(AsuraParser.parseBrowse(html.substringBefore("<a href=\"/browse"), "https://asurascans.com", 1).hasNext)
    }

    @Test
    fun `batcave browse reads catalog cards, taking the lazy cover`() {
        val html = """
            <div id="dle-content">
              <div class="readed d-flex short">
                <a href="https://batcave.biz/39207-hellboy-in-hell.html" class="readed__img">
                  <img data-src="/uploads/mini/100x150/5d/f576f0.webp" src="data:image/gif;base64,AAAA" alt="Hellboy in Hell">
                </a>
                <div class="readed__desc">
                  <h2 class="readed__title"><a href="https://batcave.biz/39207-hellboy-in-hell.html">Hellboy in Hell (2026-)</a></h2>
                  <div class="readed__meta"><div class="readed__meta-item">Dark Horse</div><div class="readed__meta-item">2026</div></div>
                </div>
              </div>
              <div class="pagination"><a href="https://batcave.biz/comix/page/2/">2</a></div>
            </div>
        """.trimIndent()

        val page = BatCaveParser.parseBrowse(html, "https://batcave.biz", 1)

        assertEquals(1, page.page)
        assertEquals(1, page.hits.size)
        assertEquals("Hellboy in Hell (2026-)", page.hits[0].title)
        assertEquals("/39207-hellboy-in-hell.html", page.hits[0].path)
        assertEquals("https://batcave.biz/uploads/mini/100x150/5d/f576f0.webp", page.hits[0].cover)
        assertEquals("Dark Horse · 2026", page.hits[0].meta)
        assertTrue(page.hasNext)
    }

    @Test
    fun `batcave popular reads the watched poster grid`() {
        val html = """
            <div id="dle-content">
              <a class="poster grid-item has-overlay" href="https://batcave.biz/24958-secret-wars-2015-2016.html">
                <div class="poster__img">
                  <img src="/uploads/posts/poster/38/24958-secret-wars.jpg" alt="Secret Wars (2015-2016)">
                  <div class="poster__label poster__label--rate"><span class="fal fa-star"></span>4.3</div>
                </div>
                <div class="poster__desc">
                  <h3 class="poster__title">Secret Wars (2015-2016)</h3>
                  <ul class="poster__subtitle"><li>Marvel Comics</li><li>2015</li></ul>
                </div>
              </a>
            </div>
        """.trimIndent()

        val page = BatCaveParser.parsePopular(html, "https://batcave.biz", 1)

        assertEquals(1, page.hits.size)
        assertEquals("Secret Wars (2015-2016)", page.hits[0].title)
        assertEquals("/24958-secret-wars-2015-2016.html", page.hits[0].path)
        assertEquals("https://batcave.biz/uploads/posts/poster/38/24958-secret-wars.jpg", page.hits[0].cover)
        assertEquals("4.3 · Marvel Comics · 2015", page.hits[0].meta)
        assertFalse(page.hasNext)
    }

    @Test
    fun `inline data covers decode to their bytes`() {
        val png = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        val uri = "data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(png)

        val decoded = ComicOkHttp.dataUriBytes(uri)

        assertTrue(decoded.contentEquals(png))
    }

    @Test
    fun `a bad image url answers null, never a crash`() {
        assertNull(ComicOkHttp.dataUriBytes("data:text/html;base64,SGk="))
        assertNull(ComicOkHttp.dataUriBytes("data:image/png,not-base64-at-all"))
        assertNull(ComicOkHttp.dataUriBytes("javascript:alert(1)"))
        assertNull(ComicOkHttp.dataUriBytes("http://not-even-https.example/cover.jpg"))
    }
}
