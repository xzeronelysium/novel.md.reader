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
    fun `asura chapters skip the continue link and read newest first`() {
        val html = """
            <a data-continue-link href="https://asurascans.com/comics/x-a2cee785/chapter/8#resume">Continue Reading</a>
            <a href="/comics/x-a2cee785/chapter/8"><div><span>Chapter <!-- -->8</span></div><span>23 hours ago</span></a>
            <a href="/comics/x-a2cee785/chapter/7"><div><span>Chapter <!-- -->7</span></div><span>1 day ago</span></a>
            <a href="/comics/x-a2cee785/chapter/8"><span>Chapter 8</span></a>
            <a href="/novels/y/chapter/1"><span>Chapter 1</span></a>
        """.trimIndent()

        val chapters = AsuraParser.parseChapters(html, "https://asurascans.com")

        assertEquals(2, chapters.size)
        assertEquals("Chapter 8", chapters[0].title)
        assertEquals("/comics/x-a2cee785/chapter/8", chapters[0].path)
        assertEquals("23 hours ago", chapters[0].date)
        assertEquals("Chapter 7", chapters[1].title)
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
