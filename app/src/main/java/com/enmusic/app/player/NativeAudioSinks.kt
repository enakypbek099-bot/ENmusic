package com.enmusic.app.player

import android.media.AudioDeviceInfo
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private const val TAG = "AAudioSink"

/** JNI-символы в aaudio_sink_jni.cpp названы именно так. Вызывается только через Bridge. */
internal object NativeAAudioSink {
    @JvmStatic external fun nativeOpen(
        deviceId: Int, sampleRate: Int, channelCount: Int, encoding: Int,
        exclusive: Boolean, bufferFrames: Int
    ): Long
    @JvmStatic external fun nativeWrite(
        handle: Long, buffer: ByteBuffer, offsetBytes: Int, sizeBytes: Int, timeoutMs: Int
    ): Int
    @JvmStatic external fun nativeFlush(handle: Long): Int
    @JvmStatic external fun nativePause(handle: Long): Int
    @JvmStatic external fun nativeStart(handle: Long): Int
    @JvmStatic external fun nativeClose(handle: Long)
    @JvmStatic external fun nativeGetTelemetry(handle: Long): LongArray?
    /** "" = отказа нет, иначе "<aaudio_result_t>\t<текст причины>". */
    @JvmStatic external fun nativeGetLastOpenFailure(): String?
}

/** code: aaudio_result_t (отрицательный) или 0, если кода AAudio нет. */
internal data class NativeOpenFailure(val code: Int, val reason: String)

internal object NativeAAudioBridge {
    private val loaded: Boolean = try {
        System.loadLibrary("enmaaudio")
        true
    } catch (t: Throwable) {
        Log.w(TAG, "Не удалось загрузить enmaaudio", t)
        false
    }

    @Volatile
    private var broken = false

    @Volatile
    private var lastFailure = NativeOpenFailure(0, "")

    val available: Boolean get() = loaded && !broken

    val unavailableReason: String
        get() = when {
            !loaded -> "библиотека enmaaudio не загружена"
            broken -> "нативный слой отключён после обнаружения tagged pointer"
            else -> ""
        }

    /** Причина последнего неудачного open(). После успешного open() — NativeOpenFailure(0, ""). */
    val lastOpenFailure: NativeOpenFailure get() = lastFailure

    private fun readNativeFailure(): NativeOpenFailure? = try {
        val s = NativeAAudioSink.nativeGetLastOpenFailure()
        val tab = s?.indexOf('\t') ?: -1
        if (s.isNullOrEmpty() || tab <= 0) null
        else s.substring(0, tab).toIntOrNull()?.let { NativeOpenFailure(it, s.substring(tab + 1)) }
    } catch (t: Throwable) {
        Log.w(TAG, "nativeGetLastOpenFailure недоступен", t)
        null
    }

    /** При неудаче возвращает 0, причина лежит в lastOpenFailure. */
    fun open(deviceId: Int, rate: Int, channels: Int, encoding: Int, exclusive: Boolean, frames: Int): Long {
        if (!available) {
            lastFailure = NativeOpenFailure(0, unavailableReason)
            return 0L
        }
        val h = NativeAAudioSink.nativeOpen(deviceId, rate, channels, encoding, exclusive, frames)
        if (h > 0) {
            lastFailure = NativeOpenFailure(0, "")
            return h
        }
        if (h < -10_000L) {
            // Это не код ошибки, а tagged pointer: JNI его не принимает. Больше не открываем, чтобы не копить потоки.
            broken = true
            Log.e(TAG, "Tagged pointer: нужен allowNativeHeapPointerTagging=\"false\"")
            lastFailure = NativeOpenFailure(
                0, "nativeOpen вернул tagged pointer ($h): нужен allowNativeHeapPointerTagging=\"false\""
            )
            return 0L
        }
        // h < 0: aaudio_result_t от нативного слоя. h == 0: отказ на предпроверке, код лежит в нативном буфере.
        val native = readNativeFailure()
        val code = if (h < 0) h.toInt() else (native?.code ?: 0)
        val reason = native?.reason ?: "nativeOpen вернул $h, нативных деталей нет"
        lastFailure = NativeOpenFailure(code, reason)
        return 0L
    }

