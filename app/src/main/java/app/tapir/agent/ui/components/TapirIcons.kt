package app.tapir.agent.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Tapir's own line icons, drawn on a 24-unit grid with a 1.8 stroke and round ends.
 * Kept in code so the app ships no icon library.
 */
object TapirIcons {
    val Menu = icon("Menu") {
        line(4f, 7f, 20f, 7f); line(4f, 12f, 20f, 12f); line(4f, 17f, 14f, 17f)
    }
    val Screen = icon("Screen") {
        roundRect(7f, 3f, 17f, 21f, 2.4f); line(11f, 18f, 13f, 18f)
    }
    val ArrowUp = icon("ArrowUp") {
        line(12f, 19f, 12f, 5.5f); moveTo(6.5f, 11f); lineTo(12f, 5.5f); lineTo(17.5f, 11f)
    }
    val Chat = icon("Chat") {
        moveTo(6.5f, 5f); horizontalLineTo(17.5f); quadTo(20f, 5f, 20f, 7.5f)
        verticalLineTo(13.5f); quadTo(20f, 16f, 17.5f, 16f); horizontalLineTo(11f)
        lineTo(7f, 19.5f); verticalLineTo(16f); horizontalLineTo(6.5f)
        quadTo(4f, 16f, 4f, 13.5f); verticalLineTo(7.5f); quadTo(4f, 5f, 6.5f, 5f); close()
    }
    /** The chat bubble with a plus: a new conversation. */
    val NewChat = icon("NewChat") {
        moveTo(6.5f, 5f); horizontalLineTo(17.5f); quadTo(20f, 5f, 20f, 7.5f)
        verticalLineTo(13.5f); quadTo(20f, 16f, 17.5f, 16f); horizontalLineTo(11f)
        lineTo(7f, 19.5f); verticalLineTo(16f); horizontalLineTo(6.5f)
        quadTo(4f, 16f, 4f, 13.5f); verticalLineTo(7.5f); quadTo(4f, 5f, 6.5f, 5f); close()
        line(12f, 8f, 12f, 13f); line(9.5f, 10.5f, 14.5f, 10.5f)
    }
    val History = icon("History") {
        circle(12f, 12f, 8.5f); moveTo(12f, 7.5f); lineTo(12f, 12f); lineTo(15f, 14f)
    }
    val Bell = icon("Bell") {
        moveTo(6f, 16f); verticalLineTo(11f); quadTo(6f, 5f, 12f, 5f); quadTo(18f, 5f, 18f, 11f)
        verticalLineTo(16f); lineTo(19.5f, 18f); horizontalLineTo(4.5f); close()
        moveTo(10.2f, 20.6f); quadTo(12f, 21.6f, 13.8f, 20.6f)
    }
    val Settings = icon("Settings") {
        line(4.5f, 8f, 12.5f, 8f); circle(15f, 8f, 2.2f); line(17.5f, 8f, 19.5f, 8f)
        line(4.5f, 16f, 6.5f, 16f); circle(9f, 16f, 2.2f); line(11.5f, 16f, 19.5f, 16f)
    }
    val Touch = icon("Touch") {
        circle(12f, 9.5f, 2.3f)
        moveTo(6f, 10f); arcTo(6f, 6f, 0f, false, true, 18f, 10f)
        line(12f, 12f, 12f, 20.5f)
    }
    val Stop = icon("Stop") {
        roundRect(6.5f, 6.5f, 17.5f, 17.5f, 2.6f)
    }
    /** Continue: a play triangle, as wide as the stop square. */
    val Play = icon("Play") {
        moveTo(8f, 5.8f); lineTo(18.2f, 12f); lineTo(8f, 18.2f); close()
    }
    val ChevronDown = icon("ChevronDown") {
        moveTo(6f, 9.5f); lineTo(12f, 15.5f); lineTo(18f, 9.5f)
    }
    val ChevronUp = icon("ChevronUp") {
        moveTo(6f, 14.5f); lineTo(12f, 8.5f); lineTo(18f, 14.5f)
    }
    val ChevronRight = icon("ChevronRight") {
        moveTo(9.5f, 6f); lineTo(15.5f, 12f); lineTo(9.5f, 18f)
    }
    val ChevronLeft = icon("ChevronLeft") {
        moveTo(14.5f, 6f); lineTo(8.5f, 12f); lineTo(14.5f, 18f)
    }
    val Check = icon("Check") {
        moveTo(5.5f, 12.5f); lineTo(10f, 17f); lineTo(18.5f, 7.5f)
    }

