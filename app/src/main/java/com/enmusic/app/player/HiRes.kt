package com.enmusic.app.player

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import com.enmusic.app.data.OnlineApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.max
import kotlin.math.pow

/**
 * Универсальный каталог Bluetooth кодеков: работает на любых телефонах и наушниках.
 * Более длинные названия проверяются раньше коротких («aptxlossless» до «aptx»).
 * Какие из них реально доступны, решает не эта функция, а чтение системы (см. btSupportedCodecs).
 * Неизвестный кодек даёт null: «Unknown».
 */
internal fun mapBtCodec(raw: String, type: Int): String? {
    val n = raw.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")
    return when {
        "aptxlossless" in n -> "aptX Lossless"
        "aptxadaptive" in n -> "aptX Adaptive"
        "aptxhd" in n -> "aptX HD"
        "aptx" in n -> "aptX"
        "ldac" in n -> "LDAC"
        "lhdc" in n -> "LHDC"
        "ssc" in n || "scalable" in n || "seamless" in n -> "SSC (Samsung)"
        "opus" in n -> "Opus"
        "lc3" in n -> "LC3"
        "aac" in n -> "AAC"
        "sbc" in n -> "SBC"
        else -> when (type) {
            0 -> "SBC"
            1 -> "AAC"
            2 -> "aptX"
            3 -> "aptX HD"
            4 -> "LDAC"
            5 -> "LC3"
            else -> null
        }
    }
}

/**
 * Частота для ресемплера: только если выход сам подтвердил её (supported), ресемплер есть и это не bit-perfect.
 * 0: ресемплер не нужен или частота не подтверждена.
 */
internal fun planResampleTarget(prof: HrProfile, fileRate: Int, supported: List<Int>, hasResampler: Boolean): Int {
    if (!hasResampler || prof.perfect || prof.rate <= 0 || fileRate <= 0) return 0
    if (prof.rate == fileRate) return 0
    if (supported.isEmpty() || prof.rate !in supported) return 0
    return prof.rate
}

/** Частоты динамика: сообщённые системой, не выше частоты микшера. Пустой ответ: стандартные 48 кГц. */
internal fun speakerRatesOf(reported: List<Int>, mixer: Int, minRate: Int = 44100): List<Int> {
    val r = reported.filter { it in minRate..mixer }.distinct().sorted()
    return if (r.isEmpty()) listOf(48000) else r
}

/** Наибольшая частота, которую приложение рассматривает (USB ЦАП). */
internal const val HR_MAX_RATE = 768000

/** Частоты, которые динамику даёт программный ресемплер приложения (без подтверждения аппаратурой). */
internal val SPEAKER_SOFT_RATES = listOf(44100, 96000, 192000)

/**
 * Частоты динамика для выбора: сообщённые системой не выше микшера, более высокие (например 384 кГц), если directConfirmed
 * подтверждает прямой путь, и softRates (44,1, 96 и 192 кГц) через ресемплер приложения, когда он доступен.
 * softRates не блокируются getDirectPlaybackSupport(): системный микшер сам понизит поток до своей частоты,
 * а аппаратная частота остаётся честной (speakerHwRate). Отклонённую драйвером частоту опускает safeRate().
 */
internal fun speakerSelectableRates(
    reported: List<Int>,
    mixer: Int,
    softRates: List<Int> = emptyList(),
    directConfirmed: (Int) -> Boolean = { false }
): List<Int> {
    val direct = reported.filter { it > mixer && it <= HR_MAX_RATE && directConfirmed(it) }
    return (speakerRatesOf(reported, mixer) + direct + softRates).distinct().sorted()
}

/** Неподтверждённая частота опускается до ближайшей подтверждённой снизу. 0: частота файла. */
internal fun speakerFallbackRate(requested: Int, confirmed: List<Int>): Int = when {
    requested <= 0 -> 0
    requested in confirmed -> requested
    else -> confirmed.filter { it < requested }.maxOrNull() ?: 0
}

/**
 * Драйвер по реально открытому потоку, а не по настройке. nativeOpen: есть живой поток AAudio.
 * USB_DIRECT только если он выбран и система отдала эксклюзивный поток именно на этот USB выход.
 */
internal fun reportedDriver(
    selectedUsbDirect: Boolean, nativeOpen: Boolean, exclusive: Boolean, onSelectedUsb: Boolean
): OutputDriver = when {
    !nativeOpen -> OutputDriver.AUDIOTRACK
    selectedUsbDirect && exclusive && onSelectedUsb -> OutputDriver.USB_DIRECT
    else -> OutputDriver.AAUDIO
}

/** Bit-Perfect возможен, только если открытый поток совпадает с режимом микшера и не уже данных декодера. */
internal fun bitPerfectHolds(
    mixerEnc: Int, mixerRate: Int, actualEnc: Int, actualRate: Int, sourceEnc: Int
): Boolean {
    fun bits(e: Int) = when (e) {
        C.ENCODING_PCM_16BIT -> 16
        C.ENCODING_PCM_24BIT -> 24
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 32
        else -> 0
    }
    return bits(actualEnc) > 0 && actualEnc == mixerEnc && actualRate == mixerRate &&
        bits(sourceEnc) in 1..bits(actualEnc)
}

/** Частоты USB: ответ системы (включая mixer attributes) плюс дескрипторы самого ЦАП, до 768 кГц. */
internal fun usbRatesOf(system: Collection<Int>, dac: Collection<Int>): List<Int> =
    (system + dac).filter { it in 44100..HR_MAX_RATE }.distinct().sorted()

/** Куда сейчас идёт звук. У каждого выхода свои настройки Hi-Res. */
enum class HrOut(val key: String, val title: String) {
    USB("usb", "USB"),
    BT("bt", "Bluetooth"),
    AUX("aux", "Проводная гарнитура / AUX"),
    SPEAKER("spk", "Динамик"),
    OTHER("other", "Другие устройства")
}

/**
 * Разрядность потока, который приложение отдаёт в систему.
 * AUTO: 16 бит остаётся 16 бит, 24/32 бит и float уходят как Float 32 без потерь.
 * PCM24 / PCM32: данные квантуются до 24 / 32 бит (с дизерингом при понижении разрядности).
 */
enum class HrDepth(val key: String, val label: String) {
    AUTO("auto", "Как в файле"),
    PCM16("p16", "16 бит"),
    PCM24("p24", "24 бит"),
    PCM32("p32", "32 бит"),
    FLOAT("f32", "Float 32")
}

/** Верхний предел безопасного усиления, дБ. */
const val HR_MAX_GAIN_DB = 6f

data class HrProfile(
    val depth: HrDepth = HrDepth.AUTO,
    /** 0 = частота файла. Другое значение работает, только если выход сам подтвердил эту частоту. */
    val rate: Int = 0,
    val perfect: Boolean = false,
    /** Усиление 0..+6 дБ с True Peak лимитером (-0.5 dBFS). При perfect = true не применяется. */
    val gainDb: Float = 0f,
    /** DVC: приложение само ведёт громкость (64-бит конвейер). При perfect = true не применяется. */
    val dvc: Boolean = false,
    /** «Без экв./тона»: эквалайзер, тон и PEQ обходятся для этого выхода. */
    val noEq: Boolean = false,
    /** «Без запаса Headroom»: не снижать уровень перед лимитером ради запаса от клиппинга (эквалайзер). */
    val noHeadroom: Boolean = false
) {
    /** Усиление, которое реально применяется. */
    val gainActiveDb: Float
        get() = if (perfect) 0f else gainDb.coerceIn(0f, HR_MAX_GAIN_DB)

    /** DVC реально включён: переключатель есть и Bit-Perfect выключен. */
    val dvcActive: Boolean
        get() = dvc && !perfect
}

/**
 * Что реально умеет выход (ответ системы, не догадка).
 * rates: частоты, подтверждённые AudioDeviceInfo / микшером. encodings: кодировки C.ENCODING_PCM_*.
 * Пустой список значит, что устройство ничего не сообщило.
 */
data class HrCaps(
    val rates: List<Int> = emptyList(),
    val perfect: Boolean = false,
    val encodings: List<Int> = emptyList()
) {
    val maxRate: Int get() = rates.maxOrNull() ?: 0

    /** Аппаратный формат: выход сам заявил его в AudioDeviceInfo.getEncodings() / AudioProfile. */
    fun hardwareSupports(d: HrDepth): Boolean = when (d) {
        HrDepth.AUTO -> true
        HrDepth.PCM16 -> C.ENCODING_PCM_16BIT in encodings
        HrDepth.PCM24 -> C.ENCODING_PCM_24BIT in encodings
        HrDepth.PCM32 -> C.ENCODING_PCM_32BIT in encodings
        HrDepth.FLOAT -> C.ENCODING_PCM_FLOAT in encodings
    }

    /** Программная обработка: 24 / 32 бит поток формирует само приложение (HiResAudioSink / Direct32AudioSink), железо не нужно. */
    fun softwareSupports(d: HrDepth): Boolean = d == HrDepth.PCM24 || d == HrDepth.PCM32

    /** Умеет ли выход эту разрядность сам. Если устройство ничего не сообщило, доступны только «Как в файле» и 16 бит. */
    fun supports(d: HrDepth): Boolean {
        // 24 и 32 бит не зависят от ответа устройства (см. ниже).
        if (d == HrDepth.PCM24 || d == HrDepth.PCM32) return true
        // Устройство ничего не сообщило: доказаны только 16 бит, Float не обещаем.
        if (encodings.isEmpty()) return d == HrDepth.AUTO || d == HrDepth.PCM16
        return when (d) {
            HrDepth.AUTO -> true
            HrDepth.PCM16 -> C.ENCODING_PCM_16BIT in encodings
            // 24 бит: HiResAudioSink сам квантует данные до 24 бит (с дитерингом), поэтому пункт доступен на любом выходе.
            HrDepth.PCM24 -> true
            // 32 бит: Direct32AudioSink открывает AudioTrack в ENCODING_PCM_32BIT; если выход не принял, звук идёт через запасной sink.
            HrDepth.PCM32 -> true
            HrDepth.FLOAT -> C.ENCODING_PCM_FLOAT in encodings
        }
    }
}

/**
 * Что реально открыто у AudioTrack: значения измерены (getSampleRate, getAudioFormat, getBufferSizeInFrames,
 * getRoutedDevice, getUnderrunCount для прямого трека; конфигурация AudioTrack от ExoPlayer для обычного пути).
 * Это не то, что запросило приложение, и не то, на чём работает железо: частоту трека системный микшер может пересчитать.
 * sampleRate = 0: ничего не измерено.
 */
data class HrActual(
    val sampleRate: Int = 0,
    val encoding: Int = C.ENCODING_INVALID,
    val bufferFrames: Int = 0,
    val routedDevice: String = "",
    /** true: устройство прочитано у самого трека (getRoutedDevice), false: взято из маршрута AudioManager. */
    val routedMeasured: Boolean = false,
    val underruns: Int = 0,
    val source: String = "",
    /** true: значения прочитаны у живого AudioTrack (прямой трек), false: конфигурация, о которой сообщил ExoPlayer. */
    val fromTrack: Boolean = false,
    /** Частота на стороне аппаратуры или микшера, 0: неизвестна. */
    val hwRate: Int = 0,
    /** Откуда взят hwRate: "AAudio API34", "property", "mixRate" или пусто. */
    val hwSource: String = ""
) {
    val valid: Boolean get() = sampleRate > 0
}

/** Насколько можно доверять показанному значению. Measured ставится только для значений, прочитанных у живого AudioTrack. */
enum class HrConf(val label: String) {
    /** Считано во время работы у AudioTrack (буфер, underruns, фактическое устройство). */
    MEASURED("Measured"),

    /** Подтверждено системным API или событием ExoPlayer / Media3. */
    API("API Confirmed"),

    /** Выбрано или применено самим приложением, система это не подтверждает. */
    APP("App Selected"),

    /** Вывод из других данных, прямого ответа системы нет. */
    ESTIMATED("Estimated"),

    /** Система ничего не сообщила. */
    UNKNOWN("Unknown")
}

data class HrFact(val label: String, val value: String, val conf: HrConf)

/** Один из 7 слоёв тракта сигнала. ok: слой отработал и данные для него есть. */
data class HrLayer(val title: String, val ok: Boolean, val facts: List<HrFact>)

/** Состояние движка: играет, остановлен или плеер сообщил об ошибке. */
enum class EngineState { RUNNING, STOPPED, ERROR }

/** Драйвер вывода. Сейчас тракт Hi-Res всегда идёт через AUDIOTRACK: остальные пока не подключены. */
enum class OutputDriver { AAUDIO, AUDIOTRACK, OPENSL_ES, USB_DIRECT }

/** Точность обработки: FLOAT64, когда приложение считает сэмплы в Double. */
enum class DspPrecision { FLOAT32, FLOAT64 }

/** Одна из 10 ступеней тракта сигнала, в порядке прохождения звука. */
data class SignalPathStage(val step: Step, val state: State, val detail: String = "") {
    enum class Step(val title: String) {
        SOURCE("Файл"),
        DECODER("Декодер"),
        EQ("Эквалайзер"),
        SPATIAL("Crossfeed / стерео"),
        DVC("Direct Volume Control"),
        RESAMPLER("Ресемплер"),
        GAIN("Усиление и ReplayGain"),
        LIMITER("Лимитер"),
        DITHER("Дитеринг"),
        OUTPUT("Выход")
    }

    enum class State { ACTIVE, BYPASSED, FAILED, UNSUPPORTED, NOT_AVAILABLE }
}

data class HrStatus(
    /** Четыре раздела Audio Diagnostics. */
    val diagnostics: List<DiagSection> = buildDiagnostics(DiagInput()),
    val route: String = "",
    /**
     * Что реально на выходе. Для динамика это частота системного микшера, а не запрошенная частота файла.
     * Запрошенный приложением формат лежит в requested.
     */
    val stream: String = "",
    /** Формат, который приложение запросило у системы (то, что отдаётся в AudioTrack). */
    val requested: String = "",
    /** Реальная аппаратная частота вывода одной строкой: «Аппаратура: 48 кГц». Пусто, если частота не известна. */
    val hardware: String = "",
    /** 1) PCM, подготовленный приложением, Гц. 0: формат ещё не известен. */
    val pcmRate: Int = 0,
    /** 2) Частота, с которой реально открыт поток AAudio/AudioTrack, Гц. 0: открытый поток не измерен. */
    val openedRate: Int = 0,
    /** 3) Реальная аппаратная частота вывода, Гц. 0: не известна. Для динамика это 48 кГц микшера, а не частота потока. */
    val hwRate: Int = 0,
    /** Измеренные значения открытого AudioTrack. */
    val actual: HrActual = HrActual(),
    /** USB: система включила режим MIXER_BEHAVIOR_BIT_PERFECT. */
    val mixerBitPerfect: Boolean = false,
    val mode: String = "",
    /** Реальный формат исходного файла, например «FLAC · 24 бит · 96 кГц». */
    val file: String = "",
    /** Число underrun прямого AudioTrack (дропауты). */
    val underruns: Int = 0,
    /** Фактический размер буфера прямого AudioTrack, мс. 0: прямой трек не открыт. */
    val actualBufferMs: Int = 0,
    /** Формат потока уже известен (после первой настройки sink). До этого воспроизведения нет. */
    val streamKnown: Boolean = false,
    /** Частота на выходе декодера (до ресемплера), Гц. 0: не известна. */
    val fileRate: Int = 0,
    /** Кодировка на выходе декодера. C.ENCODING_INVALID: декодер её не сообщил. */
    val sourceEnc: Int = C.ENCODING_INVALID,
    /** Кодировка, с которой поток входит в обработку приложения (Float 32, когда цепочка активна). */
    val chainEnc: Int = C.ENCODING_INVALID,
    val resamplerActive: Boolean = false,
    /** Частота на входе ресемплера, Гц. */
    val sourceRate: Int = 0,
    /** Частота на выходе ресемплера, Гц. 0: ресемплер не работает. */
    val targetRate: Int = 0,
    /** PEQ включён и цепочка приложения его пропускает (не Bit-Perfect, не обход после сбоя). */
    val peqActive: Boolean = false,
    val crossfeedActive: Boolean = false,
    val ditherActive: Boolean = false,
    /** Готовый тракт из 7 слоёв: интерфейс только рисует его. */
    val layers: List<HrLayer> = emptyList(),
    val engineState: EngineState = EngineState.STOPPED,
    val driver: OutputDriver = OutputDriver.AUDIOTRACK,
    val precision: DspPrecision = DspPrecision.FLOAT32,
    /** 10 ступеней тракта. Пусто, пока движок ничего не опубликовал. */
    val signalPath: List<SignalPathStage> = emptyList(),
    /** Число каналов на выходе. 0: не известно. */
    val channels: Int = 0,
    /** MIME или кодек источника, например audio/flac. */
    val codec: String = "",
    /** Имя декодера, сообщённое ExoPlayer. */
    val decoderName: String = "",
    /** true: играет онлайн-поток. */
    val online: Boolean = false,
    val onlineTier: OnlineQualityTier = OnlineQualityTier.UNKNOWN
)

fun hzLabel(hz: Int): String {
    if (hz <= 0) return "—"
    if (hz % 1000 == 0) return "${hz / 1000} кГц"
    return String.format(Locale.forLanguageTag("ru"), "%.1f", hz / 1000.0) + " кГц"
}

