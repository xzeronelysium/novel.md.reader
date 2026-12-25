package com.mdreader.ui

import android.content.ClipboardManager
import android.content.Context
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.widget.ImageView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mdreader.data.AccountStore
import com.mdreader.data.comments.CommentEntry
import com.mdreader.data.comments.CommentImage
import com.mdreader.data.comments.CommentTarget
import com.mdreader.data.comments.CommentsException
import com.mdreader.data.comments.CommentsRepository
import com.mdreader.data.comics.ComicException
import com.mdreader.data.comics.decodeSampled
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** An open comment thread: its target, and the skin it was opened from. */
data class CommentsUiState(val target: CommentTarget, val dark: Boolean)

private data class CommentPalette(
    val bg: Color,
    val ink: Color,
    val sub: Color,
    val accent: Color,
    val line: Color,
    val field: Color,
)

/**
 * One comment thread — a series, a novel, or a single chapter — in the skin it was opened
 * from. Reading is public where the site allows it; posting needs the source connected
 * (the composer becomes a login prompt, which opens the accounts sheet).
 */
@Composable
fun CommentsScreen(
    state: CommentsUiState,
    repository: CommentsRepository,
    onBack: () -> Unit,
    onOpenAccount: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val palette = if (state.dark) {
        CommentPalette(
            bg = ComicSkin.Stage,
            ink = ComicSkin.Ink,
            sub = ComicSkin.Sub,
            accent = ComicSkin.Accent,
            line = ComicSkin.Line,
            field = ComicSkin.Panel,
        )
    } else {
        CommentPalette(
            bg = scheme.background,
            ink = scheme.onSurface,
            sub = scheme.onSurfaceVariant,
            accent = scheme.primary,
            line = scheme.outlineVariant,
            field = scheme.surfaceContainer,
        )
    }
    val target = state.target
    androidx.activity.compose.BackHandler { onBack() }
    val scope = rememberCoroutineScope()
    var entries by remember(target) { mutableStateOf<List<CommentEntry>>(emptyList()) }
    var page by remember(target) { mutableIntStateOf(1) }
    var hasNext by remember(target) { mutableStateOf(false) }
    var loading by remember(target) { mutableStateOf(true) }
    var loadingMore by remember(target) { mutableStateOf(false) }
    var error by remember(target) { mutableStateOf<String?>(null) }
    var reloadTick by remember(target) { mutableIntStateOf(0) }

    suspend fun loadPage(next: Int, append: Boolean) {
        if (append) {
            if (loadingMore) return
            loadingMore = true
        }
        try {
            val result = repository.loadComments(target, next)
            val known = entries.map { it.id }.toSet()
            entries = if (append) entries + result.entries.filter { it.id !in known }
            else result.entries
            page = next
            hasNext = result.hasNext
            error = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!append) error = commentError(e)
        } finally {
            if (append) loadingMore = false
        }
    }

    LaunchedEffect(target, reloadTick) {
        entries = emptyList()
        page = 1
        hasNext = false
        loading = true
        error = null
        loadPage(1, append = false)
        loading = false
    }

    val listState = rememberLazyListState()
    val rows = remember(entries) { flattenComments(entries) }
    val nearEnd by remember(listState) {
        derivedStateOf {
            val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()
            last != null && last.index >= listState.layoutInfo.totalItemsCount - 9
        }
    }
    // In the screen's own scope, like the browse grid: a scroll wiggle must not kill a load.
    LaunchedEffect(nearEnd, entries.size, reloadTick) {
        if (nearEnd && hasNext && !loading && !loadingMore && entries.isNotEmpty()) {
            scope.launch { loadPage(page + 1, append = true) }
        }
    }

    val account = repository.account(target.sourceId)

    var draft by remember(target) { mutableStateOf("") }
    var replyTarget by remember(target) { mutableStateOf<CommentEntry?>(null) }
    var spoilerOn by remember(target) { mutableStateOf(false) }
    var posting by remember(target) { mutableStateOf(false) }
    var postError by remember(target) { mutableStateOf<String?>(null) }
    var attachment by remember(target) { mutableStateOf<CommentImage?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg)
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = ScreenPad, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (state.dark) {
                ComicBackArrow(onBack)
            } else {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clickable(onClick = onBack)
                        .semantics { contentDescription = "Back"; role = Role.Button },
                    contentAlignment = Alignment.Center,
                ) {
                    QuietArrow(direction = ArrowDirection.Left, color = palette.ink)
                }
            }
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Comments",
                    style = MaterialTheme.typography.titleLarge,
                    color = palette.ink,
                )
                if (target.label.isNotEmpty()) {
                    Spacer(Modifier.height(3.dp))
                    Micro(text = target.label, color = palette.sub, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        Hairline(color = palette.line)

        Box(modifier = Modifier.weight(1f)) {
            when {
                loading && entries.isEmpty() -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        color = palette.accent,
                        strokeWidth = 1.5.dp,
                    )
                }

                error != null -> Column(
                    modifier = Modifier.padding(horizontal = ScreenPad, vertical = 32.dp),
                ) {
                    Text(
                        text = error!!,
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.sub,
                    )
                    Spacer(Modifier.height(12.dp))
                    Micro(
                        text = "Tap to retry",
                        accent = true,
                        color = palette.accent,
                        modifier = Modifier
                            .clickable { reloadTick++ }
                            .padding(vertical = 4.dp)
                            .semantics {
                                contentDescription = "Retry loading comments"
                                role = Role.Button
                            },
                    )
                }

                entries.isEmpty() -> Text(
                    text = "No comments yet. Be the first to leave one.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.sub,
                    modifier = Modifier.padding(horizontal = ScreenPad, vertical = 32.dp),
                )

                else -> LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(vertical = 8.dp),
                ) {
                    items(rows, key = { "${it.entry.id}:${it.depth}" }) { row ->
                        CommentRow(
                            entry = row.entry,
                            depth = row.depth,
                            palette = palette,
                            onReply = if (account != null) {
                                { replyTarget = row.entry }
                            } else {
                                null
                            },
                        )
                    }
                    if (loadingMore) {
                        item(key = "more") {
                            Box(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    color = palette.accent,
                                    strokeWidth = 1.5.dp,
                                )
                            }
                        }
                    }
                }
            }
        }

        Hairline(color = palette.line)
        if (account == null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = ScreenPad, vertical = 18.dp),
                contentAlignment = Alignment.Center,
            ) {
                Micro(
                    text = "Log in to comment",
                    accent = true,
                    color = palette.accent,
                    modifier = Modifier
                        .clickable(onClick = onOpenAccount)
                        .padding(8.dp)
                        .semantics {
                            contentDescription = "Log in to comment"
                            role = Role.Button
                        },
                )
            }
        } else {
            CommentComposer(
                palette = palette,
                draft = draft,
                onDraft = { draft = it },
                replyTo = replyTarget,
                onClearReply = { replyTarget = null },
                spoilerOn = spoilerOn,
                onToggleSpoiler = { spoilerOn = !spoilerOn },
                onPost = { text, spoiler, image ->
                    scope.launch {
                        posting = true
                        postError = null
                        try {
                            repository.postComment(target, text, spoiler, replyTarget?.id, image)
                            draft = ""
                            attachment = null
                            replyTarget = null
                            spoilerOn = false
                            reloadTick++
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            postError = commentError(e)
                        } finally {
                            posting = false
                        }
                    }
                },
                posting = posting,
                postError = postError,
                canAttach = target.sourceId == AccountStore.SOURCE_ASURA,
                attachment = attachment,
                onAttachment = { attachment = it },
            )
        }
    }
}

