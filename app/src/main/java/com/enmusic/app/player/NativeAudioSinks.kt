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
}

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

    val available: Boolean get() = loaded && !broken

    /** При неудаче возвращает 0. */
    fun open(deviceId: Int, rate: Int, channels: Int, encoding: Int, exclusive: Boolean, frames: Int): Long {
        if (!available) return 0L
        val h = NativeAAudioSink.nativeOpen(deviceId, rate, channels, encoding, exclusive, frames)
        if (h > 0) return h
        if (h < -10_000L) {
            // Это не код ошибки, а tagged pointer: JNI его не принимает. Больше не открываем, чтобы не копить потоки.
            broken = true
            Log.e(TAG, "Tagged pointer: нужен allowNativeHeapPointerTagging=\"false\"")
        }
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
    private var direct = false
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
        val usable = enabled && NativeAAudioBridge.available &&
            outputChannels == null &&
            MimeTypes.AUDIO_RAW == inputFormat.sampleMimeType &&
            width > 0 &&
            inputFormat.sampleRate in 44100..768000 &&
            inputFormat.channelCount in 1..8 &&
            super.getPlaybackParameters() == PlaybackParameters.DEFAULT &&
            !super.getSkipSilenceEnabled()
        if (usable) {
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
        }
        closeStream()
        resetCounters()
        direct = false
        fmt = null
        super.configure(inputFormat, specifiedBufferSize, outputChannels)
        if (playing) super.play()
    }

    private fun key(f: Format) =
        "${f.sampleRate}/${f.channelCount}/${f.pcmEncoding}/${outputDevice?.id ?: 0}/$exclusiveRequested/$requestedBufferFrames"

    private fun open(f: Format): Boolean {
        val h = NativeAAudioBridge.open(
            outputDevice?.id ?: 0, f.sampleRate, f.channelCount, f.pcmEncoding,
            exclusiveRequested, requestedBufferFrames
        )
        val info = "sampleRate=${f.sampleRate}, encoding=${f.pcmEncoding}, " +
            "deviceId=${outputDevice?.id ?: 0}, exclusiveRequested=$exclusiveRequested"
        if (h <= 0) {
            Log.w(TAG, "AAudio не открылся, переход на AudioTrack: $info")
            return false
        }
        Log.i(TAG, "AAudio открыт: $info")
        synchronized(lock) { handle = h }
        fmt = f
        openKey = key(f)
        rate = f.sampleRate
        sampleBytes = width(f.pcmEncoding)
        frameBytes = sampleBytes * f.channelCount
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
