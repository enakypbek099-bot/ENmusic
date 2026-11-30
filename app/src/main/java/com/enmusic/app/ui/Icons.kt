package com.enmusic.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

object Ic {
    val HOME = listOf("M3 11l9-8 9 8v9a1 1 0 0 1-1 1h-5v-6H9v6H4a1 1 0 0 1-1-1z")
    val SEARCH = listOf("M4 11a7 7 0 1 0 14 0a7 7 0 1 0-14 0", "M20 20l-4-4")
    val STAR = listOf("M12 3l2.7 5.6 6.1.8-4.5 4.2 1.1 6.1L12 16.8 6.6 19.7l1.1-6.1L3.2 9.4l6.1-.8z")
    val PLUS = listOf("M12 5v14M5 12h14")
    val SHUFFLE = listOf("M16 3h5v5M4 20L21 3M21 16v5h-5M15 15l6 6M4 4l5 5")
    val LIST = listOf("M9 6h12M9 12h12M9 18h12M4 6h.01M4 12h.01M4 18h.01")
    val PREV = listOf("M5 5h2v14H5zM20 5v14L9 12z")
    val PLAY = listOf("M7 4v16l13-8z")
    val PAUSE = listOf("M6 4h4v16H6zM14 4h4v16h-4z")
    val NEXT = listOf("M17 5h2v14h-2zM4 5l11 7L4 19z")
    val RW = listOf("M11 6v12L2.5 12zM21 6v12l-8.5-6z")
    val FW = listOf("M13 6v12l8.5-6zM3 6v12l8.5-6z")
    val VOL_LOW = listOf("M4 9h4l5-4v14l-5-4H4z")
    val VOL_HIGH_FILL = listOf("M3 9h4l5-4v14l-5-4H3z")
    val VOL_HIGH_STROKE = listOf("M15 8a5 5 0 0 1 0 8M18 5a9 9 0 0 1 0 14")
    val LYRICS_STROKE = listOf("M5 3h14a3 3 0 0 1 3 3v8.5a3 3 0 0 1-3 3h-6.6L7.5 21.5v-4H5a3 3 0 0 1-3-3V6a3 3 0 0 1 3-3z")
    val LYRICS_FILL = listOf(
        "M7.1 9.3a1.6 1.6 0 1 0 3.2 0a1.6 1.6 0 1 0-3.2 0",
        "M10.2 9.5c0 1.9-.9 3.1-2.6 3.7l-.5-1c.9-.4 1.4-1 1.5-1.9z",
        "M13.1 9.3a1.6 1.6 0 1 0 3.2 0a1.6 1.6 0 1 0-3.2 0",
        "M16.2 9.5c0 1.9-.9 3.1-2.6 3.7l-.5-1c.9-.4 1.4-1 1.5-1.9z"
    )
    val QUEUE_STROKE = listOf("M9 6h12M9 12h12M9 18h12")
    val QUEUE_FILL = listOf(
        "M3.1 6a1.4 1.4 0 1 0 2.8 0a1.4 1.4 0 1 0-2.8 0",
        "M3.1 12a1.4 1.4 0 1 0 2.8 0a1.4 1.4 0 1 0-2.8 0",
        "M3.1 18a1.4 1.4 0 1 0 2.8 0a1.4 1.4 0 1 0-2.8 0"
    )
    val PHONE = listOf(
        "M20.37 26.91C21.40 26.59 22.12 25.93 22.57 24.87L22.73 24.51L22.73 14.04C22.73 3.58 22.73 3.58 22.62 3.24C22.32 2.28 21.55 1.50 20.56 1.15C20.15 1.00 20.15 1.00 14.03 1.00C7.90 1.00 7.90 1.00 7.52 1.13C6.49 1.50 5.81 2.16 5.45 3.13C5.32 3.48 5.32 3.48 5.31 13.87C5.30 25.45 5.27 24.55 5.63 25.24C6.08 26.10 7.04 26.80 7.98 26.96C8.12 26.99 10.90 27.00 14.17 27.00C19.58 26.99 20.13 26.98 20.37 26.91ZM8.18 25.44C7.67 25.31 7.24 24.96 7.02 24.50C6.90 24.22 6.90 24.22 6.88 14.19C6.87 6.80 6.88 4.07 6.92 3.86C7.03 3.32 7.28 2.99 7.83 2.69C8.14 2.53 8.14 2.53 9.16 2.51C10.30 2.49 10.31 2.49 10.31 2.83C10.31 3.25 10.54 3.61 10.91 3.80C11.14 3.91 11.14 3.91 14.07 3.91C17.24 3.91 17.25 3.91 17.56 3.65C17.78 3.47 17.89 3.25 17.94 2.87C17.96 2.71 18.01 2.56 18.04 2.54C18.08 2.52 18.52 2.51 19.03 2.52C20.10 2.53 20.24 2.57 20.67 2.97C21.01 3.30 21.13 3.57 21.18 4.14C21.26 4.95 21.23 23.86 21.16 24.14C20.96 24.87 20.48 25.32 19.75 25.44C19.43 25.50 8.39 25.49 8.18 25.44Z"
    )
    val GEAR = listOf(
        "M9 12a3 3 0 1 0 6 0a3 3 0 1 0-6 0",
        "M19.4 15a1.7 1.7 0 0 0 .3 1.8l.1.1a2 2 0 1 1-2.8 2.8l-.1-.1a1.7 1.7 0 0 0-1.8-.3 1.7 1.7 0 0 0-1 1.5V21a2 2 0 1 1-4 0v-.1a1.7 1.7 0 0 0-1.1-1.5 1.7 1.7 0 0 0-1.8.3l-.1.1a2 2 0 1 1-2.8-2.8l.1-.1a1.7 1.7 0 0 0 .3-1.8 1.7 1.7 0 0 0-1.5-1H3a2 2 0 1 1 0-4h.1a1.7 1.7 0 0 0 1.5-1.1 1.7 1.7 0 0 0-.3-1.8l-.1-.1a2 2 0 1 1 2.8-2.8l.1.1a1.7 1.7 0 0 0 1.8.3H9a1.7 1.7 0 0 0 1-1.5V3a2 2 0 1 1 4 0v.1a1.7 1.7 0 0 0 1 1.5 1.7 1.7 0 0 0 1.8-.3l.1-.1a2 2 0 1 1 2.8 2.8l-.1.1a1.7 1.7 0 0 0-.3 1.8V9a1.7 1.7 0 0 0 1.5 1H21a2 2 0 1 1 0 4h-.1a1.7 1.7 0 0 0-1.5 1z"
    )
}

