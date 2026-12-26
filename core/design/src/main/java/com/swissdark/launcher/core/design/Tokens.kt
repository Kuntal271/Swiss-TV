package com.swissdark.launcher.core.design

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.swissdark.launcher.core.perf.SemanticsGate
import com.swissdark.launcher.domain.TimeSlot

/** The paper everything is printed on. It changes with the time of day. */
enum class Tone(val ground: Color, val raised: Color) {
    CLAY(Color(0xFF6A2E17), Color(0xFF823D22)),
    TEAL(Color(0xFF0C4A47), Color(0xFF17615D)),
    OXBLOOD(Color(0xFF561822), Color(0xFF6E2630)),
    INK_BLUE(Color(0xFF14244A), Color(0xFF213564));

    companion object {
        fun of(slot: TimeSlot): Tone = when (slot) {
            TimeSlot.MORNING -> CLAY
            TimeSlot.AFTERNOON -> TEAL
            TimeSlot.EVENING -> OXBLOOD
            TimeSlot.NIGHT -> INK_BLUE
        }
    }
}

object Swiss {
    var tone by mutableStateOf(Tone.OXBLOOD)

    val Ground: Color get() = tone.ground
    val Raised: Color get() = tone.raised
    val Ink = Color(0xFFFFF4E3)
    val Muted = Ink.copy(alpha = 0.7f)
    val Faint = Ink.copy(alpha = 0.2f)
    /** Strips and panels that lie over a scene of any colour. */
    val Shade = Color(0xFF1B1310)
    /** Progress and "on now" only. Focus is always ink. */
    val Marigold = Color(0xFFFFB81C)

    const val CANVAS_W = 1920f
    const val MARGIN_X = 96f
    const val MARGIN_Y = 56f
    const val GUTTER = 24f
    const val CORNER = 14f
    private const val COL = (CANVAS_W - 2 * MARGIN_X - 11 * GUTTER) / 12f

    /** Width of [n] of the 12 columns, with the gutters between them. */
    fun span(n: Int): Dp = (COL * n + GUTTER * (n - 1)).dp
}

/** Lays the UI out on a 1920 px wide canvas: 1 dp is 1 design pixel. */
@Composable
fun DesignCanvas(typeScale: Float = 1f, content: @Composable () -> Unit) {
    val view = LocalView.current
    DisposableEffect(view) {
        val detach = SemanticsGate.attach(view)
        onDispose { detach() }
    }
    val ctx = LocalContext.current
    val reduce = remember(ctx) { Motion.reduceMotion(ctx) }
    val widthPx = LocalConfiguration.current.screenWidthDp * LocalDensity.current.density
    CompositionLocalProvider(
        LocalDensity provides Density(widthPx / Swiss.CANVAS_W, 1f),
        LocalReduceMotion provides reduce,
        LocalTypeScale provides typeScale,
        content = content,
    )
}
