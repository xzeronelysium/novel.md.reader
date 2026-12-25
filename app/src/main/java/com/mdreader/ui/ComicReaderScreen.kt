package com.mdreader.ui

import android.content.pm.ActivityInfo
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.mdreader.data.AccountStore
import com.mdreader.data.Chapter
import com.mdreader.data.Progress
import com.mdreader.data.comments.CommentKind
import com.mdreader.data.comments.CommentTarget
import com.mdreader.data.comments.CommentsRepository
import com.mdreader.data.Project
import com.mdreader.data.comics.ComicCache
import com.mdreader.data.comics.ComicStorage
import com.mdreader.data.comics.ComicException
import com.mdreader.data.comics.ComicSource
import com.mdreader.data.remapTo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The comic reader in the Kuro skin: one continuous vertical strip of page images on pure
 * black, edge to edge and fully immersive — the system bars hide, and the reader's own bars
 * (back, zoom, rotate, index, chapter steps) appear only on a tap, then dissolve again.
 * Scrolling never stops at a chapter end: the next chapter appends ahead of you and the
 * previous one prepends behind you, so the whole comic is one unbroken strip. Position is
 * the chapter plus the page at the top of the screen, wherever that falls in the strip.
 * The zoom view remains a per-chapter pager for reading panels up close.
 */
