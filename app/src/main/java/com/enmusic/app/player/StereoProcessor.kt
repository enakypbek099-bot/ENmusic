package com.enmusic.app.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer

/**
 * Баланс, моно и ширина сцены для 16-битного стерео.
 * Для остальных форматов процессор неактивен и звук идёт без изменений.
 */
@OptIn(UnstableApi::class)
class StereoProcessor : BaseAudioProcessor() {
    @Volatile
    var balance: Float = 0f

    @Volatile
    var mono: Boolean = false

    @Volatile
    var width: Float = 1f

    /** 1 = без изменений, 0 = вокал убран (середина стерео вычитается, бас остаётся). */
    @Volatile
    var vocal: Float = 1f

    private var rate = 44100
    private var low = 0f

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        return if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT && inputAudioFormat.channelCount == 2) {
            rate = inputAudioFormat.sampleRate
            SpectrumTap.rate = rate
            inputAudioFormat
        } else {
            AudioProcessor.AudioFormat.NOT_SET
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val frames = inputBuffer.remaining() / 4
        val out = replaceOutputBuffer(frames * 4)
        val bal = balance
        val mn = mono
        val w = width
        val voc = vocal
        val k = if (voc < 0.999f) 1f - voc.coerceIn(0f, 1f) else 0f
        val a = Math.exp(-2.0 * Math.PI * 150.0 / rate).toFloat()
        val lg = if (bal > 0f) 1f - bal else 1f
        val rg = if (bal < 0f) 1f + bal else 1f
        val tap = SpectrumTap.enabled
        for (i in 0 until frames) {
            var l = inputBuffer.getShort().toFloat()
            var r = inputBuffer.getShort().toFloat()
            if (k > 0f) {
                val side = l - r
                low = a * low + (1f - a) * (0.5f * (l + r))
                val wet = (side + low) * k * 1.6f
                l = l * (1f - k) + wet
                r = r * (1f - k) + wet
            }
            if (w != 1f) {
                val m = (l + r) * 0.5f
                val s = (l - r) * 0.5f * w
                l = m + s
                r = m - s
            }
            l *= lg
            r *= rg
            if (mn) {
                val m = (l + r) * 0.5f
                l = m
                r = m
            }
            if (tap) SpectrumTap.push((l + r) * (0.5f / 32768f))
            out.putShort(clip(l))
            out.putShort(clip(r))
        }
        inputBuffer.position(inputBuffer.limit())
        out.flip()
    }

    private fun clip(v: Float): Short {
        val x = Math.round(v)
        return (if (x > 32767) 32767 else if (x < -32768) -32768 else x).toShort()
    }
}
