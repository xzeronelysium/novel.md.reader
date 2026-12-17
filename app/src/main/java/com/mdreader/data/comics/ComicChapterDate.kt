package com.mdreader.data.comics

import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.max

/**
 * Turns the release strings comic sites print on a chapter row into something sortable.
 * Asura mixes ISO dates ("2024-01-01"), written dates ("Nov 10, 2026") and relative ones
 * ("2 weeks ago", "last week", "First Chapter"); BatCave uses ISO. Anything unreadable
 * answers null so callers can fall back to the site's own reading order.
 */
internal object ComicChapterDate {
    private const val DAY = 24L * 60 * 60 * 1000

    private val written = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)
    private val relative = Regex(
        "(\\d+)\\s*(second|minute|hour|day|week|month|year)s?\\s*ago",
        RegexOption.IGNORE_CASE,
    )

    /** Approximate epoch millis; larger means released later. */
    fun key(value: String, now: Long = System.currentTimeMillis()): Long? {
        val text = value.trim()
        if (text.isEmpty()) return null

        runCatching { LocalDate.parse(text, DateTimeFormatter.ISO_LOCAL_DATE).epochMillis() }
            .getOrNull()?.let { return it }
        runCatching { LocalDate.parse(text, written).epochMillis() }
            .getOrNull()?.let { return it }

        return when (text.lowercase(Locale.US)) {
            "yesterday" -> now - DAY
            "last week" -> now - 7 * DAY
            "last month" -> now - 30 * DAY
            else -> {
                val match = relative.find(text) ?: return null
                val amount = match.groupValues[1].toLongOrNull() ?: return null
                val unit = when (match.groupValues[2].lowercase(Locale.US)) {
                    "second" -> 1000L
                    "minute" -> 60 * 1000L
                    "hour" -> 60 * 60 * 1000L
                    "day" -> DAY
                    "week" -> 7 * DAY
                    "month" -> 30 * DAY
                    "year" -> 365 * DAY
                    else -> return null
                }
                runCatching { max(Long.MIN_VALUE / 4, now - amount * unit) }.getOrNull()
            }
        }
    }

    private fun LocalDate.epochMillis(): Long? = runCatching {
        atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }.getOrNull()
}
