package com.enmusic.app.data

import android.content.Context
import android.util.Base64
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Анимированная обложка Apple Music (editorialVideo).
 * Песня ищется в каталоге iTunes (название, исполнитель, длительность должны совпасть),
 * затем берётся видео альбома. Результат хранится неделю.
 * Адреса и правила лежат в animated.json в репозитории; приложение раз в неделю
 * подтягивает свежую версию с GitHub, чтобы работать при изменениях на стороне Apple.
 */
object AnimatedArtwork {
    private const val CONFIG_URL = "https://raw.githubusercontent.com/enakypbek099-bot/ENmusic/main/animated.json"
    private const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
    private val artistSplit = Regex("\\s*(,|&|;|/|\\sfeat\\.?\\s|\\sft\\.?\\s|\\sx\\s)\\s*", RegexOption.IGNORE_CASE)
    private val jwtRe = Regex("e[yw][A-Za-z0-9-_]+\\.(?:e[yw][A-Za-z0-9-_]+)?\\.[A-Za-z0-9-_]{2,}(?:(?:\\.[A-Za-z0-9-_]{2,}){2})?")
    private val lock = Mutex()
    private val cfgBgBusy = AtomicBoolean(false)

    private class Cfg(
        val enabled: Boolean,
        val tokenPage: String,
        val scriptPattern: String,
        val kid: String,
        val apiBase: String,
        val keys: List<String>,
        val countries: List<String>
    )

    private class Resp(val code: Int, val body: String?)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("enmusic_anim", Context.MODE_PRIVATE)

    fun enabled(ctx: Context): Boolean = prefs(ctx).getBoolean("on", false)

    fun setEnabled(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean("on", v).apply()
    }

    // ---------- конфиг с GitHub ----------

    private fun defaultCfg() = Cfg(
        enabled = true,
        tokenPage = "https://music.apple.com/us/album/positions-deluxe-edition/1553944254",
        scriptPattern = "crossorigin src=\"(/assets/index.+?\\.js)\"",
        kid = "WebPlayKid",
        apiBase = "https://amp-api.music.apple.com/v1/catalog",
        keys = listOf("motionDetailTall", "motionDetailSquare", "motionSquareVideo1x1"),
        countries = listOf("us", "kz", "ru")
    )

    private fun appleUrl(s: String): Boolean = s.startsWith("https://") && s.substringAfter("https://").substringBefore('/').endsWith("apple.com")

    private fun parseCfg(raw: String?): Cfg? {
        if (raw == null) return null
        return try {
            val o = JSONObject(raw)
            val d = defaultCfg()
            val page = o.optString("tokenPage", d.tokenPage)
            val api = o.optString("apiBase", d.apiBase)
            val pat = o.optString("scriptPattern", d.scriptPattern)
            if (!appleUrl(page) || !appleUrl(api)) return null
            Regex(pat)
            Cfg(
                enabled = o.optBoolean("enabled", true),
                tokenPage = page,
                scriptPattern = pat,
                kid = o.optString("tokenKid", d.kid),
                apiBase = api.trimEnd('/'),
                keys = strList(o.optJSONArray("videoKeys")) ?: d.keys,
                countries = strList(o.optJSONArray("countries")) ?: d.countries
            )
        } catch (e: Exception) {
            null
        }
    }

    private fun strList(a: JSONArray?): List<String>? {
        if (a == null) return null
        val out = ArrayList<String>()
        for (i in 0 until a.length()) {
            val v = a.optString(i)
            if (v.isNotEmpty()) out.add(v)
        }
        return if (out.isEmpty()) null else out
    }

    private fun cfg(ctx: Context): Cfg = parseCfg(prefs(ctx).getString("cfg", null)) ?: defaultCfg()

    /** Раз в неделю (или принудительно, но не чаще раза в 6 часов) читает animated.json с GitHub. */
    private fun refreshConfig(ctx: Context, force: Boolean) {
        val p = prefs(ctx)
        val now = System.currentTimeMillis()
        val okAt = p.getLong("cfg_ok", 0L)
        val tryAt = p.getLong("cfg_try", 0L)
        if (!force && now - okAt < LyricsStore.WEEK) return
        if (now - tryAt < 6L * 3600 * 1000) return
        p.edit().putLong("cfg_try", now).apply()
        try {
            val raw = httpGet(CONFIG_URL) ?: return
            if (parseCfg(raw) == null) return
            p.edit().putString("cfg", raw).putLong("cfg_ok", now).apply()
        } catch (e: Exception) {
        }
    }

    private fun refreshConfigAsync(ctx: Context) {
        if (!cfgBgBusy.compareAndSet(false, true)) return
        val app = ctx.applicationContext
        Thread {
            try {
                refreshConfig(app, false)
            } catch (_: Exception) {
            } finally {
                cfgBgBusy.set(false)
            }
        }.apply {
            isDaemon = true
            name = "enmusic-anim-cfg"
        }.start()
    }

