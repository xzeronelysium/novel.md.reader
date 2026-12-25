package com.mdreader.ui

import android.content.Context
import android.util.LruCache
import androidx.core.net.toUri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mdreader.data.AccountStore
import com.mdreader.data.Chapter
import com.mdreader.data.ChapterSource
import com.mdreader.data.comments.CommentKind
import com.mdreader.data.comments.CommentTarget
import com.mdreader.data.comments.CommentsRepository
import com.mdreader.data.BatchRewrite
import com.mdreader.data.ChapterRewriter
import com.mdreader.data.Progress
import com.mdreader.data.Project
import com.mdreader.data.RewriteBatchService
import com.mdreader.data.RewriteStore
import com.mdreader.data.Vault
import com.mdreader.data.number
import com.mdreader.data.online.FreeWebNovelClient
import com.mdreader.data.online.OnlineException
import com.mdreader.data.remapTo
import com.mdreader.md.Block
import com.mdreader.md.MarkdownParser
import com.mdreader.md.MarkdownWriter
import com.mdreader.md.charCount
import com.mdreader.md.withoutOpeningTitle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

@OptIn(FlowPreview::class)
@Composable
fun ReaderScreen(
    project: Project,
    initialProgress: Progress?,
    textSizeLevel: Int,
    onTextSizeChange: (Int) -> Unit,
    onBack: () -> Unit,
    onProgress: (Progress) -> Unit,
    onOpenAccount: () -> Unit = {},
) {
    val context = LocalContext.current
    val vault = remember { Vault.of(context.applicationContext) }
    val chapters = project.chapters
    val lastIndex = chapters.lastIndex
    // An online list may be only partly loaded; show the site's real count.
    val total = project.totalChapters?.takeIf { it > chapters.size } ?: chapters.size
    // Match the saved position to its chapter by identity: an online list may have shifted.
    val startProgress = remember(project.id) { initialProgress?.remapTo(chapters) }

    var index by rememberSaveable(project.id) {
        mutableIntStateOf((startProgress?.chapterIndex ?: 0).coerceIn(0, lastIndex.coerceAtLeast(0)))
    }
    // The strip's loaded window: consecutive chapters, continuous scroll like the comic
    // reader. `index` is the chapter the window opened at; wherever the reader stands in
    // the strip right now is `progressEntry`, and chapters join at both edges.
    var window by remember(project.id) { mutableStateOf<List<NovelLoadedChapter>>(emptyList()) }
    var loadingNext by remember(project.id) { mutableStateOf(false) }
    var loadingPrev by remember(project.id) { mutableStateOf(false) }
    var appendFailed by remember(project.id) { mutableStateOf(false) }
    var prependFailed by remember(project.id) { mutableStateOf(false) }
    var loading by remember(project.id) { mutableStateOf(true) }
    var loadError by remember(project.id) { mutableStateOf<String?>(null) }
    var indexOpen by remember(project.id) { mutableStateOf(false) }
    // Immersive like the comic reader: system bars hidden, reader chrome on tap only.
    var chromeVisible by remember(project.id) { mutableStateOf(false) }
    // The comments drawer over the text: target captured when the edge tab is tapped.
    var drawerOpen by remember(project.id) { mutableStateOf(false) }
    var drawerTarget by remember(project.id) { mutableStateOf<CommentTarget?>(null) }
    val commentsRepo = remember(context) { CommentsRepository(context.applicationContext) }
    val scope = rememberCoroutineScope()
    // The rewrite tab: each mode reads the strip from its own saved place, and a chapter with no
    // rewrite (or a stale one) reads as the original until one is made.
    val rewrites = remember { RewriteStore.of(context.applicationContext) }
    var showRewrite by remember(project.id) { mutableStateOf(false) }
    var preferRewrite by rememberSaveable(project.id) { mutableStateOf(startProgress?.rewritten == true) }
    var modeResolved by remember(project.id) { mutableStateOf(false) }
    var rewrittenChapters by remember(project.id) { mutableStateOf<Set<Int>>(emptySet()) }
    var rewriteStale by remember(project.id) { mutableStateOf(false) }
    var rewriting by remember(project.id) { mutableStateOf(false) }
    var rewriteError by remember(project.id) { mutableStateOf<String?>(null) }
    var rewriteChars by remember(project.id) { mutableIntStateOf(0) }
    var rewriteStatus by remember(project.id) { mutableStateOf<String?>(null) }
    var rewriteJob by remember(project.id) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var learning by remember(project.id) { mutableStateOf(false) }
    var learnJob by remember(project.id) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var learnStatus by remember(project.id) { mutableStateOf<String?>(null) }
    var showRewriteSettings by remember(project.id) { mutableStateOf(false) }
    var settingsSnapshot by remember(project.id) { mutableStateOf(SettingsSnapshot()) }
    // Each tab's last place. The main saved fields hold the tab being read; the other's ride in
    // the rewrite fields (see currentProgress).
    val savedPlaces = remember(project.id) { savedPlacesOf(startProgress, chapters) }
    var originalSaved by remember(project.id) { mutableStateOf(savedPlaces.first) }
    var rewriteSaved by remember(project.id) { mutableStateOf(savedPlaces.second) }
    var pendingRestore by remember(project.id) { mutableStateOf(startProgress) }
    var attempt by remember(project.id) { mutableIntStateOf(0) }
    val listState = rememberLazyListState()
    // Reading position in the strip: the (chapter, block) at the top of the screen.
    val progressEntry by remember(listState) {
        derivedStateOf { novelProgressAt(window, listState.firstVisibleItemIndex) }
    }
    val currentChapter by remember(listState) {
        derivedStateOf { progressEntry.first }
    }
    // Forward edge of the strip: the last *visible* item is within a lookahead of its end. The
    // first visible item (progressEntry) cannot say this for prose: a screenful of short blocks
    // fits at once, so at the very bottom the top block is still far from the last one.
    val nearStripEnd by remember(listState) {
        derivedStateOf {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            novelNearStripEnd(window, lastVisible)
        }
    }

    // A State, not a delegated value: the rail reads it while drawing, so scrolling never
    // recomposes the footer and the top bar. Percent is within the chapter at the top.
    val chapterPercent = remember(listState) {
        derivedStateOf {
            val layout = listState.layoutInfo
            val first = layout.visibleItemsInfo.firstOrNull() ?: return@derivedStateOf null
            val (ci, _) = novelProgressAt(window, first.index)
            val loaded = window.firstOrNull { it.chapterIndex == ci } ?: return@derivedStateOf null
            val span = loaded.blocks.size + 1
            val startPos = novelStripPositionOf(window, ci, -1)
            if (startPos < 0 || span <= 0) {
                null
            } else {
                val withinItem = if (first.size > 0) {
                    (-first.offset.toFloat() / first.size).coerceIn(0f, 1f)
                } else {
                    0f
                }
                (((first.index - startPos) + withinItem) / span * 100).toInt().coerceIn(0, 100)
            }
        }
    }

    // New text fades in rather than snapping under the eye; declared here because the reading
    // column only exists once a chapter has loaded.
    val contentAlpha by animateFloatAsState(
        targetValue = if (loading) 0f else 1f,
        animationSpec = tween(durationMillis = 180),
        label = "chapter",
    )

    // Parsed chapters kept warm: returning to one, or turning to a prefetched one, is instant.
    // Bounded by the characters held rather than by a count, so six very long chapters cannot
    // quietly hold tens of megabytes.
    val chapterCache = remember(project.id) {
        object : LruCache<String, List<Block>>(CHAPTER_CACHE_CHARS) {
            override fun sizeOf(key: String, value: List<Block>): Int =
                value.sumOf { it.charCount() }.coerceAtLeast(1)
        }
    }
    // One read per chapter even when a prefetch and the reader ask for it at the same moment.
    val inFlight = remember(project.id) { ConcurrentHashMap<String, Deferred<Result<List<Block>>>>() }

    /** Reads and parses one chapter: the vault or the site for online, the SAF folder for local. */
    suspend fun readChapter(chapter: Chapter): Result<List<Block>> = try {
        if (chapter.remote) {
            val saved = withContext(Dispatchers.IO) {
                try {
                    vault.read(project, chapter)?.let { text ->
                        MarkdownParser.parse(text, markdown = true).withoutOpeningTitle(chapter.title)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
            }?.takeIf { it.isNotEmpty() }
            Result.success(saved ?: FreeWebNovelClient.loadChapter(chapter.uri))
        } else {
            Result.success(
                withContext(Dispatchers.IO) {
                    val text = ChapterSource.read(context, chapter.uri.toUri())
                    MarkdownParser.parse(text, chapter.isMarkdown).withoutOpeningTitle(chapter.title)
                },
            )
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    /** [readChapter], but a second caller joins the first read instead of fetching it again. */
    suspend fun readOnce(chapter: Chapter): Result<List<Block>> {
        val work = inFlight.computeIfAbsent(chapter.uri) {
            scope.async(Dispatchers.IO) { readChapter(chapter) }
        }
        // Registered outside the map's mapping function; repeat callers just install a no-op.
        work.invokeOnCompletion { inFlight.remove(chapter.uri, work) }
        return work.await()
    }

    /** Cache-first chapter read: warm chapters never touch the network again. */
    suspend fun loadOriginalBlocks(chapter: Chapter): Result<List<Block>> {
        chapterCache.get(chapter.uri)?.let { return Result.success(it) }
        val outcome = readOnce(chapter)
        if (outcome.isSuccess) chapterCache.put(chapter.uri, outcome.getOrThrow())
        return outcome
    }

    /**
     * The chapter as the sought tab shows it. In the rewrite tab a saved rewrite wins; a chapter
     * with none (or one that no longer parses) falls back to the original, uncached under the
     * rewrite key so a rewrite made later still shows up.
     */
    suspend fun loadBlocks(chapter: Chapter, rewriteMode: Boolean): Result<List<Block>> {
        if (!rewriteMode) return loadOriginalBlocks(chapter)
        val key = chapter.uri + "#r"
        chapterCache.get(key)?.let { return Result.success(it) }
        val parsed = withContext(Dispatchers.IO) {
            runCatching { rewrites.read(project, chapter) }.getOrNull()?.let { saved ->
                runCatching {
                    MarkdownParser.parse(saved.chapter, markdown = true).withoutOpeningTitle(chapter.title)
                }.getOrNull()?.takeIf { it.isNotEmpty() }
            }
        }
        if (parsed != null) {
            chapterCache.put(key, parsed)
            return Result.success(parsed)
        }
        return loadOriginalBlocks(chapter)
    }

    LaunchedEffect(project.id, index, attempt) {
        loading = true
        loadError = null
        if (!modeResolved) {
            modeResolved = true
            rewrittenChapters = withContext(Dispatchers.IO) {
                runCatching { rewrites.rewrittenPositions(project, chapters) }.getOrDefault(emptySet())
            }
            if (preferRewrite && (startProgress?.chapterIndex ?: index) in rewrittenChapters) {
                showRewrite = true
            }
        }
        val chapter = chapters.getOrNull(index)
        if (chapter == null) {
            window = emptyList()
            loading = false
            return@LaunchedEffect
        }
        loadBlocks(chapter, showRewrite).fold(
            onSuccess = { loaded ->
                window = listOf(NovelLoadedChapter(index, loaded))
                if (pendingRestore?.chapterIndex != index) {
                    pendingRestore = Progress(index, 0, 0, chapter.uri)
                }
            },
            onFailure = {
                window = emptyList()
                loadError = if (chapter.remote) {
                    (it as? OnlineException)?.message ?: run {
                        android.util.Log.e("TheReader", "chapter load failed: ${chapter.uri}", it)
                        "Couldn't load this chapter. (${it.javaClass.simpleName}: ${it.message})"
                    }
                } else {
                    "Couldn't open \"${chapter.name}\". The folder may have moved, " +
                        "been renamed, or lost its permission."
                }
            },
        )
        loading = false
    }

    // Restore the saved scroll position once a fresh window lands. Saved scrollIndex counts
    // the old single-chapter list (0 = its header), so block = scrollIndex - 1 there.
    LaunchedEffect(window) {
        val restore = pendingRestore ?: return@LaunchedEffect
        pendingRestore = null
        val position = if (restore.scrollIndex <= 0) {
            novelStripPositionOf(window, restore.chapterIndex, -1)
        } else {
            novelStripPositionOf(window, restore.chapterIndex, restore.scrollIndex - 1)
        }
        if (position >= 0) {
            listState.scrollToItem(position, restore.scrollOffset.coerceAtLeast(0))
        }
    }

    /** The place at the top of the strip, in the saved-progress shape (header counts as 0). */
    fun currentPlaceProgress(): Progress {
        if (window.isEmpty()) {
            return Progress(index, 0, 0, chapters.getOrNull(index)?.uri)
        }
        val entry = novelStripEntryAt(window, listState.firstVisibleItemIndex)
        return when {
            entry == null -> {
                val last = window.last()
                Progress(last.chapterIndex, last.blocks.size, 0, chapters.getOrNull(last.chapterIndex)?.uri)
            }
            entry.second < 0 -> Progress(
                entry.first, 0, listState.firstVisibleItemScrollOffset,
                chapters.getOrNull(entry.first)?.uri,
            )
            else -> Progress(
                entry.first, entry.second + 1, listState.firstVisibleItemScrollOffset,
                chapters.getOrNull(entry.first)?.uri,
            )
        }
    }

    /** The place to save: the current tab's place, with the other tab's riding along. */
    fun currentProgress(): Progress {
        val place = currentPlaceProgress()
        val other = if (showRewrite) originalSaved else rewriteSaved
        return place.copy(
            rewritten = showRewrite,
            rewriteIndex = other?.scrollIndex ?: 0,
            rewriteOffset = other?.scrollOffset ?: 0,
            rewriteChapterIndex = other?.chapterIndex ?: -1,
        )
    }

    /** Switches tab: the outgoing tab keeps its place, the incoming one is restored. */
    fun switchTab(toRewrite: Boolean) {
        if (showRewrite == toRewrite) return
        rewriteError = null
        val here = currentPlaceProgress()
        if (showRewrite) rewriteSaved = here else originalSaved = here
        preferRewrite = toRewrite
        val anchor = progressEntry
        val anchorOffset = listState.firstVisibleItemScrollOffset
        showRewrite = toRewrite
        scope.launch {
            val rebuilt = window.map { loaded ->
                val chapter = chapters.getOrNull(loaded.chapterIndex)
                if (chapter == null) {
                    loaded
                } else {
                    loadBlocks(chapter, toRewrite).getOrNull()
                        ?.let { NovelLoadedChapter(loaded.chapterIndex, it) } ?: loaded
                }
            }
            if (rebuilt.isEmpty()) return@launch
            window = rebuilt
            val target = if (toRewrite) rewriteSaved else originalSaved
            val position = target?.let {
                novelStripPositionOf(rebuilt, it.chapterIndex, it.scrollIndex - 1)
            } ?: -1
            when {
                position >= 0 && target != null ->
                    listState.scrollToItem(position, target.scrollOffset.coerceAtLeast(0))
                target != null && target.chapterIndex in chapters.indices -> {
                    pendingRestore = target
                    index = target.chapterIndex
                }
                else -> {
                    val anchorPos = novelStripPositionOf(rebuilt, anchor.first, anchor.second)
                    if (anchorPos >= 0) listState.scrollToItem(anchorPos, anchorOffset)
                }
            }
        }
    }

    /** Rewrites the chapter at the top of the strip, then opens the rewrite at its head. */
    fun startRewrite() {
        val target = currentChapter
        val chapter = chapters.getOrNull(target) ?: return
        val settings = rewrites.settings()
        if (!settings.ready) {
            showRewriteSettings = true
            return
        }
        if (rewriting) return
        if (BatchRewrite.state.value.running) {
            rewriteError = "Chapters are being rewritten ahead. Stop that in the rewrite settings first."
            return
        }
        learnJob?.cancel()
        rewriting = true
        rewriteError = null
        rewriteChars = 0
        rewriteJob = scope.launch {
            try {
                val source = loadOriginalBlocks(chapter).getOrElse {
                    throw IllegalStateException("Couldn't read this chapter to rewrite it.")
                }
                val result = ChapterRewriter.rewrite(
                    context, project, chapters, target, settings, rewrites, vault, source,
                    onStatus = { rewriteStatus = it }, onProgress = { rewriteChars = it },
                )
                val parsed = MarkdownParser.parse(result.chapter, markdown = true)
                    .withoutOpeningTitle(chapter.title)
                chapterCache.put(chapter.uri + "#r", parsed)
                rewrittenChapters = rewrittenChapters + target
                rewriteStale = false
                val placeBefore = if (showRewrite) null else currentPlaceProgress()
                window = window.map { loaded ->
                    if (loaded.chapterIndex == target) NovelLoadedChapter(target, parsed) else loaded
                }
                if (!showRewrite) {
                    originalSaved = placeBefore
                    preferRewrite = true
                    showRewrite = true
                }
                // A fresh rewrite is read from its start.
                novelStripPositionOf(window, target, -1).takeIf { it >= 0 }
                    ?.let { listState.scrollToItem(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                rewriteError = e.message ?: e.javaClass.simpleName
            } finally {
                rewriting = false
                rewriteStatus = null
                rewriteJob = null
            }
        }
    }

    // A rewrite made from an older version of the chapter is still usable, but the reader is told.
    // Keyed on the chapter's loaded blocks, so appending a neighbour does not recompute the hash.
    val currentBlocks = window.firstOrNull { it.chapterIndex == currentChapter }?.blocks
    LaunchedEffect(currentChapter, currentBlocks, rewrittenChapters) {
        val chapter = chapters.getOrNull(currentChapter)
        if (chapter == null || currentChapter !in rewrittenChapters || currentBlocks == null) {
            rewriteStale = false
            return@LaunchedEffect
        }
        val savedHash = withContext(Dispatchers.IO) {
            runCatching { rewrites.read(project, chapter) }.getOrNull()?.sourceHash
        }
        if (savedHash == null) {
            rewriteStale = false
            return@LaunchedEffect
        }
        val original = loadOriginalBlocks(chapter).getOrNull()
        rewriteStale = original != null && withContext(Dispatchers.IO) {
            RewriteStore.sourceHash(MarkdownWriter.write(original))
        } != savedHash
    }

    // The novel's memory, read as you go: chapters ahead are fed to the sheets in the background,
    // rewritten or not, so a later rewrite starts from what the story has already taught.
    LaunchedEffect(currentChapter, loading, rewriting, window.isNotEmpty()) {
        val settings = withContext(Dispatchers.IO) { rewrites.settings() }
        if (!settings.autoWiki || !settings.ready || loading || rewriting || window.isEmpty()) {
            return@LaunchedEffect
        }
        if (learnJob?.isActive == true || BatchRewrite.state.value.running) return@LaunchedEffect
        val upTo = ChapterRewriter.wikiTarget(rewrites, project, chapters, currentChapter)
            ?: return@LaunchedEffect
        learning = true
        learnJob = scope.launch {
            try {
                ChapterRewriter.learn(
                    context, project, chapters, currentChapter, upTo, settings, rewrites, vault,
                ) { learnStatus = it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("TheReader", "memory read failed near ${chapters.getOrNull(currentChapter)?.uri}", e)
            } finally {
                learning = false
                learnStatus = null
            }
        }
    }

    LaunchedEffect(project.id) {
        snapshotFlow { currentProgress() }
            .debounce(500)
            .collect {
                // Ignore positions before the saved place has been restored (reporting the
                // top would overwrite it), and while a fresh window is loading.
                if (!loading && loadError == null && window.isNotEmpty() && pendingRestore == null) {
                    onProgress(it)
                }
            }
    }

    /** Appends the next chapter to the strip, so scrolling flows straight into it. */
    suspend fun loadNextChapter() {
        if (loadingNext) return
        val last = window.lastOrNull() ?: return
        val next = chapters.getOrNull(last.chapterIndex + 1) ?: return
        loadingNext = true
        try {
            loadBlocks(next, showRewrite).fold(
                onSuccess = { loaded ->
                    window = window + NovelLoadedChapter(last.chapterIndex + 1, loaded)
                    appendFailed = false
                },
                onFailure = { appendFailed = true },
            )
        } catch (e: CancellationException) {
            throw e
        } finally {
            loadingNext = false
        }
    }

    /** Prepends the previous chapter above the strip, keeping the same block on screen. */
    suspend fun loadPreviousChapter() {
        if (loadingPrev) return
        val first = window.firstOrNull() ?: return
        val prev = chapters.getOrNull(first.chapterIndex - 1) ?: return
        loadingPrev = true
        try {
            loadBlocks(prev, showRewrite).fold(
                onSuccess = { loaded ->
                    val anchorIndex = listState.firstVisibleItemIndex
                    val anchorOffset = listState.firstVisibleItemScrollOffset
                    window = listOf(NovelLoadedChapter(first.chapterIndex - 1, loaded)) + window
                    prependFailed = false
                    listState.scrollToItem(anchorIndex + 1 + loaded.size, anchorOffset)
                },
                onFailure = { prependFailed = true },
            )
        } catch (e: CancellationException) {
            throw e
        } finally {
            loadingPrev = false
        }
    }

    // Reach the strip's loaded edge and the neighboring chapter joins it. Joins run in the
    // reader's own scope: this effect restarts on every scroll step, and a fetch must not
    // die mid-flight (restarting it again and again) because the reader kept scrolling.
    LaunchedEffect(progressEntry, window, appendFailed, prependFailed, nearStripEnd) {
        val last = window.lastOrNull()
        if (last != null && last.chapterIndex < lastIndex &&
            !loadingNext && !appendFailed && nearStripEnd
        ) {
            scope.launch { loadNextChapter() }
        }
        val first = window.firstOrNull()
        if (first != null && first.chapterIndex > 0 &&
            !loadingPrev && !prependFailed &&
            progressEntry.first == first.chapterIndex && progressEntry.second <= 0
        ) {
            scope.launch { loadPreviousChapter() }
        }
    }

    /** Starts the strip again at [target] (used when the chapter is not already in it). */
    fun openChapter(target: Int) {
        val clamped = target.coerceIn(0, lastIndex.coerceAtLeast(0))
        if (clamped == index && window.isNotEmpty()) return
        pendingRestore = Progress(clamped, 0, 0, chapters.getOrNull(clamped)?.uri)
        index = clamped
    }

    /** Jumps to a chapter's head: scrolls when the strip already holds it, else starts there. */
    fun jumpToChapter(target: Int) {
        val clamped = target.coerceIn(0, lastIndex.coerceAtLeast(0))
        val position = novelStripPositionOf(window, clamped, -1)
        if (position >= 0) {
            scope.launch { listState.scrollToItem(position) }
        } else {
            openChapter(clamped)
        }
    }

    fun saveAndLeave() {
        onProgress(currentProgress())
        onBack()
    }

    BackHandler { saveAndLeave() }

    ImmersiveSystemBars()

    // The chrome dissolves after three idle seconds; scrolling (percent ticks) resets the
    // clock, as do the drawers covering the page. A tap on the text brings it back.
    LaunchedEffect(chromeVisible, drawerOpen, indexOpen, showRewriteSettings) {
        if (chromeVisible && !drawerOpen && !indexOpen && !showRewriteSettings) {
            snapshotFlow { chapterPercent.value }.debounce(3_000).collect { chromeVisible = false }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding(),
    ) {
        AnimatedVisibility(
            visible = chromeVisible,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(180)),
        ) {
            ReaderTopBar(
                bookTitle = project.name,
                onBack = { saveAndLeave() },
                onIndex = { indexOpen = true },
                indexEnabled = chapters.isNotEmpty(),
            )
        }
        AnimatedVisibility(
            visible = chromeVisible && chapters.isNotEmpty(),
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(180)),
        ) {
            Column {
                RewriteTabs(
                    chapterNumber = currentChapter + 1,
                    chapterPercent = if (loading || loadError != null || window.isEmpty()) {
                        null
                    } else {
                        chapterPercent.value
                    },
                    showRewrite = showRewrite,
                    hasRewrite = currentChapter in rewrittenChapters,
                    stale = rewriteStale,
                    rewriting = rewriting,
                    words = rewriteChars / 6,
                    status = rewriteStatus,
                    canStart = !loading && loadError == null && window.isNotEmpty(),
                    onOriginal = { switchTab(toRewrite = false) },
                    onRewritten = {
                        when {
                            rewriting -> Unit
                            currentChapter in rewrittenChapters -> switchTab(toRewrite = true)
                            else -> startRewrite()
                        }
                    },
                    onStop = { rewriteJob?.cancel() },
                    onRewriteAgain = { startRewrite() },
                    onSettings = { showRewriteSettings = true },
                )
                if (learning) {
                    Text(
                        text = "MEMORY  " + (learnStatus?.substringAfter(' ') ?: "…") +
                            (learnStatus?.takeIf { it.startsWith("DOWNLOAD") }?.let { "  downloading" } ?: ""),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = ScreenPad, vertical = 3.dp),
                    )
                }
                val error = rewriteError
                if (error != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = ScreenPad, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "The rewrite failed: $error",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "TRY AGAIN",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .clickable { startRewrite() }
                                .padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
                        )
                        Text(
                            text = "DISMISS",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .clickable { rewriteError = null }
                                .padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
                        )
                    }
                }
            }
        }
        AnimatedVisibility(
            visible = chromeVisible,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(180)),
        ) {
            ChapterRail(
                percent = {
                    if (loading || loadError != null || window.isEmpty()) 0 else chapterPercent.value ?: 0
                },
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .pointerInput(Unit) {
                    detectTapGestures(onTap = { chromeVisible = !chromeVisible })
                },
            contentAlignment = Alignment.TopCenter,
        ) {
            val message = loadError
            val chapter = chapters.getOrNull(index)
            when {
                message != null -> ReaderMessage(
                    label = "Error",
                    title = "Couldn't open this chapter",
                    body = message,
                    actionLabel = if (chapter?.remote == true) "Try again" else null,
                    onAction = { attempt++ },
                )

                loading && window.isEmpty() -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        color = MaterialTheme.colorScheme.primary,
                        strokeWidth = 1.5.dp,
                    )
                }

                chapters.isEmpty() || chapter == null -> ReaderMessage(
                    label = "Empty",
                    title = "No chapters",
                    body = "Re-import the folder from the library.",
                )

                else -> {
                    // S/M/L scales every sp value in the reading column, on top of
                    // whatever the system font scale already is.
                    val density = LocalDensity.current
                    val scaled = when (textSizeLevel.coerceIn(0, 2)) {
                        0 -> 0.88f
                        1 -> 1f
                        else -> 1.15f
                    }
                    CompositionLocalProvider(
                        LocalDensity provides Density(density.density, density.fontScale * scaled),
                    ) {
                        LazyColumn(
                            state = listState,
                            // A phone fills the width; a tablet keeps a readable measure (~66
                            // characters) instead of stretching every line across the screen.
                            modifier = Modifier
                                .fillMaxHeight()
                                .widthIn(max = 640.dp)
                                .fillMaxWidth()
                                .graphicsLayer { alpha = contentAlpha },
                            contentPadding = PaddingValues(
                                start = ScreenPad,
                                end = ScreenPad,
                                top = 34.dp,
                                bottom = 32.dp,
                            ),
                        ) {
                            if (prependFailed) {
                                item(key = "prev-retry") {
                                    StripRetryRow("Couldn't load the previous chapter") {
                                        prependFailed = false
                                    }
                                }
                            }
                            window.forEach { loaded ->
                                val ci = loaded.chapterIndex
                                item(key = "h$ci") {
                                    ChapterOpening(
                                        chapter = chapters[ci],
                                        index = ci,
                                        total = total,
                                    )
                                }
                                if (loaded.blocks.isEmpty()) {
                                    item(key = "empty$ci") {
                                        Text(
                                            text = "This chapter is empty.",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(vertical = 12.dp),
                                        )
                                    }
                                }
                                itemsIndexed(loaded.blocks, key = { bi, _ -> "b$ci:$bi" }) { _, block ->
                                    BlockView(block)
                                }
                            }
                            if (loadingNext) {
                                item(key = "next-loading") {
                                    Box(
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 20.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(18.dp),
                                            color = MaterialTheme.colorScheme.primary,
                                            strokeWidth = 1.5.dp,
                                        )
                                    }
                                }
                            }
                            if (appendFailed) {
                                item(key = "next-retry") {
                                    StripRetryRow("Couldn't load the next chapter") {
                                        appendFailed = false
                                    }
                                }
                            }
                            val lastLoaded = window.lastOrNull()
                            if (lastLoaded != null && lastLoaded.chapterIndex == lastIndex) {
                                item(key = "end") {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 36.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Micro(text = "End", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = chromeVisible && chapters.isNotEmpty(),
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(180)),
        ) {
            ReaderFooter(
                index = currentChapter,
                total = total,
                onPrevious = { jumpToChapter(currentChapter - 1) },
                onNext = { jumpToChapter(currentChapter + 1) },
            )
        }
    }

    // The edge tabs hide with the chrome: INDEX on the left, COMMENTS on the right,
    // fading in with the bars on a text tap and out with them.
    AnimatedVisibility(
        visible = chromeVisible && !indexOpen && !drawerOpen && chapters.isNotEmpty(),
        enter = fadeIn(tween(180)),
        exit = fadeOut(tween(180)),
        modifier = Modifier.align(Alignment.CenterStart),
    ) {
        ReaderEdgeTab(
            label = "INDEX",
            dark = false,
            left = true,
        ) {
            indexOpen = true
        }
    }
    AnimatedVisibility(
        visible = chromeVisible && project.onlinePath != null && !indexOpen && !drawerOpen && chapters.isNotEmpty(),
        enter = fadeIn(tween(180)),
        exit = fadeOut(tween(180)),
        modifier = Modifier.align(Alignment.CenterEnd),
    ) {
        ReaderEdgeTab(
            label = "COMMENTS",
            dark = false,
        ) {
            drawerTarget = CommentTarget(
                sourceId = AccountStore.SOURCE_FWN,
                kind = CommentKind.CHAPTER,
                seriesPath = project.onlinePath.orEmpty(),
                chapterPath = chapters.getOrNull(currentChapter)?.uri.orEmpty(),
                label = chapters.getOrNull(currentChapter)?.name.orEmpty(),
            )
            drawerOpen = true
        }
    }

    val openDrawerTarget = drawerTarget
    if (openDrawerTarget != null) {
        CommentsDrawer(
            visible = drawerOpen,
            target = openDrawerTarget,
            dark = false,
            repository = commentsRepo,
            onDismiss = { drawerOpen = false },
            onOpenAccount = onOpenAccount,
        )
    }

    SideDrawer(
        visible = indexOpen,
        side = DrawerSide.LEFT,
        onDismiss = { indexOpen = false },
    ) {
        ChapterIndexPanel(
            project = project,
            currentIndex = currentChapter,
            textSizeLevel = textSizeLevel,
            onTextSizeChange = onTextSizeChange,
            onSelect = { selected ->
                indexOpen = false
                jumpToChapter(selected)
            },
            onDismiss = { indexOpen = false },
        )
    }

    LaunchedEffect(showRewriteSettings, project.id, currentChapter, rewriting) {
        if (!showRewriteSettings) return@LaunchedEffect
        settingsSnapshot = withContext(Dispatchers.IO) {
            val built = rewrites.bible(project).built()
            SettingsSnapshot(
                memoryChapters = built.size,
                earlierRead = chapters.take(currentChapter).map { it.uri in built },
                rewritten = rewrites.rewrittenPositions(project, chapters),
            )
        }
        rewrittenChapters = settingsSnapshot.rewritten
    }

    if (showRewriteSettings) {
        RewriteSettingsScreen(
            initial = remember { rewrites.settings() },
            memoryChapters = settingsSnapshot.memoryChapters,
            earlierRead = settingsSnapshot.earlierRead,
            // Sealing the key is Keystore work: keep it off the main thread.
            onChange = { next -> scope.launch(Dispatchers.IO) { rewrites.saveSettings(next) } },
            onRebuildMemory = {
                scope.launch(Dispatchers.IO) { rewrites.bible(project).clear() }
                settingsSnapshot = SettingsSnapshot()
            },
            onBack = { showRewriteSettings = false },
            ahead = AheadSetup(
                projectId = project.id,
                chapterLabels = remember(project.id, chapters.size) {
                    chapters.mapIndexed { i, c -> "Chapter ${c.number(i)} · ${c.title}" }
                },
                currentIndex = currentChapter,
                rewritten = settingsSnapshot.rewritten,
                busy = rewriting,
            ),
            onStartAhead = { queue -> RewriteBatchService.start(context, project.id, queue) },
            onStopAhead = { RewriteBatchService.stop(context) },
        )
    }
    }
}

/** One chapter inside the novel strip's loaded window: its index and its parsed blocks. */
internal data class NovelLoadedChapter(val chapterIndex: Int, val blocks: List<Block>)

/**
 * The two tabs' saved places from one saved [Progress]: the main fields are the tab that was
 * being read, the rewrite fields the other tab's (chapter -1 in old saves reads as the main
 * chapter). The other tab's place only exists when something was actually saved into it.
 */
internal fun savedPlacesOf(start: Progress?, chapters: List<Chapter>): Pair<Progress?, Progress?> {
    if (start == null) return null to null
    val otherChapter = if (start.rewriteChapterIndex >= 0) start.rewriteChapterIndex else start.chapterIndex
    val otherMeaningful = start.rewriteIndex > 0 || start.rewriteOffset > 0 || start.rewriteChapterIndex >= 0
    val other = if (otherMeaningful) {
        Progress(
            otherChapter, start.rewriteIndex, start.rewriteOffset,
            chapters.getOrNull(otherChapter)?.uri,
        )
    } else {
        null
    }
    return if (start.rewritten) other to start else start to other
}

/** Total strip entries (chapter headings + blocks) in [window]. */
internal fun novelStripCount(window: List<NovelLoadedChapter>): Int =
    window.sumOf { 1 + it.blocks.size }

/** How close to the strip's end the next chapter joins: a lookahead of prose blocks. */
internal const val NOVEL_STRIP_LOOKAHEAD = 16

/**
 * Whether [lastVisibleIndex] (the last item the viewport shows) is within [lookahead] items of
 * the strip's end, so the next chapter joins before the reader runs out of text. Judging by the
 * last visible item, not the first: at the bottom of a chapter a whole screen of short blocks is
 * on show, and the top one may still be many blocks from the end.
 */
internal fun novelNearStripEnd(
    window: List<NovelLoadedChapter>,
    lastVisibleIndex: Int,
    lookahead: Int = NOVEL_STRIP_LOOKAHEAD,
): Boolean {
    val count = novelStripCount(window)
    return count > 0 && lastVisibleIndex >= count - 1 - lookahead
}

/** Strip position of a chapter's heading ([blockIndex] < 0) or one of its blocks; -1 if absent. */
internal fun novelStripPositionOf(window: List<NovelLoadedChapter>, chapterIndex: Int, blockIndex: Int): Int {
    var position = 0
    for (loaded in window) {
        if (loaded.chapterIndex == chapterIndex) {
            return if (blockIndex < 0) position else position + 1 + blockIndex
        }
        position += 1 + loaded.blocks.size
    }
    return -1
}

/** (chapter, block) at a strip [position]; block is -1 on a chapter heading. Null past the end. */
internal fun novelStripEntryAt(window: List<NovelLoadedChapter>, position: Int): Pair<Int, Int>? {
    var remaining = position
    for (loaded in window) {
        if (remaining == 0) return loaded.chapterIndex to -1
        if (remaining <= loaded.blocks.size) return loaded.chapterIndex to remaining - 1
        remaining -= 1 + loaded.blocks.size
    }
    return null
}

/** Reading position at a strip [position]: a heading reads as its chapter's first block. */
internal fun novelProgressAt(window: List<NovelLoadedChapter>, position: Int): Pair<Int, Int> {
    val entry = novelStripEntryAt(window, position)
        ?: window.lastOrNull()?.let { it.chapterIndex to it.blocks.lastIndex.coerceAtLeast(0) }
        ?: return 0 to 0
    return if (entry.second < 0) entry.first to 0 else entry
}

/** Roughly how many parsed characters stay cached (about 3 MB of text plus block objects). */
private const val CHAPTER_CACHE_CHARS = 1_500_000

/**
 * Back, the book's title and INDEX. Touch areas are 48dp; the visible title sits on the text's
 * 28dp margin, so the bar lines up with everything under it.
 */
@Composable
private fun ReaderTopBar(
    bookTitle: String,
    onBack: () -> Unit,
    onIndex: () -> Unit,
    indexEnabled: Boolean,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp)
            .padding(start = 4.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clickable(onClick = onBack)
                .semantics {
                    contentDescription = "Back to library"
                    role = Role.Button
                },
            contentAlignment = Alignment.Center,
        ) {
            QuietArrow(direction = ArrowDirection.Left)
        }
        Text(
            text = bookTitle.uppercase(),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Box(
            modifier = Modifier
                .height(48.dp)
                .clickable(enabled = indexEnabled, onClick = onIndex)
                .padding(horizontal = 12.dp)
                .semantics {
                    contentDescription = "Open chapter index"
                    role = Role.Button
                },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "INDEX",
                style = MaterialTheme.typography.labelSmall,
                color = if (indexEnabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                },
            )
        }
    }
}

/** How far through this chapter the reader is: a 2dp line where the text begins. */
@Composable
private fun ChapterRail(percent: () -> Int) {
    LinearProgressIndicator(
        progress = { percent().coerceIn(0, 100) / 100f },
        modifier = Modifier
            .fillMaxWidth()
            .height(2.dp),
        color = MaterialTheme.colorScheme.primary,
        trackColor = MaterialTheme.colorScheme.outlineVariant,
        strokeCap = StrokeCap.Butt,
        gapSize = 0.dp,
        drawStopIndicator = {},
    )
}

@Composable
private fun ChapterOpening(
    chapter: Chapter,
    index: Int,
    total: Int,
) {
    val scheme = MaterialTheme.colorScheme
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .width(18.dp)
                    .height(1.dp)
                    .background(scheme.primary),
            )
            Spacer(Modifier.width(9.dp))
            Micro(
                text = "Chapter ${(index + 1).toString().padStart(2, '0')}",
                accent = true,
            )
        }

        Spacer(Modifier.height(17.dp))

        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = chapter.title,
                color = scheme.onSurface,
                fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.Normal,
                fontSize = 33.sp,
                lineHeight = 40.sp,
                letterSpacing = (-0.7).sp,
            )
            Spacer(Modifier.height(12.dp))
            Micro(
                text = "${(index + 1).toString().padStart(2, '0')} / " +
                    total.toString().padStart(2, '0'),
                color = scheme.onSurfaceVariant.copy(alpha = 0.7f),
            )
        }

        Spacer(Modifier.height(26.dp))
        Ornament()
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun Ornament() {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Hairline(modifier = Modifier.weight(1f))
        Text(
            text = "間",
            color = MaterialTheme.colorScheme.outline,
            fontFamily = FontFamily.SansSerif,
            fontSize = 10.sp,
            letterSpacing = 2.sp,
            modifier = Modifier.padding(horizontal = 10.dp),
        )
        Hairline(modifier = Modifier.weight(1f))
    }
}

