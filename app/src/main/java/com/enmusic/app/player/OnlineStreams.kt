package com.enmusic.app.player

import android.content.Context
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import okhttp3.ConnectionPool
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
 * Класс качества онлайн-потока.
 * HI_RES: lossless кодек выше 16 бит или 48 кГц. LOSSLESS: lossless кодек не выше 16 бит и 48 кГц.
 * LOSSY: Opus, AAC/M4A, MP3, Vorbis (никогда не получают LOSSLESS и HI_RES, какой бы ни был битрейт).
 * UNKNOWN: кодек не распознан или метаданных недостаточно.
 */
enum class OnlineQualityTier { HI_RES, LOSSLESS, LOSSY, UNKNOWN }

/** Кодек из названия, MIME или расширения: сжатие без потерь (FLAC, ALAC, WAV/PCM). */
fun isLosslessCodec(codec: String): Boolean {
    val c = codec.lowercase()
    return c.contains("flac") || c.contains("alac") || c.contains("wav") || c.contains("pcm") || c.contains("aiff")
}

/** Кодек со сжатием с потерями: Opus, AAC/M4A, MP3, Vorbis. Lossless-признаки проверяются раньше, см. classifyOnlineQuality. */
fun isLossyCodec(codec: String): Boolean {
    val c = codec.lowercase()
    return c.contains("opus") || c.contains("aac") || c.contains("m4a") || c.contains("mp4a") ||
        c.contains("mp3") || c.contains("mpeg") || c.contains("vorbis") || c.contains("webm") || c.contains("ogg")
}

/**
 * Класс качества по кодеку и реальным метаданным потока (sampleRate в Гц, bitDepth в битах, 0 = неизвестно).
 * Lossy кодек всегда LOSSY. Lossless кодек: sampleRate > 48000 или bitDepth > 16 дают HI_RES, иначе LOSSLESS;
 * если не известны ни частота, ни разрядность, класс UNKNOWN (по одному кодеку Hi-Res не исключить).
 */
fun classifyOnlineQuality(codec: String, sampleRate: Int, bitDepth: Int): OnlineQualityTier = when {
    codec.isBlank() -> OnlineQualityTier.UNKNOWN
    isLosslessCodec(codec) -> when {
        sampleRate <= 0 && bitDepth <= 0 -> OnlineQualityTier.UNKNOWN
        sampleRate > 48_000 || bitDepth > 16 -> OnlineQualityTier.HI_RES
        else -> OnlineQualityTier.LOSSLESS
    }
    isLossyCodec(codec) -> OnlineQualityTier.LOSSY
    else -> OnlineQualityTier.UNKNOWN
}

/**
 * Полный аудиопоток по запросу «исполнитель - название»: поиск на YouTube (песни, видео), затем на SoundCloud
 * через NewPipeExtractor, выбор аудиодорожки (M4A, Opus/WebM и другие) по выбранному качеству,
 * кеш ссылки до её срока годности.
 * Без API-ключей и аккаунтов. Все методы блокирующие: вызывать не из главного потока.
 */
object OnlineStreams {
    /**
     * Найденный поток. codec: «Opus», «AAC», «MP3», «Vorbis», «FLAC» и т. п. (пусто: не распознан).
     * bitrateKbps, sampleRate (Гц), bitDepth (бит), channels: 0, если поток их не сообщает.
     * qualityTier: см. OnlineQualityTier, для lossy кодеков всегда LOSSY.
     */
    class Resolved(
        val url: String,
        val ext: String,
        val mime: String,
        val expiresAt: Long,
        val src: String = "",
        val codec: String = "",
        val bitrateKbps: Int = 0,
        val sampleRate: Int = 0,
        val bitDepth: Int = 0,
        val channels: Int = 0,
        val qualityTier: OnlineQualityTier = OnlineQualityTier.UNKNOWN
    )

    private class Cand(val url: String, val name: String, val uploader: String, val dur: Long)

    /** Кандидат с подходящими названием и артистом, но с сильно другой длительностью: берётся только в последнюю очередь. */
    private class Late(val service: StreamingService, val cand: Cand, val score: Double)

