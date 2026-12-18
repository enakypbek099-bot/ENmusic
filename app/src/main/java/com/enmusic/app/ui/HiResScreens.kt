package com.enmusic.app.ui

import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.enmusic.app.player.AudioFocusSettings
import com.enmusic.app.player.AudioFx
import com.enmusic.app.player.DIAG_UNKNOWN
import com.enmusic.app.player.DiagInput
import androidx.media3.common.C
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
import com.enmusic.app.player.ResamplerMode
import com.enmusic.app.player.SignalPathStage
import com.enmusic.app.player.UsbDacDetector
import com.enmusic.app.player.UsbDacInfo
import com.enmusic.app.player.buildDiagnostics
import com.enmusic.app.player.diagnosticsText
import com.enmusic.app.player.encDetail
import com.enmusic.app.player.encLabel
import com.enmusic.app.player.hzLabel
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ───────────────────────── Палитра ─────────────────────────

private val HrCardBg = Color(0xFF141418)
private val HrRaised = Color(0xFF1E1E24)
private val HrStroke = Color(0xFF26262C)
private val HrMuted = Color(0xFFA29FAE)
private val HrBlue = Color(0xFF0A84FF)
private val HrActiveBg = Color(0xFF161E2A)
private val HrGreen = Color(0xFF34C759)
private val HrRed = Color(0xFFFF453A)
private val HrOrange = Color(0xFFFFB340)
private val HrCardShape = RoundedCornerShape(16.dp)

// ───────────────────────── SVG-иконки (viewBox 24) ─────────────────────────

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
private val IcHeadphones = listOf("M4 15v-3a8 8 0 0 1 16 0v3", "M4 14h3v6H4zM17 14h3v6h-3z")
private val IcSpeaker = listOf("M4 9h4l5-4v14l-5-4H4z", "M16 9a4 4 0 0 1 0 6M18.5 6.5a8 8 0 0 1 0 11")
private val IcDevice = listOf("M4 4h6v6H4zM14 4h6v6h-6zM4 14h6v6H4zM14 14h6v6h-6z")
private val IcEq = listOf("M4 6h7M15 6h5M13 4v4", "M4 12h3M11 12h9M9 10v4", "M4 18h9M17 18h3M15 16v4")
private val IcGainRg = listOf("M5 11a7 7 0 0 1 12-4M19 13a7 7 0 0 1-12 4", "M17 3v4h-4M7 21v-4h4")
private val IcInfo = listOf("M3 12a9 9 0 1 0 18 0a9 9 0 1 0-18 0", "M12 11v6M12 7.5v.1")
private val IcReset = listOf("M4 12a8 8 0 1 0 3-6.2M4 4v4h4")
private val IcCopy = listOf("M8 8h11v13H8zM5 16V3h11")
private val IcCross = listOf("M3 8c6 0 6 8 12 8h6M3 16c6 0 6-8 12-8h6")
private val IcBits = listOf("M5 4v6M9 4h3v6H9zM15 4h3v6h-3z", "M5 14h3v6H5zM12 14v6M17 14v6")
private val IcDvcOff = listOf("M4 9h4l4-4v14l-4-4H4z", "M16 9l5 6M21 9l-5 6")
private val IcWave = listOf("M4 10v4M8 6v12M12 3v18M16 7v10M20 10v4")
private val IcNoEq = listOf("M6 4v16M12 4v16M18 4v16M4 9h4M10 15h4M16 8h4", "M3 3l18 18")
private val IcNoDuck = listOf("M4 9h4l5-4v14l-5-4H4z", "M3 3l18 18")
private val IcClock = listOf("M3 12a9 9 0 1 0 18 0a9 9 0 1 0-18 0", "M12 7v5l3 2")
private val IcGain = listOf("M5 19L19 5", "M5 6h6M8 3v6M14 18h6")
private val IcShield = listOf("M12 3l8 4v5c0 4.5-3.2 8-8 9-4.8-1-8-4.5-8-9V7z")

// ───────────────────────── Виды выходов ─────────────────────────

private enum class HrKind(
    val route: String,
    val title: String,
    val short: String,
    val out: HrOut,
    val icon: List<String>
) {
    USB("hr_usb", "USB ЦАП", "USB", HrOut.USB, IcUsb),
    BT("hr_bt", "Bluetooth", "Bluetooth", HrOut.BT, IcBt),
    AUX("hr_aux", "Гарнитура / AUX", "AUX", HrOut.AUX, IcHeadphones),
    SPK("hr_spk", "Динамик", "Динамик", HrOut.SPEAKER, IcSpeaker),
    OTHER("hr_other", "Другие устройства", "Другое", HrOut.OTHER, IcDevice)
}

private val HR_BUF_STEPS = listOf(20, 40, 60, 80, 100, 150, 200, 300, 400, 500)
private val HR_DITHER = listOf("Нет (выкл.)", "RPDF", "TPDF (реком.)", "Shibata (Noise Shaping)", "A-Weighted")
private val HR_RG_MODES = listOf("Выкл", "Трек", "Альбом")
private const val HR_NA = "NOT AVAILABLE"

private fun activeKind(route: HrOut): HrKind = when (route) {
    HrOut.USB -> HrKind.USB
    HrOut.BT -> HrKind.BT
    HrOut.AUX -> HrKind.AUX
    HrOut.SPEAKER -> HrKind.SPK
    HrOut.OTHER -> HrKind.OTHER
}

private fun driverName(d: OutputDriver): String = when (d) {
    OutputDriver.AAUDIO -> "AAudio"
    OutputDriver.AUDIOTRACK -> "AudioTrack"
    OutputDriver.OPENSL_ES -> "OpenSL ES"
    OutputDriver.USB_DIRECT -> "USB Direct"
}

/**
 * Узкий срез HiRes.status для экранов настроек: без underruns, размера буфера, тракта и диагностики.
 * derivedStateOf пересобирает экран, только когда изменился сам срез, а не любая публикация статуса.
 */
@Composable
private fun rememberStatusSlice(): HrStatus {
    val slice by remember {
        derivedStateOf {
            val s = HiRes.status
            HrStatus(
                diagnostics = emptyList(),
                route = s.route,
                hardware = s.hardware,
                actual = s.actual.copy(underruns = 0, bufferFrames = 0),
                driver = s.driver,
                engineState = s.engineState,
                resamplerActive = s.resamplerActive,
                targetRate = s.targetRate
            )
        }
    }
    return slice
}

private fun precisionName(p: DspPrecision): String = if (p == DspPrecision.FLOAT64) "Float64" else "Float32"

private fun btText(): String = HiRes.btCodecLabel().replace("Unknown", HR_NA)

private fun gainFmt(g: Float): String =
    if (g <= 0f) "Выкл" else "+" + String.format(Locale.US, "%.1f", g).replace('.', ',') + " дБ"

private fun rgFmt(db: Float): String {
    val t = String.format(Locale.US, "%.1f", db).replace('.', ',')
    return (if (db > 0f) "+" else "") + t + " дБ"
}

// ───────────────────────── Базовые компоненты ─────────────────────────

