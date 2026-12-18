package com.mdreader

import com.mdreader.md.Block
import com.mdreader.ui.LoadedChapter
import com.mdreader.ui.NovelLoadedChapter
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
    fun `ordinals run across chapter boundaries`() {
        assertEquals(0, ordinalOf(window, 2 to 0))
        assertEquals(1, ordinalOf(window, 2 to 1))
        assertEquals(2, ordinalOf(window, 3 to 0))
        assertEquals(-1, ordinalOf(window, 9 to 0))
        assertEquals(1, ordinalOf(window, 2 to 99))
    }
}