/** One 56dp bar: Previous, the chapter number, Next; each pager is a full 48dp target. */
@Composable
private fun ReaderFooter(
    index: Int,
    total: Int,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding(),
    ) {
        Hairline()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                Pager(ArrowDirection.Left, "Prev", arrowFirst = true, enabled = index > 0, onClick = onPrevious)
            }
            Text(
                text = buildAnnotatedString {
                    withStyle(SpanStyle(color = scheme.onSurface, fontWeight = FontWeight.Medium)) {
                        append("%,d".format(index + 1))
                    }
                    withStyle(SpanStyle(color = scheme.onSurfaceVariant)) {
                        append(" / ")
                        append("%,d".format(total))
                    }
                },
                style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.8.sp),
                modifier = Modifier.semantics {
                    contentDescription = "Chapter ${index + 1} of $total"
                },
            )
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                Pager(ArrowDirection.Right, "Next", arrowFirst = false, enabled = index < total - 1, onClick = onNext)
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun Pager(
    direction: ArrowDirection,
    label: String,
    arrowFirst: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val color = if (enabled) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
    }

    Row(
        modifier = Modifier
            .height(48.dp)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (arrowFirst) {
            QuietArrow(direction = direction, color = color)
            Spacer(Modifier.width(8.dp))
        }
        Text(
            text = label.uppercase(),
            style = MaterialTheme.typography.labelSmall,
            color = color,
            fontWeight = FontWeight.Medium,
        )
        if (!arrowFirst) {
            Spacer(Modifier.width(8.dp))
            QuietArrow(direction = direction, color = color)
        }
    }
}

