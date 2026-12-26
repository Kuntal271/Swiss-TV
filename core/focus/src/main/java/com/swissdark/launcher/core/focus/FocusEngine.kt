package com.swissdark.launcher.core.focus

import androidx.compose.runtime.IntState
import androidx.compose.runtime.mutableIntStateOf
import com.swissdark.launcher.core.perf.Sections
import com.swissdark.launcher.core.perf.traced
import kotlin.math.abs

enum class DpadKey { UP, DOWN, LEFT, RIGHT }

/** Each item's neighbour in the four directions; -1 = none. */
class FocusGraph(val n: Int) {
    val up = IntArray(n) { -1 }
    val down = IntArray(n) { -1 }
    val left = IntArray(n) { -1 }
    val right = IntArray(n) { -1 }

    companion object {
        val EMPTY = FocusGraph(0)
    }
}

/** The focused index and the graph it moves in. [focused] is the only state a D-pad press writes. */
class ArrayFocusEngine(initial: Int = 0) {
    private val state = mutableIntStateOf(initial)
    val focused: IntState get() = state
    private var graph = FocusGraph.EMPTY

    fun bind(graph: FocusGraph) {
        this.graph = graph
        if (graph.n > 0 && state.intValue >= graph.n) state.intValue = graph.n - 1
    }

    fun set(index: Int) {
        state.intValue = index
    }

    /** Moves focus one step. False at an edge. */
    fun onKey(key: DpadKey): Boolean = traced(Sections.NAV_LOOKUP) {
        val g = graph
        val cur = state.intValue
        val next = if (cur < 0 || cur >= g.n) -1 else when (key) {
            DpadKey.UP -> g.up[cur]
            DpadKey.DOWN -> g.down[cur]
            DpadKey.LEFT -> g.left[cur]
            DpadKey.RIGHT -> g.right[cur]
        }
        if (next >= 0) state.intValue = next
        next >= 0
    }
}

/**
 * Works out every item's neighbours from the items' rectangles (x, y, w, h in px, one after
 * another). Candidates in the same row (or column) win; among them the nearest.
 */
object FocusGraphBuilder {
    fun build(rects: FloatArray, n: Int): FocusGraph {
        val g = FocusGraph(n)
        for (i in 0 until n) {
            g.up[i] = best(rects, n, i, DpadKey.UP)
            g.down[i] = best(rects, n, i, DpadKey.DOWN)
            g.left[i] = best(rects, n, i, DpadKey.LEFT)
            g.right[i] = best(rects, n, i, DpadKey.RIGHT)
        }
        return g
    }

    private fun best(r: FloatArray, n: Int, i: Int, dir: DpadKey): Int {
        val ix = r[i * 4]; val iy = r[i * 4 + 1]; val iw = r[i * 4 + 2]; val ih = r[i * 4 + 3]
        if (iw <= 0f && ih <= 0f) return -1
        val icx = ix + iw / 2f; val icy = iy + ih / 2f
        var bestBeam = -1; var bestBeamScore = Float.MAX_VALUE
        var bestAny = -1; var bestAnyScore = Float.MAX_VALUE
        for (j in 0 until n) {
            if (j == i) continue
            val jx = r[j * 4]; val jy = r[j * 4 + 1]; val jw = r[j * 4 + 2]; val jh = r[j * 4 + 3]
            if (jw <= 0f && jh <= 0f) continue
            val jcx = jx + jw / 2f; val jcy = jy + jh / 2f
            val primary: Float
            val overlap: Float
            val orthoCenter: Float
            when (dir) {
                DpadKey.RIGHT -> {
                    if (jcx <= icx + 1f || jx < ix + iw / 2f) continue
                    primary = (jx - (ix + iw)).coerceAtLeast(0f)
                    overlap = minOf(iy + ih, jy + jh) - maxOf(iy, jy)
                    orthoCenter = abs(jcy - icy)
                }
                DpadKey.LEFT -> {
                    if (jcx >= icx - 1f || jx + jw > ix + iw / 2f) continue
                    primary = (ix - (jx + jw)).coerceAtLeast(0f)
                    overlap = minOf(iy + ih, jy + jh) - maxOf(iy, jy)
                    orthoCenter = abs(jcy - icy)
                }
                DpadKey.DOWN -> {
                    if (jcy <= icy + 1f || jy < iy + ih / 2f) continue
                    primary = (jy - (iy + ih)).coerceAtLeast(0f)
                    overlap = minOf(ix + iw, jx + jw) - maxOf(ix, jx)
                    orthoCenter = abs(jcx - icx)
                }
                DpadKey.UP -> {
                    if (jcy >= icy - 1f || jy + jh > iy + ih / 2f) continue
                    primary = (iy - (jy + jh)).coerceAtLeast(0f)
                    overlap = minOf(ix + iw, jx + jw) - maxOf(ix, jx)
                    orthoCenter = abs(jcx - icx)
                }
            }
            if (overlap > 0f) {
                val s = primary * 4f + orthoCenter
                if (s < bestBeamScore) { bestBeamScore = s; bestBeam = j }
            } else {
                val gap = -overlap
                // LEFT/RIGHT must not jump to a distant row (from a footer link up into the grid).
                if ((dir == DpadKey.LEFT || dir == DpadKey.RIGHT) && gap > minOf(ih, jh)) continue
                val s = primary + gap * 3f + orthoCenter * 0.5f
                if (s < bestAnyScore) { bestAnyScore = s; bestAny = j }
            }
        }
        return if (bestBeam >= 0) bestBeam else bestAny
    }
}