    // ---------- сеть ----------

    private fun rawGet(url: String, headers: Map<String, String>): Resp {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 10000
            c.readTimeout = 20000
            c.setRequestProperty("User-Agent", UA)
            for ((k, v) in headers) c.setRequestProperty(k, v)
            val code = c.responseCode
            val body = if (code in 200..299) c.inputStream.bufferedReader().use { it.readText() } else null
            return Resp(code, body)
        } finally {
            c.disconnect()
        }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    // ---------- токен ----------

    private fun fetchToken(cfg: Cfg): String? {
        val page = rawGet(cfg.tokenPage, mapOf("Accept-Language" to "en-US")).body ?: return null
        val js = Regex(cfg.scriptPattern).find(page)?.groupValues?.getOrNull(1) ?: return null
        val src = if (js.startsWith("http")) js else "https://music.apple.com$js"
        if (!appleUrl(src)) return null
        val body = rawGet(src, emptyMap()).body ?: return null
        for (m in jwtRe.findAll(body)) {
            val jwt = m.value
            try {
                val seg = jwt.substringBefore('.')
                val pad = "=".repeat((4 - seg.length % 4) % 4)
                val head = JSONObject(String(Base64.decode(seg + pad, Base64.URL_SAFE), Charsets.UTF_8))
                if (head.optString("kid") == cfg.kid) return jwt
            } catch (e: Exception) {
            }
        }
        return null
    }

    private fun token(ctx: Context, cfg: Cfg, fresh: Boolean): String? {
        val p = prefs(ctx)
        if (!fresh) p.getString("tok", null)?.let { return it }
        val t = fetchToken(cfg) ?: return null
        p.edit().putString("tok", t).apply()
        return t
    }

    // ---------- общий доступ к веб-API Apple Music (для ленты Главной) ----------

    private val tokLock = Any()

    /**
     * Публичный веб-токен Apple Music (WebPlayKid), общий с экраном плеера и кэшированный в prefs.
     * fresh = true пропускает кэш и достаёт токен заново. null: токена нет или функция выключена в animated.json.
     * Блокирующая: вызывать только из Dispatchers.IO.
     */
    fun webToken(ctx: Context, fresh: Boolean = false): String? = synchronized(tokLock) {
        try {
            refreshConfigAsync(ctx)
            val c = cfg(ctx)
            if (!c.enabled) null else token(ctx, c, fresh)
        } catch (e: Exception) {
            null
        }
    }

    private fun isKzUrl(u: String): Boolean = u.contains("/kz/") || u.contains("/kz?")

    /** Подменяет (или добавляет) параметр l= в адресе: остальные параметры остаются как были. */
    private fun withLang(url: String, lang: String): String {
        val base = url.substringBefore('?')
        val q = url.substringAfter('?', "")
        val parts = if (q.isEmpty()) emptyList() else q.split('&').filter { it.isNotEmpty() && !it.startsWith("l=") }
        return base + "?" + (parts + "l=$lang").joinToString("&")
    }

    /**
     * GET к amp-api Apple Music с веб-токеном. path идёт после apiBase, например «/kz/search?term=...&types=playlists».
     * Язык: для витрины kz всегда l=ru и заголовок Accept-Language: ru-KZ,ru;q=0.9 (названия и описания приходят по-русски).
     * lang задаёт язык явно (например «en-US» для поиска плейлиста по английскому названию); для других витрин без lang запрос не меняется.
     * При 401/403 токен один раз обновляется. null: сеть, авторизация или разбор не удались.
     * Блокирующая: вызывать только из Dispatchers.IO.
     */
    fun ampGet(ctx: Context, path: String, lang: String? = null): JSONObject? {
        val c = cfg(ctx)
        var tok = webToken(ctx, false) ?: return null
        val raw = if (path.startsWith("https://")) (if (appleUrl(path)) path else return null) else c.apiBase + path
        val l = lang ?: if (isKzUrl(raw)) "ru" else null
        val url = if (l != null) withLang(raw, l) else raw
        val accept = if (l == null) null else if (l == "ru") "ru-KZ,ru;q=0.9" else l
        for (attempt in 0..1) {
            val h = HashMap<String, String>()
            h["Authorization"] = "Bearer $tok"
            h["Origin"] = "https://music.apple.com"
            if (accept != null) h["Accept-Language"] = accept
            val r = try {
                rawGet(url, h)
            } catch (e: Exception) {
                return null
            }
            if (r.code == 401 || r.code == 403) {
                if (attempt == 0) {
                    tok = webToken(ctx, true) ?: return null
                    continue
                }
                return null
            }
            val body = r.body ?: return null
            return try {
                JSONObject(body)
            } catch (e: JSONException) {
                null
            }
        }
        return null
    }

