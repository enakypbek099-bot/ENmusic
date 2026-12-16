package com.enmusic.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.enmusic.app.player.AudioFocusSettings
import com.enmusic.app.player.AudioFx
import com.enmusic.app.player.DspPrecision
import com.enmusic.app.player.DvcProcessor
import com.enmusic.app.player.EngineState
import com.enmusic.app.player.FxGroup
import com.enmusic.app.player.HR_MAX_GAIN_DB
import com.enmusic.app.player.HiRes
import com.enmusic.app.player.HrDepth
import com.enmusic.app.player.HrOut
import com.enmusic.app.player.HrProfile
import com.enmusic.app.player.HrStatus
import com.enmusic.app.player.NativeAAudioBridge
import com.enmusic.app.player.OnlineQualityTier
import com.enmusic.app.player.OutputDriver
import com.enmusic.app.player.PlaybackService
import com.enmusic.app.player.SignalPathStage
import com.enmusic.app.player.UsbDacDetector
import com.enmusic.app.player.UsbDacInfo
import com.enmusic.app.player.encDetail
import com.enmusic.app.player.encLabel
import com.enmusic.app.player.hzLabel
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private val HrGreen = Color(0xFF34C759)

// ───────────────────────── SVG-иконки (viewBox 24) ─────────────────────────

/** USB: вертикальный симметричный трезубец, стрелка вверх, ветви под прямым углом. */
private val IcUsb = listOf(
    "M12 4v14.2",
    "M9.5 6.5L12 4l2.5 2.5",
    "M10.2 20a1.8 1.8 0 1 0 3.6 0a1.8 1.8 0 1 0-3.6 0",
    "M12 14H6v-3.5",
    "M4.5 9a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0-3 0",
    "M12 14h6v-3.5",
    "M16.5 9a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0-3 0"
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

/** Direct Sound: вертикальный фейдер (дорожка и ручка). */
private val IcFader = listOf(
    "M12 3v5M12 14v7",
    "M8 8h8v6H8z"
)
private val IcLog = listOf("M6 3h9l4 4v14H6zM14 3v5h5M9 13h7M9 17h7")
private val IcReset = listOf("M4 12a8 8 0 1 0 3-6.2M4 4v4h4")
private val IcCopy = listOf("M8 8h11v13H8zM5 16V3h11")
private val IcCross = listOf("M3 8c6 0 6 8 12 8h6M3 16c6 0 6-8 12-8h6")
private val IcEq = listOf("M5 4v16M12 4v16M19 4v16M3 9h4M10 14h4M17 8h4")

// ───────────────────────── Виды выходов ─────────────────────────

/**
 * Пять карточек выходов на главной странице.
 * У каждого выхода свой независимый профиль Hi-Res.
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
    AUX("hr_aux", "Проводная гарнитура / AUX", "AUX", HrOut.AUX, IcHeadphones),
    SPK("hr_spk", "Динамик", "Динамик", HrOut.SPEAKER, IcSpeaker),
    OTHER("hr_other", "Другие устройства", "Другое", HrOut.OTHER, IcDevice)
}

/** Стандартные значения буфера вывода, мс. */
private val HR_BUF_STEPS = listOf(20, 40, 60, 80, 100, 150, 200, 300, 400, 500)

private val HR_DITHER = listOf("Выкл", "RPDF", "TPDF", "Shibata (Noise Shaping)", "A-Weighted")

private fun activeKind(route: HrOut): HrKind = when (route) {
    HrOut.USB -> HrKind.USB
    HrOut.BT -> HrKind.BT
    HrOut.AUX -> HrKind.AUX
    HrOut.SPEAKER -> HrKind.SPK
    HrOut.OTHER -> HrKind.OTHER
}

@Composable
private fun rememberActiveKind(): HrKind? {
    val route = HiRes.route
    return remember(route) { activeKind(route) }
}

// ───────────────────────── Общие мелкие компоненты ─────────────────────────

internal class HrOpt(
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

/** Один ряд чипов с весами; pad добивает ряд пустым местом. */
@Composable
internal fun HrChipRow(opts: List<HrOpt>, weights: List<Float>? = null, pad: Int = 0) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        opts.forEachIndexed { i, o -> HrChip(o, Modifier.weight(weights?.getOrNull(i) ?: 1f)) }
        repeat(pad) { Spacer(Modifier.weight(1f)) }
    }
}

/** Ряды по три кнопки; неполный ряд добивается пустым местом. */
@Composable
private fun HrChips(opts: List<HrOpt>) {
    Column(
        Modifier.padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        opts.chunked(3).forEach { row -> HrChipRow(row, pad = 3 - row.size) }
    }
}

