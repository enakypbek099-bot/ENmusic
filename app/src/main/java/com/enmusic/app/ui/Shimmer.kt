package com.enmusic.app.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp

private val ShimDim = Color(0x47FFFFFF)

@Composable
private fun shimmerPhase(): Float {
    val tr = rememberInfiniteTransition(label = "shm")
    val p by tr.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1150, easing = LinearEasing)),
        label = "shmp"
    )
    return p
}

private fun shimmerBrush(w: Float, phase: Float): Brush {
    val from = -2.08f * w
    val to = 0.48f * w
    val left = from + (to - from) * phase
    return Brush.horizontalGradient(
        0.25f to ShimDim,
        0.5f to Color.White,
        0.75f to ShimDim,
        startX = left,
        endX = left + 2.6f * w
    )
}

@Composable
fun ShimmerText(
    text: String,
    fontSize: TextUnit,
    fontWeight: FontWeight,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    lineHeight: TextUnit = TextUnit.Unspecified
) {
    var w by remember { mutableFloatStateOf(0f) }
    val phase = shimmerPhase()
    val brush: Brush = if (w > 0f) shimmerBrush(w, phase) else SolidColor(Color.White)
    BasicText(
        text,
        modifier = Modifier.onSizeChanged { w = it.width.toFloat() },
        style = TextStyle(
            brush = brush,
            fontSize = fontSize,
            fontWeight = fontWeight,
            letterSpacing = letterSpacing,
            lineHeight = lineHeight
        ),
        maxLines = 1,
        softWrap = false
    )
}

@Composable
fun ShimmerWave(width: Dp = 13.dp, height: Dp = 10.dp) {
    val phase = shimmerPhase()
    Canvas(Modifier.size(width, height)) {
        val s = this.size.width / 16f
        val brush = shimmerBrush(16f, phase)
        scale(s, s, pivot = Offset.Zero) {
            val xs = floatArrayOf(0f, 3f, 6f, 9f, 12f)
            val ys = floatArrayOf(4f, 2f, 0f, 2f, 4f)
            val hs = floatArrayOf(4f, 8f, 12f, 8f, 4f)
            for (i in 0..4) {
                drawRoundRect(brush, Offset(xs[i], ys[i]), Size(1.6f, hs[i]), CornerRadius(.8f))
            }
        }
    }
}
