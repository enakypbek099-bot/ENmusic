package com.enmusic.app.data

import android.content.Context
import android.util.Base64
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

class LyricLine(val ms: Long, val text: String)

class LyricsData(val lines: List<LyricLine>, val synced: Boolean)

object LyricsParser {
    private val tag = Regex("\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?\\]")

    fun parse(raw: String): LyricsData? {
        val rows = raw.replace("\r", "").split('\n')
        val synced = rows.any { tag.containsMatchIn(it) }
        val out = ArrayList<LyricLine>()
        if (synced) {
            for (row in rows) {
                val found = tag.findAll(row).toList()
                if (found.isEmpty()) continue
                val text = tag.replace(row, "").trim()
                for (m in found) {
                    val min = m.groupValues[1].toLong()
                    val sec = m.groupValues[2].toLong()
                    val f = m.groupValues[3]
                    val frac = if (f.isEmpty()) 0L else f.padEnd(3, '0').take(3).toLong()
                    out.add(LyricLine((min * 60 + sec) * 1000L + frac, text))
                }
            }
            out.sortBy { it.ms }
        } else {
            for (row in rows) {
                val text = row.trim()
                if (text.isEmpty() && out.isNotEmpty() && out.last().text.isEmpty()) continue
                out.add(LyricLine(-1L, text))
            }
        }
        while (out.isNotEmpty() && out.first().text.isEmpty()) out.removeAt(0)
        while (out.isNotEmpty() && out.last().text.isEmpty()) out.removeAt(out.lastIndex)
        return if (out.none { it.text.isNotEmpty() }) null else LyricsData(out, synced)
    }
}

class LyricsStore(ctx: Context) {
    companion object {
        const val WEEK = 7L * 24 * 3600 * 1000
    }

    private val p = ctx.getSharedPreferences("enmusic_lyrics", Context.MODE_PRIVATE)

    fun stampAt(id: String): Long = p.getLong("f|$id", 0L)

    fun touch(id: String) {
        p.edit().putLong("f|$id", System.currentTimeMillis()).apply()
    }

    fun get(id: String): String? = p.getString("l|$id", null)

    fun isUser(id: String): Boolean = p.getBoolean("u|$id", false)

    fun missAt(id: String): Long = p.getLong("m|$id", 0L)

    fun put(id: String, raw: String, user: Boolean) {
        p.edit()
            .putString("l|$id", raw)
            .putBoolean("u|$id", user)
            .putLong("f|$id", System.currentTimeMillis())
            .remove("m|$id")
            .apply()
    }

    fun getTr(id: String, len: Int): Map<Int, String>? {
        val s = p.getString("t|$id|$len", null) ?: return null
        return try {
            val o = JSONObject(s)
            val m = HashMap<Int, String>()
            for (k in o.keys()) m[k.toInt()] = o.getString(k)
            m
        } catch (e: Exception) {
            null
        }
    }

    fun putTr(id: String, len: Int, m: Map<Int, String>) {
        val o = JSONObject()
        m.forEach { (k, v) -> o.put(k.toString(), v) }
        p.edit().putString("t|$id|$len", o.toString()).apply()
    }

    fun setMiss(id: String) {
        p.edit().putLong("m|$id", System.currentTimeMillis()).apply()
    }
}

/** null: ничего не найдено; сетевые ошибки пробрасываются наружу. */
internal fun httpGet(url: String, headers: Map<String, String> = emptyMap()): String? {
    val c = URL(url).openConnection() as HttpURLConnection
    try {
        c.connectTimeout = 8000
        c.readTimeout = 10000
        c.setRequestProperty("User-Agent", "ENmusic/1.0 (Android)")
        for ((k, v) in headers) c.setRequestProperty(k, v)
        val code = c.responseCode
        if (code !in 200..299) return null
        return c.inputStream.bufferedReader().use { it.readText() }
    } finally {
        c.disconnect()
    }
}

internal fun httpBytes(url: String): ByteArray? {
    val c = URL(url).openConnection() as HttpURLConnection
    try {
        c.connectTimeout = 8000
        c.readTimeout = 15000
        c.setRequestProperty("User-Agent", "ENmusic/1.0 (Android)")
        val code = c.responseCode
        if (code !in 200..299) return null
        return c.inputStream.use { it.readBytes() }
    } finally {
        c.disconnect()
    }
}

