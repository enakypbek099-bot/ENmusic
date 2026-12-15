package com.enmusic.app.player

import android.content.Context
import android.media.AudioFormat
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector

/**
 * MediaCodec-рендерер, который сам определяет PCM-кодировку выхода декодера для 16-битных потоков.
 *
 * Media3 просит у декодера Float (KEY_PCM_ENCODING = ENCODING_PCM_FLOAT), если sink принимает float напрямую.
 * Некоторые декодеры (Samsung FLAC/ALAC) игнорируют этот ключ и отдают 16-бит целые, а рендерер считает, что пришёл float:
 * целые читаются как float, на выходе полношкальный цифровой шум. 24-битные файлы и AAC/Opus при этом чистые.
 * Для источника с pcmEncoding = 16 бит декодеру прямо задаётся 16-бит выход, так формат декодера и sink совпадают.
 * Остальные форматы не затрагиваются. Входящий и итоговый формат пишутся в лог (тег PcmSafeRenderer).
 */
@UnstableApi
class PcmSafeAudioRenderer(
    context: Context,
    selector: MediaCodecSelector,
    enableDecoderFallback: Boolean,
    eventHandler: Handler?,
    eventListener: AudioRendererEventListener?,
    sink: AudioSink
) : MediaCodecAudioRenderer(context, selector, enableDecoderFallback, eventHandler, eventListener, sink) {

    override fun getMediaFormat(
        format: Format,
        codecMimeType: String,
        codecMaxInputSize: Int,
        codecOperatingRate: Float
    ): MediaFormat {
        val mf = super.getMediaFormat(format, codecMimeType, codecMaxInputSize, codecOperatingRate)
        if (Build.VERSION.SDK_INT >= 24 && format.pcmEncoding == C.ENCODING_PCM_16BIT) {
            mf.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        }
        Log.i(
            TAG,
            "decoder in: codec=$codecMimeType rate=${format.sampleRate} ch=${format.channelCount} srcPcmEnc=${format.pcmEncoding} " +
                "requestedPcmEnc=${pcmKey(mf)}"
        )
        return mf
    }

    override fun onOutputFormatChanged(format: Format, mediaFormat: MediaFormat?) {
        Log.i(
            TAG,
            "decoder out: rate=${mediaFormat?.intKey(MediaFormat.KEY_SAMPLE_RATE)} ch=${mediaFormat?.intKey(MediaFormat.KEY_CHANNEL_COUNT)} " +
                "pcmEnc=${mediaFormat?.let { pcmKey(it) }} sourcePcmEnc=${format.pcmEncoding}"
        )
        super.onOutputFormatChanged(format, mediaFormat)
    }

    private fun pcmKey(mf: MediaFormat): Int? =
        if (Build.VERSION.SDK_INT >= 24) mf.intKey(MediaFormat.KEY_PCM_ENCODING) else null

    private fun MediaFormat.intKey(k: String): Int? = if (containsKey(k)) getInteger(k) else null

    private companion object {
        const val TAG = "PcmSafeRenderer"
    }
}