/** Маленькая кнопка «i»: по нажатию открывает диалог с пояснением. */
@Composable
private fun HrInfoButton(title: String, text: String) {
    var open by remember { mutableStateOf(false) }
    Box(
        Modifier
            .size(22.dp)
            .clip(CircleShape)
            .border(1.5.dp, SetGray, CircleShape)
            .noRipple { open = true },
        contentAlignment = Alignment.Center
    ) {
        Text("i", color = SetGray, fontSize = 13.sp, fontWeight = FontWeight.ExtraBold)
    }
    if (open) {
        Dialog(onDismissRequest = { open = false }) {
            val shape = RoundedCornerShape(28.dp)
            Column(
                Modifier
                    .widthIn(max = 360.dp)
                    .fillMaxWidth()
                    .clip(shape)
                    .background(Color(0xF71E1E22))
                    .border(1.dp, Color(0x17FFFFFF), shape)
                    .padding(start = 20.dp, end = 20.dp, top = 22.dp, bottom = 16.dp)
            ) {
                Text(title, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, lineHeight = 24.sp)
                Spacer(Modifier.height(10.dp))
                Text(text, color = Color(0xFFC9C7D1), fontSize = 15.sp, lineHeight = 21.sp)
                Spacer(Modifier.height(18.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(46.dp)
                        .clip(RoundedCornerShape(23.dp))
                        .background(Color.White)
                        .noRipple { open = false },
                    contentAlignment = Alignment.Center
                ) {
                    Text("Понятно", color = Color(0xFF111111), fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

/** Заголовок секции с кнопкой «i» справа от названия. */
@Composable
private fun HrInfoHeader(title: String, infoTitle: String, infoText: String) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 20.dp, top = 26.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            title.uppercase(),
            color = SetGray,
            fontSize = 14.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 1.12.sp
        )
        Spacer(Modifier.size(8.dp))
        HrInfoButton(infoTitle, infoText)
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

private fun gainFmt(g: Float): String =
    if (g <= 0f) "Выкл" else "+" + String.format(Locale.US, "%.1f", g).replace('.', ',') + " дБ"

// ───────────────────────── Общие блоки настроек ─────────────────────────

@Composable
private fun HrPerfect(out: HrOut, title: String, desc: String? = null) {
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

/** Переключатели как в Poweramp: у каждого выхода свои, «Без понижения громкости» общий (AudioFocusSettings). */
@Composable
private fun HrOutToggles(out: HrOut) {
    val prof = HiRes.profile(out)
    EqHeader("Дополнительно")
    SetGroup {
        SetRow(
            IcShield,
            "Без запаса Headroom",
            "Не снижать уровень перед лимитером ради запаса от клиппинга",
            trailing = { EnSwitch(prof.noHeadroom) }
        ) { HiRes.update(out) { it.copy(noHeadroom = !it.noHeadroom) } }
        SetRow(
            IcEq,
            "Без экв./тона",
            "Эквалайзер, тон и PEQ отключены для этого выхода",
            divider = true,
            trailing = { EnSwitch(prof.noEq) }
        ) { HiRes.update(out) { it.copy(noEq = !it.noEq) } }
        SetRow(
            IcFader,
            "Без понижения громкости",
            "Уведомления и игры не приглушают музыку",
            divider = true,
            trailing = { EnSwitch(AudioFocusSettings.noDucking) }
        ) { AudioFocusSettings.applyNoDucking(!AudioFocusSettings.noDucking) }
    }
}

/** Direct Sound (бывший DVC): программная регулировка громкости приложением. */
@Composable
private fun HrDirectSound(out: HrOut, hint: String? = null) {
    val prof = HiRes.profile(out)
    SetGroup {
        SetRow(
            IcFader,
            "Direct Sound",
            "Программная регулировка громкости (DVC)",
            trailing = { EnSwitch(prof.dvcActive) }
        ) { if (!prof.perfect) HiRes.update(out) { it.copy(dvc = !it.dvc) } }
    }
    if (hint != null) EqHint(hint)
}

@Composable
private fun HrDepthBlock(out: HrOut, active: Boolean, options: List<HrDepth>) {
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
    if (active) {
        val hw = caps.encodings.map { encLabel(it) }.distinct().joinToString(" · ")
        EqHint(
            "24 и 32 бит формирует приложение программно. Аппаратно выход принимает: " +
                hw.ifBlank { "не сообщил" } + "."
        )
    }
}

/**
 * fixed != null: показываем только эти частоты (динамик), иначе то, что подтвердил выход.
 * note заменяет стандартную подпись.
 */
@Composable
private fun HrRateBlock(out: HrOut, active: Boolean, fixed: List<Int>? = null, note: String? = null) {
    val prof = HiRes.profile(out)
    val caps = HiRes.caps
    if (note != null) HrInfoHeader("Частота", "Частота", note) else EqHeader("Частота")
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
    val text = when {
        note != null -> null
        !active -> "Список появится после подключения выхода."
        rates.isEmpty() -> "Выход не сообщил частоты."
        else -> null
    }
    if (text != null) EqHint(text)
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
    EqHint("0…+6 дБ, шаг 0,5. Двойное касание сбрасывает.")
}

private val HR_RG_MODES = listOf("Выкл", "Трек", "Альбом")

private fun rgFmt(db: Float): String {
    val t = String.format(Locale.US, "%.1f", db).replace('.', ',')
    return (if (db > 0f) "+" else "") + t + " дБ"
}

/** ReplayGain 2.0: режим, предусиление и защита от клиппинга. */
@Composable
private fun HrReplayGainBlock() {
    EqHeader("ReplayGain")
    Column(Modifier.padding(horizontal = 16.dp)) {
        HrChipRow(
            HR_RG_MODES.mapIndexed { i, l ->
                HrOpt(l, HiRes.rgMode == i) { HiRes.applyRgMode(i) }
            }
        )
    }
    if (HiRes.rgMode > 0) {
        EqHeader("Предусиление ReplayGain", rgFmt(HiRes.rgPreampDb))
        SetGroup(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
            LineSlider(
                frac = ((HiRes.rgPreampDb + 6f) / 12f).coerceIn(0f, 1f),
                fillFrom = 0.5f,
                onFrac = { f -> HiRes.applyRgPreamp((f * 24f).roundToInt() / 2f - 6f) },
                onDoubleTap = { HiRes.applyRgPreamp(0f) }
            )
        }
        SetGroup {
            SetRow(
                IcShield,
                "Защита от клиппинга",
                null,
                trailing = { EnSwitch(HiRes.rgClipPrevent) }
            ) {
                HiRes.applyRgClipPrevent(!HiRes.rgClipPrevent)
            }
        }
    }
}

/** Буфер вывода: цифровой степпер «− 100 мс +». */
@Composable
private fun HrBufferStepper() {
    val idx = HR_BUF_STEPS.indexOf(HiRes.bufferMs).let { if (it < 0) HR_BUF_STEPS.indexOf(100) else it }
    val shape = RoundedCornerShape(23.dp)
    EqHeader("Буфер вывода")
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        HrChip(
            HrOpt("−", false, idx > 0) {
                HiRes.applyBufferMs(HR_BUF_STEPS[idx - 1])
            },
            Modifier.width(76.dp)
        )
        Box(
            Modifier
                .weight(1f)
                .height(46.dp)
                .clip(shape)
                .background(SetBg)
                .border(1.dp, SetLine, shape),
            contentAlignment = Alignment.Center
        ) {
            Text(
                "${HR_BUF_STEPS[idx]} мс",
                color = Color.White,
                fontSize = 20.sp,
                fontWeight = FontWeight.ExtraBold,
                maxLines = 1
            )
        }
        HrChip(
            HrOpt("+", false, idx < HR_BUF_STEPS.lastIndex) {
                HiRes.applyBufferMs(HR_BUF_STEPS[idx + 1])
            },
            Modifier.width(76.dp)
        )
    }
}

/** Дитеринг: действует на всех выходах (динамик, Bluetooth, AUX, USB, другие), кроме Bit-Perfect. */
@Composable
private fun HrDitherBlock() {
    HrInfoHeader(
        "Дитеринг",
        "Дитеринг",
        "Применяется при понижении разрядности до 16 или 24 бит. В режиме Bit-Perfect дитеринг выключен."
    )
    val opts = HR_DITHER.mapIndexed { i, l ->
        HrOpt(l, HiRes.ditherMode == i) { HiRes.applyDitherMode(i) }
    }
    Column(
        Modifier.padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        HrChipRow(opts.subList(0, 3))
        HrChipRow(opts.subList(3, 5), listOf(1.7f, 1f))
    }
}

/** Каркас подэкрана: заголовок, назад, затемнение при выключенном мастер-режиме. */
@Composable
internal fun HrSubPage(title: String, content: @Composable () -> Unit) {
    val s = AudioFx.state
    SettingsPage(title, onBack = { SettingsNav.back() }) {
        Dim(!s.hr) { Column { content() } }
    }
}

// ───────────────────────── A. Статус движка ─────────────────────────

private val HrRed = Color(0xFFFF453A)
private val HrOrange = Color(0xFFFFB340)
private const val HR_NA = "NOT AVAILABLE"

private fun driverName(d: OutputDriver): String = when (d) {
    OutputDriver.AAUDIO -> "AAudio"
    OutputDriver.AUDIOTRACK -> "AudioTrack"
    OutputDriver.OPENSL_ES -> "OpenSL ES"
    OutputDriver.USB_DIRECT -> "USB Direct"
}

private fun precisionName(p: DspPrecision): String = if (p == DspPrecision.FLOAT64) "Float64" else "Float32"

private fun btText(): String = HiRes.btCodecLabel().replace("Unknown", HR_NA)

/** Строка «параметр — значение» в плотной таблице. */
@Composable
private fun HrStat(label: String, value: String) {
    Box(Modifier.fillMaxWidth().height(1.dp).background(SetLine))
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, color = SetGray, fontSize = 13.sp, modifier = Modifier.weight(0.45f))
        Text(
            value.ifBlank { HR_NA },
            color = if (value.isBlank() || value == HR_NA) SetGray else Color.White,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(0.55f)
        )
    }
}

@Composable
private fun HrEngineStatus(on: Boolean) {
    val stt = HiRes.status
    val state = if (on) stt.engineState else EngineState.STOPPED
    val (stateText, color) = when (state) {
        EngineState.RUNNING -> "Running" to HrGreen
        EngineState.STOPPED -> "Stopped" to SetGray
        EngineState.ERROR -> "Error" to HrRed
    }
    val a = stt.actual
    val live = on && a.valid
    EqHeader("Hi-Res Engine")
    SetGroup {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            EnIcon(EnGlyph.HIRES_BADGE, size = 28.dp)
            Spacer(Modifier.size(12.dp))
            Text("Engine", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            Box(Modifier.size(9.dp).clip(CircleShape).background(color))
            Spacer(Modifier.size(8.dp))
            Text(stateText, color = color, fontSize = 16.sp, fontWeight = FontWeight.ExtraBold)
        }
        HrStat("Active Output Driver", if (live) driverName(stt.driver) else HR_NA)
        HrStat("Current Device", if (on) a.routedDevice.ifBlank { stt.route } else HR_NA)
        HrStat("Current PCM Format", if (live) encDetail(a.encoding) else HR_NA)
        HrStat("Actual Sample Rate", if (live) hzLabel(a.sampleRate) else HR_NA)
        HrStat("Actual Bit Depth", if (live) encLabel(a.encoding) else HR_NA)
        HrStat("Output Channels", if (on && stt.channels > 0) stt.channels.toString() else HR_NA)
        HrStat(
            "Buffer",
            if (live && stt.actualBufferMs > 0) "${stt.actualBufferMs} мс / ${a.bufferFrames} frames" else HR_NA
        )
        HrStat("Latency", if (live && stt.actualBufferMs > 0) "≥ ${stt.actualBufferMs} мс (только буфер)" else HR_NA)
        HrStat("Underruns", if (live) stt.underruns.toString() else HR_NA)
    }
}

// ───────────────────────── B. Тракт сигнала ─────────────────────────

private fun stateLabel(s: SignalPathStage.State): String = when (s) {
    SignalPathStage.State.ACTIVE -> "ACTIVE"
    SignalPathStage.State.BYPASSED -> "BYPASSED"
    SignalPathStage.State.FAILED -> "FAILED"
    SignalPathStage.State.UNSUPPORTED -> "UNSUPPORTED"
    SignalPathStage.State.NOT_AVAILABLE -> HR_NA
}

private fun stateColor(s: SignalPathStage.State): Color = when (s) {
    SignalPathStage.State.ACTIVE -> HrGreen
    SignalPathStage.State.BYPASSED -> SetGray
    SignalPathStage.State.FAILED -> HrRed
    SignalPathStage.State.UNSUPPORTED -> HrOrange
    SignalPathStage.State.NOT_AVAILABLE -> SetGray
}

private fun tierLabel(t: OnlineQualityTier): String = when (t) {
    OnlineQualityTier.HI_RES -> "Hi-Res"
    OnlineQualityTier.LOSSLESS -> "Lossless"
    OnlineQualityTier.LOSSY -> "Lossy"
    OnlineQualityTier.UNKNOWN -> "Unknown"
}

private class HrNode(
    val title: String,
    val glyph: EnGlyph,
    val state: SignalPathStage.State,
    val detail: String,
    val badge: String? = null
)

/** Объединяет две ступени движка: важнее сбой, затем активность. */
private fun mergeState(a: SignalPathStage.State, b: SignalPathStage.State): SignalPathStage.State {
    val order = listOf(
        SignalPathStage.State.FAILED,
        SignalPathStage.State.UNSUPPORTED,
        SignalPathStage.State.ACTIVE,
        SignalPathStage.State.BYPASSED,
        SignalPathStage.State.NOT_AVAILABLE
    )
    return order.first { it == a || it == b }
}

private fun signalNodes(stt: HrStatus, on: Boolean): List<HrNode> {
    val map = if (on) stt.signalPath.associateBy { it.step } else emptyMap()
    fun st(s: SignalPathStage.Step) = map[s]?.state ?: SignalPathStage.State.NOT_AVAILABLE
    fun dt(s: SignalPathStage.Step) = map[s]?.detail.orEmpty()
    fun join(vararg parts: String) = parts.filter { it.isNotBlank() }.joinToString("\n")

    val source = st(SignalPathStage.Step.SOURCE)
    val decoder = st(SignalPathStage.Step.DECODER)
    val live = on && stt.streamKnown
    val decoded = if (live && stt.fileRate > 0) {
        listOf(if (stt.sourceEnc > 0) encDetail(stt.sourceEnc) else "", hzLabel(stt.fileRate))
            .filter { it.isNotBlank() && it != "—" }.joinToString(" · ")
    } else ""
    val rsIn = if (live && stt.fileRate > 0) "Вход: " + hzLabel(stt.fileRate) else ""
    val rsOut = if (live && stt.fileRate > 0) {
        "Выход: " + hzLabel(if (stt.resamplerActive) stt.targetRate else stt.fileRate)
    } else ""
    val active = map.isNotEmpty() && live && stt.engineState != EngineState.ERROR
    val dsp = if (!active) source else {
        val processing = listOf(
            SignalPathStage.Step.EQ,
            SignalPathStage.Step.SPATIAL,
            SignalPathStage.Step.DVC,
            SignalPathStage.Step.RESAMPLER
        ).any { st(it) == SignalPathStage.State.ACTIVE }
        if (processing) SignalPathStage.State.ACTIVE else SignalPathStage.State.BYPASSED
    }
    val device = if (on && stt.actual.valid) SignalPathStage.State.ACTIVE else SignalPathStage.State.NOT_AVAILABLE
    val hardware = join(
        stt.actual.routedDevice.ifBlank { stt.route },
        stt.hardware,
        if (HiRes.route == HrOut.BT) "Кодек: " + btText() else "",
        if (stt.mixerBitPerfect) "Bit-Perfect подтверждён системой" else ""
    )

    return listOf(
        HrNode(
            if (live && stt.online) "Online Stream" else "Source File",
            EnGlyph.PATH_SOURCE, source, if (live) stt.file else "",
            if (live && stt.online) tierLabel(stt.onlineTier) else null
        ),
        HrNode("Codec / Decoder", EnGlyph.PATH_DECODER, decoder, dt(SignalPathStage.Step.DECODER)),
        HrNode(
            "Decoder Output", EnGlyph.PATH_DECODER,
            if (decoded.isBlank()) SignalPathStage.State.NOT_AVAILABLE else decoder.takeIf {
                it != SignalPathStage.State.NOT_AVAILABLE
            } ?: SignalPathStage.State.ACTIVE,
            decoded
        ),
        HrNode(
            "Resampler", EnGlyph.PATH_RESAMPLER, st(SignalPathStage.Step.RESAMPLER),
            join(rsIn, rsOut, dt(SignalPathStage.Step.RESAMPLER))
        ),
        HrNode(
            "DSP Processing", EnGlyph.PATH_DSP, dsp,
            if (live) join(precisionName(stt.precision), dt(SignalPathStage.Step.SPATIAL)) else ""
        ),
        HrNode("EQ / Tone", EnGlyph.PATH_EQ, st(SignalPathStage.Step.EQ), dt(SignalPathStage.Step.EQ)),
        HrNode(
            "DVC / Gain", EnGlyph.PATH_DVC_GAIN,
            mergeState(st(SignalPathStage.Step.DVC), st(SignalPathStage.Step.GAIN)),
            join(
                if (live) "DVC: " + dt(SignalPathStage.Step.DVC) else "",
                if (live) "Gain: " + dt(SignalPathStage.Step.GAIN) else ""
            )
        ),
        HrNode(
            "Limiter / Dither", EnGlyph.PATH_LIMITER_DITHER,
            mergeState(st(SignalPathStage.Step.LIMITER), st(SignalPathStage.Step.DITHER)),
            join(
                if (live) "Limiter: " + dt(SignalPathStage.Step.LIMITER) else "",
                if (live) "Dither: " + dt(SignalPathStage.Step.DITHER) else ""
            )
        ),
        HrNode(
            "Output Driver",
            if (on && stt.actual.valid) outputDriverGlyph(stt.driver) else EnGlyph.PATH_OUTPUT_DRIVER,
            st(SignalPathStage.Step.OUTPUT),
            join(if (on && stt.actual.valid) driverName(stt.driver) else "", dt(SignalPathStage.Step.OUTPUT))
        ),
        HrNode("Hardware / Audio Device", EnGlyph.PATH_HARDWARE, device, if (on) hardware else "")
    )
}

@Composable
private fun HrNodeRow(num: Int, n: HrNode) {
    if (num > 1) Box(Modifier.fillMaxWidth().height(1.dp).background(SetLine))
    val color = stateColor(n.state)
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp)) {
        EnIcon(n.glyph, size = 24.dp, tint = if (n.state == SignalPathStage.State.ACTIVE) Color.White else SetGray)
        Spacer(Modifier.size(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "$num. ${n.title}",
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    stateLabel(n.state),
                    color = color,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.ExtraBold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(color.copy(alpha = 0.16f))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
            if (n.badge != null) {
                Text(n.badge, color = HrOrange, fontSize = 12.sp, fontWeight = FontWeight.ExtraBold)
            }
            if (n.detail.isNotBlank()) {
                Text(n.detail, color = SetGray, fontSize = 13.sp, lineHeight = 17.sp)
            }
        }
    }
}

@Composable
private fun HrSignalPath(on: Boolean) {
    val stt = HiRes.status
    val fx = AudioFx.state
    // Эквалайзер и баланс живут вне Hi-Res движка: при их смене движок пересобирает тракт.
    LaunchedEffect(fx.hpLive, fx.bal, fx.mono, fx.vol, fx.tx, fx.ty, fx.tl, fx.th) { HiRes.engine?.pathChanged() }
    HrInfoHeader(
        "Signal Path",
        "Порядок ступеней",
        "Показ как в Poweramp. Внутри приложения ресемплер работает после эквалайзера и DVC, перед усилением и лимитером."
    )
    SetGroup {
        signalNodes(stt, on).forEachIndexed { i, n -> HrNodeRow(i + 1, n) }
    }
}

// ───────────────────────── C. Настройки движка ─────────────────────────

@Composable
private fun HrDriverAndPrecision() {
    val ctx = LocalContext.current
    var driver by remember { mutableStateOf(PlaybackService.driverChoice) }
    var precision by remember { mutableStateOf(PlaybackService.precisionChoice) }
    val aaudio = NativeAAudioBridge.available
    fun select(d: OutputDriver, p: DspPrecision) {
        driver = d
        precision = p
        PlaybackService.setEngine(ctx, d, p)
    }

    HrInfoHeader(
        "Output Driver",
        "Драйверы вывода",
        "AAudio: нативный вывод. AudioTrack: стандартный вывод Android. USB Direct: AAudio в exclusive-режиме на USB ЦАП, " +
            "не собственный USB-драйвер. OpenSL ES в этой сборке не реализован. При разрядности 32 бит поток открывает AudioTrack."
    )
    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        HrChipRow(
            listOf(
                HrOpt("AAudio", driver == OutputDriver.AAUDIO, aaudio) { select(OutputDriver.AAUDIO, precision) },
                HrOpt("AudioTrack", driver == OutputDriver.AUDIOTRACK) { select(OutputDriver.AUDIOTRACK, precision) }
            )
        )
        HrChipRow(
            listOf(
                HrOpt("OpenSL ES", false, false) {},
                HrOpt("USB Direct", driver == OutputDriver.USB_DIRECT, aaudio && HiRes.route == HrOut.USB) {
                    select(OutputDriver.USB_DIRECT, precision)
                }
            )
        )
    }

    EqHeader("DSP Precision")
    Column(Modifier.padding(horizontal = 16.dp)) {
        HrChipRow(
            DspPrecision.entries.map { p ->
                HrOpt(precisionName(p), precision == p) { select(driver, p) }
            }
        )
    }
    EqHint("Сейчас цепочка работает в " + precisionName(HiRes.status.precision) + ".")
}

@Composable
private fun HrEngineSettings() {
    val out = HiRes.route
    val prof = HiRes.profile(out)
    val stt = HiRes.status
    EqHeader("Audio Engine Settings", activeKind(out).short)
    HrDriverAndPrecision()
    HrPerfect(out, "Bit-Perfect / Direct", "Без обработки, для текущего выхода")
    Dim(prof.perfect) {
        Column {
            HrRateBlock(out, true, fixed = if (out == HrOut.SPEAKER) HiRes.speakerRates else null)
            HrDepthBlock(out, true, HrDepth.entries)
            EqHeader("Resampler Quality")
            SetGroup {
                HrInfo(
                    "Алгоритм",
                    if (stt.resamplerActive) "Oboe Best (при сбое Polyphase). Качество фиксированное"
                    else "Не работает: частота не меняется",
                    false
                )
            }
            HrBufferStepper()
            EqHint("Размер буфера действует на прямой трек PCM 32 бит. AAudio и ExoPlayer выбирают буфер сами.")
            HrDitherBlock()
            HrGainBlock(out)
            EqHeader("Limiter / Headroom")
            SetGroup {
                SetRow(
                    IcShield,
                    "Запас Headroom",
                    "True Peak лимитер включается автоматически при усилении, DVC и Float-обработке",
                    trailing = { EnSwitch(!prof.noHeadroom) }
                ) { HiRes.update(out) { it.copy(noHeadroom = !it.noHeadroom) } }
            }
        }
    }
}

// ───────────────────────── Главный экран ─────────────────────────

@Composable
fun HiResPage() {
    val s = AudioFx.state
    val stt = HiRes.status
    val cur = rememberActiveKind()
    var confirmReset by remember { mutableStateOf(false) }
    val ctx = LocalContext.current

    SettingsPage(
        "Audio Control Center",
        onBack = { SettingsNav.back() },
        trailing = {
            EnSwitch(s.hr) {
                SettingsNav.gate(FxGroup.HR) { AudioFx.update { it.copy(hr = !it.hr) } }
            }
        }
    ) {
        HrEngineStatus(s.hr)
        HrSignalPath(s.hr)

        Dim(!s.hr) {
            Column {
                HrEngineSettings()

                EqHeader("Device Information & USB DAC")
                SetGroup {
                    HrKind.entries.forEachIndexed { i, k ->
                        val on = cur == k
                        val status = when {
                            on && k == HrKind.BT -> "Активно · " + btText()
                            on && k == HrKind.SPK && stt.hardware.isNotBlank() -> "Активно · " + stt.hardware
                            on -> "Активно · " + stt.stream.ifBlank { "подключено" }
                            k == HrKind.SPK -> null
                            else -> "Не активно"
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
                HrReplayGainBlock()

                EqHeader("Дополнительно")
                SetGroup {
                    SetRow(
                        IcEq,
                        "Параметрический эквалайзер",
                        if (HiRes.peqEnabled) "Активно" else "Выкл",
                        trailing = { Chevron() }
                    ) { SettingsNav.push("hr_peq") }
                    SetRow(
                        IcUsb,
                        "Автоактивация USB ЦАП",
                        null,
                        divider = true,
                        trailing = { EnSwitch(HiRes.autoUsb) }
                    ) {
                        HiRes.applyAutoUsb(!HiRes.autoUsb)
                    }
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
                            PlaybackService.setEngine(ctx, OutputDriver.AUDIOTRACK, DspPrecision.FLOAT32)
                            confirmReset = false
                        } else {
                            confirmReset = true
                        }
                    }
                }
            }
        }

        // Аудиофокус работает независимо от Hi-Res движка, поэтому блок вне Dim.
        EqHeader("Аудиофокус")
        SetGroup {
            SetRow(
                IcShield,
                "Не прерываться при потере фокуса",
                "Музыка играет поверх других приложений и игр. Входящий звонок всё равно ставит на паузу",
                trailing = { EnSwitch(AudioFocusSettings.ignoreFocus) }
            ) { AudioFocusSettings.applyIgnoreFocus(!AudioFocusSettings.ignoreFocus) }
            SetRow(
                IcFader,
                "Без понижения громкости (No Ducking)",
                "Уведомления и игры не приглушают музыку",
                divider = true,
                trailing = { EnSwitch(AudioFocusSettings.noDucking) }
            ) { AudioFocusSettings.applyNoDucking(!AudioFocusSettings.noDucking) }
        }
    }
}

private fun hrResetAll() {
    HrOut.entries.forEach { o -> HiRes.update(o) { HrProfile() } }
    HiRes.applyDvcStep(DvcProcessor.DEFAULT_STEP)
    HiRes.applyAutoUsb(false)
    HiRes.applyCrossfeed(false)
    HiRes.applyDitherMode(2)
    HiRes.applyBufferMs(100)
    HiRes.applyRgMode(0)
    HiRes.applyRgPreamp(0f)
    HiRes.applyRgClipPrevent(true)
    HiRes.applyPeqEnabled(false)
    HiRes.applyPeqPreamp(0f)
    AudioFocusSettings.applyIgnoreFocus(false)
    AudioFocusSettings.applyNoDucking(false)
}

// ───────────────────────── Информация об устройстве ─────────────────────────

private fun deviceOut(type: Int): HrOut? = when (type) {
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> HrOut.SPEAKER
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
    AudioDeviceInfo.TYPE_WIRED_HEADSET,
    AudioDeviceInfo.TYPE_LINE_ANALOG,
    AudioDeviceInfo.TYPE_LINE_DIGITAL -> HrOut.AUX
    AudioDeviceInfo.TYPE_USB_DEVICE,
    AudioDeviceInfo.TYPE_USB_HEADSET,
    AudioDeviceInfo.TYPE_USB_ACCESSORY -> HrOut.USB
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
    AudioDeviceInfo.TYPE_BLE_HEADSET,
    AudioDeviceInfo.TYPE_BLE_SPEAKER -> HrOut.BT
    else -> null
}

private fun systemEnc(e: Int): String = when (e) {
    AudioFormat.ENCODING_PCM_16BIT -> "16 бит"
    AudioFormat.ENCODING_PCM_24BIT_PACKED -> "24 бит"
    AudioFormat.ENCODING_PCM_32BIT -> "32 бит"
    AudioFormat.ENCODING_PCM_FLOAT -> "Float 32"
    else -> ""
}

/** Что сообщает система о подключённых устройствах этого вида. Кнопка перечитывает список. */
@Composable
private fun HrDeviceInfo(out: HrOut) {
    val ctx = LocalContext.current
    var tick by remember { mutableStateOf(0) }
    val devices = remember(tick, HiRes.route) {
        ctx.getSystemService(AudioManager::class.java)
            ?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .orEmpty()
            .filter { deviceOut(it.type) == out }
    }
    EqHeader("Информация об устройстве")
    SetGroup {
        if (devices.isEmpty()) {
            HrInfo("Устройство", "Не подключено", false)
        }
        devices.forEachIndexed { i, d ->
            HrInfo("Название", d.productName?.toString().orEmpty(), i > 0)
            HrInfo("Частоты (система)", d.sampleRates.sorted().joinToString(" · ") { hzLabel(it) }.ifBlank { HR_NA }, true)
            HrInfo(
                "PCM (система)",
                d.encodings.map { systemEnc(it) }.filter { it.isNotBlank() }.distinct().joinToString(" · ").ifBlank { HR_NA },
                true
            )
            HrInfo("Каналы", d.channelCounts.sorted().joinToString(" · ").ifBlank { HR_NA }, true)
        }
    }
    SetGroup {
        SetRow(IcReset, "Обновить сведения", null, trailing = { }) {
            tick++
            HiRes.engine?.refresh(false)
        }
    }
}

private const val ACTION_USB_PERMISSION = "com.enmusic.app.USB_PERMISSION"

private fun requestUsbAccess(ctx: Context, manager: UsbManager, device: UsbDevice) {
    val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
    val intent = Intent(ACTION_USB_PERMISSION).setPackage(ctx.packageName)
    manager.requestPermission(device, PendingIntent.getBroadcast(ctx, 0, intent, flags))
}

/** Дескрипторы USB Audio Class: запрос разрешения и чтение частот и разрядности самого ЦАП. */
@Composable
private fun HrUsbDescriptors() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val manager = remember { ctx.getSystemService(Context.USB_SERVICE) as UsbManager }
    val detector = remember { UsbDacDetector(ctx.applicationContext) }
    var device by remember { mutableStateOf<UsbDevice?>(null) }
    var allowed by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf<UsbDacInfo?>(null) }
    var message by remember { mutableStateOf("") }

    // Ответ на запрос разрешения и подключение ЦАП отслеживаются опросом, пока открыта страница.
    LaunchedEffect(Unit) {
        while (true) {
            val d = detector.audioDevices().firstOrNull()
            if (d?.deviceName != device?.deviceName) {
                info = null
                message = ""
            }
            device = d
            allowed = d != null && manager.hasPermission(d)
            delay(1000)
        }
    }

    fun read(d: UsbDevice) {
        val allowClaim = HiRes.status.engineState != EngineState.RUNNING
        message = "Чтение…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                detector.clear()
                detector.detect(d, allowClaim)
            }
            info = result
            message = when {
                result == null -> "Дескрипторы прочитать не удалось"
                !result.ratesComplete && !allowClaim -> "Не все частоты прочитаны. Поставьте на паузу и повторите"
                !result.ratesComplete -> "ЦАП сообщил не все частоты"
                else -> ""
            }
            HiRes.engine?.refresh(false)
        }
    }

    EqHeader("UAC-дескрипторы")
    val result = info
    SetGroup {
        HrInfo("USB-устройство", device?.productName ?: "Не найдено", false)
        if (result != null) {
            HrInfo("Версия", "UAC " + result.uacVersion, true)
            HrInfo("Частоты", result.sampleRates.joinToString(" · ") { hzLabel(it) }.ifBlank { HR_NA }, true)
            HrInfo("Разрядность", result.bitDepths.joinToString(" · ") { "$it бит" }.ifBlank { HR_NA }, true)
            HrInfo("Каналы", result.formats.map { it.channels }.distinct().sorted().joinToString(" · ").ifBlank { HR_NA }, true)
        }
        if (message.isNotBlank()) HrInfo("Состояние", message, true)
    }
    val d = device
    if (d != null) {
        SetGroup {
            SetRow(
                IcUsb,
                if (allowed) "Прочитать дескрипторы" else "Разрешить доступ к ЦАП",
                null,
                trailing = { Chevron() }
            ) {
                if (manager.hasPermission(d)) read(d) else requestUsbAccess(ctx, manager, d)
            }
        }
    }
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
            HrDeviceInfo(HrOut.USB)
            HrUsbDescriptors()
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
            HrPerfect(out, "Bit-Perfect", "Без обработки")

            // Bit-Perfect блокирует всё ниже, включая разрядность
            Dim(prof.perfect) {
                Column {
                    HrDirectSound(out)
                    HrDepthBlock(out, active, HrDepth.entries)
                    HrRateBlock(out, active)
                    HrDitherBlock()
                    HrBufferStepper()
                    HrGainBlock(out)
                }
            }
            HrOutToggles(out)
        }
    }
}

