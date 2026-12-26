package com.swissdark.launcher.core.design

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp

/**
 * The screen's one big title. It takes the largest size at which [text] fits [maxLines] without
 * breaking a word, and each new text rises into place word by word from behind its own baseline.
 */
@Composable
fun PosterTitle(text: String, width: Dp, modifier: Modifier = Modifier, maxLines: Int = 2, largest: Int = 176, onlyOnChange: Boolean = false) {
    val measurer = rememberTextMeasurer()
    val px = with(LocalDensity.current) { width.roundToPx() }
    val style = remember(text, px, maxLines, largest) {
        val longest = text.split(' ').maxByOrNull { it.length }.orEmpty()
        val sizes = SIZES.filter { it <= largest }
        val size = sizes.firstOrNull { s ->
            val st = SwissType.Poster.sized(s)
            measurer.measure(longest, st, softWrap = false).size.width <= px &&
                !measurer.measure(text, st, maxLines = maxLines, constraints = Constraints(maxWidth = px)).hasVisualOverflow
        } ?: sizes.last()
        SwissType.Poster.sized(size)
    }
    val reduce = LocalReduceMotion.current
    val first = remember { booleanArrayOf(onlyOnChange) }
    val words = remember(text) { text.split(' ').size }
    val total = Motion.RISE + (words - 1) * Motion.STAGGER
    val t = remember(text) { Animatable(if (reduce || first[0]) 1f else 0f) }
    LaunchedEffect(text) {
        first[0] = false
        if (t.value < 1f) t.animateTo(1f, tween(total, easing = LinearEasing))
    }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    BasicText(
        text,
        modifier.width(width).drawWithContent {
            val l = layout
            if (t.value >= 1f || l == null || l.layoutInput.text.text != text) { if (t.value >= 1f) drawContent(); return@drawWithContent }
            var start = 0
            var n = 0
            while (start < text.length) {
                val end = text.indexOf(' ', start).let { if (it < 0) text.length else it }
                val line = l.getLineForOffset(start)
                if (end > start && line < l.lineCount) {
                    val a = l.getBoundingBox(start); val b = l.getBoundingBox((end - 1).coerceAtMost(l.getLineEnd(line) - 1).coerceAtLeast(start))
                    val top = l.getLineTop(line) - OVERHANG; val bottom = l.getLineBottom(line) + OVERHANG
                    val p = staggered(t.value, n, total)
                    val left = a.left - OVERHANG; val right = b.right + OVERHANG
                    // Clipped twice: the window it rises through, and the word itself, or the line above shows.
                    if (p > 0f) clipRect(left, top, right, bottom) {
                        translate(0f, (bottom - top) * (1f - p)) {
                            clipRect(left, top, right, bottom) { this@drawWithContent.drawContent() }
                        }
                    }
                    n++
                }
                start = end + 1
            }
        },
        style = style,
        onTextLayout = { layout = it },
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

private val SIZES = intArrayOf(176, 156, 136, 118, 102, 88, 76).toList()
private const val OVERHANG = 6f

private fun TextStyle.sized(s: Int) = copy(fontSize = s.sp, lineHeight = (s * 0.86f).sp)

/** Text whose changed characters roll up, like a departure board. For the clock: needs tabular figures. */
@Composable
fun RollingText(text: String, style: TextStyle, modifier: Modifier = Modifier) {
    Row(modifier) { for ((i, c) in text.withIndex()) key(i) { RollingChar(c, style) } }
}

@Composable
private fun RollingChar(c: Char, style: TextStyle) {
    val shown = remember { charArrayOf(c, c) }     // [before, now]
    if (shown[1] != c) { shown[0] = shown[1]; shown[1] = c }
    val before = shown[0]
    val spec = motionSpec(Motion.bounce<Float>())
    val t = remember(c) { Animatable(if (before == c) 1f else 0f) }
    LaunchedEffect(c) { t.animateTo(1f, spec) }
    Box(Modifier.clipToBounds()) {
        if (before != c) BasicText(before.toString(), Modifier.graphicsLayer { translationY = -size.height * t.value }, style)
        BasicText(c.toString(), Modifier.graphicsLayer { translationY = size.height * (1f - t.value) }, style)
    }
}