    /** Результат поиска по YouTube Music: videoId, название, исполнитель, длительность и обложка. */
    class Hit(val videoId: String, val title: String, val artist: String, val durSec: Int, val thumb: String)

    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            // короткие таймауты: зависший запрос не держит старт трека десятки секунд
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            // параллельные поиски и открытие потоков переиспользуют уже установленные TLS-соединения
            .connectionPool(ConnectionPool(12, 5, TimeUnit.MINUTES))
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    /** Растёт, когда полный поток трека найти не удалось и трек пропущен (читает AppViewModel). */
    @Volatile
    var fallbackTick = 0

    @Volatile
    var fallbackId: String? = null

    /** Треки, для которых find() не нашёл поток (UI может скрывать или помечать их). Очищается при успешном resolve. */
    val deadIds = ConcurrentHashMap.newKeySet<String>()

    fun isDead(id: String): Boolean = deadIds.contains(id)

    /** Доп. время на запасные запросы (primaryArtist / cleanTitle), если они отличаются от исходных. */
    private const val FALLBACK_EXTRA_MS = 8_000L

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
    // 2 потока: фоновая предзагрузка следующих треков не забивает канал и не тормозит старт текущей песни
    private val pool = Executors.newFixedThreadPool(2) { r -> Thread(r, "enmusic-prefetch").apply { isDaemon = true } }

    // кешируемый пул без верхнего предела: параллельные поиски (MUSIC_SONGS + VIDEOS) и submitPick не ждут друг друга
    private val searchPool = Executors.newCachedThreadPool { r -> Thread(r, "enmusic-search").apply { isDaemon = true } }
    private const val SRC_LIMIT = 800

    /** Сколько лучших кандидатов каждого источника открывается параллельно. */
    private const val FAST_PICK = 2
    private const val SEARCH_WAIT_S = 10L
    private const val PICK_WAIT_S = 12L

    /** Сколько ждать лучшего кандидата (YouTube Music), прежде чем взять любой уже готовый поток другого кандидата. */
    private const val PRIORITY_GRACE_MS = 2_200L

    /** Общий бюджет времени на поиск одного трека: после него новые запросы не начинаются. */
    private const val FIND_BUDGET_MS = 10_000L

    /** Версия формата сохранённых ссылок: при увеличении все старые записи сбрасываются. */
    private const val SRC_VER = 4
    private const val SRC_VER_KEY = "__ver"

    @Volatile
    private var ready = false

    private val warming = AtomicBoolean(false)

    @Volatile
    private var lastWarm = 0L

    /**
     * Лёгкий фоновый прогрев: поднимает NewPipe, устанавливает TLS-соединения с YouTube / YouTube Music
     * и делает один маленький поиск, чтобы NewPipe заранее получил клиентские данные YouTube.
     * Первый трек, нажатый пользователем, не ждёт холодного старта. Вызывать из Dispatchers.IO.
     * Повторные вызовы дёшевы: сеть прогревается не чаще раза в две минуты, параллельные вызовы схлопываются.
     */
    fun warmUp() {
        try {
            init()
        } catch (e: Exception) {
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastWarm < WARM_EVERY_MS) return
        if (!warming.compareAndSet(false, true)) return
        try {
            lastWarm = now
            val quick = http.newBuilder().callTimeout(5, TimeUnit.SECONDS).build()
            val jobs = ArrayList<Future<*>>()
            // TLS + HTTP/2 к хостам, куда пойдут запросы поиска и извлечения
            for (u in WARM_URLS) {
                jobs.add(searchPool.submit(Callable {
                    try {
                        quick.newCall(okhttp3.Request.Builder().head().url(u).header("User-Agent", NpDownloader.USER_AGENT).build())
                            .execute().use { }
                    } catch (e: Exception) {
                    }
                    null
                }))
            }
            // один пробный поиск: NewPipe получает версию клиента и visitor data YouTube, классы загружаются в память
            jobs.add(searchPool.submit(Callable {
                try {
                    searchItems("music", YoutubeSearchQueryHandlerFactory.MUSIC_SONGS)
                } catch (e: Exception) {
                }
                null
            }))
            for (j in jobs) {
                try {
                    j.get(WARM_WAIT_S, TimeUnit.SECONDS)
                } catch (e: Exception) {
                    j.cancel(true)
                }
            }
        } finally {
            warming.set(false)
        }
    }

