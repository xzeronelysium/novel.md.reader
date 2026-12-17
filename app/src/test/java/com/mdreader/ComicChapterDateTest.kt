package com.mdreader

import com.mdreader.data.comics.ComicChapterDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComicChapterDateTest {
    private val now = 1_800_000_000_000L
    private val day = 86_400_000L

    @Test
    fun `iso and written dates are comparable`() {
        val iso = ComicChapterDate.key("2024-01-01", now)!!
        val written = ComicChapterDate.key("Nov 10, 2026", now)!!

        assertTrue(written > iso)
        assertTrue(ComicChapterDate.key("Nov 10, 2026", now)!! >
            ComicChapterDate.key("Nov 2, 2026", now)!!)
    }

    @Test
    fun `relative dates are ordered by age`() {
        val dayAgo = ComicChapterDate.key("1 day ago", now)!!
        val lastWeek = ComicChapterDate.key("last week", now)!!
        val weeksAgo = ComicChapterDate.key("2 weeks ago", now)!!
        val hoursAgo = ComicChapterDate.key("23 hours ago", now)!!

        assertEquals(now - day, dayAgo)
        assertEquals(now - 7 * day, lastWeek)
        assertTrue(hoursAgo > dayAgo)
        assertTrue(dayAgo > lastWeek)
        assertTrue(lastWeek > weeksAgo)
    }

    @Test
    fun `labels that are not dates answer null`() {
        assertNull(ComicChapterDate.key("First Chapter", now))
        assertNull(ComicChapterDate.key("Chapter 8", now))
        assertNull(ComicChapterDate.key("", now))
        assertNull(ComicChapterDate.key("just now", now))
    }
}
