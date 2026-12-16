package com.enmusic.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.enmusic.app.AppViewModel
import com.enmusic.app.data.AudioCache
import com.enmusic.app.player.hzLabel
import com.enmusic.app.player.encLabel
import com.enmusic.app.player.OutputDriver
import com.enmusic.app.player.HrDepth
import com.enmusic.app.player.EngineState
import com.enmusic.app.player.AudioFx
import com.enmusic.app.player.FxGroup
import com.enmusic.app.player.FxState
import com.enmusic.app.player.HiRes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private val SEase = CubicBezierEasing(0.2f, 0.8f, 0.2f, 1f)

class ExAsk(val target: FxGroup, val others: List<FxGroup>, val yes: () -> Unit)

object SettingsNav {
    val stack = mutableStateListOf<String>()
    var ask by mutableStateOf<ExAsk?>(null)

    fun open() {
        if (stack.isEmpty()) stack.add("st")
    }

    fun push(page: String) {
        if (page !in stack) stack.add(page)
    }

    fun back() {
        if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
    }

    fun closeAll() {
        stack.clear()
        ask = null
    }

    /** Выполняет действие сразу, либо спрашивает, можно ли выключить мешающие функции. */
    fun gate(g: FxGroup, hp: Boolean = false, speed: Boolean = false, run: () -> Unit) {
        // Эквалайзер наушников не мешает скорости звука; обычный эквалайзер и остальные эффекты тихо его выключают.
        fun on(x: FxGroup): Boolean {
            val s = AudioFx.state
            return when (x) {
                FxGroup.EQ -> if (hp) s.hpOn else if (g == FxGroup.VC || g == FxGroup.HR) s.eqActive else s.eqUser
                FxGroup.FX -> if (hp) s.rvOn || s.vo != 0f else s.rvOn || s.sp != 0f || s.vo != 0f
                else -> AudioFx.isOn(x, s)
            }
        }

        val go = {
            if (!hp && !speed && (g == FxGroup.EQ || g == FxGroup.FX) && AudioFx.state.hpOn) AudioFx.hpOff()
            if (hp && AudioFx.state.eqUser) AudioFx.clearUserEq()
            run()
        }
        if (on(g)) {
            go()
            return
        }
        val o = FxGroup.entries.filter { it != g && on(it) }
        if (o.isEmpty()) {
            AudioFx.mark(g)
            go()
            return
        }
        if (ask != null) return
        ask = ExAsk(g, o) {
            o.forEach { x ->
                if (hp && x == FxGroup.FX) AudioFx.update { it.copy(rvOn = false, vo = 0f) } else AudioFx.turnOff(x)
            }
            AudioFx.mark(g)
            go()
        }
    }
}

@Composable
private fun Page(visible: Boolean, vertical: Boolean, content: @Composable () -> Unit) {
    AnimatedVisibility(
        visible = visible,
        enter = if (vertical) {
            slideInVertically(tween(420, easing = SEase)) { (it * 1.02f).toInt() }
        } else {
            slideInHorizontally(tween(420, easing = SEase)) { (it * 1.02f).toInt() }
        },
        exit = if (vertical) {
            slideOutVertically(tween(420, easing = SEase)) { (it * 1.02f).toInt() }
        } else {
            slideOutHorizontally(tween(420, easing = SEase)) { (it * 1.02f).toInt() }
        }
    ) {
        content()
    }
}

@Composable
fun SettingsHost() {
    val ctx = LocalContext.current
    remember {
        AudioFx.init(ctx)
    }
    val st = SettingsNav.stack
    Page("st" in st, true) { MainPage() }
    Page("sn" in st, false) { SoundPage() }
    Page("eq" in st, false) { EqPage() }
    Page("hp" in st, false) { HeadphoneEqPage() }
    Page("fx" in st, false) { FxPage() }
    Page("rv" in st, false) { ReverbPage() }
    Page("hr" in st, false) { HiResPage() }
    Page("hr_usb" in st, false) { HiResUsbPage() }
    Page("hr_bt" in st, false) { HiResBtPage() }
    Page("hr_aux" in st, false) { HiResAuxPage() }
    Page("hr_spk" in st, false) { HiResSpeakerPage() }
    Page("hr_other" in st, false) { HiResOtherPage() }
    Page("hr_log" in st, false) { HiResLogPage() }
    Page("hr_peq" in st, false) { ParametricEqPage() }
    Page("ca" in st, false) { CachePage() }
    ExDialog()
}

