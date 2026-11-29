package app.tapir.agent.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import app.tapir.agent.ui.theme.TapirTheme

/*
 * What the user and the agent said, drawn the same way in Tapir's chat screen and in the floating
 * panel over the real screen.
 */

/** What the user said: a green bubble on the right. */
@Composable
internal fun UserBubble(text: String) {
    val colors = TapirTheme.colors
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Text(
            text,
            color = colors.onUserBubble,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier
                .widthIn(max = 300.dp)
                .clip(RoundedCornerShape(22.dp, 22.dp, 6.dp, 22.dp))
                .background(colors.userBubble)
                .padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}

/**
 * What the agent said: plain text on the left, with what a service said under it ([detail]).
 *
 * @param selectableDetail the detail can be selected and copied. False in the floating panel,
 *   whose window does not take focus (selection handles there would not work).
 */
@Composable
internal fun AgentText(text: String, detail: String? = null, selectableDetail: Boolean = true) {
    Column(Modifier.padding(end = 28.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text,
            color = TapirTheme.colors.textPrimary,
            style = MaterialTheme.typography.bodyLarge,
        )
        // What the service said, verbatim and selectable so it can be copied.
        if (detail != null) {
            val shown: @Composable () -> Unit = {
                Text(detail, color = TapirTheme.colors.textMuted, style = MaterialTheme.typography.bodySmall)
            }
            if (selectableDetail) SelectionContainer { shown() } else shown()
        }
    }
}
