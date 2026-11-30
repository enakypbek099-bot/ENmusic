package com.enmusic.app.data

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

data class Meta(val title: String?, val artist: String?, val genre: String?)

data class Probe(val q: String, val atmos: Boolean, val exp: Boolean)

object MetaReader {
    private class Sn(val q: String, val atmos: Boolean)

    private class At(val n: String, val s: Int, val e: Int)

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

    private fun be32(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 255) shl 24) or ((b[o + 1].toInt() and 255) shl 16) or
            ((b[o + 2].toInt() and 255) shl 8) or (b[o + 3].toInt() and 255)

    private fun be32u(b: ByteArray, o: Int): Long = be32(b, o).toLong() and 0xFFFFFFFFL

    private fun hiOrCd(sr: Int, bits: Int): String = if (sr > 48000 || bits > 16) "HI-RES" else "CD"

    private fun flacQuality(ctx: Context, uri: Uri): String {
        val b = head(ctx, uri, 64) ?: return "CD"
        if (b.size < 30 || b[0] != 'f'.code.toByte() || b[1] != 'L'.code.toByte()) return "CD"
        val sr = ((b[18].toInt() and 255) shl 12) or ((b[19].toInt() and 255) shl 4) or ((b[20].toInt() and 255) shr 4)
        val bits = (((b[20].toInt() and 1) shl 4) or ((b[21].toInt() and 255) shr 4)) + 1
        return hiOrCd(sr, bits)
    }

    private fun wavQuality(ctx: Context, uri: Uri): String {
        val b = head(ctx, uri, 4096) ?: return "CD"
        var p = 12
        while (p + 8 <= b.size) {
            val id = String(b, p, 4, Charsets.ISO_8859_1)
            val z = le32(b, p + 4)
            if (id == "fmt ") {
                if (p + 24 > b.size) return "CD"
                return hiOrCd(le32(b, p + 12), le16(b, p + 22))
            }
            if (z < 0) return "CD"
            p += 8 + z + (z and 1)
        }
        return "CD"
    }

    private fun readAt(ch: FileChannel, from: Long, len: Int): ByteArray {
        val buf = ByteBuffer.allocate(len)
        var pos = from
        while (buf.hasRemaining()) {
            val n = ch.read(buf, pos)
            if (n < 0) break
            pos += n
        }
        return buf.array().copyOf(buf.position())
    }

    private fun indexOf4(x: ByteArray, s: String): Int {
        val a = s[0].code.toByte()
        val b = s[1].code.toByte()
        val c = s[2].code.toByte()
        val d = s[3].code.toByte()
        var i = 0
        while (i < x.size - 3) {
            if (x[i] == a && x[i + 1] == b && x[i + 2] == c && x[i + 3] == d) return i
            i++
        }
        return -1
    }

    private fun sniff(ch: FileChannel, size: Long): Sn {
        val n = 2097152L
        val chunks = ArrayList<ByteArray>()
        chunks.add(readAt(ch, 0L, minOf(size, n).toInt()))
        if (size > n) chunks.add(readAt(ch, size - n, n.toInt()))
        for (x in chunks) {
            if (indexOf4(x, "ec-3") >= 0) {
                val d = indexOf4(x, "dec3")
                val sz = if (d >= 4) be32(x, d - 4) else 0
                return if (sz >= 15) Sn("", true) else Sn("DD+", false)
            }
            if (indexOf4(x, "ac-4") >= 0) return Sn("", true)
            if (indexOf4(x, "alac") >= 0) return Sn("CD", false)
            if (indexOf4(x, "mp4a") >= 0) return Sn("AAC", false)
        }
        return Sn("", false)
    }

    private fun atoms(b: ByteArray, s0: Int, e: Int): List<At> {
        val out = ArrayList<At>()
        var s = s0
        while (s + 8 <= e) {
            val z = be32(b, s)
            if (z < 8) break
            out.add(At(String(b, s + 4, 4, Charsets.ISO_8859_1), s + 8, minOf(s + z, e)))
            s += z
        }
        return out
    }

    private fun moovExplicit(b: ByteArray): Boolean {
        val u = atoms(b, 0, b.size).firstOrNull { it.n == "udta" } ?: return false
        val m = atoms(b, u.s, u.e).firstOrNull { it.n == "meta" } ?: return false
        val il = atoms(b, m.s + 4, m.e).firstOrNull { it.n == "ilst" } ?: return false
        for (a in atoms(b, il.s, il.e)) {
            if (a.n != "rtng") continue
            val d = atoms(b, a.s, a.e).firstOrNull { it.n == "data" } ?: continue
            val i = d.s + 8
            if (i < d.e) {
                val v = b[i].toInt() and 255
                if (v == 1 || v == 4) return true
            }
        }
        return false
    }

    private fun explicitMp4(ch: FileChannel, size: Long): Boolean {
        var pos = 0L
        var guard = 0
        while (pos + 8 < size && guard < 64) {
            guard++
            val h = readAt(ch, pos, 16)
            if (h.size < 8) break
            var z = be32u(h, 0)
            val name = String(h, 4, 4, Charsets.ISO_8859_1)
            var hd = 8
            if (z == 1L) {
                if (h.size < 16) break
                z = be32u(h, 8) * 4294967296L + be32u(h, 12)
                hd = 16
            } else if (z == 0L) {
                z = size - pos
            }
            if (z < 8) break
            if (name == "moov") {
                val len = z - hd
                if (len <= 0L || len > 67108864L) return false
                return moovExplicit(readAt(ch, pos + hd, len.toInt()))
            }
            pos += z
        }
        return false
    }

    private fun explicitFlac(ch: FileChannel, size: Long): Boolean {
        var pos = 4L
        var last = false
        var guard = 0
        while (!last && pos < size && guard < 64) {
            guard++
            val h = readAt(ch, pos, 4)
            if (h.size < 4) break
            last = (h[0].toInt() and 128) != 0
            val ty = h[0].toInt() and 127
            val len = ((h[1].toInt() and 255) shl 16) or ((h[2].toInt() and 255) shl 8) or (h[3].toInt() and 255)
            pos += 4
            if (ty == 4 && len in 8..16777216) {
                val c = readAt(ch, pos, len)
                var o = le32(c, 0) + 4
                val n = le32(c, o)
                o += 4
                for (k in 0 until n) {
                    if (o + 4 > c.size) break
                    val l = le32(c, o)
                    o += 4
                    if (l < 0 || o + l > c.size) break
                    val t = String(c, o, l, Charsets.UTF_8)
                    o += l
                    val q = t.indexOf('=')
                    if (q < 0) continue
                    if (t.substring(0, q).uppercase() == "ITUNESADVISORY" && t.substring(q + 1) == "1") return true
                }
                return false
            }
            pos += len
        }
        return false
    }

    fun probe(ctx: Context, uri: Uri, ext: String): Probe {
        var q = when (ext) {
            "flac" -> flacQuality(ctx, uri)
            "wav" -> wavQuality(ctx, uri)
            "alac" -> "CD"
            "m4a", "mp4", "aac" -> "M4A"
            "mp3" -> "MP3"
            else -> ext.uppercase()
        }
        var atmos = false
        var exp = false
        try {
            ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                FileInputStream(pfd.fileDescriptor).use { fis ->
                    val ch = fis.channel
                    val size = ch.size()
                    val h = readAt(ch, 0L, 12)
                    if (h.size >= 8) {
                        val tag = String(h, 0, 4, Charsets.ISO_8859_1)
                        val box = String(h, 4, 4, Charsets.ISO_8859_1)
                        if (tag == "fLaC") {
                            exp = explicitFlac(ch, size)
                        } else if (box == "ftyp") {
                            exp = explicitMp4(ch, size)
                            val sn = sniff(ch, size)
                            if (sn.atmos) atmos = true else if (sn.q.isNotEmpty()) q = sn.q
                        }
                    }
                }
            }
        } catch (e: Exception) {
        }
        return Probe(q, atmos, exp)
    }
}