@Composable
private fun MainPage() {
    val vm: AppViewModel = viewModel()
    val ctx = LocalContext.current
    // занятый объём кэша аудио; обновляется при открытии настроек и при возврате со страницы кэша
    var cacheBytes by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(SettingsNav.stack.size) {
        cacheBytes = withContext(Dispatchers.IO) { AudioCache.totalBytes(ctx) }
    }
    // строка состояния Hi-Res движка: драйвер, формат и частота живого потока или «Выключен»
    val live = HiRes.status.actual
    val hrText = when {
        !AudioFx.state.hr -> "Выключен"
        HiRes.status.engineState == EngineState.ERROR -> "Ошибка"
        !live.valid -> "Включён · ожидание потока"
        else -> {
            val driver = when (HiRes.status.driver) {
                OutputDriver.AAUDIO -> "AAudio"
                OutputDriver.AUDIOTRACK -> "AudioTrack"
                OutputDriver.OPENSL_ES -> "OpenSL ES"
                OutputDriver.USB_DIRECT -> "USB Direct"
            }
            "$driver · ${encLabel(live.encoding)} · ${hzLabel(live.sampleRate)}"
        }
    }
    SettingsPage("Настройки", onBack = { SettingsNav.back() }) {
        SetGroup {
            SetRow(
                listOf("M4 9h4l5-4v14l-5-4H4z", "M16 9a4 4 0 0 1 0 6", "M18.5 6.5a8 8 0 0 1 0 11"),
                "Звук",
                "Громкость, оригинальный звук",
                trailing = { Chevron() }
            ) { SettingsNav.push("sn") }
            SetRow(
                listOf("M4 21v-7M4 10V3M12 21v-9M12 8V3M20 21v-5M20 12V3M1 14h6M9 8h6M17 16h6"),
                "Эквалайзер",
                "Тон, баланс, объём",
                divider = true,
                trailing = { Chevron() }
            ) { SettingsNav.push("eq") }
            SetRow(
                listOf("M12 3l1.8 5.2L19 10l-5.2 1.8L12 17l-1.8-5.2L5 10l5.2-1.8zM19 16l.8 2.2L22 19l-2.2.8L19 22l-.8-2.2L16 19l2.2-.8z"),
                "Эффекты",
                "Реверберация, скорость, тембр голоса",
                divider = true,
                trailing = { Chevron() }
            ) { SettingsNav.push("fx") }
            SetRow(
                listOf("M4 6v12M8 3v18M12 8v8M16 5v14M20 9v6"),
                "Hi-Res движок",
                hrText,
                divider = true,
                trailing = { Chevron() }
            ) { SettingsNav.push("hr") }
            SetRow(
                listOf("M5 4h14a1 1 0 0 1 1 1v14a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1V5a1 1 0 0 1 1-1zM10 9l5 3-5 3z"),
                "Анимированная обложка",
                "Движущаяся обложка из Apple Music. Нужен интернет",
                divider = true,
                trailing = { EnSwitch(vm.animOn) }
            ) { vm.toggleAnim() }
            SetRow(
                listOf("M3 12a9 9 0 1 0 18 0a9 9 0 1 0-18 0M3 12h18M12 3c2.5 2.5 3.8 5.5 3.8 9S14.5 18.5 12 21c-2.5-2.5-3.8-5.5-3.8-9S9.5 5.5 12 3"),
                "Онлайн сервис",
                "Хиты, жанры и рекомендации из интернета. Треки можно скачать",
                divider = true,
                trailing = { EnSwitch(vm.onlineOn) }
            ) { vm.toggleOnline() }
            SetRow(
                listOf("M4 7c0-1.7 3.6-3 8-3s8 1.3 8 3-3.6 3-8 3-8-1.3-8-3zM4 7v5c0 1.7 3.6 3 8 3s8-1.3 8-3V7M4 12v5c0 1.7 3.6 3 8 3s8-1.3 8-3v-5"),
                "Обновить метаданные",
                if (vm.mdBusy) vm.mdInfo else "Тексты песен",
                divider = true,
                trailing = { SvgIcon(listOf("M20 12a8 8 0 1 1 -2.4 -5.7M20 4v5h-5"), 18.dp, SetGray, stroke = 1.9f) }
            ) { vm.refreshMetadata() }
            SetRow(
                Ic2.CACHE,
                "Кэш аудио",
                "Прослушанные онлайн-треки",
                divider = true,
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        cacheBytes?.let {
                            Text(fmtCacheSize(it), color = SetGray, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            Spacer(Modifier.size(8.dp))
                        }
                        Chevron()
                    }
                }
            ) { SettingsNav.push("ca") }
        }
    }
}

