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
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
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
 * Состояние «Онлайн сервиса»: хиты Казахстана и мира, «Лучшие новые треки», рекомендации и ключевые жанры Deezer.
 * Всё изменение состояния идёт в главном потоке, сеть в Dispatchers.IO.
 */
class OnlineHub(app: Application, private val scope: CoroutineScope) {
    enum class Status { IDLE, LOADING, OK, ERROR }

    private val prefs = app.getSharedPreferences("enmusic_online", Context.MODE_PRIVATE)

    /** Каталог лежит на диске: при запуске он поднимается сразу, сеть нужна не чаще раза в час. */
    private val cacheFile = File(app.filesDir, "online_catalog.json")
    private var cachedAt = 0L
    private var lastAttempt = 0L
    private var refreshing = false
    private var saveJob: Job? = null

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
    private val extraRows = listOf(phonk)

    private val cache = mutableStateMapOf<String, Track>()
    private var seedNames: () -> List<String> = { emptyList() }

    /** Страницы артистов: ключ — имя исполнителя в нижнем регистре. */
    private val artistLists = mutableStateMapOf<String, List<Track>>()
    private val artistBusy = mutableStateListOf<String>()
    private val artistIds = ConcurrentHashMap<String, Long>()

    /** Растёт при каждом новом исполнителе в истории: подборки пересортировываются под вкус. */
    var tasteRev by mutableIntStateOf(0)
        private set
    private var recJob: Job? = null

    fun find(id: String): Track? = cache[id]

    fun register(list: List<Track>) {
        for (t in list) if (t.online) cache[t.id] = t
    }

    fun genreRow(id: String): OnlineRow? = genres.firstOrNull { it.id == id }

    // ---------- страница артиста ----------

    fun artistKey(name: String): String = name.trim().lowercase()

    fun artistTracks(name: String): List<Track> = artistLists[artistKey(name)] ?: emptyList()

    fun artistLoading(name: String): Boolean = artistKey(name) in artistBusy

    fun artistIdOf(name: String): Long = artistIds[artistKey(name)] ?: 0L

    /** Страницы, где нашлось слишком мало треков: при следующем открытии их пробуем загрузить заново. */
    private val artistWeak = HashSet<String>()