    /** Ссылка на анимированную обложку (HLS .m3u8) из attributes.editorialVideo; ключи берутся из конфига. null: анимации нет. */
    fun videoFromAttributes(ctx: Context, attrs: JSONObject?): String? {
        val ev = attrs?.optJSONObject("editorialVideo") ?: return null
        for (k in cfg(ctx).keys) {
            val v = ev.optJSONObject(k)?.optString("video").orEmpty()
            if (v.startsWith("https://")) return v
        }
        return null
    }

    // ---------- поиск альбома и видео ----------

    private fun candidates(t: Track, durMs: Long, cfg: Cfg): List<Pair<String, String>> {
        val title = cleanName(t.title)
        var artist = cleanName(t.artist)
        if (artist.equals("Неизвестный", true) || artist.equals("Unknown", true)) artist = ""
        if (title.isEmpty() || artist.isEmpty()) return emptyList()
        val first = artist.split(artistSplit).firstOrNull()?.trim() ?: artist
        val sec = durMs / 1000L
        val out = ArrayList<Pair<String, String>>()
        for (cc in cfg.countries) {
            val body = httpGet("https://itunes.apple.com/search?term=${enc("$first $title")}&entity=song&limit=10&country=${cc.uppercase()}")
                ?: continue
            val arr = try {
                JSONObject(body).optJSONArray("results")
            } catch (e: JSONException) {
                null
            } ?: continue
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (!sameTitle(title, cleanName(o.optString("trackName")))) continue
                if (!sameArtist(artist, o.optString("artistName"))) continue
                if (!durationOk(sec, o.optLong("trackTimeMillis", 0L) / 1000.0, 3.0)) continue
                val id = o.optLong("collectionId", 0L)
                if (id == 0L) continue
                val pair = Pair(id.toString(), cc)
                if (pair !in out && out.size < 4) out.add(pair)
            }
        }
        return out
    }

    /** Ссылка на видео (m3u8) или null, если у альбома нет анимации. Ошибка авторизации: исключение. */
    private fun albumVideo(ctx: Context, cfg: Cfg, cc: String, id: String): String? {
        var tok = token(ctx, cfg, false) ?: throw IOException("token")
        for (attempt in 0..1) {
            val r = rawGet(
                "${cfg.apiBase}/$cc/albums/$id?extend=editorialVideo",
                mapOf("Authorization" to "Bearer $tok", "Origin" to "https://music.apple.com")
            )
            if (r.code == 401 || r.code == 403) {
                if (attempt == 0) {
                    tok = token(ctx, cfg, true) ?: throw IOException("token")
                    continue
                }
                throw IOException("auth")
            }
            val body = r.body ?: return null
            return try {
                val ev = JSONObject(body).getJSONArray("data").getJSONObject(0)
                    .getJSONObject("attributes").optJSONObject("editorialVideo") ?: return null
                var found: String? = null
                for (k in cfg.keys) {
                    val v = ev.optJSONObject(k)?.optString("video").orEmpty()
                    if (v.startsWith("https://")) {
                        found = v
                        break
                    }
                }
                found
            } catch (e: JSONException) {
                null
            }
        }
        return null
    }

    // ---------- кэш на неделю ----------

    /** null: ещё не искали или кэш устарел. Пустая строка: анимации нет. */
    fun cached(ctx: Context, id: String): String? {
        val p = prefs(ctx)
        val at = p.getLong("t|$id", 0L)
        if (at == 0L || System.currentTimeMillis() - at >= LyricsStore.WEEK) return null
        return p.getString("u|$id", null)
    }

    private fun save(ctx: Context, id: String, url: String) {
        prefs(ctx).edit().putString("u|$id", url).putLong("t|$id", System.currentTimeMillis()).apply()
    }

    /**
     * Ссылка на анимированную обложку трека, пустая строка если её нет, null при сетевой ошибке.
     * Запросы идут по одному.
     */
    suspend fun resolve(ctx: Context, t: Track, durMs: Long): String? = lock.withLock {
        withContext(Dispatchers.IO) {
            cached(ctx, t.id)?.let { return@withContext it }
            try {
                refreshConfig(ctx, false)
                val cfg = cfg(ctx)
                if (!cfg.enabled) return@withContext null
                var found = ""
                for ((id, cc) in candidates(t, durMs, cfg)) {
                    val v = albumVideo(ctx, cfg, cc, id)
                    if (v != null) {
                        found = v
                        break
                    }
                }
                save(ctx, t.id, found)
                found
            } catch (e: Exception) {
                refreshConfig(ctx, true)
                null
            }
        }
    }
}
