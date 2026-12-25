package com.mdreader

import com.mdreader.md.Block
import com.mdreader.data.Chapter
import com.mdreader.data.Progress
import com.mdreader.ui.LoadedChapter
import com.mdreader.ui.NovelLoadedChapter
import com.mdreader.ui.rollingChunked
import com.mdreader.ui.savedPlacesOf
import com.mdreader.ui.NOVEL_STRIP_LOOKAHEAD
import com.mdreader.ui.novelNearStripEnd
import com.mdreader.ui.novelProgressAt
import com.mdreader.ui.novelStripCount
import com.mdreader.ui.novelStripEntryAt
import com.mdreader.ui.novelStripPositionOf
import com.mdreader.ui.ordinalOf
import com.mdreader.ui.progressAt
import com.mdreader.ui.stripCount
import com.mdreader.ui.stripEntryAt
import com.mdreader.ui.stripPositionOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The continuous strip's index math: headers + pages across a loaded chapter window. */
class ComicStripMathTest {

    // Strip layout: h2, a, b, h3, c  (chapters 2 and 3 loaded, 2 and 1 pages).
    private val window = listOf(
        LoadedChapter(2, listOf("a", "b")),
        LoadedChapter(3, listOf("c")),
    )

    @Test
    fun `positions count one header per chapter`() {
        assertEquals(5, stripCount(window))
        assertEquals(0, stripPositionOf(window, 2, -1))
        assertEquals(1, stripPositionOf(window, 2, 0))
        assertEquals(2, stripPositionOf(window, 2, 1))
        assertEquals(3, stripPositionOf(window, 3, -1))
        assertEquals(4, stripPositionOf(window, 3, 0))
        assertEquals(-1, stripPositionOf(window, 4, 0))
        assertEquals(-1, stripPositionOf(window, 1, 0))
    }

    @Test
    fun `entries name their chapter and page, headers at minus one`() {
        assertEquals(2 to -1, stripEntryAt(window, 0))
        assertEquals(2 to 0, stripEntryAt(window, 1))
        assertEquals(2 to 1, stripEntryAt(window, 2))
        assertEquals(3 to -1, stripEntryAt(window, 3))
        assertEquals(3 to 0, stripEntryAt(window, 4))
        assertNull(stripEntryAt(window, 5))
        assertNull(stripEntryAt(emptyList(), 0))
    }

    @Test
    fun `a header at the top reads as its chapter's first page`() {
        assertEquals(2 to 0, progressAt(window, 0))
        assertEquals(2 to 1, progressAt(window, 2))
        assertEquals(3 to 0, progressAt(window, 3))
        // Past the end (the sign-off block) the position stays on the last page.
        assertEquals(3 to 0, progressAt(window, 99))
        assertEquals(0 to 0, progressAt(emptyList(), 0))
    }

    @Test
    fun `novel strip counts headings like the comic strip`() {
        fun blocks(n: Int) = List(n) { Block.Paragraph(emptyList()) }
        // Strip layout: heading, b0, b1, heading, b0.
        val window = listOf(
            NovelLoadedChapter(2, blocks(2)),
            NovelLoadedChapter(3, blocks(1)),
        )

        assertEquals(5, novelStripCount(window))
        assertEquals(0, novelStripPositionOf(window, 2, -1))
        assertEquals(2, novelStripPositionOf(window, 2, 1))
        assertEquals(3, novelStripPositionOf(window, 3, -1))
        assertEquals(4, novelStripPositionOf(window, 3, 0))
        assertEquals(-1, novelStripPositionOf(window, 9, 0))
        assertEquals(2 to -1, novelStripEntryAt(window, 0))
        assertEquals(3 to 0, novelStripEntryAt(window, 4))
        assertEquals(2 to 0, novelProgressAt(window, 0))
        assertEquals(3 to 0, novelProgressAt(window, 99))
        assertEquals(0 to 0, novelProgressAt(emptyList(), 0))
    }

