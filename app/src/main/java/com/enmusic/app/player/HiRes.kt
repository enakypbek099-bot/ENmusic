package com.enmusic.app.player

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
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
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/** Куда сейчас идёт звук. У каждого выхода свои настройки Hi-Res. */
enum class HrOut(val key: String, val title: String) {
    USB("usb", "USB"),
    BT("bt", "Bluetooth"),
    DEV("dev", "Устройство")
}

/**
 * Формат, в котором поток уходит в систему.
 * AUTO: 16 бит остаётся 16 бит, 24/32 бит и float уходят как Float 32 без потерь.
 */
enum class HrDepth(val key: String, val label: String) {
    AUTO("auto", "Как в файле"),
    PCM16("p16", "16 бит"),
    FLOAT("f32", "Float 32")
}

data class HrProfile(
    val depth: HrDepth = HrDepth.AUTO,
    /** 0 = частота файла. Любое другое значение работает только по USB. */
    val rate: Int = 0,
    val perfect: Boolean = false
)

/** Что реально умеет подключённый USB-ЦАП (ответ системы, не догадка). */
data class HrCaps(val rates: List<Int> = emptyList(), val perfect: Boolean = false)

data class HrStatus(
    val route: String = "",
    val stream: String = "",
    val mode: String = ""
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

object HiRes {
    var profiles by mutableStateOf(HrOut.entries.associateWith { HrProfile() })
        private set
    var route by mutableStateOf(HrOut.DEV)
        internal set
    var caps by mutableStateOf(HrCaps())
        internal set
    var status by mutableStateOf(HrStatus())
        internal set

    internal var engine: HiResEngine? = null
    internal var rebuild: ((Boolean) -> Unit)? = null

    private var prefs: SharedPreferences? = null

    fun init(ctx: Context) {
        if (prefs != null) return
        val p = ctx.applicationContext.getSharedPreferences("enmusic_fx", Context.MODE_PRIVATE)
        prefs = p
        profiles = HrOut.entries.associateWith { o ->
            val d = HrProfile()
            HrProfile(
                depth = HrDepth.entries.firstOrNull { it.key == p.getString("hr_${o.key}_depth", null) } ?: d.depth,
                rate = p.getInt("hr_${o.key}_rate", d.rate),
                perfect = p.getBoolean("hr_${o.key}_perfect", d.perfect)
            )
        }
    }

    fun profile(o: HrOut): HrProfile = profiles.getValue(o)

    fun update(o: HrOut, refresh: Boolean = true, f: (HrProfile) -> HrProfile) {
        val old = profile(o)
        val n = f(old)
        if (n == old) return
        profiles = profiles + (o to n)
        prefs?.edit()
            ?.putString("hr_${o.key}_depth", n.depth.key)
            ?.putInt("hr_${o.key}_rate", n.rate)
            ?.putBoolean("hr_${o.key}_perfect", n.perfect)
            ?.apply()
        if (refresh) engine?.profileChanged(o, depthChanged = n.depth != old.depth)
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
 * Здесь же выбирается разрядность: Float 32 для любого файла либо 16 бит с дизерингом TPDF.
 */
@OptIn(UnstableApi::class)
class HiResAudioSink(inner: AudioSink) : ForwardingAudioSink(inner) {
    @Volatile
    var depth: HrDepth = HrDepth.AUTO

    /** Вызывается из потока плеера: (частота, итоговая кодировка, которая уходит в систему). */
    @Volatile
    var onFormat: ((Int, Int) -> Unit)? = null

    private var inEnc = C.ENCODING_INVALID
    private var outEnc = C.ENCODING_INVALID
    private var conv: ByteBuffer? = null
    private var convSrc: ByteBuffer? = null
    private var rng = 0x2545F491

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        var f = inputFormat
        inEnc = C.ENCODING_INVALID
        outEnc = C.ENCODING_INVALID
        conv = null
        convSrc = null
        val raw = MimeTypes.AUDIO_RAW == inputFormat.sampleMimeType
        if (raw) {
            val src = inputFormat.pcmEncoding
            val want = when (depth) {
                HrDepth.PCM16 -> C.ENCODING_PCM_16BIT
                HrDepth.FLOAT -> C.ENCODING_PCM_FLOAT
                HrDepth.AUTO -> src
            }
            if (want != src && width(src) > 0) {
                inEnc = src
                outEnc = want
                f = inputFormat.buildUpon().setPcmEncoding(want).build()
            }
        }
        super.configure(f, specifiedBufferSize, outputChannels)
        if (raw) onFormat?.invoke(f.sampleRate, finalEnc(f.pcmEncoding))
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (inEnc == C.ENCODING_INVALID) {
            return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        }
        var c = conv
        if (c == null || convSrc !== buffer) {
            c = convert(buffer)
            conv = c
            convSrc = buffer
        }
        val done = super.handleBuffer(c, presentationTimeUs, encodedAccessUnitCount)
        if (done) {
            conv = null
            convSrc = null
        }
        return done
    }

    override fun flush() {
        conv = null
        convSrc = null
        super.flush()
    }

    override fun reset() {
        conv = null
        convSrc = null
        super.reset()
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

    private fun rnd(): Int {
        var x = rng
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        rng = x
        return x
    }

    /** Треугольный дизеринг в пределах ±1 младшего бита 16-битной шкалы (в шкале 32 бит это ±65535). */
    private fun tpdf16(): Long = ((rnd() ushr 16) + (rnd() ushr 16) - 65535).toLong()

    /** Читает весь буфер, возвращает новый с нужной кодировкой. Все значения переводятся в шкалу 32 бит. */
    private fun convert(src: ByteBuffer): ByteBuffer {
        val inW = width(inEnc)
        val outW = width(outEnc)
        val n = src.remaining() / inW
        val out = ByteBuffer.allocateDirect(n * outW).order(ByteOrder.nativeOrder())
        val dither = outEnc == C.ENCODING_PCM_16BIT && inEnc != C.ENCODING_PCM_16BIT
        val lo = Int.MIN_VALUE.toLong()
        val hi = Int.MAX_VALUE.toLong()
        for (i in 0 until n) {
            var v: Long = when (inEnc) {
                C.ENCODING_PCM_16BIT -> src.getShort().toLong() shl 16
                C.ENCODING_PCM_24BIT -> {
                    val b0 = src.get().toInt() and 0xFF
                    val b1 = src.get().toInt() and 0xFF
                    val b2 = src.get().toInt()
                    ((b2 shl 16) or (b1 shl 8) or b0).toLong() shl 8
                }
                C.ENCODING_PCM_32BIT -> src.getInt().toLong()
                else -> (src.getFloat() * 2147483648.0).toLong()
            }
            if (v < lo) v = lo else if (v > hi) v = hi
            if (outEnc == C.ENCODING_PCM_16BIT) {
                var s = v + 32768L
                if (dither) s += tpdf16()
                s = s shr 16
                if (s < -32768L) s = -32768L else if (s > 32767L) s = 32767L
                out.putShort(s.toInt().toShort())
            } else {
                out.putFloat((v / 2147483648.0).toFloat())
            }
        }
        src.position(src.position() + n * inW)
        out.flip()
        return out
    }
}

/**
 * Следит за тем, куда идёт звук (USB / Bluetooth / устройство), подставляет настройки этого выхода
 * и на Android 14+ просит систему у USB-ЦАП нужные частоту и режим (в том числе bit-perfect).
 */
@OptIn(UnstableApi::class)
class HiResEngine(
    private val ctx: Context,
    private val player: ExoPlayer,
    private val sink: HiResAudioSink
) {
    private val am: AudioManager = ctx.getSystemService(AudioManager::class.java)!!
    private val ui = Handler(Looper.getMainLooper())
    private var dev: AudioDeviceInfo? = null
    private var out = HrOut.DEV
    private var fileRate = 0
    private var streamEnc = C.ENCODING_INVALID
    private var mixedDev: AudioDeviceInfo? = null
    private var mixKey = ""
    private var mixRate = 0
    private var bitPerfect = false
    private var mixerOff = false
    private var lastRecover = 0L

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
        am.registerAudioDeviceCallback(cb, ui)
        refresh(false)
    }

    fun release() {
        sink.onFormat = null
        try {
            am.unregisterAudioDeviceCallback(cb)
        } catch (t: Throwable) {
        }
        ui.removeCallbacksAndMessages(null)
        clearMixer()
        if (HiRes.engine === this) HiRes.engine = null
    }

    fun profileChanged(o: HrOut, depthChanged: Boolean) {
        if (o != out) return
        mixerOff = false
        refresh(depthChanged)
    }

    /** Вызывается при ошибке плеера в режиме Hi-Res: сбрасывает смелые настройки USB. Возвращает true, если что-то поменяли. */
    fun recover(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRecover < 8000L) return false
        lastRecover = now
        mixerOff = true
        clearMixer()
        HiRes.update(out, refresh = false) { it.copy(perfect = false, rate = 0) }
        publish()
        return true
    }

    private fun onFormat(rate: Int, enc: Int) {
        if (rate == fileRate && enc == streamEnc) return
        fileRate = rate
        streamEnc = enc
        refresh(false)
    }

    fun refresh(forceRestart: Boolean) {
        detectRoute()
        val prof = HiRes.profile(out)
        sink.depth = prof.depth
        val changed = if (out == HrOut.USB && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            applyMixer(prof)
        } else {
            HiRes.caps = HrCaps()
            clearMixer()
        }
        publish()
        if (forceRestart || changed) restart()
    }

    /** Остановка и повторная подготовка: позиция и очередь сохраняются, формат применяется заново. */
    private fun restart() {
        if (player.mediaItemCount == 0 || player.playbackState == androidx.media3.common.Player.STATE_IDLE) return
        val play = player.playWhenReady
        player.stop()
        player.prepare()
        player.playWhenReady = play
    }

    private fun detectRoute() {
        var routed: AudioDeviceInfo? = null
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                val aa = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                routed = am.getAudioDevicesForAttributes(aa).firstOrNull()
            } catch (t: Throwable) {
            }
        }
        if (routed == null) {
            val all = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            routed = all.lastOrNull { isUsb(it.type) } ?: all.lastOrNull { isBt(it.type) }
        }
        dev = routed
        out = when {
            routed == null -> HrOut.DEV
            isUsb(routed.type) -> HrOut.USB
            isBt(routed.type) -> HrOut.BT
            else -> HrOut.DEV
        }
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
        HiRes.caps = HrCaps(
            rates = supported.map { it.format.sampleRate }.filter { it > 0 }.distinct().sorted(),
            perfect = supported.any { it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT }
        )
        if (supported.isEmpty() || fileRate <= 0) return clearMixer()

        val rate = if (prof.perfect || prof.rate == 0) fileRate else prof.rate
        val enc = androidEnc(streamEnc)
        var pick: AudioMixerAttributes? = null
        if (prof.perfect) {
            pick = supported.firstOrNull {
                it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT &&
                    it.format.sampleRate == rate && it.format.encoding == enc
            }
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
        bitPerfect = pick.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT
        return true
    }

    /** true, если до этого что-то было выставлено и теперь снято. */
    private fun clearMixer(): Boolean {
        val d = mixedDev
        mixedDev = null
        mixKey = ""
        mixRate = 0
        bitPerfect = false
        if (d == null) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                am.clearPreferredMixerAttributes(mixerAttrs(), d)
            } catch (t: Throwable) {
            }
        }
        return true
    }

    private fun publish() {
        HiRes.route = out
        val name = dev?.productName?.toString().orEmpty().trim()
        val routeText = if (name.isEmpty() || name.equals("null", true)) out.title else "${out.title} · $name"
        val stream = if (fileRate > 0 && streamEnc != C.ENCODING_INVALID) {
            "${encLabel(streamEnc)} · ${hzLabel(fileRate)}"
        } else {
            "Нажмите play, чтобы увидеть формат"
        }
        val prof = HiRes.profile(out)
        val mode = when {
            out == HrOut.USB && bitPerfect -> "Bit-perfect: звук идёт в ЦАП без изменений. Громкость — кнопками ЦАПа или телефона на максимум."
            out == HrOut.USB && mixedDev != null && mixRate != fileRate -> "USB: система пересчитывает ${hzLabel(fileRate)} в ${hzLabel(mixRate)}."
            out == HrOut.USB && mixedDev != null && prof.perfect -> "USB: для этого формата ЦАП не предлагает bit-perfect, звук идёт через микшер Android."
            out == HrOut.USB && mixedDev != null -> "USB: ЦАП работает на частоте файла, ${hzLabel(mixRate)}."
            out == HrOut.USB -> "USB: ЦАП или прошивка не дали выбрать формат, его выбирает система."
            out == HrOut.BT -> "Bluetooth: кодек и частоту выбирает система, приложение отдаёт чистый поток."
            else -> "Звук идёт через микшер Android без обработки приложением."
        }
        HiRes.status = HrStatus(routeText, stream, mode)
    }

    companion object {
        private fun isUsb(t: Int): Boolean = t == AudioDeviceInfo.TYPE_USB_DEVICE ||
            t == AudioDeviceInfo.TYPE_USB_HEADSET ||
            t == AudioDeviceInfo.TYPE_USB_ACCESSORY

        private fun isBt(t: Int): Boolean = t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            t == AudioDeviceInfo.TYPE_HEARING_AID ||
            t == AudioDeviceInfo.TYPE_BLE_HEADSET ||
            t == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
            t == AudioDeviceInfo.TYPE_BLE_BROADCAST

        /** Снимает все наши настройки микшера у USB-устройств (при выключении Hi-Res движка). */
        fun clearPreferred(ctx: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
            try {
                val am = ctx.getSystemService(AudioManager::class.java) ?: return
                val aa = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    .filter { isUsb(it.type) }
                    .forEach { am.clearPreferredMixerAttributes(aa, it) }
            } catch (t: Throwable) {
            }
        }
    }
}