@OptIn(FlowPreview::class, ExperimentalMaterial3Api::class)
@Composable
fun ComicReaderScreen(
    project: Project,
    source: ComicSource,
    initialProgress: Progress?,
    initialZoom: Boolean = false,
    onModeChange: (Boolean) -> Unit = {},
    onBack: () -> Unit,
    onProgress: (Progress) -> Unit,
    onOpenAccount: () -> Unit = {},
) {
    val context = LocalContext.current.applicationContext
    val chapters = project.chapters
    val start = remember(project.id) { initialProgress?.remapTo(chapters) }
    val startChapter = (start?.chapterIndex ?: 0).coerceIn(0, chapters.lastIndex.coerceAtLeast(0))
    // The strip's loaded window: consecutive chapters whose pages are in the column, in order.
    // It grows forward as the reader nears its end and backward as they scroll to its start.
    var window by remember(project.id) { mutableStateOf<List<LoadedChapter>>(emptyList()) }
    var loading by remember(project.id) { mutableStateOf(true) }
    var loadingNext by remember(project.id) { mutableStateOf(false) }
    var loadingPrev by remember(project.id) { mutableStateOf(false) }
    var appendFailed by remember(project.id) { mutableStateOf(false) }
    var prependFailed by remember(project.id) { mutableStateOf(false) }
    var error by remember(project.id) { mutableStateOf<String?>(null) }
    // The chapter a fresh load (open, retry, index jump) starts from, and its page.
    var openTarget by remember(project.id) {
        mutableStateOf(startChapter to (start?.scrollIndex ?: 0))
    }
    var loadRequest by remember(project.id) { mutableIntStateOf(0) }
    // Where that fresh load should scroll to once its chapter arrives (null = zoom took it).
    var pendingRestore by remember(project.id) { mutableStateOf<Pair<Int, Int>?>(null) }
    var indexOpen by remember(project.id) { mutableStateOf(false) }
    var zoomChapter by remember { mutableStateOf<Int?>(null) }
    var zoomPage by remember { mutableStateOf<Int?>(null) }
    // The view this comic was last read in: the strip, or the zoom pager.
    var zoomMode by rememberSaveable(project.id) { mutableStateOf(initialZoom) }
    // A remembered zoom view opens straight into zoom once, not every time the strip reloads.
    var openedOnce by remember(project.id) { mutableStateOf(false) }
    // The floating bars: hidden in the immersive default, shown by a tap on a page.
    var chromeVisible by remember(project.id) { mutableStateOf(false) }
    // The comments drawer over the strip: target captured when the edge tab is tapped.
    var drawerOpen by remember(project.id) { mutableStateOf(false) }
    var drawerTarget by remember(project.id) { mutableStateOf<CommentTarget?>(null) }
    val commentsRepo = remember(context) { CommentsRepository(context) }

    fun chapterCommentTarget(ci: Int): CommentTarget {
        val chapter = chapters.getOrNull(ci)
        return if (source.id == AccountStore.SOURCE_ASURA) {
            CommentTarget(
                sourceId = AccountStore.SOURCE_ASURA,
                kind = CommentKind.CHAPTER,
                seriesPath = project.onlinePath.orEmpty(),
                chapterPath = chapter?.uri.orEmpty(),
                label = chapter?.name.orEmpty(),
            )
        } else {
            CommentTarget(
                sourceId = source.id,
                kind = CommentKind.SERIES,
                seriesPath = project.onlinePath.orEmpty(),
                label = project.name,
            )
        }
    }
    // The preload planner's handles (Mihon's HttpPageLoader, adapted to the strip): chunk
    // chains and per-page download jobs keyed by URL, so a prepend shifting ordinals never
    // retargets a running download at the wrong page.
    val loaderScope = remember(project.id) {
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    }
    val downloadJobs = remember(project.id) { java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>() }
    var chunkJob by remember(project.id) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    DisposableEffect(project.id) {
        onDispose {
            loaderScope.cancel()
            downloadJobs.clear()
        }
    }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    /** Starts the strip again at [chapter]'s [page]: a fresh window, nothing before or after. */
    fun openChapter(chapter: Int, page: Int) {
        openTarget = chapter.coerceIn(0, chapters.lastIndex.coerceAtLeast(0)) to page.coerceAtLeast(0)
        loadRequest++
    }

    LaunchedEffect(project.id, loadRequest) {
        val (ci, pi) = openTarget
        val chapter = chapters.getOrNull(ci)
        if (chapter == null) {
            loading = false
            return@LaunchedEffect
        }
        loading = true
        error = null
        try {
            val urls = withContext(Dispatchers.IO) { ComicCache.pages(context, source, chapter.uri) }
            window = listOf(LoadedChapter(ci, urls))
            appendFailed = false
            prependFailed = false
            val page = pi.coerceIn(0, urls.lastIndex.coerceAtLeast(0))
            if (zoomMode && !openedOnce) {
                // A comic last read in the zoom view reopens in it, at the saved page.
                openedOnce = true
                zoomChapter = ci
                zoomPage = page
            } else {
                pendingRestore = ci to page
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = (e as? ComicException)?.message ?: "Couldn't load this chapter."
        } finally {
            loading = false
        }
    }

    // Put the saved page back once its chapter has arrived; otherwise start at the first page.
    LaunchedEffect(window) {
        val target = pendingRestore ?: return@LaunchedEffect
        pendingRestore = null
        stripPositionOf(window, target.first, target.second)
            .takeIf { it >= 0 }
            ?.let { listState.scrollToItem(it) }
    }

    // A page is "read" when it reaches the top; a chapter header at the top reads as that
    // chapter's first page. The entry maps through the whole loaded window.
    val progressEntry by remember(listState) {
        derivedStateOf { progressAt(window, listState.firstVisibleItemIndex) }
    }
    val currentChapter = progressEntry.first

    LaunchedEffect(project.id) {
        snapshotFlow { progressEntry }
            .debounce(500)
            .collect { (ci, pi) ->
                if (!loading && error == null && window.isNotEmpty()) {
                    onProgress(
                        Progress(
                            chapterIndex = ci,
                            scrollIndex = pi,
                            chapterKey = chapters.getOrNull(ci)?.uri,
                        ),
                    )
                }
            }
    }

    // The bars dissolve on their own: a few idle seconds (scrolling and zoom-swipes reset the
    // clock), or the index sheet covering them. A tap brings them straight back.
    LaunchedEffect(chromeVisible, progressEntry, zoomPage, indexOpen, drawerOpen) {
        if (chromeVisible && !indexOpen && !drawerOpen) {
            delay(3_000)
            chromeVisible = false
        }
    }

    // Start loading [url] unless a load is already in flight for it. Claiming the slot and
    // starting the job is atomic (Mihon's launchLoadOnce): two chunk chains never launch the
    // same page twice, and a page another chain is loading still counts towards this chunk, so
    // the chunk size keeps bounding how many downloads run at once. A failure is silent here —
    // the page's own effect surfaces the error and its tap retries with a forced refetch.
    fun launchLoadOnce(url: String): kotlinx.coroutines.Job? {
        downloadJobs[url]?.takeIf { it.isActive }?.let { return it }
        val job = loaderScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                ComicCache.bitmap(context, source, url, 1440)
            } catch (e: CancellationException) {
                // Retargeted away mid-download: not an error, the page re-queues next pass.
                throw e
            } catch (e: Exception) {
                // Silent here; ComicPage shows the error and owns the retry.
            }
        }
        val running = downloadJobs.putIfAbsent(url, job)
        if (running != null) {
            job.cancel()
            return running
        }
        job.invokeOnCompletion { downloadJobs.remove(url, job) }
        job.start()
        return job
    }

    /**
     * Mihon's rolling-chunk preload, over the whole loaded window: the current page first, its
     * neighbours next, then the rest forward (rolling chunk sizes 3→5, so a chapter opens with
     * its first pages in flight and the remainder streams after them in bounded succession —
     * never the whole chapter at once), then backwards. Retargeting cancels the previous chain
     * and every download beyond the first two chunks; everything else keeps its flight.
     */
    fun loadByRollingChunked(flat: List<String>, index: Int) {
        val order = buildList {
            flat.getOrNull(index)?.let(::add)
            flat.getOrNull(index - 1)?.let(::add)
            flat.getOrNull(index + 1)?.let(::add)
            if (index < flat.lastIndex - 1) addAll(flat.subList(index + 2, flat.size))
            if (index > 1) addAll(flat.subList(0, index - 1).reversed())
        }
        val chunks = rollingChunked(order, chunkStartSize = 3, chunkEndSize = 5)
        val keepLoading = chunks.take(2).flatten().toSet()
        downloadJobs.keys.filter { it !in keepLoading }
            .forEach { downloadJobs.remove(it)?.cancel() }
        chunkJob?.cancel()
        chunkJob = loaderScope.launch {
            for (chunk in chunks) {
                chunk.mapNotNull { launchLoadOnce(it) }.joinAll()
            }
        }
    }

    LaunchedEffect(window, progressEntry) {
        if (window.isEmpty()) return@LaunchedEffect
        val flat = window.flatMap { it.urls }
        val ordinal = ordinalOf(window, progressEntry)
        if (ordinal < 0 || flat.isEmpty()) return@LaunchedEffect
        loadByRollingChunked(flat, ordinal)
    }

    /** Appends the next chapter to the strip, so scrolling flows straight into it. */
    suspend fun loadNextChapter() {
        if (loadingNext) return
        val last = window.lastOrNull() ?: return
        val nextChapter = chapters.getOrNull(last.chapterIndex + 1) ?: return
        loadingNext = true
        try {
            val urls = withContext(Dispatchers.IO) {
                ComicCache.pages(context, source, nextChapter.uri)
            }
            window = window + LoadedChapter(last.chapterIndex + 1, urls)
            appendFailed = false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            appendFailed = true
        } finally {
            loadingNext = false
        }
    }

    /** Prepends the previous chapter above the strip, keeping the same page on screen. */
    suspend fun loadPreviousChapter() {
        if (loadingPrev) return
        val first = window.firstOrNull() ?: return
        val prevChapter = chapters.getOrNull(first.chapterIndex - 1) ?: return
        loadingPrev = true
        try {
            val urls = withContext(Dispatchers.IO) {
                ComicCache.pages(context, source, prevChapter.uri)
            }
            val anchorIndex = listState.firstVisibleItemIndex
            val anchorOffset = listState.firstVisibleItemScrollOffset
            window = listOf(LoadedChapter(first.chapterIndex - 1, urls)) + window
            prependFailed = false
            // The same page, now [inserted] entries further down: land back on it exactly.
            listState.scrollToItem(anchorIndex + 1 + urls.size, anchorOffset)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            prependFailed = true
        } finally {
            loadingPrev = false
        }
    }

    // Reach the strip's loaded edge and the neighboring chapter joins it: near the last pages
    // of the last loaded chapter, the next appends; at the first loaded chapter's first page,
    // the previous prepends. A failed append waits for its retry tap instead of looping. The
    // joins run in the reader's own scope: this effect restarts on every scroll step, and a
    // fetch must not die mid-flight (restarting it again and again) because the reader moved.
    LaunchedEffect(progressEntry, window, appendFailed, prependFailed) {
        val last = window.lastOrNull()
        if (last != null && last.chapterIndex < chapters.lastIndex &&
            !loadingNext && !appendFailed && last.urls.isNotEmpty() &&
            progressEntry.first == last.chapterIndex &&
            progressEntry.second >= last.urls.lastIndex - 1
        ) {
            scope.launch { loadNextChapter() }
        }
        val first = window.firstOrNull()
        if (first != null && first.chapterIndex > 0 &&
            !loadingPrev && !prependFailed &&
            progressEntry.first == first.chapterIndex && progressEntry.second == 0
        ) {
            scope.launch { loadPreviousChapter() }
        }
    }

    fun currentProgress(): Progress {
        val (ci, pi) = if (window.isEmpty()) openTarget else progressEntry
        return Progress(
            chapterIndex = ci,
            scrollIndex = pi,
            chapterKey = chapters.getOrNull(ci)?.uri,
        )
    }

    fun leave() {
        onProgress(currentProgress())
        onBack()
    }

    /** Jumps to a chapter's head: scrolls when the strip already holds it, else starts there. */
    fun jumpToChapter(target: Int) {
        val clamped = target.coerceIn(0, chapters.lastIndex.coerceAtLeast(0))
        val position = stripPositionOf(window, clamped, -1)
        if (position >= 0) {
            scope.launch { listState.scrollToItem(position) }
        } else {
            openChapter(clamped, 0)
        }
    }

    // The reader can force landscape for wide panels; leaving hands the choice back to the system.
    val activityContext = LocalContext.current
    var landscape by rememberSaveable(project.id) { mutableStateOf(false) }
    LaunchedEffect(landscape) {
        activityContext.findActivity()?.requestedOrientation =
            if (landscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }
    DisposableEffect(project.id) {
        onDispose {
            activityContext.findActivity()?.requestedOrientation =
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    ImmersiveSystemBars()
    BackHandler(enabled = zoomChapter == null) { leave() }

    // The strip and the floating bars share one stage; the bars dissolve into the pages.
    // No status-bar padding: the artwork owns the whole screen until a transient swipe.
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(ComicSkin.PageStage),
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            when {
                error != null -> ComicMessage(
                    title = "Couldn't load this chapter",
                    body = error.orEmpty(),
                    action = "Try again",
                    onAction = { loadRequest++ },
                )

                loading && window.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        color = ComicSkin.Accent,
                        strokeWidth = 1.5.dp,
                    )
                }

                window.isEmpty() -> ComicMessage(
                    title = "No pages",
                    body = "This chapter came back empty.",
                    action = "Try again",
                    onAction = { loadRequest++ },
                )

                else -> LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    if (prependFailed) {
                        item(key = "prev-retry") {
                            StripRetryRow(text = "Couldn't load the previous chapter") {
                                prependFailed = false
                            }
                        }
                    }
                    window.forEach { loaded ->
                        val ci = loaded.chapterIndex
                        item(key = "h$ci") {
                            if (ci == openTarget.first) {
                                ChapterOpening(
                                    chapter = ci,
                                    title = chapters.getOrNull(ci)?.title.orEmpty(),
                                    pageCount = loaded.urls.size,
                                )
                            } else {
                                ChapterSeparator(
                                    chapter = ci,
                                    title = chapters.getOrNull(ci)?.title.orEmpty(),
                                )
                            }
                        }
                        itemsIndexed(loaded.urls, key = { pi, _ -> "p$ci:$pi" }) { pi, url ->
                            ComicPage(
                                source = source,
                                url = url,
                                onTap = { chromeVisible = !chromeVisible },
                                onDoubleTap = {
                                    zoomMode = true
                                    onModeChange(true)
                                    zoomChapter = ci
                                    zoomPage = pi
                                },
                            )
                        }
                    }
                    if (loadingNext) {
                        item(key = "next-loading") {
                            Box(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    color = ComicSkin.Accent,
                                    strokeWidth = 1.5.dp,
                                )
                            }
                        }
                    }
                    if (appendFailed) {
                        item(key = "next-retry") {
                            StripRetryRow(text = "Couldn't load the next chapter") {
                                appendFailed = false
                            }
                        }
                    }
                    val lastLoaded = window.lastOrNull()
                    if (lastLoaded != null && chapters.isNotEmpty() &&
                        lastLoaded.chapterIndex == chapters.lastIndex
                    ) {
                        item(key = "end") {
                            ChapterEndBlock(
                                chapter = lastLoaded.chapterIndex,
                                showPrevious = lastLoaded.chapterIndex > 0,
                                onPrevious = { jumpToChapter(lastLoaded.chapterIndex - 1) },
                            )
                        }
                    }
                }
            }
        }

        // The floating top bar: back, the comic's name, the chapter index. It lives only
        // while the chrome is shown; a tap on a page brings it back.
        AnimatedVisibility(
            visible = chromeVisible,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(180)),
            modifier = Modifier.align(Alignment.TopStart),
        ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .background(
                    Brush.verticalGradient(
                        0f to Color.Black.copy(alpha = 0.92f),
                        0.55f to Color.Black.copy(alpha = 0.5f),
                        1f to Color.Transparent,
                    ),
                ),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .padding(start = 8.dp, end = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clickable(onClick = { leave() })
                        .semantics {
                            contentDescription = "Back to library"
                            role = Role.Button
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    QuietArrow(direction = ArrowDirection.Left, color = ComicSkin.Ink)
                }
                Text(
                    text = project.name.uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    color = ComicSkin.Sub,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .clickable(enabled = window.isNotEmpty()) {
                            zoomMode = true
                            onModeChange(true)
                            zoomChapter = progressEntry.first
                            zoomPage = progressEntry.second
                        }
                        .border(1.dp, ComicSkin.LineSoft)
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .semantics {
                            contentDescription = "Zoom into pages"
                            role = Role.Button
                        },
                ) {
                    Text(
                        text = "ZOOM",
                        style = MaterialTheme.typography.labelSmall,
                        color = ComicSkin.Ink,
                    )
                }
                Spacer(Modifier.width(10.dp))
                Box(
                    modifier = Modifier
                        .clickable { landscape = !landscape }
                        .border(1.dp, ComicSkin.LineSoft)
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .semantics {
                            contentDescription = if (landscape) "Back to portrait" else "Rotate to landscape"
                            role = Role.Button
                        },
                ) {
                    Text(
                        text = "ROTATE",
                        style = MaterialTheme.typography.labelSmall,
                        color = ComicSkin.Ink,
                    )
                }
            }
        }
        }

        // The floating footer: chapter steps and the page counter, over the artwork.
        // Shown and hidden with the top bar, by the same tap.
        AnimatedVisibility(
            visible = chromeVisible && chapters.isNotEmpty(),
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(180)),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            0f to Color.Transparent,
                            0.45f to Color.Black.copy(alpha = 0.7f),
                            1f to Color.Black.copy(alpha = 0.92f),
                        ),
                    )
                    .navigationBarsPadding(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(58.dp)
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (currentChapter > 0) {
                            Row(
                                modifier = Modifier
                                    .height(48.dp)
                                    .clickable { jumpToChapter(currentChapter - 1) }
                                    .padding(horizontal = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                QuietArrow(direction = ArrowDirection.Left, color = ComicSkin.Sub)
                                Spacer(Modifier.width(8.dp))
                                Micro(text = "Prev", color = ComicSkin.Sub)
                            }
                        }
                    }
                    Text(
                        text = run {
                            val inChapter = window.firstOrNull { it.chapterIndex == currentChapter }
                                ?.urls?.size ?: 0
                            if (inChapter == 0) {
                                "${currentChapter + 1} / ${chapters.size}"
                            } else {
                                "${currentChapter + 1} / ${chapters.size} · page ${progressEntry.second + 1}/$inChapter"
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = ComicSkin.Sub,
                        modifier = Modifier.semantics {
                            contentDescription = "Chapter ${currentChapter + 1} of ${chapters.size}"
                        },
                    )
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                        if (currentChapter < chapters.lastIndex) {
                            Row(
                                modifier = Modifier
                                    .height(48.dp)
                                    .clickable { jumpToChapter(currentChapter + 1) }
                                    .padding(horizontal = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Micro(text = "Next", color = ComicSkin.Accent)
                                Spacer(Modifier.width(8.dp))
                                QuietArrow(direction = ArrowDirection.Right, color = ComicSkin.Accent)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
            }
        }

        // The edge tabs hide with the chrome: INDEX on the left, COMMENTS on the right,
        // fading in with the bars on a page tap and out with them.
        AnimatedVisibility(
            visible = chromeVisible && !indexOpen && !drawerOpen && window.isNotEmpty(),
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(180)),
            modifier = Modifier.align(Alignment.CenterStart),
        ) {
            ReaderEdgeTab(
                label = "INDEX",
                dark = true,
                left = true,
            ) {
                indexOpen = true
            }
        }
        AnimatedVisibility(
            visible = chromeVisible && !indexOpen && !drawerOpen && window.isNotEmpty(),
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(180)),
            modifier = Modifier.align(Alignment.CenterEnd),
        ) {
            ReaderEdgeTab(
                label = "COMMENTS",
                dark = true,
            ) {
                drawerTarget = chapterCommentTarget(progressEntry.first)
                drawerOpen = true
            }
        }
    }

    val openDrawerTarget = drawerTarget
    if (openDrawerTarget != null) {
        CommentsDrawer(
            visible = drawerOpen,
            target = openDrawerTarget,
            dark = true,
            repository = commentsRepo,
            onDismiss = { drawerOpen = false },
            onOpenAccount = onOpenAccount,
        )
    }

    // The zoom view: the comic's other reading mode. Entered by the ZOOM chip or a double-tap,
    // it is remembered as the view this comic reads in; the STRIP chip switches back for good,
    // while ✕ and back return to the strip once — or leave the reader outright when the zoom
    // view is the comic's remembered mode. Pages swiped here are saved as reading position.
    val zoomingChapter = zoomChapter
    val zoomingPage = zoomPage
    if (zoomingChapter != null && zoomingPage != null) {
        val zoomUrls = window.firstOrNull { it.chapterIndex == zoomingChapter }?.urls.orEmpty()
        if (zoomUrls.isNotEmpty()) {
            ComicZoomOverlay(
                source = source,
                pages = zoomUrls,
                initialPage = zoomingPage,
                chapters = chapters,
                index = zoomingChapter,
                modeZoom = zoomMode,
                chromeVisible = chromeVisible,
                onToggleChrome = { chromeVisible = !chromeVisible },
                onStrip = { page ->
                    zoomMode = false
                    onModeChange(false)
                    zoomChapter = null
                    zoomPage = null
                    scope.launch {
                        stripPositionOf(window, zoomingChapter, page)
                            .takeIf { it >= 0 }
                            ?.let { listState.scrollToItem(it) }
                    }
                },
                onClose = { page ->
                    zoomChapter = null
                    zoomPage = null
                    scope.launch {
                        stripPositionOf(window, zoomingChapter, page)
                            .takeIf { it >= 0 }
                            ?.let { listState.scrollToItem(it) }
                        if (zoomMode) leave()
                    }
                },
                onChapter = { target ->
                    zoomChapter = null
                    zoomPage = null
                    openChapter(target, 0)
                },
                onZoomProgress = { page ->
                    zoomPage = page
                    onProgress(
                        Progress(
                            chapterIndex = zoomingChapter,
                            scrollIndex = page,
                            chapterKey = chapters.getOrNull(zoomingChapter)?.uri,
                        ),
                    )
                },
            )
        }
    }

    SideDrawer(
        visible = indexOpen,
        side = DrawerSide.LEFT,
        onDismiss = { indexOpen = false },
    ) {
        ComicChapterIndexPanel(
            currentChapter = progressEntry.first,
            chapters = chapters,
            onSelect = { selected ->
                indexOpen = false
                jumpToChapter(selected)
            },
            onClose = { indexOpen = false },
        )
    }
}