@Composable
private fun SoundPage() {
    val s = AudioFx.state
    SettingsPage("Звук", onBack = { SettingsNav.back() }) {
        SetGroup {
            SetRow(
                listOf("M4 10v4M8 6v12M12 3v18M16 8v8M20 11v2"),
                "Коррекция громкости",
                "Выравнивает громкость: тихие места слышнее, а громкие не бьют по ушам.",
                trailing = { EnSwitch(s.vc) }
            ) {
                SettingsNav.gate(FxGroup.VC) { AudioFx.update { it.copy(vc = !it.vc) } }
            }
        }
        SetGroup {
            SetRow(
                listOf(
                    "M6 3h12a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z",
                    "M12 7.5a1.5 1.5 0 1 0 0 3a1.5 1.5 0 1 0 0-3z",
                    "M12 13a3 3 0 1 0 0 6a3 3 0 1 0 0-6z"
                ),
                "Пространственный звук",
                "Расширяет стереодорожки для более глубокого погружения",
                trailing = { EnSwitch(s.spatialAudio) }
            ) {
                AudioFx.update { it.copy(spatialAudio = !it.spatialAudio) }
            }
            // Dolby Atmos блокируется только на чистом PCM 32 Direct.
            val pure32 = s.hr && HiRes.profile(HiRes.route).depth == HrDepth.PCM32 && !HiRes.profile(HiRes.route).perfect
            Dim(pure32) {
                SetRow(
                    emptyList(),
                    "Dolby Atmos",
                    null,
                    divider = true,
                    iconFill = listOf("M1 5h2.2a7 7 0 0 1 0 14H1zM23 5h-2.2a7 7 0 0 0 0 14H23z"),
                    trailing = { EnSwitch(s.dolbyAtmos && !pure32) }
                ) {
                    if (!pure32) AudioFx.update { it.copy(dolbyAtmos = !it.dolbyAtmos) }
                }
            }
        }
        // эквалайзер для наушников виден только когда подключены наушники
        if (s.hpHere) {
            SetGroup {
                SetRow(
                    listOf("M4 14v-2a8 8 0 0 1 16 0v2M4 14h3v6H5a1 1 0 0 1-1-1zM20 14h-3v6h2a1 1 0 0 0 1-1z"),
                    "Эквалайзер наушников",
                    trailing = { Chevron() }
                ) { SettingsNav.push("hp") }
            }
        }
    }
}

/** Изменение настроек эквалайзера; если включены мешающие функции, сначала спрашивает. */
private fun eqSet(f: (FxState) -> FxState) {
    SettingsNav.gate(FxGroup.EQ) { AudioFx.update(f) }
}

