package app.tapir.agent.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Tapir's palette comes from the Malayan tapir: an ink body with a paper-white saddle.
 * Everything neutral is ink or paper; colour is reserved for the agent screen's state (see
 * [app.tapir.agent.ui.agentscreen.AgentScreenState] and [app.tapir.agent.ui.agentscreen.BorderSignal]):
 * [agent] while the agent works, [attention] (amber) when it waits for the user, [stopped] (red)
 * when it cannot go on. [user] (green) is for the user's own words, not a status.
 */
@Immutable
data class TapirColors(
    val ink: Color,
    val paper: Color,
    val canvas: Color,
    val surface: Color,
    val surfaceMuted: Color,
    val outline: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    /** Bubble for what the user said: ink on light, paper on dark. */
    val userBubble: Color,
    val onUserBubble: Color,
    val agent: Color,
    val agentSoft: Color,
    val user: Color,
    val userSoft: Color,
    val stopped: Color,
    val stoppedSoft: Color,
    /** Amber: the agent waits for the user (a confirmation, a question, a hand-over, a pause). */
    val attention: Color,
    val attentionSoft: Color,
    val idle: Color,
    val idleSoft: Color,
)

private val Ink = Color(0xFF15171A)
private val Paper = Color(0xFFF4F2EC)

private val LightTapirColors = TapirColors(
    ink = Ink,
    paper = Paper,
    canvas = Color(0xFFF7F6F2),
    surface = Color(0xFFFFFFFF),
    surfaceMuted = Color(0xFFEDEBE5),
    outline = Color(0xFFDAD8D0),
    textPrimary = Ink,
    textSecondary = Color(0xFF5D6066),
    textMuted = Color(0xFF8E9197),
    userBubble = Ink,
    onUserBubble = Color(0xFFFAF9F5),
    agent = Color(0xFF4F4FE0),
    agentSoft = Color(0xFFE6E6FB),
    user = Color(0xFF178A4A),
    userSoft = Color(0xFFDDF1E5),
    stopped = Color(0xFFCB3F38),
    stoppedSoft = Color(0xFFF9E1DF),
    attention = Color(0xFFB96A00),
    attentionSoft = Color(0xFFFBEBD2),
    idle = Color(0xFF7C8087),
    idleSoft = Color(0xFFE9E8E3),
)

private val DarkTapirColors = TapirColors(
    ink = Ink,
    paper = Paper,
    canvas = Color(0xFF0E0F11),
    surface = Color(0xFF17181B),
    surfaceMuted = Color(0xFF212327),
    outline = Color(0xFF34373C),
    textPrimary = Color(0xFFF2F1EC),
    textSecondary = Color(0xFFA6A9B0),
    textMuted = Color(0xFF74777E),
    userBubble = Paper,
    onUserBubble = Ink,
    agent = Color(0xFF9494FF),
    agentSoft = Color(0xFF25254D),
    user = Color(0xFF53C88F),
    userSoft = Color(0xFF16382A),
    stopped = Color(0xFFFF7068),
    stoppedSoft = Color(0xFF45201E),
    attention = Color(0xFFFFB240),
    attentionSoft = Color(0xFF3D2A0E),
    idle = Color(0xFF9A9DA4),
    idleSoft = Color(0xFF26282C),
)

private val LocalTapirColors = staticCompositionLocalOf { LightTapirColors }

object TapirTheme {
    val colors: TapirColors
        @Composable @ReadOnlyComposable get() = LocalTapirColors.current
}

private val TapirTypography = Typography(
    titleLarge = TextStyle(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 25.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 21.sp, fontWeight = FontWeight.Normal),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 17.sp, fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
    labelMedium = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
)

private val TapirShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp),
)

@Composable
fun TapirTheme(
    dark: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val colors = if (dark) DarkTapirColors else LightTapirColors
    val scheme = if (dark) {
        darkColorScheme(
            primary = colors.userBubble,
            onPrimary = colors.onUserBubble,
            background = colors.canvas,
            onBackground = colors.textPrimary,
            surface = colors.surface,
            onSurface = colors.textPrimary,
            surfaceVariant = colors.surfaceMuted,
            onSurfaceVariant = colors.textSecondary,
            outline = colors.outline,
            error = colors.stopped,
        )
    } else {
        lightColorScheme(
            primary = colors.userBubble,
            onPrimary = colors.onUserBubble,
            background = colors.canvas,
            onBackground = colors.textPrimary,
            surface = colors.surface,
            onSurface = colors.textPrimary,
            surfaceVariant = colors.surfaceMuted,
            onSurfaceVariant = colors.textSecondary,
            outline = colors.outline,
            error = colors.stopped,
        )
    }
    CompositionLocalProvider(LocalTapirColors provides colors) {
        MaterialTheme(
            colorScheme = scheme,
            typography = TapirTypography,
            shapes = TapirShapes,
            content = content,
        )
    }
}
