package com.swissdark.launcher.feature.search

import android.content.Context
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.SoftwareKeyboardController
import com.swissdark.launcher.core.focus.FocusScreenState
import com.swissdark.launcher.domain.SearchHit
import kotlinx.coroutines.delay

/** What Search and Ask share with MainActivity's key dispatch. */
object SearchInput {
    internal val editingState = mutableStateOf(false)

    /** Typing with the on-screen keyboard. Only then do navigation keys go to the keyboard first. */
    var editing: Boolean
        get() = editingState.value
        set(v) { editingState.value = v }

    /** A navigation key came back unhandled from the keyboard while [editing]: it is no longer up. */
    fun imeClosed() {
        editing = false
        onImeClosed?.invoke()
    }
    internal var onImeClosed: (() -> Unit)? = null

    /** Search's own D-pad routes, tried before the focus graph. */
    var keyHook: ((KeyEvent) -> Boolean)? = null

    /** Lets Back from a title page return to the same query and item. */
    internal var saved: Saved? = null

    fun reset() { saved = null }

    internal class Saved(
        val query: String,
        val browse: String?,
        val browsePerson: Int,
        val filter: Int,
        val focused: Int,
        val remote: List<SearchHit>,
        val browseHits: List<SearchHit>,
        val withAvail: Map<String, SearchHit.Title>,
    )
}

/**
 * The on-screen keyboard for a text field at focus index 0. The field holds Compose focus only
 * while the D-pad is on it, and the keyboard is up only between [open] and [close].
 */
@Stable
internal class TvKeyboard(
    val onField: Boolean,
    val requester: FocusRequester,
    private val controller: SoftwareKeyboardController?,
    private val focusManager: FocusManager,
    private val view: View,
    private val settle: () -> Unit,
) {
    fun open() {
        SearchInput.editing = true
        requestFocus()
        controller?.show()
    }

    /** Dropping Compose focus matters: while the field holds it, Compose shows the keyboard again. */
    fun close() {
        release()
        settle()
    }

    fun release() {
        SearchInput.editing = false
        focusManager.clearFocus(force = true)
        hide()
    }

    fun requestFocus() {
        try { requester.requestFocus() } catch (_: IllegalStateException) {}
    }

    fun hide() {
        controller?.hide()
        (view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(view.windowToken, 0)
    }

    fun hideUnlessTyping() {
        if (!SearchInput.editing) hide()
    }
}

/**
 * [settle] runs after the keyboard closes. TCL's keyboard comes back for a moment when it is hidden
 * from inside its own Enter key, so it has to be hidden again over the next half second.
 */
@Composable
internal fun rememberTvKeyboard(
    focus: FocusScreenState,
    fieldOn: State<Boolean>,
    active: Boolean,
    settle: suspend (hide: () -> Unit) -> Unit,
): TvKeyboard {
    val controller = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val view = LocalView.current
    val requester = remember(focus) { FocusRequester() }
    var closes by remember { mutableIntStateOf(0) }
    val onField = active && fieldOn.value
    val keyboard = remember(onField, requester, controller, focusManager, view) {
        TvKeyboard(onField, requester, controller, focusManager, view) { closes++ }
    }
    LaunchedEffect(onField) {
        if (onField) {
            keyboard.requestFocus()
            // Compose's input session asks for the keyboard a frame or two after focus lands.
            repeat(3) {
                withFrameNanos { }
                keyboard.hideUnlessTyping()
            }
            delay(120)
            keyboard.hideUnlessTyping()
        } else {
            keyboard.release()
        }
    }
    LaunchedEffect(closes) {
        if (closes > 0) settle(keyboard::hideUnlessTyping)
    }
    DisposableEffect(Unit) {
        SearchInput.onImeClosed = { keyboard.hide(); closes++ }
        onDispose {
            SearchInput.onImeClosed = null
            keyboard.release()
        }
    }
    return keyboard
}