/** The chapter index panel, full height inside the left drawer. */
@Composable
private fun ComicChapterIndexPanel(
    currentChapter: Int,
    chapters: List<Chapter>,
    onSelect: (Int) -> Unit,
    onClose: () -> Unit,
) {
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = (currentChapter - 2).coerceAtLeast(0),
    )
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ComicSkin.Stage)
            .navigationBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = ScreenPad, vertical = 20.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            Text(
                text = "Chapters",
                style = MaterialTheme.typography.titleLarge,
                color = ComicSkin.Ink,
                modifier = Modifier.weight(1f),
            )
            Micro(text = "${chapters.size}", color = ComicSkin.Sub)
            Spacer(Modifier.width(10.dp))
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clickable(onClick = onClose)
                    .semantics {
                        contentDescription = "Close chapter index"
                        role = Role.Button
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "✕",
                    style = MaterialTheme.typography.titleMedium,
                    color = ComicSkin.Ink,
                )
            }
        }
        Hairline(color = ComicSkin.Line)
        LazyColumn(state = listState, modifier = Modifier.weight(1f)) {
            items(chapters.size) { i ->
                val chapter = chapters[i]
                val on = i == currentChapter
                Column(modifier = Modifier.padding(horizontal = ScreenPad)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(i) }
                            .padding(vertical = 13.dp),
                    ) {
                        Text(
                            text = "#${(i + 1).toString().padStart(3, '0')}",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (on) ComicSkin.Accent else ComicSkin.Sub,
                            modifier = Modifier.width(52.dp).padding(top = 8.dp),
                        )
                        Text(
                            text = chapter.title,
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (on) ComicSkin.Accent else ComicSkin.Ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Hairline(color = ComicSkin.Line)
                }
            }
        }
    }
}