    private const val WARM_EVERY_MS = 2 * 60_000L
    private const val WARM_WAIT_S = 8L
    private val WARM_URLS = listOf("https://www.youtube.com/", "https://music.youtube.com/")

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

    /**
     * Заранее находит ссылку трека (следующего в очереди), пока играет текущий. Ошибки молча игнорируются.
     * skip проверяется уже в фоновом потоке (можно безопасно обращаться к диску): true значит «трек уже в AudioCache, ссылка не нужна».
     */
    fun prefetch(id: String, artist: String, title: String, durSec: Int, skip: () -> Boolean = { false }) {
        if (id.isEmpty()) return
        val c = cache[id]
        if (c != null && c.expiresAt > System.currentTimeMillis()) return
        if (!inflight.add(id)) return
        pool.execute {
            try {
                if (!skip()) resolve(id, artist, title, durSec)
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
            val r = try {
                if (id.startsWith("yt:")) {
                    direct(id, artist, title, durSec)
                } else {
                    fromSaved(id) ?: find(artist, title, durSec).also { rememberSrc(id, it.src) }
                }
            } catch (e: IOException) {
                // find() не нашёл поток
                deadIds.add(id)
                throw e
            }
            deadIds.remove(id)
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

    /** Источник поиска: сервис, фильтр и признак раздела YouTube Music. */
    private class Src(val service: StreamingService, val filter: String, val music: Boolean)

    /** Общее состояние одного вызова find(): отброшенные ссылки, запасные кандидаты и последняя ошибка. */
    private class Ctx(
        val artist: String,
        val title: String,
        val durSec: Int,
        val seen: HashSet<String> = HashSet(),
        val late: ArrayList<Late> = ArrayList(),
        val err: AtomicReference<Exception?> = AtomicReference(null)
    )

    private val YT_SRC by lazy {
        listOf(
            Src(ServiceList.YouTube, YoutubeSearchQueryHandlerFactory.MUSIC_SONGS, true),
            Src(ServiceList.YouTube, YoutubeSearchQueryHandlerFactory.VIDEOS, false)
        )
    }
    private val SC_SRC by lazy {
        listOf(Src(ServiceList.SoundCloud, SoundcloudSearchQueryHandlerFactory.TRACKS, false))
    }

    /**
     * Быстрый поиск потока. Этап 1: один запрос «исполнитель - название» уходит в YouTube Music и в видео
     * одновременно, берутся 1-2 лучших кандидата каждого источника и их потоки открываются параллельно.
     * Этап 2 (только если этап 1 ничего не дал): запрос «исполнитель название», затем SoundCloud, затем запасные
     * кандидаты с другой длительностью. Общий бюджет времени ограничен, длинных цепочек повторов нет.
     */
    private fun find(artist: String, title: String, durSec: Int): Resolved {
        val ctx = Ctx(artist, title, durSec)
        val started = System.currentTimeMillis()
        val ct = cleanTitle(title)
        val pa = primaryArtist(artist)
        val hasFallback = pa != artist || ct != title
        val budget = FIND_BUDGET_MS + if (hasFallback) FALLBACK_EXTRA_MS else 0L
        fun left(): Boolean = System.currentTimeMillis() - started < budget

        val q0 = "$artist - $title"
        // порядок: основной, запасные по primaryArtist/cleanTitle, затем прежний «артист название»; дубликаты схлопываются
        val ytQueries = linkedSetOf(q0, "$pa - $ct", "$pa $ct", "$artist $title")
        val scQueries = linkedSetOf(q0, "$pa - $ct", "$pa $ct")

        for ((i, q) in ytQueries.withIndex()) {
            if (i > 0 && !left()) break
            race(YT_SRC, q, ctx)?.let { return it }
        }
        for (q in scQueries) {
            if (!left()) break
            race(SC_SRC, q, ctx)?.let { return it }
        }
        if (left()) {
            // тот же артист и название, но длительность сильно отличается (для Mixed сюда ничего не попадает)
            val extra = ctx.late.sortedByDescending { it.score }.take(FAST_PICK)
            val cs = ExecutorCompletionService<Resolved?>(searchPool)
            val futures = extra.map { l -> submitPick(cs, l.service, l.cand.url, ctx) }
            awaitFirst(cs, futures)?.let { return it }
        }
        throw IOException("Нет аудиопотока для «$artist - $title»", ctx.err.get())
    }

    /**
     * Один запрос во все источники сразу (поиск параллельный), затем открытие потоков по группам.
     * Сначала только музыкальные источники (YouTube Music #1, #2). Если после rank() там есть хотя бы один кандидат,
     * pick() для VIDEOS не запускается вообще; к видео переходим, только если музыкальных кандидатов нет
     * или ни один их поток не открылся.
     */
    private fun race(srcs: List<Src>, query: String, ctx: Ctx): Resolved? {
        val searches = srcs.map { src ->
            searchPool.submit(Callable { search(src.service, query, src.filter) })
        }
        val ranked = ArrayList<Pair<Src, List<Cand>>>()
        for ((i, f) in searches.withIndex()) {
            val src = srcs[i]
            val cands = try {
                f.get(SEARCH_WAIT_S, TimeUnit.SECONDS)
            } catch (e: ExecutionException) {
                ctx.err.set((e.cause as? Exception) ?: e)
                emptyList()
            } catch (e: Exception) {
                f.cancel(true)
                ctx.err.set(e)
                emptyList()
            }
            ranked.add(src to rank(src, cands, ctx))
        }
        val (musicSrcs, videoSrcs) = ranked.partition { it.first.music }
        // группы запускаются строго по очереди: следующая группа только после неудачи предыдущей
        for (group in listOf(musicSrcs, videoSrcs)) {
            val order = ArrayList<Pair<StreamingService, String>>()
            for ((src, list) in group) {
                for (k in 0 until FAST_PICK) {
                    list.getOrNull(k)?.let { order.add(src.service to it.url) }
                }
            }
            if (order.isEmpty()) continue
            val cs = ExecutorCompletionService<Resolved?>(searchPool)
            val futures = order.map { (service, url) -> submitPick(cs, service, url, ctx) }
            awaitFirst(cs, futures)?.let { return it }
        }
        return null
    }

    private fun submitPick(cs: ExecutorCompletionService<Resolved?>, service: StreamingService, url: String, ctx: Ctx): Future<Resolved?> =
        cs.submit(Callable {
            try {
                pick(service, url)
            } catch (e: Exception) {
                ctx.err.set(e)
                null
            }
        })

    /**
     * Берёт первый готовый поток. Сначала короткое окно PRIORITY_GRACE_MS ждёт кандидата с наивысшим приоритетом
     * (YouTube Music выше видео): если он успел, берётся он. Когда окно прошло, побеждает любой уже готовый непустой
     * результат (с меньшим индексом при равенстве), а все остальные задачи отменяются. Общий лимит: PICK_WAIT_S.
     */
    private fun awaitFirst(cs: ExecutorCompletionService<Resolved?>, futures: List<Future<Resolved?>>): Resolved? {
        val n = futures.size
        if (n == 0) return null
        val done = BooleanArray(n)
        val results = arrayOfNulls<Resolved>(n)
        val start = System.currentTimeMillis()
        val graceEnd = start + PRIORITY_GRACE_MS
        val end = start + PICK_WAIT_S * 1000L
        var graceOver = false
        var finished = 0

        // лучший из уже готовых; пока окно открыто, незавершённый кандидат выше по приоритету блокирует выбор
        fun decide(): Resolved? {
            for (i in 0 until n) {
                if (done[i]) {
                    results[i]?.let { return it }
                } else if (!graceOver) {
                    return null
                }
            }
            return null
        }

        fun finish(win: Resolved?): Resolved? {
            for (f in futures) if (!f.isDone) f.cancel(true)
            return win
        }

        while (finished < n) {
            val now = System.currentTimeMillis()
            if (now >= end) break
            if (!graceOver && now >= graceEnd) {
                graceOver = true
                decide()?.let { return finish(it) }
            }
            val limit = if (graceOver) end else minOf(graceEnd, end)
            val polled: Future<Resolved?>? = try {
                cs.poll(maxOf(1L, limit - now), TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                finish(null)
                throw e
            }
            val f = polled ?: continue
            val idx = futures.indexOf(f)
            if (idx < 0 || done[idx]) continue
            done[idx] = true
            finished++
            results[idx] = try {
                f.get()
            } catch (e: Exception) {
                null
            }
            decide()?.let { return finish(it) }
        }
        return finish(null)
    }

    /** Отбор и ранжирование кандидатов источника: не больше FAST_PICK лучших; далёкие по длительности уходят в запас. */
    private fun rank(src: Src, cands: List<Cand>, ctx: Ctx): List<Cand> {
        val mixed = isMixed(ctx.title)
        val base = cands.filter {
            ctx.seen.add(it.url) && titleMatches(it, ctx.title) && artistMatches(it, ctx.artist) &&
                !tooShort(it, ctx.durSec, mixed)
        }
        // для миксов длительность не сравнивается: «далёких» кандидатов нет
        val (far, near) = if (mixed) emptyList<Cand>() to base else base.partition { durFar(it, ctx.durSec) }
        for (c in far) ctx.late.add(Late(src.service, c, score(c, ctx.artist, ctx.title, ctx.durSec, src.music)))
        return near
            .sortedByDescending { score(it, ctx.artist, ctx.title, ctx.durSec, src.music) }
            .take(FAST_PICK)
    }

    /**
     * 30-секундные фрагменты отбрасываются, только если сам трек не короткий (durSec == 0 или > 55).
     * Для коротких оригиналов и скитов (durSec 1..55) кандидаты 1..45 сек не отбрасываются.
     * Сравнение с длительностью — кроме Mixed.
     */
    private fun tooShort(c: Cand, durSec: Int, mixed: Boolean = false): Boolean {
        if (c.dur in 1..45 && (durSec == 0 || durSec > 55)) return true
        if (mixed) return false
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

    /** Битрейт потока в кбит/с. averageBitrate приходит в кбит/с, bitrate у части потоков в бит/с: значения от 1000 переводятся. */
    private fun bitrate(s: AudioStream): Int {
        if (s.averageBitrate > 0) return s.averageBitrate
        val b = s.bitrate
        return if (b >= 1_000) b / 1_000 else maxOf(b, 0)
    }

    /** Кодек потока по формату, MIME и расширению. Пусто, если не распознан. */
    private fun codecOf(s: AudioStream): String {
        val f = s.format
        val n = (f as? Enum<*>)?.name.orEmpty().uppercase()
        val m = f?.mimeType.orEmpty().lowercase()
        val x = f?.suffix.orEmpty().lowercase()
        return when {
            n.contains("FLAC") || m.contains("flac") || x == "flac" -> "FLAC"
            n.contains("ALAC") || m.contains("alac") -> "ALAC"
            n.contains("WAV") || m.contains("wav") || x == "wav" -> "WAV"
            n.contains("OPUS") || m.contains("opus") || x == "opus" -> "Opus"
            n.contains("MP3") || m.contains("mpeg") || x == "mp3" -> "MP3"
            m.contains("vorbis") || n.contains("OGG") || m.contains("ogg") || x == "ogg" -> "Vorbis"
            n.contains("M4A") || m.contains("mp4") || m.contains("aac") || x == "m4a" || x == "mp4" -> "AAC"
            // WebM-аудио несёт только Opus или Vorbis, оба с потерями
            n.contains("WEBMA") || m.contains("webm") -> "Opus/Vorbis"
            else -> ""
        }
    }

    /** Частота дискретизации потока, Гц. 0: сервис её не сообщил. */
    private fun sampleRateOf(s: AudioStream): Int = try {
        maxOf(s.itagItem?.sampleRate ?: 0, 0)
    } catch (e: Exception) {
        0
    }

    /** Число каналов потока. 0: сервис его не сообщил. */
    private fun channelsOf(s: AudioStream): Int = try {
        maxOf(s.itagItem?.audioChannels ?: 0, 0)
    } catch (e: Exception) {
        0
    }

    /** Разрядность потока. YouTube и SoundCloud её не сообщают (lossless-источников там нет), значение 0 значит «неизвестно». */
    @Suppress("UNUSED_PARAMETER")
    private fun bitDepthOf(s: AudioStream): Int = 0

    private fun nearest(list: List<AudioStream>, target: Int): AudioStream = list.sortedWith(
        compareBy<AudioStream> { if (bitrate(it) > 0) abs(bitrate(it) - target) else Int.MAX_VALUE }
            .thenByDescending { it.format == MediaFormat.M4A }
            .thenByDescending { bitrate(it) }
    ).first()

    /** Приоритет формата при равном битрейте: Opus, затем M4A, затем остальные. */
    private fun fmtRank(s: AudioStream): Int {
        val f = s.format
        val n = (f as? Enum<*>)?.name.orEmpty()
        return if (n.contains("OPUS")) 2 else if (f == MediaFormat.M4A) 1 else 0
    }

    /**
     * Самый качественный поток: сначала lossless (при нескольких выше частота, затем разрядность),
     * потом максимальный реальный битрейт; при равном битрейте Opus, затем M4A.
     * Частота и разрядность сравниваются только у lossless: у Opus 48 кГц и AAC 44,1 кГц это не признак качества.
     */
    private fun maxBitrate(list: List<AudioStream>): AudioStream = list.sortedWith(
        compareByDescending<AudioStream> { if (isLosslessCodec(codecOf(it))) 1 else 0 }
            .thenByDescending { if (isLosslessCodec(codecOf(it))) sampleRateOf(it) else 0 }
            .thenByDescending { if (isLosslessCodec(codecOf(it))) bitDepthOf(it) else 0 }
            .thenByDescending { bitrate(it) }
            .thenByDescending { fmtRank(it) }
    ).first()

    /**
     * Выбор дорожки строго по режиму: Авто и Высокое — самый качественный поток (lossless, затем максимальный битрейт),
     * Низкое ~128, Среднее ~240. Выбранный поток играет через общий тракт плеера: эквалайзер, PEQ, усиление, лимитер
     * и DVC работают одинаково для любого источника, потому что обрабатывается уже декодированный звук.
     */
    private fun choose(list: List<AudioStream>, q: Int): AudioStream = when (q) {
        Q_MID -> nearest(list, 240)
        Q_LOW -> nearest(list, 128)
        else -> maxBitrate(list)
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
        val codec = codecOf(best)
        val rate = sampleRateOf(best)
        val depth = bitDepthOf(best)
        return Resolved(
            url = link,
            ext = best.format?.suffix ?: "m4a",
            mime = best.format?.mimeType ?: "audio/mp4",
            expiresAt = until,
            src = url,
            codec = codec,
            bitrateKbps = bitrate(best),
            sampleRate = rate,
            bitDepth = depth,
            channels = channelsOf(best),
            qualityTier = classifyOnlineQuality(codec, rate, depth)
        )
    }

    // ---------- выбор подходящего видео ----------

    private val nonWord = Regex("[^\\p{L}\\p{N}]+")
    private val bad = listOf(
        "karaoke", "караоке", "cover", "кавер", "reaction", "tutorial", "slowed", "sped up",
        "nightcore", "8d", "live", "concert", "instrumental", "минус", "remix",
        "клип", "бейнебаян", "бейне", "концерт", "жанды", "той", "кеш", "шоу", "премьера",
        "тизер", "teaser", "snippet", "акустика", "acoustic", "пародия",
        "video", "видео", "видеоклип", "клипа", "клипы", "концерта", "live at", "live session",
        "visualizer", "lyric video", "реакция", "интервью"
    )

    /** Признаки видео-клипа: штрафуются у обычных YouTube-видео (music == false), если их нет в запросе. */
    private val videoMarks = listOf(
        "official video", "music video", "video clip", "mv", "клип", "бейнебаян",
        "video", "видео", "видеоклип", "клипа", "клипы", "концерта", "live at", "live session",
        "visualizer", "lyric video", "реакция", "интервью"
    )

    private fun norm(s: String): String = s.lowercase().replace(nonWord, " ").trim()

    private fun tokens(s: String): List<String> = norm(s).split(' ').filter { it.length > 1 }

    /** Слово найдено целиком (границы — пробелы нормализованной строки), а не внутри другого слова. */
    private fun hasWord(n: String, t: String): Boolean = n.contains(" $t ")

    private val mixedWord = Regex("\\bmixed\\b", RegexOption.IGNORE_CASE)
    private val titleSuffix = Regex(
        "\\s*[\\(\\[][^)\\]]*\\b(mixed|apple music live)\\b[^)\\]]*[\\)\\]]",
        RegexOption.IGNORE_CASE
    )
    private val trailingMixed = Regex("\\s*[-–—:]?\\s*\\bmixed\\s*$", RegexOption.IGNORE_CASE)
    private val artistSplit = Regex(
        "\\s*[,;&+×]\\s*|\\s+(?:feat\\.?|ft\\.?|featuring|vs\\.?|x)\\s+",
        RegexOption.IGNORE_CASE
    )

    /** Название содержит Mixed: длительность трека из DJ-микса не сравнивается с найденным. */
    private fun isMixed(title: String): Boolean = mixedWord.containsMatchIn(title)

    /** Название без суффиксов (Mixed), [Mixed], (Apple Music Live) и хвостового «Mixed». */
    private fun cleanTitle(title: String): String {
        val r = title.replace(titleSuffix, "").replace(trailingMixed, "").trim()
        return r.ifEmpty { title.trim() }
    }

    /** Первый основной исполнитель: до «,», «&», «feat.», «ft.», «x» и т. п. */
    private fun primaryArtist(artist: String): String {
        val first = artist.split(artistSplit, 2).first().trim()
        return first.ifEmpty { artist.trim() }
    }

    /** Слово найдено целиком или (для длинных слов) в склеенной строке: «Nightmovin'» ~ «Night Movin'». */
    private fun hasToken(n: String, compact: String, t: String): Boolean =
        hasWord(n, t) || (t.length >= 6 && compact.contains(t))

    private fun titleMatches(c: Cand, title: String): Boolean {
        val tt = tokens(cleanTitle(title))
        if (tt.isEmpty()) return true
        val n = " " + norm(c.name + " " + c.uploader) + " "
        val compact = n.replace(" ", "")
        return tt.count { hasToken(n, compact, it) } * 2 >= tt.size
    }

    /** Достаточно совпадения основного исполнителя или любого значимого слова полной строки артистов. */
    private fun artistMatches(c: Cand, artist: String): Boolean {
        val all = tokens(artist)
        if (all.isEmpty()) return true
        val n = " " + norm(c.name + " " + c.uploader) + " "
        // слова короче 3 букв («at», «de») не считаются, иначе «Masters At Work» совпадёт с чем угодно
        val strong = (tokens(primaryArtist(artist)) + all).filter { it.length > 2 }.distinct()
        return strong.ifEmpty { all }.any { hasWord(n, it) }
    }

    private fun score(c: Cand, artist: String, title: String, durSec: Int, music: Boolean): Double {
        val n = " " + norm(c.name + " " + c.uploader) + " "
        val compact = n.replace(" ", "")
        val tt = tokens(cleanTitle(title))
        val at = tokens(artist)
        val ap = tokens(primaryArtist(artist))
        var s = 3.0 * tt.count { hasToken(n, compact, it) } / maxOf(1, tt.size)
        val aFull = at.count { hasWord(n, it) }.toDouble() / maxOf(1, at.size)
        val aPrim = ap.count { hasWord(n, it) }.toDouble() / maxOf(1, ap.size)
        s += 2.0 * maxOf(aFull, aPrim)
        // штраф считается по исходному запросу: если слово было в нём, не штрафуем
        val q = " " + norm("$artist $title") + " "
        var badHit = false
        for (b in bad) {
            if (n.contains(" $b ") && !q.contains(" $b ")) {
                s -= 5.0
                badHit = true
            }
        }
        // обычные YouTube-видео: клиповые маркеры в названии/канале, которых нет в запросе, один жёсткий штраф
        if (!music) {
            if (videoMarks.any { m -> n.contains(" $m ") && !q.contains(" $m ") }) {
                s -= 8.0
                badHit = true
            }
        }
        // чистый студийный звук
        if (c.uploader.endsWith("- Topic")) s += 3.5
        if (!badHit && (n.contains(" official audio ") || n.contains(" audio "))) s += 1.5
        if (!isMixed(title) && durSec > 0 && c.dur > 0) {
            val d = abs(c.dur - durSec)
            s += when {
                d <= 3 -> 3.0
                d <= 8 -> 1.5
                d <= 20 -> 0.0
                else -> -3.0
            }
        }
        if (music) s += 2.5
        return s
    }
}
