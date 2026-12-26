package com.swissdark.launcher.core.design

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorProducer
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.swissdark.launcher.core.focus.FocusScreenState
import com.swissdark.launcher.domain.AppArt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

val LocalAppArt = staticCompositionLocalOf<AppArt?> { null }

/** Package name to glyph id, for apps without art. */
val LocalAppGlyph = staticCompositionLocalOf<(String) -> String> { { "apps" } }

/** Icon pack from Launcher settings; "" is the apps' own logos. */
val LocalIconPack = staticCompositionLocalOf { "" }

/** Tile art is decoded once at this size and scaled by the GPU. */
const val TILE_ART_W = 320
const val TILE_ART_H = 180

// ---- text ----

@Composable
fun T(text: String, style: TextStyle, modifier: Modifier = Modifier, color: Color = Swiss.Ink, maxLines: Int = Int.MAX_VALUE, align: TextAlign? = null) {
    val scaled = style.atTypeScale(LocalTypeScale.current)
    BasicText(
        text, modifier, if (align != null) scaled.copy(textAlign = align) else scaled,
        color = { color }, maxLines = maxLines, overflow = TextOverflow.Ellipsis,
    )
}

/** Text whose colour is read in the draw phase. */
@Composable
fun TDraw(text: String, style: TextStyle, color: ColorProducer, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) {
    BasicText(text, modifier, style.atTypeScale(LocalTypeScale.current), color = color, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}

@Composable
fun Glyph(id: String, size: Dp = Glyphs.SIZE, color: Color = Swiss.Ink, modifier: Modifier = Modifier) {
    Image(rememberVectorPainter(Glyphs.get(id)), null, modifier.size(size), colorFilter = ColorFilter.tint(color))
}

/** A glyph whose tint is read in the draw phase. */
@Composable
fun GlyphDraw(id: String, color: ColorProducer, modifier: Modifier = Modifier, size: Dp = Glyphs.SIZE) {
    val painter = rememberVectorPainter(Glyphs.get(id))
    Spacer(
        modifier.size(size).drawBehind {
            with(painter) { draw(this@drawBehind.size, colorFilter = tintOf(color())) }
        },
    )
}

private val InkFilter = ColorFilter.tint(Swiss.Ink)

private fun tintOf(c: Color): ColorFilter = when (c) {
    Swiss.Ink -> InkFilter
    else -> ColorFilter.tint(c)
}

// ---- controls ----

/** A word (and icon) you can press. [on] marks the current choice in a group. */
@Composable
fun TextButton(
    state: FocusScreenState,
    index: Int,
    text: String,
    modifier: Modifier = Modifier,
    glyph: String? = null,
    on: Boolean = false,
    rest: Color = Color.Transparent,
    style: TextStyle = SwissType.Row,
    scrolling: Boolean = false,
) {
    val ink = rememberFocusInk(state, index)
    Row(
        modifier.inkBlock(state, index, scrolling, rest).padding(horizontal = if (text.isEmpty()) 14.dp else 22.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (glyph != null) GlyphDraw(glyph, ink.ink, size = 34.dp)
        if (text.isNotEmpty()) TDraw(text, style, ink.ink, maxLines = 1)
        if (on) GlyphDraw("check", ink.ink, size = 30.dp)
    }
}

/** A full-width line in a list. [content] gets the line's draw-phase colours. */
@Composable
fun ListLine(
    state: FocusScreenState,
    index: Int,
    modifier: Modifier = Modifier,
    scrolling: Boolean = false,
    vertical: Dp = 18.dp,
    content: @Composable RowScope.(FocusInk) -> Unit,
) {
    val ink = rememberFocusInk(state, index)
    Row(
        modifier.fillMaxWidth().inkBlock(state, index, scrolling).padding(horizontal = 22.dp, vertical = vertical),
        verticalAlignment = Alignment.CenterVertically,
    ) { content(ink) }
}

/** How far in: marigold on a faint track. */
@Composable
fun ProgressBar(fraction: Float, modifier: Modifier = Modifier, height: Dp = 8.dp) {
    val f = rememberFill(fraction)
    Spacer(
        modifier.fillMaxWidth().height(height).drawBehind {
            val r = CornerRadius(size.height / 2)
            drawRoundRect(Swiss.Faint, cornerRadius = r)
            if (f.value > 0f) drawRoundRect(Swiss.Marigold, size = Size((size.width * f.value).coerceAtLeast(size.height), size.height), cornerRadius = r)
        },
    )
}

/** Animated 0..1 fill: from 0 on first composition, then from the old value to the new one. */
@Composable
fun rememberFill(target: Float): State<Float> {
    val t = target.coerceIn(0f, 1f)
    val reduce = LocalReduceMotion.current
    val a = remember { Animatable(if (reduce) t else 0f) }
    LaunchedEffect(t) {
        if (reduce) a.snapTo(t) else a.animateTo(t, Motion.rise(Motion.STAGGER * 4))
    }
    return a.asState()
}

// ---- pictures ----

/** Stand-in art for an app without a TV banner: its outline glyph centred on a tile, as in IconTile. */
@Composable
fun AppGlyphArt(glyph: String, modifier: Modifier = Modifier) {
    val painter = rememberVectorPainter(Glyphs.get(glyph))
    Box(
        modifier
            .background(Swiss.Raised)
            .drawBehind {
                val g = size.minDimension * 0.4f
                translate((size.width - g) / 2f, (size.height - g) / 2f) {
                    with(painter) { draw(Size(g, g), colorFilter = InkFilter) }
                }
            },
    )
}

/**
 * An app's 16:9 art: its TV banner, else its logo on its brand colour (see AppArt.tile), else
 * its outline glyph. Cache hits draw on the first frame; misses decode off the main thread and
 * fade in.
 */
@Composable
fun AppTileArt(component: String, glyph: String, modifier: Modifier = Modifier) {
    val art = LocalAppArt.current
    val pack = LocalIconPack.current
    var bmp by remember(component, pack) { mutableStateOf(art?.cachedTile(component, TILE_ART_W, TILE_ART_H, pack)) }
    var missing by remember(component, pack) { mutableStateOf(art == null) }
    val cached = remember(component, pack) { bmp != null }
    if (bmp == null && !missing) {
        LaunchedEffect(component, pack) {
            val b = withContext(Dispatchers.IO) { runCatching { art?.tile(component, TILE_ART_W, TILE_ART_H, pack) }.getOrNull() }
            if (b == null) missing = true else bmp = b
        }
    }
    val b = bmp
    when {
        b != null -> {
            val img = remember(b) { b.asImageBitmap() }
            val fade = rememberArrival(if (cached) Unit else b)
            Image(
                img, null,
                modifier.background(Swiss.Raised).graphicsLayer { alpha = if (cached) 1f else fade.value },
                contentScale = ContentScale.Crop,
                // Crop from the TOP: posters shown in 16:9 boxes otherwise lose the head.
                alignment = Alignment.TopCenter,
            )
        }
        missing -> AppGlyphArt(glyph, modifier)
        else -> Box(modifier.background(Swiss.Raised))
    }
}

/** An app's art with its name under it. */
@Composable
fun AppTile(
    state: FocusScreenState,
    index: Int,
    row: IntRange,
    component: String,
    glyph: String,
    label: String,
    modifier: Modifier = Modifier,
    scrolling: Boolean = false,
) {
    val lift = remember(state, index) { state.fractionState(index) }
    Column(modifier) {
        AppTileArt(component, glyph, Modifier.fillMaxWidth().aspectRatio(16f / 9f).pickUp(state, index, row, scrolling = scrolling))
        // The name makes room for the lifted tile.
        T(label, SwissType.Name, Modifier.padding(top = 14.dp).graphicsLayer { translationY = 12f * lift.value }, maxLines = 1)
    }
}

/** Artwork from a URL, a local file, or an app banner ("banner:<package>"). */
@Composable
fun Art(key: String?, width: Int, height: Int, modifier: Modifier = Modifier) {
    when {
        key == null -> Box(modifier.background(Swiss.Raised))
        key.startsWith("banner:") -> {
            val art = LocalAppArt.current
            val pkg = key.removePrefix("banner:")
            val bmp = remember(pkg, width, height) { art?.banner(pkg, width, height)?.asImageBitmap() }
            if (bmp != null) Image(bmp, null, modifier.background(Swiss.Raised), contentScale = ContentScale.Crop, alignment = Alignment.TopCenter)
            else AppGlyphArt(LocalAppGlyph.current(pkg), modifier)
        }
        else -> {
            val ctx = LocalContext.current
            val reduce = LocalReduceMotion.current
            val req = remember(key, width, height, reduce) {
                // Network art fades in when it arrives; memory-cache hits draw at once (Coil skips the fade).
                ImageRequest.Builder(ctx).data(key).size(width, height).crossfade(if (reduce) 0 else 240).build()
            }
            AsyncImage(req, null, modifier.background(Swiss.Raised), contentScale = ContentScale.Crop, alignment = Alignment.TopCenter)
        }
    }
}

@Composable
fun HSpace(w: Dp) = Spacer(Modifier.width(w))

@Composable
fun VSpace(h: Dp) = Spacer(Modifier.height(h))

// ---- time ----

/** Current time, updated on each minute boundary. */
@Composable
fun rememberMinute(): State<LocalDateTime> {
    val now = remember { mutableStateOf(LocalDateTime.now()) }
    LaunchedEffect(Unit) {
        while (true) {
            val t = LocalDateTime.now()
            now.value = t
            delay(((60 - t.second) * 1000L - t.nano / 1_000_000).coerceAtLeast(200))
        }
    }
    return now
}

object Fmt {
    val clock: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    val day: DateTimeFormatter = DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.UK)
}
