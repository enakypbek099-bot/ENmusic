package com.enmusic.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.enmusic.app.data.AudioInfo

/**
 * Техническая строка файла над названием: «FLAC · 24-бит · 44.1 kHz · 1736 kbps · Стерео».
 * Только реальные данные из файла, неизвестные пункты не показываются.
 */
@Composable
fun TechInfoLine(info: AudioInfo?, modifier: Modifier = Modifier) {
    val line = info?.techLine().orEmpty()
    if (line.isEmpty()) return
    Text(
        line,
        color = Color(0xB3FFFFFF),
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
        textAlign = TextAlign.Center,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.fillMaxWidth()
    )
}

/** Значок Lossless: три волнистые линии. Рисуется в ячейке 16 x 12, масштабируется под размер. */
@Composable
fun LosslessWaveIcon(tint: Color = Color.White, width: Dp = 16.dp, height: Dp = 12.dp) {
    Canvas(Modifier.size(width, height)) {
        val s = this.size.width / 16f
        scale(s, s, pivot = Offset.Zero) {
            val xs = floatArrayOf(2.6f, 8f, 13.4f)
            for (cx in xs) {
                val path = Path().apply {
                    moveTo(cx, 0.8f)
                    cubicTo(cx + 2.6f, 3.4f, cx - 2.6f, 8.6f, cx, 11.2f)
                }
                drawPath(
                    path,
                    tint,
                    style = Stroke(width = 1.5f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                )
            }
        }
    }
}

/** Компактный индикатор под полосой прогресса: «Hi-Res Lossless» или «Lossless». */
@Composable
fun HiResLosslessIndicator(hiRes: Boolean) {
    val shape = RoundedCornerShape(10.dp)
    Row(
        Modifier
            .height(22.dp)
            .clip(shape)
            .background(C.Badge)
            .border(1.dp, C.BadgeLine, shape)
            .padding(horizontal = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        LosslessWaveIcon(Color.White)
        Spacer(Modifier.width(6.dp))
        Text(
            if (hiRes) "Hi-Res Lossless" else "Lossless",
            color = Color.White,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.2.sp,
            maxLines = 1
        )
    }
}