@Composable
private fun CommentComposer(
    palette: CommentPalette,
    draft: String,
    onDraft: (String) -> Unit,
    replyTo: CommentEntry?,
    onClearReply: () -> Unit,
    spoilerOn: Boolean,
    onToggleSpoiler: () -> Unit,
    onPost: (text: String, spoiler: Boolean, image: CommentImage?) -> Unit,
    posting: Boolean,
    postError: String?,
    canAttach: Boolean,
    attachment: CommentImage?,
    onAttachment: (CommentImage?) -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var attachError by remember { mutableStateOf<String?>(null) }
    // A GIF or picture copied from the keyboard lands on the clipboard; offer it when it is there.
    var clipboardUri by remember { mutableStateOf<Uri?>(null) }
    LaunchedEffect(canAttach, attachment) {
        clipboardUri = if (canAttach && attachment == null) clipboardImageUri(context) else null
    }

    suspend fun attachFrom(uri: Uri) {
        readCommentImage(context, uri).fold(
            onSuccess = { created ->
                onAttachment(created)
                attachError = null
            },
            onFailure = { attachError = it.message },
        )
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) scope.launch { attachFrom(uri) }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.bg)
            .navigationBarsPadding()
            .padding(horizontal = ScreenPad, vertical = 12.dp),
    ) {
        if (replyTo != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Micro(text = "Replying to ${replyTo.author}", color = palette.accent)
                Spacer(Modifier.width(10.dp))
                Micro(
                    text = "Cancel",
                    color = palette.sub,
                    modifier = Modifier
                        .clickable(onClick = onClearReply)
                        .padding(6.dp)
                        .semantics {
                            contentDescription = "Cancel reply"
                            role = Role.Button
                        },
                )
            }
            Spacer(Modifier.height(8.dp))
        }
        if (canAttach && attachment != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(bottom = 8.dp),
            ) {
                AnimatedImageBytes(
                    bytes = attachment.bytes,
                    modifier = Modifier.size(72.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp)),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = attachment.fileName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.sub,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Micro(
                    text = "Remove",
                    accent = true,
                    color = palette.accent,
                    modifier = Modifier
                        .clickable { onAttachment(null) }
                        .padding(6.dp)
                        .semantics {
                            contentDescription = "Remove attached image"
                            role = Role.Button
                        },
                )
            }
        }
        val offered = clipboardUri
        if (canAttach && attachment == null && offered != null) {
            Micro(
                text = "Clipboard image found · Add",
                accent = true,
                color = palette.accent,
                modifier = Modifier
                    .clickable { scope.launch { attachFrom(offered) } }
                    .padding(bottom = 8.dp, top = 2.dp)
                    .semantics {
                        contentDescription = "Add the image from the clipboard"
                        role = Role.Button
                    },
            )
        }
        if (attachError != null) {
            Text(
                text = attachError!!,
                style = MaterialTheme.typography.bodyMedium,
                color = palette.accent,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }
        Row(verticalAlignment = Alignment.Bottom) {
            BasicTextField(
                value = draft,
                onValueChange = onDraft,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = palette.ink),
                cursorBrush = SolidColor(palette.accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default),
                modifier = Modifier
                    .weight(1f)
                    .background(palette.field)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                decorationBox = { field ->
                    Box {
                        if (draft.isEmpty()) {
                            Text(
                                text = "Write a comment…",
                                style = MaterialTheme.typography.bodyLarge,
                                color = palette.sub.copy(alpha = 0.75f),
                            )
                        }
                        field()
                    }
                },
            )
            Spacer(Modifier.width(10.dp))
            Box(
                modifier = Modifier
                    .border(1.dp, palette.accent)
                    .clickable(enabled = !posting && (draft.isNotBlank() || attachment != null)) {
                        onPost(draft.trim(), spoilerOn, attachment)
                    }
                    .padding(horizontal = 14.dp, vertical = 12.dp)
                    .semantics {
                        contentDescription = "Post comment"
                        role = Role.Button
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (posting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        color = palette.accent,
                        strokeWidth = 1.5.dp,
                    )
                } else {
                    Micro(
                        text = "Post",
                        accent = true,
                        color = palette.accent,
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Micro(
                text = if (spoilerOn) "Spoiler · on" else "Spoiler · off",
                accent = spoilerOn,
                color = if (spoilerOn) palette.accent else palette.sub,
                modifier = Modifier
                    .clickable(onClick = onToggleSpoiler)
                    .padding(6.dp)
                    .semantics {
                        contentDescription = "Toggle spoiler marking"
                        role = Role.Checkbox
                    },
            )
            if (canAttach) {
                Spacer(Modifier.width(6.dp))
                Micro(
                    text = if (attachment != null) "Image · on" else "Image",
                    accent = attachment != null,
                    color = if (attachment != null) palette.accent else palette.sub,
                    modifier = Modifier
                        .clickable(enabled = !posting) { picker.launch("image/*") }
                        .padding(6.dp)
                        .semantics {
                            contentDescription = "Attach an image or GIF"
                            role = Role.Button
                        },
                )
            }
            Spacer(Modifier.weight(1f))
            if (postError != null) {
                Text(
                    text = postError,
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.accent,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/** Asura's comment-image cap, matching the site's own upload dialog. */
private const val MAX_COMMENT_IMAGE_BYTES = 2 * 1024 * 1024

private fun ByteArray.isGifBytes(): Boolean =
    size >= 4 && this[0] == 'G'.code.toByte() && this[1] == 'I'.code.toByte() &&
        this[2] == 'F'.code.toByte() && this[3] == '8'.code.toByte()

/** The clipboard's image, when the keyboard (or anything else) last copied one there. */
private fun clipboardImageUri(context: Context): Uri? {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return null
    val clip = clipboard.primaryClip ?: return null
    for (i in 0 until clip.itemCount) {
        val uri = clip.getItemAt(i).uri ?: continue
        val type = runCatching { context.contentResolver.getType(uri) }.getOrNull()
        if (type?.startsWith("image/") == true) return uri
    }
    return null
}

/** Reads a picked or copied image into a [CommentImage], enforcing the site's 2 MB cap. */
private suspend fun readCommentImage(context: Context, uri: Uri): Result<CommentImage> =
    withContext(Dispatchers.IO) {
        runCatching {
            val resolver = context.contentResolver
            var name = "image"
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() }?.let { name = it }
            }
            val mime = resolver.getType(uri)?.lowercase() ?: when (name.substringAfterLast('.', "").lowercase()) {
                "gif" -> "image/gif"
                "png" -> "image/png"
                "webp" -> "image/webp"
                else -> "image/jpeg"
            }
            if (!mime.startsWith("image/")) throw IllegalArgumentException("That isn't an image.")
            val stream = resolver.openInputStream(uri)
                ?: throw IllegalArgumentException("Couldn't read that image.")
            val bytes = stream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_COMMENT_IMAGE_BYTES) {
                        throw IllegalArgumentException("Images are limited to 2 MB on Asura.")
                    }
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
            if (bytes.isEmpty()) throw IllegalArgumentException("That image came back empty.")
            CommentImage(bytes, mime, name)
        }
    }

/**
 * An image that may be an animated GIF: GIF bytes animate (API 28+ `AnimatedImageDrawable`,
 * looping), anything else is a still decoded to fit. Used for the composer's attachment
 * preview and for media in the thread, so a GIF from the keyboard moves in both places.
 */
@Composable
private fun AnimatedImageBytes(bytes: ByteArray, modifier: Modifier = Modifier) {
    val image = remember(bytes) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && bytes.isGifBytes()) {
            runCatching {
                (ImageDecoder.decodeDrawable(ImageDecoder.createSource(bytes)) as? AnimatedImageDrawable)
                    ?.apply {
                        repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                        start()
                    }
            }.getOrNull()
        } else {
            null
        }
    }
    if (image != null) {
        DisposableEffect(image) { onDispose { image.stop() } }
        AndroidView(
            factory = { context ->
                ImageView(context).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setImageDrawable(image)
                }
            },
            modifier = modifier,
        )
    } else {
        var still by remember(bytes) { mutableStateOf<ImageBitmap?>(null) }
        LaunchedEffect(bytes) {
            still = withContext(Dispatchers.IO) { decodeSampled(bytes, 720, guardHuge = false) }
                ?.asImageBitmap()
        }
        still?.let { bitmap ->
            Image(
                bitmap = bitmap,
                contentDescription = null,
                contentScale = ContentScale.FillWidth,
                modifier = modifier,
            )
        }
    }
}