    @Test
    fun `near strip end watches the last visible item, not the first`() {
        fun blocks(n: Int) = List(n) { Block.Paragraph(emptyList()) }
        // Strip: 31 + 31 entries = 62 items, indices 0..61.
        val window = listOf(
            NovelLoadedChapter(2, blocks(30)),
            NovelLoadedChapter(3, blocks(30)),
        )
        val edge = 62 - 1 - NOVEL_STRIP_LOOKAHEAD
        assertEquals(false, novelNearStripEnd(window, edge - 1))
        assertEquals(true, novelNearStripEnd(window, edge))
        // At the very bottom a screenful is visible: the first item is far from the end,
        // the last is the end itself, and that is what must trigger the next chapter.
        assertEquals(true, novelNearStripEnd(window, 61))
        // Past the strip (the loading row) still counts; an empty window never does.
        assertEquals(true, novelNearStripEnd(window, 62))
        assertEquals(false, novelNearStripEnd(emptyList(), 0))
    }

    @Test
    fun `saved places split main and other tab places`() {
        val chapters = listOf(Chapter("a", "ua"), Chapter("b", "ub"), Chapter("c", "uc"))
        // Nothing saved: neither tab has a place.
        assertEquals(null to null, savedPlacesOf(null, chapters))

        // Main fields are the tab being read; rewrite fields the other's place.
        val fromOriginal = Progress(
            chapterIndex = 1, scrollIndex = 5, scrollOffset = 40, chapterKey = "ub",
            rewritten = false, rewriteIndex = 2, rewriteOffset = 9, rewriteChapterIndex = 2,
        )
        val (original, rewrite) = savedPlacesOf(fromOriginal, chapters)
        assertEquals(fromOriginal, original)
        assertEquals(Progress(2, 2, 9, "uc"), rewrite)

        // Read in the rewrite: the original place rides in the rewrite fields, and an old save
        // without a rewrite chapter (-1) means the main chapter.
        val fromRewrite = fromOriginal.copy(rewritten = true, rewriteChapterIndex = -1)
        val (original2, rewrite2) = savedPlacesOf(fromRewrite, chapters)
        assertEquals(Progress(1, 2, 9, "ub"), original2)
        assertEquals(fromRewrite, rewrite2)

        // Nothing written into the other tab: it has no place to restore.
        val untouched = Progress(chapterIndex = 0, scrollIndex = 3)
        assertEquals(untouched to null, savedPlacesOf(untouched, chapters))
    }

    @Test
    fun `rolling chunks widen from the start size to the steady size`() {
        val items = (0..11).toList()
        // Mihon's 3-to-5: a small first chunk, then the steady size.
        assertEquals(
            listOf(listOf(0, 1, 2), listOf(3, 4, 5, 6), listOf(7, 8, 9, 10, 11)),
            rollingChunked(items, chunkStartSize = 3, chunkEndSize = 5),
        )
        // A start size of 1 widens by one each chunk: the first page goes alone.
        assertEquals(
            listOf(listOf(0), listOf(1, 2)),
            rollingChunked(listOf(0, 1, 2), chunkStartSize = 1, chunkEndSize = 5),
        )
        // Short lists are one chunk; empty stays empty.
        assertEquals(listOf(listOf(1, 2)), rollingChunked(listOf(1, 2), 3, 5))
        assertEquals(emptyList<List<Int>>(), rollingChunked(emptyList<Int>(), 3, 5))
    }

    @Test
    fun `ordinals run across chapter boundaries`() {
        assertEquals(0, ordinalOf(window, 2 to 0))
        assertEquals(1, ordinalOf(window, 2 to 1))
        assertEquals(2, ordinalOf(window, 3 to 0))
        assertEquals(-1, ordinalOf(window, 9 to 0))
        assertEquals(1, ordinalOf(window, 2 to 99))
    }
}