// ───────────────────────── Bluetooth ─────────────────────────

private class HrCodec(val name: String, val max: String)

/** Единственный Hi-Res кодек Bluetooth в приложении, рядом максимальный поток. */
private val HrBtHiResCodecs = listOf(
    HrCodec("LDAC", "24 бит · 96 кГц")
)

/** Стандартные кодеки Android: только информация, не Hi-Res. Воспроизведение через них работает как обычно. */
private val HrBtSystemCodecs = listOf(
    HrCodec("AAC", "16 бит · 44,1 кГц"),
    HrCodec("SBC", "16 бит · 44,1 кГц"),
    HrCodec("LC3 (LE Audio)", "16–24 бит · 48 кГц")
)

private fun codecIsActive(c: HrCodec, cur: String?): Boolean =
    cur != null && (c.name.equals(cur, ignoreCase = true) || c.name.startsWith("$cur ", ignoreCase = true))

private fun openDeveloperSettings(ctx: Context) {
    val tries = listOf(
        Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
        Intent(Settings.ACTION_DEVICE_INFO_SETTINGS),
        Intent(Settings.ACTION_SETTINGS)
    )
    for (i in tries) {
        try {
            ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        } catch (t: Throwable) {
        }
    }
}

private fun openAppSettings(ctx: Context) {
    try {
        ctx.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ctx.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    } catch (t: Throwable) {
    }
}

