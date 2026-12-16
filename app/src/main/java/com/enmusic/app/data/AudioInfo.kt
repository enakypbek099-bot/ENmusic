package com.enmusic.app.data

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Реальные технические данные файла для экрана Now Playing.
 * Ноль или пустая строка означает «не удалось узнать»: такой пункт на экране не показывается.
 */
data class AudioInfo(
    val codec: String,
    val bitDepth: Int,
    val sampleRate: Int,
    val bitrateKbps: Int,
    val channels: Int,
    val lossless: Boolean,
    val album: String
) {
    val hiRes: Boolean get() = lossless && (sampleRate > 48000 || bitDepth > 16)

    /** Строка вида «FLAC · 24-бит · 44.1 kHz · 1736 kbps · Стерео». */
    fun techLine(): String {
        val parts = ArrayList<String>(5)
        if (codec.isNotEmpty()) parts.add(codec)
        if (bitDepth > 0) parts.add("$bitDepth-бит")
        if (sampleRate > 0) parts.add(rateLabel(sampleRate))
        if (bitrateKbps > 0) parts.add("$bitrateKbps kbps")
        when (channels) {
            0 -> {}
            1 -> parts.add("Моно")
            2 -> parts.add("Стерео")
            else -> parts.add("$channels кан.")
        }
        return parts.joinToString(" · ")
    }

    private fun rateLabel(hz: Int): String {
        val k = hz / 1000.0
        return if (hz % 1000 == 0) "${hz / 1000} kHz" else "${"%.1f".format(java.util.Locale.US, k)} kHz"
    }
}

object AudioInfoReader {
    private val cache = ConcurrentHashMap<String, AudioInfo>()

    fun peek(t: Track): AudioInfo? = cache[t.id]

    /** Читает формат из самого файла. Для онлайн-треков (нет файла) возвращает null. */
    suspend fun load(ctx: Context, t: Track): AudioInfo? {
        cache[t.id]?.let { return it }
        if (t.online || t.uri.isBlank()) return null
        val info = withContext(Dispatchers.IO) {
            try {
                read(ctx, t)
            } catch (e: Exception) {
                null
            }
        }
        if (info != null) cache[t.id] = info
        return info
    }

    private fun read(ctx: Context, t: Track): AudioInfo? {
        val uri = Uri.parse(t.uri)
        val ext = t.ext
        val album = readAlbum(ctx, uri)
        return when (ext) {
            "flac" -> readFlac(ctx, uri, album)
            "wav" -> readWav(ctx, uri, album)
            else -> readGeneric(ctx, uri, t, album)
        }
    }

