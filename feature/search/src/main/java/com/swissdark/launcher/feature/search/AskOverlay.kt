package com.swissdark.launcher.feature.search

import android.content.Context
import android.view.KeyEvent
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.swissdark.launcher.core.design.Chip
import com.swissdark.launcher.core.design.Label
import com.swissdark.launcher.core.design.LocalScreenProgress
import com.swissdark.launcher.core.design.LocalTypeScale
import com.swissdark.launcher.core.design.Motion
import com.swissdark.launcher.core.design.NavChip
import com.swissdark.launcher.core.design.PosterCard
import com.swissdark.launcher.core.design.ServiceDot
import com.swissdark.launcher.core.design.Swiss
import com.swissdark.launcher.core.design.SwissType
import com.swissdark.launcher.core.design.T
import com.swissdark.launcher.core.design.bottomRule
import com.swissdark.launcher.core.design.drawSlide
import com.swissdark.launcher.core.design.enter
import com.swissdark.launcher.core.design.rememberAppear
import com.swissdark.launcher.core.design.topRule
import com.swissdark.launcher.core.focus.FocusRoot
import com.swissdark.launcher.core.focus.FocusStyle
import com.swissdark.launcher.core.focus.focusItem
import com.swissdark.launcher.core.focus.rememberFocusScreen
import com.swissdark.launcher.domain.AskEngine
import com.swissdark.launcher.domain.AskException
import com.swissdark.launcher.domain.AskTurn
import com.swissdark.launcher.domain.SearchHit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * One conversation. Held by the app, not the overlay, so it is still there when Back returns
 * from a title page; [reset] starts a new one.
 */
@Stable
class AskState(private val engine: AskEngine, private val scope: CoroutineScope) {
    val turns = mutableStateListOf<AskTurn>()
    var question by mutableStateOf("")
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    /** The mic starts by itself once per conversation, not each time the overlay comes back. */
    internal var greeted = false
    private var job: Job? = null

    /** False = the sheet asks for a key instead: none is stored, or Gemini refused the stored one. */
    var ready by mutableStateOf(engine.ready)
        private set

    /** A key was stored; the question that was refused, if any, is asked again. */
    internal fun keySaved(retry: String) {
        ready = engine.ready; error = null; question = ""
        if (retry.isNotEmpty()) ask(retry)
    }

    internal var refused = ""
        private set

    fun reset() {
        cancel()
        turns.clear(); question = ""; error = null; greeted = false; refused = ""; ready = engine.ready
    }

    fun cancel() {
        job?.cancel(); job = null; busy = false
    }

    fun ask(q: String) {
        val text = q.trim()
        if (text.isEmpty() || !ready) return
        cancel()
        question = text; error = null; busy = true
        job = scope.launch {
            try {
                turns.add(AskTurn(text, engine.ask(text, turns.toList())))
            } catch (e: AskException) {
                error = e.message
                if (e.badKey) { refused = text; question = ""; ready = false }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Never take the launcher down with a failed question.
                error = "Something went wrong. Try again."
            }
            busy = false
        }
    }
}

@Immutable
class AskActions(
    val openTitle: (SearchHit.Title, String) -> Unit,
    val listen: (onPartial: (String) -> Unit, onFinal: (String) -> Unit, onEnd: () -> Unit) -> Unit,
    val stopListening: () -> Unit,
    val saveKey: (String) -> Unit,
    val back: () -> Unit,
)

private val examples = listOf("A thriller for tonight", "Something funny under 2 hours", "New series this month")

private val SheetHeight = 744.dp

/**
 * Ask Gemini: a sheet over the lower part of Home. Ask by voice or keyboard; the answer comes
 * with title cards that open the launcher's own title page, and follow-up questions.
 * The field sits near the top of the sheet so the on-screen keyboard never covers it.
 */
