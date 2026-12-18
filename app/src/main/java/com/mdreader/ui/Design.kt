package com.mdreader.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import java.util.Locale

/** The one horizontal margin every screen shares. */
val ScreenPad = 28.dp

/** The name the app shows itself by: the launcher label (strings.xml) and every header. */
const val AppBrand = "THE READER"

/*
 * Kuro: the comic skin. Novels live on warm paper with hairlines; comics live
 * on an always-black stage whatever the system theme says — artwork first,
 * paper-white ink, vermilion issue numbers, no light mode.
 */
object ComicSkin {
    /** The poster page and sheets. */
    val Stage = Color(0xFF0D0D0F)

    /** The reader's deeper black, so pages read edge-to-edge. */
    val PageStage = Color(0xFF000000)

    /** Loading placeholders and empty poster backs. */
    val Panel = Color(0xFF131316)

    /** Paper-white text, the inverse of the novel's ink. */
    val Ink = Color(0xFFF2EFE8)

    /** Quiet metadata on black. */
    val Sub = Color(0xFF8E8B85)

    /** The dark-theme vermilion, bright enough for a black stage. */
    val Accent = Color(0xFFE05A44)

    /** Hairline on black. */
    val Line = Color(0xFF242427)

    /** Chip and outline borders on black. */
    val LineSoft = Color(0x59FFFFFF)
}

/**
 * The system bars for a comic screen: black stage in both themes, so the status and navigation
 * icons read as paper while it shows, and hand the appearance back to the theme on leave.
 */
@Composable
fun ComicSystemBars() {
    val view = LocalView.current
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    DisposableEffect(view, context, dark) {
        val window = context.findActivity()?.window
        if (window != null) {
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = false
            controller.isAppearanceLightNavigationBars = false
            onDispose {
                controller.isAppearanceLightStatusBars = !dark
                controller.isAppearanceLightNavigationBars = !dark
            }
        } else {
            onDispose { }
        }
    }
}

/**
 * The comic reader's bars: hidden entirely so the artwork runs edge to edge, returning only as
 * a transient swipe from the screen's edge (the immersive mode every reader uses). Leaving the
 * reader shows the system bars again, with their theme-correct appearance restored.
 */
@Composable
fun ImmersiveComicSystemBars() {
    val view = LocalView.current
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    DisposableEffect(view, context, dark) {
        val window = context.findActivity()?.window
        if (window != null) {
            val controller = WindowCompat.getInsetsController(window, view)
            controller.systemBarsBehavior =
                androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.isAppearanceLightStatusBars = false
            controller.isAppearanceLightNavigationBars = false
            controller.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            onDispose {
                controller.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                controller.isAppearanceLightStatusBars = !dark
                controller.isAppearanceLightNavigationBars = !dark
            }
        } else {
            onDispose { }
        }
    }
}

/** The activity behind this context, whatever wrappers Compose wrapped it in. */
internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** Small uppercase metadata, the Swiss label of the layout. */
@Composable
fun Micro(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    accent: Boolean = false,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
) {
    Text(
        text = text.uppercase(Locale.ROOT),
        style = MaterialTheme.typography.labelMedium,
        color = if (accent) MaterialTheme.colorScheme.primary else color,
        modifier = modifier,
        maxLines = maxLines,
        overflow = overflow,
    )
}

/** The site's score and vote count in one quiet line: `4.6 / 5 · 1,940 votes`, score in the accent. */
@Composable
fun RatingLine(rating: String, votes: Int) {
    val count = if (votes == 1) "1 vote" else "%,d votes".format(votes)
    Row(
        modifier = Modifier.semantics(mergeDescendants = true) {
            contentDescription = "Rated $rating out of 5, $count"
        },
    ) {
        Micro(text = rating, accent = true)
        Micro(text = " / 5 · $count")
    }
}

/** A search hit's line under its title: the score in the accent colour, then type and genres. */
@Composable
fun HitMeta(rating: String, meta: String) {
    if (rating.isEmpty() && meta.isEmpty()) return
    Row {
        if (rating.isNotEmpty()) Micro(text = rating, accent = true)
        if (meta.isNotEmpty()) Micro(text = if (rating.isEmpty()) meta else " · $meta")
    }
}

@Composable
fun Hairline(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.outlineVariant,
) {
    HorizontalDivider(
        modifier = modifier,
        thickness = 1.dp,
        color = color,
    )
}

@Composable
fun SealDot(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
) {
    Box(
        modifier = modifier
            .size(7.dp)
            .background(color),
    )
}

enum class ArrowDirection { Left, Right }

/** Platform back and forward icons. They mirror in right-to-left layouts. */
@Composable
fun QuietArrow(
    direction: ArrowDirection,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface,
) {
    Icon(
        imageVector = if (direction == ArrowDirection.Left) {
            Icons.AutoMirrored.Filled.ArrowBack
        } else {
            Icons.AutoMirrored.Filled.ArrowForward
        },
        contentDescription = null,
        modifier = modifier.size(22.dp),
        tint = color,
    )
}

/** Back arrow in the comic skin's paper-white ink, for the always-black comic screens. */
@Composable
internal fun ComicBackArrow(onBack: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .size(40.dp)
            .clickable(onClick = onBack)
            .semantics {
                contentDescription = "Back"
                role = Role.Button
            },
        contentAlignment = Alignment.Center,
    ) {
        QuietArrow(direction = ArrowDirection.Left, color = ComicSkin.Ink)
    }
}

@Composable
fun SearchGlyph(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    Icon(
        imageVector = Icons.Filled.Search,
        contentDescription = null,
        modifier = modifier.size(20.dp),
        tint = color,
    )
}
