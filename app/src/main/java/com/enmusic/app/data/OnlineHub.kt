package com.enmusic.app.data

import android.app.Application
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** Горизонтальный ряд онлайн-каталога с подгрузкой страниц при прокрутке. */
class OnlineRow(
    val id: String,
    val name: String,
    internal val genre: OnlineApi.Genre? = null,
    internal val query: String? = null
) {
    val tracks = mutableStateListOf<Track>()
    var loading by mutableStateOf(false)
        internal set
    var done by mutableStateOf(false)
        internal set
    internal var index = 0
    internal var failures = 0
    internal val seen = HashSet<String>()
    internal var queue: ArrayDeque<Long>? = null
    internal var primed = false
}

/**
 * Состояние «Онлайн сервиса»: хиты, «Лучшие новые треки», рекомендации и жанры Deezer.
 * Всё изменение состояния идёт в главном потоке, сеть в Dispatchers.IO.
 */
class OnlineHub(app: Application, private val scope: CoroutineScope) {
    enum class Status { IDLE, LOADING, OK, ERROR }

    private val prefs = app.getSharedPreferences("enmusic_online", Context.MODE_PRIVATE)

    var status by mutableStateOf(Status.IDLE)
        private set

    /** Растёт при каждой успешной загрузке, чтобы экран мог перерисоваться. */
    var rev by mutableIntStateOf(0)
        private set

    val heroes = mutableStateListOf<Track>()
    val top = mutableStateListOf<Track>()
    val kz = mutableStateListOf<Track>()
    val ru = mutableStateListOf<Track>()
    val world = mutableStateListOf<Track>()
    val genres = mutableStateListOf<OnlineRow>()
    val rec = OnlineRow("rec", "Похоже на ваши треки")

    /** Подборки по поисковому запросу: Deezer search + YouTube Music. */
    val phonk = OnlineRow("x_phonk", "Фонк и энергия", query = "phonk")
    val epic = OnlineRow("x_epic", "Эпичная музыка", query = "epic orchestral")
    private val extraRows = listOf(phonk, epic)

    private val cache = mutableStateMapOf<String, Track>()
    private var seedNames: () -> List<String> = { emptyList() }

    fun find(id: String): Track? = cache[id]

    fun register(list: List<Track>) {
        for (t in list) if (t.online) cache[t.id] = t
    }

    fun genreRow(id: String): OnlineRow? = genres.firstOrNull { it.id == id }

    /** Онлайн-поиск: Deezer /search и YouTube Music параллельно, без повторов. Вызывать из корутины. */
    suspend fun search(q: String): List<Track> {
        val merged = withContext(Dispatchers.IO) {
            val dz = async { safe { OnlineApi.deezerSearch(q, 25).tracks } }
            val yt = async { safe { OnlineApi.youtubeSearch(q, 20) } }
            mix(dz.await(), yt.await(), 40)
        }
        register(merged)
        return merged
    }

    // ---------- загрузка главной ----------

    fun ensureLoaded(seeds: () -> List<String>) {
        seedNames = seeds
        if (status == Status.IDLE || status == Status.ERROR) reload()
    }

    fun reload() {
        if (status == Status.LOADING) return
        status = Status.LOADING
        scope.launch {
            val r = withContext(Dispatchers.IO) { loadHome() }
            if (r == null) {
                status = Status.ERROR
                return@launch
            }
            heroes.clear()
            heroes.addAll(r.hero)
            top.clear()
            top.addAll(r.top)
            kz.clear()
            kz.addAll(r.kz)
            ru.clear()
            ru.addAll(r.ru)
            world.clear()
            world.addAll(r.world)
            register(r.hero)
            register(r.top)
            register(r.kz)
            register(r.ru)
            register(r.world)
            genres.clear()
            genres.addAll(r.genres.map { OnlineRow("g${it.id}", it.name, it) })
            resetRow(rec)
            extraRows.forEach { resetRow(it) }
            recFallback = r.top.map { it.artist }.distinct().take(5)
            status = Status.OK
            rev++
        }
    }