fun encLabel(enc: Int): String = when (enc) {
    C.ENCODING_PCM_16BIT -> "16 бит"
    C.ENCODING_PCM_24BIT -> "24 бит"
    C.ENCODING_PCM_32BIT -> "32 бит"
    C.ENCODING_PCM_FLOAT -> "Float 32"
    else -> "—"
}

/** Подробная подпись кодировки: отличает целочисленный PCM 32 бит от Float 32. */
fun encDetail(enc: Int): String = when (enc) {
    C.ENCODING_PCM_16BIT -> "PCM 16 бит (integer)"
    C.ENCODING_PCM_24BIT -> "PCM 24 бит (integer)"
    C.ENCODING_PCM_32BIT -> "PCM 32 бит (integer)"
    C.ENCODING_PCM_FLOAT -> "Float 32"
    else -> "—"
}

object HiRes {
    var profiles by mutableStateOf(HrOut.entries.associateWith { HrProfile() })
        private set
    var route by mutableStateOf(HrOut.SPEAKER)
        internal set
    var caps by mutableStateOf(HrCaps())
        internal set
    var status by mutableStateOf(HrStatus())
        internal set

    /** Дитеринг при понижении разрядности: 0 Выкл, 1 RPDF, 2 TPDF, 3 Shibata, 4 A-Weighted. Для всех выходов. */
    var ditherMode by mutableStateOf(2)
        private set

    /** Алгоритм ресемплера: Oboe (Best), SW (Sinc 56) или SoX-Ultra (Sinc 112). */
    var resamplerMode by mutableStateOf(ResamplerMode.OBOE)
        private set

    /** Частотный срез Kotlin-фильтров (SW / SoX-Ultra) относительно Найквиста входа, 0,80..0,99. */
    var resamplerCutoff by mutableStateOf(0.96f)
        private set

    /** ReplayGain: 0 Выкл, 1 Трек, 2 Альбом. В Bit-Perfect не действует. */
    var rgMode by mutableStateOf(0)
        private set

    /** Предусиление ReplayGain, дБ (-6..+6). */
    var rgPreampDb by mutableStateOf(0f)
        private set

    /** Не давать усилению ReplayGain загонять пики файла выше 0 dBFS. */
    var rgClipPrevent by mutableStateOf(true)
        private set

    /** Автоматически включать Hi-Res при подключении USB ЦАП. */
    var autoUsb by mutableStateOf(false)
        private set

    /** Параметрический эквалайзер (Hi-Res цепочка). В Bit-Perfect не действует. */
    var peqEnabled by mutableStateOf(false)
        private set

    /** Общее предусиление PEQ, дБ (-24..+12). Действует вместе с активными полосами. */
    var peqPreampDb by mutableStateOf(0f)
        private set

    var peqBands by mutableStateOf(defaultPeqBands())
        private set

    /** Буфер вывода прямого 32-битного трека, 20..500 мс. */
    var bufferMs by mutableStateOf(100)
        private set

    /** Частоты встроенного динамика, подтверждённые системой или прямым путём. Пусто не бывает: минимум 48 кГц. */
    var speakerRates by mutableStateOf(listOf(48000))
        internal set

    /** Частота, на которой реально работает системный микшер для динамика. */
    var speakerHwRate by mutableStateOf(48000)
        internal set

    /** Частоты динамика, которые даёт только программный ресемплер (выше микшера, системой не сообщены). */
    var speakerSoftRates by mutableStateOf(emptyList<Int>())
        internal set

    /**
     * Активный Bluetooth кодек из каталога mapBtCodec: "LDAC", "SSC (Samsung)", "aptX Lossless", "aptX Adaptive",
     * "aptX HD", "aptX", "LHDC", "Opus", "LC3", "AAC", "SBC". null: не удалось узнать (или кодек вне каталога).
     */
    var btCodec by mutableStateOf<String?>(null)
        internal set

    /** Реальный режим LDAC, прочитанный из системы: "990 kbps", "660 kbps", "330 kbps", "Adaptive". null: не LDAC или не прочитан. */
    var btLdacMode by mutableStateOf<String?>(null)
        internal set

    /** Частота дискретизации активного A2DP кодека, Гц, из BluetoothCodecConfig.getSampleRate(). null: не прочитана. */
    var btSampleRate by mutableStateOf<Int?>(null)
        internal set

    /** Разрядность активного A2DP кодека, бит, из BluetoothCodecConfig.getBitsPerSample(). null: не прочитана. */
    var btBitsPerSample by mutableStateOf<Int?>(null)
        internal set

    /**
     * Кодеки, которые реально поддерживает пара «смартфон + подключённые наушники» (getCodecsSelectableCapabilities).
     * Пусто: нет подключения, нет разрешения, система не сообщила список. Экран показывает только их.
     */
    var btSupportedCodecs by mutableStateOf<Set<String>>(emptySet())
        internal set

    /** Кодеки, которые умеет сам смартфон (getCodecsLocalCapabilities), без оглядки на наушники. */
    var btLocalCodecs by mutableStateOf<Set<String>>(emptySet())
        internal set

    /** Нет разрешения BLUETOOTH_CONNECT (Android 12+): состояние кодека неизвестно. */
    var btPermissionMissing by mutableStateOf(false)
        internal set

    /** Выбранное пользователем качество LDAC: "990", "660", "330", "adaptive". Только предпочтение приложения, система его не получает. */
    var ldacPref by mutableStateOf("adaptive")
        private set

    fun applyLdacPref(key: String) {
        if (key !in LDAC_PREF_KEYS || key == ldacPref) return
        ldacPref = key
        prefs?.edit()?.putString("hr_ldac_pref", key)?.apply()
    }

    /** Перечитать Bluetooth кодек (например, после выдачи разрешения). */
    fun refreshBtCodec() {
        engine?.refreshBtCodec()
    }

    val LDAC_PREF_KEYS = listOf("990", "660", "330", "adaptive")

    /** Подпись текущего состояния Bluetooth кодека для UI. */
    fun btCodecLabel(): String = when {
        btPermissionMissing -> "Unknown (Permission required)"
        btCodec == null -> "Unknown"
        btCodec == "LDAC" -> "LDAC · " + (btLdacMode ?: "Unknown")
        else -> btCodec ?: "Unknown"
    }

    /** Crossfeed для наушников (AUX и Bluetooth). */
    var crossfeed by mutableStateOf(false)
        private set

    internal var engine: HiResEngine? = null
    internal var rebuild: ((Boolean) -> Unit)? = null

    /** Шаг DVC 0..30, общий для всех выходов. */
    var dvcStep by mutableStateOf(DvcProcessor.DEFAULT_STEP)
        private set
    var dvcMuted by mutableStateOf(false)
        private set
    internal var onDvc: (() -> Unit)? = null

    /** Уровни громкости системного ползунка: 0 = системные значения, иначе 30 / 50 / 75 / 100 делений. */
    var volumeLevels by mutableStateOf(100)
        private set

    val VOLUME_LEVEL_OPTIONS = listOf(0, 30, 50, 75, 100)

    /** Вызывается после смены volumeLevels: PlaybackService пересобирает DeviceInfo и переподключает ForwardingPlayer. */
    internal var onVolumeLevelsChanged: (() -> Unit)? = null

    /** Число делений ползунка MediaSession. Внутренний dvcStep (0..DvcProcessor.MAX_STEP) не меняется. */
    fun effectiveMaxSteps(ctx: Context): Int {
        if (volumeLevels != 0) return volumeLevels
        return try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        } catch (t: Throwable) {
            15
        }
    }

    /** Внутренний шаг 0..100 в деление ползунка 0..maxUi. 0 остаётся 0, максимум остаётся максимумом. */
    fun dvcToUiStep(step100: Int, maxUi: Int): Int {
        val m = maxUi.coerceAtLeast(1)
        val s = step100.coerceIn(0, DvcProcessor.MAX_STEP)
        return when (s) {
            0 -> 0
            DvcProcessor.MAX_STEP -> m
            else -> Math.round(s * m / DvcProcessor.MAX_STEP.toDouble()).toInt().coerceIn(0, m)
        }
    }

    /** Деление ползунка 0..maxUi во внутренний шаг 0..100. */
    fun uiToDvcStep(uiStep: Int, maxUi: Int): Int {
        val m = maxUi.coerceAtLeast(1)
        val u = uiStep.coerceIn(0, m)
        return when (u) {
            0 -> 0
            m -> DvcProcessor.MAX_STEP
            else -> Math.round(u * DvcProcessor.MAX_STEP.toDouble() / m).toInt().coerceIn(0, DvcProcessor.MAX_STEP)
        }
    }

    fun applyVolumeLevels(v: Int) {
        if (v !in VOLUME_LEVEL_OPTIONS || v == volumeLevels) return
        volumeLevels = v
        prefs?.edit()?.putInt("hr_volume_levels", v)?.apply()
        onVolumeLevelsChanged?.invoke()
    }

    /** DVC реально ведёт громкость для текущего выхода. */
    val dvcActive: Boolean
        get() = profile(route).dvcActive

    /** true: цепочка в сбое, DvcProcessor не работает, хотя в профиле DVC включён. Ставит PlaybackService. */
    @Volatile
    var dvcFault: Boolean = false

    fun applyDvcStep(step: Int) {
        val s = step.coerceIn(0, DvcProcessor.MAX_STEP)
        if (s == dvcStep && !dvcMuted) return
        dvcStep = s
        dvcMuted = false
        prefs?.edit()?.putInt("hr_dvc_step", s)?.apply()
        onDvc?.invoke()
    }

    /** Положение пришло от 🎵: onDvc не вызывается, обратной записи в STREAM_MUSIC нет. */
    internal fun syncDvcFromSystem(step: Int, muted: Boolean) {
        dvcStep = step.coerceIn(0, DvcProcessor.MAX_STEP)
        dvcMuted = muted
        prefs?.edit()?.putInt("hr_dvc_step", dvcStep)?.apply()
    }

    fun applyDvcMuted(m: Boolean) {
        if (m == dvcMuted) return
        dvcMuted = m
        onDvc?.invoke()
    }

    fun applyDitherMode(mode: Int) {
        val m = mode.coerceIn(0, 4)
        if (m == ditherMode) return
        ditherMode = m
        prefs?.edit()?.putInt("hr_dither", m)?.apply()
        engine?.ditherChanged()
    }

    fun applyRgMode(mode: Int) {
        val m = mode.coerceIn(0, 2)
        if (m == rgMode) return
        rgMode = m
        prefs?.edit()?.putInt("hr_rg_mode", m)?.apply()
        engine?.rgChanged()
    }

    fun applyRgPreamp(db: Float) {
        val v = (if (db.isNaN()) 0f else db).coerceIn(-6f, 6f)
        if (v == rgPreampDb) return
        rgPreampDb = v
        prefs?.edit()?.putFloat("hr_rg_preamp", v)?.apply()
        engine?.rgChanged()
    }

    fun applyRgClipPrevent(on: Boolean) {
        if (on == rgClipPrevent) return
        rgClipPrevent = on
        prefs?.edit()?.putBoolean("hr_rg_clip", on)?.apply()
        engine?.rgChanged()
    }

    fun applyAutoUsb(on: Boolean) {
        if (on == autoUsb) return
        autoUsb = on
        prefs?.edit()?.putBoolean("hr_auto_usb", on)?.apply()
        watchUsb(on)
    }

    private var appCtx: Context? = null
    private var usbWatch = false

    /** Id USB выходов, уже известных наблюдателю: срабатываем только на новое подключение. */
    private val usbIds = HashSet<Int>()

    private fun isUsbType(t: Int): Boolean = t == AudioDeviceInfo.TYPE_USB_DEVICE ||
        t == AudioDeviceInfo.TYPE_USB_HEADSET ||
        t == AudioDeviceInfo.TYPE_USB_ACCESSORY

    /**
     * Наблюдатель живёт в самом HiRes, а не в движке: при выключенном Hi-Res движка нет, и некому было бы услышать ЦАП.
     * Стартовые события для уже подключённых устройств и повторы по тому же id игнорируются (usbIds),
     * поэтому ручное выключение Hi-Res при подключённом ЦАПе обратно не включается.
     */
    private val usbCb = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            var fresh = false
            addedDevices?.forEach { d ->
                if (d.isSink && isUsbType(d.type) && usbIds.add(d.id)) fresh = true
            }
            if (fresh && autoUsb) activateForUsb()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            removedDevices?.forEach { usbIds.remove(it.id) }
        }
    }

    private fun watchUsb(on: Boolean) {
        if (on == usbWatch) return
        val am = appCtx?.getSystemService(AudioManager::class.java) ?: return
        try {
            if (on) {
                usbIds.clear()
                am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).forEach { if (isUsbType(it.type)) usbIds.add(it.id) }
                am.registerAudioDeviceCallback(usbCb, Handler(Looper.getMainLooper()))
                usbWatch = true
            } else {
                am.unregisterAudioDeviceCallback(usbCb)
                usbWatch = false
                usbIds.clear()
            }
        } catch (t: Throwable) {
        }
    }

    /** Подключён новый USB ЦАП: включаем Hi-Res (профиль USB подхватит движок при сборке) или обновляем уже включённый. */
    private fun activateForUsb() {
        if (AudioFx.state.hr) {
            engine?.refresh(false)
            return
        }
        // Как при подтверждении в SettingsNav.gate: взаимоисключающие эффекты выключаются, Hi-Res остаётся главным.
        FxGroup.entries.filter { it != FxGroup.HR && AudioFx.isOn(it) }.forEach { AudioFx.turnOff(it) }
        AudioFx.mark(FxGroup.HR)
        AudioFx.update { it.copy(hr = true) }
    }

    fun applyPeqEnabled(on: Boolean) {
        if (on == peqEnabled) return
        peqEnabled = on
        prefs?.edit()?.putBoolean("hr_peq_on", on)?.apply()
        engine?.peqChanged()
    }

    fun applyPeqPreamp(db: Float) {
        val v = (if (db.isNaN()) 0f else db).coerceIn(PEQ_PRE_MIN, PEQ_PRE_MAX)
        if (v == peqPreampDb) return
        peqPreampDb = v
        prefs?.edit()?.putFloat("hr_peq_pre", v)?.apply()
        engine?.peqChanged()
    }

    fun applyPeqBands(bands: List<PeqBand>) {
        val n = sanitizePeq(bands)
        if (n == peqBands) return
        peqBands = n
        prefs?.edit()?.putString("hr_peq_bands", encodePeq(n))?.apply()
        engine?.peqChanged()
    }

    private const val PEQ_PRE_MIN = -24f
    private const val PEQ_PRE_MAX = 12f

    /** Приводит полосы к допустимым границам: до 16 полос, 20..20000 Гц, ±15 дБ, Q 0,2..12. NaN заменяется значением по умолчанию. */
    private fun sanitizePeq(bands: List<PeqBand>): List<PeqBand> = bands.take(PEQ_MAX_BANDS).map { b ->
        val d = PeqBand()
        PeqBand(
            enabled = b.enabled,
            type = b.type,
            freqHz = (if (b.freqHz.isNaN()) d.freqHz else b.freqHz).coerceIn(20f, 20000f),
            gainDb = (if (b.gainDb.isNaN()) d.gainDb else b.gainDb).coerceIn(-15f, 15f),
            q = (if (b.q.isNaN()) d.q else b.q).coerceIn(0.2f, 12f)
        )
    }

    /** Формат: «вкл,тип,Гц,дБ,Q» через «;». Числа без локали. */
    private fun encodePeq(bands: List<PeqBand>): String = bands.joinToString(";") {
        "${if (it.enabled) 1 else 0},${it.type.name},${it.freqHz},${it.gainDb},${it.q}"
    }

    private fun decodePeq(raw: String?): List<PeqBand> {
        if (raw == null) return defaultPeqBands()
        if (raw.isBlank()) return emptyList()
        return try {
            sanitizePeq(
                raw.split(';').map { part ->
                    val f = part.split(',')
                    PeqBand(
                        enabled = f[0] == "1",
                        type = PeqType.valueOf(f[1]),
                        freqHz = f[2].toFloat(),
                        gainDb = f[3].toFloat(),
                        q = f[4].toFloat()
                    )
                }
            )
        } catch (t: Throwable) {
            defaultPeqBands()
        }
    }

    fun applyBufferMs(ms: Int) {
        val v = ms.coerceIn(20, 500)
        if (v == bufferMs) return
        bufferMs = v
        prefs?.edit()?.putInt("hr_buf_ms", v)?.apply()
        // Значение на экране обновляется сразу, а буфер пересоздаётся только после паузы в кликах.
        bufferHandler.removeCallbacks(bufferApply)
        bufferHandler.postDelayed(bufferApply, 700L)
    }

    private val bufferHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val bufferApply = Runnable { engine?.bufferChanged() }

    fun applyCrossfeed(on: Boolean) {
        if (on == crossfeed) return
        crossfeed = on
        prefs?.edit()?.putBoolean("hr_crossfeed", on)?.apply()
        engine?.refresh(false)
    }

    fun applyResamplerMode(m: ResamplerMode) {
        if (m == resamplerMode) return
        resamplerMode = m
        prefs?.edit()?.putString("hr_resampler_mode", m.id)?.apply()
        engine?.refresh(false)
    }

    private val cutoffHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val cutoffApply = Runnable { engine?.cutoffChanged() }

    fun applyResamplerCutoff(c: Float) {
        val v = c.coerceIn(0.80f, 0.99f)
        if (kotlin.math.abs(v - resamplerCutoff) < 1e-4f) return
        resamplerCutoff = v
        prefs?.edit()?.putFloat("hr_resampler_cutoff", v)?.apply()
        cutoffHandler.removeCallbacks(cutoffApply)
        // Длинный debounce: серия кликов +/- применяется один раз, после паузы. Экран не перерисовывается и плеер не перезапускается.
        cutoffHandler.postDelayed(cutoffApply, 600L)
    }

    private var prefs: SharedPreferences? = null

    fun init(ctx: Context) {
        if (prefs != null) return
        val p = ctx.applicationContext.getSharedPreferences("enmusic_fx", Context.MODE_PRIVATE)
        prefs = p
        AudioFocusSettings.init(ctx)
        dvcStep = p.getInt("hr_dvc_step", DvcProcessor.DEFAULT_STEP).coerceIn(0, DvcProcessor.MAX_STEP)
        volumeLevels = p.getInt("hr_volume_levels", 100).let { if (it in VOLUME_LEVEL_OPTIONS) it else 100 }
        ditherMode = p.getInt("hr_dither", 2).coerceIn(0, 4)
        val rmId = p.getString("hr_resampler_mode", ResamplerMode.OBOE.id)
        resamplerMode = ResamplerMode.entries.firstOrNull { it.id == rmId } ?: ResamplerMode.OBOE
        resamplerCutoff = p.getFloat("hr_resampler_cutoff", 0.96f).let { if (it.isNaN()) 0.96f else it }.coerceIn(0.80f, 0.99f)
        bufferMs = p.getInt("hr_buf_ms", 100).coerceIn(20, 500)
        crossfeed = p.getBoolean("hr_crossfeed", false)
        ldacPref = (p.getString("hr_ldac_pref", "adaptive") ?: "adaptive").let { if (it in LDAC_PREF_KEYS) it else "adaptive" }
        rgMode = p.getInt("hr_rg_mode", 0).coerceIn(0, 2)
        rgPreampDb = p.getFloat("hr_rg_preamp", 0f).let { if (it.isNaN()) 0f else it }.coerceIn(-6f, 6f)
        rgClipPrevent = p.getBoolean("hr_rg_clip", true)
        peqEnabled = p.getBoolean("hr_peq_on", false)
        peqPreampDb = p.getFloat("hr_peq_pre", 0f).let { if (it.isNaN()) 0f else it }.coerceIn(PEQ_PRE_MIN, PEQ_PRE_MAX)
        peqBands = decodePeq(p.getString("hr_peq_bands", null))
        appCtx = ctx.applicationContext
        autoUsb = p.getBoolean("hr_auto_usb", false)
        if (autoUsb) watchUsb(true)
        profiles = HrOut.entries.associateWith { o ->
            val d = HrProfile()
            // Раньше AUX, динамик и «другое» делили один профиль "dev": пока свой ключ не записан, берём старое значение.
            val legacy = o == HrOut.AUX || o == HrOut.SPEAKER || o == HrOut.OTHER
            fun k(n: String): String = if (legacy && !p.contains("hr_${o.key}_$n") && p.contains("hr_dev_$n")) "hr_dev_$n" else "hr_${o.key}_$n"
            HrProfile(
                depth = HrDepth.entries.firstOrNull { it.key == p.getString(k("depth"), null) } ?: d.depth,
                rate = p.getInt(k("rate"), d.rate),
                perfect = p.getBoolean(k("perfect"), d.perfect),
                gainDb = p.getFloat(k("gain"), d.gainDb).coerceIn(0f, HR_MAX_GAIN_DB),
                dvc = p.getBoolean(k("dvc"), d.dvc),
                noEq = p.getBoolean(k("noeq"), d.noEq),
                noHeadroom = p.getBoolean(k("nohr"), d.noHeadroom)
            )
        }
    }

    fun profile(o: HrOut): HrProfile = profiles.getValue(o)

    /** Hi-Res и профиль текущего выхода велит обойти эквалайзер, тон и PEQ (Bit-Perfect или «Без экв./тона»). */
    fun eqBypassed(): Boolean = AudioFx.state.hr && profile(route).let { it.perfect || it.noEq }

    /** Hi-Res и у текущего выхода включено «Без запаса Headroom». */
    fun headroomOff(): Boolean = AudioFx.state.hr && profile(route).noHeadroom

    fun update(o: HrOut, refresh: Boolean = true, f: (HrProfile) -> HrProfile) {
        val old = profile(o)
        val raw = f(old)
        val n = if (raw.gainDb < 0f || raw.gainDb > HR_MAX_GAIN_DB) {
            raw.copy(gainDb = raw.gainDb.coerceIn(0f, HR_MAX_GAIN_DB))
        } else {
            raw
        }
        if (n == old) return
        profiles = profiles + (o to n)
        prefs?.edit()
            ?.putString("hr_${o.key}_depth", n.depth.key)
            ?.putInt("hr_${o.key}_rate", n.rate)
            ?.putBoolean("hr_${o.key}_perfect", n.perfect)
            ?.putFloat("hr_${o.key}_gain", n.gainDb)
            ?.putBoolean("hr_${o.key}_dvc", n.dvc)
            ?.putBoolean("hr_${o.key}_noeq", n.noEq)
            ?.putBoolean("hr_${o.key}_nohr", n.noHeadroom)
            ?.apply()
        if (refresh) engine?.profileChanged(o, depthChanged = n.depth != old.depth)
        if (n.dvc != old.dvc || n.perfect != old.perfect || n.noEq != old.noEq || n.noHeadroom != old.noHeadroom) onDvc?.invoke()
    }

    internal fun onMaster(on: Boolean) {
        rebuild?.invoke(on)
    }
}