    /** Грузит до 50 полных треков именно этого исполнителя. Один раз на имя (слабые результаты пробуются снова). */
    fun loadArtist(name: String, knownId: Long = 0L) {
        val key = artistKey(name)
        if (key.isEmpty() || key in artistBusy) return
        if (artistLists.containsKey(key) && key !in artistWeak) return
        artistBusy.add(key)
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    fetchArtist(name.trim(), knownId)
                } catch (e: Exception) {
                    knownId to emptyList<Track>()
                }
            }
            if (res.first != 0L) artistIds[key] = res.first
            if (res.second.isNotEmpty()) {
                artistLists[key] = res.second
                register(res.second)
            }
            if (res.second.size < ARTIST_WEAK) artistWeak.add(key) else artistWeak.remove(key)
            artistBusy.remove(key)
        }
    }

    /**
     * Deezer: точный /search/artist (имя совпадает целиком) + /artist/{id}/top?limit=50,
     * плюс поиск iTunes и YouTube Music. Во всех источниках, кроме топа по id, имя артиста
     * сверяется строго (OnlineApi.artistMatches), поэтому «Grupo Tenka» и «Izumo Tenka» не попадают на страницу «Tenka».
     */
    private fun fetchArtist(name: String, knownId: Long): Pair<Long, List<Track>> {
        val id = if (knownId != 0L) knownId else safeOne { OnlineApi.deezerArtistExact(name) }?.id ?: 0L
        val all = kotlinx.coroutines.runBlocking {
            val top = async(Dispatchers.IO) { if (id != 0L) safe { OnlineApi.deezerArtistTop(id, ARTIST_LIMIT) } else emptyList() }
            val dzs = async(Dispatchers.IO) { safe { OnlineApi.deezerArtistSearchTracks(name, ARTIST_LIMIT) } }
            val itu = async(Dispatchers.IO) { safe { OnlineApi.itunesArtistSongs(name, ARTIST_LIMIT) } }
            val yt1 = async(Dispatchers.IO) { safe { OnlineApi.youtubeSearch(name, 30) } }
            val yt2 = async(Dispatchers.IO) { safe { OnlineApi.youtubeSearch("${OnlineApi.primaryArtist(name)} songs", 25) } }
            val strict = { l: List<Track> -> l.filter { OnlineApi.artistMatches(it.artist, name) } }
            // порядок: топ Deezer по id, iTunes и поиск Deezer (квадратные обложки), затем YouTube Music
            top.await() + strict(itu.await()) + strict(dzs.await()) + strict(yt1.await()) + strict(yt2.await())
        }
        val tracks = all.distinctBy { OnlineApi.key(it) }.take(ARTIST_LIMIT)
        return id to fixCovers(tracks)
    }

    private fun <T> safeOne(f: () -> T?): T? = try {
        f()
    } catch (e: Exception) {
        null
    }

    private fun isVideoThumb(c: String): Boolean = c.isEmpty() || c.contains("ytimg.com")

    /**
     * Треки из YouTube приходят с прямоугольным превью видео. Для них берётся квадратная обложка альбома
     * Deezer / iTunes: сначала из соседних треков списка, затем отдельным запросом. Блокирующая функция, вызывать из IO.
     */
    private fun fixCovers(list: List<Track>): List<Track> {
        val need = list.filter { it.id.startsWith("yt:") && isVideoThumb(it.cover) }.take(30)
        if (need.isEmpty()) return list
        val known = HashMap<String, String>()
        for (t in list) if (!t.id.startsWith("yt:") && t.cover.isNotEmpty()) known.putIfAbsent(OnlineApi.key(t), t.cover)
        val got = ConcurrentHashMap<String, String>()
        kotlinx.coroutines.runBlocking {
            for (chunk in need.chunked(6)) {
                chunk.map { t ->
                    async(Dispatchers.IO) {
                        val c = known[OnlineApi.key(t)] ?: try {
                            OnlineApi.squareCover(t.artist, t.title)
                        } catch (e: Exception) {
                            ""
                        }
                        if (c.isNotEmpty()) got.put(t.id, c)
                    }
                }.awaitAll()
            }
        }
        return list.map { t -> got[t.id]?.let { c -> t.copy(cover = c) } ?: t }
    }

    /** Онлайн-поиск: Deezer /search и YouTube Music параллельно, без повторов. Вызывать из корутины. */
    suspend fun search(q: String): List<Track> {
        val merged = withContext(Dispatchers.IO) {
            val dz = async { safe { OnlineApi.deezerSearch(q, 25).tracks } }
            val yt = async { safe { OnlineApi.youtubeSearch(q, 20) } }
            fixCovers(mix(dz.await(), yt.await(), 40))
        }
        register(merged)
        return merged
    }

    // ---------- загрузка главной ----------

    fun ensureLoaded(seeds: () -> List<String>) {
        seedNames = seeds
        if (status == Status.LOADING || refreshing) return
        when (status) {
            Status.IDLE, Status.ERROR -> refresh(false)
            Status.OK -> {
                val now = System.currentTimeMillis()
                val age = now - cachedAt
                // кэш моложе часа: сеть не трогаем; старше: тихо обновляем в фоне, экран не очищаем
                if ((age >= CACHE_TTL || age < 0L || kz.isEmpty()) && now - lastAttempt > RETRY_GAP) refresh(true)
            }
            Status.LOADING -> {}
        }
    }

    fun reload() = refresh(false)

    private fun refresh(silent: Boolean) {
        if (refreshing) return
        refreshing = true
        lastAttempt = System.currentTimeMillis()
        if (!silent) status = Status.LOADING
        scope.launch {
            val r = withContext(Dispatchers.IO) { loadHome() }
            if (r == null) {
                refreshing = false
                if (!silent) status = Status.ERROR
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
            applyGenres(r.genres, silent)
            if (!silent) {
                resetRow(rec)
                extraRows.forEach { resetRow(it) }
            }
            recFallback = r.top.map { it.artist }.distinct().take(5)
            cachedAt = System.currentTimeMillis()
            status = Status.OK
            rev++
            refreshing = false
            scheduleSave()
            if (silent) refreshRowsQuietly()
        }
    }

    /** Список жанров обновляется на месте: при тихом обновлении уже загруженные ряды остаются как были. */
    private fun applyGenres(list: List<OnlineApi.Genre>, keepRows: Boolean) {
        val ids = list.map { "g${it.id}" }
        if (keepRows && genres.map { it.id } == ids) return
        val old = genres.associateBy { it.id }
        genres.clear()
        genres.addAll(list.map { g -> (if (keepRows) old["g${g.id}"] else null) ?: OnlineRow("g${g.id}", g.name, g) })
    }

    /** Тихо подменяет первую страницу уже открытых рядов свежими данными, не показывая «Загрузка…». */
    private suspend fun refreshRowsQuietly() {
        val rows = listOf(rec) + extraRows + genres.toList()
        for (row in rows) {
            if (row.tracks.isEmpty() || row.loading) continue
            val scratch = OnlineRow(row.id, row.name, row.genre, row.query)
            val got: List<Track>? = withContext(Dispatchers.IO) {
                try {
                    when {
                        row === rec -> recPage(scratch)
                        row.query != null -> queryPage(scratch)
                        else -> genrePage(scratch)
                    }
                } catch (e: Exception) {
                    null
                }
            }
            val page = got ?: continue
            if (page.isEmpty() || row.loading) continue
            val fresh = page.filter { scratch.seen.add(it.id) }
            row.tracks.clear()
            row.seen.clear()
            row.seen.addAll(scratch.seen)
            row.tracks.addAll(fresh)
            row.index = if (row === rec) 0 else PAGE
            row.failures = 0
            row.done = false
            row.queue = scratch.queue
            row.primed = true
            register(fresh)
        }
        scheduleSave()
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

    /** Топ известного исполнителя Казахстана: Deezer, только точное совпадение имени. */
    private fun kzArtistTop(name: String): List<Track> {
        val ref = OnlineApi.deezerArtistExact(name) ?: return emptyList()
        return OnlineApi.deezerArtistTop(ref.id, 8).filter { OnlineApi.artistMatches(it.artist, name) }.take(4)
    }

    /** Два ключевых жанра главной: Поп и Рэп/Хип-хоп (если их нет в Deezer, первые доступные). */
    private fun keyGenres(all: List<OnlineApi.Genre>): List<OnlineApi.Genre> {
        val want = listOf("pop", "rap/hip hop")
        val picked = want.mapNotNull { w -> all.firstOrNull { it.name.equals(w, true) } }
        return (picked + all).distinctBy { it.id }.take(KEY_GENRES)
    }

    /**
     * Хиты Казахстана: чарт Apple Music (kz) и топы известных исполнителей Казахстана на первом месте,
     * затем остальные песни чарта. Мировые хиты (США) и Россия идут отдельно, без латиноамериканской музыки.
     */
    private fun loadHome(): Home? {
        val h = kotlinx.coroutines.runBlocking {
            val kzA = async(Dispatchers.IO) { safe { OnlineApi.appleSongs(50, "kz") } }
            val kzArtistsA = OnlineApi.KZ_ARTISTS.map { n -> async(Dispatchers.IO) { safe { kzArtistTop(n) } } }
            val ruA = async(Dispatchers.IO) { safe { OnlineApi.appleSongs(25, "ru") } }
            val usA = async(Dispatchers.IO) { safe { OnlineApi.appleSongs(25, "us") } }
            val gl = async(Dispatchers.IO) { safe { OnlineApi.deezerGenres() } }
            var chart = kzA.await()
            // пустой чарт Казахстана не принимаем: пробуем ещё раз
            if (chart.isEmpty()) chart = safe { OnlineApi.appleSongs(50, "kz") }
            val perArtist = kzArtistsA.map { it.await() }
            val nativeChart = chart.filter { OnlineApi.isKazakh(it) }
            val kzMix = mixAll(listOf(nativeChart) + perArtist, KZ_LIMIT)
            val kzL = (kzMix + chart).distinctBy { OnlineApi.key(it) }.take(KZ_LIMIT)
            val ruL = ruA.await()
            var usL = usA.await()
            if (kzL.isEmpty() && ruL.isEmpty() && usL.isEmpty()) {
                usL = safe { OnlineApi.deezerChart(50).tracks }
            }
            // наверху хиты Казахстана, затем самые популярные треки мира и России
            val popular = mixAll(listOf(usL, ruL), 40)
            val hero = (kzL.take(6) + popular).distinctBy { OnlineApi.key(it) }.take(10)
            Home(hero, mixAll(listOf(kzL, usL, ruL), 50), kzL, ruL, usL, keyGenres(gl.await()))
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
            if (fresh.isNotEmpty()) scheduleSave()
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
        return fixCovers(mix(p.tracks, yt, PAGE + 8))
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
            for (n in tasteNames().take(2)) yt.addAll(safe { OnlineApi.youtubeSearch(n, 5) })
        }
        return fixCovers(mix(yt, deezer, 40))
    }

    /** Вкус пользователя: недавние исполнители из истории (свежие первыми), затем любимые из медиатеки. */
    private fun tasteNames(): List<String> =
        (loadHistory().take(3).map { it.name } + seedNames() + loadHistory().drop(3).map { it.name })
            .distinctBy { it.lowercase() }

    /** Подборка: треки исполнителей из вкуса пользователя поднимаются наверх, порядок внутри групп сохраняется. */
    fun boost(list: List<Track>): List<Track> {
        @Suppress("UNUSED_VARIABLE")
        val rev = tasteRev
        val names = tasteNames().map { it.lowercase() }.filter { it.length > 1 }
        if (names.isEmpty() || list.isEmpty()) return list
        val (like, rest) = list.partition { t ->
            val a = t.artist.lowercase()
            names.any { a == it || a.contains(it) }
        }
        return like + rest
    }

    /** Верхний баннер: хиты Казахстана, затем похожие на вкус пользователя, затем самые популярные. */
    fun heroMix(): List<Track> {
        val base = boost(heroes.toList())
        val kzTop = kz.toList().take(5)
        val recTop = rec.tracks.toList().take(2)
        return (kzTop.take(3) + recTop + kzTop.drop(3) + base).distinctBy { OnlineApi.key(it) }.take(10)
    }

    /** Любимые артисты: сначала по лайкам и прослушиваниям (seedNames), затем по недавней истории. */
    private fun relatedArtists(): List<Long> {
        val hist = loadHistory()
        val names = tasteNames().take(6)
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
    fun noteListened(t: Track, artistId: Long = 0L) {
        val name = t.artist.trim()
        if (name.isEmpty() || name.equals("Неизвестный", true) || name.equals("Unknown", true)) return
        val hist = loadHistory()
        val prev = hist.firstOrNull { it.name.equals(name, true) }
        val id = if (artistId != 0L) artistId else if (t.artistId != 0L) t.artistId else prev?.id ?: 0L
        val old = hist.filter { !it.name.equals(name, true) }
        val list = listOf(Seen(id, name)) + old
        val a = JSONArray()
        list.take(8).forEach { a.put(JSONObject().put("id", it.id).put("n", it.name)) }
        prefs.edit().putString("hist", a.toString()).apply()
        // новый исполнитель на первом месте: рекомендации и подборки обновляются сразу
        if (hist.firstOrNull()?.name?.equals(name, true) != true) {
            tasteRev++
            refreshRecSoon()
        }
    }

    /** Тихо пересобирает «Рекомендации для вас» под свежую историю, не показывая «Загрузка…». */
    private fun refreshRecSoon() {
        recJob?.cancel()
        recJob = scope.launch {
            delay(800)
            if (rec.loading) return@launch
            val scratch = OnlineRow(rec.id, rec.name)
            val page: List<Track> = withContext(Dispatchers.IO) {
                try {
                    recPage(scratch)
                } catch (e: Exception) {
                    emptyList()
                }
            }
            if (page.isEmpty() || rec.loading) return@launch
            val fresh = page.filter { scratch.seen.add(it.id) }
            rec.tracks.clear()
            rec.seen.clear()
            rec.seen.addAll(scratch.seen)
            rec.tracks.addAll(fresh)
            rec.index = 0
            rec.failures = 0
            rec.done = false
            rec.queue = scratch.queue
            rec.primed = true
            register(fresh)
            scheduleSave()
        }
    }

    // ---------- кэш каталога на диске ----------

    private fun trackJson(t: Track): JSONObject = JSONObject()
        .put("id", t.id)
        .put("t", t.title)
        .put("a", t.artist)
        .put("g", t.genre)
        .put("c", t.cover)
        .put("d", t.dur)
        .put("p", t.preview)
        .put("ai", t.artistId)
        .put("x", t.exp)

    private fun tracksJson(l: List<Track>): JSONArray {
        val a = JSONArray()
        l.take(CACHE_ROW_LIMIT).forEach { a.put(trackJson(it)) }
        return a
    }

    private fun rowJson(row: OnlineRow): JSONObject = JSONObject()
        .put("tracks", tracksJson(row.tracks.toList()))
        .put("index", row.index)
        .put("done", row.done)

    private fun buildCache(): String? {
        if (heroes.isEmpty() && top.isEmpty()) return null
        val o = JSONObject()
        o.put("v", CACHE_VERSION)
        o.put("cachedAt", cachedAt)
        o.put("hero", tracksJson(heroes.toList()))
        o.put("top", tracksJson(top.toList()))
        if (kz.isNotEmpty()) o.put("kz", tracksJson(kz.toList()))
        o.put("ru", tracksJson(ru.toList()))
        o.put("world", tracksJson(world.toList()))
        val fb = JSONArray()
        recFallback.forEach { fb.put(it) }
        o.put("fallback", fb)
        o.put("rec", rowJson(rec))
        o.put("phonk", rowJson(phonk))
        val g = JSONArray()
        genres.forEach { row ->
            g.put(rowJson(row).put("gid", row.genre?.id ?: 0L).put("name", row.name))
        }
        o.put("genres", g)
        return o.toString()
    }

    /** Запись с задержкой: за один раз уходят все изменения, файл заменяется целиком. */
    private fun scheduleSave() {
        saveJob?.cancel()
        saveJob = scope.launch {
            delay(1500)
            val json = try {
                buildCache()
            } catch (e: Exception) {
                null
            } ?: return@launch
            withContext(Dispatchers.IO) {
                try {
                    val tmp = File(cacheFile.path + ".tmp")
                    tmp.writeText(json)
                    if (!tmp.renameTo(cacheFile)) {
                        cacheFile.writeText(json)
                        tmp.delete()
                    }
                } catch (e: Exception) {
                }
            }
        }
    }

    private fun parseTrack(o: JSONObject): Track? {
        val id = o.optString("id")
        val title = o.optString("t")
        if (id.isEmpty() || title.isEmpty()) return null
        val artist = o.optString("a")
        val dur = o.optLong("d")
        val pv = o.optString("p")
        return Track(
            id = id,
            uri = OnlineApi.streamUri(id, artist, title, (dur / 1000L).toInt(), pv),
            fname = "",
            title = title,
            artist = artist,
            genre = o.optString("g"),
            lib = false,
            exp = o.optBoolean("x"),
            online = true,
            cover = o.optString("c"),
            dur = dur,
            preview = pv,
            artistId = o.optLong("ai")
        )
    }

    private fun parseTracks(a: JSONArray?): List<Track> {
        if (a == null) return emptyList()
        return (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { parseTrack(it) } }
    }

    private fun restoreRow(row: OnlineRow, o: JSONObject?) {
        if (o == null) return
        val list = parseTracks(o.optJSONArray("tracks"))
        if (list.isEmpty()) return
        row.tracks.addAll(list)
        list.forEach { row.seen.add(it.id) }
        row.index = o.optInt("index")
        row.done = o.optBoolean("done")
        row.primed = true
        register(list)
    }

    private fun wipe() {
        heroes.clear()
        top.clear()
        kz.clear()
        ru.clear()
        world.clear()
        genres.clear()
        resetRow(rec)
        extraRows.forEach { resetRow(it) }
    }

    /** Мгновенно поднимает каталог с диска, чтобы главная не показывала «Загрузка…». */
    private fun restoreCache() {
        try {
            if (!cacheFile.exists()) return
            val o = JSONObject(cacheFile.readText())
            if (o.optInt("v") != CACHE_VERSION) return
            val hero = parseTracks(o.optJSONArray("hero"))
            val topList = parseTracks(o.optJSONArray("top"))
            if (hero.isEmpty() && topList.isEmpty()) return
            heroes.addAll(hero)
            top.addAll(topList)
            kz.addAll(parseTracks(o.optJSONArray("kz")))
            ru.addAll(parseTracks(o.optJSONArray("ru")))
            world.addAll(parseTracks(o.optJSONArray("world")))
            register(hero)
            register(topList)
            register(kz.toList())
            register(ru.toList())
            register(world.toList())
            val fb = o.optJSONArray("fallback")
            recFallback = (0 until (fb?.length() ?: 0)).map { fb?.optString(it).orEmpty() }.filter { it.isNotEmpty() }
            restoreRow(rec, o.optJSONObject("rec"))
            restoreRow(phonk, o.optJSONObject("phonk"))
            val ga = o.optJSONArray("genres")
            for (i in 0 until (ga?.length() ?: 0)) {
                val go = ga?.optJSONObject(i) ?: continue
                if (!go.has("gid")) continue
                val gid = go.optLong("gid")
                val name = go.optString("name")
                val row = OnlineRow("g$gid", name, OnlineApi.Genre(gid, name))
                restoreRow(row, go)
                genres.add(row)
            }
            // кэш без Хитов Казахстана считается устаревшим: список загрузится заново
            cachedAt = if (kz.isEmpty()) 0L else o.optLong("cachedAt")
            status = Status.OK
            rev++
        } catch (e: Exception) {
            wipe()
        }
    }

    init {
        restoreCache()
    }

    companion object {
        const val PAGE = 20
        private const val CACHE_VERSION = 2
        private const val ARTIST_LIMIT = 50
        private const val ARTIST_WEAK = 10
        private const val KZ_LIMIT = 30
        private const val KEY_GENRES = 2
        const val CACHE_TTL = 3_600_000L
        private const val RETRY_GAP = 60_000L
        private const val CACHE_ROW_LIMIT = 60
    }
}
