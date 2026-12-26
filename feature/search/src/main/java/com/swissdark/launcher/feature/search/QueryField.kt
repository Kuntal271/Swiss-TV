package com.swissdark.launcher.feature.search

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.swissdark.launcher.core.design.LocalReduceMotion
import com.swissdark.launcher.core.design.LocalTypeScale
import com.swissdark.launcher.core.design.Motion
import com.swissdark.launcher.core.design.Swiss
import com.swissdark.launcher.core.design.SwissType
import com.swissdark.launcher.core.design.atTypeScale
import com.swissdark.launcher.core.design.inkBlock
import com.swissdark.launcher.core.design.rememberArrival
import com.swissdark.launcher.core.design.staggered
import com.swissdark.launcher.core.focus.FocusScreenState
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.sin

/** What the big type is doing: its letters sink behind their own baseline and come back up. */
internal enum class Letters { STILL, LISTENING, THINKING }

/** The ink block reaches this far past the text on both sides. */
internal val FIELD_INSET = 28.dp

/**
 * The words being typed or spoken, as the screen's title: the largest of [sizes] at which they fit
 * on one line of [width]. New letters rise into place.
 */
@Composable
internal fun QueryField(
    focus: FocusScreenState,
    keyboard: TvKeyboard,
    focused: Boolean,
    text: String,
    placeholder: String,
    letters: Letters,
    width: Dp,
    sizes: IntArray,
    onChange: (String) -> Unit,
    onSubmit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val color = if (focused) Swiss.Ground else Swiss.Ink
    val clock = rememberLetterClock(letters)
    Box(modifier.inkBlock(focus, 0).padding(horizontal = FIELD_INSET), contentAlignment = Alignment.CenterStart) {
        val typed = rememberLetterRise(text, clock, first = false)
        BasicTextField(
            value = text,
            onValueChange = { if (keyboard.onField) onChange(it) },
            // Not focusable elsewhere: clearing focus would hand it straight back and reopen the keyboard.
            modifier = Modifier.fillMaxWidth().focusProperties { canFocus = keyboard.onField }.focusRequester(keyboard.requester).letters(typed),
            singleLine = true,
            textStyle = fitted(text, width, sizes).copy(color = color),
            cursorBrush = SolidColor(color),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, showKeyboardOnFocus = false),
            // Some TV keyboards send Done or Go instead of Search.
            keyboardActions = KeyboardActions(onSearch = { onSubmit() }, onDone = { onSubmit() }, onGo = { onSubmit() }),
            onTextLayout = typed::measured,
        )
        if (text.isEmpty()) {
            val hint = rememberLetterRise(placeholder, clock, first = true)
            BasicText(
                placeholder, Modifier.letters(hint),
                style = fitted(placeholder, width, sizes).copy(color = if (letters == Letters.STILL) color.copy(alpha = 0.6f) else color),
                maxLines = 1, softWrap = false, onTextLayout = hint::measured,
            )
        }
    }
}

@Composable
private fun fitted(text: String, width: Dp, sizes: IntArray): TextStyle {
    val measurer = rememberTextMeasurer()
    val px = with(LocalDensity.current) { width.toPx() }
    return remember(text, px, sizes) {
        val atLargest = measurer.measure(text, poster(sizes.first()), softWrap = false).size.width
        poster(sizes.firstOrNull { atLargest * it / sizes.first() <= px * 0.985f } ?: sizes.last())
    }
}

/** Taller lines than PosterTitle's: a text field clips to its own line. */
private fun poster(size: Int) = SwissType.Poster.copy(fontSize = size.sp, lineHeight = (size * 1.15f).sp)

/** Runs only while the TV listens or thinks, and for the moment the letters take to settle. */
@Stable
private class LetterClock {
    val seconds = mutableFloatStateOf(0f)
    val amount = Animatable(0f)
    var motion = Letters.STILL

    /** How far letter [i] of [n] is behind its baseline, in line heights. Small enough that the word stays readable. */
    fun sink(i: Int, n: Int): Float {
        val a = amount.value
        if (a == 0f) return 0f
        val t = seconds.floatValue
        return a * if (motion == Letters.LISTENING) {
            0.14f + 0.14f * sin(t * (5.2f + i * 7 % 5) + i * 1.7f) * sin(t * 2.3f + i * 0.9f)
        } else {
            val wave = t % (PASS + REST) / PASS * (n + 2 * REACH) - REACH
            val d = (i - wave) / REACH
            0.26f * max(0f, 1f - d * d)
        }
    }

    private companion object {
        const val PASS = 1.3f
        const val REST = 0.35f
        /** Letters on each side of the wave that move with it. */
        const val REACH = 3f
    }
}

