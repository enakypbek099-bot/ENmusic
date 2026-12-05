package com.enmusic.app.player

import android.content.Context
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.StreamingService
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.services.soundcloud.linkHandler.SoundcloudSearchQueryHandlerFactory
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem

/** Downloader для NewPipeExtractor поверх OkHttp. */
class NpDownloader(private val client: OkHttpClient) : Downloader() {
    @Throws(IOException::class, ReCaptchaException::class)
    override fun execute(request: Request): Response {
        val method = request.httpMethod()
        val url = request.url()
        val data = request.dataToSend()
        val body = data?.toRequestBody()
        val b = okhttp3.Request.Builder()
            .method(method, body)
            .url(url)
            .header("User-Agent", USER_AGENT)
        for ((name, values) in request.headers()) {
            b.removeHeader(name)
            for (v in values) b.addHeader(name, v)
        }
        client.newCall(b.build()).execute().use { r ->
            if (r.code == 429) throw ReCaptchaException("reCaptcha Challenge requested", url)
            val text = r.body?.string()
            return Response(r.code, r.message, r.headers.toMultimap(), text, r.request.url.toString())
        }
    }

    companion object {
        const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"
    }
}

/**
 * Полный аудиопоток по запросу «исполнитель - название»: поиск на YouTube (песни, видео), затем на SoundCloud
 * через NewPipeExtractor, выбор аудиодорожки (M4A, Opus/WebM и другие) по выбранному качеству,
 * кеш ссылки до её срока годности.
 * Без API-ключей и аккаунтов. Все методы блокирующие: вызывать не из главного потока.
 */
object OnlineStreams {
    class Resolved(val url: String, val ext: String, val mime: String, val expiresAt: Long, val src: String = "")

    private class Cand(val url: String, val name: String, val uploader: String, val dur: Long)

    /** Кандидат с подходящими названием и артистом, но с сильно другой длительностью: берётся только в последнюю очередь. */
    private class Late(val service: StreamingService, val cand: Cand, val score: Double)

    /** Результат поиска по YouTube Music: videoId, название, исполнитель, длительность и обложка. */
    class Hit(val videoId: String, val title: String, val artist: String, val durSec: Int, val thumb: String)

    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    /** Растёт, когда полный поток трека найти не удалось и трек пропущен (читает AppViewModel). */
    @Volatile
    var fallbackTick = 0

    @Volatile
    var fallbackId: String? = null

    const val Q_AUTO = 0
    const val Q_LOW = 1
    const val Q_MID = 2
    const val Q_HIGH = 3

    private var prefs: android.content.SharedPreferences? = null

    /** Запомненные страницы трека (id -> ссылка YouTube/SoundCloud): повторный старт обходится без поиска. */
    private var srcPrefs: android.content.SharedPreferences? = null

    /** Выбранное качество: действует на все треки и на скачивания, хранится в SharedPreferences. */
    @Volatile
    var quality = Q_AUTO
        private set

    /** Подключает SharedPreferences; вызывается из AppViewModel и PlaybackService. */
    fun attach(ctx: Context) {
        if (prefs != null) return
        val p = ctx.applicationContext.getSharedPreferences("enmusic_online", Context.MODE_PRIVATE)
        prefs = p
        val sp = ctx.applicationContext.getSharedPreferences("enmusic_online_src", Context.MODE_PRIVATE)
        srcPrefs = sp
        // ссылки, сохранённые прежним (неточным) поиском, сбрасываются один раз: треки найдутся заново
        if (sp.getInt(SRC_VER_KEY, 0) < SRC_VER) {
            sp.edit().clear().putInt(SRC_VER_KEY, SRC_VER).apply()
        }
        quality = p.getInt("quality", Q_AUTO).coerceIn(Q_AUTO, Q_HIGH)
        // NewPipeExtractor поднимается заранее, а не на первом треке
        pool.execute {
            try {
                init()
            } catch (e: Exception) {
            }
        }
    }

    private fun savedSrc(id: String): String = srcPrefs?.getString(id, null).orEmpty()

    private fun rememberSrc(id: String, src: String) {
        val sp = srcPrefs ?: return
        if (src.isEmpty() || sp.getString(id, null) == src) return
        val e = sp.edit()
        if (sp.all.size > SRC_LIMIT) e.clear().putInt(SRC_VER_KEY, SRC_VER)
        e.putString(id, src).apply()
    }

    private fun forgetSrc(id: String) {
        srcPrefs?.edit()?.remove(id)?.apply()
    }

    fun setQuality(q: Int) {
        val v = q.coerceIn(Q_AUTO, Q_HIGH)
        if (v == quality) return
        quality = v
        prefs?.edit()?.putInt("quality", v)?.apply()
        // ссылки прежнего качества больше не годятся: следующий трек и скачивание берут новую
        cache.clear()
    }