private data class CommentRowData(val entry: CommentEntry, val depth: Int)

private fun flattenComments(entries: List<CommentEntry>): List<CommentRowData> {
    val out = mutableListOf<CommentRowData>()
    fun walk(entry: CommentEntry, depth: Int) {
        out += CommentRowData(entry, depth)
        entry.replies.forEach { walk(it, depth + 1) }
    }
    entries.forEach { walk(it, 0) }
    return out
}

@Composable
private fun CommentRow(
    entry: CommentEntry,
    depth: Int,
    palette: CommentPalette,
    onReply: (() -> Unit)?,
) {
    var revealed by remember(entry.id) { mutableStateOf(!entry.spoiler) }
    val avatar = rememberCover(entry.avatarUrl)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = ScreenPad + (depth.coerceAtMost(3) * 18).dp,
                end = ScreenPad,
                top = 12.dp,
                bottom = 12.dp,
            ),
    ) {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(CircleShape)
                .background(palette.field),
            contentAlignment = Alignment.Center,
        ) {
            if (avatar != null) {
                Image(
                    bitmap = avatar,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Text(
                    text = entry.author.take(1).uppercase(),
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.sub,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = entry.author,
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.ink,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(10.dp))
                Micro(text = entry.createdLabel, color = palette.sub, maxLines = 1)
            }
            Spacer(Modifier.height(5.dp))
            if (!revealed) {
                Text(
                    text = "Spoiler — tap to reveal",
                    style = MaterialTheme.typography.bodyMedium.copy(fontStyle = FontStyle.Italic),
                    color = palette.accent,
                    modifier = Modifier
                        .clickable { revealed = true }
                        .semantics {
                            contentDescription = "Reveal spoiler comment by ${entry.author}"
                            role = Role.Button
                        },
                )
            } else {
                Text(
                    text = entry.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.ink,
                )
            }
            entry.mediaUrls.forEach { url ->
                val gifBytes = rememberCoverBytes(url)
                val still = rememberCover(url)
                val bytes = gifBytes
                if (bytes != null && bytes.isGifBytes()) {
                    Spacer(Modifier.height(8.dp))
                    AnimatedImageBytes(
                        bytes = bytes,
                        modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp),
                    )
                } else if (still != null) {
                    Spacer(Modifier.height(8.dp))
                    Image(
                        bitmap = still,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 180.dp),
                    )
                }
            }
            Spacer(Modifier.height(7.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (entry.upvotes > 0 || entry.downvotes > 0) {
                    Micro(
                        text = "▲ ${entry.upvotes} · ▼ ${entry.downvotes}",
                        color = palette.sub,
                    )
                    Spacer(Modifier.width(14.dp))
                }
                if (onReply != null) {
                    Micro(
                        text = "Reply",
                        accent = true,
                        color = palette.accent,
                        modifier = Modifier
                            .clickable(onClick = onReply)
                            .padding(4.dp)
                            .semantics {
                                contentDescription = "Reply to ${entry.author}"
                                role = Role.Button
                            },
                    )
                }
            }
        }
    }
}

