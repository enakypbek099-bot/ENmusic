package com.enmusic.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.enmusic.app.player.AudioFx
import com.enmusic.app.player.DvcProcessor
import com.enmusic.app.player.FxGroup
import com.enmusic.app.player.HR_MAX_GAIN_DB
import com.enmusic.app.player.HiRes
import com.enmusic.app.player.HrDepth
import com.enmusic.app.player.HrOut
import com.enmusic.app.player.HrProfile
import com.enmusic.app.player.encLabel
import com.enmusic.app.player.hzLabel
import java.util.Locale
import kotlin.math.roundToInt

// ───────────────────────── Тексты-пометки ─────────────────────────

private const val HR_PENDING = "Ожидает обновления движка (Этап 2–4)"
private const val HR_PENDING_PROF = "Ожидает бэкенд: разделение профилей"

private val HrAmber = Color(0xFFE0B25A)
private val HrGreen = Color(0xFF34C759)

// ───────────────────────── SVG-иконки (viewBox 24) ─────────────────────────

private val IcUsb = listOf(
    "M12 4v13M12 4l-1.8 2.4M12 4l1.8 2.4",
    "M10 19a2 2 0 1 0 4 0a2 2 0 1 0-4 0",
    "M12 13l-4-3V8.5M6.5 6h3v2.5h-3z",
    "M12 10.5l4-2.5V6.7M14.8 5a1.2 1.2 0 1 0 2.4 0a1.2 1.2 0 1 0-2.4 0"
)
private val IcBt = listOf("M7 7l10 10-5 4V3l5 4L7 17")
private val IcHeadphones = listOf(
    "M4 15v-3a8 8 0 0 1 16 0v3",
    "M4 14h3v6H4zM17 14h3v6h-3z"
)
private val IcSpeaker = listOf(
    "M7 3h10a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z",
    "M8.5 14.5a3.5 3.5 0 1 0 7 0a3.5 3.5 0 1 0-7 0",
    "M11 7.5a1 1 0 1 0 2 0a1 1 0 1 0-2 0"
)
private val IcDevice = listOf(
    "M5 5h14a1 1 0 0 1 1 1v9a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1V6a1 1 0 0 1 1-1z",
    "M9 20h6M12 16v4"
)
private val IcShield = listOf("M12 3l8 4v5c0 4.5-3.2 8-8 9-4.8-1-8-4.5-8-9V7z")
private val IcVolume = listOf("M3 10v4h4l5 4V6L7 10zM16 8.5a5 5 0 010 7M18.5 6a8.5 8.5 0 010 12")
private val IcSpatial = listOf(
    "M9 12a3 3 0 1 0 6 0a3 3 0 1 0-6 0",
    "M12 3v3M12 18v3M3 12h3M18 12h3"
)
private val IcLog = listOf("M6 3h9l4 4v14H6zM14 3v5h5M9 13h7M9 17h7")
private val IcReset = listOf("M4 12a8 8 0 1 0 3-6.2M4 4v4h4")
private val IcCopy = listOf("M8 8h11v13H8zM5 16V3h11")
private val IcCross = listOf("M3 8c6 0 6 8 12 8h6M3 16c6 0 6-8 12-8h6")
private val IcEq = listOf("M5 4v16M12 4v16M19 4v16M3 9h4M10 14h4M17 8h4")

// ───────────────────────── Виды выходов ─────────────────────────

/**
 * Пять карточек выходов на главной странице.
 * Пока бэкенд знает только USB / BT / DEV: AUX, динамик и «другое» читают и пишут профиль DEV.
 */
private enum class HrKind(
    val route: String,
    val title: String,
    val short: String,
    val out: HrOut,
    val icon: List<String>
) {
    USB("hr_usb", "USB ЦАП", "USB", HrOut.USB, IcUsb),
    BT("hr_bt", "Bluetooth", "Bluetooth", HrOut.BT, IcBt),
    AUX("hr_aux", "Проводная гарнитура / AUX", "AUX", HrOut.DEV, IcHeadphones),
    SPK("hr_spk", "Динамик", "Динамик", HrOut.DEV, IcSpeaker),
    OTHER("hr_other", "Другие устройства", "Другое", HrOut.DEV, IcDevice)
}

/** Флаги, у которых пока нет бэкенда. Живут только пока приложение открыто. */
private object HrUi {
    var autoUsb by mutableStateOf(false)
    var noSpatializer by mutableStateOf(false)
    var crossfeed by mutableStateOf(false)
}