@Composable
private fun rememberLetterClock(letters: Letters): LetterClock {
    val clock = remember { LetterClock() }
    val reduce = LocalReduceMotion.current
    LaunchedEffect(letters, reduce) {
        if (letters == Letters.STILL || reduce) {
            clock.amount.animateTo(0f, tween(220, easing = Motion.Settle))
            return@LaunchedEffect
        }
        clock.motion = letters
        launch { clock.amount.animateTo(1f, tween(Motion.RISE)) }
        val start = withFrameNanos { it }
        while (true) withFrameNanos { clock.seconds.floatValue = (it - start) / 1e9f }
    }
    return clock
}

/** Draws one line of big type letter by letter while any of them is moving. */
@Stable
private class LetterRise(val text: String, private val from: Int, still: Boolean, val clock: LetterClock) {
    val duration = LETTER + (text.length - from - 1).coerceAtLeast(0) * STEP
    val progress = Animatable(if (still || from >= text.length) 1f else 0f)
    private var starts = IntArray(0)
    /** left, right, bottom of each unit. */
    private var boxes = FloatArray(0)
    private var height = 0f
    var width = Float.MAX_VALUE
        private set

    val moving: Boolean get() = clock.amount.value > 0f || progress.value < 1f

    fun measured(l: TextLayoutResult) {
        if (l.layoutInput.text.text != text) return
        val latin = text.all { it.code < 0x250 }
        // Letters of other scripts join up, so those words move whole.
        starts = text.indices.filter { !text[it].isWhitespace() && (latin || it == 0 || text[it - 1].isWhitespace()) }.toIntArray()
        height = l.getLineBottom(0)
        width = if (text.isEmpty()) 0f else l.getLineRight(0)
        boxes = FloatArray(starts.size * 3)
        for ((k, s) in starts.withIndex()) {
            val end = if (latin) s else text.indexOfAny(charArrayOf(' ', '\n'), s).let { if (it < 0) text.length else it } - 1
            boxes[k * 3] = l.getHorizontalPosition(s, true)
            boxes[k * 3 + 1] = l.getHorizontalPosition(end + 1, true)
            boxes[k * 3 + 2] = if (latin && text[s] !in DESCENDERS) l.firstBaseline + 2f else height
        }
    }

    fun draw(scope: ContentDrawScope) = with(scope) {
        val t = progress.value
        for (k in starts.indices) {
            val late = starts[k] - from
            val rise = if (late < 0 || t >= 1f) 0f else 1f - Motion.Settle.transform(((t * duration - late * STEP) / LETTER).coerceIn(0f, 1f))
            val down = max(rise, clock.sink(k, starts.size))
            clipRect(boxes[k * 3], 0f, boxes[k * 3 + 1], boxes[k * 3 + 2]) { translate(0f, height * down) { this@with.drawContent() } }
        }
        // The caret stands after the last letter.
        clipRect(this@LetterRise.width, 0f, size.width, size.height) { this@with.drawContent() }
    }

    private companion object {
        const val LETTER = 320
        const val STEP = 16
        const val DESCENDERS = "gjpqyQJ,;()[]"
    }
}

@Composable
private fun rememberLetterRise(text: String, clock: LetterClock, first: Boolean): LetterRise {
    val reduce = LocalReduceMotion.current
    val before = remember { arrayOf(if (first) "" else text) }
    val rise = remember(text, clock) {
        LetterRise(text, text.commonPrefixWith(before[0]).length, reduce, clock).also { before[0] = text }
    }
    LaunchedEffect(rise) {
        if (rise.progress.value < 1f) rise.progress.animateTo(1f, tween(rise.duration, easing = LinearEasing))
    }
    return rise
}

private fun Modifier.letters(rise: LetterRise): Modifier = drawWithContent {
    if (rise.moving && rise.width <= size.width) rise.draw(this) else drawContent()
}

/** Reading text whose lines rise one after the other. */
@Composable
internal fun RisingText(text: String, style: TextStyle, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) {
    val lines = remember(text) { arrayOfNulls<TextLayoutResult>(1) }
    val arrival = rememberArrival(text, spec = tween(LINES_MS, easing = LinearEasing))
    BasicText(
        text,
        modifier.drawWithContent {
            val l = lines[0]
            val t = arrival.value
            if (t >= 1f || l == null) { if (t >= 1f) drawContent(); return@drawWithContent }
            for (i in 0 until l.lineCount) {
                val top = l.getLineTop(i); val bottom = l.getLineBottom(i)
                val p = staggered(t, i * 2, LINES_MS)
                val down = (bottom - top) * (1f - p)
                // Clipped from its own top, or the line above would show.
                if (p > 0f) clipRect(0f, top + down, size.width, bottom) { translate(0f, down) { this@drawWithContent.drawContent() } }
            }
        },
        style = style.atTypeScale(LocalTypeScale.current),
        onTextLayout = { lines[0] = it },
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

private const val LINES_MS = 1300
