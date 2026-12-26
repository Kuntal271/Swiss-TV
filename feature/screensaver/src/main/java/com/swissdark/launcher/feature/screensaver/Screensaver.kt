package com.swissdark.launcher.feature.screensaver

import android.graphics.Bitmap
import android.service.dreams.DreamService
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.swissdark.launcher.core.design.DesignCanvas
import com.swissdark.launcher.core.design.Edge
import com.swissdark.launcher.core.design.Fmt
import com.swissdark.launcher.core.design.Motion
import com.swissdark.launcher.core.design.RollingText
import com.swissdark.launcher.core.design.Swiss
import com.swissdark.launcher.core.design.SwissType
import com.swissdark.launcher.core.design.Tone
import com.swissdark.launcher.core.design.cover
import com.swissdark.launcher.core.design.motionSpec
import com.swissdark.launcher.core.design.rememberMinute
import com.swissdark.launcher.domain.TimeSlot
import java.time.LocalDateTime

/** Where the picture bleeds off, where the time stands, and the side the whole thing wipes in from. */
private enum class Arrangement(val picture: Rect, val clock: Alignment, val from: Edge) {
    PICTURE_RIGHT(Rect(1290f, 0f, 1920f, 1080f), Alignment.BottomStart, Edge.RIGHT),
    PICTURE_ABOVE(Rect(0f, 0f, 1920f, 500f), Alignment.BottomEnd, Edge.TOP),
    PICTURE_LEFT(Rect(0f, 0f, 630f, 1080f), Alignment.TopEnd, Edge.LEFT),
    PICTURE_BELOW(Rect(0f, 580f, 1920f, 1080f), Alignment.TopStart, Edge.BOTTOM),
}

private class Look(slot: TimeSlot) {
    private val night = slot == TimeSlot.NIGHT
    val paper = lerp(Tone.of(slot).ground, Color.Black, if (night) 0.5f else 0.3f)
    val ink = lerp(paper, Swiss.Ink, if (night) 0.38f else 0.85f)
    val shade = if (night) 0.78f else 0.35f
}

private class Page(val turn: Int, now: LocalDateTime, start: Float) {
    val at = Arrangement.entries[turn % Arrangement.entries.size]
    val look = Look(TimeSlot.at(now.toLocalTime()))
    val t = Animatable(start)
}

@Composable
fun ScreensaverContent(bitmap: Bitmap?) {
    val now by rememberMinute()
    Screensaver(bitmap, now)
}

/** The time and a picture. Every [HOLD_MIN] minutes they change places, so nothing burns in. */
@Composable
internal fun Screensaver(bitmap: Bitmap?, now: LocalDateTime) {
    val turn = (now.hour * 60 + now.minute) / HOLD_MIN
    val picture = remember(bitmap) { bitmap?.asImageBitmap() }
    val pages = remember { mutableStateListOf<Page>() }
    val spec = motionSpec(tween<Float>(WIPE_MS, easing = Motion.Settle))
    LaunchedEffect(turn) {
        val page = Page(turn, now, 0f)
        pages += page
        page.t.animateTo(1f, spec)
        pages.removeRange(0, pages.lastIndex)
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        for (page in pages) key(page.turn) { PageContent(page, picture, now.format(Fmt.clock)) }
    }
}

@Composable
private fun PageContent(page: Page, picture: ImageBitmap?, time: String) {
    Box(
        Modifier.fillMaxSize()
            .drawWithContent {
                val rest = 1f - page.t.value
                val w = size.width; val h = size.height
                clipRect(
                    left = if (page.at.from == Edge.RIGHT) w * rest else 0f,
                    top = if (page.at.from == Edge.BOTTOM) h * rest else 0f,
                    right = if (page.at.from == Edge.LEFT) w * (1f - rest) else w,
                    bottom = if (page.at.from == Edge.TOP) h * (1f - rest) else h,
                ) { this@drawWithContent.drawContent() }
            }
            .drawBehind {
                drawRect(page.look.paper)
                if (picture != null) {
                    val r = page.at.picture
                    clipRect(r.left, r.top, r.right, r.bottom) { cover(picture, r) }
                    drawRect(Color.Black, r.topLeft, r.size, alpha = page.look.shade)
                }
            }
            .padding(horizontal = Swiss.MARGIN_X.dp, vertical = Swiss.MARGIN_Y.dp),
        contentAlignment = page.at.clock,
    ) { RollingText(time, SwissType.Saver.copy(color = page.look.ink)) }
}

private const val HOLD_MIN = 5
private const val WIPE_MS = 1_400

/** Hosts Compose in a dream and supplies the lifecycle and saved-state owners Compose needs. */
abstract class ComposeDreamService : DreamService(), LifecycleOwner, SavedStateRegistryOwner {
    private val registry = LifecycleRegistry(this)
    private val saved = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry: SavedStateRegistry get() = saved.savedStateRegistry

    abstract fun wallpaper(): Bitmap?

    override fun onCreate() {
        super.onCreate()
        saved.performRestore(null)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        isInteractive = false
        isFullscreen = true
        isScreenBright = false
        val bmp = wallpaper()
        val view = ComposeView(this).apply {
            setViewTreeLifecycleOwner(this@ComposeDreamService)
            setViewTreeSavedStateRegistryOwner(this@ComposeDreamService)
            setContent { DesignCanvas { ScreensaverContent(bmp) } }
        }
        window.decorView.let { decor ->
            decor.setViewTreeLifecycleOwner(this)
            decor.setViewTreeSavedStateRegistryOwner(this)
        }
        setContentView(view)
    }

    override fun onDreamingStarted() {
        super.onDreamingStarted()
        registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    override fun onDreamingStopped() {
        registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        super.onDreamingStopped()
    }

    override fun onDestroy() {
        registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        super.onDestroy()
    }
}