@Composable
private fun HrGlyph(paths: List<String>, tint: Color, size: Dp = 22.dp) {
    val parsed = remember(paths) { paths.map { PathParser().parsePathString(it).toPath() } }
    Canvas(Modifier.size(size)) {
        val k = this.size.width / 24f
        scale(k, k, pivot = Offset.Zero) {
            parsed.forEach {
                drawPath(it, tint, style = Stroke(1.7f, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
    }
}

@Composable
private fun HrIconBadge(paths: List<String>, tint: Color = Color(0xFFC9C7D1)) {
    Box(
        Modifier.size(40.dp).clip(CircleShape).background(HrRaised).border(1.dp, HrStroke, CircleShape),
        contentAlignment = Alignment.Center
    ) { HrGlyph(paths, tint) }
}

/** Компактный матово-золотой бейдж Hi-Res AUDIO. */
@Composable
private fun HrBadge(size: Dp) {
    // Paint и Typeface создаются один раз, а не на каждый кадр отрисовки.
    val paint = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = android.graphics.Paint.Align.CENTER
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
    }
    Canvas(Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val radius = CornerRadius(w * 0.08f)
        drawRoundRect(
            Brush.verticalGradient(listOf(Color(0xFFD9BD72), Color(0xFFA8843C))),
            cornerRadius = radius
        )
        drawRect(Color(0xFF1C180F), topLeft = Offset(w * 0.05f, h * 0.60f), size = Size(w * 0.90f, h * 0.35f))
        paint.color = Color(0xFF17130A).toArgb()
        paint.textSize = h * 0.29f
        drawContext.canvas.nativeCanvas.drawText("Hi·Res", w / 2f, h * 0.43f, paint)
        paint.color = Color(0xFFD9BD72).toArgb()
        paint.textSize = h * 0.21f
        drawContext.canvas.nativeCanvas.drawText("AUDIO", w / 2f, h * 0.85f, paint)
    }
}

@Composable
private fun HrCard(
    modifier: Modifier = Modifier,
    active: Boolean = false,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit
) {
    Box(
        modifier
            .padding(horizontal = 16.dp, vertical = 3.dp)
            .fillMaxWidth()
            .clip(HrCardShape)
            .background(if (active) HrActiveBg else HrCardBg)
            .border(1.dp, if (active) HrBlue else HrStroke, HrCardShape)
            .then(if (onClick != null) Modifier.noRipple(onClick) else Modifier)
    ) {
        Column(Modifier.fillMaxWidth()) { content() }
    }
}

@Composable
private fun HrSection(title: String, value: String? = null, info: String? = null) {
    Row(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title.uppercase(), color = HrMuted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        if (info != null) {
            Spacer(Modifier.size(8.dp))
            HrInfoButton(title, info)
        }
        Box(Modifier.weight(1f).padding(start = 12.dp).height(1.dp).background(HrStroke))
        if (value != null) {
            Spacer(Modifier.size(12.dp))
            Text(value, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun HrChevron(tint: Color = HrMuted) {
    HrGlyph(listOf("M9 5l7 7-7 7"), tint, 18.dp)
}

/** Однострочная карточка: круглая иконка, название, значение или переключатель. */
@Composable
private fun HrRow(
    icon: List<String>,
    title: String,
    subtitle: String? = null,
    value: String? = null,
    active: Boolean = false,
    danger: Boolean = false,
    trailing: @Composable () -> Unit = { HrChevron() },
    onClick: () -> Unit
) {
    HrCard(active = active, onClick = onClick) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 58.dp).padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            HrIconBadge(icon, if (danger) HrRed else if (active) HrBlue else Color(0xFFC9C7D1))
            Spacer(Modifier.size(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, color = if (danger) HrRed else Color.White, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                if (subtitle != null) Text(subtitle, color = HrMuted, fontSize = 13.sp)
            }
            if (value != null) {
                Text(value, color = HrMuted, fontSize = 13.sp, maxLines = 1)
                Spacer(Modifier.size(8.dp))
            }
            trailing()
        }
    }
}

@Composable
private fun HrDialogCard(title: String, onDismiss: () -> Unit, content: @Composable () -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        val shape = RoundedCornerShape(16.dp)
        val maxHeight = (LocalConfiguration.current.screenHeightDp * 0.85f).dp
        Column(
            Modifier
                .widthIn(max = 360.dp)
                .fillMaxWidth()
                .heightIn(max = maxHeight)
                .clip(shape)
                .background(HrCardBg)
                .border(1.dp, HrStroke, shape)
                .verticalScroll(rememberScrollState())
                .padding(vertical = 16.dp)
        ) {
            Text(
                title,
                color = Color.White,
                fontSize = 19.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 10.dp)
            )
            content()
        }
    }
}

@Composable
private fun HrInfoButton(title: String, text: String) {
    var open by remember { mutableStateOf(false) }
    Box(
        Modifier.size(20.dp).clip(CircleShape).border(1.dp, HrMuted, CircleShape).noRipple { open = true },
        contentAlignment = Alignment.Center
    ) {
        Text("i", color = HrMuted, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    }
    if (open) {
        HrDialogCard(title, { open = false }) {
            Text(
                text,
                color = Color(0xFFC9C7D1),
                fontSize = 14.sp,
                lineHeight = 20.sp,
                modifier = Modifier.padding(horizontal = 20.dp)
            )
        }
    }
}

// ───────────────────────── Чипсы ─────────────────────────

internal class HrOpt(
    val label: String,
    val on: Boolean,
    val enabled: Boolean = true,
    val click: () -> Unit
)

@Composable
private fun HrChip(o: HrOpt, modifier: Modifier, outlined: Boolean = false) {
    val shape = RoundedCornerShape(21.dp)
    val fill = when {
        !o.on -> Color.Transparent
        outlined -> HrActiveBg
        else -> HrBlue
    }
    Box(
        modifier
            .height(42.dp)
            .alpha(if (o.enabled) 1f else 0.35f)
            .clip(shape)
            .background(fill)
            .border(1.dp, if (o.on) HrBlue else HrStroke, shape)
            .then(if (o.enabled) Modifier.noRipple(o.click) else Modifier),
        contentAlignment = Alignment.Center
    ) {
        Text(
            o.label,
            color = Color.White,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 16.dp)
        )
    }
}

/** Один ряд чипсов с весами; pad добивает ряд пустым местом. */
@Composable
internal fun HrChipRow(opts: List<HrOpt>, weights: List<Float>? = null, pad: Int = 0) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        opts.forEachIndexed { i, o -> HrChip(o, Modifier.weight(weights?.getOrNull(i) ?: 1f)) }
        repeat(pad) { Spacer(Modifier.weight(1f)) }
    }
}

/** Чипсы по ширине текста с переносом на следующую строку. */
@Composable
private fun HrFlowChips(opts: List<HrOpt>, outlined: Boolean = false) {
    Layout(
        content = { opts.forEach { HrChip(it, Modifier, outlined) } },
        modifier = Modifier.fillMaxWidth().padding(14.dp)
    ) { measurables, constraints ->
        val gap = 8.dp.roundToPx()
        val items = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
        var x = 0
        var y = 0
        var line = 0
        val positions = items.map { p ->
            if (x > 0 && x + p.width > constraints.maxWidth) {
                x = 0
                y += line + gap
                line = 0
            }
            val pos = x to y
            x += p.width + gap
            line = maxOf(line, p.height)
            pos
        }
        layout(constraints.maxWidth, y + line) {
            items.forEachIndexed { i, p -> p.placeRelative(positions[i].first, positions[i].second) }
        }
    }
}

@Composable
private fun HrTruth(selected: String, used: String, output: String) {
    Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp)) {
        listOf("Выбрано" to selected, "Используется" to used, "Аудиовыход" to output).forEach { (k, v) ->
            Row {
                Text("$k: ", color = HrMuted, fontSize = 13.sp, lineHeight = 19.sp)
                Text(v.ifBlank { "—" }, color = Color.White, fontSize = 13.sp, lineHeight = 19.sp)
            }
        }
    }
}