/**
 * Обёртка над DefaultAudioSink.
 *
 * Внутренний sink создаётся с float-выходом: 24/32-битные файлы и float идут в систему как Float 32
 * без урезания до 16 бит (в обычном режиме ExoPlayer режет их до 16 бит). Обработчики звука
 * (эквалайзер, баланс, скорость) при float-выходе в ExoPlayer не работают, поэтому этот режим
 * включается только вместе с Hi-Res движком, когда все эффекты выключены.
 *
 * Здесь выбирается разрядность потока: 16 бит (TPDF-дизеринг), 24 бит (packed, little-endian), 32 бит, Float 32.
 * 24 бит внутри Float 32 передаются точно (у float 24 бита мантиссы). Если внутренний sink сам переводит
 * 24/32 бит в float, на выходе в систему будет Float 32 с данными нужной разрядности.
 *
 * При gainDb > 0 звук усиливается и проходит True Peak лимитер с потолком -0.1 dBFS:
 * оценка межсэмпловых пиков, быстрая атака, релиз 80 мс, мягкое колено у потолка.
 * Для конвертации используется один переиспользуемый прямой буфер, он растёт только при необходимости.
 */
@OptIn(UnstableApi::class)
class HiResAudioSink(inner: AudioSink) : ForwardingAudioSink(inner) {
    @Volatile
    var depth: HrDepth = HrDepth.AUTO

    /** Усиление, дБ (0..6). Движок ставит уже с учётом perfect. */
    @Volatile
    var gainDb: Float = 0f

    /**
     * Громкость ReplayGain, дБ: отрицательная ослабляет, положительная усиливает (после пикового ограничения в движке).
     * Складывается с gainDb. Движок ставит 0 при Bit-Perfect.
     */
    @Volatile
    var rgGainDb: Float = 0f

    /**
     * Режим «Без DVC»: если сообщает true, к звуку добавляется запас -6 дБ перед лимитером.
     * Условие задаёт движок: не Bit-Perfect, DVC выключен, не «Без запаса Headroom» и в цепочке есть реальный подъём (PEQ или эквалайзер наушников).
     */
    @Volatile
    var headroomCheck: (() -> Boolean)? = null

    /**
     * Сколько дБ ослабления нужно «Без DVC»: максимальный реальный подъём активных обработок (PEQ, эквалайзер наушников), 0..6 дБ.
     * Работает только когда headroomCheck сообщает true. Нет ответа: берётся фиксированный запас 6 дБ.
     * Это оптимизация ENmusic: в Poweramp No DVC Headroom Gain задаётся отдельным параметром (обычно -6 дБ).
     */
    @Volatile
    var headroomDbCheck: (() -> Double)? = null

    /** true: DVC включён и не Bit-Perfect, к усилению добавляется DVC_HEADROOM_DB. Условие задаёт движок. */
    @Volatile
    var dvcBoostCheck: (() -> Boolean)? = null

    fun dvcBoostOn(): Boolean = try { dvcBoostCheck?.invoke() == true } catch (_: Throwable) { false }

    /**
     * Страховочный True Peak лимитер для Float-входа (выход цепочки эквалайзера, баланса, PEQ, Crossfeed).
     * Без усиления он ничего не меняет, пока пики ниже потолка CEIL (-0.009 dBFS); нужен, чтобы пик выше 0 dBFS не превратился в жёсткий клиппинг.
     * Движок ставит false при Bit-Perfect: данные должны остаться как есть.
     */
    @Volatile
    var safetyLimiter: Boolean = true

    /** Частота исходного файла, если перед этим sink стоит ресемплер: движку нужна именно она, а не частота после апсемплинга. */
    @Volatile
    var sourceRate: (() -> Int)? = null

    /** Дитеринг: 0 Выкл (чистое округление), 1 RPDF, 2 TPDF, 3 Shibata, 4 A-Weighted. Движок ставит 0 при Bit-Perfect. */
    @Volatile
    var ditherMode: Int = 2

    /** Дитеринг реально меняет данные: режим включён, выход не глубже 24 бит и есть что квантовать. */
    fun ditherActiveNow(): Boolean {
        if (inEnc == C.ENCODING_INVALID || outEnc == C.ENCODING_INVALID) return false
        val outBits = bits(outEnc)
        return ditherMode > 0 && outBits <= 24 &&
            (outBits < bits(inEnc) || headroomOn() || abs(targetGain() - 1.0) > 1e-4)
    }

    fun headroomOn(): Boolean = try {
        headroomCheck?.invoke() == true
    } catch (t: Throwable) {
        false
    }

    /** Линейный множитель запаса «Без DVC»: 1.0 без запаса, не ниже HEADROOM (-6 дБ). */
    private fun headroomLin(): Double {
        if (!headroomOn()) return 1.0
        val d = try {
            headroomDbCheck?.invoke()
        } catch (t: Throwable) {
            null
        }
        if (d == null || d.isNaN()) return HEADROOM
        return 10.0.pow(-d.coerceIn(0.0, 6.0) / 20.0).coerceAtLeast(HEADROOM)
    }

    /** Вызывается из потока плеера: (частота, итоговая кодировка, которая уходит в систему). */
    @Volatile
    var onFormat: ((Int, Int) -> Unit)? = null

    /** Кодировка, с которой поток пришёл в этот sink (при Bit-Perfect это разрядность самого файла). */
    @Volatile
    var sourceEnc: Int = C.ENCODING_INVALID

    private var inEnc = C.ENCODING_INVALID
    private var outEnc = C.ENCODING_INVALID
    private var ch = 2
    private var rate = 44100

    private var conv: ByteBuffer? = null
    private var convSrc: ByteBuffer? = null
    private var passBuf: ByteBuffer? = null
    private var poolBuf: ByteBuffer? = null
    private var rng = 0x2545F491

    // Состояние усиления и лимитера.
    private var gl = 1.0
    private var lg = 1.0
    private var gainK = 0.001
    private var atkK = 0.0
    private var relFastK = 0.999
    private var relSlowK = 0.9999
    private var holdN = 0
    private var holdLeft = 0
    private var xs = DoubleArray(2)
    private var h1 = DoubleArray(2)
    private var h2 = DoubleArray(2)