    /** Show a hidden value. */
    val Eye = icon("Eye") {
        moveTo(3f, 12f); quadTo(12f, 3.5f, 21f, 12f); quadTo(12f, 20.5f, 3f, 12f); close()
        circle(12f, 12f, 2.8f)
    }

    /** Hide it again: the eye, struck through. */
    val EyeOff = icon("EyeOff") {
        moveTo(3f, 12f); quadTo(12f, 3.5f, 21f, 12f); quadTo(12f, 20.5f, 3f, 12f); close()
        circle(12f, 12f, 2.8f)
        line(4.5f, 4.5f, 19.5f, 19.5f)
    }

    /** Paste: a clipboard. */
    /** A bin: the lid line with a small handle, and the body narrowing to rounded bottom corners. */
    val Trash = icon("Trash") {
        line(4.5f, 7f, 19.5f, 7f)
        moveTo(9.5f, 7f); verticalLineTo(5.5f); quadTo(9.5f, 4.5f, 10.5f, 4.5f)
        horizontalLineTo(13.5f); quadTo(14.5f, 4.5f, 14.5f, 5.5f); verticalLineTo(7f)
        moveTo(6.5f, 7f); lineTo(7.3f, 18f); quadTo(7.5f, 20f, 9.5f, 20f)
        horizontalLineTo(14.5f); quadTo(16.5f, 20f, 16.7f, 18f); lineTo(17.5f, 7f)
    }
    val Paste = icon("Paste") {
        roundRect(5.5f, 5f, 18.5f, 21f, 2.4f)
        roundRect(9f, 3f, 15f, 7f, 1.2f)
        line(9f, 12f, 15f, 12f); line(9f, 16f, 13.5f, 16f)
    }

    /** The mascot's outline: a side-on tapir facing left, its saddle, snout, ear and legs. */
    val Tapir = icon("Tapir") {
        roundRect(6.5f, 8f, 20.5f, 15.5f, 3.75f)
        line(13f, 8f, 13f, 15.5f); line(17f, 8f, 17f, 15.5f)
        moveTo(7f, 11f); quadTo(3.6f, 11.6f, 4.3f, 15.6f)
        circle(9.6f, 7f, 0.9f)
        line(9.5f, 15.5f, 9.5f, 19f); line(12f, 15.5f, 12f, 19f)
        line(16f, 15.5f, 16f, 19f); line(18.5f, 15.5f, 18.5f, 19f)
    }

    private fun icon(name: String, shape: PathBuilder.() -> Unit): ImageVector =
        ImageVector.Builder(
            name = "Tapir.$name",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
                pathBuilder = shape,
            )
        }.build()

    private fun PathBuilder.line(x1: Float, y1: Float, x2: Float, y2: Float) {
        moveTo(x1, y1); lineTo(x2, y2)
    }

    private fun PathBuilder.circle(cx: Float, cy: Float, r: Float) {
        moveTo(cx - r, cy)
        arcTo(r, r, 0f, true, true, cx + r, cy)
        arcTo(r, r, 0f, true, true, cx - r, cy)
        close()
    }

    private fun PathBuilder.roundRect(l: Float, t: Float, r: Float, b: Float, radius: Float) {
        moveTo(l + radius, t); horizontalLineTo(r - radius); quadTo(r, t, r, t + radius)
        verticalLineTo(b - radius); quadTo(r, b, r - radius, b)
        horizontalLineTo(l + radius); quadTo(l, b, l, b - radius)
        verticalLineTo(t + radius); quadTo(l, t, l + radius, t); close()
    }
}