    private class Home(
        val hero: List<Track>,
        val top: List<Track>,
        val kz: List<Track>,
        val ru: List<Track>,
        val world: List<Track>,
        val genres: List<OnlineApi.Genre>
    )

    private var recFallback: List<String> = emptyList()

    private fun resetRow(row: OnlineRow) {
        row.tracks.clear()
        row.seen.clear()
        row.index = 0
        row.failures = 0
        row.done = false
        row.queue = null
        row.primed = false
    }

    private fun <T> safe(f: () -> List<T>): List<T> = try {
        f()
    } catch (e: Exception) {
        emptyList()
    }

    /** Хиты Казахстана и России (Apple Music RSS) и мировые тренды (США) без латиноамериканской музыки. */
    private fun loadHome(): Home? {
        val h = kotlinx.coroutines.runBlocking {
            val kzA = async(Dispatchers.IO) { safe { OnlineApi.appleSongs(25, "kz") } }
            val ruA = async(Dispatchers.IO) { safe { OnlineApi.appleSongs(25, "ru") } }
            val usA = async(Dispatchers.IO) { safe { OnlineApi.appleSongs(25, "us") } }
            val gl = async(Dispatchers.IO) { safe { OnlineApi.deezerGenres() } }
            val kzL = kzA.await()
            val ruL = ruA.await()
            var usL = usA.await()
            if (kzL.isEmpty() && ruL.isEmpty() && usL.isEmpty()) {
                usL = safe { OnlineApi.deezerChart(50).tracks }
            }
            val hero = (if (kzL.isNotEmpty()) kzL else if (ruL.isNotEmpty()) ruL else usL).take(10)
            Home(hero, mixAll(listOf(usL, kzL, ruL), 50), kzL, ruL, usL, gl.await().take(14))
        }
        if (h.hero.isEmpty() && h.top.isEmpty()) return null
        return h
    }

    /** Несколько списков по очереди, без повторов одной и той же песни. */
    private fun mixAll(lists: List<List<Track>>, limit: Int): List<Track> {
        val out = ArrayList<Track>()
        val keys = HashSet<String>()
        var i = 0
        while (out.size < limit && lists.any { i < it.size }) {
            for (l in lists) {
                val t = l.getOrNull(i) ?: continue
                if (out.size < limit && keys.add(OnlineApi.key(t))) out.add(t)
            }
            i++
        }
        return out
    }

    /** Два списка по очереди, без повторов одной и той же песни. */
    private fun mix(a: List<Track>, b: List<Track>, limit: Int): List<Track> = mixAll(listOf(a, b), limit)

    // ---------- ряды и бесконечная подгрузка ----------

    fun ensureRow(row: OnlineRow) {
        if (row.tracks.isEmpty() && !row.loading && !row.done) loadMore(row)
    }

    fun loadMore(row: OnlineRow) {
        if (row.loading || row.done) return
        row.loading = true
        scope.launch {
            val got: List<Track>? = withContext(Dispatchers.IO) {
                try {
                    when {
                        row === rec -> recPage(row)
                        row.query != null -> queryPage(row)
                        else -> genrePage(row)
                    }
                } catch (e: Exception) {
                    null
                }
            }
            row.loading = false
            if (got == null) {
                row.failures++
                if (row.failures >= 3) row.done = true
                return@launch
            }
            row.failures = 0
            val fresh = got.filter { row.seen.add(it.id) }
            row.tracks.addAll(fresh)
            register(fresh)
            if (row === rec) {
                if (got.isEmpty()) row.done = true
            } else {
                row.index += PAGE
                if (got.size < PAGE || row.index >= lastTotal(row)) row.done = true
            }
        }
    }

    private val totals = ConcurrentHashMap<String, Int>()

    private fun lastTotal(row: OnlineRow): Int = totals[row.id] ?: Int.MAX_VALUE