private val junkName = Regex(
    "\\s*[(\\[][^)\\]]*(feat|ft\\.|prod|remix|official|lyrics|audio|video|clip)[^)\\]]*[)\\]]",
    RegexOption.IGNORE_CASE
)
private val spaces = Regex("\\s+")
private val nonWord = Regex("[^\\p{L}\\p{N}]+")
private val noiseWords = setOf(
    "remaster", "remastered", "version", "edit", "mono", "stereo", "deluxe", "explicit",
    "radio", "original", "mix", "single", "album", "bonus", "track"
)
private val yearWord = Regex("^(19|20)\\d\\d$")

internal fun cleanName(s: String): String = junkName.replace(s, "").replace(spaces, " ").trim()

private fun norm(s: String): String = s.lowercase().replace(nonWord, " ").trim()

private fun tokens(s: String): Set<String> = norm(s).split(' ').filter { it.length >= 3 }.toSet()

/** Названия совпадают целиком или отличаются только словами вроде remastered / 2012. */
internal fun sameTitle(a: String, b: String): Boolean {
    val x = norm(a)
    val y = norm(b)
    if (x.isEmpty() || y.isEmpty()) return false
    if (x == y) return true
    val short = if (x.length <= y.length) x else y
    val long = if (x.length <= y.length) y else x
    if (!long.startsWith("$short ")) return false
    return long.substring(short.length + 1).split(' ').all { it in noiseWords || yearWord.matches(it) }
}

/** Исполнители пересекаются хотя бы одним словом. Если один из них пустой, проверка пропускается. */
internal fun sameArtist(want: String, got: String): Boolean {
    val w = tokens(want)
    val g = tokens(got)
    if (w.isEmpty() || g.isEmpty()) return true
    return w.any { it in g }
}

internal fun durationOk(wantSec: Long, gotSec: Double, tol: Double): Boolean {
    if (wantSec <= 0 || gotSec <= 0.0) return true
    return Math.abs(gotSec - wantSec) <= tol
}

object LyricsApi {
    private const val BASE = "https://lrclib.net/api/"
    private val lrcTag = Regex("\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?\\]")
    private val metaRow = Regex(
        "^\\s*(作词|作曲|编曲|制作人|作詞|編曲|词|曲|Lyrics|Composer|Arranger|Producer)\\s*[:：]",
        RegexOption.IGNORE_CASE
    )
    private val artistSplit = Regex("\\s*(,|&|;|/|\\sfeat\\.?\\s|\\sft\\.?\\s|\\sx\\s)\\s*", RegexOption.IGNORE_CASE)
    private val h163 = mapOf("Referer" to "https://music.163.com", "Cookie" to "appver=2.0.2")

    private class Q(val title: String, val artist: String, val first: String, val sec: Long)

    private class Acc {
        var synced: String? = null
        var plain: String? = null

        fun add(raw: String) {
            if (lrcTag.containsMatchIn(raw)) {
                if (synced == null) synced = raw
            } else if (plain == null) {
                plain = raw
            }
        }
    }

    private fun JSONObject.s(k: String): String = if (isNull(k)) "" else optString(k)

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun encPath(s: String): String = enc(s).replace("+", "%20")

    private fun asObj(s: String?): JSONObject? = try {
        if (s == null) null else JSONObject(s)
    } catch (e: JSONException) {
        null
    }

    private fun asArr(s: String?): JSONArray? = try {
        if (s == null) null else JSONArray(s)
    } catch (e: JSONException) {
        null
    }

    /** Оставляет только строки с таймингом, убирает служебные строки (автор, композитор). */
    private fun cleanLrc(raw: String): String? {
        if (raw.contains("纯音乐")) return null
        val rows = raw.replace("\r", "").split('\n').filter { row ->
            lrcTag.containsMatchIn(row) && !metaRow.containsMatchIn(lrcTag.replace(row, ""))
        }
        val withText = rows.count { lrcTag.replace(it, "").trim().isNotEmpty() }
        return if (withText < 3) null else rows.joinToString("\n")
    }

    // ---------- LRCLIB ----------

    private fun lrcOk(o: JSONObject, q: Q): Boolean {
        val n = o.s("trackName")
        val a = o.s("artistName")
        if (n.isNotEmpty() && !sameTitle(q.title, cleanName(n))) return false
        if (a.isNotEmpty() && !sameArtist(q.artist, a)) return false
        return durationOk(q.sec, o.optDouble("duration", 0.0), 8.0)
    }