/** The opened chapter's head at the strip's top: number, title and page count. */
@Composable
private fun ChapterOpening(chapter: Int, title: String, pageCount: Int) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ScreenPad)
            .padding(top = 64.dp, bottom = 22.dp),
    ) {
        Micro(
            text = "Chapter ${(chapter + 1).toString().padStart(2, '0')}",
            color = ComicSkin.Accent,
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            color = ComicSkin.Ink,
        )
        Spacer(Modifier.height(6.dp))
        Micro(text = "$pageCount pages · vertical strip", color = ComicSkin.Sub)
    }
}

/** A chapter the strip flows into mid-scroll: a tick and one quiet line; nothing stops. */
@Composable
private fun ChapterSeparator(chapter: Int, title: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ScreenPad)
            .padding(top = 26.dp, bottom = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.width(28.dp).height(2.dp).background(ComicSkin.Accent))
        Spacer(Modifier.height(12.dp))
        Micro(
            text = "Chapter ${(chapter + 1).toString().padStart(2, '0')} · $title",
            color = ComicSkin.Sub,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** The comic's sign-off, reached only at the very last chapter's end. */
@Composable
private fun ChapterEndBlock(chapter: Int, showPrevious: Boolean, onPrevious: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ScreenPad)
            .padding(top = 30.dp, bottom = 118.dp)
            .padding(horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.width(28.dp).height(2.dp).background(ComicSkin.Accent))
        Spacer(Modifier.height(16.dp))
        Micro(text = "Chapter ${(chapter + 1).toString().padStart(3, '0')}", color = ComicSkin.Sub)
        Spacer(Modifier.height(8.dp))
        Text(
            text = "End of chapter",
            style = MaterialTheme.typography.titleLarge,
            color = ComicSkin.Ink,
        )
        if (showPrevious) {
            Spacer(Modifier.height(22.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, ComicSkin.LineSoft)
                    .clickable(onClick = onPrevious)
                    .padding(vertical = 15.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "PREVIOUS CHAPTER",
                    style = MaterialTheme.typography.labelLarge,
                    color = ComicSkin.Sub,
                )
            }
        }
    }
}

