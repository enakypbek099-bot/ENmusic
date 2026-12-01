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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.enmusic.app.AppViewModel
import com.enmusic.app.player.AudioFx
import com.enmusic.app.player.FxGroup
import com.enmusic.app.player.FxState
import com.enmusic.app.player.HiRes
import com.enmusic.app.player.HrDepth
import com.enmusic.app.player.HrOut
import com.enmusic.app.player.hzLabel
import com.enmusic.app.player.Mixing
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
    fun gate(g: FxGroup, run: () -> Unit) {
        if (AudioFx.isOn(g)) {
            run()
            return
        }
        val o = FxGroup.entries.filter { it != g && AudioFx.isOn(it) }
        if (o.isEmpty()) {
            AudioFx.mark(g)
            run()
            return
        }
        if (ask != null) return
        ask = ExAsk(g, o) {
            o.forEach { AudioFx.turnOff(it) }
            AudioFx.mark(g)
            run()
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
        HiRes.init(ctx)
    }
    val st = SettingsNav.stack
    Page("st" in st, true) { MainPage() }
    Page("sn" in st, false) { SoundPage() }
    Page("eq" in st, false) { EqPage() }
    Page("fx" in st, false) { FxPage() }
    Page("rv" in st, false) { ReverbPage() }
    Page("hr" in st, false) { HiResPage() }
    ExDialog()
}

@Composable
private fun MainPage() {
    val vm: AppViewModel = viewModel()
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
                "Реверберация, скорость, тембр голоса, Mixing",
                divider = true,
                trailing = { Chevron() }
            ) { SettingsNav.push("fx") }
            SetRow(
                listOf("M5 4h14a1 1 0 0 1 1 1v14a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1V5a1 1 0 0 1 1-1zM10 9l5 3-5 3z"),
                "Анимированная обложка",
                "Движущаяся обложка из Apple Music. Нужен интернет",
                divider = true,
                trailing = { EnSwitch(vm.animOn) }
            ) { vm.toggleAnim() }
            SetRow(
                listOf("M4 7c0-1.7 3.6-3 8-3s8 1.3 8 3-3.6 3-8 3-8-1.3-8-3zM4 7v5c0 1.7 3.6 3 8 3s8-1.3 8-3V7M4 12v5c0 1.7 3.6 3 8 3s8-1.3 8-3v-5"),
                "Обновить метаданные",
                if (vm.mdBusy) vm.mdInfo else "Тексты песен",
                divider = true,
                trailing = { SvgIcon(listOf("M20 12a8 8 0 1 1 -2.4 -5.7M20 4v5h-5"), 18.dp, SetGray, stroke = 1.9f) }
            ) { vm.refreshMetadata() }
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
            SetRow(
                listOf("M2 12h3l2-7 4 14 3-10 2 3h6"),
                "Hi-Res движок",
                if (s.hr) "Включён: звук идёт без обработки" else "Оригинальные частота и разрядность, bit-perfect по USB",
                divider = true,
                trailing = { Chevron() }
            ) { SettingsNav.push("hr") }
        }
    }
}