    private fun readAlbum(ctx: Context, uri: Uri): String {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(ctx, uri)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)?.trim().orEmpty()
        } catch (e: Exception) {
            ""
        } finally {
            try {
                r.release()
            } catch (e: Exception) {
            }
        }
    }

    private fun fileSize(ctx: Context, uri: Uri): Long = try {
        ctx.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0L
    } catch (e: Exception) {
        0L
    }

    private fun readAt(ch: java.nio.channels.FileChannel, from: Long, len: Int): ByteArray {
        val buf = ByteBuffer.allocate(len)
        var pos = from
        while (buf.hasRemaining()) {
            val n = ch.read(buf, pos)
            if (n < 0) break
            pos += n
        }
        return buf.array().copyOf(buf.position())
    }

    private fun readFlac(ctx: Context, uri: Uri, album: String): AudioInfo? {
        ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            FileInputStream(pfd.fileDescriptor).use { fis ->
                val ch = fis.channel
                val size = ch.size()
                var start = 0L
                val h = readAt(ch, 0L, 10)
                if (h.size >= 10 && h[0] == 'I'.code.toByte() && h[1] == 'D'.code.toByte() && h[2] == '3'.code.toByte()) {
                    start = 10L + (((h[6].toInt() and 0x7F) shl 21) or ((h[7].toInt() and 0x7F) shl 14) or
                        ((h[8].toInt() and 0x7F) shl 7) or (h[9].toInt() and 0x7F))
                }
                val b = readAt(ch, start, 42)
                if (b.size < 26 || b[0] != 'f'.code.toByte() || b[1] != 'L'.code.toByte()) return null
                val sr = ((b[18].toInt() and 255) shl 12) or ((b[19].toInt() and 255) shl 4) or ((b[20].toInt() and 255) shr 4)
                val chn = ((b[20].toInt() shr 1) and 7) + 1
                val bits = (((b[20].toInt() and 1) shl 4) or ((b[21].toInt() and 255) shr 4)) + 1
                val total = ((b[21].toLong() and 15L) shl 32) or
                    ((b[22].toLong() and 255L) shl 24) or ((b[23].toLong() and 255L) shl 16) or
                    ((b[24].toLong() and 255L) shl 8) or (b[25].toLong() and 255L)
                // Начало аудиокадров: пропускаем блоки метаданных (теги, обложка), чтобы битрейт не завышался
                var pos = start + 4
                var guard = 0
                while (guard++ < 64) {
                    val bh = readAt(ch, pos, 4)
                    if (bh.size < 4) break
                    val len = ((bh[1].toInt() and 255) shl 16) or ((bh[2].toInt() and 255) shl 8) or (bh[3].toInt() and 255)
                    pos += 4L + len
                    if ((bh[0].toInt() and 0x80) != 0) break
                }
                val audioBytes = (size - pos).coerceAtLeast(0L)
                val kbps = if (sr > 0 && total > 0 && audioBytes > 0) {
                    (audioBytes * 8.0 * sr / total / 1000.0).toInt()
                } else 0
                return AudioInfo("FLAC", bits, sr, kbps, chn, true, album)
            }
        }
        return null
    }

    private fun le32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 255) or ((b[o + 1].toInt() and 255) shl 8) or
            ((b[o + 2].toInt() and 255) shl 16) or ((b[o + 3].toInt() and 255) shl 24)

    private fun le16(b: ByteArray, o: Int): Int = (b[o].toInt() and 255) or ((b[o + 1].toInt() and 255) shl 8)

    private fun readWav(ctx: Context, uri: Uri, album: String): AudioInfo? {
        val b = ctx.contentResolver.openInputStream(uri)?.use { s ->
            val buf = ByteArray(4096)
            var off = 0
            while (off < buf.size) {
                val r = s.read(buf, off, buf.size - off)
                if (r < 0) break
                off += r
            }
            buf.copyOf(off)
        } ?: return null
        var p = 12
        while (p + 8 <= b.size) {
            val id = String(b, p, 4, Charsets.ISO_8859_1)
            val z = le32(b, p + 4)
            if (id == "fmt ") {
                if (p + 24 > b.size) return null
                val chn = le16(b, p + 10)
                val sr = le32(b, p + 12)
                val bits = le16(b, p + 22)
                val kbps = (sr.toLong() * bits * chn / 1000L).toInt()
                return AudioInfo("WAV", bits, sr, kbps, chn, true, album)
            }
            if (z < 0) return null
            p += 8 + z + (z and 1)
        }
        return null
    }

    /** MP3, M4A (AAC или ALAC), OGG, OPUS и прочее: формат берём у системы. */
    private fun readGeneric(ctx: Context, uri: Uri, t: Track, album: String): AudioInfo? {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(ctx, uri, null)
            var f: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val tf = ex.getTrackFormat(i)
                if ((tf.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) {
                    f = tf
                    break
                }
            }
            if (f == null) return null
            val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
            val sr = if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) f.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
            val chn = if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0
            var bps = if (f.containsKey(MediaFormat.KEY_BIT_RATE)) f.getInteger(MediaFormat.KEY_BIT_RATE) else 0
            if (bps <= 0 && f.containsKey(MediaFormat.KEY_DURATION)) {
                val durUs = f.getLong(MediaFormat.KEY_DURATION)
                val size = fileSize(ctx, uri)
                if (durUs > 0 && size > 0) bps = (size * 8.0 * 1_000_000.0 / durUs).toInt()
            }
            val alac = mime.contains("alac") || t.ext == "alac" || ((t.ext == "m4a" || t.ext == "mp4") && (t.q == "CD" || t.q == "HI-RES"))
            val codec = when {
                alac -> "ALAC"
                mime.contains("mp4a") || mime.contains("aac") -> "AAC"
                mime.contains("mpeg") -> "MP3"
                mime.contains("opus") -> "OPUS"
                mime.contains("vorbis") -> "OGG"
                else -> t.ext.uppercase()
            }
            var depth = 0
            if (alac && android.os.Build.VERSION.SDK_INT >= 24 && f.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                depth = when (f.getInteger(MediaFormat.KEY_PCM_ENCODING)) {
                    2 -> 16 // ENCODING_PCM_16BIT
                    21 -> 24 // ENCODING_PCM_24BIT_PACKED
                    22 -> 32 // ENCODING_PCM_32BIT
                    else -> 0
                }
            }
            return AudioInfo(codec, depth, sr, (bps / 1000), chn, alac, album)
        } finally {
            try {
                ex.release()
            } catch (e: Exception) {
            }
        }
    }
}