// ───────────────────────── Блоки профиля ─────────────────────────

@Composable
private fun HrDriverBlock(out: HrOut) {
    val ctx = LocalContext.current
    var driver by remember { mutableStateOf(PlaybackService.driverChoice) }
    val aaudio = NativeAAudioBridge.available
    val stt = rememberStatusSlice()
    val live = HiRes.route == out && stt.actual.valid
    // Точность читается в момент нажатия: блок «Точность» меняет её независимо, локальная копия могла устареть.
    fun select(d: OutputDriver) {
        driver = d
        PlaybackService.setEngine(ctx, d, PlaybackService.precisionChoice)
    }
    // При смене частоты поток на миг перестраивается и actual.valid мигает в false: последний валидный текст держим до 700 мс.
    // Выбран AAudio, а работает AudioTrack: откат показывается прямо в строке статуса.
    val activeText = if (live) {
        val name = if (driver == OutputDriver.AAUDIO && stt.driver == OutputDriver.AUDIOTRACK) {
            "AAudio → AudioTrack"
        } else driverName(stt.driver)
        "$name · ${hzLabel(stt.actual.sampleRate)} / ${encLabel(stt.actual.encoding)}"
    } else null
    var heldText by remember { mutableStateOf(activeText) }
    LaunchedEffect(activeText, out == HiRes.route) {
        if (activeText != null) {
            heldText = activeText
        } else {
            if (HiRes.route == out) delay(700)
            heldText = null
        }
    }
    // Выделен выбранный пользователем драйвер: кнопка AAudio не выглядит нерабочей при откате, откат виден в строке статуса.
    val shown = driver

    HrSection("Драйвер вывода")
    HrCard {
        val opts = mutableListOf(
            HrOpt("AAudio", shown == OutputDriver.AAUDIO, aaudio) { select(OutputDriver.AAUDIO) },
            HrOpt("AudioTrack", shown == OutputDriver.AUDIOTRACK) { select(OutputDriver.AUDIOTRACK) }
        )
        if (out == HrOut.USB) {
            opts.add(
                HrOpt("USB Direct", shown == OutputDriver.USB_DIRECT, aaudio && HiRes.route == HrOut.USB) {
                    select(OutputDriver.USB_DIRECT)
                }
            )
        }
        HrFlowChips(opts, outlined = true)
        Text(
            heldText ?: "${driverName(stt.driver)} · Ожидание",
            color = HrMuted,
            fontSize = 13.sp,
            maxLines = 1,
            minLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp)
        )
    }
}

@Composable
private fun HrRateBlock(out: HrOut) {
    val prof = HiRes.profile(out)
    val caps = HiRes.caps
    val stt = rememberStatusSlice()
    val active = HiRes.route == out
    val live = active && stt.actual.valid
    val speaker = out == HrOut.SPEAKER
    val rates = when {
        speaker -> HiRes.speakerRates
        active -> caps.rates.filter { it in 1..384000 }.distinct().sorted()
        else -> listOfNotNull(prof.rate.takeIf { it > 0 })
    }
    val note = when (out) {
        HrOut.SPEAKER -> if (active && stt.actual.hwSource == "AAudio API34" && stt.actual.hwRate > 0) {
            "Аппаратная частота динамика по данным AAudio API 34+: " + hzLabel(stt.actual.hwRate) + "."
        } else {
            "Динамик получает звук через системный микшер Android. Аппаратура работает на " +
                hzLabel(HiRes.speakerHwRate) + ", более высокую частоту микшер понизит."
        }
        HrOut.BT -> "Итоговую частоту выбирает Bluetooth-кодек."
        else -> null
    }
    val outRate = when {
        !active -> "—"
        stt.actual.hwRate <= 0 -> "Неизвестно"
        else -> hzLabel(stt.actual.hwRate) + when (stt.actual.hwSource) {
            "AAudio API34" -> " · AAudio API 34+"
            "property" -> ""
            "mixRate" -> " · USB mixer"
            else -> ""
        }
    }
    HrSection("Частота дискретизации", info = note)
    HrCard {
        val opts = listOf(
            HrOpt("Авто", prof.rate == 0 || prof.rate !in rates) { HiRes.update(out) { it.copy(rate = 0) } }
        ) + rates.map { r ->
            val ok = !speaker || !active || caps.rates.isEmpty() || r in caps.rates
            HrOpt(hzLabel(r), prof.rate == r, ok) { HiRes.update(out) { it.copy(rate = r) } }
        }
        HrFlowChips(opts)
        HrTruth(
            selected = if (prof.rate == 0) "Авто" else hzLabel(prof.rate),
            used = if (live) hzLabel(stt.actual.sampleRate) else "—",
            output = outRate
        )
    }
}

@Composable
private fun HrDepthBlock(out: HrOut) {
    val prof = HiRes.profile(out)
    val caps = HiRes.caps
    val stt = rememberStatusSlice()
    val active = HiRes.route == out
    val live = active && stt.actual.valid
    val outEnc = when {
        !active -> "—"
        out == HrOut.SPEAKER ->
            if (stt.actual.valid && stt.actual.encoding != C.ENCODING_INVALID) encLabel(stt.actual.encoding)
            else "—"
        stt.actual.valid && stt.actual.encoding != C.ENCODING_INVALID ->
            "${encLabel(stt.actual.encoding)} · ${stt.actual.source.ifBlank { driverName(stt.driver) }}"
        else -> stt.hardware.ifBlank { "—" }
    }
    HrSection("Формат сэмплов")
    HrCard {
        HrFlowChips(
            HrDepth.entries.map { d ->
                HrOpt(d.label, prof.depth == d, !active || caps.supports(d)) {
                    HiRes.update(out) { it.copy(depth = d) }
                }
            }
        )
        HrTruth(
            selected = prof.depth.label,
            used = if (live) encLabel(stt.actual.encoding) else "—",
            output = outEnc
        )
    }
}