    // История ошибок квантования по каналам для noise shaping: [канал * SHAPE_MAX + k], k = 0 самая свежая.
    private var errHist = DoubleArray(2 * SHAPE_MAX)

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        var f = inputFormat
        inEnc = C.ENCODING_INVALID
        outEnc = C.ENCODING_INVALID
        conv = null
        convSrc = null
        passBuf = null
        clearPool()
        val raw = MimeTypes.AUDIO_RAW == inputFormat.sampleMimeType
        sourceEnc = if (raw) inputFormat.pcmEncoding else C.ENCODING_INVALID
        if (raw) {
            val src = inputFormat.pcmEncoding
            val want = when (depth) {
                HrDepth.PCM16 -> C.ENCODING_PCM_16BIT
                HrDepth.PCM24 -> C.ENCODING_PCM_24BIT
                HrDepth.PCM32 -> C.ENCODING_PCM_32BIT
                HrDepth.FLOAT -> C.ENCODING_PCM_FLOAT
                HrDepth.AUTO -> src
            }
            if (width(src) > 0) {
                inEnc = src
                outEnc = want
                ch = max(1, inputFormat.channelCount)
                rate = if (inputFormat.sampleRate > 0) inputFormat.sampleRate else 44100
                initDsp()
                if (want != src) f = inputFormat.buildUpon().setPcmEncoding(want).build()
            }
        }
        try {
            super.configure(f, specifiedBufferSize, outputChannels)
        } catch (e: AudioSink.ConfigurationException) {
            // Внутренний sink формат не принял: наше состояние не должно остаться «настроенным».
            inEnc = C.ENCODING_INVALID
            outEnc = C.ENCODING_INVALID
            throw e
        }
        if (raw) onFormat?.invoke(sourceRate?.invoke()?.takeIf { it > 0 } ?: f.sampleRate, finalEnc(f.pcmEncoding))
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (inEnc == C.ENCODING_INVALID) {
            return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        }
        var c = conv
        if (c == null || convSrc !== buffer) {
            // Решение принимается один раз на буфер: повторные вызовы с тем же буфером идут тем же путём.
            if (passBuf !== buffer) {
                if (needConvert()) {
                    c = convert(buffer)
                    conv = c
                    convSrc = buffer
                    passBuf = null
                } else {
                    passBuf = buffer
                }
            }
        }
        if (passBuf === buffer) {
            val done = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
            if (done) passBuf = null
            return done
        }
        val done = super.handleBuffer(conv!!, presentationTimeUs, encodedAccessUnitCount)
        if (done) {
            conv = null
            convSrc = null
        }
        return done
    }

    override fun flush() {
        conv = null
        convSrc = null
        passBuf = null
        clearPool()
        resetDsp()
        super.flush()
    }

    override fun reset() {
        conv = null
        convSrc = null
        passBuf = null
        clearPool()
        resetDsp()
        super.reset()
    }

    private fun needConvert(): Boolean =
        outEnc != inEnc || gainDb > 0f || rgGainDb != 0f || abs(gl - 1.0) > 1e-4 || headroomOn() || safetyOn() || dvcBoostOn()

    /** Float-вход и страховочный лимитер включён. 16-бит поток без обработки сюда не попадает и идёт без изменений. */
    private fun safetyOn(): Boolean = safetyLimiter && inEnc == C.ENCODING_PCM_FLOAT

    /**
     * Целевое линейное усиление: пользовательское (0..+6 дБ) плюс ReplayGain (-30..+12 дБ) и запас -6 дБ в режиме «Без DVC».
     * Итог ограничен диапазоном -30..+18 дБ. Выше 0 дБ работает True Peak лимитер, ниже просто линейное ослабление.
     */
    private fun targetGain(): Double {
        val user = gainDb.toDouble().coerceIn(0.0, HR_MAX_GAIN_DB.toDouble())
        val rgv = rgGainDb.toDouble().let { if (it.isNaN()) 0.0 else it }.coerceIn(-30.0, 12.0)
        val dvcBoost = if (dvcBoostOn()) DVC_HEADROOM_DB else 0.0
        val total = (user + rgv + dvcBoost).coerceIn(-30.0, 18.0)
        return 10.0.pow(total / 20.0) * headroomLin()
    }

    private fun finalEnc(e: Int): Int = when (e) {
        C.ENCODING_PCM_24BIT, C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> C.ENCODING_PCM_FLOAT
        else -> e
    }

    private fun width(e: Int): Int = when (e) {
        C.ENCODING_PCM_16BIT -> 2
        C.ENCODING_PCM_24BIT -> 3
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
        else -> 0
    }

    private fun bits(e: Int): Int = when (e) {
        C.ENCODING_PCM_16BIT -> 16
        C.ENCODING_PCM_24BIT -> 24
        else -> 32
    }

    private fun initDsp() {
        xs = DoubleArray(ch)
        h1 = DoubleArray(ch)
        h2 = DoubleArray(ch)
        errHist = DoubleArray(ch * SHAPE_MAX)
        // Усиление и запас -6 дБ плывут 30 мс: как сглаживание PEQ, поэтому включение подъёма и запаса идёт без щелчка.
        gainK = 1.0 - exp(-1.0 / (rate * 0.030))
        atkK = exp(-1.0 / (rate * 0.0002))
        // Лимитер без «дыхания»: после пика усиление 20 мс держится (не рябит на периоде баса), затем возвращается медленно.
        // Мелкое ослабление (до ~1 дБ, обычные межсэмпловые пики мастеринга) отпускается 500 мс, глубокое 250 мс.
        // Атака (atkK, 0.2 мс) не менялась.
        relFastK = exp(-1.0 / (rate * 0.250))
        relSlowK = exp(-1.0 / (rate * 0.500))
        holdN = max(1, Math.round(rate * 0.020).toInt())
        resetDsp()
    }

    private fun resetDsp() {
        // Начало потока сразу на целевом усилении: иначе ослабление ReplayGain «плывёт» от 0 дБ после каждого перемотки.
        val t = targetGain()
        gl = if (t < 1.0) t else 1.0
        lg = 1.0
        holdLeft = 0
        java.util.Arrays.fill(h1, 0.0)
        java.util.Arrays.fill(h2, 0.0)
        java.util.Arrays.fill(errHist, 0.0)
    }

    private fun rnd(): Int {
        var x = rng
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        rng = x
        return x
    }

    /** Треугольный дизеринг, ±1 младший бит целевой шкалы. */
    private fun tpdf(): Double {
        val a = (rnd() ushr 8) * (1.0 / 16777216.0)
        val b = (rnd() ushr 8) * (1.0 / 16777216.0)
        return a - b
    }

    /** Остаток прошлого формата не должен попасть в новый: пул обнуляется (позиция 0, лимит 0). */
    private fun clearPool() {
        poolBuf?.let {
            it.clear()
            it.limit(0)
        }
    }

    /** Один прямой буфер на всё время работы: растёт только когда не хватает места. */
    private fun pooled(bytes: Int): ByteBuffer {
        var b = poolBuf
        if (b == null || b.capacity() < bytes) {
            b = ByteBuffer.allocateDirect(max(bytes, 65536) * 2).order(ByteOrder.nativeOrder())
            poolBuf = b
        }
        b.clear()
        b.order(ByteOrder.nativeOrder())
        return b
    }

    private fun read(src: ByteBuffer): Double = when (inEnc) {
        C.ENCODING_PCM_16BIT -> src.getShort() * (1.0 / 32768.0)
        C.ENCODING_PCM_24BIT -> {
            val b0 = src.get().toInt() and 0xFF
            val b1 = src.get().toInt() and 0xFF
            val b2 = src.get().toInt()
            ((b2 shl 16) or (b1 shl 8) or b0) * (1.0 / 8388608.0)
        }
        C.ENCODING_PCM_32BIT -> src.getInt() * (1.0 / 2147483648.0)
        else -> {
            val f = src.getFloat()
            if (f.isFinite()) f.toDouble() else 0.0
        }
    }

    /** Коэффициенты формирования шума для режима и частоты: NTF = 1 + c1 z^-1 + c2 z^-2 + ... Пусто: шейпинга нет. */
    private fun shapeCoefs(mode: Int): DoubleArray = when (mode) {
        4 -> COEF_AWEIGHT
        3 -> if (rate <= 48000) COEF_SHIBATA else COEF_SOFT
        else -> COEF_NONE
    }

    /**
     * Квантование одного отсчёта в целую шкалу (scale = 2^(bits-1)) с режимом дитеринга.
     * 0: чистое округление. 1: RPDF. 2: TPDF. 3 и 4: TPDF плюс обратная связь ошибки квантования (noise shaping).
     */
    private fun quantize(c: Int, y: Double, scale: Double, lo: Long, hi: Long, dither: Boolean, coef: DoubleArray, mode: Int): Long {
        var v = y * scale
        if (!dither || mode == 0) return Math.round(v).coerceIn(lo, hi)
        val shaped = mode >= 3 && coef.isNotEmpty()
        val base = c * SHAPE_MAX
        if (shaped) {
            var fb = 0.0
            for (k in coef.indices) fb += coef[k] * errHist[base + k]
            v -= fb
        }
        val d = if (mode == 1) (rnd() ushr 8) * (1.0 / 16777216.0) - 0.5 else tpdf()
        val q = Math.round(v + d).coerceIn(lo, hi)
        if (shaped) {
            // Ограничение ошибки: при клиппинге фильтр не должен самовозбуждаться.
            val err = (v - q).coerceIn(-2.0, 2.0)
            for (k in coef.size - 1 downTo 1) errHist[base + k] = errHist[base + k - 1]
            errHist[base] = err
        }
        return q
    }

    private fun put(out: ByteBuffer, v: Double, dither: Boolean, c: Int, coef: DoubleArray, mode: Int) {
        val y = if (v.isFinite()) v else 0.0
        when (outEnc) {
            // Float: строго нормализованный диапазон, без умножения на 32768 и без Short-данных.
            C.ENCODING_PCM_FLOAT -> out.putFloat(y.coerceIn(-1.0, 1.0).toFloat())
            C.ENCODING_PCM_16BIT -> {
                val q = quantize(c, y, 32768.0, -32768L, 32767L, dither, coef, mode)
                out.putShort(q.toInt().toShort())
            }
            C.ENCODING_PCM_24BIT -> {
                val q = quantize(c, y, 8388608.0, -8388608L, 8388607L, dither, coef, mode)
                out.put(q.toByte())
                out.put((q shr 8).toByte())
                out.put((q shr 16).toByte())
            }
            else -> {
                val q = Math.round(y * 2147483648.0)
                out.putInt((if (q > 2147483647L) 2147483647L else if (q < -2147483648L) -2147483648L else q).toInt())
            }
        }
    }

    /**
     * Страховка от выброса на атаке лимитера: до CEIL сигнал не меняется вообще (никакого «колена» под потолком),
     * выше CEIL плавно прижимается к CAP и не пересекает его.
     */
    private fun softCeil(v: Double): Double {
        val a = abs(v)
        if (a <= CEIL) return v
        val t = (a - CEIL) / (CAP - CEIL)
        val y = CEIL + (CAP - CEIL) * (t / (1.0 + t))
        return if (v < 0.0) -y else y
    }

    /** Текущий или предыдущий отсчёт выше NEAR_CEIL: межсэмпловый пик может подойти к потолку, лимитер нужно подключить. */
    private fun nearCeil(n: Int): Boolean {
        for (c in 0 until n) {
            if (abs(xs[c]) > NEAR_CEIL || abs(h1[c]) > NEAR_CEIL) return true
        }
        return false
    }

    /** Читает буфер, возвращает переиспользуемый прямой буфер с нужной кодировкой. */
    private fun convert(src: ByteBuffer): ByteBuffer {
        val inW = width(inEnc)
        val outW = width(outEnc)
        val n = ch
        // Вход читается относительными get*(): порядок байт обязан быть native, иначе будет цифровой скрежет.
        src.order(ByteOrder.nativeOrder())
        val frames = src.remaining() / (inW * n)
        val out = pooled(frames * n * outW)
        val hr = headroomOn()
        // Усиление: пользовательское + ReplayGain, плюс защитный запас -6 дБ (0.501187) в режиме «Без DVC».
        val gt = targetGain()
        val safety = safetyOn()
        val outBits = bits(outEnc)
        val mode = ditherMode.coerceIn(0, 4)
        val coef = shapeCoefs(mode)
        val dither = mode > 0 && outBits <= 24 && (outBits < bits(inEnc) || hr || gt > 1.0 || abs(gl - 1.0) > 1e-4)
        for (i in 0 until frames) {
            for (c in 0 until n) xs[c] = read(src)
            if (gl != gt) {
                gl += (gt - gl) * gainK
                if (abs(gt - gl) < 1e-5) gl = gt
            }
            if (gl != 1.0) for (c in 0 until n) xs[c] *= gl
            // Второй ограничитель: только при реальном усилении выше 1.0, пока он ещё отпускает прошлое ослабление,
            // или когда сигнал подошёл к потолку. Чистый тракт «Без DVC» (усиление не выше 1.0, пики ниже потолка) его не касается.
            val engage = gt > 1.0 || gl > 1.0001 || lg < 1.0 || holdLeft > 0 || (safety && nearCeil(n))
            if (engage) {
                // Оценка межсэмпл­ового пика: парабола через три последних отсчёта, середина последнего интервала.
                var pk = 0.0
                for (c in 0 until n) {
                    val x = xs[c]
                    val m = abs(0.375 * x + 0.75 * h1[c] - 0.125 * h2[c])
                    pk = max(pk, max(abs(x), m))
                    h2[c] = h1[c]
                    h1[c] = x
                }
                val tgt = if (pk > CEIL) CEIL / pk else 1.0
                if (tgt < lg) {
                    lg = tgt + (lg - tgt) * atkK
                    holdLeft = holdN
                } else if (holdLeft > 0) {
                    holdLeft--
                } else {
                    lg = tgt + (lg - tgt) * (if (lg > SLOW_REL_FROM) relSlowK else relFastK)
                    if (lg > 0.99999) lg = 1.0
                }
                for (c in 0 until n) xs[c] = softCeil(xs[c] * lg)
            } else {
                // История для оценки межсэмпловых пиков ведётся и мимо лимитера: при входе в него она уже актуальна.
                for (c in 0 until n) {
                    h2[c] = h1[c]
                    h1[c] = xs[c]
                }
                lg = 1.0
            }
            for (c in 0 until n) put(out, xs[c], dither, c, coef, mode)
        }
        // Позиция уже сдвинута относительными get*(): второй сдвиг вылетал за limit. Хвост меньше кадра отбрасываем.
        src.position(src.limit())
        out.flip()
        return out
    }

    private companion object {
        /**
         * Потолок страховочного лимитера: -0.009 dBFS, равен жёсткому пределу лимитера DvcProcessor (0.999).
         * Выход DvcProcessor не доходит до этого потолка, поэтому при включённом DVC второй лимитер его не трогает.
         */
        const val CEIL = 0.999

        /** Уровень (-3 дБ), выше которого второй ограничитель подключается даже без усиления. */
        const val NEAR_CEIL = 0.7

        /** Предел выброса на атаке: ниже 1.0, чтобы Float и квантование не клиппили. */
        const val CAP = 0.9999

        /** Ослабление слабее этого уровня (около 1 дБ) отпускается медленно. */
        const val SLOW_REL_FROM = 0.89

        /** Запас -6 дБ для режима «Без DVC». */
        const val HEADROOM = 0.501187

        /** Добавка усиления при включённом DVC, дБ. */
        const val DVC_HEADROOM_DB = 0.0

        /** Максимальный порядок фильтра формирования шума. */
        const val SHAPE_MAX = 5

        private val COEF_NONE = DoubleArray(0)

        /** A-Weighted: мягкий 2-й порядок, шум уходит вверх по частоте. */
        private val COEF_AWEIGHT = doubleArrayOf(-1.5, 0.6)

        /** Shibata (44,1 и 48 кГц): 5-й порядок, минимум шума в слышимой области, подъём выше 15 кГц. */
        private val COEF_SHIBATA = doubleArrayOf(-2.033, 2.165, -1.959, 1.590, -0.6149)

        /** Выше 48 кГц: безопасный 1-й порядок, ультразвуковой шум не усиливается. */
        private val COEF_SOFT = doubleArrayOf(-0.5)
    }
}

/**
 * Следит за тем, куда идёт звук (USB / Bluetooth / устройство), подставляет настройки этого выхода,
 * спрашивает у системы, что выход реально умеет, управляет целевой частотой нативного ресемплера
 * и на Android 14+ просит у USB-ЦАП нужные частоту и режим (в том числе bit-perfect).
 */
