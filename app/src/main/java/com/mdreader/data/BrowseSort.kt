package com.mdreader.data

/** Which of a source's own listings the Browse tab shows: newest releases, or the most popular. */
enum class BrowseSort(val label: String) {
    Latest("LATEST"),
    Popular("POPULAR"),
}