/** A failed join at the strip's edge, with its way back. */
@Composable
internal fun StripRetryRow(text: String, onRetry: () -> Unit) {
    Box(
        modifier = Modifier.fillMaxWidth().padding(vertical = 20.dp),
        contentAlignment = Alignment.Center,
    ) {
        Micro(
            text = "$text · Retry",
            accent = true,
            modifier = Modifier
                .clickable(onClick = onRetry)
                .padding(8.dp)
                .semantics {
                    contentDescription = "$text. Retry."
                    role = Role.Button
                },
        )
    }
}

@Composable
private fun ComicMessage(
    title: String,
    body: String,
    action: String,
    onAction: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = ScreenPad, vertical = 48.dp),
        verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            color = ComicSkin.Ink,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = body,
            style = MaterialTheme.typography.bodyMedium,
            color = ComicSkin.Sub,
        )
        Spacer(Modifier.height(20.dp))
        Text(
            text = action.uppercase(),
            style = MaterialTheme.typography.labelLarge,
            color = ComicSkin.Accent,
            modifier = Modifier.clickable(onClick = onAction).padding(vertical = 8.dp),
        )
    }
}

/**
 * The zoom view: the chapter's pages in a horizontal pager, one page filling the screen,
 * pinch to zoom into a panel, pan around, double-tap for 1x / 2.5x, swipe between pages.
 * It is a full reading mode: chapter steps in the footer, pages reported as they're swiped.
 */
