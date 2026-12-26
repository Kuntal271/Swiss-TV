package com.swissdark.launcher.feature.search

import android.view.KeyEvent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.swissdark.launcher.core.design.LocalScreenProgress
import com.swissdark.launcher.core.design.LocalTypeScale
import com.swissdark.launcher.core.design.Motion
import com.swissdark.launcher.core.design.Swiss
import com.swissdark.launcher.core.design.SwissType
import com.swissdark.launcher.core.design.T
import com.swissdark.launcher.core.design.TextButton
import com.swissdark.launcher.core.design.dealt
import com.swissdark.launcher.core.design.rememberArrival
import com.swissdark.launcher.core.focus.DpadKey
import com.swissdark.launcher.core.focus.FocusScreenState
import com.swissdark.launcher.core.focus.rememberFocusScreen
import com.swissdark.launcher.domain.AskAnswer
import com.swissdark.launcher.domain.AskEngine
import com.swissdark.launcher.domain.AskException
import com.swissdark.launcher.domain.AskTurn
import com.swissdark.launcher.domain.SearchHit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One conversation. The app holds it, so it is still there when Back returns from a title page. */
@Stable
class AskState(private val engine: AskEngine, private val scope: CoroutineScope) {
    val turns = mutableStateListOf<AskTurn>()
    var question by mutableStateOf("")
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    /** The microphone starts by itself once per conversation. */
    internal var greeted = false
    private var job: Job? = null

    /** False: there is no key, or Gemini refused it, and the sheet asks for one. */
    var ready by mutableStateOf(engine.ready)
        private set

