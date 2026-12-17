package com.enmusic.app.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp

/**
 * Crossfeed для наушников: мягкий вариант Bauer / Meier.
 * Каждый канал получает в другое ухо свой сигнал через low-pass 1-го порядка (около 700 Гц) с уровнем -4,5 дБ,
 * затем общий уровень снижается (0,85), чтобы центр оставался естественным, а перегруза не было.
 * Для редких пиков, где сумма всё же выше потолка, стоит мягкое колено без щелчков.
 *
 * enabled читается при настройке цепочки: false значит, что процессор неактивен. Принимает только стерео Float 32.
 */
@OptIn(UnstableApi::class)
class CrossfeedProcessor : BaseAudioProcessor() {

    /** Читается при настройке цепочки. Смена требует перезапуска плеера (это делает HiResEngine). */
    @Volatile
    var enabled = false

    private var a = 0f
    private var lpL = 0f
    private var lpR = 0f

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (!enabled || inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT || inputAudioFormat.channelCount != 2) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        a = exp(-2.0 * Math.PI * CUTOFF_HZ / inputAudioFormat.sampleRate).toFloat()
        lpL = 0f
        lpR = 0f
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        inputBuffer.order(ByteOrder.nativeOrder())
        val frames = inputBuffer.remaining() / 8
        val out = replaceOutputBuffer(frames * 8)
        val k = a
        val b = 1f - k
        for (i in 0 until frames) {
            val l = inputBuffer.getFloat().let { if (it.isFinite()) it else 0f }
            val r = inputBuffer.getFloat().let { if (it.isFinite()) it else 0f }
            lpL = b * l + k * lpL
            lpR = b * r + k * lpR
            out.putFloat(soft(LEVEL * (l + CROSS * lpR)))
            out.putFloat(soft(LEVEL * (r + CROSS * lpL)))
        }
        inputBuffer.position(inputBuffer.limit())
        out.flip()
    }

    override fun onFlush() {
        lpL = 0f
        lpR = 0f
    }

    override fun onReset() {
        lpL = 0f
        lpR = 0f
    }

    /** Ниже KNEE сигнал не меняется, выше плавно сжимается и не превышает 1,0. */
    private fun soft(v: Float): Float {
        if (!v.isFinite()) return 0f
        val x = if (v < 0f) -v else v
        if (x <= KNEE) return v
        val t = (x - KNEE) / (1f - KNEE)
        val y = KNEE + (1f - KNEE) * (t / (1f + t))
        return if (v < 0f) -y else y
    }

    private companion object {
        const val CUTOFF_HZ = 700.0

        /** -4,5 дБ: 10^(-4,5 / 20). */
        const val CROSS = 0.5957f
        const val LEVEL = 0.85f
        const val KNEE = 0.9f
    }
}