    private val cache = ConcurrentHashMap<String, Resolved>()
    private val locks = ConcurrentHashMap<String, Any>()
    private val inflight = ConcurrentHashMap.newKeySet<String>()
    private val pool = Executors.newFixedThreadPool(3) { r -> Thread(r, "enmusic-prefetch").apply { isDaemon = true } }
    private val searchPool = Executors.newCachedThreadPool { r -> Thread(r, "enmusic-search").apply { isDaemon = true } }
    private const val SRC_LIMIT = 800

    /** Версия формата сохранённых ссылок: при увеличении все старые записи сбрасываются. */
    private const val SRC_VER = 2
    private const val SRC_VER_KEY = "__ver"

    @Volatile
    private var ready = false

    private fun init() {
        if (ready) return
        synchronized(this) {
            if (ready) return
            NewPipe.init(NpDownloader(http), Localization("en", "US"), ContentCountry("US"))
            ready = true
        }
    }

    fun invalidate(id: String) {
        cache.remove(id)
    }

    /** Ссылка трека уже найдена и годна: старт будет мгновенным. */
    fun isReady(id: String): Boolean {
        val c = cache[id] ?: return false
        return c.expiresAt > System.currentTimeMillis()
    }

    /** Заранее находит ссылку трека (следующего в очереди), пока играет текущий. Ошибки молча игнорируются. */
    fun prefetch(id: String, artist: String, title: String, durSec: Int) {
        if (id.isEmpty()) return
        val c = cache[id]
        if (c != null && c.expiresAt > System.currentTimeMillis()) return
        if (!inflight.add(id)) return
        pool.execute {
            try {
                resolve(id, artist, title, durSec)
            } catch (e: Exception) {
            } finally {
                inflight.remove(id)
            }
        }
    }

    fun resolve(id: String, artist: String, title: String, durSec: Int): Resolved {
        val now = System.currentTimeMillis()
        cache[id]?.let { if (it.expiresAt > now) return it }
        val lock = locks.getOrPut(id) { Any() }
        synchronized(lock) {
            cache[id]?.let { if (it.expiresAt > System.currentTimeMillis()) return it }
            init()
            val r = if (id.startsWith("yt:")) {
                direct(id, artist, title, durSec)
            } else {
                fromSaved(id) ?: find(artist, title, durSec).also { rememberSrc(id, it.src) }
            }
            cache[id] = r
            return r
        }
    }

    /** Страница трека найдена раньше: сразу берём поток, без поиска. Если страница не открылась, запись забывается. */
    private fun fromSaved(id: String): Resolved? {
        val u = savedSrc(id)
        if (u.isEmpty()) return null
        return try {
            pick(if (u.contains("soundcloud.com")) ServiceList.SoundCloud else ServiceList.YouTube, u)
                ?: run {
                    forgetSrc(id)
                    null
                }
        } catch (e: Exception) {
            forgetSrc(id)
            null
        }
    }

    /** Трек найден поиском YouTube Music: берём поток по videoId, при неудаче ищем по «исполнитель - название». */
    private fun direct(id: String, artist: String, title: String, durSec: Int): Resolved {
        try {
            pick(ServiceList.YouTube, "https://www.youtube.com/watch?v=" + id.removePrefix("yt:"))?.let { return it }
        } catch (e: Exception) {
        }
        return find(artist, title, durSec)
    }

    private val ytId = Regex("[?&]v=([A-Za-z0-9_-]{11})")
    private val junk = Regex(
        "\\s*[\\(\\[][^)\\]]*(official|video|audio|lyric|клип|mv|hd|4k)[^)\\]]*[\\)\\]]",
        RegexOption.IGNORE_CASE
    )

    /** Поиск песен: сначала раздел YouTube Music «Песни», затем обычные видео (казахские и редкие треки). */
    fun searchSongs(query: String, limit: Int): List<Hit> {
        init()
        val out = ArrayList<Hit>()
        val seen = HashSet<String>()
        val modes = listOf(
            YoutubeSearchQueryHandlerFactory.MUSIC_SONGS to true,
            YoutubeSearchQueryHandlerFactory.VIDEOS to false
        )
        for ((filter, music) in modes) {
            if (out.size >= limit) break
            if (!music && out.size >= 6) break
            val items = try {
                searchItems(query, filter)
            } catch (e: Exception) {
                emptyList()
            }
            for (it in items) {
                if (out.size >= limit) break
                val vid = ytId.find(it.url)?.groupValues?.get(1) ?: continue
                if (!seen.add(vid)) continue
                val dur = it.duration.toInt()
                if (!music && (dur < 60 || dur > 900)) continue
                val raw = (it.name ?: "").replace(junk, "").trim()
                if (raw.isEmpty()) continue
                var title = raw
                var artist = (it.uploaderName ?: "").removeSuffix(" - Topic").trim()
                if (!music && raw.contains(" - ")) {
                    artist = raw.substringBefore(" - ").trim()
                    title = raw.substringAfter(" - ").trim()
                }
                if (title.isEmpty() || artist.isEmpty()) continue
                val th = it.thumbnails.maxByOrNull { img -> img.height }?.url.orEmpty()
                    .replace(Regex("=w\\d+-h\\d+[^&]*$"), "=w600-h600")
                out.add(Hit(vid, title, artist, if (dur > 0) dur else 0, th))
            }
        }
        return out
    }

