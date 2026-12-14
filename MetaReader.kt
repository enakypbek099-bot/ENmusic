package com.enmusic.app.data

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.abs

data class Meta(
    val title: String?,
    val artist: String?,
    val genre: String?,
    // ReplayGain 2.0 / R128 из тегов. NaN: тега нет. Gain в дБ (опора -18 LUFS), peak линейный.
    val rgTrackGain: Float = Float.NaN,
    val rgTrackPeak: Float = Float.NaN,
    val rgAlbumGain: Float = Float.NaN,
    val rgAlbumPeak: Float = Float.NaN
)

data class Probe(val q: String, val atmos: Boolean, val exp: Boolean)

object MetaReader {
    private class Sn(val q: String, val atmos: Boolean)

    private class At(val n: String, val s: Int, val e: Int)

    fun read(ctx: Context, uri: Uri): Meta {
        val rg = readRg(ctx, uri)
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
                genre = genre,
                rgTrackGain = rg.tg,
                rgTrackPeak = rg.tp,
                rgAlbumGain = rg.ag,
                rgAlbumPeak = rg.ap
            )
        } catch (e: Exception) {
            Meta(null, null, null, rg.tg, rg.tp, rg.ag, rg.ap)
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

    // ───────────────────────── ReplayGain ─────────────────────────

    /** Читаем только начало файла и сами теги: буферы не больше 256 КБ (MP4: отдельные атомы до 8 КБ). */
    private const val RG_HEAD = 262144

    private class Rg {
        var tg = Float.NaN
        var tp = Float.NaN
        var ag = Float.NaN
        var ap = Float.NaN
        private var r128t = Float.NaN
        private var r128a = Float.NaN

        /** Принимает пару «поле = значение» из любого контейнера. Имена регистронезависимы, чужие поля игнорируются. */
        fun put(key: String, value: String) {
            when (key.trim().uppercase()) {
                "REPLAYGAIN_TRACK_GAIN" -> tg = parseGain(value)
                "REPLAYGAIN_TRACK_PEAK" -> tp = parsePeak(value)
                "REPLAYGAIN_ALBUM_GAIN" -> ag = parseGain(value)
                "REPLAYGAIN_ALBUM_PEAK" -> ap = parsePeak(value)
                // Opus: Q7.8 дБ относительно -23 LUFS. ReplayGain опирается на -18 LUFS, отсюда +5 дБ.
                "R128_TRACK_GAIN" -> r128t = parseR128(value)
                "R128_ALBUM_GAIN" -> r128a = parseR128(value)
            }
        }

        /** R128 подставляется, только если обычных тегов ReplayGain нет. */
        fun done() {
            if (tg.isNaN()) tg = r128t
            if (ag.isNaN()) ag = r128a
        }

        private fun parseGain(v: String): Float {
            val m = GAIN_RE.find(v) ?: return Float.NaN
            val f = m.value.replace(',', '.').toFloatOrNull() ?: return Float.NaN
            return if (f.isFinite() && abs(f) <= 100f) f else Float.NaN
        }

        private fun parsePeak(v: String): Float {
            val m = GAIN_RE.find(v) ?: return Float.NaN
            val f = m.value.replace(',', '.').toFloatOrNull() ?: return Float.NaN
            return if (f.isFinite() && f >= 0f && f < 1000f) f else Float.NaN
        }

        private fun parseR128(v: String): Float {
            val q = v.trim().toIntOrNull() ?: return Float.NaN
            val f = q / 256.0f + 5.0f
            return if (abs(f) <= 100f) f else Float.NaN
        }
    }

    private val GAIN_RE = Regex("[-+]?\\d+(?:[.,]\\d+)?(?:[eE][-+]?\\d+)?")

    private fun readRg(ctx: Context, uri: Uri): Rg {
        val rg = Rg()
        try {
            ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                FileInputStream(pfd.fileDescriptor).use { fis ->
                    val ch = fis.channel
                    val size = ch.size()
                    val h = readAt(ch, 0L, 12)
                    if (h.size >= 8) {
                        val tag4 = String(h, 0, 4, Charsets.ISO_8859_1)
                        when {
                            tag4 == "fLaC" -> flacRg(ch, size, rg)
                            tag4 == "OggS" -> oggRg(readAt(ch, 0L, minOf(size, RG_HEAD.toLong()).toInt()), rg)
                            h[0] == 'I'.code.toByte() && h[1] == 'D'.code.toByte() && h[2] == '3'.code.toByte() -> id3Rg(ch, size, rg)
                            String(h, 4, 4, Charsets.ISO_8859_1) == "ftyp" -> mp4Rg(ch, size, rg)
                        }
                    }
                }
            }
        } catch (e: Exception) {
        }
        rg.done()
        return rg
    }

    private fun indexOfBytes(x: ByteArray, p: ByteArray): Int {
        if (p.isEmpty() || x.size < p.size) return -1
        var i = 0
        while (i <= x.size - p.size) {
            var k = 0
            while (k < p.size && x[i + k] == p[k]) k++
            if (k == p.size) return i
            i++
        }
        return -1
    }

    /** Vorbis comment: длина производителя, он сам, число полей, затем [длина, «ПОЛЕ=значение»] (little-endian). */
    private fun vorbisComments(b: ByteArray, start: Int, end: Int, rg: Rg) {
        var o = start
        if (o < 0 || o + 4 > end) return
        val vl = le32(b, o)
        o += 4
        if (vl < 0 || o.toLong() + vl > end) return
        o += vl
        if (o + 4 > end) return
        val n = le32(b, o)
        o += 4
        var i = 0
        while (i < n && i < 1024 && o + 4 <= end) {
            val l = le32(b, o)
            o += 4
            if (l < 0 || o.toLong() + l > end) break
            // Длинные поля (обложка в base64) не декодируем.
            if (l in 3..4096) {
                val t = String(b, o, l, Charsets.UTF_8)
                val q = t.indexOf('=')
                if (q > 0) rg.put(t.substring(0, q), t.substring(q + 1))
            }
            o += l
            i++
        }
    }

    private fun flacRg(ch: FileChannel, size: Long, rg: Rg) {
        var pos = 4L
        var last = false
        var guard = 0
        while (!last && pos + 4 <= size && guard < 64) {
            guard++
            val h = readAt(ch, pos, 4)
            if (h.size < 4) break
            last = (h[0].toInt() and 128) != 0
            val ty = h[0].toInt() and 127
            val len = ((h[1].toInt() and 255) shl 16) or ((h[2].toInt() and 255) shl 8) or (h[3].toInt() and 255)
            pos += 4
            if (ty == 4) {
                if (len in 8..RG_HEAD) {
                    val c = readAt(ch, pos, len)
                    vorbisComments(c, 0, c.size, rg)
                }
                return
            }
            pos += len
        }
    }

    /** Склеивает данные страниц Ogg из начала файла и ищет заголовок комментариев Opus («OpusTags») или Vorbis (тип 3 + «vorbis»). */
    private fun oggRg(b: ByteArray, rg: Rg) {
        val bo = java.io.ByteArrayOutputStream()
        var p = 0
        while (p + 27 <= b.size) {
            if (b[p] != 'O'.code.toByte() || b[p + 1] != 'g'.code.toByte() ||
                b[p + 2] != 'g'.code.toByte() || b[p + 3] != 'S'.code.toByte()
            ) break
            val ns = b[p + 26].toInt() and 255
            if (p + 27 + ns > b.size) break
            var pl = 0
            for (i in 0 until ns) pl += b[p + 27 + i].toInt() and 255
            val ds = p + 27 + ns
            val de = minOf(ds + pl, b.size)
            if (de > ds) bo.write(b, ds, de - ds)
            p = ds + pl
        }
        val d = bo.toByteArray()
        val opus = indexOfBytes(d, "OpusTags".toByteArray(Charsets.ISO_8859_1))
        if (opus >= 0) {
            vorbisComments(d, opus + 8, d.size, rg)
            return
        }
        val vb = indexOfBytes(d, byteArrayOf(3, 'v'.code.toByte(), 'o'.code.toByte(), 'r'.code.toByte(), 'b'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte()))
        if (vb >= 0) vorbisComments(d, vb + 7, d.size, rg)
    }

    private fun syncsafe(b: ByteArray, o: Int): Int {
        if (o < 0 || o + 4 > b.size) return -1
        return ((b[o].toInt() and 127) shl 21) or ((b[o + 1].toInt() and 127) shl 14) or
            ((b[o + 2].toInt() and 127) shl 7) or (b[o + 3].toInt() and 127)
    }

    /** Снимает unsynchronisation: пара FF 00 превращается в FF. */
    private fun unsync(b: ByteArray, s: Int, e: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(e - s)
        var i = s
        while (i < e) {
            val v = b[i]
            out.write(v.toInt())
            if (v == 0xFF.toByte() && i + 1 < e && b[i + 1] == 0.toByte()) i++
            i++
        }
        return out.toByteArray()
    }

    private fun id3Decode(b: ByteArray, s: Int, e: Int, enc: Int): String {
        if (e <= s) return ""
        val cs = when (enc) {
            1 -> Charsets.UTF_16
            2 -> Charsets.UTF_16BE
            3 -> Charsets.UTF_8
            else -> Charsets.ISO_8859_1
        }
        return String(b, s, e - s, cs).trimEnd('\u0000')
    }

    /** TXXX: [кодировка][описание][ноль][значение]. Ноль один байт для кодировок 0 и 3 и два байта (по чётному смещению) для 1 и 2. */
    private fun txxx(b: ByteArray, s: Int, e: Int, rg: Rg) {
        if (e - s < 2) return
        val enc = b[s].toInt() and 255
        val wide = enc == 1 || enc == 2
        var i = s + 1
        var sep = -1
        while (i < e) {
            if (wide) {
                if (i + 1 < e && b[i] == 0.toByte() && b[i + 1] == 0.toByte() && (i - (s + 1)) % 2 == 0) {
                    sep = i
                    break
                }
                i += 2
            } else {
                if (b[i] == 0.toByte()) {
                    sep = i
                    break
                }
                i++
            }
        }
        if (sep < 0) return
        val desc = id3Decode(b, s + 1, sep, enc)
        val value = id3Decode(b, sep + (if (wide) 2 else 1), e, enc)
        rg.put(desc, value)
    }

    private fun id3Rg(ch: FileChannel, size: Long, rg: Rg) {
        val h = readAt(ch, 0L, 10)
        if (h.size < 10) return
        val ver = h[3].toInt() and 255
        if (ver != 3 && ver != 4) return
        val flags = h[5].toInt() and 255
        val tsz = syncsafe(h, 6)
        if (tsz <= 0) return
        val n = minOf(tsz.toLong(), size - 10, (RG_HEAD - 10).toLong()).toInt()
        if (n <= 0) return
        var b = readAt(ch, 10L, n)
        // В ID3v2.3 unsynchronisation действует на весь тег, в ID3v2.4 — на отдельные кадры.
        if (ver == 3 && (flags and 0x80) != 0) b = unsync(b, 0, b.size)
        var o = 0
        if ((flags and 0x40) != 0) {
            o = if (ver == 4) syncsafe(b, 0) else if (b.size >= 4) 4 + be32(b, 0) else -1
            if (o < 0 || o > b.size) return
        }
        while (o + 10 <= b.size) {
            if (b[o] == 0.toByte()) break
            val id = String(b, o, 4, Charsets.ISO_8859_1)
            val fs = if (ver == 4) syncsafe(b, o + 4) else be32(b, o + 4)
            val ff = b[o + 9].toInt() and 255
            o += 10
            if (fs < 0 || o.toLong() + fs > b.size) break
            if (id == "TXXX") {
                var s = o
                var e = o + fs
                var usable = true
                var data = b
                if (ver == 4) {
                    if ((ff and 0x0C) != 0) usable = false // сжатие или шифрование
                    if ((ff and 0x01) != 0) s += 4 // индикатор длины данных
                    if (usable && (ff and 0x02) != 0) {
                        data = unsync(b, s, e)
                        s = 0
                        e = data.size
                    }
                }
                if (usable && s < e) txxx(data, s, e, rg)
            }
            o += fs
        }
    }

    /** Обходит заголовки атомов в [from, to) и вызывает f(имя, начало данных, конец). true из f: остановить обход. */
    private fun eachBox(ch: FileChannel, from: Long, to: Long, f: (String, Long, Long) -> Boolean) {
        var pos = from
        var guard = 0
        while (pos + 8 <= to && guard < 4096) {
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
                z = to - pos
            }
            if (z < hd) break
            val end = minOf(pos + z, to)
            if (f(name, pos + hd, end)) return
            pos += z
        }
    }

    private fun findBox(ch: FileChannel, from: Long, to: Long, name: String): LongArray? {
        var r: LongArray? = null
        eachBox(ch, from, to) { n, s, e ->
            if (n == name) {
                r = longArrayOf(s, e)
                true
            } else {
                false
            }
        }
        return r
    }

    /** moov/udta/meta/ilst, затем только атомы «----» (iTunes freeform: mean, name, data). Обложка (covr) не читается. */
    private fun mp4Rg(ch: FileChannel, size: Long, rg: Rg) {
        var s = 0L
        var e = size
        for (name in arrayOf("moov", "udta", "meta", "ilst")) {
            val a = findBox(ch, s, e, name) ?: return
            s = a[0]
            e = a[1]
            if (name == "meta") s += 4 // версия и флаги
        }
        eachBox(ch, s, e) { n, ds, de ->
            if (n == "----" && de - ds in 16L..8192L) {
                val b = readAt(ch, ds, (de - ds).toInt())
                var nm: String? = null
                var v: String? = null
                for (a in atoms(b, 0, b.size)) {
                    when (a.n) {
                        "name" -> if (a.s + 4 <= a.e) nm = String(b, a.s + 4, a.e - a.s - 4, Charsets.UTF_8)
                        "data" -> if (a.s + 8 <= a.e) v = String(b, a.s + 8, a.e - a.s - 8, Charsets.UTF_8)
                    }
                }
                if (nm != null && v != null) rg.put(nm, v)
            }
            false
        }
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
