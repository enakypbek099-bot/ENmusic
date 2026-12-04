package com.enmusic.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.enmusic.app.AppViewModel
import com.enmusic.app.data.CoverCache
import com.enmusic.app.player.AudioFx
import com.enmusic.app.player.FxGroup
import com.enmusic.app.player.FxState
import com.enmusic.app.player.HeadphoneEq
import com.enmusic.app.player.SpectrumTap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

private val HpBlue = Color(0xFF3B8EEA)
private val HpBarBase = Color(0xFF3A86D6)
private val HpBarWarm = Color(0xFFF2A93B)
private val HpCurve = Color(0xFF5CC8FF)
private val HpTeal = Color(0xFF4FD6C0)
private val HpOrange = Color(0xFFF2A23A)
private val HpCool = Color(0xFF4DA3FF)

/** Цвет кривой и точек: ровно — бирюзовый, подъём — оранжевый, спад — холодный синий. */
private fun hpTone(g: Float): Color =
    if (g >= 0f) lerp(HpTeal, HpOrange, (g / 5f).coerceIn(0f, 1f)) else lerp(HpTeal, HpCool, (-g / 5f).coerceIn(0f, 1f))

/** Изменение настроек эквалайзера наушников; если включены мешающие функции, сначала спрашивает. */
private fun hpSet(f: (FxState) -> FxState) {
    SettingsNav.gate(FxGroup.EQ, hp = true) { AudioFx.update(f) }
}

@Composable
fun HeadphoneEqPage() {
    val vm: AppViewModel = viewModel()
    val s = AudioFx.state
    DisposableEffect(Unit) {
        SpectrumTap.clear()
        SpectrumTap.enabled = true
        onDispose {
            SpectrumTap.enabled = false
            SpectrumTap.clear()
        }
    }
    SettingsPage(
        "Эквалайзер наушников",
        onBack = { SettingsNav.back() },
        trailing = {
            EnSwitch(s.hpOn) {
                SettingsNav.gate(FxGroup.EQ, hp = true) { AudioFx.update { it.copy(hpOn = !it.hpOn) } }
            }
        }
    ) {
        Dim(!s.hpOn) {
            Column {
                SetGroup {
                    HpModeRow("Рекомендованный", s.hpMode == 0, false) {
                        hpSet { it.copy(hpMode = 0) }
                    }
                    HpModeRow("Пользовательский", s.hpMode == 1, true) {
                        hpSet {
                            if (it.hpMode == 1) {
                                it
                            } else {
                                val v = HeadphoneEq.values(it)
                                it.copy(hpMode = 1, hpLo = v[0], hpMid = v[1], hpHi = v[2])
                            }
                        }
                    }
                }
                if (s.hpMode == 0) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        HeadphoneEq.PRESETS.forEach { p ->
                            HpChip(p.title, HeadphoneEq.presetOf(s).id == p.id) {
                                hpSet { it.copy(hpPreset = p.id) }
                            }
                        }
                    }
                }
                HpCurveCard(vm, s)
                if (s.hpMode == 1) {
                    EqHint("Тяните точки НЧ, СЧ и ВЧ вверх и вниз. Низкие — бас и глубина, средние — голос и инструменты, высокие — чёткость и воздух.")
                }
                if (!s.hpHere) {
                    EqHint("Сейчас наушники не подключены, эквалайзер заработает, когда они появятся.")
                }
            }
        }
    }
}

@Composable
private fun HpModeRow(title: String, on: Boolean, divider: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .drawBehind {
                if (divider) drawRect(SetLine, Offset.Zero, Size(size.width, 1.dp.toPx()))
            }
            .pressFade(onClick)
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        if (on) SvgIcon(listOf("M5 12.5l4.5 4.5L19 7.5"), 22.dp, HpBlue, stroke = 2.4f)
    }
}

