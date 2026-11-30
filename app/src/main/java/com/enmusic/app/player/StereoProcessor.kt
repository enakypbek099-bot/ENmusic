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

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        return if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT && inputAudioFormat.channelCount == 2) {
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
        val lg = if (bal > 0f) 1f - bal else 1f
        val rg = if (bal < 0f) 1f + bal else 1f
        for (i in 0 until frames) {
            var l = inputBuffer.getShort().toFloat()
            var r = inputBuffer.getShort().toFloat()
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
