package com.mdreader.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.mdreader.data.BrowseSort
import com.mdreader.data.comics.ComicChallengeException
import com.mdreader.data.comics.ComicException
import com.mdreader.data.comics.ComicMemo
import com.mdreader.data.comics.ComicSource
import com.mdreader.data.comics.ComicSources
import com.mdreader.data.online.FreeWebNovelClient
import com.mdreader.data.online.NovelHit
import com.mdreader.data.online.OnlineException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** The two things the home root switches between: the shelf, and the sources' own listings. */
enum class HomeTab(val label: String) {
    Library("LIBRARY"),
    Browse("BROWSE"),
}

/** How long a browse page answers from memory before the site is asked again. */
private const val BROWSE_TTL_MS = 5 * 60 * 1000L

/** Items from the grid's end at which the next page starts loading: three rows of head start,
 *  so a slow source (a challenge page, a rate gate) loads while the reader is still reading. */
private const val PREFETCH_ITEMS = 9

/**
 * One listing's place, kept for the screen's lifetime: every page loaded so far and where
 * the reader was standing in it. Returning from a detail page lands back exactly there —
 * same source, same scroll, no refetch (the client memos cover the network if it expires).
 */
class BrowseCache {
    var hits: List<DockHit> = emptyList()
    var page: Int = 0
    var hasNext: Boolean = false
    var firstIndex: Int = 0
    var firstOffset: Int = 0
}

/**
 * The Library | Browse switch beside either title: plain words, the chosen one inked with a
 * short vermilion tick under it. No boxes.
 */
@Composable
fun HomeTabSegments(tab: HomeTab, onTab: (HomeTab) -> Unit) {
    Row {
        HomeTab.entries.forEach { option ->
            QuietTab(
                label = option.label,
                selected = option == tab,
                description = "${option.label.lowercase().replaceFirstChar { it.uppercase() }} tab",
                onClick = { onTab(option) },
            )
        }
    }
}

/** One quiet word-tab: inked when chosen, dimmed when not, a vermilion tick marks the choice. */
@Composable
private fun QuietTab(label: String, selected: Boolean, description: String, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 9.dp)
            .semantics {
                contentDescription = description
                role = Role.RadioButton
                this.selected = selected
            },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) scheme.onSurface else scheme.onSurfaceVariant.copy(alpha = 0.72f),
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
        )
        Spacer(Modifier.height(3.dp))
        Box(
            modifier = Modifier
                .width(18.dp)
                .height(2.dp)
                .background(if (selected) scheme.primary else Color.Transparent),
        )
    }
}

/**
 * The sources' own shelves: pick a site and a listing (latest releases, or most popular) and the
 * grid fills page by page. A tap opens the same detail page a search hit does; the search dock
 * stays pinned at the bottom, exactly as on the Library tab.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowseScreen(
    tab: HomeTab,
    onTab: (HomeTab) -> Unit,
    source: DockSource,
    onSource: (DockSource) -> Unit,
    sort: BrowseSort,
    onSort: (BrowseSort) -> Unit,
    caches: MutableMap<String, BrowseCache>,
    onOpenHit: (NovelHit) -> Unit,
    onOpenComic: (ComicSource, com.mdreader.data.comics.ComicHit) -> Unit,
    onImportFolder: () -> Unit,
    snackbarHostState: SnackbarHostState,
) {
    var searchActive by rememberSaveable { mutableStateOf(false) }
    androidx.activity.compose.BackHandler { onTab(HomeTab.Library) }
    val scheme = MaterialTheme.colorScheme
    // The grid ends exactly where the idle dock begins, so the last row is never covered.
    val dockClearance = AddNovelDockIdleHeight + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(scheme.background),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
        ) {
            BrowseHeader(tab = tab, onTab = onTab)

            Spacer(Modifier.height(12.dp))

            // One quiet row does all the choosing: the site on the left, the listing on the right.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ScreenPad),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DockSource.entries.forEach { option ->
                    QuietTab(
                        label = sourceLabel(option),
                        selected = option == source,
                        description = "Browse ${sourceName(option)}",
                        onClick = { onSource(option) },
                    )
                }
                Spacer(Modifier.weight(1f))
                BrowseSort.entries.forEach { option ->
                    QuietTab(
                        label = option.label,
                        selected = option == sort,
                        description = if (option == BrowseSort.Latest) "Show latest releases" else "Show most popular",
                        onClick = { onSort(option) },
                    )
                }
            }
            Hairline(modifier = Modifier.padding(horizontal = ScreenPad))

            // A fresh grid per source+sort: its pages and scroll start over, the site's don't.
            key(source, sort) {
                BrowseGrid(
                    source = source,
                    sort = sort,
                    cache = caches.getOrPut("$source|$sort") { BrowseCache() },
                    onOpenHit = onOpenHit,
                    onOpenComic = onOpenComic,
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentPadding = PaddingValues(
                        start = ScreenPad,
                        end = ScreenPad,
                        top = 16.dp,
                        bottom = dockClearance,
                    ),
                )
            }
        }

        if (searchActive) {
            val focusManager = LocalFocusManager.current
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(scheme.scrim.copy(alpha = 0.42f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { focusManager.clearFocus() },
            )
        }
        AddNovelDock(
            active = searchActive,
            onActiveChange = { searchActive = it },
            onOpenHit = onOpenHit,
            onOpenComic = onOpenComic,
            onImportFolder = onImportFolder,
            modifier = Modifier.align(Alignment.BottomCenter),
        )

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(start = 16.dp, end = 16.dp, bottom = 120.dp),
        ) { data ->
            Snackbar(
                snackbarData = data,
                shape = RectangleShape,
                containerColor = scheme.onSurface,
                contentColor = scheme.surface,
                actionContentColor = scheme.primary,
                dismissActionContentColor = scheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun BrowseHeader(tab: HomeTab, onTab: (HomeTab) -> Unit) {
    Column(modifier = Modifier.padding(horizontal = ScreenPad)) {
        Spacer(Modifier.height(16.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            SealDot()
            Spacer(Modifier.width(9.dp))
            Text(
                text = AppBrand,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.SemiBold,
            )
        }

        Spacer(Modifier.height(32.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "Browse",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.weight(1f))
            HomeTabSegments(tab = tab, onTab = onTab)
        }
    }
}

/** Short tab words for the three sites; [sourceName] is the full name behind them. */
private fun sourceLabel(source: DockSource): String = when (source) {
    DockSource.Novel -> "NOVELS"
    DockSource.Asura -> "ASURA"
    DockSource.Bat -> "BATCAVE"
}

