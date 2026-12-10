package com.enmusic.app.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Высокоточный ресемплер на Oboe MultiChannelResampler (Quality.Best, окно гиперболического косинуса).
 * Только повышение частоты: вход 16 бит или float, 1-8 каналов, выход всегда 32-бит float.
 * 16-битные источники принимаются тоже: без этого декодеры MP3/AAC обходили бы процессор.
 * Bypass (процессор неактивен): targetRate <= 0, targetRate <= входной частоты, другой формат или нет библиотеки.
 * Новая targetRate применяется при следующей конфигурации потока (новый трек или смена формата).
 * Выходной буфер переиспользуется внутри BaseAudioProcessor.replaceOutputBuffer (direct, растёт только при нужде).
 * Ставить в цепочке последним.
 */
@OptIn(UnstableApi::class)
class NativeResampler(targetRate: Int = 0) : BaseAudioProcessor() {

    /** Целевая частота, Гц. 0 = выключено. */
    @Volatile
    var targetRate: Int = targetRate

    private var handle = 0L
    private var ch = 2
    private var inRate = 0
    private var outRate = 0
    private var int16 = false
    private var stage: ByteBuffer? = null

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        destroy()
        val tr = targetRate
        val enc = inputAudioFormat.encoding
        val ok = loaded &&
            tr > inputAudioFormat.sampleRate && tr <= MAX_RATE &&
            (enc == C.ENCODING_PCM_16BIT || enc == C.ENCODING_PCM_FLOAT) &&
            inputAudioFormat.channelCount in 1..8
        if (!ok) return AudioProcessor.AudioFormat.NOT_SET

        ch = inputAudioFormat.channelCount
        inRate = inputAudioFormat.sampleRate
        outRate = tr
        int16 = enc == C.ENCODING_PCM_16BIT
        handle = nativeCreate(ch, inRate, outRate)
        if (handle == 0L) return AudioProcessor.AudioFormat.NOT_SET
        return AudioProcessor.AudioFormat(outRate, ch, C.ENCODING_PCM_FLOAT)
    }

    override fun onFlush() {
        // Чистая история фильтра после перемотки или смены трека.
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = nativeCreate(ch, inRate, outRate)
        }
    }

    override fun onReset() {
        destroy()
        stage = null
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val h = handle
        val frameBytes = ch * (if (int16) 2 else 4)
        val frames = inputBuffer.remaining() / frameBytes
        if (h == 0L || frames <= 0) {
            inputBuffer.position(inputBuffer.limit())
            return
        }

        val cap = (frames.toLong() * outRate / inRate).toInt() + OUT_MARGIN
        val out = replaceOutputBuffer(cap * ch * 4)

        val src: ByteBuffer
        val off: Int
        if (inputBuffer.isDirect) {
            src = inputBuffer
            off = inputBuffer.position()
        } else {
            val need = frames * frameBytes
            var st = stage
            if (st == null || st.capacity() < need) {
                st = ByteBuffer.allocateDirect(need).order(ByteOrder.nativeOrder())
                stage = st
            }
            st.clear()
            val dup = inputBuffer.duplicate()
            dup.limit(dup.position() + need)
            st.put(dup)
            src = st
            off = 0
        }

        val produced = nativeProcess(h, src, off, frames, int16, out, cap)
        inputBuffer.position(inputBuffer.limit())

        out.position(0)
        out.limit(if (produced > 0) produced * ch * 4 else 0)
    }

    private fun destroy() {
        val h = handle
        handle = 0L
        if (h != 0L) nativeDestroy(h)
    }

    companion object {
        private const val MAX_RATE = 384000
        private const val OUT_MARGIN = 64

        private val loaded: Boolean = try {
            System.loadLibrary("enmresampler")
            true
        } catch (t: Throwable) {
            false
        }

        @JvmStatic
        private external fun nativeCreate(channels: Int, inRate: Int, outRate: Int): Long

        @JvmStatic
        private external fun nativeDestroy(handle: Long)

        @JvmStatic
        private external fun nativeProcess(
            handle: Long,
            input: ByteBuffer,
            inOffsetBytes: Int,
            inFrames: Int,
            inIsInt16: Boolean,
            output: ByteBuffer,
            outCapFrames: Int
        ): Int
    }
}