@Composable
private fun ComicZoomOverlay(
    source: ComicSource,
    pages: List<String>,
    initialPage: Int,
    chapters: List<Chapter>,
    index: Int,
    modeZoom: Boolean,
    chromeVisible: Boolean,
    onToggleChrome: () -> Unit,
    onStrip: (Int) -> Unit,
    onClose: (Int) -> Unit,
    onChapter: (Int) -> Unit,
    onZoomProgress: (Int) -> Unit,
) {
    val chapterMark = chapters.getOrNull(index)?.uri.orEmpty()
    key(chapterMark) {
        val pagerState = rememberPagerState(
            initialPage = initialPage.coerceIn(0, (pages.size - 1).coerceAtLeast(0)),
        ) { pages.size }

        // Every swiped page is reading position, saved as it happens, not just on close.
        LaunchedEffect(pagerState.currentPage) {
            onZoomProgress(pagerState.currentPage)
        }

        BackHandler { onClose(pagerState.currentPage) }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(ComicSkin.PageStage),
        ) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
            ) { page ->
                ZoomableComicPage(
                    source = source,
                    url = pages[page],
                    chromeVisible = chromeVisible,
                    onTap = onToggleChrome,
                )
            }

            // The one bar: close on the left, the strip switch, the page counter on the right.
            // Present only while the chrome is shown; a tap on the page brings it back.
            AnimatedVisibility(
                visible = chromeVisible,
                enter = fadeIn(tween(180)),
                exit = fadeOut(tween(180)),
                modifier = Modifier.align(Alignment.TopStart),
            ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .background(
                        Brush.verticalGradient(
                            0f to Color.Black.copy(alpha = 0.92f),
                            0.55f to Color.Black.copy(alpha = 0.5f),
                            1f to Color.Transparent,
                        ),
                    ),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .padding(start = 8.dp, end = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clickable { onClose(pagerState.currentPage) }
                            .semantics {
                                contentDescription = if (modeZoom) "Close reader" else "Back to the strip"
                                role = Role.Button
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "✕",
                            style = MaterialTheme.typography.labelLarge,
                            color = ComicSkin.Ink,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .clickable { onStrip(pagerState.currentPage) }
                            .border(1.dp, ComicSkin.LineSoft)
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                            .semantics {
                                contentDescription = "Read as a vertical strip"
                                role = Role.Button
                            },
                    ) {
                        Text(
                            text = "STRIP",
                            style = MaterialTheme.typography.labelSmall,
                            color = ComicSkin.Ink,
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    Micro(text = "Page ${pagerState.currentPage + 1} / ${pages.size}", color = ComicSkin.Sub)
                }
            }
            }

            // Chapter steps, the same floating bar the strip has.
            AnimatedVisibility(
                visible = chromeVisible && chapters.isNotEmpty(),
                enter = fadeIn(tween(180)),
                exit = fadeOut(tween(180)),
                modifier = Modifier.align(Alignment.BottomCenter),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                0f to Color.Transparent,
                                0.45f to Color.Black.copy(alpha = 0.7f),
                                1f to Color.Black.copy(alpha = 0.92f),
                            ),
                        )
                        .navigationBarsPadding(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(58.dp)
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                            if (index > 0) {
                                Row(
                                    modifier = Modifier
                                        .height(48.dp)
                                        .clickable { onChapter(index - 1) }
                                        .padding(horizontal = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    QuietArrow(direction = ArrowDirection.Left, color = ComicSkin.Sub)
                                    Spacer(Modifier.width(8.dp))
                                    Micro(text = "Prev", color = ComicSkin.Sub)
                                }
                            }
                        }
                        Micro(text = "${index + 1} / ${chapters.size}", color = ComicSkin.Sub)
                        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                            if (index < chapters.lastIndex) {
                                Row(
                                    modifier = Modifier
                                        .height(48.dp)
                                        .clickable { onChapter(index + 1) }
                                        .padding(horizontal = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Micro(text = "Next", color = ComicSkin.Accent)
                                    Spacer(Modifier.width(8.dp))
                                    QuietArrow(direction = ArrowDirection.Right, color = ComicSkin.Accent)
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                }
            }
        }
    }
}