@OptIn(UnstableApi::class)
class HiResEngine(
    private val ctx: Context,
    private val player: ExoPlayer,
    private val sink: HiResAudioSink,
    private val resampler: NativeResamplerProcessor? = null,
    private val direct: Direct32AudioSink? = null,
    private val crossfeed: CrossfeedProcessor? = null,
    private val peq: ParametricEqProcessor? = null,
    private val chain: FloatChainAudioSink? = null,
    private val aaudio: AAudioSink? = null
) {
    private val am: AudioManager = ctx.getSystemService(AudioManager::class.java)!!
    private val ui = Handler(Looper.getMainLooper())
    private var dev: AudioDeviceInfo? = null
    @Volatile
    private var out = HrOut.SPEAKER
    private var fileRate = 0
    private var streamEnc = C.ENCODING_INVALID

    // lastTarget пишут и главный поток (refresh), и поток плеера (onSourceRateEarly).
    @Volatile
    private var lastTarget = 0
    private var mixedDev: AudioDeviceInfo? = null
    private var mixKey = ""
    private var mixRate = 0
    private var bitPerfect = false

    // Android 14+: что запросили у микшера и подтвердила ли система это через getPreferredMixerAttributes.
    private var mixPick: AudioMixerAttributes? = null
    private var mixerWantsBp = false
    private var mixerOff = false
    private var lastRecover = 0L
    private var sourceInfo = ""

    // PCM кодировка входа аудио-рендерера: известна только для raw (WAV/PCM), у сжатых форматов её сообщает лишь выход декодера.
    private var inputRawEnc = C.ENCODING_INVALID

    // Частоты из дескрипторов USB ЦАП. Читаются в фоне, только при уже выданном разрешении USB.
    private val usbIo = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var dacKey: String? = null
    private var dacRates: List<Int> = emptyList()
    private var released = false

    // true: выход определён по запасной эвристике (Android ниже 13 или система не ответила), а не по getAudioDevicesForAttributes.
    private var routeEstimated = true

    // Crossfeed включён, плеер перезапущен, но sink ещё не настроился заново: processor.isActive пока не отражает новое состояние.
    private var cfPending = false

    // Последнее состояние PEQ, показанное в тракте: повторно публикуем статус только при его изменении.
    private var peqKey = -1

    // ReplayGain текущего трека (NaN: тега нет).
    private var rgTg = Float.NaN
    private var rgTp = Float.NaN
    private var rgAg = Float.NaN
    private var rgAp = Float.NaN

    /** Буфер прямого 32-битного трека, мс (20..500 как в настройках, по умолчанию 200). Сразу передаётся в Direct32AudioSink. */
    var bufferMs: Int = 200
        set(value) {
            field = value.coerceIn(Direct32AudioSink.BUFFER_MIN_MS, Direct32AudioSink.BUFFER_MAX_MS)
            direct?.bufferMs = field
        }

    // Реально открытый формат прямого 32-битного трека (Direct32AudioSink).
    private var directOn = false
    private var directRate = 0

    // Телеметрия обычного пути (DefaultAudioSink): ExoPlayer сообщает конфигурацию открытого AudioTrack.
    private class ExoTrack(val rate: Int, val enc: Int, val channelMask: Int, val bytes: Int)

    private var exoTrack: ExoTrack? = null
    private var exoUnderruns = 0
    private var decoderName = ""

    // USB устройство, которое мы закрепили у плеера через setPreferredAudioDevice (null: ничего не закреплено).
    private var prefDev: AudioDeviceInfo? = null

    private val analytics = object : AnalyticsListener {
        override fun onAudioTrackInitialized(eventTime: AnalyticsListener.EventTime, audioTrackConfig: AudioSink.AudioTrackConfig) {
            exoTrack = ExoTrack(
                audioTrackConfig.sampleRate,
                audioTrackConfig.encoding,
                audioTrackConfig.channelConfig,
                audioTrackConfig.bufferSize
            )
            exoUnderruns = 0
            refreshStats()
        }

        override fun onAudioDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long
        ) {
            this@HiResEngine.decoderName = decoderName
        }

        override fun onAudioInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?
        ) {
            inputRawEnc = if (format.sampleMimeType == MimeTypes.AUDIO_RAW) format.pcmEncoding else C.ENCODING_INVALID
        }

        override fun onAudioTrackReleased(eventTime: AnalyticsListener.EventTime, audioTrackConfig: AudioSink.AudioTrackConfig) {
            exoTrack = null
            refreshStats()
        }

        override fun onAudioUnderrun(eventTime: AnalyticsListener.EventTime, bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
            exoUnderruns++
            refreshStats()
        }
    }

    // Чтение активного Bluetooth кодека.
    private var proxyBusy = false
    private var codecReadPending = false
    private var codecRxOn = false
    private val codecRx = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            readBtCodec()
        }
    }

    private val cb = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            mixerOff = false
            refresh(false)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            refresh(false)
        }
    }

    fun start() {
        HiRes.engine = this
        player.volume = 1f
        sink.onFormat = { rate, enc -> ui.post { onFormat(rate, enc) } }
        // «Без DVC»: запас нужен только при реальном подъёме частот (PEQ или эквалайзер наушников) и равен этому подъёму, не больше 6 дБ.
        // При плоской цепочке сигнал идёт без ослабления. Активный DVC, Bit-Perfect и «Без запаса Headroom» запас отключают.
        sink.headroomCheck = {
            val pr = HiRes.profile(HiRes.route)
            // DVC реально работает только если он включён в профиле и цепочка не в сбое.
            val dvcReal = pr.dvcActive && !HiRes.dvcFault
            !pr.perfect && !dvcReal && !pr.noHeadroom && eqBoostNow(pr)
        }
        sink.headroomDbCheck = { eqBoostDb(HiRes.profile(HiRes.route)) }
        sink.dvcBoostCheck = {
            val pr = HiRes.profile(HiRes.route)
            !pr.perfect && pr.dvcActive
        }
        direct?.onOpened = { rate, isDirect -> ui.post { onDirect(rate, isDirect) } }
        direct?.onRateRejected = { fb -> ui.post { rateRejected(fb) } }
        // Частота файла читается уже в FloatChainAudioSink.configure(): целевая частота ресемплера ставится до настройки цепочки.
        chain?.onSourceRate = { r -> onSourceRateEarly(r) }
        am.registerAudioDeviceCallback(cb, ui)
        player.addListener(playListener)
        try {
            player.addAnalyticsListener(analytics)
        } catch (t: Throwable) {
        }
        if (player.isPlaying) ui.post(statsTick)
        try {
            val f = IntentFilter().apply {
                addAction("android.bluetooth.a2dp.profile.action.CODEC_CONFIG_CHANGED")
                addAction("android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED")
            }
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(codecRx, f, Context.RECEIVER_EXPORTED)
            } else {
                ctx.registerReceiver(codecRx, f)
            }
            codecRxOn = true
        } catch (t: Throwable) {
        }
        refresh(false)
    }

    fun release() {
        released = true
        usbIo.shutdown()
        peq?.setBands(false, emptyList(), 0f)
        direct?.onRateRejected = null
        ui.removeCallbacks(statsTick)
        try {
            player.removeListener(playListener)
        } catch (t: Throwable) {
        }
        try {
            player.removeAnalyticsListener(analytics)
        } catch (t: Throwable) {
        }
        exoTrack = null
        exoUnderruns = 0
        cfPending = false
        try {
            if (prefDev != null) player.setPreferredAudioDevice(null)
        } catch (t: Throwable) {
        }
        prefDev = null
        sink.onFormat = null
        chain?.onSourceRate = null
        direct?.onOpened = null
        direct?.requestDirect = false
        direct?.outputDevice = null
        sink.ditherMode = 2
        sink.headroomCheck = null
        sink.headroomDbCheck = null
        sink.dvcBoostCheck = null
        sink.sourceRate = null
        try {
            am.unregisterAudioDeviceCallback(cb)
        } catch (t: Throwable) {
        }
        if (codecRxOn) {
            try {
                ctx.unregisterReceiver(codecRx)
            } catch (t: Throwable) {
            }
            codecRxOn = false
        }
        HiRes.btCodec = null
        HiRes.btLdacMode = null
        HiRes.btSampleRate = null
        HiRes.btBitsPerSample = null
        HiRes.btSupportedCodecs = emptySet()
        HiRes.btLocalCodecs = emptySet()
        HiRes.btPermissionMissing = false
        ui.removeCallbacksAndMessages(null)
        resampler?.targetRate = 0
        lastTarget = 0
        sink.gainDb = 0f
        sink.rgGainDb = 0f
        clearMixer()
        if (HiRes.engine === this) {
            HiRes.engine = null
            // Движка нет: тракт не должен показывать устаревшие значения.
            HiRes.status = HrStatus()
        }
    }

    /** Дитеринг из настроек действует на всех выходах (динамик, Bluetooth, AUX, USB, другие). Bit-Perfect: выключен. */
    private fun ditherFor(prof: HrProfile): Int = if (prof.perfect) 0 else HiRes.ditherMode

    fun ditherChanged() {
        val before = sink.ditherActiveNow()
        sink.ditherMode = ditherFor(HiRes.profile(out))
        // Во время перетаскивания статус не пересобираем. Публикация только если дизеринг включился или выключился.
        if (sink.ditherActiveNow() != before) publish()
    }

    /**
     * Частотный срез ресемплера изменился (вызывается после debounce). Таблица коэффициентов подменяется на лету,
     * без stop/prepare и без публикации статуса: клики +/- не мигают и не сбрасывают воспроизведение.
     */
    fun cutoffChanged() {
        val rs = resampler ?: return
        val c = HiRes.resamplerCutoff
        if (abs(rs.cutoffRatio - c) <= 1e-4f) return
        rs.cutoffRatio = c
        val rsLive = lastTarget > 0 && lastTarget != fileRate
        if (rsLive && rs.mode != ResamplerMode.OBOE) rs.retuneCutoff(c)
    }

    /** Новый размер буфера прямого трека: трек откроется заново, если сейчас активен Direct32AudioSink. Вызывается после debounce 700 мс. */
    fun bufferChanged() {
        if (direct == null) return
        val v = HiRes.bufferMs
        bufferMs = v
        // Итоговое значение совпало с тем, с которым трек уже открыт: ни публикации, ни переоткрытия.
        if (v == openedBufferMs) return
        openedBufferMs = v
        publish()
        if (directOn) restart()
    }

    /** Размер буфера, с которым прямой трек открыт в последний раз. */
    private var openedBufferMs = HiRes.bufferMs

    /** UI сообщает, что изменилось то, что тракт читает вне Hi-Res (эквалайзер наушников, баланс). Статус пересобирается. */
    fun pathChanged() {
        publish()
    }

    fun profileChanged(o: HrOut, depthChanged: Boolean) {
        if (o != out) return
        mixerOff = false
        pushPeq()
        refresh(depthChanged)
    }

    /** Вызывается при ошибке плеера в режиме Hi-Res: сбрасывает смелые настройки USB. Возвращает true, если что-то поменяли. */
    fun recover(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRecover < 8000L) return false
        lastRecover = now
        mixerOff = true
        clearMixer()
        resampler?.targetRate = 0
        lastTarget = 0
        HiRes.update(out, refresh = false) { it.copy(perfect = false, rate = 0) }
        publish()
        return true
    }

    private fun onFormat(rate: Int, enc: Int) {
        cfPending = false
        if (rate == fileRate && enc == streamEnc) {
            // Формат тот же, но ресемплер мог перенастроиться после перезапуска: обновляем статус.
            publish()
            return
        }
        fileRate = rate
        streamEnc = enc
        refresh(false)
    }

    /** Direct32AudioSink сообщает, что реально открыто: прямой 32-битный трек или запасной sink. */
    private fun onDirect(rate: Int, isDirect: Boolean) {
        if (directOn == isDirect && directRate == rate) return
        directOn = isDirect
        directRate = rate
        publish()
    }

    /** ReplayGain-теги текущего трека. NaN: тега нет. Вызывается при смене трека, плеер не перезапускается. */
    fun setTrackReplayGain(trackGain: Float, trackPeak: Float, albumGain: Float, albumPeak: Float) {
        rgTg = trackGain
        rgTp = trackPeak
        rgAg = albumGain
        rgAp = albumPeak
        rgChanged()
    }

    /** Пересчёт ReplayGain после смены режима, предусиления или защиты от клиппинга. Без перезапуска плеера. */
    fun rgChanged() {
        updateRg()
        publish()
    }

    /** Итоговая громкость ReplayGain, дБ. 0 при выключенном режиме и при Bit-Perfect. */
    private fun rgComputeDb(prof: HrProfile): Float {
        val mode = HiRes.rgMode
        if (mode == 0 || prof.perfect) return 0f
        var gain: Float
        var peak: Float
        if (mode == 2) {
            if (!rgAg.isNaN()) {
                gain = rgAg
                peak = if (!rgAp.isNaN()) rgAp else rgTp
            } else {
                gain = if (!rgTg.isNaN()) rgTg else 0f
                peak = rgTp
            }
        } else {
            gain = if (!rgTg.isNaN()) rgTg else 0f
            peak = rgTp
        }
        var db = gain + HiRes.rgPreampDb
        if (HiRes.rgClipPrevent && !peak.isNaN() && peak > 0f) {
            db = min(db, 20f * log10(1f / peak))
        }
        return if (db.isNaN() || db.isInfinite()) 0f else db.coerceIn(-30f, 12f)
    }

    private fun updateRg() {
        sink.rgGainDb = rgComputeDb(HiRes.profile(out))
    }

    /** Формат исходного файла выбранного трека. Показывается в тракте сигнала. */
    fun setSourceInfo(info: String) {
        if (info == sourceInfo) return
        sourceInfo = info
        publish()
    }

    private fun setCodec(
        name: String?,
        ldacMode: String? = null,
        permMissing: Boolean = false,
        supported: Set<String> = emptySet(),
        local: Set<String> = emptySet(),
        sampleRate: Int? = null,
        bits: Int? = null
    ) {
        var changed = false
        if (HiRes.btCodec != name) {
            HiRes.btCodec = name
            changed = true
        }
        val mode = if (name == "LDAC") ldacMode else null
        if (HiRes.btLdacMode != mode) {
            HiRes.btLdacMode = mode
            changed = true
        }
        // Вызов без значений (отключение, смена маршрута, нет прав) сразу очищает кГц, биты и старые наборы.
        if (HiRes.btSampleRate != sampleRate) {
            HiRes.btSampleRate = sampleRate
            changed = true
        }
        if (HiRes.btBitsPerSample != bits) {
            HiRes.btBitsPerSample = bits
            changed = true
        }
        if (HiRes.btSupportedCodecs != supported) {
            HiRes.btSupportedCodecs = supported
            changed = true
        }
        if (HiRes.btLocalCodecs != local) {
            HiRes.btLocalCodecs = local
            changed = true
        }
        if (HiRes.btPermissionMissing != permMissing) {
            HiRes.btPermissionMissing = permMissing
            changed = true
        }
        // Тракт показывает кодек: без этого он остался бы со старым значением.
        if (changed) publish()
    }

    /** Публичная точка для перечитывания кодека из UI и MainActivity. */
    fun refreshBtCodec() {
        readBtCodec()
    }

    private class BtCodecInfo(
        val name: String?,
        val ldacMode: String?,
        val supported: Set<String> = emptySet(),
        val local: Set<String> = emptySet(),
        val sampleRate: Int? = null,
        val bits: Int? = null
    )

    /**
     * Читает A2DP кодек: BluetoothA2dp.getCodecStatus(device). codecConfig: активный кодек,
     * codecsLocalCapabilities: что умеет смартфон, codecsSelectableCapabilities: что реально доступно паре со смартфоном и наушниками.
     * Методы скрытые (нужен BLUETOOTH_PRIVILEGED), поэтому читаются через рефлексию. Любой сбой
     * (нет BLUETOOTH_CONNECT, SecurityException, метод закрыт системой) даёт null и пустые наборы, звук не страдает.
     * Настройки кодека приложение не меняет: setCodecConfigPreference не вызывается.
     */
    private fun readBtCodec() {
        if (out != HrOut.BT) {
            setCodec(null)
            return
        }
        // LE Audio: кодек всегда LC3, A2DP здесь не участвует.
        val bt = dev?.type
        if (bt == AudioDeviceInfo.TYPE_BLE_HEADSET || bt == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
            bt == AudioDeviceInfo.TYPE_BLE_BROADCAST
        ) {
            setCodec("LC3")
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            setCodec(null, null, permMissing = true)
            return
        }
        if (proxyBusy) {
            // Событие пришло во время чтения: без повтора осталось бы устаревшее значение (например, режим LDAC).
            codecReadPending = true
            return
        }
        @Suppress("DEPRECATION")
        val adapter = try {
            BluetoothAdapter.getDefaultAdapter()
        } catch (t: Throwable) {
            null
        }
        if (adapter == null) {
            setCodec(null)
            return
        }
        codecReadPending = false
        proxyBusy = true
        ui.postDelayed({ proxyBusy = false }, 3000L)
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                var info: BtCodecInfo? = null
                try {
                    info = a2dpCodecInfo(proxy)
                } catch (t: Throwable) {
                }
                try {
                    adapter.closeProfileProxy(BluetoothProfile.A2DP, proxy)
                } catch (t: Throwable) {
                }
                ui.post {
                    proxyBusy = false
                    setCodec(
                        info?.name,
                        info?.ldacMode,
                        supported = info?.supported ?: emptySet(),
                        local = info?.local ?: emptySet(),
                        sampleRate = info?.sampleRate,
                        bits = info?.bits
                    )
                    if (codecReadPending) {
                        codecReadPending = false
                        readBtCodec()
                    }
                }
            }

            override fun onServiceDisconnected(profile: Int) {
            }
        }
        val ok = try {
            adapter.getProfileProxy(ctx, listener, BluetoothProfile.A2DP)
        } catch (t: Throwable) {
            false
        }
        if (!ok) {
            proxyBusy = false
            setCodec(null)
        }
    }

    /** Имя кодека из BluetoothCodecConfig в формате каталога mapBtCodec. null: кодек вне каталога. */
    private fun codecNameOf(cfg: Any): String? {
        val type = (cfg.javaClass.getMethod("getCodecType").invoke(cfg) as? Int) ?: -1
        val raw = try {
            cfg.javaClass.getMethod("getCodecName").invoke(cfg) as? String
        } catch (t: Throwable) {
            null
        } ?: cfg.toString()
        return mapCodec(raw, type)
    }

    /** Имена кодеков из списка возможностей BluetoothCodecStatus. Любой сбой рефлексии даёт пустой набор. */
    private fun codecNames(status: Any, method: String): Set<String> {
        return try {
            val res = status.javaClass.getMethod(method).invoke(status)
            val items: List<Any?> = when (res) {
                is Iterable<*> -> res.toList()
                is Array<*> -> res.toList()
                else -> emptyList()
            }
            val names = LinkedHashSet<String>()
            for (c in items) {
                if (c == null) continue
                try {
                    codecNameOf(c)?.let { names.add(it) }
                } catch (t: Throwable) {
                }
            }
            names
        } catch (t: Throwable) {
            emptySet()
        }
    }

    private fun a2dpCodecInfo(a2dp: BluetoothProfile): BtCodecInfo? {
        var device: BluetoothDevice? = try {
            a2dp.javaClass.getMethod("getActiveDevice").invoke(a2dp) as? BluetoothDevice
        } catch (t: Throwable) {
            null
        }
        if (device == null) device = a2dp.connectedDevices.firstOrNull()
        if (device == null) return null
        val status = a2dp.javaClass.getMethod("getCodecStatus", BluetoothDevice::class.java).invoke(a2dp, device)
            ?: return null
        val cfg = status.javaClass.getMethod("getCodecConfig").invoke(status) ?: return null
        val name = codecNameOf(cfg)
        // Режим LDAC лежит в codecSpecific1: 1000 = 990, 1001 = 660, 1002 = 330, 1003 или 0 = Adaptive.
        val mode = if (name == "LDAC") {
            try {
                ldacMode(cfg.javaClass.getMethod("getCodecSpecific1").invoke(cfg) as? Long)
            } catch (t: Throwable) {
                null
            }
        } else {
            null
        }
        // Частота и разрядность активного кодека: у BluetoothCodecConfig это битовые маски.
        val sampleRate = try {
            btSampleRateOf(cfg.javaClass.getMethod("getSampleRate").invoke(cfg) as? Int)
        } catch (t: Throwable) {
            null
        }
        val bits = try {
            btBitsOf(cfg.javaClass.getMethod("getBitsPerSample").invoke(cfg) as? Int)
        } catch (t: Throwable) {
            null
        }
        val local = codecNames(status, "getCodecsLocalCapabilities")
        val selectable = codecNames(status, "getCodecsSelectableCapabilities")
        // Пара «смартфон + наушники»: только то, что система назвала выбираемым. Пусто: список не получен.
        val supported: Set<String> = when {
            selectable.isEmpty() -> emptySet()
            name != null -> selectable + name
            else -> selectable
        }
        return BtCodecInfo(name, mode, supported, local, sampleRate, bits)
    }

    /** SAMPLE_RATE_*: 1 = 44100, 2 = 48000, 4 = 88200, 8 = 96000, 16 = 176400, 32 = 192000. Несколько битов сразу: частота не определена. */
    private fun btSampleRateOf(mask: Int?): Int? = when (mask) {
        1 -> 44100
        2 -> 48000
        4 -> 88200
        8 -> 96000
        16 -> 176400
        32 -> 192000
        else -> null
    }

    /** BITS_PER_SAMPLE_*: 1 = 16, 2 = 24, 4 = 32. Несколько битов сразу: разрядность не определена. */
    private fun btBitsOf(mask: Int?): Int? = when (mask) {
        1 -> 16
        2 -> 24
        4 -> 32
        else -> null
    }

    private fun ldacMode(v: Long?): String? = when (v) {
        1000L -> "990 kbps"
        1001L -> "660 kbps"
        1002L -> "330 kbps"
        1003L, 0L -> "Adaptive"
        else -> null
    }

    private fun mapCodec(raw: String, type: Int): String? = mapBtCodec(raw, type)

    fun refresh(forceRestart: Boolean) {
        detectRoute()
        val prof = HiRes.profile(out)
        sink.depth = prof.depth
        sink.safetyLimiter = !prof.perfect
        sink.gainDb = prof.gainActiveDb
        sink.rgGainDb = rgComputeDb(prof)
        // Bit-Perfect (USB через микшер): Direct32AudioSink в тракт не вмешивается.
        direct?.requestDirect = prof.depth == HrDepth.PCM32 && !prof.perfect
        bufferMs = HiRes.bufferMs
        sink.ditherMode = ditherFor(prof)
        pushPeq()
        direct?.outputDevice = dev
        syncPreferredDevice()
        HiRes.caps = queryCaps(dev)
        syncSpeakerInfo()
        readBtCodec()

        var changed = false
        val target = planTarget(prof)
        if (resampler != null) {
            if (eff(lastTarget) != eff(target)) changed = true
            lastTarget = target
            resampler.targetRate = target
            // Алгоритм и срез: перезапуск нужен, только если ресемплер реально работает (target > 0).
            val newMode = HiRes.resamplerMode
            val rsLive = target > 0 && target != fileRate
            if (resampler.mode != newMode) {
                val wasActive = rsLive && resampler.mode != ResamplerMode.OBOE
                val nowActive = rsLive && newMode != ResamplerMode.OBOE
                resampler.mode = newMode
                // Перезапуск нужен, если процессор работал до смены или начнёт работать после неё.
                if (wasActive || nowActive) changed = true
            }
            if (abs(resampler.cutoffRatio - HiRes.resamplerCutoff) > 1e-4f) {
                resampler.cutoffRatio = HiRes.resamplerCutoff
                // Oboe срез не использует. SW/SOX: таблица подменяется на лету без сброса потока.
                // Если подменить нельзя, новый срез применится при следующей настройке процессора: принудительного перезапуска нет.
                if (rsLive && resampler.mode != ResamplerMode.OBOE) resampler.retuneCutoff(HiRes.resamplerCutoff)
            }
        }

        val mixChanged = if (out == HrOut.USB && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            applyMixer(prof)
        } else {
            clearMixer()
        }
        if (mixChanged) changed = true

        // Crossfeed только для наушников (AUX и Bluetooth). Смена состояния требует перенастройки цепочки.
        if (crossfeed != null) {
            val cfOn = HiRes.crossfeed && (out == HrOut.AUX || out == HrOut.BT)
            if (crossfeed.enabled != cfOn) {
                crossfeed.enabled = cfOn
                changed = true
                // Перезапуск настроит sink заново: до этого момента isActive у процессора ещё старый.
                if (canRestart()) cfPending = true
            }
        }

        publish()
        if (forceRestart || changed) restart()
    }

    /**
     * Передаёт PEQ текущие настройки. В Bit-Perfect (perfect) PEQ строго выключается; сама цепочка в этом режиме
     * к тому же обходится целиком (FloatChainAudioSink.bypass). Перезапуск плеера не нужен: процессор принимает
     * Float 32 всегда и плавно меняет параметры на лету.
     */
    fun peqChanged() {
        if (peq == null) return
        pushPeq()
        // Правка полос идёт потоком событий: тракт пересобирается, только когда поменялось то, что он показывает.
        if (peqKeyNow() != peqKey) publish()
    }

    private fun pushPeq() {
        val p = peq ?: return
        val on = !HiRes.profile(out).perfect && !HiRes.profile(out).noEq && HiRes.peqEnabled
        p.setBands(on, HiRes.peqBands, HiRes.peqPreampDb)
    }

    /** Число полос, которые реально меняют звук (как в процессоре: включена и |усиление| > 0,05 дБ). */
    private fun peqBandsActive(): Int = HiRes.peqBands.count { it.enabled && !it.gainDb.isNaN() && abs(it.gainDb) > 0.05f }

    /** PEQ включён и его пропускает цепочка приложения (не Bit-Perfect и не обход после сбоя). */
    private fun peqLive(prof: HrProfile): Boolean =
        peq != null && HiRes.peqEnabled && !prof.perfect && !prof.noEq && chain?.bypass != true

    private fun peqKeyNow(): Int = if (peqLive(HiRes.profile(out))) 1 + peqBandsActive() else 0

    /** Результат для эквалайзера наушников привязан к конкретному состоянию FxState: считается один раз, а не на каждый буфер. */
    private class HpBoost(val state: FxState, val db: Double)

    @Volatile
    private var hpBoostCache: HpBoost? = null

    /**
     * Подъём эквалайзера наушников в дБ после его собственного запаса (-headroomDb): процессор уже сам опускает уровень на половину пика.
     * Ноль, если режим не действует. Зовётся и с аудио-потока.
     */
    private fun hpBoostDb(pr: HrProfile): Double {
        if (pr.perfect || pr.noEq || chain?.bypass == true) return 0.0
        val st = AudioFx.state
        if (!st.hpLive) return 0.0
        val c = hpBoostCache
        if (c != null && c.state === st) return c.db
        val d = (-HeadphoneEq.headroomDb(st)).let { if (it.isNaN() || it < 0.0) 0.0 else it }
        hpBoostCache = HpBoost(st, d)
        return d
    }

    /** PEQ реально поднимает уровень: лучшая включённая полоса (не ниже 0 дБ) плюс предусилитель, в дБ (ноль, если подъёма нет). Зовётся и с аудио-потока. */
    private fun peqBoostDb(pr: HrProfile): Double {
        if (!peqLive(pr)) return 0.0
        var top = 0f
        for (b in HiRes.peqBands) {
            if (b.enabled && !b.gainDb.isNaN() && b.gainDb > top) top = b.gainDb
        }
        val pre = HiRes.peqPreampDb.let { if (it.isNaN()) 0f else it }
        return (top + pre).toDouble().let { if (it < 0.0) 0.0 else it }
    }

    /**
     * Нужное ослабление в дБ для «Без DVC»: сумма подъёмов цепочки (PEQ и эквалайзер наушников идут друг за другом), не больше 6 дБ.
     * Подъём ниже BOOST_EPS_DB не считается. В Hi-Res режиме обычный эквалайзер и тон на DSP не влияют (FxEngine там не запускается).
     */
    private fun eqBoostDb(pr: HrProfile): Double {
        val d = peqBoostDb(pr) + hpBoostDb(pr)
        return if (d > BOOST_EPS_DB) d.coerceAtMost(6.0) else 0.0
    }

    /** Есть ли в цепочке подъём, ради которого нужен защитный запас. */
    private fun eqBoostNow(pr: HrProfile): Boolean = eqBoostDb(pr) > 0.0

    /**
     * USB ЦАП найден: закрепляем его у плеера (AudioTrack идёт именно в него), иначе при смене маршрута снимаем закрепление.
     * Закрепляется только USB: для Bluetooth и остальных выходов решает система.
     */
    private fun syncPreferredDevice() {
        val want = if (out == HrOut.USB) dev else null
        if (want?.id == prefDev?.id) return
        try {
            player.setPreferredAudioDevice(want)
            prefDev = want
        } catch (t: Throwable) {
        }
    }

    /**
     * Частоты встроенного динамика по ответу системы: AudioDeviceInfo.getSampleRates() не выше частоты системного
     * микшера (PROPERTY_OUTPUT_SAMPLE_RATE). Пустой ответ значит «система ничего не сообщила»: тогда стандарт, 48 кГц.
     * Возвращает (список частот, частота микшера, только программные частоты).
     */
    private fun speakerInfo(): Triple<List<Int>, Int, List<Int>> {
        val mixer = try {
            am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull()?.takeIf { it in MIN_RATE..MAX_RATE }
        } catch (t: Throwable) {
            null
        } ?: 48000
        var reported = emptyList<Int>()
        try {
            val sp = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            if (sp != null) reported = sp.sampleRates.toList()
        } catch (t: Throwable) {
        }
        // Прямой путь проверяется только когда звук идёт в динамик: ответ системы относится к текущему маршруту.
        val soft = if (resampler != null) SPEAKER_SOFT_RATES else emptyList()
        val rates = speakerSelectableRates(reported, mixer, soft) { r ->
            out == HrOut.SPEAKER &&
                (probeFormat(r, AudioFormat.ENCODING_PCM_16BIT) || PROBE_ENCS.any { probeFormat(r, it) })
        }
        val softOnly = soft.filter { it > mixer && it !in reported }
        return Triple(rates, mixer, softOnly)
    }

    /**
     * Публикует частоты динамика и сбрасывает в профиле динамика частоту, которой нет в списке.
     * 96 и 192 кГц входят в список, пока есть ресемплер, поэтому выбор пользователя не уходит обратно на 48 кГц.
     */
    private fun syncSpeakerInfo() {
        val (rates, mixer, softOnly) = speakerInfo()
        if (HiRes.speakerRates != rates) HiRes.speakerRates = rates
        if (HiRes.speakerHwRate != mixer) HiRes.speakerHwRate = mixer
        if (HiRes.speakerSoftRates != softOnly) HiRes.speakerSoftRates = softOnly
        val sp = HiRes.profile(HrOut.SPEAKER)
        // На другом выходе прямой путь динамика не проверить, поэтому выбор пользователя не трогаем.
        if (out != HrOut.SPEAKER) return
        val safe = speakerFallbackRate(sp.rate, rates)
        if (safe != sp.rate) HiRes.update(HrOut.SPEAKER, refresh = false) { it.copy(rate = safe) }
    }

    /** Целевая частота имеет смысл, только если она отличается от частоты файла (вверх или вниз). */
    private fun eff(t: Int): Int = if (t > 0 && t != fileRate) t else 0

    /** Частота для ресемплера: только если выход сам подтвердил её, и не в bit-perfect. */
    private fun planTarget(prof: HrProfile): Int = planTargetFor(prof, fileRate)

    private fun planTargetFor(prof: HrProfile, fr: Int): Int {
        val t = planResampleTarget(prof, fr, HiRes.caps.rates, resampler != null)
        if (t <= 0) return t
        // Безопасная частота: если AudioTrack отклонит t, спускаемся по лестнице 384 -> 192 -> 96 -> 48 кГц.
        val enc = if (prof.depth == HrDepth.PCM32 && !prof.perfect) AudioFormat.ENCODING_PCM_32BIT else AudioFormat.ENCODING_PCM_FLOAT
        return direct?.safeRate(t, 2, enc) ?: t
    }

    /** Система отклонила частоту AudioTrack: переводим профиль на безопасную частоту (плеер перезапустится сам). */
    private fun rateRejected(fb: Int) {
        if (HiRes.profile(out).rate > fb) HiRes.update(out) { it.copy(rate = fb) }
    }

    /**
     * Вызывается потоком плеера из FloatChainAudioSink.configure() до настройки цепочки: частота нового файла уже известна,
     * целевая частота ресемплера ставится сразу. lastTarget совпадает с ней, поэтому следующий onFormat() -> refresh()
     * не видит изменения и не делает лишний stop()/prepare() (gapless не рвётся). Только простые присваивания, без выделения памяти.
     */
    private fun onSourceRateEarly(rate: Int) {
        val rs = resampler ?: return
        if (rate <= 0) return
        val t = planTargetFor(HiRes.profile(out), rate)
        lastTarget = t
        rs.targetRate = t
    }

    /** Остановка и повторная подготовка: позиция и очередь сохраняются, формат применяется заново. */
    private fun canRestart(): Boolean =
        player.mediaItemCount > 0 && player.playbackState != androidx.media3.common.Player.STATE_IDLE

    private fun restart() {
        if (!canRestart()) return
        val play = player.playWhenReady
        player.stop()
        player.prepare()
        player.playWhenReady = play
    }

    private fun detectRoute() {
        var routed: AudioDeviceInfo? = null
        var byApi = false
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                val aa = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                routed = am.getAudioDevicesForAttributes(aa).firstOrNull()
                byApi = routed != null
            } catch (t: Throwable) {
            }
        }
        routeEstimated = !byApi
        if (routed == null) {
            val all = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            routed = all.lastOrNull { isUsb(it.type) } ?: all.lastOrNull { isBt(it.type) }
                ?: all.lastOrNull { isAux(it.type) }
        }
        dev = routed
        out = when {
            routed == null -> HrOut.SPEAKER
            isUsb(routed.type) -> HrOut.USB
            isBt(routed.type) -> HrOut.BT
            isAux(routed.type) -> HrOut.AUX
            routed.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> HrOut.SPEAKER
            else -> HrOut.OTHER
        }
    }

    /**
     * Реальные возможности выхода, только по ответу системы: AudioDeviceInfo (sampleRates, encodings, audioProfiles на Android 12+),
     * getSupportedMixerAttributes() для USB на Android 14+, getDirectPlaybackSupport() / isDirectPlaybackSupported() для остальных.
     * AudioTrack.getMinBufferSize() не используется: он проверяет только программный микшер и обещает любые частоты.
     * Встроенный динамик: только подтверждённые частоты, если пусто, то 48 кГц. Bluetooth: до 96 кГц.
     * USB: дополнительно дескрипторы ЦАП (UsbDacDetector), до 768 кГц.
     */
    private fun queryCaps(d: AudioDeviceInfo?): HrCaps {
        val rates = sortedSetOf<Int>()
        val encs = linkedSetOf<Int>()
        var perfect = false
        val usb = d != null && isUsb(d.type)
        val bt = d != null && isBt(d.type)
        val speaker = d == null || d.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
            d.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        if (d != null) {
            try {
                for (r in d.sampleRates) if (r in MIN_RATE..MAX_RATE) rates.add(r)
            } catch (t: Throwable) {
            }
            try {
                for (e in d.encodings) cEnc(e)?.let { encs.add(it) }
            } catch (t: Throwable) {
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    for (ap in d.audioProfiles) {
                        val ce = cEnc(ap.format) ?: continue
                        encs.add(ce)
                        for (r in ap.sampleRates) if (r in MIN_RATE..MAX_RATE) rates.add(r)
                    }
                } catch (t: Throwable) {
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && usb) {
                try {
                    for (m in am.getSupportedMixerAttributes(d)) {
                        val r = m.format.sampleRate
                        if (r in MIN_RATE..MAX_RATE) rates.add(r)
                        cEnc(m.format.encoding)?.let { encs.add(it) }
                        if (m.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT) perfect = true
                    }
                } catch (t: Throwable) {
                }
            }
        }
        if (!usb) {
            // Микшер Android всегда принимает 16 бит на 44,1 и 48 кГц.
            encs.add(C.ENCODING_PCM_16BIT)
            rates.add(44100)
            rates.add(48000)
            if (!speaker) {
                // Проводной выход и Bluetooth: прямую поддержку подтверждает система, а не размер буфера.
                for (r in PROBE_RATES) {
                    if (bt && r > BT_MAX_RATE) continue
                    if (PROBE_ENCS.any { probeFormat(r, it) }) rates.add(r)
                }
                for (e in PROBE_ENCS) {
                    val ok = probeFormat(48000, e) || (bt && probeFormat(BT_MAX_RATE, e))
                    if (ok) cEnc(e)?.let { encs.add(it) }
                }
            }
        }
        if (usb && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // USB без ответа дескрипторов (Android 13): добавляем только то, что система подтвердила через getDirectPlaybackSupport.
            for (r in PROBE_RATES) {
                if (PROBE_ENCS.any { probeFormat(r, it) }) rates.add(r)
            }
            for (e in PROBE_ENCS) {
                if (PROBE_RATES.any { probeFormat(it, e) }) cEnc(e)?.let { encs.add(it) }
            }
            encs.add(C.ENCODING_PCM_16BIT)
        }
        if (speaker) {
            // Встроенный динамик: только подтверждённые частоты.
            rates.clear()
            rates.addAll(speakerInfo().first)
        }
        if (bt) rates.removeAll { it > BT_MAX_RATE }
        if (usb && d != null) {
            readDacRates(d)
            return HrCaps(usbRatesOf(rates, dacRates), perfect, encs.sortedBy { encRank(androidEnc(it)) })
        }
        dacKey = null
        dacRates = emptyList()
        return HrCaps(rates.toList(), perfect, encs.sortedBy { encRank(androidEnc(it)) })
    }

    /**
     * Читает частоты ЦАП в фоне и обновляет возможности, когда ответ готов. Интерфейс не захватывается
     * (allowClaim = false), чтобы не прерывать звук: у части UAC 2.0 ЦАП частоты тогда останутся неизвестны.
     */
    private fun readDacRates(d: AudioDeviceInfo) {
        try {
            val detector = UsbDacDetector(ctx.applicationContext)
            val devices = detector.audioDevices()
            val name = d.productName?.toString().orEmpty()
            val usbDevice = devices.firstOrNull { u ->
                val p = u.productName.orEmpty()
                p.isNotBlank() && name.contains(p, ignoreCase = true)
            } ?: devices.singleOrNull() ?: return
            val key = usbDevice.deviceName
            if (key == dacKey) return
            dacKey = key
            dacRates = emptyList()
            usbIo.execute {
                val rates = try {
                    detector.detect(usbDevice, allowClaim = false)?.sampleRates.orEmpty()
                } catch (t: Throwable) {
                    emptyList()
                }
                ui.post {
                    if (released || dacKey != key) return@post
                    if (rates.isEmpty()) {
                        // Нет разрешения или ответа: повторим при следующем обновлении.
                        dacKey = null
                    } else {
                        dacRates = rates
                        refresh(false)
                    }
                }
            }
        } catch (t: Throwable) {
            dacKey = null
        }
    }

    /** true, если система подтверждает прямое воспроизведение пары частота/кодировка (стерео). Иначе false. */
    private fun probeFormat(rate: Int, enc: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return try {
            val f = AudioFormat.Builder()
                .setSampleRate(rate)
                .setEncoding(enc)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                AudioManager.getDirectPlaybackSupport(f, mixerAttrs()) != AudioManager.DIRECT_PLAYBACK_NOT_SUPPORTED
            } else {
                AudioTrack.isDirectPlaybackSupported(f, mixerAttrs())
            }
        } catch (t: Throwable) {
            false
        }
    }

    private fun cEnc(e: Int): Int? = when (e) {
        AudioFormat.ENCODING_PCM_16BIT -> C.ENCODING_PCM_16BIT
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> C.ENCODING_PCM_24BIT
        AudioFormat.ENCODING_PCM_32BIT -> C.ENCODING_PCM_32BIT
        AudioFormat.ENCODING_PCM_FLOAT -> C.ENCODING_PCM_FLOAT
        else -> null
    }

    private fun intRank(e: Int): Int = when (e) {
        AudioFormat.ENCODING_PCM_32BIT -> 3
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 2
        AudioFormat.ENCODING_PCM_16BIT -> 1
        else -> 0
    }

    private fun encRank(e: Int): Int = when (e) {
        AudioFormat.ENCODING_PCM_FLOAT -> 4
        AudioFormat.ENCODING_PCM_32BIT -> 3
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 2
        AudioFormat.ENCODING_PCM_16BIT -> 1
        else -> 0
    }

    private fun androidEnc(c: Int): Int = when (c) {
        C.ENCODING_PCM_FLOAT -> AudioFormat.ENCODING_PCM_FLOAT
        C.ENCODING_PCM_32BIT -> AudioFormat.ENCODING_PCM_32BIT
        C.ENCODING_PCM_24BIT -> AudioFormat.ENCODING_PCM_24BIT_PACKED
        else -> AudioFormat.ENCODING_PCM_16BIT
    }

    private fun mixerAttrs(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    /** true, если настройки микшера поменялись и плееру нужно перезапустить поток. */
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun applyMixer(prof: HrProfile): Boolean {
        val d = dev ?: return clearMixer()
        if (mixerOff) return clearMixer()
        val supported: List<AudioMixerAttributes> = try {
            am.getSupportedMixerAttributes(d)
        } catch (t: Throwable) {
            emptyList()
        }
        if (supported.isEmpty() || fileRate <= 0) return clearMixer()

        // Если ресемплер включён, поток уже идёт в Float 32 на целевой частоте: микшер просим о том же.
        val rate = when {
            prof.perfect -> fileRate
            lastTarget > 0 && lastTarget != fileRate -> lastTarget
            resampler == null && prof.rate > 0 -> prof.rate
            else -> fileRate
        }
        val enc = androidEnc(if (!prof.perfect && lastTarget > 0 && lastTarget != fileRate) C.ENCODING_PCM_FLOAT else streamEnc)
        var pick: AudioMixerAttributes? = null
        if (prof.perfect) {
            // ЦАПы отдают BIT_PERFECT для целых форматов, а не для float: ищем целочисленную кодировку на нужной частоте.
            val bp = supported.filter {
                it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT && it.format.sampleRate == rate
            }
            val want = when (prof.depth) {
                HrDepth.PCM16 -> AudioFormat.ENCODING_PCM_16BIT
                HrDepth.PCM24 -> AudioFormat.ENCODING_PCM_24BIT_PACKED
                HrDepth.PCM32 -> AudioFormat.ENCODING_PCM_32BIT
                // Как в файле: берём точную разрядность исходника (16 / 24 / 32), float в Bit-Perfect не нужен.
                else -> when (sink.sourceEnc) {
                    C.ENCODING_PCM_16BIT -> AudioFormat.ENCODING_PCM_16BIT
                    C.ENCODING_PCM_24BIT -> AudioFormat.ENCODING_PCM_24BIT_PACKED
                    C.ENCODING_PCM_32BIT -> AudioFormat.ENCODING_PCM_32BIT
                    else -> AudioFormat.ENCODING_INVALID
                }
            }
            pick = bp.firstOrNull { it.format.encoding == want }
                ?: bp.filter { intRank(it.format.encoding) > 0 }.maxByOrNull { intRank(it.format.encoding) }
                ?: bp.firstOrNull { it.format.encoding == enc }
            // Выход HiResAudioSink подгоняем под найденный целый формат (в профиле глубина не меняется).
            val bd = when (pick?.format?.encoding) {
                AudioFormat.ENCODING_PCM_16BIT -> HrDepth.PCM16
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> HrDepth.PCM24
                AudioFormat.ENCODING_PCM_32BIT -> HrDepth.PCM32
                else -> null
            }
            if (bd != null) sink.depth = bd
        }
        if (pick == null) {
            pick = supported
                .filter { it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_DEFAULT && it.format.sampleRate == rate }
                .maxByOrNull { encRank(it.format.encoding) }
        }
        if (pick == null) return clearMixer()

        val key = "${d.id}|${pick.format.sampleRate}|${pick.format.encoding}|${pick.mixerBehavior}"
        if (key == mixKey && mixedDev?.id == d.id) return false
        val ok = try {
            am.setPreferredMixerAttributes(mixerAttrs(), d, pick)
        } catch (t: Throwable) {
            false
        }
        if (!ok) return clearMixer()
        mixedDev = d
        mixKey = key
        mixRate = pick.format.sampleRate
        mixPick = pick
        mixerWantsBp = pick.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT
        bitPerfect = mixerWantsBp && mixerConfirmed(d, pick)
        return true
    }

    /** Система реально держит запрошенные параметры микшера (getPreferredMixerAttributes), а не откатилась на обычный микшер. */
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun mixerConfirmed(d: AudioDeviceInfo, want: AudioMixerAttributes): Boolean {
        val cur = try {
            am.getPreferredMixerAttributes(mixerAttrs(), d)
        } catch (t: Throwable) {
            null
        } ?: return false
        return cur.mixerBehavior == want.mixerBehavior &&
            cur.format.sampleRate == want.format.sampleRate &&
            cur.format.encoding == want.format.encoding
    }

    /** Повторная проверка уже после старта воспроизведения. true, если подтверждение изменилось. */
    private fun recheckMixer(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        val d = mixedDev ?: return false
        val p = mixPick ?: return false
        if (!mixerWantsBp) return false
        val ok = mixerConfirmed(d, p)
        if (ok == bitPerfect) return false
        bitPerfect = ok
        return true
    }

    /** true, если до этого что-то было выставлено и теперь снято. */
    private fun clearMixer(): Boolean {
        val d = mixedDev
        mixedDev = null
        mixKey = ""
        mixRate = 0
        bitPerfect = false
        mixPick = null
        mixerWantsBp = false
        if (d == null) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                am.clearPreferredMixerAttributes(mixerAttrs(), d)
            } catch (t: Throwable) {
            }
        }
        return true
    }

    private fun outOf(d: AudioDeviceInfo): HrOut = when {
        isUsb(d.type) -> HrOut.USB
        isBt(d.type) -> HrOut.BT
        isAux(d.type) -> HrOut.AUX
        d.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> HrOut.SPEAKER
        else -> HrOut.OTHER
    }

    private fun deviceLabel(d: AudioDeviceInfo): String {
        val n = d.productName?.toString().orEmpty().trim()
        val t = outOf(d).title
        return if (n.isEmpty() || n.equals("null", true)) t else "$t · $n"
    }

    /**
     * Реальные значения открытого AudioTrack. Прямой 32-битный трек читается у самого AudioTrack (Direct32AudioSink.telemetry),
     * обычный путь берёт конфигурацию, о которой сообщил ExoPlayer; устройство для него берётся из маршрута AudioManager.
     */
    private fun measure(): HrActual {
        // Аппаратная частота, когда сам трек её не сообщает: зависит только от маршрута.
        val routeHwRate = when (out) {
            HrOut.SPEAKER -> HiRes.speakerHwRate
            HrOut.USB -> if (mixRate > 0) mixRate else 0
            else -> 0
        }
        val routeHwSource = when (out) {
            HrOut.SPEAKER -> "property"
            HrOut.USB -> if (mixRate > 0) "mixRate" else ""
            else -> ""
        }
        val t = if (directOn) direct?.telemetry() else null
        if (t != null && t.sampleRate > 0) {
            val rd = t.routedDevice
            return HrActual(
                sampleRate = t.sampleRate,
                encoding = cEnc(t.audioFormat) ?: C.ENCODING_INVALID,
                bufferFrames = t.bufferFrames,
                routedDevice = rd?.let { deviceLabel(it) } ?: "",
                routedMeasured = rd != null,
                underruns = t.underruns,
                source = "AudioTrack (прямой 32 бит)",
                fromTrack = true,
                hwRate = routeHwRate,
                hwSource = routeHwSource
            )
        }
        // Direct32 активен, но не измерен: чужие данные (AAudio, старый exoTrack) за открытый поток не выдаются.
        if (directOn) return HrActual(hwRate = routeHwRate, hwSource = routeHwSource)
        val at = aaudio?.telemetry()
        if (at != null && at.sampleRate > 0) {
            return HrActual(
                sampleRate = at.sampleRate,
                encoding = cEnc(at.format) ?: C.ENCODING_INVALID,
                bufferFrames = at.bufferFrames,
                routedDevice = dev?.let { deviceLabel(it) } ?: "",
                routedMeasured = false,
                underruns = at.xruns,
                source = if (at.exclusive) "AAudio (exclusive)" else "AAudio (shared)",
                fromTrack = true,
                hwRate = if (at.hwRate > 0) at.hwRate else routeHwRate,
                hwSource = if (at.hwRate > 0) "AAudio API34" else routeHwSource
            )
        }
        val c = exoTrack ?: return HrActual()
        val bps = when (c.enc) {
            AudioFormat.ENCODING_PCM_16BIT -> 2
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
            AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT -> 4
            else -> 0
        }
        val chs = Integer.bitCount(c.channelMask)
        val frames = if (bps > 0 && chs > 0) c.bytes / (bps * chs) else 0
        return HrActual(
            sampleRate = c.rate,
            encoding = cEnc(c.enc) ?: C.ENCODING_INVALID,
            bufferFrames = frames,
            routedDevice = dev?.let { deviceLabel(it) } ?: "",
            routedMeasured = false,
            underruns = exoUnderruns,
            source = "AudioTrack (ExoPlayer)",
            hwRate = routeHwRate,
            hwSource = routeHwSource
        )
    }

    private fun bufferMsOf(a: HrActual): Int =
        if (a.sampleRate > 0 && a.bufferFrames > 0) (a.bufferFrames.toLong() * 1000L / a.sampleRate).toInt() else 0

    private var lastRateLog = ""

    private fun publish() {
        HiRes.route = out
        val name = dev?.productName?.toString().orEmpty().trim()
        val routeText = if (name.isEmpty() || name.equals("null", true)) out.title else "${out.title} · $name"
        val prof = HiRes.profile(out)

        // Реальный формат потока: если ресемплер активен, поток идёт в Float 32 на целевой частоте.
        val resOn = lastTarget > 0 && lastTarget != fileRate && resampler?.isActive == true
        val direct32 = directOn && prof.depth == HrDepth.PCM32
        val rate = if (direct32 && directRate > 0) directRate else if (resOn) lastTarget else fileRate
        val enc = if (direct32) C.ENCODING_PCM_32BIT else if (resOn) C.ENCODING_PCM_FLOAT else streamEnc

        fun formatText(r: Int): String {
            var s = "${encDetail(enc)} · ${hzLabel(r)}"
            if (resOn) s += " · из ${hzLabel(fileRate)}"
            when (prof.depth) {
                HrDepth.PCM24 -> s += " · данные 24 бит"
                HrDepth.PCM32 -> if (!direct32) s += " · данные 32 бит"
                else -> {}
            }
            return s
        }
        val hasFormat = rate > 0 && enc != C.ENCODING_INVALID
        val requested = if (hasFormat) formatText(rate) else "Нажмите play, чтобы увидеть формат"

        // Три разные частоты: PCM приложения (pcmRate), открытый поток (openedRate) и аппаратура (shownHwRate).
        val actual = measure()
        val pcmRate = if (hasFormat) rate else 0
        val openedRate = if (actual.sampleRate > 0) actual.sampleRate else 0

        // Динамик: на выходе работает микшер на своей частоте, поэтому запрошенные 192 кГц / 32 бит не выдаются за реальный выход.
        val speakerOut = out == HrOut.SPEAKER
        val hwRate = HiRes.speakerHwRate
        val shownHwRate = if (actual.hwRate > 0) actual.hwRate else if (speakerOut) hwRate else 0
        // При actual.hwRate = 0 для динамика берётся speakerHwRate (значение, сообщённое системой).
        val hwSrc = if (actual.hwRate > 0) actual.hwSource else "property"
        val hwSuffix = when (hwSrc) {
            "AAudio API34" -> " (AAudio API 34+)"
            "property" -> ""
            "mixRate" -> " (USB mixer)"
            else -> null
        }
        val hardware = if (shownHwRate > 0 && hwSuffix != null) {
            "Аппаратура: ${hzLabel(shownHwRate)}$hwSuffix"
        } else ""
        val stream = if (!hasFormat) {
            requested
        } else if (speakerOut) {
            (if (direct32) "${encDetail(enc)} · " else "") +
                (if (openedRate > 0) "открыто ${hzLabel(openedRate)}" else "открытая частота не получена")
        } else if (openedRate > 0) {
            formatText(openedRate)
        } else {
            "${formatText(rate)} · открытая частота не получена"
        }

        "route=$out source=$fileRate req=${prof.rate} plan=$lastTarget stream=$rate opened=$openedRate actual=${actual.sampleRate} hw=${actual.hwRate} hwSrc=${actual.hwSource} hal=${aaudio?.telemetry()?.hwRate ?: 0} enc=${actual.encoding} src=${actual.source}".let { if (it != lastRateLog) { lastRateLog = it; android.util.Log.i("HiResRate", it) } }
        val bpReal = bitPerfectNow(actual)
        val nativeOpen = !directOn && (aaudio?.telemetry()?.sampleRate ?: 0) > 0

        var mode = when {
            out == HrOut.USB && bitPerfect && !bpReal ->
                "USB: режим bit-perfect у микшера выставлен, но открытый поток с ним не совпадает. Это не bit-perfect."
            out == HrOut.USB && bpReal -> "Bit-perfect: звук идёт в ЦАП без изменений. Громкость — кнопками ЦАПа или телефона на максимум."
            out == HrOut.USB && mixedDev != null && mixRate != rate -> "USB: система пересчитывает ${hzLabel(rate)} в ${hzLabel(mixRate)}."
            out == HrOut.USB && mixedDev != null && prof.perfect -> "USB: для этого формата ЦАП не предлагает bit-perfect, звук идёт через микшер Android."
            out == HrOut.USB && mixedDev != null -> "USB: ЦАП работает на частоте потока, ${hzLabel(mixRate)}."
            out == HrOut.USB -> "USB: ЦАП или прошивка не дали выбрать формат, его выбирает система."
            out == HrOut.BT -> "Bluetooth: кодек и частоту выбирает система, приложение отдаёт ей PCM поток."
            else -> "Звук идёт через микшер Android."
        }
        if (speakerOut && rate > hwRate) {
            mode += " Динамик работает на ${hzLabel(hwRate)}: поток ${hzLabel(rate)} будет приведён к этой частоте."
        }
        if (prof.depth == HrDepth.PCM32 && !prof.perfect && !nativeOpen && fileRate > 0) {
            mode += if (direct32) {
                " AudioTrack открыт напрямую: 32 бит int (Q.31), системный Spatializer для потока запрещён."
            } else {
                " 32 бит int напрямую открыть не удалось, звук идёт через Float 32."
            }
        }
        if (resOn) {
            // Если Oboe недоступен, процессор сам работает на фильтре SW.
            val rn = if (resampler?.isNativeOboe == true) {
                "Ресемплер Oboe (Best)"
            } else {
                "Ресемплер " + (if (HiRes.resamplerMode == ResamplerMode.OBOE) ResamplerMode.SW else HiRes.resamplerMode).label
            }
            mode = "$rn: ${hzLabel(fileRate)} → ${hzLabel(lastTarget)}. $mode"
        }
        val g = prof.gainActiveDb
        if (g > 0f) {
            mode += " Усиление +" + String.format(Locale.forLanguageTag("ru"), "%.1f", g) + " дБ, лимитер -0.5 dBFS."
        }
        val rgDb = sink.rgGainDb
        if (rgDb != 0f && !prof.perfect) {
            mode += " ReplayGain " + String.format(Locale.forLanguageTag("ru"), "%+.1f", rgDb) + " дБ."
        }
        if (!prof.perfect && !prof.dvcActive && sink.headroomOn()) {
            mode += " Запас -6 дБ (режим «Без DVC»)."
        }
        if (prof.dvcActive) {
            mode += " DVC: громкость ведёт приложение, 64-бит конвейер, True Peak лимитер -0.3 dBFS."
        }
        val key = peqKeyNow()
        peqKey = key
        val cfOn = crossfeedWanted()
        HiRes.status = compose(
            HrStatus(
                route = routeText,
                stream = stream,
                requested = requested,
                hardware = hardware,
                pcmRate = pcmRate,
                openedRate = openedRate,
                hwRate = shownHwRate,
                actual = actual,
                mixerBitPerfect = bpReal,
                mode = mode,
                file = sourceInfo,
                underruns = actual.underruns,
                actualBufferMs = bufferMsOf(actual),
                streamKnown = rate > 0 && enc != C.ENCODING_INVALID,
                fileRate = fileRate,
                sourceEnc = decoderEnc(),
                chainEnc = sink.sourceEnc,
                resamplerActive = resOn,
                sourceRate = fileRate,
                targetRate = if (resOn) lastTarget else 0,
                peqActive = key > 0,
                crossfeedActive = cfOn && !prof.perfect && chain?.bypass != true &&
                    (cfPending || crossfeed?.isActive == true),
                ditherActive = !prof.perfect && sink.ditherActiveNow()
            ),
            prof,
            rate
        )
    }

    /** Обновляет только счётчики диагностики и пересобирает тракт: форматы и маршрут не трогает. */
    private fun refreshStats() {
        val a = measure()
        val b = bufferMsOf(a)
        val st = HiRes.status
        val mixFlip = recheckMixer()
        if (mixFlip || st.actual != a) {
            publish()
            return
        }
        if (st.engineState != engineStateNow() || st.actual != a || st.underruns != a.underruns || st.actualBufferMs != b) {
            val n = st.copy(actual = a, underruns = a.underruns, actualBufferMs = b)
            val prof = HiRes.profile(out)
            val rate = if (n.resamplerActive) n.targetRate else n.fileRate
            HiRes.status = compose(n, prof, rate)
        }
    }

    /** Crossfeed включён пользователем и текущий выход это наушники (AUX или Bluetooth). */
    private fun crossfeedWanted(): Boolean = HiRes.crossfeed && (out == HrOut.AUX || out == HrOut.BT)

    /**
     * Кодировка на выходе декодера. HiResAudioSink видит поток уже после FloatChainAudioSink: когда цепочка работает,
     * туда приходит Float 32 независимо от того, что отдал декодер. Поэтому точное значение известно, если sink получил не float
     * (цепочка ничего не меняла), либо цепочка в обходе, либо вход рендерера raw PCM. Иначе C.ENCODING_INVALID.
     */
    private fun decoderEnc(): Int {
        val se = sink.sourceEnc
        if (se == C.ENCODING_INVALID) return C.ENCODING_INVALID
        if (se != C.ENCODING_PCM_FLOAT) return se
        if (chain?.bypass == true) return se
        return inputRawEnc
    }

    private fun pcmText(enc: Int): String = when (enc) {
        C.ENCODING_PCM_16BIT, C.ENCODING_PCM_24BIT, C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> "PCM " + encLabel(enc)
        else -> ""
    }

    private fun ditherModeName(m: Int): String = when (m) {
        1 -> "RPDF"
        2 -> "TPDF"
        3 -> "Shibata"
        4 -> "A-Weighted"
        else -> "Выкл"
    }

    private fun db1(v: Float): String = String.format(Locale.forLanguageTag("ru"), "%+.1f", v) + " дБ"

    /**
     * Собирает тракт из 7 слоёв: файл, декодер, DSP, ресемплер, усиление и квантование, AudioTrack приложения, система и устройство.
     * Порядок совпадает с реальной цепочкой: процессоры FloatChainAudioSink (баланс, эквалайзер, PEQ, Crossfeed, DVC, ресемплер)
     * идут до HiResAudioSink (усиление, лимитер, квантование), затем AudioTrack, микшер Android и устройство.
     * Каждый факт несёт статус надёжности [HrConf]. Работает в потоке движка, интерфейс только рисует результат.
     */
    private fun compose(st: HrStatus, prof: HrProfile, streamRate: Int): HrStatus {
        val playing = st.streamKnown
        val perfect = prof.perfect
        val chainFault = playing && !perfect && chain?.bypass == true
        val fx = AudioFx.state
        val layers = ArrayList<HrLayer>(7)

        // 1. Файл
        layers += HrLayer(
            "Файл", playing,
            listOf(
                if (st.file.isNotBlank()) HrFact("Формат файла", st.file, HrConf.API)
                else HrFact("Формат файла", "—", HrConf.UNKNOWN)
            )
        )

        // 2. Декодер
        val decFacts = ArrayList<HrFact>(2)
        if (!playing || st.fileRate <= 0) {
            decFacts += HrFact("Выход декодера", "—", HrConf.UNKNOWN)
        } else {
            val decEnc = pcmText(st.sourceEnc)
            val inEnc = pcmText(st.chainEnc)
            decFacts += HrFact(
                "Выход декодера",
                if (decEnc.isNotEmpty()) decEnc + " · " + hzLabel(st.fileRate) else hzLabel(st.fileRate),
                HrConf.API
            )
            decFacts += when {
                inEnc.isEmpty() -> HrFact("Разрядность", "—", HrConf.UNKNOWN)
                decEnc.isEmpty() -> HrFact("Разрядность", "не сообщена декодером → $inEnc на входе DSP", HrConf.UNKNOWN)
                decEnc == inEnc -> HrFact("Разрядность", "$decEnc (без преобразования)", HrConf.API)
                else -> HrFact("Разрядность", "$decEnc → $inEnc", HrConf.API)
            }
        }
        layers += HrLayer("Декодер", playing, decFacts)

        // 3. DSP
        val dsp = ArrayList<HrFact>(6)
        when {
            perfect -> dsp += HrFact("Обработка", "Обход приложением (Bit-Perfect)", HrConf.APP)
            chainFault -> dsp += HrFact("Обработка", "Цепочка отключена после сбоя, звук идёт без обработки", HrConf.APP)
            else -> {
                if (fx.hpOn) dsp += HrFact("Наушники (EQ)", "Включён", HrConf.APP)
                if (fx.eqActive) dsp += HrFact("Эквалайзер", "Включён", HrConf.APP)
                if (peqLive(prof)) dsp += HrFact("PEQ", "${peqBandsActive()} пол.", HrConf.APP)
                if (st.crossfeedActive) dsp += HrFact("Crossfeed", "Включён", HrConf.APP)
                if (prof.dvcActive) dsp += HrFact("DVC", "64-бит громкость", HrConf.APP)
                if (dsp.isEmpty()) dsp += HrFact("Обработка", "Без эффектов (проходной режим)", HrConf.APP)
            }
        }
        layers += HrLayer("DSP", playing, dsp)

        // 4. Ресемплер
        val resFacts = ArrayList<HrFact>(2)
        if (st.resamplerActive && st.sourceRate > 0 && st.targetRate > 0) {
            val rn = if (resampler?.isNativeOboe == true) "Oboe (Best)" else "Polyphase (Kotlin)"
            resFacts += HrFact("Ресемплер", "$rn · ${hzLabel(st.sourceRate)} → ${hzLabel(st.targetRate)}", HrConf.APP)
        } else {
            resFacts += HrFact("Ресемплер", if (perfect) "Обход (Bit-Perfect)" else "Выключен", HrConf.APP)
        }
        layers += HrLayer("Ресемплер", playing, resFacts)

        // 5. Усиление и квантование
        val gainFacts = ArrayList<HrFact>(3)
        val g = prof.gainActiveDb
        if (g > 0f) gainFacts += HrFact("Усиление", "+${String.format(Locale.forLanguageTag("ru"), "%.1f", g)} дБ", HrConf.APP)
        if (!perfect && sink.rgGainDb != 0f) gainFacts += HrFact("ReplayGain", db1(sink.rgGainDb), HrConf.APP)
        gainFacts += HrFact("Лимитер / Дитер", if (perfect) "Выключены" else if (st.ditherActive) "Активен" else "Без дитера", HrConf.APP)
        layers += HrLayer("Усиление и квантование", playing, gainFacts)

        // 6. AudioTrack
        val atFacts = ArrayList<HrFact>(3)
        if (st.actual.valid) {
            if (st.pcmRate > 0) atFacts += HrFact("PCM приложения", hzLabel(st.pcmRate), HrConf.APP)
            atFacts += HrFact(
                "Открытый поток",
                "${pcmText(st.actual.encoding)} · ${hzLabel(st.actual.sampleRate)}",
                if (st.actual.fromTrack) HrConf.MEASURED else HrConf.API
            )
            if (st.actualBufferMs > 0) {
                atFacts += HrFact("Буфер", "${st.actualBufferMs} мс (${st.actual.bufferFrames} сэмплов)", HrConf.MEASURED)
            }
            if (st.underruns > 0) {
                atFacts += HrFact("Underruns", st.underruns.toString(), HrConf.MEASURED)
            }
        } else {
            atFacts += HrFact("Открытый поток", "—", HrConf.UNKNOWN)
        }
        layers += HrLayer("AudioTrack", st.actual.valid, atFacts)

        // 7. Система и устройство
        val outFacts = ArrayList<HrFact>(3)
        outFacts += HrFact("Выход", st.route.ifBlank { "—" }, if (routeEstimated) HrConf.ESTIMATED else HrConf.API)
        if (out == HrOut.BT) {
            outFacts += HrFact("Bluetooth кодек", HiRes.btCodecLabel(), if (HiRes.btCodec != null) HrConf.API else HrConf.UNKNOWN)
        }
        if (out == HrOut.USB) {
            outFacts += HrFact("USB Bit-Perfect", if (st.mixerBitPerfect) "Активен" else "Нет", HrConf.API)
        }
        if (st.hardware.isNotBlank()) {
            outFacts += HrFact("Аппаратная частота", st.hardware.removePrefix("Аппаратура: "), HrConf.API)
        }
        layers += HrLayer("Система и устройство", true, outFacts)

        val eqOn = !perfect && !chainFault && !prof.noEq && (fx.hpOn || fx.eqActive || peqLive(prof))
        val spOn = !perfect && !chainFault && st.crossfeedActive
        val dvcOn = !perfect && !chainFault && prof.dvcActive
        val resOn = !perfect && !chainFault && st.resamplerActive
        // Запас -6 дБ виден в тракте: пользователь понимает, почему сигнал тише.
        val headroom = !perfect && !prof.dvcActive && sink.headroomOn()
        val gainOn = !perfect && (prof.gainActiveDb > 0f || sink.rgGainDb != 0f || headroom)
        val limOn = !perfect
        val dithOn = !perfect && st.ditherActive

        val eqText = if (!eqOn) "" else buildList {
            if (fx.hpOn) add("Наушники")
            if (fx.eqUser) add("Эквалайзер")
            if (peqLive(prof)) add("PEQ ${peqBandsActive()} пол.")
        }.joinToString(" · ").ifBlank { "Вкл" }
        val spText = if (spOn) "Crossfeed" else ""
        val dvcText = when {
            dvcOn -> "Активен (${HiRes.dvcStep}/${DvcProcessor.MAX_STEP})"
            perfect -> "Выкл (Bit-Perfect)"
            else -> "Выкл (Без DVC)"
        }
        val resText = when {
            resOn -> "${hzLabel(st.sourceRate)} → ${hzLabel(st.targetRate)}"
            perfect -> "Обход (Bit-Perfect)"
            else -> "Выкл"
        }
        val gainText = if (perfect) "Обход (Bit-Perfect)" else buildList {
            if (prof.gainActiveDb > 0f) add("+" + String.format(Locale.forLanguageTag("ru"), "%.1f", prof.gainActiveDb) + " дБ")
            if (sink.rgGainDb != 0f) add("ReplayGain " + db1(sink.rgGainDb))
            if (headroom) add("Headroom -6 дБ")
        }.joinToString(" · ").ifBlank { "0 дБ" }
        val limText = if (limOn) "True Peak (-0.1 dBFS)" else "Выкл"
        val dithText = if (dithOn) ditherModeName(HiRes.ditherMode) else "Выкл"

        fun stage(step: SignalPathStage.Step, active: Boolean, detail: String, faultable: Boolean = true) = SignalPathStage(
            step,
            when {
                !playing -> SignalPathStage.State.NOT_AVAILABLE
                faultable && chainFault -> SignalPathStage.State.FAILED
                active -> SignalPathStage.State.ACTIVE
                else -> SignalPathStage.State.BYPASSED
            },
            detail
        )

        val signalPath = listOf(
            SignalPathStage(SignalPathStage.Step.SOURCE, if (playing) SignalPathStage.State.ACTIVE else SignalPathStage.State.NOT_AVAILABLE, st.file),
            SignalPathStage(SignalPathStage.Step.DECODER, if (playing) SignalPathStage.State.ACTIVE else SignalPathStage.State.NOT_AVAILABLE, decoderName),
            stage(SignalPathStage.Step.EQ, eqOn, eqText),
            stage(SignalPathStage.Step.SPATIAL, spOn, spText),
            stage(SignalPathStage.Step.DVC, dvcOn, dvcText),
            stage(SignalPathStage.Step.RESAMPLER, resOn, resText),
            stage(SignalPathStage.Step.GAIN, gainOn, gainText, faultable = false),
            stage(SignalPathStage.Step.LIMITER, limOn, limText, faultable = false),
            stage(SignalPathStage.Step.DITHER, dithOn, dithText, faultable = false),
            SignalPathStage(
                SignalPathStage.Step.OUTPUT,
                if (st.actual.valid) SignalPathStage.State.ACTIVE else SignalPathStage.State.NOT_AVAILABLE,
                st.route
            )
        )

        val procs = buildList {
            if (fx.hpOn) add("Headphone EQ")
            if (fx.eqActive) add("EQ")
            if (peqLive(prof)) add("PEQ")
            if (st.crossfeedActive) add("Crossfeed")
            if (prof.dvcActive) add("DVC")
        }
        val diag = buildDiagnostics(
            DiagInput(
                device = st.route,
                routeEstimated = routeEstimated,
                declaredEncodings = HiRes.caps.encodings,
                declaredRates = HiRes.caps.rates,
                mixerBitPerfectSupported = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && out == HrOut.USB) HiRes.caps.perfect else null,
                selectedDriver = st.driver.name,
                activeDriver = if (directOn) OutputDriver.AUDIOTRACK.name else if ((aaudio?.telemetry()?.sampleRate ?: 0) > 0) OutputDriver.AAUDIO.name else st.driver.name,
                file = st.file,
                fileRate = st.fileRate,
                requestedDepth = prof.depth.label,
                requestedRate = if (prof.rate > 0) hzLabel(prof.rate) else "Auto",
                streamRate = if (st.actual.valid) st.actual.sampleRate else streamRate,
                streamEncoding = if (st.actual.valid) st.actual.encoding else st.chainEnc,
                channels = st.channels,
                bufferFrames = st.actual.bufferFrames,
                underruns = if (st.actual.valid) st.underruns else null,
                precision = st.precision.name,
                processors = if (perfect) emptyList() else procs,
                resampler = if (st.resamplerActive) (if (resampler?.isNativeOboe == true) "Oboe" else "Polyphase") else "Off",
                dither = if (perfect) "Off" else if (st.ditherActive) "On" else "Off",
                streamRoute = st.actual.routedDevice.ifBlank { st.route },
                halRate = st.actual.hwRate,
                hwSource = st.actual.hwSource,
                halEncoding = st.actual.encoding,
                usbMixerRate = if (out == HrOut.USB) mixRate else 0,
                btCodec = if (out == HrOut.BT) HiRes.btCodecLabel() else null,
                bitPerfect = if (st.mixerBitPerfect) "Active" else "Off"
            )
        )

        return st.copy(
            layers = layers,
            signalPath = signalPath,
            diagnostics = diag,
            engineState = engineStateNow(),
            decoderName = decoderName
        )
    }

    private fun bitPerfectNow(a: HrActual): Boolean {
        if (out != HrOut.USB || !bitPerfect) return false
        val p = mixPick ?: return false
        val mixEnc = cEnc(p.format.encoding) ?: return false
        return bitPerfectHolds(mixEnc, p.format.sampleRate, a.encoding, a.sampleRate, decoderEnc())
    }

    private fun engineStateNow(): EngineState = when {
        player.playerError != null -> EngineState.ERROR
        player.isPlaying -> EngineState.RUNNING
        else -> EngineState.STOPPED
    }

    private val statsTick: Runnable = object : Runnable {
        override fun run() {
            if (released) return
            refreshStats()
            if (player.isPlaying) ui.postDelayed(this, 1000L)
        }
    }

    private val playListener = object : androidx.media3.common.Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            ui.removeCallbacks(statsTick)
            if (isPlaying) ui.postDelayed(statsTick, 1000L)
            refreshStats()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            refreshStats()
        }

        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            refreshStats()
        }
    }

    companion object {
        /** Подъём слабее 0,05 дБ запаса не требует. */
        private const val BOOST_EPS_DB = 0.05
        private const val MIN_RATE = 44100
        private const val MAX_RATE = HR_MAX_RATE
        private const val BT_MAX_RATE = 96000
        private val PROBE_RATES = intArrayOf(44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000, 768000)
        private val PROBE_ENCS = intArrayOf(
            AudioFormat.ENCODING_PCM_FLOAT,
            AudioFormat.ENCODING_PCM_32BIT,
            AudioFormat.ENCODING_PCM_24BIT_PACKED
        )

        private fun isUsb(t: Int): Boolean = t == AudioDeviceInfo.TYPE_USB_DEVICE ||
            t == AudioDeviceInfo.TYPE_USB_HEADSET ||
            t == AudioDeviceInfo.TYPE_USB_ACCESSORY

        private fun isBt(t: Int): Boolean = t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            t == AudioDeviceInfo.TYPE_HEARING_AID ||
            t == AudioDeviceInfo.TYPE_BLE_HEADSET ||
            t == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
            t == AudioDeviceInfo.TYPE_BLE_BROADCAST

        private fun isAux(t: Int): Boolean = t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            t == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            t == AudioDeviceInfo.TYPE_LINE_ANALOG ||
            t == AudioDeviceInfo.TYPE_LINE_DIGITAL

        fun clearPreferred(ctx: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
            val am = ctx.getSystemService(AudioManager::class.java) ?: return
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            try {
                for (d in am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                    if (isUsb(d.type)) {
                        try {
                            am.clearPreferredMixerAttributes(attrs, d)
                        } catch (t: Throwable) {
                        }
                    }
                }
            } catch (t: Throwable) {
            }
        }
    }
}
