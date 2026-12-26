package com.swissdark.launcher.core.design

import android.graphics.Bitmap
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.max
import kotlin.math.roundToInt

enum class Edge { LEFT, RIGHT, TOP, BOTTOM }

/** A flat colour, and a picture in one part of it. */
class Scene(val color: Color, val picture: ImageBitmap?) {
    override fun equals(other: Any?) = other is Scene && other.color == color && other.picture === picture
    override fun hashCode() = color.hashCode()
}

/**
 * The full-screen background. A new [scene] wipes over the old one from [from], hard edge first;
 * its picture slides a little slower than the edge. A scene that arrives during a wipe starts its
 * own on top, so fast D-pad moves stack up instead of jumping.
 */
@Composable
fun Stage(scene: Scene, from: Edge, pictureAt: Rect, modifier: Modifier = Modifier) {
    val reduce = LocalReduceMotion.current
    val layers = remember { mutableStateListOf(Layer(scene, from, 1f)) }
    LaunchedEffect(scene) {
        if (layers.last().scene == scene) return@LaunchedEffect
        layers += Layer(scene, from, if (reduce) 1f else 0f)
        if (layers.size > MAX_LAYERS) layers.removeAt(0)
    }
    for (l in layers) androidx.compose.runtime.key(l) {
        LaunchedEffect(l) {
            l.t.animateTo(1f, Motion.wipe())
            while (layers.first() !== l && l in layers) layers.removeAt(0)
        }
    }
    Spacer(modifier.fillMaxSize().drawBehind { for (i in layers.indices) draw(layers[i], pictureAt) })
}

private const val MAX_LAYERS = 4

private class Layer(val scene: Scene, val from: Edge, start: Float) {
    val t = Animatable(start)
}

private fun DrawScope.draw(l: Layer, at: Rect) {
    val rest = 1f - l.t.value
    if (rest == 1f) return
    val w = size.width; val h = size.height
    var x = 0f; var y = 0f
    val clip = when (l.from) {
        Edge.RIGHT -> { x = rest; Rect(w * rest, 0f, w, h) }
        Edge.LEFT -> { x = -rest; Rect(0f, 0f, w * (1f - rest), h) }
        Edge.BOTTOM -> { y = rest; Rect(0f, h * rest, w, h) }
        Edge.TOP -> { y = -rest; Rect(0f, 0f, w, h * (1f - rest)) }
    }
    clipRect(clip.left, clip.top, clip.right, clip.bottom) {
        drawRect(l.scene.color)
        l.scene.picture?.let { p ->
            clipRect(at.left, at.top, at.right, at.bottom) { cover(p, at.translate(x * at.width * SLIP, y * at.height * SLIP)) }
        }
    }
}

private const val SLIP = 0.35f

/** Centre-crops [p] into [r]. */
fun DrawScope.cover(p: ImageBitmap, r: Rect) {
    val s = max(r.width / p.width, r.height / p.height)
    val sw = r.width / s; val sh = r.height / s
    drawImage(
        p,
        IntOffset(((p.width - sw) / 2).roundToInt(), ((p.height - sh) / 2).roundToInt()), IntSize(sw.roundToInt(), sh.roundToInt()),
        IntOffset(r.left.roundToInt(), r.top.roundToInt()), IntSize(r.width.roundToInt(), r.height.roundToInt()),
    )
}

/** Turns art into paper: its strongest colour, dark enough for ink type. Null when the art is grey. */
object ArtColor {
    fun of(bitmap: Bitmap): Color? {
        val small = (if (bitmap.config == Bitmap.Config.HARDWARE) bitmap.copy(Bitmap.Config.ARGB_8888, false) else bitmap) ?: return null
        val px = IntArray(GRID * GRID)
        for (y in 0 until GRID) for (x in 0 until GRID) {
            px[y * GRID + x] = small.getPixel((x * 2 + 1) * small.width / (GRID * 2), (y * 2 + 1) * small.height / (GRID * 2))
        }
        return of(px)
    }

    fun of(pixels: IntArray): Color? {
        val weight = FloatArray(HUES); val sat = FloatArray(HUES); val hue = FloatArray(HUES)
        val hsv = FloatArray(3)
        for (p in pixels) {
            toHsv(p, hsv)
            if (hsv[1] < 0.25f || hsv[2] < 0.15f) continue
            val b = (hsv[0] / 360f * HUES).toInt().coerceIn(0, HUES - 1)
            val w = hsv[1] * hsv[2]
            weight[b] += w; sat[b] += hsv[1] * w; hue[b] += hsv[0] * w
        }
        val b = weight.indices.maxBy { weight[it] }
        if (weight[b] < pixels.size * 0.02f) return null
        return paper(hue[b] / weight[b], sat[b] / weight[b])
    }

    /** Yellows and greens look brighter than blues at the same value, so step down until ink reads. */
    private fun paper(h: Float, s: Float): Color {
        var v = 0.52f
        var c = Color.hsv(h, s.coerceIn(0.45f, 0.86f), v)
        while (contrast(c) < MIN_CONTRAST && v > 0.1f) { v -= 0.03f; c = Color.hsv(h, s.coerceIn(0.45f, 0.86f), v) }
        return c
    }

    internal fun contrast(c: Color): Float = (lum(Swiss.Ink) + 0.05f) / (lum(c) + 0.05f)

    private fun lum(c: Color): Float {
        fun f(v: Float) = if (v <= 0.03928f) v / 12.92f else Math.pow((v + 0.055) / 1.055, 2.4).toFloat()
        return 0.2126f * f(c.red) + 0.7152f * f(c.green) + 0.0722f * f(c.blue)
    }

    private fun toHsv(p: Int, out: FloatArray) {
        val r = (p shr 16 and 255) / 255f; val g = (p shr 8 and 255) / 255f; val b = (p and 255) / 255f
        val hi = maxOf(r, g, b); val d = hi - minOf(r, g, b)
        out[2] = hi
        out[1] = if (hi == 0f) 0f else d / hi
        out[0] = when {
            d == 0f -> 0f
            hi == r -> ((g - b) / d + 6f) % 6f * 60f
            hi == g -> ((b - r) / d + 2f) * 60f
            else -> ((r - g) / d + 4f) * 60f
        }
    }

    private const val GRID = 24
    private const val HUES = 18
    const val MIN_CONTRAST = 7f
}