/**
 * One zoomable page. The gesture handler consumes only while zoomed, so a one-finger swipe at
 * 1x still turns the pager; two fingers pinch anywhere, and the pan is clamped to the page.
 */
@Composable
private fun ZoomableComicPage(
    source: ComicSource,
    url: String,
    chromeVisible: Boolean,
    onTap: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var image by remember(url) { mutableStateOf<ImageBitmap?>(null) }
    var loadError by remember(url) { mutableStateOf(false) }
    var attempt by remember(url) { mutableIntStateOf(0) }
    LaunchedEffect(url, attempt) {
        loadError = false
        image = try {
            // The whole point of the zoom view: true source pixels, every panel at its best.
            ComicCache.bitmap(context, source, url, maxWidth = ComicCache.NATIVE_WIDTH, force = attempt > 0)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            loadError = true
            null
        }
    }
    var scale by remember(url) { mutableFloatStateOf(1f) }
    var offset by remember(url) { mutableStateOf(Offset.Zero) }
    var bounds by remember(url) { mutableStateOf(IntSize.Zero) }
    // Briefly confirms a saved panel on the chip itself.
    var flash by remember(url) { mutableStateOf<String?>(null) }
    LaunchedEffect(flash) {
        if (flash != null) {
            delay(1600)
            flash = null
        }
    }

    fun saveCurrentPanel() {
        val bitmap = image ?: return
        val crop = cropVisible(bitmap.asAndroidBitmap(), scale, offset, bounds) ?: return
        scope.launch(Dispatchers.IO) {
            flash = if (ComicStorage.savePanel(context, crop) != null) "SAVED ✓" else "COULDN'T SAVE"
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            // The page owns the whole screen (the system bars are hidden); pan bounds follow
            // the box, so a zoomed panel stops exactly where the artwork area ends.
            .onSizeChanged { bounds = it }
            .pointerInput(url) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val zoomChange = event.calculateZoom()
                        val active = scale > 1f || zoomChange != 1f
                        if (active) {
                            scale = (scale * zoomChange).coerceIn(1f, 6f)
                            if (scale > 1f) {
                                val maxX = bounds.width * (scale - 1f) / 2f
                                val maxY = bounds.height * (scale - 1f) / 2f
                                val pan = event.calculatePan()
                                offset = Offset(
                                    (offset.x + pan.x).coerceIn(-maxX, maxX),
                                    (offset.y + pan.y).coerceIn(-maxY, maxY),
                                )
                            } else {
                                offset = Offset.Zero
                            }
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
            .pointerInput(url) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = {
                        if (scale > 1.4f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = 2.5f
                        }
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        val bitmap = image
        if (bitmap == null && loadError) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable { attempt++ },
                contentAlignment = Alignment.Center,
            ) {
                Micro(
                    text = "Couldn't load · Tap to retry",
                    color = ComicSkin.Accent,
                    modifier = Modifier.padding(8.dp),
                )
            }
        } else if (bitmap == null) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                color = ComicSkin.Accent,
                strokeWidth = 1.5.dp,
            )
        } else {
            Image(
                bitmap = bitmap,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                filterQuality = FilterQuality.High,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = offset.y
                    },
            )
        }

        // Save what the screen shows: a panel framed by pinch, or the whole page at 1x.
        // It floats clear of the chapter footer, never scales with the artwork, and like
        // every other control it is there only while the chrome is shown.
        AnimatedVisibility(
            visible = chromeVisible,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(180)),
            modifier = Modifier.align(Alignment.BottomEnd),
        ) {
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 16.dp, bottom = 78.dp)
                .background(Color.Black.copy(alpha = 0.55f))
                .border(1.dp, ComicSkin.LineSoft)
                .clickable { saveCurrentPanel() }
                .padding(horizontal = 12.dp, vertical = 6.dp)
                .semantics {
                    contentDescription = "Save this panel to Downloads"
                    role = Role.Button
                },
        ) {
            Text(
                text = flash ?: "SAVE PANEL",
                style = MaterialTheme.typography.labelSmall,
                color = if (flash == "SAVED ✓") ComicSkin.Accent else ComicSkin.Ink,
            )
        }
        }
    }
}