private fun activeKind(ctx: Context, route: HrOut): HrKind? = when (route) {
    HrOut.USB -> HrKind.USB
    HrOut.BT -> HrKind.BT
    HrOut.DEV -> {
        val am = ctx.getSystemService(AudioManager::class.java)
        val types = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.map { it.type }.orEmpty()
        when {
            types.any {
                it == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it == AudioDeviceInfo.TYPE_LINE_ANALOG ||
                    it == AudioDeviceInfo.TYPE_LINE_DIGITAL
            } -> HrKind.AUX
            types.any { it == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER } -> HrKind.SPK
            else -> HrKind.OTHER
        }
    }
}

@Composable
private fun rememberActiveKind(): HrKind? {
    val ctx = LocalContext.current
    val route = HiRes.route
    val stt = HiRes.status
    return remember(route, stt) { activeKind(ctx, route) }
}

// ───────────────────────── Общие мелкие компоненты ─────────────────────────

private class HrOpt(
    val label: String,
    val on: Boolean,
    val enabled: Boolean = true,
    val click: () -> Unit
)

@Composable
private fun HrChip(o: HrOpt, modifier: Modifier) {
    val shape = RoundedCornerShape(23.dp)
    Box(
        modifier
            .height(46.dp)
            .clip(shape)
            .background(if (o.on) Color(0xEBFFFFFF) else SetBg)
            .border(1.dp, if (o.on) Color.Transparent else SetLine, shape)
            .then(if (o.enabled) Modifier.noRipple(o.click) else Modifier),
        contentAlignment = Alignment.Center
    ) {
        Text(
            o.label,
            color = if (o.on) Color(0xFF111111) else if (o.enabled) Color.White else SetGray,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
    }
}

/** Ряды по три кнопки; неполный ряд добивается пустым местом. */
@Composable
private fun HrChips(opts: List<HrOpt>) {
    Column(
        Modifier.padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        opts.chunked(3).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { o -> HrChip(o, Modifier.weight(1f)) }
                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun HrInfo(label: String, value: String, divider: Boolean) {
    if (divider) Box(Modifier.fillMaxWidth().height(1.dp).background(SetLine))
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(label.uppercase(), color = SetGray, fontSize = 12.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 1.sp)
        Text(
            value.ifBlank { "—" },
            color = Color.White,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
            lineHeight = 21.sp,
            modifier = Modifier.padding(top = 3.dp)
        )
    }
}

/** Янтарная пометка «функция пока без бэкенда». */
@Composable
private fun HrBadge(text: String) {
    Row(
        Modifier.padding(start = 22.dp, end = 22.dp, top = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(HrAmber))
        Spacer(Modifier.size(8.dp))
        Text(text, color = HrAmber, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** Ряд затемнённых чипов для настроек, которых в движке ещё нет. selected = -1: ничего не выбрано. */
@Composable
private fun HrPendingChips(labels: List<String>, selected: Int) {
    HrChips(labels.mapIndexed { i, l -> HrOpt(l, i == selected, false) { } })
    HrBadge(HR_PENDING)
}

private fun gainFmt(g: Float): String =
    if (g <= 0f) "Выкл" else "+" + String.format(Locale.US, "%.1f", g).replace('.', ',') + " дБ"

// ───────────────────────── Общие блоки настроек ─────────────────────────

@Composable
private fun HrPerfect(out: HrOut, title: String, desc: String) {
    val prof = HiRes.profile(out)
    SetGroup {
        SetRow(
            IcShield,
            title,
            desc,
            trailing = { EnSwitch(prof.perfect) }
        ) { HiRes.update(out) { it.copy(perfect = !it.perfect) } }
    }
}

@Composable
private fun HrDvc(out: HrOut, title: String, desc: String, hint: String? = null) {
    val prof = HiRes.profile(out)
    SetGroup {
        SetRow(
            IcVolume,
            title,
            desc,
            trailing = { EnSwitch(prof.dvcActive) }
        ) { if (!prof.perfect) HiRes.update(out) { it.copy(dvc = !it.dvc) } }
    }
    if (hint != null) EqHint(hint)
    if (prof.dvcActive) {
        EqHeader("Громкость DVC", "${HiRes.dvcStep} / ${DvcProcessor.MAX_STEP}")
        SetGroup(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
            LineSlider(
                frac = HiRes.dvcStep / DvcProcessor.MAX_STEP.toFloat(),
                fillFrom = 0f,
                onFrac = { f -> HiRes.applyDvcStep((f * DvcProcessor.MAX_STEP).roundToInt()) },
                onDoubleTap = { HiRes.applyDvcStep(DvcProcessor.DEFAULT_STEP) }
            )
        }
    }
}

@Composable
private fun HrDepthBlock(out: HrOut, active: Boolean, options: List<HrDepth>, hint: String? = null) {
    val prof = HiRes.profile(out)
    val caps = HiRes.caps
    EqHeader("Разрядность")
    HrChips(
        options.map { d ->
            HrOpt(d.label, prof.depth == d, !active || caps.supports(d)) {
                HiRes.update(out) { it.copy(depth = d) }
            }
        }
    )
    if (hint != null) EqHint(hint)
}

/**
 * fixed != null: показываем только эти частоты (динамик), иначе то, что подтвердил выход.
 * note заменяет стандартную подпись.
 */
@Composable
private fun HrRateBlock(out: HrOut, active: Boolean, fixed: List<Int>? = null, note: String? = null) {
    val prof = HiRes.profile(out)
    val caps = HiRes.caps
    EqHeader("Частота")
    val rates = when {
        fixed != null -> fixed
        active -> caps.rates.filter { it in 1..384000 }.distinct().sorted()
        else -> listOfNotNull(prof.rate.takeIf { it > 0 })
    }
    val opts = listOf(
        HrOpt("Авто", prof.rate == 0 || prof.rate !in rates) {
            HiRes.update(out) { it.copy(rate = 0) }
        }
    ) + rates.map { r ->
        val ok = fixed == null || !active || caps.rates.isEmpty() || r in caps.rates
        HrOpt(hzLabel(r), prof.rate == r, ok) {
            HiRes.update(out) { it.copy(rate = r) }
        }
    }
    HrChips(opts)
    EqHint(
        note ?: when {
            !active -> "Список частот появится, когда выход подключён."
            rates.isEmpty() -> "Выход не сообщил частоты, работает только «Авто»."
            else -> "Только частоты, которые подтвердил сам выход."
        }
    )
}

@Composable
private fun HrGainBlock(out: HrOut) {
    val prof = HiRes.profile(out)
    EqHeader("Предусиление", gainFmt(prof.gainDb))
    SetGroup(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
        LineSlider(
            frac = (prof.gainDb / HR_MAX_GAIN_DB).coerceIn(0f, 1f),
            fillFrom = 0f,
            onFrac = { f ->
                val v = (f * HR_MAX_GAIN_DB * 2f).roundToInt() / 2f
                HiRes.update(out) { it.copy(gainDb = v) }
            },
            onDoubleTap = { HiRes.update(out) { it.copy(gainDb = 0f) } }
        )
    }
    EqHint("От 0 до +6 дБ, шаг 0,5 дБ. Двойное касание сбрасывает.")
}

/** Каркас подэкрана: заголовок, назад, затемнение при выключенном мастер-режиме. */
@Composable
private fun HrSubPage(title: String, content: @Composable () -> Unit) {
    val s = AudioFx.state
    SettingsPage(title, onBack = { SettingsNav.back() }) {
        Dim(!s.hr) { Column { content() } }
    }
}

// ───────────────────────── Главный экран ─────────────────────────

@Composable
fun HiResPage() {
    val s = AudioFx.state
    val stt = HiRes.status
    val cur = rememberActiveKind()
    val prof = HiRes.profile(HiRes.route)
    var confirmReset by remember { mutableStateOf(false) }

    SettingsPage(
        "Hi-Res движок",
        onBack = { SettingsNav.back() },
        trailing = {
            EnSwitch(s.hr) {
                SettingsNav.gate(FxGroup.HR) { AudioFx.update { it.copy(hr = !it.hr) } }
            }
        }
    ) {
        Dim(!s.hr) {
            Column {
                EqHeader("Тракт (Signal Path)")
                SetGroup {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        HrNode(
                            "Источник", "Файл", HrGreen,
                            Modifier.weight(1f)
                        )
                        Chevron()
                        HrNode(
                            "Обработка",
                            when {
                                prof.perfect -> "Bit-Perfect"
                                prof.dvcActive -> "DVC"
                                else -> "Hi-Res"
                            },
                            if (s.hr) HrGreen else SetGray,
                            Modifier.weight(1f).padding(start = 8.dp)
                        )
                        Chevron()
                        HrNode(
                            "Выход",
                            cur?.short ?: HiRes.route.title,
                            if (stt.route.isNotBlank()) HrGreen else SetGray,
                            Modifier.weight(1f).padding(start = 8.dp)
                        )
                    }
                    Box(Modifier.fillMaxWidth().height(1.dp).background(SetLine))
                    Text(
                        stt.stream.ifBlank { "Нет потока" },
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                    )
                }

                EqHeader("Аудиовыходы")
                SetGroup {
                    HrKind.entries.forEachIndexed { i, k ->
                        val on = cur == k
                        val status = when {
                            on -> "Активно · " + stt.stream.ifBlank { "подключено" }
                            k == HrKind.SPK -> "Не используется"
                            else -> "Не подключено"
                        }
                        SetRow(
                            k.icon,
                            k.title,
                            status,
                            divider = i > 0,
                            trailing = { Chevron() }
                        ) { SettingsNav.push(k.route) }
                    }
                }
                SetGroup {
                    SetRow(
                        Ic.PLUS,
                        "Профиль для текущего устройства",
                        HR_PENDING,
                        trailing = { }
                    ) { }
                }

                EqHeader("Дополнительно")
                SetGroup {
                    SetRow(
                        IcUsb,
                        "Автоактивация USB ЦАП",
                        HR_PENDING,
                        trailing = { EnSwitch(HrUi.autoUsb) }
                    ) { HrUi.autoUsb = !HrUi.autoUsb }
                    SetRow(
                        IcSpatial,
                        "Отключать системный Spatializer / Atmos",
                        HR_PENDING,
                        divider = true,
                        trailing = { EnSwitch(HrUi.noSpatializer) }
                    ) { HrUi.noSpatializer = !HrUi.noSpatializer }
                    SetRow(
                        IcLog,
                        "Лог определения аудиовыходов",
                        null,
                        divider = true,
                        trailing = { Chevron() }
                    ) { SettingsNav.push("hr_log") }
                    SetRow(
                        IcReset,
                        "Сбросить настройки по умолчанию",
                        if (confirmReset) "Нажмите ещё раз, чтобы сбросить" else null,
                        divider = true,
                        trailing = { }
                    ) {
                        if (confirmReset) {
                            hrResetAll()
                            confirmReset = false
                        } else {
                            confirmReset = true
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HrNode(label: String, value: String, dot: Color, modifier: Modifier) {
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
            Spacer(Modifier.size(6.dp))
            Text(
                label.uppercase(),
                color = SetGray,
                fontSize = 11.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 0.8.sp,
                maxLines = 1
            )
        }
        Text(
            value,
            color = Color.White,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            modifier = Modifier.padding(top = 4.dp)
        )
    }
}

private fun hrResetAll() {
    HrOut.entries.forEach { o -> HiRes.update(o) { HrProfile() } }
    HiRes.applyDvcStep(DvcProcessor.DEFAULT_STEP)
    HrUi.autoUsb = false
    HrUi.noSpatializer = false
    HrUi.crossfeed = false
}

// ───────────────────────── USB ЦАП ─────────────────────────

@Composable
fun HiResUsbPage() {
    val out = HrOut.USB
    val active = HiRes.route == out
    val prof = HiRes.profile(out)
    val stt = HiRes.status
    val caps = HiRes.caps
    HrSubPage("USB ЦАП") {
        Column {
            EqHeader("Статус ЦАП")
            SetGroup {
                HrInfo("ЦАП", if (active) stt.route else "Не подключён", false)
                if (active) {
                    HrInfo(
                        "Частоты",
                        caps.rates.filter { it > 0 }.sorted().joinToString(" · ") { hzLabel(it) }
                            .ifBlank { "Не сообщил" },
                        true
                    )
                    HrInfo(
                        "Разрядность",
                        caps.encodings.map { encLabel(it) }.distinct().joinToString(" · ")
                            .ifBlank { "Не сообщил" },
                        true
                    )
                }
            }

            EqHeader("Режим")
            HrPerfect(out, "Bit-Perfect", "Без обработки. Лучше всего на Android 14+.")

            // Bit-Perfect блокирует всё ниже, включая разрядность
            Dim(prof.perfect) {
                Column {
                    HrDvc(out, "DVC", "Громкость внутри приложения, True Peak лимитер.")
                    HrDepthBlock(
                        out, active, HrDepth.entries,
                        "Недоступные для ЦАП варианты затемнены."
                    )
                    HrRateBlock(out, active)
                    EqHeader("Кратная частота")
                    HrPendingChips(listOf("x2", "x4", "Макс"), -1)
                    EqHeader("Буфер вывода")
                    HrPendingChips(listOf("Авто", "100 мс", "200 мс", "400 мс"), 0)
                    EqHeader("Дизеринг")
                    HrPendingChips(listOf("Выкл", "TPDF", "Noise Shaping"), -1)
                    HrGainBlock(out)
                }
            }
        }
    }
}

// ───────────────────────── Bluetooth ─────────────────────────

/** Кодек из BluetoothA2dp. Пока бэкенда нет, всегда null. */
private val hrBtActiveCodec: String? = null

@Composable
fun HiResBtPage() {
    val out = HrOut.BT
    val active = HiRes.route == out
    val stt = HiRes.status
    HrSubPage("Bluetooth") {
        Column {
            EqHeader("Гарнитура")
            SetGroup {
                HrInfo("Подключено", if (active) stt.route else "Не подключена", false)
                HrInfo("Кодек", "Ожидает модуль BT-мониторинга", true)
            }
            Spacer(Modifier.height(12.dp))
            HrChips(
                listOf("LDAC", "LHDC", "aptX HD", "aptX", "AAC", "SBC").map { c ->
                    // Подсветка включится, когда появится чтение кодека; сейчас все чипы затемнены
                    HrOpt(c, c == hrBtActiveCodec, false) { }
                }
            )
            HrBadge(HR_PENDING)

            HrDvc(
                out,
                "DVC",
                "Громкость внутри приложения, True Peak лимитер.",
                "Для максимальной мощности отключите «Абсолютную громкость» в настройках разработчика."
            )
            HrDepthBlock(out, active, HrDepth.entries)
            HrRateBlock(
                out, active,
                note = "Зависит от кодека: итоговую частоту выбирает система."
            )
            EqHeader("Буфер Bluetooth")
            HrPendingChips(listOf("Авто", "Малый", "Средний", "Большой"), 0)
            HrGainBlock(out)
        }
    }
}

// ───────────────────────── Проводная гарнитура / AUX ─────────────────────────

@Composable
fun HiResAuxPage() {
    val out = HrOut.DEV
    val active = HiRes.route == out
    val prof = HiRes.profile(out)
    val hpOn = AudioFx.state.hpOn
    HrSubPage("Проводная гарнитура / AUX") {
        Column {
            HrBadge(HR_PENDING_PROF)
            HrPerfect(out, "Bit-Perfect / Direct", "Без обработки, прямой выход.")
            Dim(prof.perfect) {
                Column {
                    HrDvc(out, "DVC", "Громкость внутри приложения, True Peak лимитер.")
                    HrDepthBlock(out, active, HrDepth.entries)
                    HrRateBlock(out, active)
                    EqHeader("Обработка")
                    SetGroup {
                        SetRow(
                            IcEq,
                            "Эквалайзер наушников (64-бит)",
                            "Настройка на отдельной странице.",
                            trailing = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        if (hpOn) "Вкл" else "Выкл",
                                        color = SetGray,
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Spacer(Modifier.size(8.dp))
                                    Chevron()
                                }
                            }
                        ) { SettingsNav.push("hp") }
                        SetRow(
                            IcCross,
                            "Crossfeed",
                            HR_PENDING,
                            divider = true,
                            trailing = { EnSwitch(HrUi.crossfeed) }
                        ) { HrUi.crossfeed = !HrUi.crossfeed }
                    }
                    HrGainBlock(out)
                }
            }
        }
    }
}

// ───────────────────────── Динамик ─────────────────────────

@Composable
fun HiResSpeakerPage() {
    val out = HrOut.DEV
    val active = HiRes.route == out
    HrSubPage("Динамик") {
        Column {
            HrBadge(HR_PENDING_PROF)
            HrDvc(
                out,
                "DVC / защита динамика",
                "Громкость и лимитер без перегруза динамика."
            )
            HrDepthBlock(
                out, active,
                listOf(HrDepth.AUTO, HrDepth.PCM16, HrDepth.PCM24, HrDepth.FLOAT)
            )
            HrRateBlock(
                out, active,
                fixed = listOf(44100, 48000),
                note = "Встроенный динамик работает на 44,1 или 48 кГц."
            )
        }
    }
}

// ───────────────────────── Другие устройства ─────────────────────────

@Composable
fun HiResOtherPage() {
    val out = HrOut.DEV
    val active = HiRes.route == out
    HrSubPage("Другие устройства") {
        Column {
            HrBadge(HR_PENDING_PROF)
            HrDvc(out, "DVC", "Громкость внутри приложения, True Peak лимитер.")
            HrDepthBlock(out, active, HrDepth.entries)
            HrRateBlock(out, active)
            HrGainBlock(out)
        }
    }
}

// ───────────────────────── Лог определения выходов ─────────────────────────

private fun devTypeName(t: Int): String = when (t) {
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "BUILTIN_SPEAKER"
    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "BUILTIN_EARPIECE"
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "WIRED_HEADPHONES"
    AudioDeviceInfo.TYPE_WIRED_HEADSET -> "WIRED_HEADSET"
    AudioDeviceInfo.TYPE_LINE_ANALOG -> "LINE_ANALOG"
    AudioDeviceInfo.TYPE_LINE_DIGITAL -> "LINE_DIGITAL"
    AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_DEVICE"
    AudioDeviceInfo.TYPE_USB_HEADSET -> "USB_HEADSET"
    AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB_ACCESSORY"
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BLUETOOTH_A2DP"
    AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BLUETOOTH_SCO"
    AudioDeviceInfo.TYPE_HDMI -> "HDMI"
    else -> "type=$t"
}

private fun hrLogText(ctx: Context): String {
    val caps = HiRes.caps
    val stt = HiRes.status
    val route = HiRes.route
    val prof = HiRes.profile(route)
    val sb = StringBuilder()
    sb.appendLine("Android ${Build.VERSION.SDK_INT} · ${Build.MODEL}")
    sb.appendLine("Hi-Res движок: ${if (AudioFx.state.hr) "вкл" else "выкл"}")
    sb.appendLine()
    sb.appendLine("[route]")
    sb.appendLine("HiRes.route = ${route.name}")
    sb.appendLine()
    sb.appendLine("[caps]")
    sb.appendLine("rates = " + caps.rates.joinToString(", ").ifBlank { "—" })
    sb.appendLine("encodings = " + caps.encodings.joinToString(", ") { encLabel(it) }.ifBlank { "—" })
    sb.appendLine("perfect = ${caps.perfect}")
    sb.appendLine()
    sb.appendLine("[status]")
    sb.appendLine("route = ${stt.route.ifBlank { "—" }}")
    sb.appendLine("stream = ${stt.stream.ifBlank { "—" }}")
    sb.appendLine("mode = ${stt.mode.ifBlank { "—" }}")
    sb.appendLine()
    sb.appendLine("[profile ${route.key}]")
    sb.appendLine("depth = ${prof.depth.key}, rate = ${prof.rate}, perfect = ${prof.perfect}")
    sb.appendLine("gain = ${prof.gainDb} дБ, dvc = ${prof.dvcActive}, dvcStep = ${HiRes.dvcStep}")
    sb.appendLine()
    sb.appendLine("[AudioManager outputs]")
    val devs = ctx.getSystemService(AudioManager::class.java)
        ?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        .orEmpty()
    if (devs.isEmpty()) {
        sb.appendLine("—")
    } else {
        devs.forEach { d ->
            val rates = d.sampleRates.joinToString(",").ifBlank { "—" }
            sb.appendLine("${devTypeName(d.type)} · ${d.productName} · id ${d.id} · rates $rates")
        }
    }
    return sb.toString().trimEnd()
}

@Composable
fun HiResLogPage() {
    val ctx = LocalContext.current
    val log = hrLogText(ctx)
    var copied by remember { mutableStateOf(false) }
    SettingsPage("Лог аудиовыходов", onBack = { SettingsNav.back() }) {
        SetGroup(Modifier.padding(16.dp)) {
            Text(
                log,
                color = Color.White,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                fontFamily = FontFamily.Monospace
            )
        }
        SetGroup {
            SetRow(
                IcCopy,
                if (copied) "Скопировано" else "Копировать",
                null,
                trailing = { }
            ) {
                val cm = ctx.getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("ENmusic Hi-Res log", log))
                copied = true
            }
        }
    }
}