@Composable
private fun EqPage() {
    val s = AudioFx.state
    SettingsPage("Эквалайзер", onBack = { SettingsNav.back() }) {
        if (s.hpLive) EqHint("Пока включён эквалайзер наушников, обычный эквалайзер недоступен.")
        Dim(s.hpLive) {
            Column {
                EqHeader("Тональность")
                EqPadCard(s)
                Row(
                    Modifier.fillMaxWidth().padding(top = 18.dp),
                    horizontalArrangement = Arrangement.spacedBy(44.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    PadValue(listOf("M2 12h4l2-6 4 12 3-9 2 3h5"), (s.tx * 10f).roundToInt())
                    PadValue(listOf("M6 15l6-6 6 6"), (s.ty * 10f).roundToInt())
                }
                Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Pill("Объёмность", s.vol == 1, Modifier.weight(1f)) {
                        eqSet { it.copy(vol = if (it.vol == 1) 0 else 1) }
                    }
                    Pill("Концентрация", s.vol == 2, Modifier.weight(1f)) {
                        eqSet { it.copy(vol = if (it.vol == 2) 0 else 2) }
                    }
                }

                EqHeader("Баланс", if (s.bal == 0) "Центр" else if (s.bal < 0) "L ${-s.bal}%" else "R ${s.bal}%")
                BalanceCard(s.bal)

                EqHeader("Моно")
                val mShape = RoundedCornerShape(22.dp)
                Row(
                    Modifier
                        .padding(horizontal = 16.dp)
                        .fillMaxWidth()
                        .clip(mShape)
                        .background(SetBg)
                        .border(1.dp, SetLine, mShape)
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Моно звук", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    EnSwitch(s.mono, small = true) { eqSet { it.copy(mono = !it.mono) } }
                }

                EqHeader("Тон")
                val tShape = RoundedCornerShape(30.dp)
                Row(
                    Modifier
                        .padding(horizontal = 16.dp)
                        .fillMaxWidth()
                        .clip(tShape)
                        .background(SetBg)
                        .border(1.dp, SetLine, tShape)
                        .padding(start = 10.dp, end = 10.dp, top = 16.dp, bottom = 14.dp),
                    horizontalArrangement = Arrangement.SpaceAround
                ) {
                    ToneKnob("Низкие", s.tl, { AudioFx.state.tl }) { v -> eqSet { it.copy(tl = v) } }
                    ToneKnob("Высокие", s.th, { AudioFx.state.th }) { v -> eqSet { it.copy(th = v) } }
                }
                EqHint("Низкие — бас и глубина, высокие — чёткость и звонкость.")
            }
        }
    }
}

@Composable
private fun PadValue(icon: List<String>, v: Int) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        SvgIcon(icon, 26.dp, Color(0xFF9A97A6), stroke = 2f)
        Spacer(Modifier.size(12.dp))
        Text(v.toString(), color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.ExtraBold)
    }
}