    private fun lrcBest(a: JSONArray, q: Q): JSONObject? {
        var pick: JSONObject? = null
        var bestScore = Long.MAX_VALUE
        for (i in 0 until minOf(a.length(), 10)) {
            val o = a.optJSONObject(i) ?: continue
            val synced = o.s("syncedLyrics")
            val plain = o.s("plainLyrics")
            if (synced.isEmpty() && plain.isEmpty()) continue
            if (!lrcOk(o, q)) continue
            val d = o.optDouble("duration", 0.0)
            val diff = if (q.sec > 0 && d > 0) Math.abs(d - q.sec).toLong() else 0L
            val score = (if (synced.isEmpty()) 1000L else 0L) + diff * 10
            if (score < bestScore) {
                bestScore = score
                pick = o
            }
        }
        return pick
    }

    private fun lrcTake(o: JSONObject, acc: Acc) {
        val s = o.s("syncedLyrics")
        if (s.isNotEmpty()) acc.add(s)
        val p = o.s("plainLyrics")
        if (p.isNotEmpty() && !lrcTag.containsMatchIn(p)) acc.add(p)
    }

    private fun lrclib(q: Q, acc: Acc) {
        if (q.artist.isNotEmpty() && q.sec > 0) {
            val o = asObj(httpGet("${BASE}get?track_name=${enc(q.title)}&artist_name=${enc(q.artist)}&duration=${q.sec}"))
            if (o != null && lrcOk(o, q)) lrcTake(o, acc)
            if (acc.synced != null) return
        }
        val urls = ArrayList<String>()
        if (q.artist.isNotEmpty()) urls.add("${BASE}search?track_name=${enc(q.title)}&artist_name=${enc(q.artist)}")
        urls.add("${BASE}search?q=${enc(if (q.artist.isNotEmpty()) "${q.first} ${q.title}" else q.title)}")
        for (u in urls) {
            val list = asArr(httpGet(u)) ?: continue
            val hit = lrcBest(list, q) ?: continue
            lrcTake(hit, acc)
            if (acc.synced != null) return
        }
    }

    // ---------- NetEase (открытый API music.163.com) ----------

    private fun names(a: JSONArray?): String {
        if (a == null) return ""
        val sb = StringBuilder()
        for (i in 0 until a.length()) sb.append(a.optJSONObject(i)?.s("name") ?: "").append(' ')
        return sb.toString()
    }

    private fun netease(q: Q, acc: Acc) {
        val kw = (if (q.first.isNotEmpty()) q.first + " " else "") + q.title
        val res = asObj(
            httpGet(
                "https://music.163.com/api/search/get/web?csrf_token=&s=${enc(kw)}&type=1&offset=0&total=true&limit=8",
                h163
            )
        ) ?: return
        val songs = res.optJSONObject("result")?.optJSONArray("songs") ?: return
        var id = 0L
        var bestDiff = Long.MAX_VALUE
        for (i in 0 until songs.length()) {
            val o = songs.optJSONObject(i) ?: continue
            if (!sameTitle(q.title, cleanName(o.s("name")))) continue
            val who = names(o.optJSONArray("artists") ?: o.optJSONArray("ar"))
            if (!sameArtist(q.artist, who)) continue
            val d = o.optLong("duration", o.optLong("dt", 0L)) / 1000.0
            if (!durationOk(q.sec, d, 8.0)) continue
            val diff = if (q.sec > 0 && d > 0) Math.abs(d - q.sec).toLong() else 0L
            if (diff < bestDiff) {
                bestDiff = diff
                id = o.optLong("id", 0L)
            }
        }
        if (id == 0L) return
        val l = asObj(httpGet("https://music.163.com/api/song/lyric?id=$id&lv=1&kv=1&tv=-1", h163)) ?: return
        val raw = l.optJSONObject("lrc")?.s("lyric") ?: return
        val txt = cleanLrc(raw) ?: return
        acc.add(txt)
    }

    // ---------- Kugou (открытый API lyrics.kugou.com) ----------

