package app.tapir.agent.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.tapir.agent.ui.theme.TapirTheme

/**
 * The Tapir mascot: a side-on Malayan tapir reduced to a rounded ink body, a paper saddle,
 * a drooping snout and one eye. It always sits on a paper disc so the two-tone reads the
 * same in light and dark themes.
 */
@Composable
fun TapirMascot(modifier: Modifier = Modifier, size: Dp = 40.dp) {
    val colors = TapirTheme.colors
    val ink = colors.ink
    val paper = colors.paper
    val rim = colors.outline
    Canvas(modifier.size(size)) {
        val s = this.size.minDimension
        drawCircle(paper, radius = s / 2f)
        drawCircle(rim, radius = s / 2f - s * 0.012f, style = Stroke(s * 0.024f))

        // Body: a pill, facing left.
        val body = Rect(s * 0.25f, s * 0.34f, s * 0.84f, s * 0.68f)
        val bodyPath = Path().apply {
            addRoundRect(RoundRect(body, CornerRadius(body.height / 2f)))
        }
        drawPath(bodyPath, ink)
        // Saddle: the white band over the back half.
        clipPath(bodyPath) {
            drawRect(
                paper,
                topLeft = Offset(s * 0.52f, body.top),
                size = Size(s * 0.20f, body.height),
            )
        }
        // Outline keeps the saddle from dissolving into the disc.
        drawPath(bodyPath, ink, style = Stroke(s * 0.03f))
        // Snout: a short trunk curling down from the front.
        val snout = Path().apply {
            moveTo(s * 0.31f, s * 0.47f)
            quadraticTo(s * 0.16f, s * 0.50f, s * 0.19f, s * 0.66f)
        }
        drawPath(snout, ink, style = Stroke(s * 0.10f, cap = StrokeCap.Round))
        // Ear.
        drawCircle(ink, radius = s * 0.055f, center = Offset(s * 0.40f, s * 0.335f))
        // Legs.
        val legTop = s * 0.62f
        val legBottom = s * 0.80f
        for (x in listOf(0.37f, 0.47f, 0.66f, 0.76f)) {
            drawLine(ink, Offset(s * x, legTop), Offset(s * x, legBottom), s * 0.075f, StrokeCap.Round)
        }
        // Eye.
        drawCircle(paper, radius = s * 0.028f, center = Offset(s * 0.345f, s * 0.445f))
    }
}
