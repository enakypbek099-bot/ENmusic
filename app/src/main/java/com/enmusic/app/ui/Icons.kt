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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

object Ic {
    val HOME = listOf("M3 11l9-8 9 8v9a1 1 0 01-1 1h-5v-6H9v6H4a1 1 0 01-1-1z")
    val SEARCH = listOf("M4 11a7 7 0 1014 0a7 7 0 10-14 0", "M20 20l-4-4")
    val STAR = listOf("M12 3l2.7 5.6 6.1.8-4.5 4.2 1.1 6.1L12 16.8 6.6 19.7l1.1-6.1L3.2 9.4l6.1-.8z")
    val PLUS = listOf("M12 5v14M5 12h14")
    val SHUFFLE = listOf("M16 3h5v5M4 20L21 3M21 16v5h-5M15 15l6 6M4 4l5 5")
    val LIST = listOf("M9 6h12M9 12h12M9 18h12M4 6h.01M4 12h.01M4 18h.01")
    val PREV = listOf("M5 5h2v14H5zM20 5v14L9 12z")
    val PLAY = listOf("M7 4v16l13-8z")
    val PAUSE = listOf("M6 4h4v16H6zM14 4h4v16h-4z")
    val NEXT = listOf("M17 5h2v14h-2zM4 5l11 7L4 19z")
    val GEAR = listOf(
        "M9 12a3 3 0 106 0a3 3 0 10-6 0",
        "M19.4 15a1.7 1.7 0 00.3 1.8l.1.1a2 2 0 11-2.8 2.8l-.1-.1a1.7 1.7 0 00-1.8-.3 1.7 1.7 0 00-1 1.5V21a2 2 0 11-4 0v-.1a1.7 1.7 0 00-1.1-1.5 1.7 1.7 0 00-1.8.3l-.1.1a2 2 0 11-2.8-2.8l.1-.1a1.7 1.7 0 00.3-1.8 1.7 1.7 0 00-1.5-1H3a2 2 0 110-4h.1a1.7 1.7 0 001.5-1.1 1.7 1.7 0 00-.3-1.8l-.1-.1a2 2 0 112.8-2.8l.1.1a1.7 1.7 0 001.8.3H9a1.7 1.7 0 001-1.5V3a2 2 0 114 0v.1a1.7 1.7 0 001 1.5 1.7 1.7 0 001.8-.3l.1-.1a2 2 0 112.8 2.8l-.1.1a1.7 1.7 0 00-.3 1.8V9a1.7 1.7 0 001.5 1H21a2 2 0 110 4h-.1a1.7 1.7 0 00-1.5 1z"
    )
}

@Composable
fun SvgIcon(
    paths: List<String>,
    size: Dp = 24.dp,
    tint: Color = Color.White,
    filled: Boolean = false,
    stroke: Float = 2f
) {
    val parsed = remember(paths) { paths.map { PathParser().parsePathString(it).toPath() } }
    Canvas(Modifier.size(size)) {
        val s = this.size.width / 24f
        scale(s, s, pivot = Offset.Zero) {
            parsed.forEach { p ->
                drawPath(
                    p,
                    tint,
                    style = if (filled) Fill else Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
                )
            }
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