@Composable
private fun HrPrecisionBlock() {
    val ctx = LocalContext.current
    var precision by remember { mutableStateOf(PlaybackService.precisionChoice) }
    HrSection("64-БИТНЫЙ АУДИО-КОНВЕЙЕР")
    HrCard {
        val shape = RoundedCornerShape(14.dp)
        Row(Modifier.padding(14.dp).fillMaxWidth().clip(shape).border(1.dp, HrStroke, shape)) {
            listOf(DspPrecision.FLOAT32, DspPrecision.FLOAT64).forEach { p ->
                val on = precision == p
                Box(
                    Modifier
                        .weight(1f)
                        .height(44.dp)
                        .clip(shape)
                        .background(if (on) HrActiveBg else Color.Transparent)
                        .border(1.dp, if (on) HrBlue else Color.Transparent, shape)
                        .noRipple {
                            precision = p
                            PlaybackService.setEngine(ctx, PlaybackService.driverChoice, p)
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (p == DspPrecision.FLOAT64) "Вкл" else "Выкл",
                        color = if (on) Color.White else HrMuted,
                        fontSize = 15.sp
                    )
                }
            }
        }
    }
}

/** Выбор алгоритма и частотного среза ресемплера, статус работы и выбор дизеринга. */
@Composable
private fun HrResamplerBlock() {
    val stt = rememberStatusSlice()
    var open by remember { mutableStateOf(false) }
    val rsMode = HiRes.resamplerMode
    val cutPct = (HiRes.resamplerCutoff * 100f).roundToInt()
    val cutOn = rsMode != ResamplerMode.OBOE
    HrSection("Ресемплер и дизеринг")
    HrCard {
        HrFlowChips(ResamplerMode.entries.map { m -> HrOpt(m.label, rsMode == m) { HiRes.applyResamplerMode(m) } })
        Text(
            if (stt.resamplerActive) "Работает → ${hzLabel(stt.targetRate)}" else "Ожидание / обход",
            color = if (stt.resamplerActive) HrBlue else HrMuted,
            fontSize = 13.sp,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp)
        )
        Box(Modifier.padding(horizontal = 14.dp).fillMaxWidth().height(1.dp).background(HrStroke))
        Row(
            Modifier.fillMaxWidth().alpha(if (cutOn) 1f else 0.45f).padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            HrIconBadge(IcEq)
            Spacer(Modifier.size(14.dp))
            Column(Modifier.weight(1f)) {
                Text("Частотный срез", color = Color.White, fontSize = 16.sp)
                if (!cutOn) Text("Авто в Oboe", color = HrMuted, fontSize = 13.sp)
            }
            HrStepButton("−", cutOn && cutPct > 80) { HiRes.applyResamplerCutoff((cutPct - 1) / 100f) }
            Box(Modifier.widthIn(min = 58.dp), contentAlignment = Alignment.Center) {
                Text("$cutPct%", color = Color.White, fontSize = 16.sp, maxLines = 1)
            }
            HrStepButton("+", cutOn && cutPct < 99) { HiRes.applyResamplerCutoff((cutPct + 1) / 100f) }
        }
        Box(Modifier.padding(horizontal = 14.dp).fillMaxWidth().height(1.dp).background(HrStroke))
        Row(
            Modifier.fillMaxWidth().noRipple { open = true }.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            HrIconBadge(IcWave)
            Spacer(Modifier.size(14.dp))
            Text("Дизеринг", color = Color.White, fontSize = 16.sp, modifier = Modifier.weight(1f))
            Text(HR_DITHER.getOrElse(HiRes.ditherMode) { "—" }, color = HrMuted, fontSize = 13.sp, maxLines = 1)
            Spacer(Modifier.size(8.dp))
            HrChevron()
        }
    }
    if (open) {
        HrDialogCard("Дизеринг", { open = false }) {
            HR_DITHER.forEachIndexed { i, label ->
                val on = HiRes.ditherMode == i
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(if (on) HrActiveBg else Color.Transparent)
                        .noRipple {
                            HiRes.applyDitherMode(i)
                            open = false
                        }
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(label, color = Color.White, fontSize = 16.sp, modifier = Modifier.weight(1f))
                    if (on) Box(Modifier.size(10.dp).clip(CircleShape).background(HrBlue))
                }
            }
        }
    }
}

@Composable
private fun HrStepButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .size(40.dp)
            .alpha(if (enabled) 1f else 0.35f)
            .clip(RoundedCornerShape(14.dp))
            .background(HrRaised)
            .then(if (enabled) Modifier.noRipple(onClick) else Modifier),
        contentAlignment = Alignment.Center
    ) { Text(label, color = Color.White, fontSize = 22.sp) }
}

@Composable
private fun HrBufferStepper() {
    val idx = HR_BUF_STEPS.indexOf(HiRes.bufferMs).let { if (it < 0) HR_BUF_STEPS.indexOf(100) else it }
    HrSection("Буфер вывода")
    HrCard {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            HrIconBadge(IcClock)
            Spacer(Modifier.size(14.dp))
            Text("Размер буфера", color = Color.White, fontSize = 15.sp, modifier = Modifier.weight(1f))
            HrStepButton("−", idx > 0) { HiRes.applyBufferMs(HR_BUF_STEPS[idx - 1]) }
            Text(
                "${HR_BUF_STEPS[idx]} мс",
                color = Color.White,
                fontSize = 15.sp,
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 10.dp)
            )
            HrStepButton("+", idx < HR_BUF_STEPS.lastIndex) { HiRes.applyBufferMs(HR_BUF_STEPS[idx + 1]) }
        }
    }
}

@Composable
private fun HrToggle(icon: List<String>, title: String, checked: Boolean, onClick: () -> Unit) {
    HrRow(icon, title, trailing = { EnSwitch(checked) }, onClick = onClick)
}

@Composable
private fun HrGainBlock(out: HrOut) {
    val prof = HiRes.profile(out)
    HrCard {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            HrIconBadge(IcGain)
            Spacer(Modifier.size(14.dp))
            Text("Усиление", color = Color.White, fontSize = 16.sp, modifier = Modifier.weight(1f))
            Text(gainFmt(prof.gainDb), color = HrMuted, fontSize = 13.sp)
        }
        Box(Modifier.padding(horizontal = 20.dp, vertical = 10.dp)) {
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
    }
}

@Composable
private fun HrOutputProfileSection(out: HrOut) {
    val prof = HiRes.profile(out)
    HrDriverBlock(out)
    Dim(prof.perfect) {
        Column {
            HrRateBlock(out)
            HrDepthBlock(out)
        }
    }
    HrPrecisionBlock()
    Dim(prof.perfect) {
        Column {
            HrResamplerBlock()
            HrBufferStepper()
        }
    }
    HrSection("Дополнительно")
    HrToggle(IcBits, "Bit-Perfect / Direct", prof.perfect) {
        HiRes.update(out) { it.copy(perfect = !it.perfect) }
    }
    Dim(prof.perfect) {
        Column {
            HrToggle(IcDvcOff, "Без DVC", !prof.dvc) { HiRes.update(out) { it.copy(dvc = !it.dvc) } }
            HrToggle(IcWave, "Без запаса Headroom", prof.noHeadroom) {
                HiRes.update(out) { it.copy(noHeadroom = !it.noHeadroom) }
            }
        }
    }
    HrToggle(IcNoEq, "Без экв. и тона", prof.noEq) { HiRes.update(out) { it.copy(noEq = !it.noEq) } }
    HrToggle(IcNoDuck, "Без приглушения", AudioFocusSettings.noDucking) {
        AudioFocusSettings.applyNoDucking(!AudioFocusSettings.noDucking)
    }
    Dim(prof.perfect) { Column { HrGainBlock(out) } }
    HrVolumeLevelsBlock()
}