    private fun kugou(q: Q, acc: Acc) {
        val kw = (if (q.first.isNotEmpty()) "${q.first} - " else "") + q.title
        val res = asObj(
            httpGet("https://lyrics.kugou.com/search?ver=1&man=yes&client=pc&keyword=${enc(kw)}&duration=${q.sec * 1000L}&hash=")
        ) ?: return
        val list = res.optJSONArray("candidates") ?: return
        var id = ""
        var key = ""
        var bestDiff = Long.MAX_VALUE
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            if (!sameTitle(q.title, cleanName(o.s("song")))) continue
            if (!sameArtist(q.artist, o.s("singer"))) continue
            val d = o.optLong("duration", 0L) / 1000.0
            if (!durationOk(q.sec, d, 8.0)) continue
            val diff = if (q.sec > 0 && d > 0) Math.abs(d - q.sec).toLong() else 0L
            if (diff < bestDiff && o.s("id").isNotEmpty() && o.s("accesskey").isNotEmpty()) {
                bestDiff = diff
                id = o.s("id")
                key = o.s("accesskey")
            }
        }
        if (id.isEmpty()) return
        val d = asObj(
            httpGet("https://lyrics.kugou.com/download?ver=1&client=pc&id=${enc(id)}&accesskey=${enc(key)}&fmt=lrc&charset=utf8")
        ) ?: return
        val b64 = d.s("content")
        if (b64.isEmpty()) return
        val txt = String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8).removePrefix("\uFEFF")
        val clean = cleanLrc(txt) ?: return
        acc.add(clean)
    }

    // ---------- lyrics.ovh (только текст без таймингов) ----------

    private fun ovh(q: Q, acc: Acc) {
        if (q.first.isEmpty() || acc.plain != null) return
        val o = asObj(httpGet("https://api.lyrics.ovh/v1/${encPath(q.first)}/${encPath(q.title)}")) ?: return
        var t = o.s("lyrics").replace("\r", "").trim()
        if (t.startsWith("Paroles de la chanson")) t = t.substringAfter('\n', "").trim()
        if (t.length > 40) acc.add(t)
    }

    /**
     * Ищет текст по очереди: LRCLIB, NetEase, Kugou, lyrics.ovh. Текст с таймингами важнее.
     * Чужие песни отсеиваются по названию, исполнителю и длительности.
     * null: нигде не найдено. Исключение: все источники недоступны.
     */
    fun fetch(title: String, artist: String, durMs: Long): String? {
        val t = cleanName(title)
        var a = cleanName(artist)
        if (a.equals("Неизвестный", true) || a.equals("Unknown", true)) a = ""
        if (t.isEmpty()) return null
        val first = a.split(artistSplit).firstOrNull()?.trim() ?: ""
        val q = Q(t, a, first, durMs / 1000L)
        val acc = Acc()
        val steps = listOf<(Q, Acc) -> Unit>(
            { x, y -> lrclib(x, y) },
            { x, y -> netease(x, y) },
            { x, y -> kugou(x, y) },
            { x, y -> ovh(x, y) }
        )
        var runs = 0
        var fails = 0
        var last: Exception? = null
        for (step in steps) {
            if (acc.synced != null) break
            runs++
            try {
                step(q, acc)
            } catch (e: Exception) {
                fails++
                last = e
            }
        }
        val res = acc.synced ?: acc.plain
        val le = last
        if (res == null && fails == runs && le != null) throw le
        return res
    }
}

object Translator {
    private const val GTX = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=ru&dt=t&q="

    private class Res(val text: String, val src: String)

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun gtx(q: String): Res? {
        val r = httpGet(GTX + enc(q)) ?: return null
        return try {
            val j = JSONArray(r)
            val segs = j.getJSONArray(0)
            val sb = StringBuilder()
            for (i in 0 until segs.length()) sb.append(segs.optJSONArray(i)?.optString(0) ?: "")
            Res(sb.toString(), j.optString(2))
        } catch (e: JSONException) {
            null
        }
    }

    private fun mymemory(q: String): String? {
        val r = httpGet("https://api.mymemory.translated.net/get?q=${enc(q)}&langpair=Autodetect|ru") ?: return null
        return try {
            JSONObject(r).optJSONObject("responseData")?.optString("translatedText")?.ifEmpty { null }
        } catch (e: JSONException) {
            null
        }
    }

    private fun oneByOne(chunk: List<String>): List<String> =
        chunk.map { gtx(it)?.text ?: mymemory(it) ?: "" }

    /** Возвращает переводы по порядку и язык оригинала; сетевые ошибки пробрасываются наружу. */
    fun translate(lines: List<String>): Pair<List<String>, String> {
        val out = ArrayList<String>()
        var src = ""
        for (chunk in lines.chunked(12)) {
            val res = gtx(chunk.joinToString("\n"))
            if (res != null && src.isEmpty() && res.src.isNotEmpty()) src = res.src
            val parts = res?.text?.split("\n")
            if (parts != null && parts.size == chunk.size) out.addAll(parts) else out.addAll(oneByOne(chunk))
        }
        return Pair(out, src)
    }
}