/**
 * Качество LDAC: 990 / 660 / 330 / Adaptive.
 * Android не даёт приложению менять битрейт A2DP (нужно BLUETOOTH_PRIVILEGED, оно только у системных приложений),
 * поэтому выбор хранится как предпочтение приложения, а реальный режим читается из системы и показан отдельно.
 */
@Composable
private fun HrLdacBlock() {
    val ctx = LocalContext.current
    val pref = HiRes.ldacPref
    val opts = listOf("990" to "990", "660" to "660", "330" to "330", "adaptive" to "Adaptive")
    HrInfoHeader(
        "Качество LDAC",
        "Почему режим нельзя сменить",
        "Android не позволяет приложению менять битрейт Bluetooth A2DP: для этого нужно разрешение BLUETOOTH_PRIVILEGED, " +
            "оно доступно только системным приложениям. Поэтому выбранный режим сохраняется как пожелание приложения, " +
            "а реально действующий режим читается из системы и показан отдельно.\n\n" +
            "Чтобы изменить его, откройте параметры разработчика: «Качество воспроизведения аудио Bluetooth LDAC»."
    )
    Column(Modifier.padding(horizontal = 16.dp)) {
        HrChipRow(
            opts.map { (k, label) -> HrOpt(label, pref == k) { HiRes.applyLdacPref(k) } },
            weights = listOf(1f, 1f, 1f, 1.6f)
        )
    }
    SetGroup {
        HrInfo(
            "Выбрано в приложении",
            if (pref == "adaptive") "Adaptive" else "$pref kbps",
            false
        )
        HrInfo("Сейчас активно в системе", btText(), true)
    }
    SetGroup {
        SetRow(
            IcBt,
            "Открыть параметры разработчика",
            null,
            trailing = { Chevron() }
        ) { openDeveloperSettings(ctx) }
    }
}