    fun write(h: Long, b: ByteBuffer, offset: Int, size: Int): Int =
        NativeAAudioSink.nativeWrite(h, b, offset, size, 0)
    fun start(h: Long): Int = NativeAAudioSink.nativeStart(h)
    fun pause(h: Long): Int = NativeAAudioSink.nativePause(h)
    fun close(h: Long) = NativeAAudioSink.nativeClose(h)
    fun telemetry(h: Long): LongArray? = NativeAAudioSink.nativeGetTelemetry(h)
}

/** Значения, прочитанные у открытого потока AAudio. hwRate = 0: неизвестно (ниже API 34). */
data class AAudioTelemetry(
    val sampleRate: Int,
    val format: Int,
    val bufferFrames: Int,
    val xruns: Int,
    val exclusive: Boolean,
    val hwRate: Int,
    /** Формат HAL (AudioFormat.ENCODING_*), 0: неизвестно. */
    val hwFormat: Int,
    /** AudioDeviceInfo.id устройства, на котором поток открыт на самом деле. */
    val deviceId: Int
)

/**
 * Снимок диагностики последнего configure().
 * lastErrorCode: aaudio_result_t при отказе нативного open, иначе 0 (в том числе при отказе до open: причина тогда в lastFallbackReason).
 * lastErrorReason: подробная строка из нативного слоя (requested / got / hwRate / deviceId / текст AAudio).
 * lastFallbackReason: почему вывод ушёл на AudioTrack; пусто, если AAudio открыт.
 */
data class AAudioDiagnostics(
    val lastErrorCode: Int = 0,
    val lastErrorReason: String = "",
    val lastFallbackReason: String = "",
    val lastRequestedDeviceId: Int = 0,
    val lastRequestedFormat: String = "",
    /** Частота, которую запросил плеер. */
    val requestedRate: Int = 0,
    /** Частота, на которой система реально открыла поток AAudio (gotRate); 0: поток не открывался. */
    val openedRate: Int = 0,
    /** Частота железа (AAudioStream_getHardwareSampleRate); 0: неизвестно. */
    val hwRate: Int = 0,
    /** deviceId, на котором система открыла поток; 0: неизвестно. */
    val openedDeviceId: Int = 0,
    /** true только пока поток AAudio реально открыт и частота потока равна частоте PCM. */
    val activeDriverIsAAudio: Boolean = false
)