/** Which screen edge a reader drawer slides in from. */
enum class DrawerSide { LEFT, RIGHT }

/**
 * A reader side drawer: a scrim and a panel sliding in from one edge over the pages.
 * Dismiss by tapping the scrim; the exit slide mirrors the entrance.
 */
@Composable
fun SideDrawer(
    visible: Boolean,
    side: DrawerSide,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    if (visible) {
        androidx.activity.compose.BackHandler { onDismiss() }
    }
    Box(modifier = Modifier.fillMaxSize()) {
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(180)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.45f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onDismiss,
                    ),
            )
        }
        AnimatedVisibility(
            visible = visible,
            enter = slideInHorizontally(
                initialOffsetX = { if (side == DrawerSide.LEFT) -it else it },
                animationSpec = tween(260),
            ) + fadeIn(tween(200)),
            exit = slideOutHorizontally(
                targetOffsetX = { if (side == DrawerSide.LEFT) -it else it },
                animationSpec = tween(220),
            ) + fadeOut(tween(180)),
            modifier = Modifier.align(
                if (side == DrawerSide.LEFT) Alignment.CenterStart else Alignment.CenterEnd,
            ),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(0.88f)
                    .widthIn(max = 400.dp),
            ) {
                content()
            }
        }
    }
}

/** The comments drawer: the thread panel, sliding in from the right. */
@Composable
fun CommentsDrawer(
    visible: Boolean,
    target: CommentTarget,
    dark: Boolean,
    repository: CommentsRepository,
    onDismiss: () -> Unit,
    onOpenAccount: () -> Unit,
) {
    SideDrawer(visible = visible, side = DrawerSide.RIGHT, onDismiss = onDismiss) {
        CommentsScreen(
            state = CommentsUiState(target = target, dark = dark),
            repository = repository,
            onBack = onDismiss,
            onOpenAccount = onOpenAccount,
        )
    }
}