    /** A key was stored: asks the refused question again, if there was one. */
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
                error = "That didn’t work. Try again in a moment."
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

private val examples = listOf("A thriller for tonight", "Something funny under two hours", "New series this month")

// Focus indices: the field, the microphone, the titles, then the phrases.
private const val FIELD = 0
private const val MIC = 1
private const val BODY = 2

/**
 * Ask Gemini, by voice or keyboard: a sheet that rises over Home. The question sits at the top of
 * it, clear of the on-screen keyboard.
 */
@Composable
fun AskOverlay(state: AskState, tmdbMode: Boolean, actions: AskActions, active: Boolean) {
    var listening by remember { mutableStateOf(false) }
    var unheard by remember { mutableStateOf(false) }

    val turn = if (state.busy || state.error != null) null else state.turns.lastOrNull()
    val titles = turn?.answer?.titles.orEmpty()
    val phrases = when {
        !state.ready || state.busy -> emptyList()
        turn != null -> turn.answer.followUps
        state.error != null -> listOf("Ask again")
        else -> examples
    }
    val phrase0 = BODY + titles.size
    val focus = rememberFocusScreen(phrase0 + phrases.size, initial = if (titles.isNotEmpty()) BODY else if (state.ready) MIC else FIELD, active = active)
    val fieldOn = remember(focus) { focus.isFocused(FIELD) }
    val keyboard = rememberTvKeyboard(focus, fieldOn, active) { hide ->
        for (wait in longArrayOf(0, 16, 16, 150, 350)) {
            delay(wait)
            hide()
        }
    }
    fun submit() {
        keyboard.close()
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
    // Without a key there is no microphone to stand on.
    LaunchedEffect(state.ready) { if (!state.ready) focus.focus(FIELD) }
    LaunchedEffect(turn) {
        if (turn != null && titles.size + phrases.size > 0 && focus.focused < BODY) focus.focus(BODY)
    }

    focus.onClick = { i ->
        when {
            i == FIELD -> { if (listening) stopVoice(); keyboard.open() }
            i == MIC -> if (listening) stopVoice() else startVoice()
            i < phrase0 -> turn?.let { actions.openTitle(titles[i - BODY], "You asked “${it.question}”") }
            else -> phrases.getOrNull(i - phrase0)?.let {
                if (listening) stopVoice()
                state.ask(if (state.error != null) state.question else it)
            }
        }
    }
    // The microphone is far to the right of the phrases, so the graph would pick the longest one.
    focus.redirect = { from, to, dir -> if (from == MIC && dir == DpadKey.DOWN && titles.isEmpty()) BODY else to }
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

    val progress = LocalScreenProgress.current
    Box(
        Modifier.offset(y = SHEET_TOP).fillMaxWidth().height(1080.dp - SHEET_TOP)
            .graphicsLayer { translationY = size.height * (1f - progress()) }
            .drawBehind { drawRect(Swiss.Shade) },
    ) {
        Row(
            Modifier.padding(start = Swiss.MARGIN_X.dp - FIELD_INSET, end = (Swiss.MARGIN_X - 22).dp, top = 36.dp).fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            QueryField(
                focus, keyboard, fieldOn.value,
                text = state.question,
                placeholder = when {
                    !state.ready -> "Your Gemini key"
                    listening -> "Listening"
                    unheard -> "Didn’t catch that"
                    else -> "Ask anything"
                },
                letters = if (listening) Letters.LISTENING else if (state.busy) Letters.THINKING else Letters.STILL,
                width = FIELD_W, sizes = FIELD_SIZES,
                onChange = { state.question = it },
                onSubmit = ::submit,
                modifier = Modifier.width(FIELD_W + FIELD_INSET * 2).height(FIELD_H),
            )
            if (state.ready) Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                TextButton(focus, MIC, if (listening) "Stop" else if (unheard) "Try again" else "Speak", glyph = "mic")
            }
        }
        val body = Modifier.offset(Swiss.MARGIN_X.dp, BODY_TOP)
        when {
            !state.ready -> Column(body.width(Swiss.span(9)), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                state.error?.let { T(it, SwissType.Heading) }
                RisingText(KEY_HELP, SwissType.Text)
            }
            state.busy -> RisingText("Looking that up", SwissType.Text, body)
            turn != null -> Answer(focus, turn.answer, tmdbMode, body)
        }
        if (turn == null) Column(Modifier.offset(WORD_X, BODY_TOP)) {
            if (state.ready) state.error?.let { RisingText(it, SwissType.Heading, Modifier.padding(start = 22.dp, bottom = 20.dp).width(Swiss.span(10))) }
            for ((k, p) in phrases.withIndex()) key(p) {
                val arrival = rememberArrival(Unit, Motion.STAGGER * (k * 2 + 4))
                TextButton(focus, phrase0 + k, p, Modifier.dealt({ arrival.value }), style = if (state.error == null) ExampleText else SwissType.Heading)
            }
        } else Row(Modifier.align(Alignment.BottomStart).padding(start = WORD_X, end = WORD_X, bottom = 32.dp)) {
            for ((k, p) in phrases.withIndex()) key(p) {
                val arrival = rememberArrival(Unit, Motion.STAGGER * (k + 6))
                TextButton(focus, phrase0 + k, p, Modifier.weight(1f, fill = false).dealt({ arrival.value }))
            }
        }
    }
}

/** What Gemini said, and beside it the titles it means. */
@Composable
private fun Answer(focus: FocusScreenState, answer: AskAnswer, tmdbMode: Boolean, modifier: Modifier) {
    val titles = answer.titles
    val large = LocalTypeScale.current > 1.2f
    val textSpan = if (titles.isEmpty()) 9 else if (large) 6 else 5
    Box(modifier) {
        Column(Modifier.width(Swiss.span(textSpan)), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            RisingText(answer.text, if (titles.isEmpty()) AloneText else if (large) SwissType.Text else AnswerText, maxLines = if (large) 8 else 10)
            val sites = when (answer.sources.size) {
                0 -> ""
                1 -> " It read ${answer.sources[0]}."
                else -> " It read ${answer.sources.dropLast(1).joinToString(", ")} and ${answer.sources.last()}."
            }
            T("Gemini can be wrong.$sites", SwissType.Small, color = Swiss.Muted, maxLines = 2)
        }
        val left = Swiss.span(textSpan) + Swiss.GUTTER.dp * 2
        val tile = (1920.dp - Swiss.MARGIN_X.dp * 2 - left - Swiss.GUTTER.dp * 3) / 4
        for ((k, t) in titles.withIndex()) key(t.key) {
            Placed(left + (tile + Swiss.GUTTER.dp) * k, 0.dp, k + 3) {
                TitleTile(focus, BODY + k, BODY until BODY + titles.size, t, tmdbMode, tile, serviceLines = if (large) 2 else 1, nameStyle = if (large) SwissType.Small else SwissType.Name)
            }
        }
    }
}

private const val KEY_HELP =
    "Ask needs a Gemini key, which is free. Make one on your phone at aistudio.google.com, then press OK on the line above and enter it. " +
        "The easy way is to paste it: open the Google TV app on your phone and use the keyboard on its remote."

private val AnswerText = SwissType.Text.copy(fontSize = 34.sp, lineHeight = 45.sp)

/** An answer with no titles beside it has room to be larger. */
private val AloneText = SwissType.Text.copy(fontSize = 36.sp, lineHeight = 48.sp)

private val ExampleText = SwissType.Poster.copy(fontSize = 100.sp, lineHeight = 108.sp)

private val SHEET_TOP = 220.dp
private val FIELD_W = 1400.dp
private val FIELD_H = 150.dp
private val FIELD_SIZES = intArrayOf(124, 110, 98, 86, 76, 66, 58, 50)
private val BODY_TOP = 222.dp
private val WORD_X = (Swiss.MARGIN_X - 22).dp
