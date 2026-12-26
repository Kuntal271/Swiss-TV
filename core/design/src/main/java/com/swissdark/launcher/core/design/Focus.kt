package com.swissdark.launcher.core.design

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorProducer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import com.swissdark.launcher.core.focus.FocusScreenState
import com.swissdark.launcher.core.focus.focusItem

val TileShape = RoundedCornerShape(Swiss.CORNER.dp)

/**
 * A picture you can pick up. Focus lifts it on a spring with an ink outline, and its neighbours in
 * the row ([row] indices) step aside. Holding OK pushes it back down.
 */
@Composable
fun Modifier.pickUp(state: FocusScreenState, index: Int, row: IntRange, grow: Float = 0.12f, scrolling: Boolean = false): Modifier {
    val reduce = LocalReduceMotion.current
    SideEffect { state.animated = !reduce }
    val lift = remember(state, index) { state.liftState(index) }
    val left = remember(state, index, row) { if (index - 1 in row) state.liftState(index - 1) else null }
    val right = remember(state, index, row) { if (index + 1 in row) state.liftState(index + 1) else null }
    return focusItem(state, index, scrolling)
        .graphicsLayer {
            val s = 1f + grow * lift.value - PRESS_DIP * state.pressOf(index)
            scaleX = s; scaleY = s
            translationX = ((left?.value ?: 0f) - (right?.value ?: 0f)) * size.width * grow * 0.45f
        }
        .drawBehind {
            val a = lift.value.coerceIn(0f, 1f)
            if (a > 0f) outline(a)
        }
        .graphicsLayer { shape = TileShape; clip = true }
}

private const val PRESS_DIP = 0.09f

private fun androidx.compose.ui.graphics.drawscope.DrawScope.outline(a: Float) {
    val w = 6f; val out = (GAP + w / 2f) * a
    drawRoundRect(
        Swiss.Ink, Offset(-out, -out), Size(size.width + out * 2, size.height + out * 2),
        CornerRadius(Swiss.CORNER + out), Stroke(w), alpha = a,
    )
}

private const val GAP = 5f

/** Draw-phase colours for a control that fills with ink when focused. */
@Stable
class FocusInk internal constructor(private val f: State<Float>) {
    val fraction: Float get() = f.value
    val ink = ColorProducer { lerp(Swiss.Ink, Swiss.Ground, f.value) }
    val muted = ColorProducer { lerp(Swiss.Muted, Swiss.Ground, f.value) }
}

@Composable
fun rememberFocusInk(state: FocusScreenState, index: Int): FocusInk = remember(state, index) { FocusInk(state.fractionState(index)) }

/** A text control: an ink block opens out behind it from its left edge. [rest] is drawn when not focused. */
@Composable
fun Modifier.inkBlock(state: FocusScreenState, index: Int, scrolling: Boolean = false, rest: Color = Color.Transparent): Modifier {
    val reduce = LocalReduceMotion.current
    SideEffect { state.animated = !reduce }
    val lift = remember(state, index) { state.liftState(index) }
    return focusItem(state, index, scrolling)
        .graphicsLayer {
            val s = 1f - PRESS_DIP * 0.6f * state.pressOf(index)
            scaleX = s; scaleY = s
        }
        .drawBehind {
            val r = CornerRadius(Swiss.CORNER)
            if (rest.alpha > 0f) drawRoundRect(rest, cornerRadius = r)
            val p = lift.value
            if (p > 0f) drawRoundRect(Swiss.Ink, size = Size(size.width * p.coerceAtMost(1.03f), size.height), cornerRadius = r, alpha = (p * 3f).coerceAtMost(1f))
        }
}