/**
 * A reader edge tab: a slim vertical pill riding one screen edge, its label turned sideways.
 * Always there (even with the chrome hidden) — it is the way in. [left] mirrors it to the
 * opposite edge: the turn and the recentring offset flip with it.
 */
@Composable
fun ReaderEdgeTab(
    label: String,
    dark: Boolean,
    left: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val bg = if (dark) ComicSkin.Stage.copy(alpha = 0.88f) else scheme.surface.copy(alpha = 0.94f)
    val borderColor = if (dark) ComicSkin.LineSoft else scheme.onSurface
    val labelColor = if (dark) ComicSkin.Ink else scheme.onSurface
    // Laid out as a horizontal pill, then turned: rotating after layout keeps the label's
    // own 118dp from being coerced by the 34dp the rotated visual occupies on screen.
    // The +46dp nudge recentres it so the turned visual hugs the right edge exactly.
    Box(
        modifier = modifier
            .offset(x = if (left) (-46).dp else 46.dp)
            .graphicsLayer { rotationZ = if (left) 90f else -90f }
            .width(126.dp)
            .height(34.dp)
            .background(bg)
            .border(1.dp, borderColor)
            .clickable(onClick = onClick)
            .semantics {
                contentDescription = "Open $label"
                role = Role.Button
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 5.dp)
                .width(18.dp)
                .height(2.dp)
                .background(if (dark) ComicSkin.Accent else scheme.primary),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = labelColor,
            maxLines = 1,
        )
    }
}

private fun commentError(e: Exception): String = when (e) {
    is CommentsException -> e.message ?: "Something went wrong."
    is ComicException -> e.message ?: "Couldn't reach the site."
    else -> e.message ?: "Something went wrong."
}
