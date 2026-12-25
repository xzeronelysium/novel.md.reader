package com.mdreader.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import com.mdreader.data.comics.ComicCache
import com.mdreader.data.comics.ComicSource
import com.mdreader.data.comics.aspectRatioOf

/**
 * One page of a webtoon: full width, its own height from the first frame. Mihon's page view
 * reserves the image's aspect ratio (bounds are known long before pixels decode), so a page
 * finishing its download or decode never grows the strip under the reader's eyes — only the
 * brief window before its bytes arrive uses the plain placeholder height, and the reader's
 * sequential preload means that window has usually closed before the page scrolls into view.
 * A tap toggles the reader's chrome; a double-tap hands the page to the zoom overlay.
 */
@Composable
fun ComicPage(
    source: ComicSource,
    url: String,
    modifier: Modifier = Modifier,
    onTap: () -> Unit = {},
    onDoubleTap: () -> Unit = {},
) {
    val context = LocalContext.current.applicationContext
    var image by remember(url) { mutableStateOf<ImageBitmap?>(null) }
    // Height over width, once known; the box keeps exactly this ratio in both states below.
    var aspect by remember(url) { mutableStateOf<Float?>(null) }
    var loadError by remember(url) { mutableStateOf(false) }
    var attempt by remember(url) { mutableIntStateOf(0) }
    LaunchedEffect(url, attempt) {
        loadError = false
        if (aspect == null) aspect = ComicCache.cachedAspectRatio(context, url)
        val loaded = try {
            ComicCache.bitmap(context, source, url, maxWidth = 1440, force = attempt > 0) { ratio ->
                aspect = ratio
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // A failed load is a tappable error (Mihon's ReaderPageError), never a spinner forever.
            loadError = true
            null
        }
        image = loaded
        // Joining another caller's flight skips the callback; the bitmap carries the ratio.
        if (aspect == null) loaded?.let { aspect = aspectRatioOf(it.width, it.height) }
    }
    val ratio = aspect
    Box(
        modifier = modifier
            .fillMaxWidth()
            .then(if (ratio != null) Modifier.aspectRatio(1f / ratio) else Modifier.height(280.dp))
            .pointerInput(url) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = { onDoubleTap() },
                )
            }
            .background(ComicSkin.Panel),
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
                color = ComicSkin.Sub,
                strokeWidth = 1.5.dp,
            )
        } else {
            Image(
                bitmap = bitmap,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.FillWidth,
                // The strip decodes wider than the screen; the shrink to fit reads clean.
                filterQuality = FilterQuality.High,
            )
        }
    }
}