/** One chapter inside the strip's loaded window: its index and its page URLs in order. */
internal data class LoadedChapter(val chapterIndex: Int, val urls: List<String>)

/** Total strip entries (chapter headers + pages) in [window]. */
internal fun stripCount(window: List<LoadedChapter>): Int = window.sumOf { 1 + it.urls.size }

/**
 * Splits [items] into chunks with rolling sizes between [chunkStartSize] and [chunkEndSize]:
 * the run starts small (the pages around you go first, alone-ish) and widens to the steady
 * size, which bounds how many downloads are ever in flight at once. Mihon's rolling chunking,
 * adapted from HttpPageLoader.
 */
internal fun <T> rollingChunked(items: List<T>, chunkStartSize: Int, chunkEndSize: Int): List<List<T>> {
    require(chunkStartSize >= 1) { "chunkStartSize must be at least 1, was $chunkStartSize" }
    val result = ArrayList<List<T>>()
    var chunkSize = chunkStartSize
    var index = 0
    while (index < items.size) {
        val localChunkSize = chunkSize.coerceAtMost(items.size - index)
        result.add(List(localChunkSize) { items[it + index] })
        index += chunkSize
        if (chunkSize < chunkEndSize) chunkSize += 1
    }
    return result
}

/** Strip position of a chapter's header ([pageIndex] < 0) or one of its pages; -1 if absent. */
internal fun stripPositionOf(window: List<LoadedChapter>, chapterIndex: Int, pageIndex: Int): Int {
    var position = 0
    for (loaded in window) {
        if (loaded.chapterIndex == chapterIndex) {
            return if (pageIndex < 0) position else position + 1 + pageIndex
        }
        position += 1 + loaded.urls.size
    }
    return -1
}

/** (chapter, page) at a strip [position]; page is -1 on a chapter header. Null past the end. */
internal fun stripEntryAt(window: List<LoadedChapter>, position: Int): Pair<Int, Int>? {
    var remaining = position
    for (loaded in window) {
        if (remaining == 0) return loaded.chapterIndex to -1
        if (remaining <= loaded.urls.size) return loaded.chapterIndex to remaining - 1
        remaining -= 1 + loaded.urls.size
    }
    return null
}

/** Reading position at a strip [position]: a header reads as its chapter's first page. */
internal fun progressAt(window: List<LoadedChapter>, position: Int): Pair<Int, Int> {
    val entry = stripEntryAt(window, position)
        ?: window.lastOrNull()?.let { it.chapterIndex to it.urls.lastIndex.coerceAtLeast(0) }
        ?: return 0 to 0
    return if (entry.second < 0) entry.first to 0 else entry
}

/** [entry]'s index in the window's flat page order (for warm-ahead); -1 if not loaded. */
internal fun ordinalOf(window: List<LoadedChapter>, entry: Pair<Int, Int>): Int {
    var ordinal = 0
    for (loaded in window) {
        if (loaded.chapterIndex == entry.first) {
            return if (loaded.urls.isEmpty()) -1
            else ordinal + entry.second.coerceIn(0, loaded.urls.lastIndex)
        }
        ordinal += loaded.urls.size
    }
    return -1
}

/**
 * The slice of the page currently on screen, in true image pixels: the zoom transform walked
 * backwards from the box's corners into the bitmap, clamped to its edges. At 1x it is the
 * whole page; pinched in, exactly the framed panel.
 */
private fun cropVisible(bitmap: android.graphics.Bitmap, scale: Float, offset: Offset, bounds: IntSize): android.graphics.Bitmap? {
    if (bounds.width <= 0 || bounds.height <= 0 || scale <= 0f) return null
    val iw = bitmap.width
    val ih = bitmap.height
    if (iw <= 0 || ih <= 0) return null
    val fit = minOf(bounds.width.toFloat() / iw, bounds.height.toFloat() / ih)
    val cx = bounds.width / 2f
    val cy = bounds.height / 2f
    val leftPad = (bounds.width - iw * fit) / 2f
    val topPad = (bounds.height - ih * fit) / 2f

    fun imageX(sx: Float): Int = (((sx - offset.x - cx) / scale + cx - leftPad) / fit).toInt()
    fun imageY(sy: Float): Int = (((sy - offset.y - cy) / scale + cy - topPad) / fit).toInt()

    val left = imageX(0f).coerceIn(0, iw - 1)
    val right = imageX(bounds.width.toFloat()).coerceIn(left + 1, iw)
    val top = imageY(0f).coerceIn(0, ih - 1)
    val bottom = imageY(bounds.height.toFloat()).coerceIn(top + 1, ih)
    if (right - left < 8 || bottom - top < 8) return null
    return runCatching {
        android.graphics.Bitmap.createBitmap(bitmap, left, top, right - left, bottom - top)
    }.getOrNull()
}