@Composable
fun SvgIcon(
    paths: List<String>,
    size: Dp = 24.dp,
    tint: Color = Color.White,
    filled: Boolean = false,
    stroke: Float = 2f,
    fillPaths: List<String> = emptyList(),
    viewBox: Float = 24f,
    evenOdd: Boolean = false
) {
    val parsed = remember(paths, evenOdd) {
        paths.map {
            val p = PathParser().parsePathString(it).toPath()
            if (evenOdd) p.fillType = PathFillType.EvenOdd
            p
        }
    }
    val parsedFill = remember(fillPaths) { fillPaths.map { PathParser().parsePathString(it).toPath() } }
    Canvas(Modifier.size(size)) {
        val s = this.size.width / viewBox
        scale(s, s, pivot = Offset.Zero) {
            parsed.forEach { p ->
                drawPath(
                    p,
                    tint,
                    style = if (filled) Fill else Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
                )
            }
            parsedFill.forEach { p -> drawPath(p, tint, style = Fill) }
        }
    }
}

@Composable
fun LibraryIcon(tint: Color, size: Dp = 22.dp) {
    Canvas(Modifier.size(size)) {
        val s = this.size.width / 24f
        scale(s, s, pivot = Offset.Zero) {
            drawRoundRect(tint, Offset(7f, 2f), Size(10f, 3f), CornerRadius(1.5f))
            drawRoundRect(tint, Offset(4.5f, 6.5f), Size(15f, 4f), CornerRadius(2f))
            drawRoundRect(tint, Offset(2f, 12f), Size(20f, 10f), CornerRadius(4f))
        }
    }
}

@Composable
fun PlaylistsIcon(tint: Color, cut: Color, size: Dp = 22.dp) {
    Canvas(Modifier.size(size)) {
        val s = this.size.width / 24f
        scale(s, s, pivot = Offset.Zero) {
            drawRoundRect(tint, Offset(6.2f, 1.1f), Size(11.6f, 1.5f), CornerRadius(.75f))
            drawRoundRect(tint, Offset(4.2f, 4.2f), Size(15.6f, 1.6f), CornerRadius(.8f))
            drawRoundRect(tint, Offset(2.6f, 7.9f), Size(18.8f, 14.7f), CornerRadius(3.7f))
            drawCircle(cut, 2f, Offset(9.3f, 18.6f))
            drawCircle(cut, 2f, Offset(15.3f, 17.4f))
            drawRect(cut, Offset(9.8f, 12.9f), Size(1.6f, 5.8f))
            drawRect(cut, Offset(15.8f, 11.7f), Size(1.6f, 5.8f))
            drawRect(cut, Offset(9.8f, 11.9f), Size(7.6f, 2.2f))
        }
    }
}

@Composable
fun DotsIcon(tint: Color = Color.White, size: Dp = 26.dp) {
    Canvas(Modifier.size(size)) {
        val s = this.size.width / 24f
        scale(s, s, pivot = Offset.Zero) {
            drawCircle(tint, 1.9f, Offset(5f, 12f))
            drawCircle(tint, 1.9f, Offset(12f, 12f))
            drawCircle(tint, 1.9f, Offset(19f, 12f))
        }
    }
}

@Composable
fun WaveIcon(tint: Color, width: Dp = 13.dp, height: Dp = 10.dp) {
    Canvas(Modifier.size(width, height)) {
        val s = this.size.width / 16f
        scale(s, s, pivot = Offset.Zero) {
            val xs = floatArrayOf(0f, 3f, 6f, 9f, 12f)
            val ys = floatArrayOf(4f, 2f, 0f, 2f, 4f)
            val hs = floatArrayOf(4f, 8f, 12f, 8f, 4f)
            for (i in 0..4) {
                drawRoundRect(tint, Offset(xs[i], ys[i]), Size(1.6f, hs[i]), CornerRadius(.8f))
            }
        }
    }
}