/** Активный кодек яркий, остальные затемнены и не нажимаются. */
@Composable
private fun HrCodecRow(c: HrCodec, active: Boolean, divider: Boolean) {
    if (divider) Box(Modifier.fillMaxWidth().height(1.dp).background(SetLine))
    Row(
        Modifier
            .fillMaxWidth()
            .background(if (active) Color(0x1AFFFFFF) else Color.Transparent)
            .alpha(if (active) 1f else 0.35f)
            .padding(horizontal = 16.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(if (active) HrGreen else Color.Transparent)
        )
        Spacer(Modifier.size(12.dp))
        Text(
            c.name,
            color = Color.White,
            fontSize = 17.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.weight(1f)
        )
        Text(
            c.max,
            color = if (active) Color.White else SetGray,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
fun HiResBtPage() {
    val ctx = LocalContext.current
    val out = HrOut.BT
    val active = HiRes.route == out
    val stt = HiRes.status
    HrSubPage("Bluetooth") {
        Column {
            HrDeviceInfo(HrOut.BT)
            EqHeader("Гарнитура")
            SetGroup {
                HrInfo("Подключено", if (active) stt.route else "Не подключена", false)
            }

            EqHeader("Кодек Hi-Res")
            SetGroup {
                HrBtHiResCodecs.forEachIndexed { i, c ->
                    HrCodecRow(c, codecIsActive(c, HiRes.btCodec), i > 0)
                }
            }

            EqHeader("Системные кодеки")
            SetGroup {
                HrBtSystemCodecs.forEachIndexed { i, c ->
                    HrCodecRow(c, codecIsActive(c, HiRes.btCodec), i > 0)
                }
            }
            EqHint("AAC, SBC и LC3 это стандартные кодеки Android. Звук через них играет как обычно, но Hi-Res они не дают.")

            SetGroup {
                if (HiRes.btPermissionMissing) {
                    SetRow(
                        IcBt,
                        "$HR_NA (нужно разрешение)",
                        "Разрешите «Устройства поблизости» для чтения кодека",
                        trailing = { Chevron() }
                    ) { openAppSettings(ctx) }
                } else {
                    HrInfo("Состояние кодека", if (active) btText() else "Не подключена", false)
                }
            }

            HrLdacBlock()

            HrDirectSound(
                out,
                hint = "Отключите «Абсолютную громкость» в настройках разработчика."
            )
            HrDepthBlock(out, active, HrDepth.entries)
            HrRateBlock(out, active, note = "Частоту выбирает кодек.")
            HrDitherBlock()
            EqHeader("Обработка")
            SetGroup {
                SetRow(
                    IcCross,
                    "Crossfeed",
                    null,
                    trailing = { EnSwitch(HiRes.crossfeed) }
                ) {
                    HiRes.applyCrossfeed(!HiRes.crossfeed)
                }
            }
            EqHint("Часть каждого канала подмешивается в другой, как при прослушивании колонок. Только для стерео.")
            HrGainBlock(out)
            HrOutToggles(out)
        }
    }
}

// ───────────────────────── Проводная гарнитура / AUX ─────────────────────────

@Composable
fun HiResAuxPage() {
    val out = HrOut.AUX
    val active = HiRes.route == out
    val prof = HiRes.profile(out)
    val hpOn = AudioFx.state.hpOn
    HrSubPage("Проводная гарнитура / AUX") {
        Column {
            HrDeviceInfo(HrOut.AUX)
            HrPerfect(out, "Bit-Perfect / Direct")
            Dim(prof.perfect) {
                Column {
                    HrDirectSound(out)
                    HrDepthBlock(out, active, HrDepth.entries)
                    HrRateBlock(out, active)
                    HrDitherBlock()
                    HrBufferStepper()
                    EqHeader("Обработка")
                    SetGroup {
                        SetRow(
                            IcEq,
                            "Эквалайзер наушников (64-бит)",
                            null,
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
                            null,
                            divider = true,
                            trailing = { EnSwitch(HiRes.crossfeed) }
                        ) {
                            HiRes.applyCrossfeed(!HiRes.crossfeed)
                        }
                    }
                    HrGainBlock(out)
                }
            }
            HrOutToggles(out)
        }
    }
}

// ───────────────────────── Динамик ─────────────────────────

@Composable
fun HiResSpeakerPage() {
    val out = HrOut.SPEAKER
    val active = HiRes.route == out
    HrSubPage("Динамик") {
        Column {
            HrDeviceInfo(HrOut.SPEAKER)
            HrDirectSound(out)
            HrDepthBlock(out, active, HrDepth.entries)
            HrRateBlock(
                out, active,
                fixed = HiRes.speakerRates,
                note = "Динамик получает звук через системный микшер Android. Частоты 44,1…384 кГц считает Oboe-ресемплер приложения, " +
                    "но аппаратура работает на " + hzLabel(HiRes.speakerHwRate) + ", и более высокую частоту микшер понизит."
            )
            HrDitherBlock()
            HrOutToggles(out)
        }
    }
}

// ───────────────────────── Другие устройства ─────────────────────────

@Composable
fun HiResOtherPage() {
    val out = HrOut.OTHER
    val active = HiRes.route == out
    val prof = HiRes.profile(out)
    HrSubPage("Другие устройства") {
        Column {
            HrDirectSound(out)
            HrDepthBlock(out, active, HrDepth.entries)
            HrRateBlock(out, active)
            Dim(prof.perfect) {
                Column {
                    HrDitherBlock()
                    HrBufferStepper()
                }
            }
            HrGainBlock(out)
            HrOutToggles(out)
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
    sb.appendLine("requested = ${stt.requested.ifBlank { "—" }}")
    sb.appendLine("hardware = ${stt.hardware.ifBlank { "—" }}")
    sb.appendLine("actualBufferMs = ${stt.actualBufferMs}")
    sb.appendLine("underruns = ${stt.underruns}")
    sb.appendLine()
    sb.appendLine("[AudioTrack measured]")
    val ac = stt.actual
    sb.appendLine("source = ${ac.source.ifBlank { "—" }}")
    sb.appendLine("sampleRate = ${ac.sampleRate}, encoding = ${encLabel(ac.encoding)}, bufferFrames = ${ac.bufferFrames}")
    sb.appendLine("routedDevice = ${ac.routedDevice.ifBlank { "—" }} (measured = ${ac.routedMeasured})")
    sb.appendLine("mixerBitPerfect = ${stt.mixerBitPerfect}")
    sb.appendLine()
    sb.appendLine("[profile ${route.key}]")
    sb.appendLine("depth = ${prof.depth.key}, rate = ${prof.rate}, perfect = ${prof.perfect}")
    sb.appendLine("gain = ${prof.gainDb} дБ, dvc = ${prof.dvcActive}, dvcStep = ${HiRes.dvcStep}")
    sb.appendLine("noEq = ${prof.noEq}, noHeadroom = ${prof.noHeadroom}, noDucking = ${AudioFocusSettings.noDucking}")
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