    private fun searchItems(query: String, filter: String): List<StreamInfoItem> {
        val yt = ServiceList.YouTube
        val handler = yt.searchQHFactory.fromQuery(query, listOf(filter), "")
        val ex = yt.getSearchExtractor(handler)
        ex.fetchPage()
        return ex.initialPage.items.filterIsInstance<StreamInfoItem>().take(20)
    }

    private fun find(artist: String, title: String, durSec: Int): Resolved {
        var last: Exception? = null
        val seen = HashSet<String>()
        val late = ArrayList<Late>()
        val queries = listOf("$artist - $title", "$artist $title", "$title audio").distinct()
        val ytModes = listOf(
            YoutubeSearchQueryHandlerFactory.MUSIC_SONGS to true,
            YoutubeSearchQueryHandlerFactory.VIDEOS to false
        )
        // Первый запрос в YouTube Music и в обычные видео уходит одновременно: ответ второго уже готов, когда он понадобится.
        val head = ytModes.map { (filter, _) ->
            searchPool.submit(Callable { search(ServiceList.YouTube, queries[0], filter) })
        }
        // Порядок: YouTube Music, обычные видео YouTube, затем SoundCloud; для каждого источника все три запроса.
        for ((mi, mode) in ytModes.withIndex()) {
            val (filter, music) = mode
            for ((qi, query) in queries.withIndex()) {
                val cands = try {
                    if (qi == 0) head[mi].get() else search(ServiceList.YouTube, query, filter)
                } catch (e: ExecutionException) {
                    last = (e.cause as? Exception) ?: e
                    emptyList()
                } catch (e: Exception) {
                    last = e
                    emptyList()
                }
                val r = tryCands(ServiceList.YouTube, cands, seen, artist, title, durSec, music, late)
                if (r != null) return r
            }
        }
        for (query in queries.take(2)) {
            val cands = try {
                search(ServiceList.SoundCloud, query, SoundcloudSearchQueryHandlerFactory.TRACKS)
            } catch (e: Exception) {
                last = e
                emptyList()
            }
            val r = tryCands(ServiceList.SoundCloud, cands, seen, artist, title, durSec, false, late)
            if (r != null) return r
        }
        // второй проход: тот же артист и название, но длительность сильно отличается
        for (l in late.sortedByDescending { it.score }.take(3)) {
            try {
                val r = pick(l.service, l.cand.url)
                if (r != null) return r
            } catch (e: Exception) {
            }
        }
        throw IOException("Нет аудиопотока для «$artist - $title»", last)
    }

    private fun tryCands(
        service: StreamingService,
        cands: List<Cand>,
        seen: HashSet<String>,
        artist: String,
        title: String,
        durSec: Int,
        music: Boolean,
        late: MutableList<Late>
    ): Resolved? {
        val base = cands.filter {
            seen.add(it.url) && titleMatches(it, title) && artistMatches(it, artist) && !tooShort(it, durSec)
        }
        // первый проход: длительность, сильно отличающаяся от нужной, отбрасывается (уходит во второй проход)
        val (far, near) = base.partition { durFar(it, durSec) }
        for (c in far) late.add(Late(service, c, score(c, artist, title, durSec, music)))
        val ranked = near
            .sortedByDescending { score(it, artist, title, durSec, music) }
            .take(3)
        for (c in ranked) {
            try {
                val r = pick(service, c.url)
                if (r != null) return r
            } catch (e: Exception) {
            }
        }
        return null
    }

    /** 30-секундные фрагменты и короткие отрывки отбрасываются: нужен только полный трек. */
    private fun tooShort(c: Cand, durSec: Int): Boolean {
        if (c.dur in 1..45) return true
        return durSec > 60 && c.dur > 0 && c.dur < durSec * 0.6
    }

    /** Длительность трека заметно отличается от нужной (больше 25 секунд). */
    private fun durFar(c: Cand, durSec: Int): Boolean =
        durSec > 30 && c.dur > 0 && abs(c.dur - durSec) > 25

