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
class OnlineRow(val id: String, val name: String, internal val genre: OnlineApi.Genre? = null) {
    val tracks = mutableStateListOf<Track>()
    var loading by mutableStateOf(false)
        internal set
    var done by mutableStateOf(false)
        internal set
    internal var index = 0
    internal var failures = 0
    internal val seen = HashSet<String>()
    internal var queue: ArrayDeque<Long>? = null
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
    val genres = mutableStateListOf<OnlineRow>()
    val rec = OnlineRow("rec", "Рекомендации для вас")

    private val cache = mutableStateMapOf<String, Track>()
    private var seedNames: () -> List<String> = { emptyList() }

    fun find(id: String): Track? = cache[id]

    fun register(list: List<Track>) {
        for (t in list) if (t.online) cache[t.id] = t
    }

    fun genreRow(id: String): OnlineRow? = genres.firstOrNull { it.id == id }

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
            register(r.hero)
            register(r.top)
            genres.clear()
            genres.addAll(r.genres.map { OnlineRow("g${it.id}", it.name, it) })
            rec.tracks.clear()
            rec.seen.clear()
            rec.index = 0
            rec.failures = 0
            rec.done = false
            rec.queue = null
            recFallback = r.top.filter { it.artistId != 0L }.map { it.artistId }.distinct().take(4)
            status = Status.OK
            rev++
        }
    }

    private class Home(val hero: List<Track>, val top: List<Track>, val genres: List<OnlineApi.Genre>)

    private var recFallback: List<Long> = emptyList()

    private fun <T> safe(f: () -> List<T>): List<T> = try {
        f()
    } catch (e: Exception) {
        emptyList()
    }

    private fun loadHome(): Home? {
        val (hero, top, genres) = kotlinx.coroutines.runBlocking {
            val a10 = async(Dispatchers.IO) { safe { OnlineApi.appleSongs(10) } }
            val a50 = async(Dispatchers.IO) { safe { OnlineApi.appleSongs(50) } }
            val d50 = async(Dispatchers.IO) { safe { OnlineApi.deezerChart(50).tracks } }
            val gl = async(Dispatchers.IO) { safe { OnlineApi.deezerGenres() } }
            val ah = a10.await()
            val ap = a50.await()
            val dz = d50.await()
            val h = if (ah.isNotEmpty()) ah else dz.take(10)
            Triple(h, mix(ap, dz, 50), gl.await().take(14))
        }
        if (hero.isEmpty() && top.isEmpty()) return null
        return Home(hero, top, genres)
    }

    /** Apple и Deezer по очереди, без повторов одной и той же песни. */
    private fun mix(a: List<Track>, b: List<Track>, limit: Int): List<Track> {
        val out = ArrayList<Track>()
        val keys = HashSet<String>()
        var i = 0
        while (out.size < limit && (i < a.size || i < b.size)) {
            if (i < a.size && keys.add(OnlineApi.key(a[i]))) out.add(a[i])
            if (out.size < limit && i < b.size && keys.add(OnlineApi.key(b[i]))) out.add(b[i])
            i++
        }
        return out
    }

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
                    if (row === rec) recPage(row) else genrePage(row)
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

    // ---------- рекомендации: похожие артисты по прослушанному ----------

    private fun recPage(row: OnlineRow): List<Track> {
        var q = row.queue
        if (q == null) {
            q = ArrayDeque(relatedArtists())
            row.queue = q
        }
        val out = ArrayList<Track>()
        while (out.isEmpty()) {
            val take = ArrayList<Long>()
            while (take.size < 3) take.add(q.removeFirstOrNull() ?: break)
            if (take.isEmpty()) break
            out.addAll(take.flatMap { safe { OnlineApi.deezerArtistTop(it, 8) } })
        }
        return out
    }

    private fun relatedArtists(): List<Long> {
        val seeds = ArrayList<Long>()
        for (h in loadHistory()) {
            val id = if (h.id != 0L) h.id else safeId(h.name)
            if (id != 0L && id !in seeds) seeds.add(id)
            if (seeds.size >= 5) break
        }
        if (seeds.isEmpty()) {
            for (n in seedNames()) {
                val id = safeId(n)
                if (id != 0L && id !in seeds) seeds.add(id)
                if (seeds.size >= 4) break
            }
        }
        if (seeds.isEmpty()) seeds.addAll(recFallback)
        val lists = seeds.map { s -> safe { OnlineApi.deezerRelated(s, 12) }.map { it.id } }
        val out = ArrayList<Long>()
        var i = 0
        while (out.size < 40 && lists.any { i < it.size }) {
            for (l in lists) {
                val id = l.getOrNull(i) ?: continue
                if (id !in out && id !in seeds) out.add(id)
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