@Composable
private fun ReaderMessage(
    label: String,
    title: String,
    body: String,
    actionLabel: String? = null,
    onAction: () -> Unit = {},
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = ScreenPad, vertical = 48.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Micro(text = label, accent = true)
        Spacer(Modifier.height(14.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = body,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.widthIn(max = 300.dp),
        )
        if (actionLabel != null) {
            Spacer(Modifier.height(20.dp))
            Text(
                text = actionLabel.uppercase(),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .clickable(onClick = onAction)
                    .padding(vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun RewriteTabs(
    chapterNumber: Int,
    chapterPercent: Int?,
    showRewrite: Boolean,
    hasRewrite: Boolean,
    stale: Boolean,
    rewriting: Boolean,
    words: Int,
    status: String?,
    canStart: Boolean,
    onOriginal: () -> Unit,
    onRewritten: () -> Unit,
    onStop: () -> Unit,
    onRewriteAgain: () -> Unit,
    onSettings: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    // Replacing a saved rewrite takes a second tap; the ask resets when the view changes.
    var confirmAgain by remember(showRewrite, hasRewrite, rewriting) { mutableStateOf(false) }
    @Composable
    fun Segment(label: String, selected: Boolean, accent: Boolean, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
        Box(
            modifier = modifier
                .fillMaxHeight()
                .background(if (selected) scheme.onSurface else androidx.compose.ui.graphics.Color.Transparent)
                .clickable(enabled = enabled, onClick = onClick)
                .semantics { role = Role.Tab },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                color = when {
                    selected -> scheme.background
                    !enabled -> scheme.onSurfaceVariant.copy(alpha = 0.4f)
                    accent -> scheme.primary
                    else -> scheme.onSurfaceVariant
                },
            )
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = ScreenPad, end = ScreenPad, top = 4.dp)
            .height(36.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(Modifier.weight(1f).fillMaxHeight().border(1.dp, scheme.outline)) {
            Segment("ORIGINAL", !showRewrite, false, true, Modifier.weight(1f), onOriginal)
            Box(Modifier.width(1.dp).fillMaxHeight().background(scheme.outline))
            Segment(
                label = when {
                    rewriting -> "● ${words}w"
                    hasRewrite -> "REWRITTEN"
                    else -> "✦ REWRITE"
                },
                selected = showRewrite && hasRewrite,
                accent = rewriting || !hasRewrite,
                enabled = rewriting || hasRewrite || canStart,
                modifier = Modifier.weight(1f),
                onClick = onRewritten,
            )
        }
        Box(
            modifier = Modifier
                .size(36.dp)
                .border(1.dp, scheme.outline)
                .clickable(onClick = onSettings)
                .semantics {
                    contentDescription = "Rewrite settings"
                    role = Role.Button
                },
            contentAlignment = Alignment.Center,
        ) {
            Text("⚙", style = MaterialTheme.typography.labelLarge, color = scheme.onSurfaceVariant)
        }
    }
    val place = "CH. %,d".format(chapterNumber) + (chapterPercent?.let { " · $it%" } ?: "")
    val (left, action, onAction) = when {
        rewriting -> Triple(
            listOfNotNull(status, words.takeIf { it > 0 }?.let { "$it words" }).joinToString(" · ")
                .ifEmpty { "Starting the rewrite. You can keep reading." },
            "STOP",
            onStop,
        )
        showRewrite && hasRewrite -> Triple(
            when {
                confirmAgain -> "Replace this rewrite?"
                stale -> "$place · source changed"
                else -> place
            },
            if (confirmAgain) "TAP AGAIN TO REPLACE" else "REWRITE AGAIN",
            {
                if (confirmAgain) {
                    confirmAgain = false
                    onRewriteAgain()
                } else {
                    confirmAgain = true
                }
            },
        )
        else -> Triple(if (stale && hasRewrite) "$place · source changed" else place, null, {})
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ScreenPad)
            .height(32.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = left,
            style = MaterialTheme.typography.labelSmall,
            color = scheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (action != null) {
            val enabled = rewriting || canStart
            Box(
                Modifier
                    .height(32.dp)
                    .clickable(enabled = enabled, onClick = onAction)
                    .padding(start = 12.dp)
                    .semantics { role = Role.Button },
                contentAlignment = Alignment.CenterEnd,
            ) {
                Text(
                    text = action,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium,
                    color = if (enabled) scheme.primary else scheme.onSurfaceVariant.copy(alpha = 0.4f),
                )
            }
        }
    }
}

/** What the rewrite settings sheet needs from disk, read once when it opens. */
private data class SettingsSnapshot(
    val memoryChapters: Int = 0,
    val earlierRead: List<Boolean> = emptyList(),
    val rewritten: Set<Int> = emptySet(),
)