@Composable
private fun HpChip(text: String, on: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    Box(
        Modifier
            .height(36.dp)
            .clip(shape)
            .background(if (on) Color(0xEBFFFFFF) else SetBg)
            .border(1.dp, if (on) Color.Transparent else SetLine, shape)
            .noRipple(onClick)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            color = if (on) Color(0xFF111111) else Color.White,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
    }
}

@Composable
private fun HpCurveCard(vm: AppViewModel, s: FxState) {
    val shape = RoundedCornerShape(24.dp)
    val track = vm.tracks.firstOrNull { it.id == vm.currentId }
    val cover = if (track != null) CoverCache.peek(track) else null
    val vals = HeadphoneEq.values(s)
    val custom = s.hpMode == 1
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    var active by remember { mutableIntStateOf(0) }
    var frame by remember { mutableLongStateOf(0L) }
    val playing = vm.isPlaying && track != null
    val playingNow by rememberUpdatedState(playing)
    // сглаженные значения полос: быстро растут, плавно падают
    val shown = remember { FloatArray(SpectrumTap.BARS) }
    LaunchedEffect(Unit) {
        while (true) {
            withFrameNanos { t ->
                val src = SpectrumTap.bars
                for (b in shown.indices) {
                    val target = if (playingNow) src[b] else 0f
                    val old = shown[b]
                    shown[b] = old + (target - old) * (if (target > old) 0.55f else 0.16f)
                }
                frame = t
            }
        }
    }

    Column(
        Modifier
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .fillMaxWidth()
            .clip(shape)
            .background(SetBg)
            .border(1.dp, SetLine, shape)
            .padding(start = 14.dp, end = 14.dp, top = 14.dp, bottom = 14.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFF2A2A2E))
            ) {
                if (track != null) FadeImage(cover, Modifier.fillMaxWidth().height(36.dp), null, track.id, Alignment.Center)
            }
            Spacer(Modifier.width(12.dp))
            Text(
                track?.title ?: "Ничего не играет",
                color = Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                modifier = Modifier.weight(1f)
            )
            Box(
                Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(Color(0x24FFFFFF))
                    .noRipple { if (track != null) vm.togglePlay() },
                contentAlignment = Alignment.Center
            ) {
                SvgIcon(if (playing) Ic.PAUSE else Ic.PLAY, 14.dp, HpBlue, filled = true)
            }
        }
        Spacer(Modifier.height(8.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .height(200.dp)
                .onSizeChanged { boxSize = it }
                .touchDrag(
                    onDown = { p ->
                        if (boxSize.width > 0) {
                            active = (p.x / boxSize.width * 3f).toInt().coerceIn(0, 2)
                            setPoint(active, p.y, boxSize.height)
                        }
                    },
                    onMove = { p -> if (boxSize.width > 0) setPoint(active, p.y, boxSize.height) },
                    accept = { custom }
                )
        ) {
            Canvas(Modifier.fillMaxWidth().height(200.dp)) {
                val tick = frame
                val w = this.size.width
                val h = this.size.height
                val cy = h * 0.5f
                val half = h * 0.40f
                val n = SpectrumTap.BARS
                val slot = w / n
                val barW = slot * 0.46f
                val t = tick / 1_000_000_000.0

                // подсветка колонки СЧ и пунктирные направляющие НЧ, СЧ, ВЧ
                drawRoundRect(
                    Color(0x12FFFFFF),
                    Offset(w / 3f, 4.dp.toPx()),
                    Size(w / 3f, h - 8.dp.toPx()),
                    CornerRadius(12.dp.toPx())
                )
                val dash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))
                for (i in 0 until 3) {
                    val gx = w * (1f + 2f * i) / 6f
                    drawLine(
                        Color(0x40FFFFFF),
                        Offset(gx, 6.dp.toPx()),
                        Offset(gx, h - 6.dp.toPx()),
                        strokeWidth = 1.dp.toPx(),
                        pathEffect = dash
                    )
                }

                // полосы спектра сидят на самой кривой и расходятся от неё вверх и вниз
                var sum = 0f
                for (b in 0 until n) sum += shown[b]
                val live = sum > 0.05f
                for (b in 0 until n) {
                    val u = (b + 0.5f) / n
                    val x = u * w
                    val g = HeadphoneEq.curveAt(u, vals[0], vals[1], vals[2])
                    val f = 20.0 * 1000.0.pow(u.toDouble())
                    val gTot = g + HeadphoneEq.baseDb(f).toFloat()
                    val yc = cy - g / HeadphoneEq.RANGE * half
                    var amp = when {
                        live -> shown[b].pow(1.7f)
                        playing -> (0.30f + 0.22f * sin(t * 3.1 + b * 0.5).toFloat()) * (1f - 0.7f * b / n)
                        else -> 0.05f
                    }
                    amp = (amp * 10.0.pow(gTot / 30.0).toFloat()).coerceIn(0.03f, 1f)
                    val room = max(min(yc, h - yc) - 3.dp.toPx(), 2.dp.toPx())
                    val hh = min(amp * half * 0.9f, room)
                    val warm = (gTot / 8f + (amp - 0.55f)).coerceIn(0f, 1f)
                    val cold = (-gTot / 12f).coerceIn(0f, 0.5f)
                    var col = lerp(HpBarBase, HpBarWarm, warm)
                    if (cold > 0f) col = lerp(col, Color(0xFF24508A), cold)
                    drawLine(col, Offset(x, yc - hh), Offset(x, yc + hh), strokeWidth = barW, cap = StrokeCap.Round)
                }

                // кривая эквалайзера, цвет меняется по значению
                val step = 3.dp.toPx()
                var px0 = 0f
                var py0 = cy - vals[0] / HeadphoneEq.RANGE * half
                var x = step
                while (x <= w + step) {
                    val xe = min(x, w)
                    val g = HeadphoneEq.curveAt(xe / w, vals[0], vals[1], vals[2])
                    val y = cy - g / HeadphoneEq.RANGE * half
                    drawLine(hpTone(g), Offset(px0, py0), Offset(xe, y), strokeWidth = 2.5.dp.toPx(), cap = StrokeCap.Round)
                    px0 = xe
                    py0 = y
                    if (xe >= w) break
                    x += step
                }
                for (i in 0 until 3) {
                    val px = w * (1f + 2f * i) / 6f
                    val py = cy - vals[i] / HeadphoneEq.RANGE * half
                    drawCircle(Color(0x59000000), 9.dp.toPx(), Offset(px, py + 2.dp.toPx()))
                    drawCircle(Color.White, 8.dp.toPx(), Offset(px, py))
                    drawCircle(hpTone(vals[i]), 5.dp.toPx(), Offset(px, py))
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
            listOf("НЧ", "СЧ", "ВЧ").forEach { l ->
                Text(
                    l,
                    color = SetGray,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        val rShape = RoundedCornerShape(16.dp)
        Box(
            Modifier
                .fillMaxWidth()
                .height(46.dp)
                .clip(rShape)
                .background(Color(0xFF2E2E33))
                .noRipple {
                    hpSet {
                        if (it.hpMode == 1) it.copy(hpLo = 0f, hpMid = 0f, hpHi = 0f) else it.copy(hpPreset = HeadphoneEq.FLAT.id)
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Text("Сбросить", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        }
    }
}

/** Двигает одну из трёх точек по вертикали: ±12 дБ, шаг 0,5 дБ, около нуля прилипает к центру. */
private fun setPoint(idx: Int, y: Float, height: Int) {
    if (height <= 0) return
    val half = height * 0.40f
    var g = (height * 0.5f - y) / half * HeadphoneEq.RANGE
    g = g.coerceIn(-HeadphoneEq.RANGE, HeadphoneEq.RANGE)
    g = (g * 2f).roundToInt() / 2f
    if (abs(g) < 0.5f) g = 0f
    hpSet {
        when (idx) {
            0 -> it.copy(hpLo = g)
            1 -> it.copy(hpMid = g)
            else -> it.copy(hpHi = g)
        }
    }
}