/** Число делений системного ползунка громкости: Системные / 30 / 50 / 75 / 100. */
@Composable
private fun HrVolumeLevelsBlock() {
    val cur = HiRes.volumeLevels
    HrSection("Уровни громкости")
    HrCard {
        HrFlowChips(
            HiRes.VOLUME_LEVEL_OPTIONS.map { v ->
                HrOpt(if (v == 0) "Системные" else v.toString(), cur == v) { HiRes.applyVolumeLevels(v) }
            }
        )
    }
}

/** Каркас подэкрана: заголовок, назад, затемнение при выключенном мастер-режиме. */
@Composable
internal fun HrSubPage(title: String, content: @Composable () -> Unit) {
    val s = AudioFx.state
    SettingsPage(title, onBack = { SettingsNav.back() }) {
        Dim(!s.hr) {
            Column(Modifier.fillMaxWidth().background(Color.Black).padding(bottom = 16.dp)) { content() }
        }
    }
}

// ───────────────────────── Тракт Engine ─────────────────────────

private fun tierLabel(t: OnlineQualityTier): String = when (t) {
    OnlineQualityTier.HI_RES -> "Hi-Res"
    OnlineQualityTier.LOSSLESS -> "Lossless"
    OnlineQualityTier.LOSSY -> "Lossy"
    OnlineQualityTier.UNKNOWN -> "Unknown"
}

private class HrNode(
    val title: String,
    val state: SignalPathStage.State,
    val detail: String,
    val output: Boolean = false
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
    // Часть пропускается, если она уже входит в строку (например, частота внутри stt.file): нет «44,1 кГц · 44,1 кГц».
    fun join(vararg parts: String): String {
        val acc = ArrayList<String>(parts.size)
        for (p in parts) {
            if (p.isBlank() || p == "—") continue
            if (acc.any { it.contains(p, ignoreCase = true) }) continue
            acc.add(p)
        }
        return acc.joinToString(" · ")
    }
    fun named(name: String, s: SignalPathStage.Step) = if (dt(s).isBlank()) "" else "$name: ${dt(s)}"

    val live = on && stt.streamKnown
    val known = live && stt.fileRate > 0
    val encoding = if (known && stt.sourceEnc > 0) encDetail(stt.sourceEnc) else ""
    val rate = if (known) hzLabel(stt.fileRate) else ""
    val active = map.isNotEmpty() && live && stt.engineState != EngineState.ERROR
    val dsp = if (!active) st(SignalPathStage.Step.SOURCE) else {
        val processing = listOf(
            SignalPathStage.Step.EQ,
            SignalPathStage.Step.SPATIAL,
            SignalPathStage.Step.DVC,
            SignalPathStage.Step.RESAMPLER
        ).any { st(it) == SignalPathStage.State.ACTIVE }
        if (processing) SignalPathStage.State.ACTIVE else SignalPathStage.State.BYPASSED
    }
    val valid = on && stt.actual.valid
    val device = if (valid) SignalPathStage.State.ACTIVE else SignalPathStage.State.NOT_AVAILABLE

    return listOf(
        HrNode(
            "Источник",
            st(SignalPathStage.Step.SOURCE),
            if (live) join(
                stt.file,
                encoding,
                rate,
                if (stt.online) "Online " + tierLabel(stt.onlineTier) else ""
            ) else ""
        ),
        HrNode("Декодер", st(SignalPathStage.Step.DECODER), dt(SignalPathStage.Step.DECODER)),
        HrNode("Эквалайзер", st(SignalPathStage.Step.EQ), dt(SignalPathStage.Step.EQ)),
        HrNode(
            "DSP",
            dsp,
            if (live) join(precisionName(stt.precision), dt(SignalPathStage.Step.SPATIAL)) else ""
        ),
        HrNode(
            "Громкость",
            mergeState(st(SignalPathStage.Step.DVC), st(SignalPathStage.Step.GAIN)),
            if (live) join(named("DVC", SignalPathStage.Step.DVC), named("Gain", SignalPathStage.Step.GAIN)) else ""
        ),
        HrNode(
            "Ресемплер",
            st(SignalPathStage.Step.RESAMPLER),
            // Строку частот даёт движок. Запасной вариант только если она пуста и ресемплер реально работает.
            dt(SignalPathStage.Step.RESAMPLER).ifBlank {
                if (known && stt.resamplerActive) rate + " → " + hzLabel(stt.targetRate) else ""
            }
        ),
        HrNode(
            "Лимитер / Дизеринг",
            mergeState(st(SignalPathStage.Step.LIMITER), st(SignalPathStage.Step.DITHER)),
            if (live) join(
                named("Limiter", SignalPathStage.Step.LIMITER),
                named("Dither", SignalPathStage.Step.DITHER)
            ) else ""
        ),
        HrNode(
            "Аудиовыход",
            st(SignalPathStage.Step.OUTPUT),
            if (valid) join(
                driverName(stt.driver),
                hzLabel(stt.actual.sampleRate),
                encLabel(stt.actual.encoding)
            ) else dt(SignalPathStage.Step.OUTPUT),
            output = true
        ),
        HrNode(
            "Устройство",
            device,
            if (on) join(
                stt.actual.routedDevice.ifBlank { stt.route },
                stt.hardware,
                if (HiRes.route == HrOut.BT) "Кодек: " + btText() else "",
                if (stt.mixerBitPerfect) "Bit-Perfect подтверждён системой" else ""
            ) else ""
        )
    )
}