    private fun genrePage(row: OnlineRow): List<Track> {
        val g = row.genre ?: return emptyList()
        val p = OnlineApi.deezerGenreChart(g, PAGE, row.index)
        if (p.total > 0) totals[row.id] = p.total
        return p.tracks
    }

    private fun queryPage(row: OnlineRow): List<Track> {
        val q = row.query ?: return emptyList()
        val p = OnlineApi.deezerSearch(q, PAGE, row.index)
        if (p.total > 0) totals[row.id] = p.total
        if (row.index > 0) return p.tracks
        val yt = safe { OnlineApi.youtubeSearch(q, 8) }
        return mix(p.tracks, yt, PAGE + 8)
    }

    // ---------- рекомендации: вкус пользователя (лайки + прослушивания) ----------

    private fun recPage(row: OnlineRow): List<Track> {
        var q = row.queue
        if (q == null) {
            q = ArrayDeque(relatedArtists())
            row.queue = q
        }
        val deezer = ArrayList<Track>()
        while (deezer.isEmpty()) {
            val take = ArrayList<Long>()
            while (take.size < 3) take.add(q.removeFirstOrNull() ?: break)
            if (take.isEmpty()) break
            deezer.addAll(take.flatMap { safe { OnlineApi.deezerArtistTop(it, 8) } })
        }
        // На первой странице добавляем YouTube Music по самым любимым артистам: так попадают казахские и редкие треки.
        val yt = ArrayList<Track>()
        if (!row.primed) {
            row.primed = true
            for (n in seedNames().take(2)) yt.addAll(safe { OnlineApi.youtubeSearch(n, 5) })
        }
        return mix(yt, deezer, 40)
    }

    /** Любимые артисты: сначала по лайкам и прослушиваниям (seedNames), затем по недавней истории. */
    private fun relatedArtists(): List<Long> {
        val hist = loadHistory()
        val names = (seedNames() + hist.map { it.name }).distinctBy { it.lowercase() }.take(6)
        val seeds = ArrayList<Long>()
        for (n in names) {
            val id = hist.firstOrNull { it.name.equals(n, true) && it.id != 0L }?.id ?: safeId(n)
            if (id != 0L && id !in seeds) seeds.add(id)
        }
        if (seeds.isEmpty()) {
            for (n in recFallback) {
                val id = safeId(n)
                if (id != 0L && id !in seeds) seeds.add(id)
                if (seeds.size >= 4) break
            }
        }
        val lists = seeds.map { s -> safe { OnlineApi.deezerRelated(s, 12) }.map { it.id } }
        val out = ArrayList<Long>()
        // сами любимые артисты идут первыми, затем похожие на них
        for (s in seeds) if (s !in out) out.add(s)
        var i = 0
        while (out.size < 40 && lists.any { i < it.size }) {
            for (l in lists) {
                val id = l.getOrNull(i) ?: continue
                if (id !in out) out.add(id)
            }
            i++
        }
        return out
    }

    private fun safeId(name: String): Long = try {
        OnlineApi.deezerArtistId(name)
    } catch (e: Exception) {
        0L
    }

    // ---------- история прослушивания (для рекомендаций) ----------

    private class Seen(val id: Long, val name: String)

    private fun loadHistory(): List<Seen> {
        val raw = prefs.getString("hist", null) ?: return emptyList()
        return try {
            val a = JSONArray(raw)
            (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                Seen(o.optLong("id"), o.optString("n"))
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Запоминает исполнителя прослушанного трека; свежие первыми, не больше 8. */
    fun noteListened(t: Track) {
        val name = t.artist.trim()
        if (name.isEmpty() || name.equals("Неизвестный", true) || name.equals("Unknown", true)) return
        val old = loadHistory().filter { !it.name.equals(name, true) }
        val list = listOf(Seen(t.artistId, name)) + old
        val a = JSONArray()
        list.take(8).forEach { a.put(JSONObject().put("id", it.id).put("n", it.name)) }
        prefs.edit().putString("hist", a.toString()).apply()
    }

    companion object {
        const val PAGE = 20
    }
}
