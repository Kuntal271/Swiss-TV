package com.swissdark.launcher.core.design

import android.content.Context
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer

/**
 * How things move. Large areas wipe with a hard edge, in the direction of the key that was
 * pressed. Type rises from behind a line. Things you hold (tiles, buttons) are springs.
 * Everything runs in the draw phase: no animation here measures or recomposes.
 */
object Motion {
    const val WIPE = 560
    const val RISE = 520
    const val OUT = 140
    /** Between neighbours in a group that arrives together. */
    const val STAGGER = 38

    val Settle: Easing = CubicBezierEasing(0.16f, 1f, 0.3f, 1f)
    val Leave: Easing = CubicBezierEasing(0.6f, 0f, 0.9f, 0.4f)

    fun <T> wipe(): FiniteAnimationSpec<T> = tween(WIPE, 0, Settle)
    fun <T> rise(delay: Int = 0): FiniteAnimationSpec<T> = tween(RISE, delay, Settle)
    fun <T> leave(): FiniteAnimationSpec<T> = tween(OUT, 0, Leave)
    fun <T> bounce(): FiniteAnimationSpec<T> = spring(0.68f, 260f)

    /** Animator duration scale 0 in Developer options. */
    fun reduceMotion(context: Context): Boolean = try {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    } catch (_: Exception) {
        false
    }
}

/** True: draw final states, never animate. */
val LocalReduceMotion = staticCompositionLocalOf { false }

@Composable
fun <T> motionSpec(spec: FiniteAnimationSpec<T>): FiniteAnimationSpec<T> = if (LocalReduceMotion.current) snap() else spec

/** 0 to 1, once for each new [key]. */
@Composable
fun rememberArrival(key: Any?, delay: Int = 0, spec: FiniteAnimationSpec<Float> = Motion.rise(delay)): Animatable<Float, *> {
    val reduce = LocalReduceMotion.current
    val a = remember(key) { Animatable(if (reduce) 1f else 0f) }
    LaunchedEffect(key) { if (a.value < 1f) a.animateTo(1f, spec) }
    return a
}

/** Item [i] of a group sharing one 0..1 timeline of [total] ms: its own eased progress. */
fun staggered(t: Float, i: Int, total: Int, each: Int = Motion.RISE): Float =
    Motion.Settle.transform(((t * total - i * Motion.STAGGER) / each).coerceIn(0f, 1f))

/** Deals an item in from [dy] px below. Put it outside the focus modifier's parent only if nothing inside takes focus while it runs. */
fun Modifier.dealt(progress: () -> Float, dy: Float = 160f, dx: Float = 0f): Modifier = graphicsLayer {
    val p = 1f - progress()
    translationY = dy * p
    translationX = dx * p
    alpha = if (p >= 1f) 0f else 1f
}

/** 0 to 1 while the current page or panel arrives, back to 0 while it leaves. Set by the route layer. */
val LocalScreenProgress = staticCompositionLocalOf<() -> Float> { { 1f } }