/** Число после "key=" в строке причины из нативного слоя, или 0. */
private fun nativeInt(text: String, key: String): Int =
    Regex("""(?<![A-Za-z])${Regex.escape(key)}=(-?\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0

/**
 * Пишет PCM 16 / 24 / 32 / Float в AAudio без смены формата.
 * Если поток не открылся или формат не подходит, всё идёт через fallback.
 * Сэмплы масштабируются только при громкости не равной 1 (тогда вывод не bit-perfect).
 */
@OptIn(UnstableApi::class)
class AAudioSink(fallback: AudioSink) : ForwardingAudioSink(fallback) {

    @Volatile var enabled = true
    @Volatile var exclusiveRequested = true
    /** 0 = автоматически. */
    @Volatile var requestedBufferFrames = 0
    @Volatile var outputDevice: AudioDeviceInfo? = null

    private val lock = Any()
    private var handle = 0L
    @Volatile private var direct = false
    private var fmt: Format? = null
    private var openKey = ""
    private var rate = 0
    private var frameBytes = 4
    private var sampleBytes = 2

    private var listener: AudioSink.Listener? = null
    private var playing = false
    private var volume = 1f

    private var pending: ByteBuffer = emptyBuffer()
    private var inputTaken = false

    private var written = 0L
    private var lastPlayed = 0L
    private var startUs = 0L
    private var started = false
    private var needSync = false
    private var handledEnd = false
    private var endDeadlineMs = 0L
    private var advancing = false
    private var errors = 0

    @Volatile
    var diagnostics = AAudioDiagnostics()
        private set

    val lastErrorCode: Int get() = diagnostics.lastErrorCode
    val lastErrorReason: String get() = diagnostics.lastErrorReason
    val lastFallbackReason: String get() = diagnostics.lastFallbackReason
    val lastRequestedDeviceId: Int get() = diagnostics.lastRequestedDeviceId
    val lastRequestedFormat: String get() = diagnostics.lastRequestedFormat

    /** Фактический результат: поток AAudio реально открыт и используется (direct && handle > 0). */
    val activeDriverIsAAudio: Boolean get() = synchronized(lock) { direct && handle > 0 }

    fun telemetry(): AAudioTelemetry? = synchronized(lock) {
        val h = handle
        if (h <= 0) return null
        val t = NativeAAudioBridge.telemetry(h) ?: return null
        AAudioTelemetry(
            sampleRate = t[0].toInt(),
            format = t[1].toInt(),
            bufferFrames = t[2].toInt(),
            xruns = t[4].toInt(),
            exclusive = t[5] == 0L,
            hwRate = t[6].toInt(),
            hwFormat = t[14].toInt(),
            deviceId = t[13].toInt()
        )
    }

    override fun setListener(listener: AudioSink.Listener) {
        this.listener = listener
        super.setListener(listener)
    }

    override fun setAudioAttributes(audioAttributes: AudioAttributes) {
        super.setAudioAttributes(audioAttributes)
    }

    override fun setPreferredDevice(audioDeviceInfo: AudioDeviceInfo?) {
        val changed = outputDevice?.id != audioDeviceInfo?.id
        outputDevice = audioDeviceInfo
        if (changed && direct) {
            closeStream()
            resetCounters()
        }
        super.setPreferredDevice(audioDeviceInfo)
    }

    override fun setVolume(volume: Float) {
        this.volume = volume.coerceIn(0f, 1f)
        super.setVolume(volume)
    }

    override fun getPlaybackParameters(): PlaybackParameters =
        if (direct) PlaybackParameters.DEFAULT else super.getPlaybackParameters()

    override fun getSkipSilenceEnabled(): Boolean = if (direct) false else super.getSkipSilenceEnabled()

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        val width = width(inputFormat.pcmEncoding)
        val blocker = fallbackBlocker(inputFormat, width, outputChannels)
        if (blocker == null) {
            val key = key(inputFormat)
            if (direct && handle > 0 && key == openKey) {
                fmt = inputFormat
                return
            }
            closeStream()
            resetCounters()
            super.reset()
            if (open(inputFormat)) {
                direct = true
                errors = 0
                return
            }
            // open() уже записал точную причину в diagnostics.
        } else {
            val deviceId = outputDevice?.id ?: 0
            val requested = describeRequest(inputFormat)
            diagnostics = AAudioDiagnostics(
                lastErrorCode = 0,
                lastErrorReason = "",
                lastFallbackReason = blocker,
                lastRequestedDeviceId = deviceId,
                lastRequestedFormat = requested
            )
            Log.i(TAG, "AAudio не используется, AudioTrack: $blocker (запрошено: $requested, deviceId=$deviceId)")
        }
        closeStream()
        resetCounters()
        direct = false
        fmt = null
        super.configure(inputFormat, specifiedBufferSize, outputChannels)
        if (playing) super.play()
    }

    /** Первая причина, по которой AAudio использовать нельзя, или null. Порядок проверок как в прежнем usable. */
    private fun fallbackBlocker(inputFormat: Format, width: Int, outputChannels: IntArray?): String? {
        if (!enabled) return "AAudio выключен слоем вывода (enabled=false, выбран другой драйвер)"
        if (!NativeAAudioBridge.available) {
            return "AAudio недоступен: ${NativeAAudioBridge.unavailableReason}"
        }
        if (outputChannels != null) {
            return "outputChannels != null (${outputChannels.contentToString()}), нужен ремаппинг каналов"
        }
        if (MimeTypes.AUDIO_RAW != inputFormat.sampleMimeType) {
            return "не PCM: sampleMimeType=${inputFormat.sampleMimeType}"
        }
        if (width <= 0) {
            return "неподдерживаемая кодировка: pcmEncoding=${inputFormat.pcmEncoding}"
        }
        if (inputFormat.sampleRate !in 44100..768000) {
            return "неподдерживаемая частота: sampleRate=${inputFormat.sampleRate} (нужно 44100..768000)"
        }
        if (inputFormat.channelCount !in 1..8) {
            return "неподдерживаемое число каналов: channelCount=${inputFormat.channelCount} (нужно 1..8)"
        }
        val params = super.getPlaybackParameters()
        if (params != PlaybackParameters.DEFAULT) {
            return "playbackParameters != DEFAULT (speed=${params.speed}, pitch=${params.pitch})"
        }
        if (super.getSkipSilenceEnabled()) return "skipSilenceEnabled=true"
        return null
    }

    private fun encodingName(encoding: Int): String = when (encoding) {
        C.ENCODING_PCM_16BIT -> "PCM_16"
        C.ENCODING_PCM_24BIT -> "PCM_24"
        C.ENCODING_PCM_32BIT -> "PCM_32"
        C.ENCODING_PCM_FLOAT -> "PCM_FLOAT"
        else -> "ENC_$encoding"
    }

    private fun describeRequest(f: Format): String =
        "rate=${f.sampleRate} ch=${f.channelCount} enc=${encodingName(f.pcmEncoding)}(${f.pcmEncoding}) " +
            "exclusive=$exclusiveRequested buf=$requestedBufferFrames"

    private fun key(f: Format) =
        "${f.sampleRate}/${f.channelCount}/${f.pcmEncoding}/${outputDevice?.id ?: 0}/$exclusiveRequested/$requestedBufferFrames"

    private fun open(f: Format): Boolean {
        val deviceId = outputDevice?.id ?: 0
        val requested = describeRequest(f)
        val h = NativeAAudioBridge.open(
            deviceId, f.sampleRate, f.channelCount, f.pcmEncoding,
            exclusiveRequested, requestedBufferFrames
        )
        val info = "sampleRate=${f.sampleRate}, encoding=${f.pcmEncoding}, " +
            "deviceId=$deviceId, exclusiveRequested=$exclusiveRequested"
        if (h <= 0) {
            val failure = NativeAAudioBridge.lastOpenFailure
            val reason = failure.reason.ifEmpty { "причина не получена из нативного слоя" }
            val openedRate = nativeInt(reason, "openedRate")
            val hwRate = nativeInt(reason, "hwRate")
            val openedDevice = nativeInt(reason, "openedDeviceId")
            // Система отдала поток другой частоты: PCM в него не пишем (иначе слоумо / ускорение), уходим на AudioTrack.
            val fallback = if ("RATE_ONLY" in reason) {
                "AAudio открыл поток на $openedRate Гц вместо ${f.sampleRate} Гц (hwRate=$hwRate, deviceId=$openedDevice); " +
                    "PCM другой частоты в поток не пишется: AudioTrack. $reason"
            } else {
                "AAudio не открылся (код ${failure.code}): $reason"
            }
            diagnostics = AAudioDiagnostics(
                lastErrorCode = failure.code,
                lastErrorReason = reason,
                lastFallbackReason = fallback,
                lastRequestedDeviceId = deviceId,
                lastRequestedFormat = requested,
                requestedRate = f.sampleRate,
                openedRate = openedRate,
                hwRate = hwRate,
                openedDeviceId = openedDevice,
                activeDriverIsAAudio = false
            )
            Log.w(TAG, "AAudio не открылся, переход на AudioTrack: $info | $fallback")
            return false
        }
        // Страховка: PCM пишется в поток только если частота потока равна частоте PCM (нативный слой это уже проверил).
        val t = NativeAAudioBridge.telemetry(h)
        val openedRate = t?.get(0)?.toInt() ?: f.sampleRate
        if (openedRate != f.sampleRate) {
            NativeAAudioBridge.close(h)
            val reason = "поток открыт на $openedRate Гц, PCM ${f.sampleRate} Гц: запись запрещена"
            diagnostics = AAudioDiagnostics(
                lastErrorCode = 0,
                lastErrorReason = reason,
                lastFallbackReason = "AAudio: $reason",
                lastRequestedDeviceId = deviceId,
                lastRequestedFormat = requested,
                requestedRate = f.sampleRate,
                openedRate = openedRate,
                hwRate = t?.get(6)?.toInt() ?: 0,
                openedDeviceId = t?.get(13)?.toInt() ?: 0,
                activeDriverIsAAudio = false
            )
            Log.w(TAG, "AAudio закрыт, переход на AudioTrack: $reason | $info")
            return false
        }
        Log.i(TAG, "AAudio открыт: $info | openedRate=$openedRate hwRate=${t?.get(6) ?: 0}")
        synchronized(lock) { handle = h }
        fmt = f
        openKey = key(f)
        rate = f.sampleRate
        sampleBytes = width(f.pcmEncoding)
        frameBytes = sampleBytes * f.channelCount
        diagnostics = AAudioDiagnostics(
            lastErrorCode = 0,
            lastErrorReason = "",
            lastFallbackReason = "",
            lastRequestedDeviceId = deviceId,
            lastRequestedFormat = requested,
            requestedRate = f.sampleRate,
            openedRate = openedRate,
            hwRate = t?.get(6)?.toInt() ?: 0,
            openedDeviceId = t?.get(13)?.toInt() ?: 0,
            activeDriverIsAAudio = true
        )
        return true
    }

    override fun play() {
        playing = true
        if (direct && handle > 0) NativeAAudioBridge.start(handle)
        if (handledEnd) endDeadlineMs = drainDeadline()
        super.play()
    }

    override fun pause() {
        if (direct && handle > 0) {
            playedFrames()
            NativeAAudioBridge.pause(handle)
        }
        playing = false
        super.pause()
    }

    override fun handleDiscontinuity() {
        if (direct) needSync = true else super.handleDiscontinuity()
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (!direct) return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        if (handledEnd) {
            if (!isEnded()) return false
            closeStream()
            resetCounters()
        }
        val f = fmt ?: return false
        if (handle <= 0 && !open(f)) {
            useFallback(f)
            return !buffer.hasRemaining() ||
                super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        }
        if (!inputTaken) {
            if (!buffer.hasRemaining()) return true
            syncStart(presentationTimeUs)
            load(buffer)
            inputTaken = true
        }
        if (playing) NativeAAudioBridge.start(handle)
        while (pending.remaining() >= frameBytes) {
            val frames = NativeAAudioBridge.write(handle, pending, pending.position(), pending.remaining())
            if (frames < 0) {
                // При отключении устройства открываем поток заново, после трёх ошибок уходим на fallback.
                closeStream()
                resetCounters()
                if (++errors >= 3) useFallback(f)
                return false
            }
            if (frames == 0) return false
            errors = 0
            pending.position(pending.position() + frames * frameBytes)
            written += frames
        }
        inputTaken = false
        return true
    }

    private fun useFallback(f: Format) {
        closeStream()
        resetCounters()
        direct = false
        try {
            super.configure(f, 0, null)
        } catch (e: AudioSink.ConfigurationException) {
            throw AudioSink.WriteException(-1, f, false)
        }
        if (playing) super.play()
    }

    private fun load(src: ByteBuffer) {
        val keep = pending.remaining()
        val need = keep + src.remaining()
        if (pending.capacity() < need) {
            val bigger = ByteBuffer.allocateDirect(max(need, 32768) * 2).order(ByteOrder.nativeOrder())
            bigger.put(pending)
            pending = bigger
        } else {
            pending.compact()
        }
        pending.put(src)
        pending.flip()
        if (volume != 1f) scale(if (keep % sampleBytes == 0) keep else 0)
    }

    private fun scale(from: Int) {
        val g = volume
        var i = from
        while (i + sampleBytes <= pending.limit()) {
            when (fmt?.pcmEncoding) {
                C.ENCODING_PCM_16BIT -> pending.putShort(i, (pending.getShort(i) * g).roundToInt().toShort())
                C.ENCODING_PCM_24BIT -> {
                    val v = (pending.get(i).toInt() and 0xFF) or
                        ((pending.get(i + 1).toInt() and 0xFF) shl 8) or
                        (pending.get(i + 2).toInt() shl 16)
                    val s = (v * g).roundToInt()
                    pending.put(i, s.toByte())
                    pending.put(i + 1, (s shr 8).toByte())
                    pending.put(i + 2, (s shr 16).toByte())
                }
                C.ENCODING_PCM_32BIT ->
                    pending.putInt(i, (pending.getInt(i).toDouble() * g).roundToLong().toInt())
                C.ENCODING_PCM_FLOAT -> pending.putFloat(i, pending.getFloat(i) * g)
            }
            i += sampleBytes
        }
    }

    private fun syncStart(pts: Long) {
        if (!started) {
            startUs = max(0L, pts)
            started = true
            needSync = false
            return
        }
        val expected = startUs + framesToUs(written)
        if (needSync || abs(expected - pts) > 200_000L) {
            startUs += pts - expected
            needSync = false
            listener?.onPositionDiscontinuity()
        }
    }

    private fun playedFrames(): Long {
        val h = handle
        if (h <= 0 || !playing) return lastPlayed
        val t = NativeAAudioBridge.telemetry(h) ?: return lastPlayed
        val elapsed = System.nanoTime() - t[18]
        val frames = if (t[17] >= 0 && elapsed in 0L..200_000_000L) {
            t[17] + elapsed * rate / 1_000_000_000L
        } else {
            t[11]
        }
        lastPlayed = max(lastPlayed, frames.coerceIn(0L, written))
        return lastPlayed
    }

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        if (!direct) return super.getCurrentPositionUs(sourceEnded)
        if (handle <= 0 || !started) return AudioSink.CURRENT_POSITION_NOT_SET
        val playedUs = framesToUs(playedFrames())
        if (!advancing && playedUs > 0) {
            advancing = true
            listener?.onPositionAdvancing(System.currentTimeMillis() - playedUs / 1000L)
        }
        return startUs + playedUs
    }

    override fun playToEndOfStream() {
        if (!direct) {
            super.playToEndOfStream()
            return
        }
        if (handledEnd) return
        handledEnd = true
        if (handle > 0 && playing) NativeAAudioBridge.start(handle)
        endDeadlineMs = drainDeadline()
    }

    private fun drainDeadline(): Long =
        SystemClock.elapsedRealtime() + framesToUs(written - lastPlayed) / 1000L + 500L

    override fun isEnded(): Boolean {
        if (!direct) return super.isEnded()
        return handle <= 0 || (handledEnd && !hasPendingData())
    }

    override fun hasPendingData(): Boolean {
        if (!direct) return super.hasPendingData()
        if (handle <= 0) return false
        // Если метка времени замерла, конец потока не должен ждаться вечно.
        if (handledEnd && playing && SystemClock.elapsedRealtime() > endDeadlineMs) return false
        return pending.remaining() >= frameBytes || playedFrames() < written
    }

    override fun flush() {
        // Счётчики кадров AAudio не обнуляются после flush, поэтому поток закрываем.
        closeStream()
        resetCounters()
        super.flush()
    }

    override fun reset() {
        closeStream()
        resetCounters()
        direct = false
        fmt = null
        super.reset()
    }

    override fun release() {
        closeStream()
        resetCounters()
        direct = false
        fmt = null
        pending = emptyBuffer()
        super.release()
    }

    private fun closeStream() = synchronized(lock) {
        val h = handle
        handle = 0L
        if (h > 0) NativeAAudioBridge.close(h)
    }

    private fun resetCounters() {
        pending.limit(0)
        inputTaken = false
        written = 0L
        lastPlayed = 0L
        startUs = 0L
        started = false
        needSync = false
        handledEnd = false
        advancing = false
    }

    private fun framesToUs(frames: Long): Long = if (rate > 0) frames * 1_000_000L / rate else 0L

    private fun width(encoding: Int): Int = when (encoding) {
        C.ENCODING_PCM_16BIT -> 2
        C.ENCODING_PCM_24BIT -> 3
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
        else -> 0
    }

    private fun emptyBuffer(): ByteBuffer =
        ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder())
}
