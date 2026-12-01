package com.enmusic.app.data

import android.content.Context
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
    private val p = ctx.getSharedPreferences("enmusic_lyrics", Context.MODE_PRIVATE)

    fun get(id: String): String? = p.getString("l|$id", null)

    fun isUser(id: String): Boolean = p.getBoolean("u|$id", false)

    fun missAt(id: String): Long = p.getLong("m|$id", 0L)

    fun put(id: String, raw: String, user: Boolean) {
        p.edit().putString("l|$id", raw).putBoolean("u|$id", user).remove("m|$id").apply()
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

private fun JSONObject.str(k: String): String = if (isNull(k)) "" else optString(k)

private fun obj(s: String?): JSONObject? = try {
    if (s == null) null else JSONObject(s)
} catch (e: JSONException) {
    null
}

private fun arr(s: String?): JSONArray? = try {
    if (s == null) null else JSONArray(s)
} catch (e: JSONException) {
    null
}

/** null: ничего не найдено; сетевые ошибки пробрасываются наружу. */
internal fun httpGet(url: String): String? {
    val c = URL(url).openConnection() as HttpURLConnection
    try {
        c.connectTimeout = 8000
        c.readTimeout = 10000
        c.setRequestProperty("User-Agent", "ENmusic/1.0 (Android)")
        val code = c.responseCode
        if (code !in 200..299) return null
        return c.inputStream.bufferedReader().use { it.readText() }
    } finally {
        c.disconnect()
    }
}

object LyricsApi {
    private const val BASE = "https://lrclib.net/api/"
    private val junk = Regex(
        "\\s*[(\\[][^)\\]]*(feat|ft\\.|prod|remix|official|lyrics|audio|video|clip)[^)\\]]*[)\\]]",
        RegexOption.IGNORE_CASE
    )

    private fun clean(s: String): String = junk.replace(s, "").replace(Regex("\\s+"), " ").trim()

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun http(url: String): String? = httpGet(url)

    private fun best(a: JSONArray, durSec: Long): JSONObject? {
        var pick: JSONObject? = null
        var bestScore = Long.MAX_VALUE
        for (i in 0 until minOf(a.length(), 10)) {
            val o = a.optJSONObject(i) ?: continue
            val synced = o.str("syncedLyrics")
            val plain = o.str("plainLyrics")
            if (synced.isEmpty() && plain.isEmpty()) continue
            val d = o.optDouble("duration", 0.0)
            var diff = 0L
            if (durSec > 0 && d > 0) {
                diff = Math.abs(d - durSec).toLong()
                if (diff > 8) continue
            }
            val score = (if (synced.isEmpty()) 1000L else 0L) + diff * 10
            if (score < bestScore) {
                bestScore = score
                pick = o
            }
        }
        return pick
    }

    private fun text(o: JSONObject): String? {
        val s = o.str("syncedLyrics")
        if (s.isNotEmpty()) return s
        val p = o.str("plainLyrics")
        return if (p.isEmpty()) null else p
    }

    fun fetch(title: String, artist: String, durMs: Long): String? {
        val t = clean(title)
        var a = clean(artist)
        if (a.equals("Неизвестный", true) || a.equals("Unknown", true)) a = ""
        if (t.isEmpty()) return null
        val ds = durMs / 1000L
        var fallback: String? = null

        if (a.isNotEmpty() && ds > 0) {
            val o = obj(http("${BASE}get?track_name=${enc(t)}&artist_name=${enc(a)}&duration=$ds"))
            if (o != null) {
                val s = o.str("syncedLyrics")
                if (s.isNotEmpty()) return s
                val p = o.str("plainLyrics")
                if (p.isNotEmpty()) fallback = p
            }
        }

        val urls = ArrayList<String>()
        if (a.isNotEmpty()) urls.add("${BASE}search?track_name=${enc(t)}&artist_name=${enc(a)}")
        urls.add("${BASE}search?q=${enc(if (a.isNotEmpty()) "$a $t" else t)}")
        for (u in urls) {
            val list = arr(http(u)) ?: continue
            val hit = best(list, ds) ?: continue
            val got = text(hit) ?: continue
            if (hit.str("syncedLyrics").isNotEmpty() || fallback == null) return got
        }
        return fallback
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