private fun sourceName(source: DockSource): String = when (source) {
    DockSource.Novel -> "Free Web Novel"
    DockSource.Asura -> "Asura Scans"
    DockSource.Bat -> "BatCave"
}

/** One source+sort listing: pages append as the grid's end nears; a pull reloads from page one. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BrowseGrid(
    source: DockSource,
    sort: BrowseSort,
    cache: BrowseCache,
    onOpenHit: (NovelHit) -> Unit,
    onOpenComic: (ComicSource, com.mdreader.data.comics.ComicHit) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues,
) {
    val scheme = MaterialTheme.colorScheme
    var hits by remember { mutableStateOf(cache.hits) }
    var page by remember { mutableIntStateOf(cache.page) }
    var hasNext by remember { mutableStateOf(cache.hasNext) }
    var loading by remember { mutableStateOf(cache.page == 0) }
    var loadingMore by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var appendFailed by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var tick by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()

    suspend fun load(next: Int, append: Boolean) {
        if (append) {
            if (loadingMore) return
            loadingMore = true
        }
        try {
            val (fresh, more) = fetchBrowse(source, sort, next)
            val known = hits.map { it.path }.toSet()
            val unseen = fresh.filter { it.path !in known }
            hits = hits + unseen
            page = next
            // A page that adds nothing is the end, whatever the site's pager claims.
            hasNext = more && unseen.isNotEmpty()
            cache.hits = hits
            cache.page = page
            cache.hasNext = hasNext
            appendFailed = false
            error = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (hits.isEmpty()) error = browseError(e) else appendFailed = true
        } finally {
            if (append) loadingMore = false
        }
    }

    LaunchedEffect(source, sort, tick) {
        // A listing restored from its cache is already loaded (pages and scroll place alike);
        // only a pull-to-refresh (tick > 0) goes back to the site.
        if (cache.page >= 1 && tick == 0) {
            loading = false
            return@LaunchedEffect
        }
        cache.hits = emptyList()
        cache.page = 0
        cache.hasNext = false
        cache.firstIndex = 0
        cache.firstOffset = 0
        hits = emptyList()
        page = 0
        hasNext = false
        error = null
        appendFailed = false
        loading = true
        load(1, append = false)
        loading = false
        refreshing = false
    }

    val gridState = rememberLazyGridState(
        initialFirstVisibleItemIndex = cache.firstIndex,
        initialFirstVisibleItemScrollOffset = cache.firstOffset,
    )
    DisposableEffect(gridState) {
        onDispose {
            cache.firstIndex = gridState.firstVisibleItemIndex
            cache.firstOffset = gridState.firstVisibleItemScrollOffset
        }
    }
    val nearEnd by remember {
        derivedStateOf {
            val last = gridState.layoutInfo.visibleItemsInfo.lastOrNull()
            last != null && last.index >= gridState.layoutInfo.totalItemsCount - PREFETCH_ITEMS
        }
    }
    // The append runs in the screen's own scope, never in this effect: the effect restarts on
    // every scroll wiggle, and a slow source's fetch must not die (and strand its spinner)
    // just because the reader moved a finger while it was loading.
    LaunchedEffect(nearEnd, hits.size, appendFailed) {
        if (nearEnd && hasNext && !loading && !loadingMore && !appendFailed && hits.isNotEmpty()) {
            scope.launch { load(page + 1, append = true) }
        }
    }

    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = {
            if (!loading) {
                refreshing = true
                tick++
            }
        },
        modifier = modifier,
    ) {
        when {
            loading && hits.isEmpty() -> Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    color = scheme.primary,
                    strokeWidth = 1.5.dp,
                )
            }

            error != null -> Column(modifier = Modifier.padding(horizontal = ScreenPad, vertical = 32.dp)) {
                Text(
                    text = error!!,
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                Micro(
                    text = "Tap to retry",
                    accent = true,
                    modifier = Modifier
                        .clickable { tick++ }
                        .padding(vertical = 4.dp)
                        .semantics {
                            contentDescription = "Retry loading"
                            role = Role.Button
                        },
                )
            }

            hits.isEmpty() -> Text(
                text = "Nothing here yet.",
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = ScreenPad, vertical = 32.dp),
            )

            else -> LazyVerticalGrid(
                state = gridState,
                columns = GridCells.Fixed(3),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
                contentPadding = contentPadding,
                modifier = Modifier.fillMaxSize(),
            ) {
                items(hits, key = { "${source.name}:${it.path}" }) { entry ->
                    BrowseCell(entry = entry) {
                        when (entry) {
                            is DockHit.Novel -> onOpenHit(entry.hit)
                            is DockHit.Comic -> onOpenComic(entry.source, entry.hit)
                        }
                    }
                }
                if (loadingMore || appendFailed) {
                    item(span = { GridItemSpan(3) }) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (loadingMore) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    color = scheme.primary,
                                    strokeWidth = 1.5.dp,
                                )
                            } else {
                                Micro(
                                    text = "Couldn't load more · Retry",
                                    accent = true,
                                    modifier = Modifier
                                        .clickable { appendFailed = false }
                                        .padding(8.dp)
                                        .semantics {
                                            contentDescription = "Retry loading more"
                                            role = Role.Button
                                        },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * One listing entry: the cover bare, then a single-line title and a single-line meta, so every
 * row in the grid is the same height and the eye only has to scan covers.
 */