@Composable
fun AskOverlay(state: AskState, tmdbMode: Boolean, actions: AskActions, active: Boolean) {
    var listening by remember { mutableStateOf(false) }
    var unheard by remember { mutableStateOf(false) }
    val fieldFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    val turn = if (state.busy || state.error != null) null else state.turns.lastOrNull()
    val titles = turn?.answer?.titles.orEmpty()
    val chips = when {
        !state.ready || state.busy -> emptyList()
        turn != null -> turn.answer.followUps
        state.error != null -> listOf("Try again")
        else -> examples
    }
    // Index layout: 0 = field, 1 = mic, then title cards, then chips.
    val focus = rememberFocusScreen(2 + titles.size + chips.size, initial = if (titles.isNotEmpty()) 2 else if (state.ready) 1 else 0, active = active)

    // ---- The field, as in Search: Compose focus only while D-pad focus is on it, the keyboard
    // only after OK. SearchInput.editing is what lets navigation keys reach the keyboard at all.
    var editing by SearchInput.editingState
    val fieldOn = remember(focus) { focus.isFocused(0) }
    val onField = active && fieldOn.value
    val view = LocalView.current
    fun hideIme() {
        keyboard?.hide()
        (view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(view.windowToken, 0)
    }
    LaunchedEffect(onField) {
        if (onField) {
            try { fieldFocus.requestFocus() } catch (_: IllegalStateException) {}
            repeat(3) {
                withFrameNanos { }
                if (!editing) hideIme()
            }
            delay(120)
            if (!editing) hideIme()
        } else {
            editing = false
            focusManager.clearFocus(force = true)
            hideIme()
        }
    }
    // The TV's keyboard comes back for a moment after it is closed: keep hiding briefly.
    var imeSettle by remember { mutableStateOf(0) }
    LaunchedEffect(imeSettle) {
        if (imeSettle == 0) return@LaunchedEffect
        for (wait in longArrayOf(0, 16, 16, 150, 350)) {
            delay(wait)
            if (!editing) hideIme()
        }
    }
    DisposableEffect(Unit) {
        SearchInput.onImeClosed = { hideIme(); imeSettle++ }
        onDispose {
            SearchInput.onImeClosed = null
            SearchInput.editing = false
            focusManager.clearFocus(force = true)
            hideIme()
        }
    }
    fun submitted() {
        editing = false
        focusManager.clearFocus(force = true)
        hideIme()
        imeSettle++
        val typed = state.question.trim()
        if (state.ready) state.ask(typed)
        else if (typed.isNotEmpty()) { actions.saveKey(typed); state.keySaved(state.refused) }
    }

    fun startVoice() {
        if (!state.ready) return
        state.cancel()
        listening = true; unheard = false
        var heard = false
        actions.listen(
            { if (it.isNotBlank()) { heard = true; state.question = it } },
            { if (it.isNotBlank()) { heard = true; state.ask(it) } },
            { listening = false; unheard = !heard },
        )
    }
    fun stopVoice() {
        actions.stopListening(); listening = false
    }

    LaunchedEffect(active) {
        if (active && !state.greeted) { state.greeted = true; startVoice() }
    }
    DisposableEffect(active) { onDispose { if (listening) stopVoice() } }
    // A new answer takes focus to its first card (or first follow-up).
    LaunchedEffect(turn) {
        if (turn != null && titles.size + chips.size > 0 && focus.focused < 2) focus.focus(2)
    }

    focus.onClick = click@{ i ->
        when {
            i == 0 -> {
                if (listening) stopVoice()
                editing = true
                try { fieldFocus.requestFocus() } catch (_: IllegalStateException) {}
                keyboard?.show()
            }
            i == 1 -> if (listening) stopVoice() else startVoice()
            i - 2 < titles.size -> turn?.let { actions.openTitle(titles[i - 2], "Gemini · “${it.question}”") }
            else -> chips.getOrNull(i - 2 - titles.size)?.let {
                if (listening) stopVoice()
                state.ask(if (state.error != null) state.question else it)
            }
        }
    }
    focus.onOtherKey = { e ->
        when (e.keyCode) {
            KeyEvent.KEYCODE_BACK -> {
                if (e.action == KeyEvent.ACTION_UP) when {
                    listening -> stopVoice()
                    state.busy -> state.cancel()
                    else -> actions.back()
                }
                true
            }
            KeyEvent.KEYCODE_SEARCH, KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.KEYCODE_ASSIST -> {
                if (e.action == KeyEvent.ACTION_UP) startVoice()
                true
            }
            else -> false
        }
    }

    // Comfort text size (Settings › Home): fewer lines and shorter posters, so nothing meets the chips.
    val large = LocalTypeScale.current > 1.2f
    val progress = LocalScreenProgress.current
    val slide = with(LocalDensity.current) { SheetHeight.toPx() }
    Box(Modifier.fillMaxSize()) {
        // Home stays visible above the sheet, dimmed.
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = progress() }.background(Swiss.Ground.copy(alpha = 0.6f)))
        // The ring is drawn in screen coordinates, so its root fills the screen, not just the sheet.
        FocusRoot(focus, Swiss.Focus, Modifier.fillMaxSize().drawSlide(progress, dx = 0f, dy = slide, fade = false)) {
            Box(
                Modifier.fillMaxSize().wrapContentHeight(Alignment.Bottom).height(SheetHeight)
                    .background(Swiss.Panel).topRule(4.dp, Swiss.Focus)
                    .padding(start = Swiss.MARGIN_X.dp, end = Swiss.MARGIN_X.dp, top = 36.dp, bottom = 40.dp),
            ) {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                    Row(Modifier.fillMaxWidth()) {
                        Label("Ask Gemini", Modifier.weight(1f), Swiss.Ink)
                        Label(
                            when {
                                listening -> "Listening"
                                state.busy -> "Thinking"
                                unheard -> "Didn’t catch that"
                                turn != null -> "AI answer · may be wrong"
                                else -> ""
                            },
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth().bottomRule(4.dp, Swiss.Focus).padding(bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Box(Modifier.weight(1f).focusItem(focus, 0, FocusStyle.RING)) {
                            BasicTextField(
                                value = state.question,
                                onValueChange = { if (onField) state.question = it },
                                modifier = Modifier.fillMaxWidth().focusProperties { canFocus = onField }.focusRequester(fieldFocus),
                                singleLine = true,
                                textStyle = SwissType.Row44,
                                cursorBrush = SolidColor(Swiss.Focus),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, showKeyboardOnFocus = false),
                                keyboardActions = KeyboardActions(onSearch = { submitted() }, onDone = { submitted() }, onGo = { submitted() }),
                            )
                            if (state.question.isEmpty()) T(if (!state.ready) "Gemini key…" else if (listening) "Say something…" else "Say or type a question…", SwissType.Row44, color = Swiss.Muted, maxLines = 1)
                        }
                        NavChip(focus, 1, "mic", if (listening) "Mic on" else "Mic")
                    }
                    val bodyIn = rememberAppear(turn, Motion.MEDIUM, from = 0.25f)
                    Row(
                        Modifier.fillMaxWidth().weight(1f).enter({ bodyIn.value }, dy = 0f),
                        horizontalArrangement = Arrangement.spacedBy(Swiss.GUTTER.dp),
                    ) {
                        Column(Modifier.width(Swiss.span(if (titles.isEmpty()) 9 else 5)), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            when {
                                !state.ready -> T(
                                    listOfNotNull(
                                        state.error,
                                        "Get a free key at aistudio.google.com on your phone, then press OK on the line above and enter it.",
                                        "Easiest: open the Google TV app on your phone, use its remote’s keyboard, and paste the key.",
                                    ).joinToString("\n"),
                                    SwissType.Body,
                                )
                                state.busy -> T("Looking into it…", SwissType.Body)
                                state.error != null -> T(state.error.orEmpty(), SwissType.Body26)
                                turn != null -> {
                                    T(turn.answer.text, SwissType.Body26, maxLines = if (large) 8 else 9)
                                    if (turn.answer.sources.isNotEmpty()) T("Web: " + turn.answer.sources.joinToString(" · "), SwissType.Meta, maxLines = 1)
                                }
                                else -> T("Ask what to watch, who is in something, or anything else.", SwissType.Body)
                            }
                        }
                        if (titles.isNotEmpty()) Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                            for ((k, t) in titles.withIndex()) {
                                val (line, mine) = t.serviceLine(tmdbMode)
                                PosterCard(
                                    focus, 2 + k, t.posterUrl, if (large) 220.dp else 250.dp, t.ref.name, t.meta, Modifier.weight(1f),
                                    gap = 10.dp, decodeW = 228, decodeH = 342,
                                ) { if (line.isNotEmpty()) ServiceDot(line, mine) }
                            }
                            repeat(4 - titles.size) { Box(Modifier.weight(1f)) }
                        }
                    }
                    Row(Modifier.heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        for ((k, c) in chips.withIndex()) Chip(focus, 2 + titles.size + k, c)
                    }
                }
            }
        }
    }
}