@Composable
private fun Pill(text: String, on: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(31.dp)
    Box(
        modifier
            .height(62.dp)
            .clip(shape)
            .background(if (on) Color(0xEBFFFFFF) else SetBg)
            .border(1.dp, if (on) Color.Transparent else SetLine, shape)
            .noRipple(onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            color = if (on) Color(0xFF111111) else Color.White,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun EqPadCard(s: FxState) {
    val lo = 0.5f / 11f
    val hitR = with(LocalDensity.current) { 32.dp.toPx() }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val shape = RoundedCornerShape(30.dp)
    fun setFrom(p: Offset) {
        if (size.width == 0 || size.height == 0) return
        val x = (p.x / size.width).coerceIn(lo, 1f - lo)
        val y = (p.y / size.height).coerceIn(lo, 1f - lo)
        val tx = (x - 0.5f) / (0.5f - lo)
        val ty = -(y - 0.5f) / (0.5f - lo)
        eqSet { it.copy(tx = tx, ty = ty) }
    }
    Box(
        Modifier
            .padding(horizontal = 16.dp)
            .fillMaxWidth()
            .clip(shape)
            .background(Color(0xF544444A))
            .border(1.dp, SetLine, shape)
            .padding(6.dp)
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .onSizeChanged { size = it }
                .touchDrag(
                    onDown = { setFrom(it) },
                    onMove = { setFrom(it) },
                    accept = { p ->
                        // Точка двигается только если нажали прямо на неё (радиус 32dp)
                        val cx = (s.tx * (0.5f - lo) + 0.5f) * size.width
                        val cy = (0.5f - s.ty * (0.5f - lo)) * size.height
                        val r = hitR
                        val dx = p.x - cx
                        val dy = p.y - cy
                        dx * dx + dy * dy <= r * r
                    }
                )
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val cw = this.size.width / 11f
                val ch = this.size.height / 11f
                for (r in 0 until 11) {
                    for (c in 0 until 11) {
                        val edge = r == 0 || r == 10 || c == 0 || c == 10
                        drawCircle(
                            if (edge) Color(0x42FFFFFF) else Color(0x1FFFFFFF),
                            if (edge) 4.5.dp.toPx() else 2.5.dp.toPx(),
                            Offset((c + 0.5f) * cw, (r + 0.5f) * ch)
                        )
                    }
                }
                val px = (s.tx * (0.5f - lo) + 0.5f) * this.size.width
                val py = (0.5f - s.ty * (0.5f - lo)) * this.size.height
                drawCircle(Color(0x59000000), 14.dp.toPx(), Offset(px, py + 4.dp.toPx()))
                drawCircle(Color(0xE6F0F0F2), 14.dp.toPx(), Offset(px, py))
            }
        }
    }
}

@Composable
private fun BalanceCard(bal: Int) {
    val shape = RoundedCornerShape(24.dp)
    Row(
        Modifier
            .padding(horizontal = 16.dp)
            .fillMaxWidth()
            .clip(shape)
            .background(SetBg)
            .border(1.dp, SetLine, shape)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("L", color = SetGray, fontSize = 15.sp, fontWeight = FontWeight.ExtraBold, textAlign = TextAlign.Center, modifier = Modifier.size(14.dp, 22.dp))
        Spacer(Modifier.size(12.dp))
        LineSlider(
            frac = (bal + 100) / 200f,
            fillFrom = null,
            onFrac = { f ->
                var v = (-100 + f * 200f).roundToInt().coerceIn(-100, 100)
                if (abs(v) < 3) v = 0
                eqSet { it.copy(bal = v) }
            },
            onDoubleTap = { eqSet { it.copy(bal = 0) } },
            modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.size(12.dp))
        Text("R", color = SetGray, fontSize = 15.sp, fontWeight = FontWeight.ExtraBold, textAlign = TextAlign.Center, modifier = Modifier.size(14.dp, 22.dp))
    }
}

private fun pct(v: Float): String {
    val r = v.roundToInt()
    return if (r < 0) "−${-r}%" else if (r > 0) "+$r%" else "0%"
}

@Composable
private fun ToneKnob(label: String, value: Float, current: () -> Float, onValue: (Float) -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Knob(
            angle = value / 100f * 135f,
            onDelta = { d -> onValue((current() + d / 135f * 100f).coerceIn(-100f, 100f)) },
            onReset = { onValue(0f) }
        )
        Text(pct(value), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.ExtraBold)
        Text(
            label,
            color = if (value.roundToInt() != 0) Color.White else SetGray,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun FxPage() {
    val s = AudioFx.state
    SettingsPage("Эффекты", onBack = { SettingsNav.back() }) {
        val lock = s.hpLive
        if (lock) EqHint("Пока включён эквалайзер наушников, доступна только скорость звука.")
        Dim(lock) {
            SetGroup {
                SetRow(
                    listOf("M3 12h2M7 8v8M11 5v14M15 8v8M19 10v4M22 12h-1"),
                    "Реверберация",
                    "Эхо помещения: будто песня звучит в комнате или зале.",
                    trailing = { Chevron() }
                ) { SettingsNav.push("rv") }
            }
        }
        FxSliderCard(
            "Скорость звука",
            "Замедляет или ускоряет песню. Высота голоса при этом не меняется.",
            s.sp, -3f, 3f, 0.1f, true
        ) { v -> AudioFx.update { it.copy(sp = v) } }
        Dim(lock) {
            FxSliderCard(
                "Тембр голоса",
                "Минус — голос ниже и толще, как у демона. Плюс — выше и тоньше. Скорость не меняется.",
                s.vo, -10f, 10f, 1f, false
            ) { v -> AudioFx.update { it.copy(vo = v) } }
        }
    }
}

private fun snapStep(x: Float, step: Float): Float {
    val v = (x / step).roundToInt() * step
    return (v * 100f).roundToInt() / 100f
}

private fun fxFmt(v: Float, isSpeed: Boolean): String {
    if (abs(v) < 0.05f) return "Норма"
    val sign = if (v > 0f) "+" else "−"
    val body = if (isSpeed) String.format(Locale.US, "%.1f", abs(v)).replace('.', ',') + "x" else abs(v).roundToInt().toString()
    return sign + body
}

@Composable
private fun FxSliderCard(
    title: String,
    desc: String,
    value: Float,
    mn: Float,
    mx: Float,
    step: Float,
    isSpeed: Boolean,
    onSet: (Float) -> Unit
) {
    SetGroup(Modifier.padding(start = 20.dp, end = 20.dp, top = 6.dp, bottom = 14.dp)) {
        Column(Modifier.padding(top = 11.dp, bottom = 4.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom
            ) {
                Text(title, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Text(
                    fxFmt(value, isSpeed),
                    color = SetGray,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.noRipple { onSet(0f) }
                )
            }
            Hint14(desc, Modifier.padding(top = 2.dp, bottom = 12.dp))
            LineSlider(
                frac = (value - mn) / (mx - mn),
                fillFrom = 0.5f,
                onFrac = { f ->
                    val v = snapStep(mn + f * (mx - mn), step)
                    if (v != value) {
                        if (v == 0f) onSet(0f) else SettingsNav.gate(FxGroup.FX, speed = isSpeed) { onSet(v) }
                    }
                }
            )
        }
    }
}

private class RvDef(
    val label: String,
    val min: Float,
    val max: Float,
    val def: Float,
    val unit: String,
    val step: Float,
    val get: (FxState) -> Float,
    val set: (FxState, Float) -> FxState
)

private val RV_DEFS = listOf(
    RvDef("Размер", 0f, 100f, 50f, "%", 1f, { it.size }, { s, v -> s.copy(size = v) }),
    RvDef("Затухание", 0.2f, 10f, 2f, " с", 0.1f, { it.decay }, { s, v -> s.copy(decay = v) }),
    RvDef("Предзадержка", 0f, 200f, 20f, " мс", 1f, { it.pre }, { s, v -> s.copy(pre = v) }),
    RvDef("Ширина", 0f, 100f, 100f, "%", 1f, { it.width }, { s, v -> s.copy(width = v) }),
    RvDef("Тон", -100f, 100f, 0f, "%", 1f, { it.tone }, { s, v -> s.copy(tone = v) }),
    RvDef("Микс", 0f, 100f, 25f, "%", 1f, { it.mix }, { s, v -> s.copy(mix = v) }),
    RvDef("Виртуализатор", 0f, 100f, 0f, "%", 1f, { it.virt }, { s, v -> s.copy(virt = v) }),
    RvDef("Усиление", -12f, 12f, 0f, " дБ", 0.5f, { it.gain }, { s, v -> s.copy(gain = v) })
)

private fun rvFmt(d: RvDef, v: Float): String {
    var t = if (d.step < 1f) String.format(Locale.US, "%.1f", v).replace('.', ',') else v.roundToInt().toString()
    if (d.min < 0f) {
        if (v > 0f) t = "+$t" else if (v < 0f) t = "−" + t.replace("-", "")
    }
    return t + d.unit
}

@Composable
private fun ReverbPage() {
    val s = AudioFx.state
    SettingsPage(
        "Реверберация",
        onBack = { SettingsNav.back() },
        trailing = {
            EnSwitch(s.rvOn) {
                if (!AudioFx.state.hpLive) {
                    SettingsNav.gate(FxGroup.FX) { AudioFx.update { it.copy(rvOn = !it.rvOn) } }
                }
            }
        }
    ) {
        Dim(!s.rvOn || s.hpLive) {
            Column {
                val shape = RoundedCornerShape(30.dp)
                Column(
                    Modifier
                        .padding(horizontal = 16.dp)
                        .fillMaxWidth()
                        .clip(shape)
                        .background(SetBg)
                        .border(1.dp, SetLine, shape)
                        .padding(start = 6.dp, end = 6.dp, top = 14.dp, bottom = 8.dp)
                ) {
                    RV_DEFS.chunked(2).forEach { row ->
                        Row(Modifier.fillMaxWidth()) {
                            row.forEach { d ->
                                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                                    RvCell(d, s)
                                }
                            }
                        }
                    }
                }
                EqHint("Предзадержка — пауза перед эхом, затухание — как долго оно звучит, виртуализатор — делает эхо шире.")
            }
        }
    }
}

@Composable
private fun RvCell(d: RvDef, s: FxState) {
    val cur = d.get(s)
    var raw by remember { mutableFloatStateOf(cur) }
    fun snap(x: Float): Float = snapStep(x, d.step).coerceIn(d.min, d.max)
    LaunchedEffect(cur) {
        if (snap(raw) != cur) raw = cur
    }
    Column(
        Modifier.padding(top = 10.dp, bottom = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        Knob(
            angle = (raw - d.min) / (d.max - d.min) * 270f - 135f,
            onDelta = { dg ->
                raw = (raw + dg / 270f * (d.max - d.min)).coerceIn(d.min, d.max)
                val v = snap(raw)
                if (v != d.get(AudioFx.state)) AudioFx.update { d.set(it, v) }
            },
            onReset = {
                raw = d.def
                AudioFx.update { d.set(it, d.def) }
            }
        )
        Text(rvFmt(d, cur), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.ExtraBold)
        Text(
            d.label,
            color = if (cur != d.def) Color.White else SetGray,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun ExDialog() {
    val a = SettingsNav.ask
    AnimatedVisibility(visible = a != null, enter = fadeIn(tween(200)), exit = fadeOut(tween(200))) {
        val ask = a ?: return@AnimatedVisibility
        fun q(g: FxGroup) = "«${g.title}»"
        val ol = ask.others.joinToString(", ") { q(it) }
        val shape = RoundedCornerShape(28.dp)
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0x8C000000))
                .pointerInput(Unit) { detectTapGestures { SettingsNav.ask = null } }
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                Modifier
                    .widthIn(max = 360.dp)
                    .fillMaxWidth()
                    .clip(shape)
                    .background(Color(0xF71E1E22))
                    .border(1.dp, Color(0x17FFFFFF), shape)
                    .pointerInput(Unit) { detectTapGestures { } }
                    .padding(start = 20.dp, end = 20.dp, top = 22.dp, bottom = 16.dp)
            ) {
                Text("Эти функции мешают друг другу", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, lineHeight = 24.sp)
                Spacer(Modifier.height(10.dp))
                Text(
                    "Сейчас включено: $ol. Вместе с ${q(ask.target)} они мешают друг другу и искажают звук. Выключить $ol и включить ${q(ask.target)}?",
                    color = Color(0xFFC9C7D1),
                    fontSize = 15.sp,
                    lineHeight = 21.sp
                )
                Spacer(Modifier.height(18.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(
                        Modifier
                            .weight(1f)
                            .height(46.dp)
                            .clip(RoundedCornerShape(23.dp))
                            .background(Color(0x24FFFFFF))
                            .noRipple { SettingsNav.ask = null },
                        contentAlignment = Alignment.Center
                    ) {
                        Text("Отмена", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    }
                    Box(
                        Modifier
                            .weight(1f)
                            .height(46.dp)
                            .clip(RoundedCornerShape(23.dp))
                            .background(Color.White)
                            .noRipple {
                                SettingsNav.ask = null
                                ask.yes()
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text("Выключить и включить", color = Color(0xFF111111), fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