@Composable
private fun BrowseCell(entry: DockHit, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val coverUrl = when (entry) {
        is DockHit.Novel -> entry.hit.cover
        is DockHit.Comic -> entry.hit.cover
    }
    val cover = rememberCover(coverUrl.ifEmpty { null })

    Column(modifier = Modifier.clickable(onClick = onClick)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(0.75f)
                .background(scheme.surfaceContainer),
        ) {
            if (cover != null) {
                Image(
                    bitmap = cover,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        Spacer(Modifier.height(7.dp))
        Text(
            text = entry.title,
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurface,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(3.dp))
        when (entry) {
            is DockHit.Novel -> {
                // The score keeps its accent; the rest of the line is just the type — the full
                // genre string belongs to the detail page, and this line must fit on one.
                val type = entry.hit.meta.substringBefore(" · ").removeSuffix(" Novel")
                val annotated = buildAnnotatedString {
                    if (entry.hit.rating.isNotEmpty()) {
                        withStyle(SpanStyle(color = scheme.primary)) { append(entry.hit.rating) }
                        if (type.isNotEmpty()) append(" · ")
                    }
                    append(type.uppercase(java.util.Locale.ROOT))
                }
                Text(
                    text = annotated,
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            is DockHit.Comic -> {
                // Keep the line to what fits: rating · count · status-word. The fuller string
                // (publisher, year) waits on the detail page.
                val segments = entry.hit.meta.split(" · ")
                val status = segments.getOrNull(2)?.takeIf {
                    it.equals("ongoing", true) || it.equals("hiatus", true) || it.equals("completed", true)
                }
                // After a rating, one word of the next segment is enough ("217", "Marvel").
                val rated = segments.firstOrNull()?.matches(Regex("\\d+(\\.\\d+)?")) == true
                val second = segments.getOrNull(1)?.removeSuffix(" chapters")
                    ?.let { if (rated) it.substringBefore(" ") else it }
                val short = listOfNotNull(segments.firstOrNull(), second, status)
                    .filter { it.isNotEmpty() }.joinToString(" · ")
                Micro(text = short, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** One browse page as dock hits, memoised a few minutes so flipping tabs stays instant. */
private suspend fun fetchBrowse(source: DockSource, sort: BrowseSort, page: Int): Pair<List<DockHit>, Boolean> =
    when (source) {
        DockSource.Novel -> FreeWebNovelClient.browse(sort, page).let { listing ->
            listing.hits.map { DockHit.Novel(it) } to listing.hasNext
        }

        else -> {
            val comic = ComicSources.byId(source.comicId)!!
            ComicMemo.remember("browse|${comic.id}|$sort|$page", BROWSE_TTL_MS) {
                comic.browse(sort, page)
            }.let { listing -> listing.hits.map { DockHit.Comic(comic, it) } to listing.hasNext }
        }
    }

private fun browseError(e: Exception): String =
    (e as? OnlineException)?.message
        ?: (e as? ComicException)?.message
        ?: (e as? ComicChallengeException)?.message
        ?: "Couldn't load that list."