    private fun search(service: StreamingService, query: String, filter: String): List<Cand> {
        val handler = service.searchQHFactory.fromQuery(query, listOf(filter), "")
        val ex = service.getSearchExtractor(handler)
        ex.fetchPage()
        return ex.initialPage.items
            .filterIsInstance<StreamInfoItem>()
            .take(10)
            .map { Cand(it.url, it.name ?: "", it.uploaderName ?: "", it.duration) }
    }

    private fun bitrate(s: AudioStream): Int = if (s.averageBitrate > 0) s.averageBitrate else s.bitrate

    private fun nearest(list: List<AudioStream>, target: Int): AudioStream = list.sortedWith(
        compareBy<AudioStream> { if (bitrate(it) > 0) abs(bitrate(it) - target) else Int.MAX_VALUE }
            .thenByDescending { it.format == MediaFormat.M4A }
            .thenByDescending { bitrate(it) }
    ).first()

    /** Выбор дорожки строго по режиму: Авто — M4A с максимальным битрейтом, Низкое ~128, Среднее ~240, Высокое — максимум. */
    private fun choose(list: List<AudioStream>, q: Int): AudioStream = when (q) {
        Q_HIGH -> list.sortedWith(
            compareByDescending<AudioStream> { bitrate(it) }.thenByDescending { it.format == MediaFormat.M4A }
        ).first()
        Q_MID -> nearest(list, 240)
        Q_LOW -> nearest(list, 128)
        else -> list.sortedWith(
            compareByDescending<AudioStream> { it.format == MediaFormat.M4A }.thenByDescending { bitrate(it) }
        ).first()
    }

    private fun pick(service: StreamingService, url: String): Resolved? {
        val info = StreamInfo.getInfo(service, url)
        // принимаются M4A, Opus/WebM, MP3 и любые другие прямые аудиопотоки
        val list = info.audioStreams.filter {
            it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && it.isUrl && !it.content.isNullOrEmpty()
        }
        if (list.isEmpty()) return null
        val best = choose(list, quality)
        val link = best.content
        val exp = Regex("[?&]expire=(\\d+)").find(link)?.groupValues?.get(1)?.toLongOrNull()
        val until = if (exp != null) exp * 1000L - 10 * 60_000L else System.currentTimeMillis() + 2 * 3_600_000L
        return Resolved(link, best.format?.suffix ?: "m4a", best.format?.mimeType ?: "audio/mp4", until, url)
    }

    // ---------- выбор подходящего видео ----------

    private val nonWord = Regex("[^\\p{L}\\p{N}]+")
    private val bad = listOf(
        "karaoke", "караоке", "cover", "кавер", "reaction", "tutorial", "slowed", "sped up",
        "nightcore", "8d", "live", "concert", "instrumental", "минус", "remix"
    )

    private fun norm(s: String): String = s.lowercase().replace(nonWord, " ").trim()

    private fun tokens(s: String): List<String> = norm(s).split(' ').filter { it.length > 1 }

    /** Слово найдено целиком (границы — пробелы нормализованной строки), а не внутри другого слова. */
    private fun hasWord(n: String, t: String): Boolean = n.contains(" $t ")

    private fun titleMatches(c: Cand, title: String): Boolean {
        val tt = tokens(title)
        if (tt.isEmpty()) return true
        val n = " " + norm(c.name + " " + c.uploader) + " "
        return tt.count { hasWord(n, it) } * 2 >= tt.size
    }

    /** Хотя бы одно основное слово артиста обязательно есть в названии или имени канала: чужой исполнитель не берётся. */
    private fun artistMatches(c: Cand, artist: String): Boolean {
        val at = tokens(artist)
        if (at.isEmpty()) return true
        val n = " " + norm(c.name + " " + c.uploader) + " "
        return at.any { hasWord(n, it) }
    }

    private fun score(c: Cand, artist: String, title: String, durSec: Int, music: Boolean): Double {
        val n = " " + norm(c.name + " " + c.uploader) + " "
        val tt = tokens(title)
        val at = tokens(artist)
        var s = 3.0 * tt.count { hasWord(n, it) } / maxOf(1, tt.size)
        s += 2.0 * at.count { hasWord(n, it) } / maxOf(1, at.size)
        val q = " " + norm("$artist $title") + " "
        for (b in bad) if (n.contains(" $b ") && !q.contains(" $b ")) s -= 2.5
        if (c.uploader.endsWith("- Topic")) s += 1.0
        if (durSec > 0 && c.dur > 0) {
            val d = abs(c.dur - durSec)
            s += when {
                d <= 3 -> 3.0
                d <= 8 -> 1.5
                d <= 20 -> 0.0
                else -> -3.0
            }
        }
        if (music) s += 0.5
        return s
    }
}