@Composable
private fun HrNodeRow(num: Int, n: HrNode, first: Boolean, last: Boolean) {
    val dot = when {
        n.state == SignalPathStage.State.FAILED -> HrRed
        n.state == SignalPathStage.State.UNSUPPORTED -> HrOrange
        n.output && n.state == SignalPathStage.State.ACTIVE -> HrBlue
        else -> HrMuted
    }
    val detail = n.detail.ifBlank {
        if (n.state == SignalPathStage.State.BYPASSED) "Выкл" else "—"
    }
    val problem = when (n.state) {
        SignalPathStage.State.FAILED -> "Сбой · "
        SignalPathStage.State.UNSUPPORTED -> "Не поддерживается · "
        else -> ""
    }
    Row(
        Modifier
            .fillMaxWidth()
            .drawBehind {
                val x = 34.dp.toPx()
                val y = 21.dp.toPx()
                val w = 1.dp.toPx()
                if (!first) drawLine(HrStroke, Offset(x, 0f), Offset(x, y), w)
                if (!last) drawLine(HrStroke, Offset(x, y), Offset(x, size.height), w)
            }
            .padding(horizontal = 20.dp, vertical = 7.dp)
    ) {
        Box(
            Modifier.size(28.dp).clip(CircleShape).background(HrRaised).border(1.dp, HrStroke, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            if (last) HrGlyph(IcSpeaker, HrMuted, 16.dp)
            else Box(Modifier.size(9.dp).clip(CircleShape).background(dot))
        }
        Spacer(Modifier.size(16.dp))
        Column(Modifier.weight(1f)) {
            Text("$num. ${n.title}", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Text(problem + detail, color = if (problem.isEmpty()) HrMuted else dot, fontSize = 13.sp, lineHeight = 17.sp)
        }
    }
}

@Composable
private fun HrTile(label: String, value: String, modifier: Modifier) {
    Column(
        modifier.clip(HrCardShape).border(1.dp, HrStroke, HrCardShape).padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        Text(label, color = HrMuted, fontSize = 13.sp)
        Text(value, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun HrTractDialog(on: Boolean, onDismiss: () -> Unit) {
    val stt = HiRes.status
    // Запас под статус-бар сверху и панель навигации снизу: «1. Источник» и нижние плитки не обрезаются.
    val maxHeight = (LocalConfiguration.current.screenHeightDp * 0.82f).dp
    val dspSteps = listOf(
        SignalPathStage.Step.EQ,
        SignalPathStage.Step.SPATIAL,
        SignalPathStage.Step.DVC,
        SignalPathStage.Step.RESAMPLER,
        SignalPathStage.Step.GAIN,
        SignalPathStage.Step.LIMITER,
        SignalPathStage.Step.DITHER
    )
    val dspActive = if (on) stt.signalPath.count { it.step in dspSteps && it.state == SignalPathStage.State.ACTIVE } else 0
    val dspText = when {
        !on || stt.signalPath.isEmpty() -> "—"
        HiRes.profile(HiRes.route).perfect -> "Обход"
        else -> "$dspActive из ${dspSteps.size}"
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().statusBarsPadding().noRipple(onDismiss), contentAlignment = Alignment.BottomCenter) {
            val shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = maxHeight)
                    .clip(shape)
                    .background(HrCardBg)
                    .border(1.dp, HrStroke, shape)
                    .noRipple { }
                    .navigationBarsPadding()
            ) {
                Row(Modifier.fillMaxWidth().padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
                    HrBadge(44.dp)
                    Spacer(Modifier.size(16.dp))
                    Text(
                        "Тракт Engine",
                        color = Color.White,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f)
                    )
                    Box(
                        Modifier.size(40.dp).clip(CircleShape).background(HrRaised).noRipple(onDismiss),
                        contentAlignment = Alignment.Center
                    ) { HrGlyph(listOf("M6 6l12 12M18 6L6 18"), Color.White, 18.dp) }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(HrStroke))
                Column(
                    Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 8.dp)
                ) {
                    val nodes = signalNodes(stt, on)
                    nodes.forEachIndexed { i, n -> HrNodeRow(i + 1, n, i == 0, i == nodes.lastIndex) }
                }
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        HrTile("Точность", precisionName(stt.precision), Modifier.weight(1f))
                        HrTile("DSP", dspText, Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

// ───────────────────────── Главный экран ─────────────────────────

@Composable
private fun HrActiveBars() {
    Canvas(Modifier.size(20.dp)) {
        listOf(0.55f, 0.9f, 0.7f, 1f).forEachIndexed { i, k ->
            val w = size.width / 7f
            drawRect(HrBlue, Offset(i * w * 2f, size.height * (1f - k)), Size(w, size.height * k))
        }
    }
}

@Composable
private fun HrReplayGainContent() {
    Column(Modifier.padding(horizontal = 16.dp)) {
        HrChipRow(HR_RG_MODES.mapIndexed { i, l -> HrOpt(l, HiRes.rgMode == i) { HiRes.applyRgMode(i) } })
        if (HiRes.rgMode > 0) {
            Spacer(Modifier.height(16.dp))
            Text("Предусиление: " + rgFmt(HiRes.rgPreampDb), color = Color.White, fontSize = 14.sp)
            Box(Modifier.padding(vertical = 14.dp)) {
                LineSlider(
                    frac = ((HiRes.rgPreampDb + 6f) / 12f).coerceIn(0f, 1f),
                    fillFrom = 0.5f,
                    onFrac = { f -> HiRes.applyRgPreamp((f * 24f).roundToInt() / 2f - 6f) },
                    onDoubleTap = { HiRes.applyRgPreamp(0f) }
                )
            }
            Row(
                Modifier.fillMaxWidth().noRipple { HiRes.applyRgClipPrevent(!HiRes.rgClipPrevent) },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Защита от клиппинга", color = Color.White, fontSize = 15.sp, modifier = Modifier.weight(1f))
                EnSwitch(HiRes.rgClipPrevent)
            }
        }
    }
}

/** Последний набор значений эквалайзера и баланса, с которым уже синхронизирован тракт движка. */
private var lastPathKey: List<Any>? = null

@Composable
fun HiResPage() {
    val s = AudioFx.state
    val stt = rememberStatusSlice()
    val cur = activeKind(HiRes.route)
    val ctx = LocalContext.current
    var confirmReset by remember { mutableStateOf(false) }
    var tract by remember { mutableStateOf(false) }
    var replayGain by remember { mutableStateOf(false) }

    // Эквалайзер и баланс живут вне Hi-Res движка: при их смене движок пересобирает тракт.
    // Движок дёргается только когда набор значений реально отличается от последнего применённого.
    val pathKey = listOf(s.hpLive, s.bal, s.mono, s.vol, s.tx, s.ty, s.tl, s.th)
    LaunchedEffect(pathKey) {
        if (pathKey != lastPathKey) {
            lastPathKey = pathKey
            HiRes.engine?.pathChanged()
        }
    }
    LaunchedEffect(confirmReset) {
        if (confirmReset) {
            delay(4000)
            confirmReset = false
        }
    }
    val actualText = if (s.hr && stt.actual.valid) {
        "${hzLabel(stt.actual.sampleRate)} / ${encLabel(stt.actual.encoding)}"
    } else null

    SettingsPage(
        "Hi-Res Engine",
        onBack = { SettingsNav.back() },
        trailing = {
            EnSwitch(s.hr) {
                SettingsNav.gate(FxGroup.HR) { AudioFx.update { it.copy(hr = !it.hr) } }
            }
        }
    ) {
        Column(Modifier.fillMaxWidth().background(Color.Black).padding(bottom = 16.dp)) {
            HrCard(Modifier.padding(top = 6.dp), onClick = { tract = true }) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    HrBadge(52.dp)
                    Spacer(Modifier.size(16.dp))
                    Column(Modifier.weight(1f)) {
                        Text("ТРАКТ ENGINE", color = HrMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            "${driverName(stt.driver)} · " +
                                (if (stt.actual.valid) "${hzLabel(stt.actual.sampleRate)} / ${encLabel(stt.actual.encoding)}" else "Ожидание") +
                                " · ${cur.short}",
                            color = Color.White,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium
                        )
                        if (s.hr && stt.engineState == EngineState.ERROR) {
                            Text("Ошибка движка", color = HrRed, fontSize = 13.sp)
                        }
                    }
                    HrChevron()
                }
            }

            Dim(!s.hr) {
                Column {
                    HrSection("Выходные устройства")
                    HrKind.entries.forEach { k ->
                        val on = cur == k
                        HrRow(
                            k.icon,
                            k.title,
                            subtitle = if (on) "Активно" + (actualText?.let { " · $it" } ?: "") else null,
                            value = when {
                                on || k == HrKind.OTHER -> null
                                k == HrKind.USB -> "Не подключено"
                                else -> "Не активно"
                            },
                            active = on,
                            trailing = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (on) {
                                        HrActiveBars()
                                        Spacer(Modifier.size(12.dp))
                                    }
                                    HrChevron()
                                }
                            }
                        ) { SettingsNav.push(k.route) }
                    }
                }
            }

            HrSection("Настройки и обработка")
            Dim(!s.hr) {
                Column {
                    HrRow(IcEq, "Параметрический EQ", value = if (HiRes.peqEnabled) "Активно" else null) {
                        SettingsNav.push("hr_peq")
                    }
                    HrRow(
                        IcGainRg,
                        "ReplayGain",
                        value = if (HiRes.rgMode == 0) "Откл." else HR_RG_MODES.getOrElse(HiRes.rgMode) { "—" }
                    ) { replayGain = true }
                    HrToggle(IcUsb, "Автоактивация USB ЦАП", HiRes.autoUsb) { HiRes.applyAutoUsb(!HiRes.autoUsb) }
                }
            }
            // Диагностика доступна и при выключенном движке.
            HrRow(IcInfo, "Диагностика и лог") { SettingsNav.push("hr_log") }
            Spacer(Modifier.height(6.dp))
            Dim(!s.hr) {
                Column {
                    HrRow(
                        IcReset,
                        if (confirmReset) "Нажмите ещё раз для сброса" else "Сбросить настройки",
                        danger = true,
                        trailing = { HrChevron(HrRed) }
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

            // Аудиофокус работает независимо от Hi-Res движка, поэтому блок вне Dim.
            HrSection("Аудиофокус")
            HrToggle(IcShield, "Не прерываться при потере фокуса", AudioFocusSettings.ignoreFocus) {
                AudioFocusSettings.applyIgnoreFocus(!AudioFocusSettings.ignoreFocus)
            }
            HrToggle(IcNoDuck, "Без приглушения", AudioFocusSettings.noDucking) {
                AudioFocusSettings.applyNoDucking(!AudioFocusSettings.noDucking)
            }
        }
    }

    if (tract) HrTractDialog(s.hr) { tract = false }
    if (replayGain) HrDialogCard("ReplayGain", { replayGain = false }) { HrReplayGainContent() }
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

@Composable
private fun HrInfo(label: String, value: String, divider: Boolean) {
    if (divider) Box(Modifier.fillMaxWidth().height(1.dp).background(HrStroke))
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 11.dp)) {
        Text(label, color = HrMuted, fontSize = 12.sp)
        Text(value.ifBlank { "—" }, color = Color.White, fontSize = 15.sp, lineHeight = 20.sp)
    }
}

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
    HrSection("Информация об устройстве")
    HrCard {
        if (devices.isEmpty()) HrInfo("Устройство", "Не подключено", false)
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
    HrRow(IcReset, "Обновить сведения", trailing = { }) {
        tick++
        HiRes.engine?.refresh(false)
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

    // Разрешение и подключение ЦАП отслеживаются опросом, пока открыта страница.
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

    HrSection("UAC-дескрипторы")
    val result = info
    HrCard {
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
        HrRow(IcUsb, if (allowed) "Прочитать дескрипторы" else "Разрешить доступ к ЦАП") {
            if (manager.hasPermission(d)) read(d) else requestUsbAccess(ctx, manager, d)
        }
    }
}

// ───────────────────────── USB ЦАП ─────────────────────────

@Composable
fun HiResUsbPage() {
    val active = HiRes.route == HrOut.USB
    val stt = rememberStatusSlice()
    val caps = HiRes.caps
    HrSubPage("USB ЦАП") {
        HrOutputProfileSection(HrOut.USB)
        HrDeviceInfo(HrOut.USB)
        HrUsbDescriptors()
        HrSection("Статус ЦАП")
        HrCard {
            HrInfo("ЦАП", if (active) stt.route else "Не подключён", false)
            if (active) {
                HrInfo(
                    "Частоты",
                    caps.rates.filter { it > 0 }.sorted().joinToString(" · ") { hzLabel(it) }.ifBlank { "Не сообщил" },
                    true
                )
                HrInfo(
                    "Разрядность",
                    caps.encodings.map { encLabel(it) }.distinct().joinToString(" · ").ifBlank { "Не сообщил" },
                    true
                )
            }
        }
    }
}

// ───────────────────────── Bluetooth ─────────────────────────

private class HrCodec(val key: String, val name: String, val max: String)

/** Справочный каталог всех кодеков в коде: нужен для совместимости с любыми смартфонами. На экран попадают только поддерживаемые. */
private val HrBtHiResCodecs = listOf(
    HrCodec("LDAC", "LDAC", "24 бит · 96 кГц"),
    HrCodec("SSC (Samsung)", "SSC (Samsung)", "24 бит · 96 кГц"),
    HrCodec("aptX Lossless", "aptX Lossless", "16 бит · 44,1 кГц"),
    HrCodec("aptX Adaptive", "aptX Adaptive", "24 бит · 96 кГц"),
    HrCodec("aptX HD", "aptX HD", "24 бит · 48 кГц"),
    HrCodec("aptX", "aptX", "16 бит · 48 кГц"),
    HrCodec("LHDC", "LHDC", "24 бит · 96 кГц")
)

private val HrBtSystemCodecs = listOf(
    HrCodec("Opus", "Opus", "16 бит · 48 кГц"),
    HrCodec("LC3", "LC3 (LE Audio)", "16–24 бит · 48 кГц"),
    HrCodec("AAC", "AAC", "16 бит · 44,1 кГц"),
    HrCodec("SBC", "SBC", "16 бит · 44,1 кГц")
)

private fun codecIsActive(c: HrCodec, cur: String?): Boolean =
    cur != null && c.key.equals(cur.trim(), ignoreCase = true)

private fun codecIsSupported(c: HrCodec, supported: Set<String>): Boolean =
    supported.any { it.trim().equals(c.key, ignoreCase = true) }

/** Активный LDAC показывается с реальным режимом: «LDAC · 990 kbps». Остальные кодеки: просто имя. */
private fun codecLabel(c: HrCodec, cur: String?): String =
    if (c.key == "LDAC" && codecIsActive(c, cur)) btText() else c.name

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
 * Android не даёт обычному приложению менять битрейт LDAC: здесь только честное чтение состояния системы.
 * Блок виден, только когда LDAC реально активен или поддерживается подключённой парой «смартфон + наушники».
 */
@Composable
private fun HrLdacBlock() {
    val ctx = LocalContext.current
    val ldacActive = HiRes.btCodec.equals("LDAC", ignoreCase = true)
    val ldacSupported = HiRes.btSupportedCodecs.any { it.trim().equals("LDAC", ignoreCase = true) }
    if (HiRes.route != HrOut.BT || !(ldacActive || ldacSupported)) return
    HrSection(
        "Качество LDAC",
        info = "Android не позволяет обычному приложению менять битрейт Bluetooth A2DP: это доступно только " +
            "системным приложениям. Реальный режим LDAC (990 / 660 / 330 kbps или Adaptive) переключается " +
            "в параметрах разработчика."
    )
    HrCard {
        HrInfo("Сейчас активно в системе", btText(), false)
    }
    HrRow(IcReset, "Обновить") { HiRes.refreshBtCodec() }
    HrRow(IcBt, "Открыть параметры разработчика") { openDeveloperSettings(ctx) }
}

@Composable
private fun HrCodecRow(c: HrCodec, active: Boolean, divider: Boolean, label: String = c.name) {
    if (divider) Box(Modifier.fillMaxWidth().height(1.dp).background(HrStroke))
    Row(
        Modifier
            .fillMaxWidth()
            .background(if (active) HrActiveBg else Color.Transparent)
            .alpha(if (active) 1f else 0.35f)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(if (active) HrGreen else Color.Transparent))
        Spacer(Modifier.size(12.dp))
        Text(label, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
        Text(c.max, color = if (active) Color.White else HrMuted, fontSize = 13.sp)
    }
}

@Composable
fun HiResBtPage() {
    val ctx = LocalContext.current
    val active = HiRes.route == HrOut.BT
    val stt = rememberStatusSlice()
    HrSubPage("Bluetooth") {
        HrOutputProfileSection(HrOut.BT)
        HrSection("Обработка")
        HrToggle(IcCross, "Crossfeed", HiRes.crossfeed) { HiRes.applyCrossfeed(!HiRes.crossfeed) }

        HrSection("Гарнитура")
        HrCard {
            HrInfo("Подключено", if (active) stt.route else "Не подключена", false)
            if (!HiRes.btPermissionMissing) {
                HrInfo("Кодек", if (active) (HiRes.btCodec ?: HR_NA) else "Не подключена", true)
                if (active && HiRes.btCodec.equals("LDAC", ignoreCase = true)) {
                    HrInfo("LDAC битрейт", HiRes.btLdacMode ?: HR_NA, true)
                }
                if (active) {
                    HrInfo("Частота", HiRes.btSampleRate?.let { hzLabel(it) } ?: HR_NA, true)
                    HrInfo("Битность", HiRes.btBitsPerSample?.let { "$it бит" } ?: HR_NA, true)
                }
            }
        }
        if (HiRes.btPermissionMissing) {
            HrRow(IcBt, "Разрешить «Устройства поблизости»", subtitle = "Нужно для чтения кодека") {
                openAppSettings(ctx)
            }
        }
        // Только поддерживаемые парой «смартфон + наушники» кодеки; активный выделен. Без списка: только активный.
        val curCodec = HiRes.btCodec
        val supportedCodecs = HiRes.btSupportedCodecs
        if (active && !HiRes.btPermissionMissing) {
            if (supportedCodecs.isNotEmpty()) {
                val hiResShown = HrBtHiResCodecs.filter { codecIsSupported(it, supportedCodecs) || codecIsActive(it, curCodec) }
                val systemShown = HrBtSystemCodecs.filter { codecIsSupported(it, supportedCodecs) || codecIsActive(it, curCodec) }
                if (hiResShown.isNotEmpty()) {
                    HrSection("Кодек Hi-Res")
                    HrCard {
                        hiResShown.forEachIndexed { i, c ->
                            HrCodecRow(c, codecIsActive(c, curCodec), i > 0, codecLabel(c, curCodec))
                        }
                    }
                }
                if (systemShown.isNotEmpty()) {
                    HrSection("Системные кодеки")
                    HrCard {
                        systemShown.forEachIndexed { i, c ->
                            HrCodecRow(c, codecIsActive(c, curCodec), i > 0, codecLabel(c, curCodec))
                        }
                    }
                }
            } else if (curCodec != null) {
                val c = (HrBtHiResCodecs + HrBtSystemCodecs).firstOrNull { it.key.equals(curCodec.trim(), ignoreCase = true) }
                    ?: HrCodec(curCodec, curCodec, "")
                HrSection("Активный кодек")
                HrCard {
                    HrCodecRow(c, true, false, codecLabel(c, curCodec))
                }
            }
        }
        HrLdacBlock()
        HrDeviceInfo(HrOut.BT)
    }
}

// ───────────────────────── Проводная гарнитура / AUX ─────────────────────────

@Composable
fun HiResAuxPage() {
    val hpOn = AudioFx.state.hpOn
    HrSubPage("Гарнитура / AUX") {
        HrOutputProfileSection(HrOut.AUX)
        HrSection("Обработка")
        HrRow(IcEq, "Эквалайзер наушников (64-бит)", value = if (hpOn) "Вкл" else "Выкл") {
            SettingsNav.push("hp")
        }
        HrToggle(IcCross, "Crossfeed", HiRes.crossfeed) { HiRes.applyCrossfeed(!HiRes.crossfeed) }
        HrDeviceInfo(HrOut.AUX)
    }
}

// ───────────────────────── Динамик ─────────────────────────

@Composable
fun HiResSpeakerPage() {
    HrSubPage("Динамик") {
        HrOutputProfileSection(HrOut.SPEAKER)
        HrDeviceInfo(HrOut.SPEAKER)
    }
}

// ───────────────────────── Другие устройства ─────────────────────────

@Composable
fun HiResOtherPage() {
    HrSubPage("Другие устройства") {
        HrOutputProfileSection(HrOut.OTHER)
    }
}

// ───────────────────────── Диагностика и лог ─────────────────────────

@Composable
private fun HrDiagnostics(on: Boolean) {
    val sections = if (on) HiRes.status.diagnostics else buildDiagnostics(DiagInput())
    sections.forEach { section ->
        HrSection(section.title)
        HrCard {
            section.rows.forEachIndexed { i, row ->
                if (i > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(HrStroke))
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(row.label, color = HrMuted, fontSize = 13.sp, modifier = Modifier.weight(0.45f))
                    val missing = row.value.isBlank() || row.value == HR_NA || row.value == DIAG_UNKNOWN
                    Text(
                        row.value.ifBlank { HR_NA },
                        color = if (missing) HrMuted else Color.White,
                        fontSize = 14.sp,
                        modifier = Modifier.weight(0.55f)
                    )
                }
            }
        }
    }
}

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
    sb.appendLine(diagnosticsText(if (AudioFx.state.hr) stt.diagnostics else buildDiagnostics(DiagInput())))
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
    val log = remember(ctx, AudioFx.state.hr, HiRes.route, HiRes.status) { hrLogText(ctx) }
    var copied by remember { mutableStateOf(false) }
    SettingsPage("Диагностика и лог", onBack = { SettingsNav.back() }) {
        Column(Modifier.fillMaxWidth().background(Color.Black).padding(bottom = 16.dp)) {
            HrDiagnostics(AudioFx.state.hr)
            HrSection("Лог аудиовыходов")
            HrCard {
                Text(
                    log,
                    color = Color.White,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(14.dp)
                )
            }
            HrRow(IcCopy, if (copied) "Скопировано" else "Копировать", trailing = { }) {
                val cm = ctx.getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("ENmusic Hi-Res log", log))
                copied = true
            }
        }
    }
}