@Composable
private fun HrChip(text: String, on: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val shape = RoundedCornerShape(20.dp)
    Box(
        Modifier
            .height(40.dp)
            .clip(shape)
            .background(if (on) Color(0xEBFFFFFF) else Color(0x1FFFFFFF))
            .noRipple { if (enabled) onClick() }
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            color = if (on) Color(0xFF111111) else if (enabled) Color.White else SetGray,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun HrChips(content: @Composable () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(top = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) { content() }
}

@Composable
private fun HrSection(out: HrOut) {
    val p = HiRes.profile(out)
    val active = HiRes.route == out
    EqHeader(out.title, if (active) "Сейчас активен" else null)
    SetGroup {
        Column(Modifier.padding(16.dp)) {
            Text("Разрядность", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            HrChips {
                HrDepth.entries.forEach { d ->
                    HrChip(d.label, p.depth == d) { HiRes.update(out) { it.copy(depth = d) } }
                }
            }
            Hint14(
                "Как в файле: 24 и 32 бит уходят как Float 32 без потерь, 16 бит остаётся 16 бит. " +
                    "16 бит — с дизерингом. Float 32 — для любого файла."
            )
            if (out == HrOut.USB) {
                val caps = HiRes.caps
                val rates = if (active) caps.rates else emptyList()
                Spacer(Modifier.height(16.dp))
                Text("Частота ЦАПа", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                HrChips {
                    HrChip("Как в файле", p.rate == 0 || p.perfect) { HiRes.update(out) { it.copy(rate = 0) } }
                    rates.forEach { r ->
                        HrChip(hzLabel(r), p.rate == r && !p.perfect, enabled = !p.perfect) {
                            HiRes.update(out) { it.copy(rate = r) }
                        }
                    }
                }
                Hint14(
                    if (active) "Показаны только частоты, которые ЦАП сообщил Android. Другая частота — система пересчитает сама."
                    else "Подключите USB-ЦАП: здесь появятся частоты, которые он поддерживает."
                )
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Bit-perfect", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                        Hint14(
                            if (active && !caps.perfect) "Этот ЦАП или прошивка не сообщают bit-perfect. Нужен Android 14 или новее."
                            else "Звук идёт в ЦАП без микширования, пересчёта и регулировки громкости. Частота — как в файле."
                        )
                    }
                    EnSwitch(p.perfect && (caps.perfect || !active), small = true) {
                        HiRes.update(out) { it.copy(perfect = !it.perfect) }
                    }
                }
            }
            if (out == HrOut.BT) {
                Spacer(Modifier.height(12.dp))
                Hint14(
                    "Частоту и кодек (LDAC, AAC, SBC) выбирает система, приложение не может их переключить. " +
                        "Выберите кодек в настройках Bluetooth или в «Для разработчиков»."
                )
            }
            if (out == HrOut.DEV) {
                Spacer(Modifier.height(12.dp))
                Hint14(
                    "Встроенный тракт телефона работает на частоте, которую задаёт система. " +
                        "На Samsung выключите эффекты в «Качество звука и эффекты» (Dolby Atmos, UHQ-апскейлер)."
                )
            }
        }
    }
}

@Composable
private fun HiResPage() {
    val s = AudioFx.state
    val st = HiRes.status
    SettingsPage("Hi-Res движок", onBack = { SettingsNav.back() }) {
        SetGroup {
            SetRow(
                listOf("M2 12h3l2-7 4 14 3-10 2 3h6"),
                "Hi-Res движок",
                "Оригинальный звук без обработки. Эквалайзер, эффекты, Mixing и коррекция громкости выключаются.",
                trailing = { EnSwitch(s.hr) }
            ) {
                SettingsNav.gate(FxGroup.HR) { AudioFx.update { it.copy(hr = !it.hr) } }
            }
        }
        if (s.hr && st.route.isNotEmpty()) {
            SetGroup {
                Column(Modifier.padding(16.dp)) {
                    Text(st.route, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    Text(st.stream, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 4.dp))
                    Hint14(st.mode)
                }
            }
        }
        Dim(!s.hr) {
            Column {
                HrSection(HrOut.USB)
                HrSection(HrOut.BT)
                HrSection(HrOut.DEV)
            }
        }
        EqHint("Пока Hi-Res движок включён, на страницах эквалайзера и эффектов при попытке что-то изменить приложение спросит, можно ли его выключить.")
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
        Dim(false) {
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
                EqHint("Двигайте точку: вверх — ярче и чётче, вниз — плотнее и басовитее; вправо — светлее, влево — теплее.")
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
                EqHint("Объёмность — шире сцена и глубже бас. Концентрация — звук собраннее, ближе к центру.")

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
                EqHint("Левый и правый каналы сливаются в один — удобно, если слышно только одним ухом.")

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
                .touchDrag(onDown = { setFrom(it) }, onMove = { setFrom(it) })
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
    return if (r < 0) "\u2212${-r}%" else if (r > 0) "+$r%" else "0%"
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
        SetGroup {
            SetRow(
                listOf("M3 12h2M7 8v8M11 5v14M15 8v8M19 10v4M22 12h-1"),
                "Реверберация",
                "Эхо помещения: будто песня звучит в комнате или зале.",
                trailing = { Chevron() }
            ) { SettingsNav.push("rv") }
        }
        FxSliderCard(
            "Скорость звука",
            "Замедляет или ускоряет песню. Высота голоса при этом не меняется.",
            s.sp, -3f, 3f, 0.1f, true
        ) { v -> AudioFx.update { it.copy(sp = v) } }
        FxSliderCard(
            "Тембр голоса",
            "Минус — голос ниже и толще, как у демона. Плюс — выше и тоньше. Скорость не меняется.",
            s.vo, -10f, 10f, 1f, false
        ) { v -> AudioFx.update { it.copy(vo = v) } }
        val ctx = LocalContext.current
        remember { Mixing.init(ctx) }
        SetGroup {
            SetRow(
                listOf("M3 7h4l10 10h4M3 17h4l3-3M14 10l3-3h4M18 4l3 3-3 3M18 14l3 3-3 3"),
                "Mixing",
                if (s.hr) "Не работает, пока включён Hi-Res движок."
                else "Последние 15 секунд песня сводится со следующей, как у диджея: фильтр и плавный переход. Вместо Lossless на это время появляется MIXING.",
                trailing = { EnSwitch(Mixing.on) }
            ) { Mixing.toggle() }
        }
    }
}

private fun snapStep(x: Float, step: Float): Float {
    val v = (x / step).roundToInt() * step
    return (v * 100f).roundToInt() / 100f
}

private fun fxFmt(v: Float, isSpeed: Boolean): String {
    if (abs(v) < 0.05f) return "Норма"
    val sign = if (v > 0f) "+" else "\u2212"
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
                        if (v == 0f) onSet(0f) else SettingsNav.gate(FxGroup.FX) { onSet(v) }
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
        if (v > 0f) t = "+$t" else if (v < 0f) t = "\u2212" + t.replace("-", "")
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
                SettingsNav.gate(FxGroup.FX) { AudioFx.update { it.copy(rvOn = !it.rvOn) } }
            }
        }
    ) {
        Dim(!s.rvOn) {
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
        fun q(g: FxGroup) = "\u00ab${g.title}\u00bb"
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
