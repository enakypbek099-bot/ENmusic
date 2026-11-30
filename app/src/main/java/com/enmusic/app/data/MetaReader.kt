package com.enmusic.app.data

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri

data class Meta(val title: String?, val artist: String?, val genre: String?)

object MetaReader {
    fun read(ctx: Context, uri: Uri): Meta {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(ctx, uri)
            val genre = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE)
                ?.replace(Regex("\\(\\d+\\)"), "")
                ?.trim()
                ?.takeIf { it.isNotEmpty() && !it.all { c -> c.isDigit() } }
            Meta(
                title = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.trim()?.takeIf { it.isNotEmpty() },
                artist = (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                    ?: r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST))?.trim()?.takeIf { it.isNotEmpty() },
                genre = genre
            )
        } catch (e: Exception) {
            Meta(null, null, null)
        } finally {
            try {
                r.release()
            } catch (e: Exception) {
            }
        }
    }

    private fun head(ctx: Context, uri: Uri, n: Int): ByteArray? {
        return try {
            ctx.contentResolver.openInputStream(uri)?.use { s ->
                val buf = ByteArray(n)
                var off = 0
                while (off < n) {
                    val r = s.read(buf, off, n - off)
                    if (r < 0) break
                    off += r
                }
                buf.copyOf(off)
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun le32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 255) or ((b[o + 1].toInt() and 255) shl 8) or
            ((b[o + 2].toInt() and 255) shl 16) or ((b[o + 3].toInt() and 255) shl 24)

    private fun le16(b: ByteArray, o: Int): Int = (b[o].toInt() and 255) or ((b[o + 1].toInt() and 255) shl 8)

    fun quality(ctx: Context, uri: Uri, ext: String): String {
        when (ext) {
            "alac" -> return "CD"
            "flac" -> {
                val b = head(ctx, uri, 64) ?: return ""
                if (b.size < 30 || b[0] != 'f'.code.toByte() || b[1] != 'L'.code.toByte()) return ""
                val sr = ((b[18].toInt() and 255) shl 12) or ((b[19].toInt() and 255) shl 4) or ((b[20].toInt() and 255) shr 4)
                val bits = (((b[20].toInt() and 1) shl 4) or ((b[21].toInt() and 255) shr 4)) + 1
                return if (sr > 48000 || bits > 16) "HI-RES" else "CD"
            }
            "wav" -> {
                val b = head(ctx, uri, 4096) ?: return ""
                var p = 12
                while (p + 8 <= b.size) {
                    val id = String(b, p, 4, Charsets.ISO_8859_1)
                    val z = le32(b, p + 4)
                    if (id == "fmt ") {
                        if (p + 24 > b.size) return ""
                        val sr = le32(b, p + 12)
                        val bits = le16(b, p + 22)
                        return if (sr > 48000 || bits > 16) "HI-RES" else "CD"
                    }
                    if (z < 0) return ""
                    p += 8 + z + (z and 1)
                }
                return ""
            }
        }
        return ""
    }
}
