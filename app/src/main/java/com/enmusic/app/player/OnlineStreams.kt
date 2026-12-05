package com.enmusic.app.player

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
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
 * Полный аудиопоток по запросу «исполнитель - название»: поиск на YouTube через NewPipeExtractor,
 * выбор лучшей аудиодорожки (M4A, максимальный битрейт), кеш ссылки до её срока годности.
 * Без API-ключей и аккаунтов. Все методы блокирующие: вызывать не из главного потока.
 */
object OnlineStreams {
    class Resolved(val url: String, val ext: String, val mime: String, val expiresAt: Long)

    private class Cand(val url: String, val name: String, val uploader: String, val dur: Long)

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

    /** Растёт, когда вместо полного трека пришлось играть 30-секундный фрагмент (читает AppViewModel). */
    @Volatile
    var fallbackTick = 0

    @Volatile
    var fallbackId: String? = null

    private val cache = ConcurrentHashMap<String, Resolved>()
    private val locks = ConcurrentHashMap<String, Any>()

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

    fun resolve(id: String, artist: String, title: String, durSec: Int): Resolved {
        val now = System.currentTimeMillis()
        cache[id]?.let { if (it.expiresAt > now) return it }
        val lock = locks.getOrPut(id) { Any() }
        synchronized(lock) {
            cache[id]?.let { if (it.expiresAt > System.currentTimeMillis()) return it }
            init()
            val r = if (id.startsWith("yt:")) direct(id, artist, title, durSec) else find(artist, title, durSec)
            cache[id] = r
            return r
        }
    }

    /** Трек найден поиском YouTube Music: берём поток по videoId, при неудаче ищем по «исполнитель - название». */
    private fun direct(id: String, artist: String, title: String, durSec: Int): Resolved {
        try {
            pick("https://www.youtube.com/watch?v=" + id.removePrefix("yt:"))?.let { return it }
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
        val query = "$artist - $title"
        var last: Exception? = null
        val seen = HashSet<String>()
        val modes = listOf(
            YoutubeSearchQueryHandlerFactory.MUSIC_SONGS to true,
            YoutubeSearchQueryHandlerFactory.VIDEOS to false
        )
        for ((filter, music) in modes) {
            val cands = try {
                search(query, filter)
            } catch (e: Exception) {
                last = e
                emptyList()
            }
            val ranked = cands
                .filter { seen.add(it.url) && titleMatches(it, title) }
                .sortedByDescending { score(it, artist, title, durSec, music) }
                .take(3)
            for (c in ranked) {
                try {
                    val r = pick(c.url)
                    if (r != null) return r
                } catch (e: Exception) {
                    last = e
                }
            }
        }
        throw IOException("Нет аудиопотока для «$query»", last)
    }

    private fun search(query: String, filter: String): List<Cand> {
        val yt = ServiceList.YouTube
        val handler = yt.searchQHFactory.fromQuery(query, listOf(filter), "")
        val ex = yt.getSearchExtractor(handler)
        ex.fetchPage()
        return ex.initialPage.items
            .filterIsInstance<StreamInfoItem>()
            .take(10)
            .map { Cand(it.url, it.name ?: "", it.uploaderName ?: "", it.duration) }
    }

    private fun pick(url: String): Resolved? {
        val info = StreamInfo.getInfo(ServiceList.YouTube, url)
        val list = info.audioStreams.filter {
            it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && it.isUrl && !it.content.isNullOrEmpty()
        }
        if (list.isEmpty()) return null
        val best = list.sortedWith(
            compareByDescending<AudioStream> { it.format == MediaFormat.M4A }.thenByDescending { it.averageBitrate }
        ).first()
        val link = best.content
        val exp = Regex("[?&]expire=(\\d+)").find(link)?.groupValues?.get(1)?.toLongOrNull()
        val until = if (exp != null) exp * 1000L - 10 * 60_000L else System.currentTimeMillis() + 2 * 3_600_000L
        return Resolved(link, best.format?.suffix ?: "m4a", best.format?.mimeType ?: "audio/mp4", until)
    }

    // ---------- выбор подходящего видео ----------

    private val nonWord = Regex("[^\\p{L}\\p{N}]+")
    private val bad = listOf(
        "karaoke", "караоке", "cover", "кавер", "reaction", "tutorial", "slowed", "sped up",
        "nightcore", "8d", "live", "concert", "instrumental", "минус", "remix"
    )

    private fun norm(s: String): String = s.lowercase().replace(nonWord, " ").trim()

    private fun tokens(s: String): List<String> = norm(s).split(' ').filter { it.length > 1 }

    private fun titleMatches(c: Cand, title: String): Boolean {
        val tt = tokens(title)
        if (tt.isEmpty()) return true
        val n = " " + norm(c.name + " " + c.uploader) + " "
        return tt.count { n.contains(it) } * 2 >= tt.size
    }

    private fun score(c: Cand, artist: String, title: String, durSec: Int, music: Boolean): Double {
        val n = " " + norm(c.name + " " + c.uploader) + " "
        val tt = tokens(title)
        val at = tokens(artist)
        var s = 3.0 * tt.count { n.contains(it) } / maxOf(1, tt.size)
        s += 2.0 * at.count { n.contains(it) } / maxOf(1, at.size)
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
