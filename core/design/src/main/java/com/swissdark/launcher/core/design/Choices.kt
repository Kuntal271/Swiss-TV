package com.swissdark.launcher.core.design

import android.view.KeyEvent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.unit.dp
import com.swissdark.launcher.core.focus.rememberFocusScreen

class Choice(val text: String, val act: () -> Unit)

/**
 * A question along the bottom of the screen, over everything: a dark strip that comes up from the
 * edge. The first choice has focus. Back, Menu or any choice closes it.
 */
@Composable
fun Choices(question: String, choices: List<Choice>, active: Boolean, close: () -> Unit) {
    val menu = rememberFocusScreen(choices.size, active = active)
    menu.onClick = { i -> close(); choices[i].act() }
    menu.onOtherKey = { e ->
        val ours = e.keyCode == KeyEvent.KEYCODE_BACK || e.keyCode == KeyEvent.KEYCODE_MENU
        if (ours && e.action == KeyEvent.ACTION_UP) close()
        ours
    }
    val up = rememberArrival(question, spec = Motion.wipe())
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Row(
            Modifier.fillMaxWidth().height(STRIP).dealt({ up.value }, dy = 180f).drawBehind { drawRect(Swiss.Shade) }
                .padding(start = Swiss.MARGIN_X.dp, end = (Swiss.MARGIN_X - 22).dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            T(question, SwissType.Heading, Modifier.weight(1f), maxLines = 1)
            for ((i, c) in choices.withIndex()) TextButton(menu, i, c.text)
        }
    }
}

private val STRIP = 180.dp
