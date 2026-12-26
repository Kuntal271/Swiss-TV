package com.swissdark.launcher.feature.search

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.swissdark.launcher.core.design.LocalReduceMotion
import com.swissdark.launcher.core.design.Motion
import com.swissdark.launcher.core.design.Swiss
import com.swissdark.launcher.core.design.SwissType
import com.swissdark.launcher.core.design.T
import com.swissdark.launcher.core.design.dealt
import com.swissdark.launcher.core.design.pickUp
import com.swissdark.launcher.core.design.rememberArrival
import com.swissdark.launcher.core.focus.FocusScreenState
import com.swissdark.launcher.domain.Availability
import com.swissdark.launcher.domain.Kind
import com.swissdark.launcher.domain.SearchHit
import kotlin.math.min

/** Where to watch it for nothing extra: on a plan you pay for, else free. */
internal fun List<Availability>?.mine(): Availability? =
    this?.firstOrNull { it.inMyPlan && it.kind == Kind.STREAM } ?: this?.firstOrNull { it.kind == Kind.FREE || it.kind == Kind.ADS }

/** "On Prime Video", and whether that costs nothing extra. Empty when not known. */
internal fun SearchHit.Title.serviceLine(tmdbMode: Boolean): Pair<String, Boolean> {
    val all = availability ?: return "" to false
    all.mine()?.let { return (if (it.kind == Kind.STREAM) "On " else "Free on ") + it.providerName to true }
    val paid = all.firstOrNull { it.kind == Kind.RENT } ?: all.firstOrNull { it.kind == Kind.BUY }
    return when {
        paid != null -> (if (paid.kind == Kind.RENT) "Rent on " else "Buy on ") + paid.providerName
        tmdbMode -> "Not in your plans"
        else -> all.firstOrNull()?.let { "On " + it.providerName }.orEmpty()
    } to false
}

/** A title you can pick up: its poster, its name and where it is. */
@Composable
internal fun TitleTile(
    focus: FocusScreenState,
    index: Int,
    row: IntRange,
    title: SearchHit.Title,
    tmdbMode: Boolean,
    width: Dp,
    nameLines: Int = 2,
    serviceLines: Int = 1,
    nameStyle: TextStyle = SwissType.Name,
    showKind: Boolean = false,
    scrolling: Boolean = false,
) {
    val lift = remember(focus, index) { focus.fractionState(index) }
    Column(Modifier.width(width)) {
        Poster(title, width, Modifier.fillMaxWidth().aspectRatio(2f / 3f).pickUp(focus, index, row, grow = 0.08f, scrolling = scrolling))
        Column(Modifier.padding(top = 14.dp).graphicsLayer { translationY = size.width * 0.09f * lift.value }) {
            T(title.ref.name, nameStyle, maxLines = nameLines)
            val (service, mine) = title.serviceLine(tmdbMode)
            val kind = title.meta.replace(" · ", ", ")
            if (showKind || service.isEmpty()) T(kind, SwissType.Small, color = Swiss.Muted, maxLines = 1)
            if (service.isNotEmpty()) T(service, SwissType.Small, color = if (mine) Swiss.Ink else Swiss.Muted, maxLines = serviceLines)
        }
    }
}

/** A title without a picture gets its name set as one. */
@Composable
private fun Poster(title: SearchHit.Title, width: Dp, modifier: Modifier) {
    val url = title.posterUrl ?: title.backdropUrl
    var failed by remember(url) { mutableStateOf(url == null) }
    Box(modifier.background(Swiss.Raised)) {
        if (failed) {
            val name = title.ref.name
            // Bold narrow letters are about half as wide as they are tall.
            val size = min(52f, (width.value - 40f) * 2f / name.split(' ').maxOf { it.length })
            BasicText(name, Modifier.padding(20.dp), SwissType.Heading.copy(fontSize = size.sp, lineHeight = size.sp), maxLines = 6)
        } else {
            val context = LocalContext.current
            val reduce = LocalReduceMotion.current
            val request = remember(url, reduce) {
                ImageRequest.Builder(context).data(url).size(POSTER_PX_W, POSTER_PX_H).crossfade(if (reduce) 0 else 240).build()
            }
            AsyncImage(
                request, null, Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop, alignment = Alignment.TopCenter, onError = { failed = true },
            )
        }
    }
}

private const val POSTER_PX_W = 288
private const val POSTER_PX_H = 432

/** A place on the table. What is new is dealt in from below; what stays slides to its new place. */
@Composable
internal fun Placed(x: Dp, y: Dp, order: Int, deal: Boolean = true, content: @Composable () -> Unit) {
    val reduce = LocalReduceMotion.current
    val moves = remember { deal }
    val arrival = rememberArrival(Unit, order * Motion.STAGGER)
    val last = remember { arrayOf(x, y) }
    val slide = remember(x, y) {
        Slide(last[0] - x, last[1] - y, still = reduce || (last[0] == x && last[1] == y)).also { last[0] = x; last[1] = y }
    }
    LaunchedEffect(slide) { slide.progress.animateTo(1f, Motion.rise()) }
    Box(
        Modifier.offset(x, y).graphicsLayer {
            val rest = 1f - slide.progress.value
            translationX = slide.dx.toPx() * rest
            translationY = slide.dy.toPx() * rest
        }.dealt({ if (moves) arrival.value else 1f }),
    ) { content() }
}

private class Slide(val dx: Dp, val dy: Dp, still: Boolean) {
    val progress = Animatable(if (still) 1f else 0f)
}
