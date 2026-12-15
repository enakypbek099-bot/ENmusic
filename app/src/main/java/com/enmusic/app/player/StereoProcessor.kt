package com.enmusic.app.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer

/**
 * Баланс, моно и ширина сцены для стерео 16-бит и 32-бит float.
 * Для остальных форматов процессор неактивен и звук идёт без изменений.
 * Внутри обработка идёт в float в диапазоне -1..1, на выходе мягкий лимитер с потолком -1 dBFS.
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
    private var isFloat = false

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val enc = inputAudioFormat.encoding
        return if ((enc == C.ENCODING_PCM_16BIT || enc == C.ENCODING_PCM_FLOAT) && inputAudioFormat.channelCount == 2) {
            rate = inputAudioFormat.sampleRate
            isFloat = enc == C.ENCODING_PCM_FLOAT
            SpectrumTap.rate = rate
            inputAudioFormat
        } else {
            AudioProcessor.AudioFormat.NOT_SET
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        // Вход читается getShort()/getFloat(): порядок байт обязан быть native. Иначе 16-бит поток читается задом наперёд
        // и даёт цифровой шум на полной шкале (24-бит поток в эти процессоры не попадает, поэтому он чистый).
        inputBuffer.order(java.nio.ByteOrder.nativeOrder())
        val fl = isFloat
        val frameBytes = if (fl) 8 else 4
        val frames = inputBuffer.remaining() / frameBytes
        val out = replaceOutputBuffer(frames * frameBytes)
        val bal = balance
        val mn = mono
        val w = width
        val voc = vocal
        val k = if (voc < 0.999f) 1f - voc.coerceIn(0f, 1f) else 0f
        val a = Math.exp(-2.0 * Math.PI * 150.0 / rate).toFloat()
        val lg = if (bal > 0f) 1f - bal else 1f
        val rg = if (bal < 0f) 1f + bal else 1f
        val tap = SpectrumTap.enabled
        // лимитер нужен только там, где уровень может вырасти: расширение сцены и вычитание вокала
        val lim = w > 1f || k > 0f
        for (i in 0 until frames) {
            var l: Float
            var r: Float
            if (fl) {
                l = inputBuffer.getFloat()
                r = inputBuffer.getFloat()
            } else {
                l = inputBuffer.getShort() * INV_16
                r = inputBuffer.getShort() * INV_16
            }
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
            if (lim) {
                l = soft(l)
                r = soft(r)
            }
            if (tap) SpectrumTap.push((l + r) * 0.5f)
            if (fl) {
                out.putFloat(l)
                out.putFloat(r)
            } else {
                out.putShort(toShort(l))
                out.putShort(toShort(r))
            }
        }
        inputBuffer.position(inputBuffer.limit())
        out.flip()
    }

    /**
     * Мягкое колено: до KNEE сигнал не меняется, выше плавно сжимается и никогда не превышает CEIL.
     * Функция без памяти и непрерывна по производной, поэтому не даёт щелчков и хрипа.
     */
    private fun soft(v: Float): Float {
        val x = if (v < 0f) -v else v
        if (x <= KNEE) return v
        val t = (x - KNEE) / (CEIL - KNEE)
        val y = KNEE + (CEIL - KNEE) * (t / (1f + t))
        return if (v < 0f) -y else y
    }

    /** Только перевод во float -> 16 бит, с защитой от переполнения типа. */
    private fun toShort(v: Float): Short {
        val x = Math.round(v * 32768f)
        return (if (x > 32767) 32767 else if (x < -32768) -32768 else x).toShort()
    }

    private companion object {
        const val INV_16 = 1f / 32768f
        /** Потолок -1.0 dBFS. */
        const val CEIL = 0.891f
        /** Начало мягкого колена, около -3 dBFS. */
        const val KNEE = 0.7f
    }
}
