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
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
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
 * Готовая подборка-плейлист для Главной: своё название, своя квадратная обложка и свой набор треков.
 * kind: "chart" (Топ-100, Viral Hits), "rec" (рекомендации), "kz" (Казахстан), "pick" (Чилл, Тренировка),
 * "new" (Новинки недели, New Music Daily), "mood" (Фонк-микс), "genre" (жанры).
 * Редакционные подборки Apple Music имеют id вида «am:...» и videoUrl.
 */
class OnlineMix(
    val id: String,
    val title: String,
    val subtitle: String,
    val cover: String,
    val tracks: List<Track>,
    val kind: String,
    /** HLS (.m3u8) анимированной обложки Apple Music (editorialVideo); пусто, если анимации нет. */
    val videoUrl: String = "",
    /** Редакционная карточка Apple Music: красная метка над названием («ОБНОВЛЁННЫЙ ПЛЕЙЛИСТ»), куратор и подпись под обложкой. */
    val label: String = "",
    val curator: String = "",
    val caption: String = "",
    /** Название раздела витрины music.apple.com/kz/new, из которого взята подборка (по-русски); пусто у остальных. */
    val section: String = ""
)

/** Карточка полки витрины Apple Music: плейлист или альбом. type: playlists | albums; id: id в каталоге Apple Music. videoUrl: HLS editorialVideo, пусто если нет. */
class AppleCard(
    val type: String,
    val id: String,
    val title: String,
    val subtitle: String,
    val cover: String,
    val videoUrl: String,
    val label: String,
    val caption: String
) {
    val key: String get() = (if (type == "albums") "a:" else "p:") + id
}

/** Полка витрины. kind: hero (большие баннеры), cards (ряд квадратных карточек), songs (список песен). */
class AppleShelf(val title: String, val kind: String, val cards: List<AppleCard>, val tracks: List<Track>)

/** Плитка категории со страницы music.apple.com/kz/search. url пустой у запасных категорий из Deezer. */
class SearchCategory(val id: String, val title: String, val cover: String, val url: String)

/**
 * Страница артиста, загруженная строго по id (Deezer id и/или iTunes artistId):
 * топ-треки, альбомы, синглы и EP по годам, похожие исполнители.
 */
class ArtistPage(val key: String) {
    var artist by mutableStateOf<OnlineApi.Artist?>(null)
        internal set
    val tracks = mutableStateListOf<Track>()
    val albums = mutableStateListOf<OnlineApi.Album>()
    val singles = mutableStateListOf<OnlineApi.Album>()
    val related = mutableStateListOf<OnlineApi.Artist>()
    var loading by mutableStateOf(false)
        internal set
    var loaded by mutableStateOf(false)
        internal set

    fun albumsByYear(): List<Pair<Int, List<OnlineApi.Album>>> = OnlineApi.groupByYear(albums.toList())

    fun singlesByYear(): List<Pair<Int, List<OnlineApi.Album>>> = OnlineApi.groupByYear(singles.toList())
}

/**
 * Состояние «Онлайн сервиса»: хиты Казахстана и мира, «Лучшие новые треки», рекомендации, подборки и жанры.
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

    /** «Лучшие новые треки»: свежие релизы текущего года (по releaseDate) наверху, затем остальные хиты. */
    val top = mutableStateListOf<Track>()
    val kz = mutableStateListOf<Track>()
    val ru = mutableStateListOf<Track>()
    val world = mutableStateListOf<Track>()
    val genres = mutableStateListOf<OnlineRow>()
    val rec = OnlineRow("rec", "Похоже на ваши треки")

    /** Подборки по поисковому запросу: Deezer search + iTunes. */
    val phonk = OnlineRow("x_phonk", "Фонк и энергия", query = "phonk")
    private val extraRows = listOf(phonk)

    /** Подборки-плейлисты: Топ-100 (Казахстан, Россия, Мир) и «сырые» подборки (Фонк-микс, жанры). */
    private val chartMixes = mutableStateListOf<OnlineMix>()
    private val extraMixes = mutableStateListOf<OnlineMix>()

    private val appCtx: Context = app.applicationContext

    /** Редакционные подборки и чарты Apple Music (web API): Топ-100 стран, Viral Hits, New Music Daily. Если API молчит, список пуст. */
    private val appleMixes = mutableStateListOf<OnlineMix>()

    /** Попытка загрузить витрину Apple Music завершена (успешно или нет). Пока она идёт и кэша нет, старые RSS-чарты не показываются. */
    var appleDone by mutableStateOf(false)
        private set

    /** Витрина Apple Music kz по полкам в порядке страницы (см. loadShelves). Пока пуста и попытка не завершилась, Главная показывает скелетон. */
    val shelves = mutableStateListOf<AppleShelf>()
    private val openedCards = ConcurrentHashMap<String, OnlineMix>()

    /** Категории страницы поиска Apple Music kz (46 плиток); при сбое Apple заполняются из genres. */
    val searchCategories = mutableStateListOf<SearchCategory>()
    private var searchHtmlCache: String? = null
    private var searchCatsBusy = false
    private var searchCatsFromApple = false
    private val categoryShelvesCache = ConcurrentHashMap<String, List<AppleShelf>>()

    private var appleFresh: List<Track> = emptyList()
    private var freshRel: List<Track> = emptyList()

    /** Анимированные обложки альбомов (id альбома -> HLS-ссылка), подтягиваются в фоне. Пусто: анимации нет или ещё не искали. */
    private val albumVideos = mutableStateMapOf<String, String>()

    /** Ссылка на анимированную обложку альбома из блока новых альбомов или пустая строка. */
    fun albumVideoUrl(albumId: String): String = albumVideos[albumId].orEmpty()

    /** Свежие альбомы, синглы и EP (редакция Deezer): карточки блока «Популярные альбомы и миксы». */
    val newAlbums = mutableStateListOf<OnlineApi.Album>()

    /** Этап 2 (подборки и альбомы) ещё грузится: Главная показывает скелетон на месте карточек. */
    var extrasLoading by mutableStateOf(false)
        private set
    private var mixRev by mutableIntStateOf(0)
    private var chartPool: List<Track> = emptyList()
    private var memoSig: List<Int> = emptyList()
    private var memoMixes: List<OnlineMix> = emptyList()

    private val cache = mutableStateMapOf<String, Track>()
    private var seedNames: () -> List<String> = { emptyList() }

    /** Старые страницы артистов (по имени): зеркало новых страниц по id, чтобы прежний интерфейс продолжал работать. */
    private val artistLists = mutableStateMapOf<String, List<Track>>()
    private val artistBusy = mutableStateListOf<String>()
    private val artistIds = ConcurrentHashMap<String, Long>()

    /** Страницы артистов по id и страницы альбомов. */
    private val pages = mutableStateMapOf<String, ArtistPage>()
    private val albumTrackMap = mutableStateMapOf<String, List<Track>>()
    private val albumBusy = mutableStateListOf<String>()

    /** Растёт при каждом новом исполнителе в истории: подборки пересортировываются под вкус. */
    var tasteRev by mutableIntStateOf(0)
        private set
    private var recJob: Job? = null

    fun find(id: String): Track? = cache[id]

    fun register(list: List<Track>) {
        for (t in list) if (t.online) cache[t.id] = t
    }

    fun genreRow(id: String): OnlineRow? = genres.firstOrNull { it.id == id }

    // ---------- подборки Главной ----------

    /**
     * Крупные баннеры (HeroRow): все доступные Топ-100 (Казахстан / Россия / Мир) и «Рекомендации для вас»,
     * а если их меньше HERO_MAX, ряд добирается из остальных загруженных подборок:
     * «Новинки недели», «Казахстанская волна», «Фонк-микс», «Чилл», «Тренировка», жанровые миксы.
     */
    fun heroMixes(): List<OnlineMix> {
        val all = homeMixes()
        val base = all.filter { it.kind == "chart" || it.kind == "rec" }.take(HERO_MAX + 1)
        val need = HERO_MAX - base.size
        if (need <= 0) return base
        val order = listOf("new", "kz", "mood", "pick", "genre")
        val filler = all
            .filter { it.kind != "chart" && it.kind != "rec" }
            .sortedBy { m -> order.indexOf(m.kind).let { if (it < 0) order.size else it } }
            .take(need)
        return base + filler
    }

    /** Блок «Подборки для вас»: «Казахстанская волна», «Чилл», «Тренировка». */
    fun forYouMixes(): List<OnlineMix> = homeMixes().filter { it.kind == "kz" || it.kind == "pick" }

    /** Миксы блока «Популярные альбомы и миксы»: «Новинки недели» (к ним добавляются альбомы newAlbums). */
    fun popularMixes(): List<OnlineMix> = homeMixes().filter { it.kind == "new" }

    /** Блок «По настроению и жанрам»: «Фонк-микс» и жанровые подборки. */
    fun moodMixes(): List<OnlineMix> = homeMixes().filter { it.kind == "mood" || it.kind == "genre" }

    /** Все средние карточки-подборки (три блока вместе). */
    fun cardMixes(): List<OnlineMix> = forYouMixes() + popularMixes() + moodMixes()

    /**
     * Все подборки Главной. Каждый трек входит только в одну подборку, у каждой своя обложка.
     * Порядок приоритета: Казахстан, Россия, Мир, рекомендации, фонк, жанры.
     */
    fun homeMixes(): List<OnlineMix> {
        val sig = listOf(mixRev, tasteRev, rec.tracks.size, rec.tracks.firstOrNull()?.id.hashCode(), chartMixes.size, extraMixes.size, appleMixes.size, if (appleDone) 1 else 0)
        if (sig == memoSig) return memoMixes
        val src = ArrayList<OnlineMix>()
        // Apple Music: витрина kz (из кэша или свежая) первой. Старые RSS-чарты («Топ-100: Мир» и др.) показываются
        // только если Apple Music не ответил совсем: иначе они мигали бы на экране перед свежими карточками
        val apple = appleMixes.toList()
        src.addAll(apple.filter { it.kind == "chart" })
        if (apple.isEmpty() && appleDone) src.addAll(chartMixes)
        if (rec.tracks.isNotEmpty()) {
            src.add(OnlineMix("rec", "Рекомендации для вас", "Под ваши прослушивания и лайки", "", boost(rec.tracks.toList()), "rec"))
        }
        src.addAll(apple.filter { it.kind != "chart" })
        src.addAll(extraMixes)
        val usedTracks = HashSet<String>()
        val usedCovers = HashSet<String>()
        val out = ArrayList<OnlineMix>()
        for (m in src) {
            val cap = if (m.kind == "chart") MIX_TOP else MIX_CARD
            val own = m.tracks.distinctBy { OnlineApi.key(it) }
            val tr: List<Track>
            val isApple = m.id.startsWith("am:")
            if (m.kind == "chart" || isApple) {
                // Чарты (Казахстан, Россия, Мир) не режутся друг о друга: у них часть песен общая, и чарт не должен
                // пропадать целиком. Их треки по-прежнему занимаются, поэтому остальные подборки не повторяют чарты.
                own.forEach { usedTracks.add(OnlineApi.key(it)) }
                tr = own.take(cap)
            } else {
                val fresh = m.tracks.filter { usedTracks.add(OnlineApi.key(it)) }.take(cap)
                // «Рекомендации» часто почти целиком совпадают с чартами: тогда показываем их полный список
                tr = if ((m.kind == "rec" || m.kind == "new") && fresh.size < MIX_MIN) own.take(cap) else fresh
            }
            // у подборок Apple Music альбомы и синглы могут быть короткими: их не отбрасываем
            if (tr.size < (if (isApple) 1 else MIX_MIN)) continue
            // у подборок Apple Music есть своя редакционная обложка, у остальных берётся обложка трека
            val cover = if (m.cover.isNotEmpty() && usedCovers.add(m.cover)) m.cover else pickCover(tr, usedCovers)
            out.add(OnlineMix(m.id, m.title, m.subtitle, cover, tr, m.kind, m.videoUrl, m.label, m.curator, m.caption, m.section))
        }
        memoSig = sig
        memoMixes = out
        return out
    }

    /** Обложка подборки: первая квадратная обложка трека, которой ещё нет у других подборок. */
    private fun pickCover(tracks: List<Track>, used: HashSet<String>): String {
        val c = tracks.firstOrNull { it.cover.isNotEmpty() && !it.cover.contains("ytimg.com") && it.cover !in used }?.cover
            ?: tracks.firstOrNull { it.cover.isNotEmpty() && !it.cover.contains("ytimg.com") }?.cover
            ?: ""
        if (c.isNotEmpty()) used.add(c)
        return c
    }

    private fun genreTitle(n: String): String = when (n.lowercase()) {
        "pop" -> "Поп-хиты"
        "rap/hip hop" -> "Рэп и хип-хоп"
        "rock" -> "Рок-микс"
        "dance" -> "Танцевальный микс"
        "electro" -> "Электроника"
        "r&b" -> "R&B-микс"
        "alternative" -> "Альтернатива"
        "metal" -> "Метал"
        "reggae" -> "Регги"
        "jazz" -> "Джаз"
        "classical" -> "Классика"
        "soul & funk" -> "Соул и фанк"
        "country" -> "Кантри"
        "blues" -> "Блюз"
        "folk" -> "Фолк"
        "films/games" -> "Саундтреки"
        else -> n
    }

    // ---------- страница артиста по id ----------

    /**
     * Открывает страницу артиста строго по id: dzId (Deezer) и/или itId (iTunes). Недостающий id ищется
     * по дословному совпадению имени, поэтому «Tenka» и «Tenka.» остаются разными артистами.
     * Возвращает ключ страницы для artistPageOf. Вызывать из обработчика нажатия, не из композиции.
     */
    fun openArtistPage(dzId: Long, itId: Long, name: String): String = startPage(dzId, itId, name, null)

    /** Открыть страницу из результата поиска или блока «Похожие исполнители». */
    fun openArtistPage(a: OnlineApi.Artist): String = startPage(a.dzId, a.itId, a.name, null)

    fun artistPageOf(key: String): ArtistPage? = pages[key]

    private class PageData(
        val artist: OnlineApi.Artist,
        val tracks: List<Track>,
        val albums: List<OnlineApi.Album>,
        val related: List<OnlineApi.Artist>
    )

    private fun startPage(dzId: Long, itId: Long, name: String, nameKey: String?): String {
        val key = if (dzId != 0L || itId != 0L) OnlineApi.artistKey(dzId, itId) else "nm:" + OnlineApi.rawName(name)
        var p = pages[key]
        if (p == null) {
            p = ArtistPage(key)
            pages[key] = p
        }
        val page: ArtistPage = p
        if (page.loading) {
            nameKey?.let { artistBusy.remove(it) }
            return key
        }
        if (page.loaded && page.tracks.size >= ARTIST_WEAK) {
            mirrorPage(nameKey, page)
            return key
        }
        page.loading = true
        scope.launch {
            val d = withContext(Dispatchers.IO) {
                try {
                    fetchPage(dzId, itId, name)
                } catch (e: Exception) {
                    null
                }
            }
            if (d != null) {
                page.artist = d.artist
                page.tracks.clear()
                page.tracks.addAll(d.tracks)
                page.albums.clear()
                page.albums.addAll(d.albums.filter { it.kind == "album" })
                page.singles.clear()
                page.singles.addAll(d.albums.filter { it.kind != "album" })
                page.related.clear()
                page.related.addAll(d.related)
                register(d.tracks)
            }
            page.loading = false
            page.loaded = true
            mirrorPage(nameKey, page)
        }
        return key
    }

    /** Переносит результат страницы в старые списки по имени (artistTracks, artistIdOf, artistLoading). */
    private fun mirrorPage(nameKey: String?, page: ArtistPage) {
        if (nameKey == null) return
        val id = page.artist?.dzId ?: 0L
        if (id != 0L) artistIds[nameKey] = id
        if (page.tracks.isNotEmpty()) artistLists[nameKey] = page.tracks.toList()
        if (page.tracks.size < ARTIST_WEAK) artistWeak.add(nameKey) else artistWeak.remove(nameKey)
        artistBusy.remove(nameKey)
    }

    /**
     * Загрузка по id: топ Deezer + песни iTunes (оба строго по id артиста), релизы обоих каталогов,
     * похожие исполнители Deezer. Если артиста нет ни в одном каталоге, запасной поиск по имени (с YouTube Music).
     */
    private fun fetchPage(dzId: Long, itId: Long, name: String): PageData {
        val ar = OnlineApi.resolveArtist(dzId, itId, name)
        if (ar.dzId == 0L && ar.itId == 0L) {
            return PageData(ar, legacyArtistTracks(name.trim()), emptyList(), emptyList())
        }
        val h = kotlinx.coroutines.runBlocking {
            val topA = async(Dispatchers.IO) { if (ar.dzId != 0L) safe { OnlineApi.deezerArtistTop(ar.dzId, ARTIST_LIMIT) } else emptyList() }
            val itA = async(Dispatchers.IO) { if (ar.itId != 0L) safe { OnlineApi.itunesArtistSongsById(ar.itId, ARTIST_LIMIT) } else emptyList() }
            val dzAlb = async(Dispatchers.IO) { if (ar.dzId != 0L) safe { OnlineApi.deezerArtistAlbums(ar.dzId, ar.name) } else emptyList() }
            val itAlb = async(Dispatchers.IO) { if (ar.itId != 0L) safe { OnlineApi.itunesArtistAlbums(ar.itId) } else emptyList() }
            val relA = async(Dispatchers.IO) { if (ar.dzId != 0L) safe { OnlineApi.deezerRelatedArtists(ar.dzId, RELATED_LIMIT) } else emptyList() }
            Triple(topA.await() + itA.await(), OnlineApi.mergeAlbumLists(dzAlb.await(), itAlb.await()), relA.await())
        }
        val tracks = h.first.distinctBy { OnlineApi.key(it) }.take(ARTIST_LIMIT)
        val cover = ar.cover.ifEmpty { h.second.firstOrNull { it.cover.isNotEmpty() }?.cover.orEmpty() }
        val related = h.third.filter { it.dzId != ar.dzId }.distinctBy { it.key }
        return PageData(ar.withCover(cover), tracks, h.second, related)
    }

    /** Запасной путь для артиста, которого нет в Deezer и iTunes: имя сверяется строго, источник YouTube Music. */
    private fun legacyArtistTracks(name: String): List<Track> {
        if (name.isEmpty()) return emptyList()
        val all = kotlinx.coroutines.runBlocking {
            val yt1 = async(Dispatchers.IO) { safe { OnlineApi.youtubeSearch(name, 30) } }
            val yt2 = async(Dispatchers.IO) { safe { OnlineApi.youtubeSearch("${OnlineApi.primaryArtist(name)} songs", 25) } }
            (yt1.await() + yt2.await()).filter { OnlineApi.artistMatches(it.artist, name) }
        }
        return fixCovers(all.distinctBy { OnlineApi.key(it) }.take(ARTIST_LIMIT))
    }

    // ---------- старые страницы артиста по имени (совместимость) ----------

    fun artistKey(name: String): String = name.trim().lowercase()

    fun artistTracks(name: String): List<Track> = artistLists[artistKey(name)] ?: emptyList()

    fun artistLoading(name: String): Boolean = artistKey(name) in artistBusy

    fun artistIdOf(name: String): Long = artistIds[artistKey(name)] ?: 0L

    /** Страницы, где нашлось слишком мало треков: при следующем открытии их пробуем загрузить заново. */
    private val artistWeak = HashSet<String>()

    /** Грузит до 50 треков именно этого исполнителя (knownId: id Deezer, если он известен). Один раз на имя. */
    fun loadArtist(name: String, knownId: Long = 0L) {
        val key = artistKey(name)
        if (key.isEmpty() || key in artistBusy) return
        if (artistLists.containsKey(key) && key !in artistWeak) return
        artistBusy.add(key)
        startPage(knownId, 0L, name.trim(), key)
    }

    // ---------- альбомы ----------

    fun albumTracks(id: String): List<Track> = albumTrackMap[id] ?: emptyList()

    fun albumLoading(id: String): Boolean = id in albumBusy

    /** Загружает треки альбома (Deezer /album/{id}/tracks или iTunes lookup). Один раз на альбом. */
    fun loadAlbum(a: OnlineApi.Album) {
        if (a.id in albumBusy || albumTrackMap.containsKey(a.id)) return
        albumBusy.add(a.id)
        scope.launch {
            val list = withContext(Dispatchers.IO) {
                try {
                    if (a.dz) OnlineApi.deezerAlbumTracks(a.rawId, a.cover, a.releaseDate) else OnlineApi.itunesAlbumTracks(a.rawId)
                } catch (e: Exception) {
                    emptyList()
                }
            }
            if (list.isNotEmpty()) {
                albumTrackMap[a.id] = list
                register(list)
            }
            albumBusy.remove(a.id)
        }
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

    // ---------- поиск: Исполнители, Альбомы, Треки ----------

    /** Прежняя сигнатура: обычный поиск без персонального ранжирования. */
    suspend fun searchAll(q: String): OnlineApi.SearchResult = searchAll(q, emptySet(), emptySet())

    /**
     * Онлайн-поиск (iTunes + Deezer): три раздельных списка. Вызывать из корутины.
     * boostArtists и boostTrackIds поднимают вверх знакомых исполнителей и частые треки,
     * но только если они подходят под запрос (relevance >= 0.5).
     * Если Deezer + iTunes дали меньше 3 подходящих треков, добавляется YouTube.
     */
    suspend fun searchAll(
        q: String,
        boostArtists: Set<String> = emptySet(),
        boostTrackIds: Set<String> = emptySet()
    ): OnlineApi.SearchResult {
        val query = q.trim()
        if (query.isEmpty()) return OnlineApi.SearchResult(emptyList(), emptyList(), emptyList())
        val bArt = boostArtists.map { OnlineApi.normName(it) }.filter { it.length >= 2 }.toSet()
        val res = withContext(Dispatchers.IO) {
            fun hit(artist: String): Boolean {
                if (bArt.isEmpty()) return false
                val n = OnlineApi.normName(artist)
                val p = OnlineApi.normName(OnlineApi.primaryArtist(artist))
                return bArt.any { b -> n == b || p == b || (b.length >= 4 && n.contains(b)) }
            }
            fun trackScore(t: Track): Int {
                if (OnlineApi.relevance(query, t.title, t.artist) < 0.5) return 0
                return (if (t.id in boostTrackIds) 2 else 0) + (if (hit(t.artist)) 1 else 0)
            }

            val dzA = async { safe { OnlineApi.deezerSearchArtists(query, 10) } }
            val itA = async { safe { OnlineApi.itunesSearchArtists(query, 10) } }
            val dzAl = async { safe { OnlineApi.deezerSearchAlbums(query, 15) } }
            val itAl = async { safe { OnlineApi.itunesSearchAlbums(query, 15) } }
            val dzT = async { safe { OnlineApi.deezerSearch(query, 25).tracks } }
            val itT = async { safe { OnlineApi.itunesSearchSongs(query, 25) } }
            val artists0 = OnlineApi.mergeArtists(dzA.await(), itA.await(), query, ARTIST_RESULTS)
            val albums0 = OnlineApi.mergeAlbums(dzAl.await(), itAl.await(), query, ALBUM_RESULTS)
            val mixed = mixAll(listOf(dzT.await(), itT.await()), TRACK_RESULTS)
            val good = mixed.filter { OnlineApi.relevance(query, it.title, it.artist) >= 0.5 }
            var tracks = if (good.size >= 3) good else mixed
            if (good.size < 3) {
                // Deezer и iTunes почти ничего не нашли: добираем из YouTube Music
                val yt = safe { OnlineApi.youtubeSearch(query, 10) }
                val ytGood = yt.filter { OnlineApi.relevance(query, it.title, it.artist) >= 0.5 }
                val extra = fixCovers(ytGood.ifEmpty { if (mixed.isEmpty()) yt.take(5) else emptyList() })
                val rest = mixed.filter { m -> good.none { it.id == m.id } }
                tracks = (good + extra + rest).distinctBy { OnlineApi.key(it) }.take(TRACK_RESULTS)
            }
            // знакомое наверх, порядок внутри групп сохраняется
            tracks = tracks.sortedByDescending { trackScore(it) }

            // у артистов iTunes нет фото: берётся обложка первого релиза; у альбомов Deezer в поиске нет даты: дозапрашивается
            val artistJobs = artists0.mapIndexed { i, a ->
                async {
                    if (a.cover.isEmpty() && a.itId != 0L && i < 6) {
                        val c = safeOne { OnlineApi.itunesArtistCover(a.itId) }.orEmpty()
                        if (c.isNotEmpty()) a.withCover(c) else a
                    } else a
                }
            }
            var dated = 0
            val albumJobs = albums0.map { al ->
                val fill = al.dz && al.releaseDate.isEmpty() && dated < 8
                if (fill) dated++
                async {
                    if (fill) {
                        val full = safeOne { OnlineApi.deezerAlbumInfo(al.rawId) }
                        if (full != null) al.withInfo(full.releaseDate, full.trackCount) else al
                    } else al
                }
            }
            val albumsDone = albumJobs.awaitAll()
                .sortedByDescending { if (OnlineApi.relevance(query, it.title, it.artist) >= 0.5 && hit(it.artist)) 1 else 0 }
            val artistsDone = cleanSearchArtists(artistJobs.awaitAll(), albumsDone, tracks)
                .sortedByDescending { if (OnlineApi.relevance(query, it.name) >= 0.5 && hit(it.name)) 1 else 0 }
            OnlineApi.SearchResult(artistsDone, albumsDone, tracks)
        }
        register(res.tracks)
        return res
    }

    /**
     * Исполнители для ряда «Исполнители»: без пустых кружков и без повторов.
     * Нет реального фото: берётся обложка его найденных треков или альбомов (сначала по id, затем по имени);
     * нет и её: исполнитель не показывается (буквенная заглушка не рисуется).
     * Одинаковые по нормализованному имени записи склеиваются: остаётся запись с настоящим фото, недостающий id добирается из дубля.
     */
    private fun cleanSearchArtists(
        list: List<OnlineApi.Artist>,
        albums: List<OnlineApi.Album>,
        tracks: List<Track>
    ): List<OnlineApi.Artist> {
        fun fallbackCover(a: OnlineApi.Artist): String {
            val wanted = OnlineApi.normName(a.name)
            tracks.firstOrNull { t ->
                t.cover.isNotEmpty() &&
                    ((a.dzId != 0L && t.artistId == a.dzId) || (a.itId != 0L && OnlineApi.itArtistOf(t.id) == a.itId))
            }?.let { return it.cover }
            albums.firstOrNull { al ->
                al.cover.isNotEmpty() &&
                    ((a.dzId != 0L && al.dzArtistId == a.dzId) || (a.itId != 0L && al.itArtistId == a.itId))
            }?.let { return it.cover }
            tracks.firstOrNull { t ->
                t.cover.isNotEmpty() && OnlineApi.normName(OnlineApi.primaryArtist(t.artist)) == wanted
            }?.let { return it.cover }
            albums.firstOrNull { al ->
                al.cover.isNotEmpty() && OnlineApi.normName(OnlineApi.primaryArtist(al.artist)) == wanted
            }?.let { return it.cover }
            return ""
        }

        val groups = LinkedHashMap<String, MutableList<OnlineApi.Artist>>()
        for (a in list) {
            val k = OnlineApi.normName(a.name)
            if (k.isNotEmpty()) groups.getOrPut(k) { ArrayList() }.add(a)
        }
        val out = ArrayList<OnlineApi.Artist>()
        for (g in groups.values) {
            val real = g.firstOrNull { it.cover.isNotEmpty() }
            val best = real ?: g.firstNotNullOfOrNull { a ->
                val c = fallbackCover(a)
                if (c.isNotEmpty()) a.withCover(c) else null
            } ?: continue
            val dz = if (best.dzId != 0L) best.dzId else g.firstOrNull { it.dzId != 0L }?.dzId ?: 0L
            val itn = if (best.itId != 0L) best.itId else g.firstOrNull { it.itId != 0L }?.itId ?: 0L
            if (dz == best.dzId && itn == best.itId) {
                out.add(best)
            } else {
                val genre = best.genre.ifEmpty { g.firstOrNull { it.genre.isNotEmpty() }?.genre.orEmpty() }
                out.add(OnlineApi.Artist(dz, itn, best.name, best.cover, g.maxOf { it.fans }, genre))
            }
        }
        return out
    }

    /** Только треки (для старого экрана поиска): те же iTunes + Deezer. */
    suspend fun search(q: String): List<Track> = searchAll(q).tracks

    // ---------- история поиска, клики и персональные полки ----------

    private val recentMax = 12
    private val clickTracksMax = 40
    private val clickArtistsMax = 20
    private val personalMax = 30
    private val personalCardsMax = 12

    private fun readList(key: String): List<String> {
        val raw = prefs.getString(key, null) ?: return emptyList()
        return try {
            val a = JSONArray(raw)
            (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Кладёт значение первым, убирает повтор без учёта регистра, обрезает список. */
    private fun pushRecent(key: String, value: String, max: Int) {
        val v = value.trim()
        if (v.isEmpty()) return
        val list = (listOf(v) + readList(key).filter { !it.equals(v, true) }).take(max)
        val a = JSONArray()
        list.forEach { a.put(it) }
        prefs.edit().putString(key, a.toString()).apply()
    }

    /** Недавние поисковые запросы, свежие первыми. */
    fun recentSearches(): List<String> = readList("recent_q")

    /** Запоминает запрос. Вызывать, когда человек отправил поиск или открыл результат, а не на каждую букву. */
    fun recordSearch(q: String) {
        if (q.trim().length < 2) return
        pushRecent("recent_q", q, recentMax)
    }

    fun clearRecentSearches() {
        prefs.edit().remove("recent_q").apply()
    }

    /** Клик по треку в результатах поиска: запоминаются id трека и его главный исполнитель. */
    fun recordSearchClick(t: Track) {
        pushRecent("click_tracks", t.id, clickTracksMax)
        val a = OnlineApi.primaryArtist(t.artist).trim()
        if (a.isNotEmpty()) pushRecent("click_artists", a, clickArtistsMax)
    }

    /** Клик по исполнителю или альбому в результатах поиска. */
    fun recordSearchArtistClick(name: String) {
        val a = OnlineApi.primaryArtist(name).trim()
        if (a.isNotEmpty()) pushRecent("click_artists", a, clickArtistsMax)
    }

    /** Самые часто проигрываемые треки из списка (по числу прослушиваний), только те, что играли хотя бы раз. */
    fun frequentTracks(plays: Map<String, Int>, allTracks: List<Track>, limit: Int = 30): List<Track> =
        allTracks
            .filter { (plays[it.id] ?: 0) > 0 }
            .distinctBy { it.id }
            .sortedByDescending { plays[it.id] ?: 0 }
            .take(limit)

    /** Что поднимать в поиске: (исполнители, id треков) из кликов, запросов и частых прослушиваний. */
    fun searchBoost(plays: Map<String, Int>, allTracks: List<Track>): Pair<Set<String>, Set<String>> {
        val freq = frequentTracks(plays, allTracks, 20)
        val artists = LinkedHashSet<String>()
        artists.addAll(readList("click_artists"))
        freq.take(10).forEach { artists.add(OnlineApi.primaryArtist(it.artist)) }
        recentSearches().filter { it.length >= 3 }.forEach { artists.add(it) }
        val ids = LinkedHashSet<String>()
        ids.addAll(readList("click_tracks"))
        freq.forEach { ids.add(it.id) }
        return Pair(artists, ids)
    }

    /** Поиск с персональным ранжированием: сам собирает boostArtists и boostTrackIds. */
    suspend fun searchSmart(q: String, plays: Map<String, Int>, allTracks: List<Track>): OnlineApi.SearchResult {
        val (artists, ids) = searchBoost(plays, allTracks)
        return searchAll(q, artists, ids)
    }

    /** «Специально для вас»: треки на основе рекомендаций и вкуса. */
    val personalTracks = mutableStateListOf<Track>()

    /** «По вашим прослушиваниям»: альбомы и плейлисты Apple Music по любимым исполнителям. */
    val personalCards = mutableStateListOf<AppleCard>()

    private var personalJob: Job? = null

    /**
     * Пересобирает персональные полки. Треки обновляются сразу, карточки подгружаются в фоне.
     * Вызывать при открытии Главной и когда меняются hub.rev, hub.tasteRev или rec.tracks.size.
     */
    fun refreshPersonal(plays: Map<String, Int>, favTracks: List<Track>) {
        val pl = plays.toMap()
        val pool = (favTracks + cache.values).distinctBy { it.id }
        val freq = frequentTracks(pl, pool, 30)

        // вес исполнителя: прослушивания, затем позиция в tasteNames()
        val weight = HashMap<String, Int>()
        val shown = LinkedHashMap<String, String>()
        for (t in freq) {
            val name = OnlineApi.primaryArtist(t.artist)
            val k = OnlineApi.normName(name)
            if (k.isEmpty()) continue
            weight[k] = (weight[k] ?: 0) + (pl[t.id] ?: 0) * 3
            shown.putIfAbsent(k, name)
        }
        tasteNames().take(8).forEachIndexed { i, n ->
            val name = OnlineApi.primaryArtist(n)
            val k = OnlineApi.normName(name)
            if (k.isNotEmpty()) {
                weight[k] = (weight[k] ?: 0) + (8 - i)
                shown.putIfAbsent(k, name)
            }
        }
        fun w(t: Track): Int = weight[OnlineApi.normName(OnlineApi.primaryArtist(t.artist))] ?: 0

        // треки: рекомендации; пока их нет, подборка из чартов с учётом вкуса
        val base = rec.tracks.toList().ifEmpty {
            boost((kz.toList() + top.toList()).distinctBy { OnlineApi.key(it) })
        }
        val fresh = base.filter { (pl[it.id] ?: 0) < 2 }.ifEmpty { base }
        val perArtist = HashMap<String, Int>()
        val head = ArrayList<Track>()
        val tail = ArrayList<Track>()
        for (t in fresh.sortedByDescending { w(it) }) {
            val k = OnlineApi.normName(OnlineApi.primaryArtist(t.artist))
            val n = perArtist[k] ?: 0
            if (n < 3) {
                perArtist[k] = n + 1
                head.add(t)
            } else tail.add(t)
        }
        val tracks = (head + tail).distinctBy { OnlineApi.key(it) }.take(personalMax)
        if (tracks.map { it.id } != personalTracks.map { it.id }) {
            personalTracks.clear()
            personalTracks.addAll(tracks)
            register(tracks)
        }

        // карточки: альбомы и плейлисты топ-3 исполнителей
        val artists = shown.entries.sortedByDescending { weight[it.key] ?: 0 }.map { it.value }.take(3)
        personalJob?.cancel()
        personalJob = scope.launch {
            val cards = withContext(Dispatchers.IO) {
                try {
                    personalShelf(artists)
                } catch (e: Exception) {
                    emptyList()
                }
            }
            // при сбое сети прежние карточки остаются на экране
            if (cards.isNotEmpty() || artists.isEmpty()) {
                personalCards.clear()
                personalCards.addAll(cards)
            }
        }
    }

    /** Альбомы и плейлисты по именам исполнителей: Apple Music kz, альбомы только этого исполнителя. Блокирующая, вызывать из IO. */
    private fun personalShelf(names: List<String>): List<AppleCard> {
        val groups = ArrayList<List<AppleCard>>()
        for (name in names) {
            val enc = URLEncoder.encode(name, "UTF-8")
            val o = AnimatedArtwork.ampGet(appCtx, "/kz/search?term=$enc&types=albums,playlists&limit=8") ?: continue
            val res = o.optJSONObject("results") ?: continue
            val albums = ArrayList<AppleCard>()
            val lists = ArrayList<AppleCard>()
            val alArr = res.optJSONObject("albums")?.optJSONArray("data")
            if (alArr != null) {
                for (i in 0 until alArr.length()) {
                    val d = alArr.optJSONObject(i) ?: continue
                    val attrs = d.optJSONObject("attributes") ?: continue
                    if (!OnlineApi.artistMatches(attrs.optString("artistName"), name)) continue
                    val c = appleCard(d, OnlineApi.ShowRef("albums", d.optString("id"), null), true) ?: continue
                    albums.add(c)
                }
            }
            val plArr = res.optJSONObject("playlists")?.optJSONArray("data")
            if (plArr != null) {
                for (i in 0 until plArr.length()) {
                    val d = plArr.optJSONObject(i) ?: continue
                    val attrs = d.optJSONObject("attributes") ?: continue
                    if (OnlineApi.relevance(name, attrs.optString("name")) < 1.0) continue
                    val c = appleCard(d, OnlineApi.ShowRef("playlists", d.optString("id"), null), false) ?: continue
                    lists.add(c)
                }
            }
            // чередуем альбом и плейлист
            val mixedCards = ArrayList<AppleCard>()
            var i = 0
            while (i < 2 && (i < albums.size || i < lists.size)) {
                albums.getOrNull(i)?.let { mixedCards.add(it) }
                lists.getOrNull(i)?.let { mixedCards.add(it) }
                i++
            }
            groups.add(mixedCards)
        }
        // по очереди от каждого исполнителя, без повторов
        val out = ArrayList<AppleCard>()
        val seen = HashSet<String>()
        var j = 0
        while (out.size < personalCardsMax && groups.any { j < it.size }) {
            for (g in groups) {
                val c = g.getOrNull(j) ?: continue
                if (out.size < personalCardsMax && seen.add(c.key)) out.add(c)
            }
            j++
        }
        return out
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
                if ((age >= CACHE_TTL || age < 0L || (kz.isEmpty() && shelves.isEmpty())) && now - lastAttempt > RETRY_GAP) refresh(true)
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
        extrasLoading = extraMixes.isEmpty() || newAlbums.isEmpty()
        scope.launch {
            // витрина Apple Music kz: основной источник Главной
            val list = withContext(Dispatchers.IO) {
                try {
                    loadShelves()
                } catch (e: Exception) {
                    android.util.Log.d("ENmusic/AM", "loadShelves: исключение " + e.javaClass.simpleName + ": " + e.message)
                    emptyList()
                }
            }
            applyShelves(list)
            appleDone = true
            if (list.isNotEmpty()) {
                // витрина ответила: старые чарты, 20 жанров Deezer, Фонк-микс и видео новых альбомов не грузим
                finishWithShelves(silent)
                return@launch
            }
            if (shelves.isNotEmpty()) {
                // сеть не ответила, но на экране кэшированная витрина: оставляем её и не жжём трафик резервом
                refreshing = false
                extrasLoading = false
                status = Status.OK
                rev++
                return@launch
            }
            // резерв: витрины нет, поднимаем чарты и подборки как раньше
            // этап 1: чарты Apple Music: быстрая Главная
            val r = withContext(Dispatchers.IO) { loadHome() }
            if (r == null) {
                // витрины и чартов нет: ошибка (при тихом обновлении старые данные остаются на экране)
                refreshing = false
                extrasLoading = false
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
            chartPool = r.pool
            chartMixes.clear()
            chartMixes.addAll(r.mixes)
            r.mixes.forEach { register(it.tracks) }
            mixRev++
            applyGenres(r.genres, silent)
            if (!silent) {
                resetRow(rec)
                extraRows.forEach { resetRow(it) }
            }
            ensureRow(rec)
            ensureRow(phonk)
            recFallback = r.top.map { it.artist }.distinct().take(5)
            cachedAt = System.currentTimeMillis()
            status = Status.OK
            rev++
            scheduleSave()
            // этап 2: свежие релизы, артисты Казахстана, Фонк-микс и жанры
            val ex = withContext(Dispatchers.IO) {
                try {
                    loadExtras(r)
                } catch (e: Exception) {
                    null
                }
            }
            if (ex != null) applyExtras(ex)
            extrasLoading = false
            refreshing = false
            loadAlbumVideos(newAlbums.toList())
            scheduleSave()
            if (silent) refreshRowsQuietly()
        }
    }

    /**
     * Витрина Apple Music загружена: Главная готова без резервных запросов. Рекомендации (rec) и страницы артистов
     * работают как раньше; для rec берутся артисты из песен витрины, если своей истории прослушиваний ещё нет.
     */
    private suspend fun finishWithShelves(silent: Boolean) {
        recFallback = shelves.flatMap { it.tracks }.map { it.artist }.filter { it.isNotBlank() }.distinct().take(5)
            .ifEmpty { recFallback }
        if (!silent) {
            resetRow(rec)
            extraRows.forEach { resetRow(it) }
        }
        ensureRow(rec)
        extrasLoading = false
        cachedAt = System.currentTimeMillis()
        status = Status.OK
        refreshing = false
        rev++
        scheduleSave()
        if (silent) refreshRowsQuietly()
    }

    private fun applyExtras(ex: Extras) {
        if (ex.kz.isNotEmpty()) {
            kz.clear()
            kz.addAll(ex.kz)
            register(ex.kz)
        }
        freshRel = ex.newRel
        rebuildTop()
        if (ex.mixes.isNotEmpty()) {
            extraMixes.clear()
            extraMixes.addAll(ex.mixes)
            ex.mixes.forEach { register(it.tracks) }
        }
        if (ex.albums.isNotEmpty()) {
            newAlbums.clear()
            newAlbums.addAll(ex.albums)
        }
        mixRev++
        rev++
    }

    /** «Лучшие новые треки»: свежие релизы Deezer и New Music Daily / Today's Hits от Apple Music вперемешку с хитами чартов. */
    private fun rebuildTop() {
        val newTop = buildTop(chartPool, mixAll(listOf(appleFresh, freshRel), TOP_LIMIT))
        if (newTop.isNotEmpty()) {
            top.clear()
            top.addAll(newTop)
            register(newTop)
        }
    }

    // ---------- Apple Music web API: витрина music.apple.com/kz/new ----------

    /**
     * Витрина Apple Music kz целиком, как на music.apple.com/kz/new?l=ru: полки в порядке страницы до «Новых выпусков радиошоу».
     * Первая полка: большие баннеры; полка из песен: «Лучшие новые треки»; остальные: ряды квадратных карточек.
     * Карточки лежат без треков (их сотни): треки подгружаются при открытии, см. openCard. Названия, обложки и
     * editorialVideo приходят пачками /v1/catalog/kz/{playlists|albums|songs}?ids=... с l=ru.
     */
    private fun loadShelves(): List<AppleShelf> {
        val raw = fetchShowcase()
        android.util.Log.d("ENmusic/AM", "showcase: полок ${raw.size}: " + raw.joinToString { it.title + "=" + it.items.size })
        if (raw.isEmpty()) return chartsShelves()
        val lim = raw.take(SHELF_MAX).map { sh -> OnlineApi.ShowShelf(sh.title, sh.items.take(SHELF_ITEMS_MAX)) }
        val (pl, al, sg) = kotlinx.coroutines.runBlocking {
            val plJ = async(Dispatchers.IO) { fetchBatch("playlists", lim.flatMap { sh -> sh.items.filter { it.type == "playlists" }.map { it.id } }.distinct(), 25, true) }
            val alJ = async(Dispatchers.IO) { fetchBatch("albums", lim.flatMap { sh -> sh.items.filter { it.type == "albums" }.map { it.id } }.distinct(), 25, true) }
            val sgJ = async(Dispatchers.IO) { fetchBatch("songs", lim.flatMap { sh -> sh.items.filter { it.type == "songs" }.map { it.id } }.distinct(), 100, false) }
            Triple(plJ.await(), alJ.await(), sgJ.await())
        }
        val out = ArrayList<AppleShelf>()
        for ((i, sh) in lim.withIndex()) {
            val cards = ArrayList<AppleCard>()
            val tracks = ArrayList<Track>()
            for (ref in sh.items) {
                when (ref.type) {
                    "playlists" -> pl[ref.id]?.let { appleCard(it, ref, false) }?.let { cards.add(it) }
                    "albums" -> al[ref.id]?.let { appleCard(it, ref, true) }?.let { cards.add(it) }
                    else -> sg[ref.id]?.let { OnlineApi.appleWebTrack(it) }?.let { tracks.add(it) }
                }
            }
            val kind = if (i == 0) "hero" else if (tracks.size > cards.size) "songs" else "cards"
            if (kind == "songs") {
                if (tracks.isNotEmpty()) out.add(AppleShelf(sh.title, kind, emptyList(), tracks.distinctBy { OnlineApi.key(it) }))
            } else if (cards.isNotEmpty()) {
                out.add(AppleShelf(sh.title, kind, cards, emptyList()))
            }
        }
        // ссылки нашлись, а данные по ним не пришли: берём чарты каталога, чтобы Главная не осталась пустой
        return if (out.isEmpty()) chartsShelves() else out
    }

    /**
     * Список полок витрины kz/new. Порядок попыток:
     * 1) amp-api editorial/kz/groupings?name=new с include[editorial-elements]=tabs,children,contents (несколько вариантов запроса,
     *    HTTP-код каждого пишется в logcat, тег ENmusic/AM);
     * 2) резерв: HTML страницы music.apple.com/kz/new?l=ru и JSON из <script id="serialized-server-data">.
     * Пустой список: оба пути не дали полок (тогда loadShelves берёт чарты каталога).
     */
    private fun fetchShowcase(): List<OnlineApi.ShowShelf> {
        val base = "https://amp-api.music.apple.com/v1/editorial/kz/groupings?"
        val inc = "include%5Beditorial-elements%5D=tabs,children,contents&include%5Beditorial-items%5D=contents"
        val variants = listOf(
            "name=new&platform=web&l=ru&extend=editorialVideo&$inc&omit%5Bresource%5D=autos",
            "name=new&platform=web&l=ru&$inc",
            "name=new&platform=web&l=ru&extend=editorialVideo",
            "name=new&platform=web&l=ru"
        )
        val last = prefs.getInt("am_show_var", 0).coerceIn(variants.indices)
        val order = listOf(last) + variants.indices.filter { it != last }
        for (i in order) {
            val o = ampJson(base + variants[i], "groupings#$i") ?: continue
            val raw = OnlineApi.appleShowcase(o)
            android.util.Log.d("ENmusic/AM", "groupings#$i: полок ${raw.size}")
            if (raw.isNotEmpty()) {
                if (i != last) prefs.edit().putInt("am_show_var", i).apply()
                return raw
            }
        }
        val html = pageHtml("https://music.apple.com/kz/new?l=ru")
        if (html == null) return emptyList()
        val data = OnlineApi.serializedServerData(html)
        if (data == null) {
            android.util.Log.d("ENmusic/AM", "html: блока serialized-server-data нет или JSON не разобрался")
            return emptyList()
        }
        val raw = OnlineApi.appleShowcaseHtml(data)
        android.util.Log.d("ENmusic/AM", "html: полок ${raw.size}")
        return raw
    }

    /**
     * Запасная витрина из документированных чартов каталога /v1/catalog/kz/charts (плейлисты, песни, альбомы) на русском.
     * Первая полка: баннеры из плейлистов; дальше песни, остальные плейлисты и альбомы.
     */
    private fun chartsShelves(): List<AppleShelf> {
        val o = ampJson(
            "https://amp-api.music.apple.com/v1/catalog/kz/charts?types=songs,albums,playlists&limit=25&l=ru&extend=editorialVideo",
            "charts"
        ) ?: return emptyList()
        val res = o.optJSONObject("results") ?: return emptyList()
        fun chart(type: String): JSONObject? = res.optJSONArray(type)?.optJSONObject(0)
        fun datas(c: JSONObject?): List<JSONObject> {
            val arr = c?.optJSONArray("data") ?: return emptyList()
            val l = ArrayList<JSONObject>()
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { l.add(it) }
            return l
        }
        val plC = chart("playlists")
        val alC = chart("albums")
        val sgC = chart("songs")
        val pls = datas(plC).mapNotNull { d ->
            val id = d.optString("id")
            if (id.isEmpty()) null else appleCard(d, OnlineApi.ShowRef("playlists", id, null), false)
        }
        val als = datas(alC).mapNotNull { d ->
            val id = d.optString("id")
            if (id.isEmpty()) null else appleCard(d, OnlineApi.ShowRef("albums", id, null), true)
        }
        val sgs = datas(sgC).mapNotNull { OnlineApi.appleWebTrack(it) }.distinctBy { OnlineApi.key(it) }
        val out = ArrayList<AppleShelf>()
        val heroN = minOf(6, pls.size)
        if (heroN > 0) out.add(AppleShelf("", "hero", pls.take(heroN), emptyList()))
        if (sgs.isNotEmpty()) out.add(AppleShelf(sgC?.optString("name").orEmpty().ifEmpty { "Лучшие песни" }, "songs", emptyList(), sgs))
        val restPl = pls.drop(heroN)
        if (restPl.isNotEmpty()) out.add(AppleShelf(plC?.optString("name").orEmpty().ifEmpty { "Лучшие плейлисты" }, "cards", restPl, emptyList()))
        if (als.isNotEmpty()) out.add(AppleShelf(alC?.optString("name").orEmpty().ifEmpty { "Лучшие альбомы" }, "cards", als, emptyList()))
        android.util.Log.d("ENmusic/AM", "charts: полок ${out.size}")
        return out
    }

    /** GET JSON из amp-api с веб-токеном. Код ответа и тело ошибки пишутся в logcat (тег ENmusic/AM), а не глотаются молча. */
    private fun ampJson(url: String, tag: String): JSONObject? {
        var tok = AnimatedArtwork.webToken(appCtx, false)
        if (tok == null) {
            android.util.Log.d("ENmusic/AM", "$tag: нет веб-токена")
            return null
        }
        for (attempt in 0..1) {
            val c = URL(url).openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 4000
                c.readTimeout = 7000
                c.setRequestProperty("User-Agent", WEB_UA)
                c.setRequestProperty("Authorization", "Bearer $tok")
                c.setRequestProperty("Origin", "https://music.apple.com")
                c.setRequestProperty("Referer", "https://music.apple.com/")
                c.setRequestProperty("Accept-Language", "ru-KZ,ru;q=0.9")
                val code = c.responseCode
                if ((code == 401 || code == 403) && attempt == 0) {
                    tok = AnimatedArtwork.webToken(appCtx, true)
                    if (tok == null) {
                        android.util.Log.d("ENmusic/AM", "$tag: HTTP $code, токен обновить не удалось")
                        return null
                    }
                    continue
                }
                val body = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }
                android.util.Log.d("ENmusic/AM", "$tag: HTTP $code, ${body?.length ?: 0} байт" + if (code !in 200..299) " " + body?.take(200).orEmpty() else "")
                if (code !in 200..299 || body == null) return null
                return try {
                    JSONObject(body)
                } catch (e: Exception) {
                    android.util.Log.d("ENmusic/AM", "$tag: JSON не разобрался")
                    null
                }
            } catch (e: Exception) {
                android.util.Log.d("ENmusic/AM", "$tag: " + e.javaClass.simpleName + ": " + e.message)
                return null
            } finally {
                c.disconnect()
            }
        }
        return null
    }

    /** Скачивает HTML страницы с User-Agent настольного браузера. Код ответа пишется в logcat. null: сеть или не 2xx. */
    private fun pageHtml(url: String): String? {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = 10000
            c.readTimeout = 25000
            c.instanceFollowRedirects = true
            c.setRequestProperty("User-Agent", WEB_UA)
            c.setRequestProperty("Accept", "text/html,application/xhtml+xml")
            c.setRequestProperty("Accept-Language", "ru-KZ,ru;q=0.9")
            val code = c.responseCode
            val body = if (code in 200..299) c.inputStream.bufferedReader().use { it.readText() } else null
            android.util.Log.d("ENmusic/AM", "html: HTTP $code, ${body?.length ?: 0} байт")
            body
        } catch (e: Exception) {
            android.util.Log.d("ENmusic/AM", "html: " + e.javaClass.simpleName + ": " + e.message)
            null
        } finally {
            c.disconnect()
        }
    }

    /** Данные пачками по ids: id -> объект ресурса. Пачки идут параллельно, не больше SHOW_PARALLEL сразу. */
    private fun fetchBatch(coll: String, ids: List<String>, size: Int, video: Boolean): Map<String, JSONObject> {
        if (ids.isEmpty()) return emptyMap()
        val ext = if (video) "&extend=editorialVideo" else ""
        val parts = kotlinx.coroutines.runBlocking {
            ids.chunked(size).chunked(SHOW_PARALLEL).flatMap { group ->
                group.map { part ->
                    async(Dispatchers.IO) {
                        safeOne { AnimatedArtwork.ampGet(appCtx, "/kz/$coll?ids=" + part.joinToString(",") + ext) }
                    }
                }.awaitAll()
            }
        }
        val out = HashMap<String, JSONObject>()
        for (o in parts) {
            val arr = o?.optJSONArray("data") ?: continue
            for (i in 0 until arr.length()) {
                val d = arr.optJSONObject(i) ?: continue
                val id = d.optString("id")
                if (id.isNotEmpty()) out[id] = d
            }
        }
        return out
    }

    /** Карточка полки из объекта playlists / albums; видео берётся у самого объекта, иначе из редакционной карточки полки. */
    private fun appleCard(d: JSONObject, ref: OnlineApi.ShowRef, album: Boolean): AppleCard? {
        val attrs = d.optJSONObject("attributes") ?: return null
        val title = attrs.optString("name")
        val cover = OnlineApi.appleArt(attrs.optJSONObject("artwork"))
        if (title.isEmpty() || cover.isEmpty()) return null
        if (album && attrs.optInt("trackCount", 1) == 0) return null
        val sub = if (album) attrs.optString("artistName") else attrs.optString("curatorName").ifEmpty { "Apple Music" }
        val desc = attrs.optJSONObject("description") ?: attrs.optJSONObject("editorialNotes")
        val caption = (desc?.optString("short").orEmpty().ifEmpty { desc?.optString("standard").orEmpty() })
            .replace(Regex("<[^>]*>"), "")
            .trim()
        val video = AnimatedArtwork.videoFromAttributes(appCtx, attrs).orEmpty()
            .ifEmpty { AnimatedArtwork.videoFromAttributes(appCtx, ref.attrs).orEmpty() }
        val label = if (album) {
            if (attrs.optBoolean("isSingle")) "СИНГЛ" else "АЛЬБОМ"
        } else {
            appleLabel(false, attrs)
        }
        return AppleCard(ref.type, ref.id, title, sub, cover, video, label, caption)
    }

    // ---------- Категории страницы поиска music.apple.com/kz/search ----------

    /** Грузит плитки категорий (один раз, HTML кэшируется). Нет ответа Apple: запасной список из genres. */
    fun ensureSearchCategories() {
        if (searchCatsFromApple || searchCatsBusy) return
        searchCatsBusy = true
        scope.launch {
            try {
                val apple = withContext(Dispatchers.IO) {
                    try {
                        val html = searchHtmlCache ?: pageHtml(SEARCH_URL)?.also { searchHtmlCache = it }
                        val data = html?.let { OnlineApi.serializedServerData(it) }
                        if (data == null) emptyList() else findTiles(data).distinctBy { it.url }
                    } catch (e: Exception) {
                        android.util.Log.d("ENmusic/AM", "search: " + e.javaClass.simpleName + ": " + e.message)
                        emptyList()
                    }
                }
                android.util.Log.d("ENmusic/AM", "search: категорий ${apple.size}")
                if (apple.isNotEmpty()) {
                    searchCategories.clear()
                    searchCategories.addAll(apple)
                    searchCatsFromApple = true
                } else if (searchCategories.isEmpty()) {
                    searchCategories.addAll(genres.map { SearchCategory(it.id, it.name, "", "") })
                }
            } finally {
                searchCatsBusy = false
            }
        }
    }

    /** Рекурсивно ищет плитки: объект с title, обложкой {w}x{h} и ссылкой music.apple.com/kz/. Родитель плитки не берётся, если плитки нашлись глубже. */
    private fun findTiles(n: Any?): List<SearchCategory> {
        val kids: List<Any?> = when (n) {
            is JSONObject -> n.keys().asSequence().map { n.opt(it) }.toList()
            is JSONArray -> (0 until n.length()).map { n.opt(it) }
            else -> return emptyList()
        }
        val inner = kids.flatMap { findTiles(it) }
        if (inner.isNotEmpty() || n !is JSONObject) return inner
        return listOfNotNull(tileOf(n))
    }

    private fun firstString(n: Any?, depth: Int, ok: (String) -> Boolean): String? {
        when (n) {
            is String -> return if (ok(n)) n else null
            is JSONObject -> if (depth > 0) for (k in n.keys()) firstString(n.opt(k), depth - 1, ok)?.let { return it }
            is JSONArray -> if (depth > 0) for (i in 0 until n.length()) firstString(n.opt(i), depth - 1, ok)?.let { return it }
        }
        return null
    }

    private fun tileOf(o: JSONObject): SearchCategory? {
        val title = o.optString("title").ifEmpty { o.optString("name") }.trim()
        if (title.isEmpty()) return null
        val art = firstString(o, 5) { it.contains("{w}") } ?: return null
        val link = firstString(o, 5) { it.contains("music.apple.com/kz/") || it.startsWith("/kz/") } ?: return null
        val path = link.substringAfter("music.apple.com").substringBefore("?").substringBefore("#")
        if (!path.startsWith("/kz/") || path.startsWith("/kz/search")) return null
        // радио, концерты и видео-эфиры не воспроизводятся: плитку в «Обзор» не берём
        val pathL = path.lowercase()
        val titleL = title.lowercase()
        if (listOf("/radio", "/station", "apple-music-live", "apple-music-radio", "music-video").any { pathL.contains(it) } ||
            listOf("apple music live", "apple music radio", "радио", "concerts", "концерт", "music videos", "видеоклип", "клипы").any { titleL.contains(it) }
        ) return null
        val cover = art.replace("{w}", "600").replace("{h}", "375").replace("{c}", "cc").replace("{f}", "jpg")
        val id = path.removePrefix("/kz/").trim('/').replace('/', '_').ifEmpty { title }
        return SearchCategory(id, title, cover, "https://music.apple.com$path?l=ru")
    }

    /** Полки выбранной категории (страница music.apple.com/kz/...?l=ru), собранные так же, как в loadShelves. Кэш по cat.id. Пустой результат не кэшируется. */
    suspend fun loadCategoryShelves(cat: SearchCategory): List<AppleShelf> {
        categoryShelvesCache[cat.id]?.let { return it }
        if (cat.url.isEmpty()) return emptyList()
        val out = withContext(Dispatchers.IO) {
            try {
                val url = if (cat.url.contains("l=ru")) cat.url else cat.url + (if (cat.url.contains("?")) "&" else "?") + "l=ru"
                val html = pageHtml(url) ?: return@withContext emptyList<AppleShelf>()
                val data = OnlineApi.serializedServerData(html) ?: return@withContext emptyList<AppleShelf>()
                shelvesFromRaw(OnlineApi.appleShowcaseHtml(data))
            } catch (e: Exception) {
                android.util.Log.d("ENmusic/AM", "category ${cat.id}: " + e.javaClass.simpleName + ": " + e.message)
                emptyList<AppleShelf>()
            }
        }
        if (out.isNotEmpty()) categoryShelvesCache[cat.id] = out
        return out
    }

    /** Тело loadShelves без запасных чартов: ShowShelf -> AppleShelf через fetchBatch и appleCard. */
    private fun shelvesFromRaw(raw: List<OnlineApi.ShowShelf>): List<AppleShelf> {
        if (raw.isEmpty()) return emptyList()
        val lim = raw.take(SHELF_MAX).map { sh -> OnlineApi.ShowShelf(sh.title, sh.items.take(SHELF_ITEMS_MAX)) }
        val pl = fetchBatch("playlists", lim.flatMap { sh -> sh.items.filter { it.type == "playlists" }.map { it.id } }.distinct(), 25, true)
        val al = fetchBatch("albums", lim.flatMap { sh -> sh.items.filter { it.type == "albums" }.map { it.id } }.distinct(), 25, true)
        val sg = fetchBatch("songs", lim.flatMap { sh -> sh.items.filter { it.type == "songs" }.map { it.id } }.distinct(), 100, false)
        val out = ArrayList<AppleShelf>()
        for ((i, sh) in lim.withIndex()) {
            val cards = ArrayList<AppleCard>()
            val tracks = ArrayList<Track>()
            for (ref in sh.items) {
                when (ref.type) {
                    "playlists" -> pl[ref.id]?.let { appleCard(it, ref, false) }?.let { cards.add(it) }
                    "albums" -> al[ref.id]?.let { appleCard(it, ref, true) }?.let { cards.add(it) }
                    else -> sg[ref.id]?.let { OnlineApi.appleWebTrack(it) }?.let { tracks.add(it) }
                }
            }
            val kind = if (i == 0) "hero" else if (tracks.size > cards.size) "songs" else "cards"
            if (kind == "songs") {
                if (tracks.isNotEmpty()) out.add(AppleShelf(sh.title, kind, emptyList(), tracks.distinctBy { OnlineApi.key(it) }))
            } else if (cards.isNotEmpty()) {
                out.add(AppleShelf(sh.title, kind, cards, emptyList()))
            }
        }
        return out
    }

    private fun applyShelves(list: List<AppleShelf>) {
        if (list.isEmpty()) return
        shelves.clear()
        shelves.addAll(list)
        list.forEach { register(it.tracks) }
        rev++
        scheduleSave()
    }

    /** Id карточек витрины, треки которых сейчас грузятся (для скелетона на PlaylistPage). */
    private val loadingCards = mutableStateListOf<String>()

    /** Не удалось загрузить треки карточки (id подборки «am:...»). */
    private val failedCards = mutableStateListOf<String>()

    fun cardLoading(mixId: String): Boolean = mixId in loadingCards

    fun cardFailed(mixId: String): Boolean = mixId in failedCards

    /**
     * Мгновенное открытие карточки: сразу возвращает подборку-заглушку (название, обложка, videoUrl, подпись, без треков),
     * и PlaylistPage открывается за 0 мс. Треки догружаются в фоне; когда они готовы, вызывается onLoaded с полной
     * подборкой того же id. Если карточка уже открывалась, сразу возвращается полная подборка.
     */
    fun openCardFast(c: AppleCard, onFailed: () -> Unit = {}, onLoaded: (OnlineMix) -> Unit): OnlineMix {
        openedCards[c.key]?.let { return it }
        val mixId = "am:" + c.key
        val stub = OnlineMix(
            mixId,
            c.title,
            c.subtitle,
            c.cover,
            emptyList(),
            "pick",
            c.videoUrl,
            c.label,
            c.subtitle,
            c.caption,
            ""
        )
        if (mixId in loadingCards) return stub
        failedCards.remove(mixId)
        loadingCards.add(mixId)
        scope.launch {
            val full = try {
                openCard(c)
            } catch (e: Exception) {
                null
            }
            loadingCards.remove(mixId)
            if (full == null || full.tracks.isEmpty()) {
                failedCards.add(mixId)
                dropCard(c.key)
                onFailed()
            } else {
                // обложка и видео заглушки уже показаны: если у полной подборки они пустые, оставляем карточные
                val fixed = if (full.videoUrl.isEmpty() && c.videoUrl.isNotEmpty()) {
                    OnlineMix(full.id, full.title, full.subtitle, full.cover.ifEmpty { c.cover }, full.tracks, full.kind, c.videoUrl, full.label, full.curator, full.caption, full.section)
                } else {
                    full
                }
                openedCards[c.key] = fixed
                onLoaded(fixed)
            }
        }
        return stub
    }

    /** Убирает невоспроизводимую (пустую) карточку с витрины и из кеша категорий, чтобы она больше не показывалась. */
    private fun dropCard(key: String) {
        fun strip(list: List<AppleShelf>): List<AppleShelf> = list.mapNotNull { sh ->
            if (sh.cards.none { it.key == key }) {
                sh
            } else {
                val left = sh.cards.filter { it.key != key }
                if (left.isEmpty() && sh.tracks.isEmpty()) null else AppleShelf(sh.title, sh.kind, left, sh.tracks)
            }
        }
        val main = strip(shelves.toList())
        if (main.size != shelves.size || main.zip(shelves).any { (a, b) -> a !== b }) {
            shelves.clear()
            shelves.addAll(main)
            rev++
            scheduleSave()
        }
        for ((k, v) in categoryShelvesCache.entries.toList()) {
            val fresh = strip(v)
            if (fresh.size != v.size || fresh.zip(v).any { (a, b) -> a !== b }) categoryShelvesCache[k] = fresh
        }
    }

    /** Открывает карточку полки: тянет треки (с языком ru и editorialVideo) и отдаёт готовую подборку для PlaylistPage. null: сеть не ответила. */
    suspend fun openCard(c: AppleCard): OnlineMix? {
        openedCards[c.key]?.let { return it }
        val m = withContext(Dispatchers.IO) {
            safeOne {
                val coll = if (c.type == "albums") "albums" else "playlists"
                fetchAppleMix(coll, "kz", c.id, "am:" + c.key, "pick", c.title, "", null, false, MIX_TOP)
            }
        } ?: return null
        if (m.tracks.isEmpty()) return null
        register(m.tracks)
        openedCards[c.key] = m
        return m
    }

    /**
     * Плейлист или альбом с треками и анимированной обложкой: /catalog/{sf}/{playlists|albums}/{id}?include=tracks&extend=editorialVideo.
     * Для витрины kz язык ru ставится в ampGet (l=ru и Accept-Language). Ссылка HLS идёт в OnlineMix.videoUrl:
     * ключи motionDetailTall, motionDetailSquare, motionSquareVideo1x1 берутся из animated.json, как у обложек плеера.
     * hint: attributes редакционной карточки витрины, откуда видео берётся, если у самого плейлиста его нет.
     */
    private fun fetchAppleMix(
        coll: String,
        sf: String,
        id: String,
        mixId: String,
        kind: String,
        title0: String,
        section: String,
        hint: JSONObject?,
        chart: Boolean,
        cap: Int
    ): OnlineMix? {
        val lang = if (sf == "kz") "" else "&l=en-US"
        val o = AnimatedArtwork.ampGet(appCtx, "/$sf/$coll/$id?include=tracks&extend=editorialVideo$lang") ?: return null
        val d = o.optJSONArray("data")?.optJSONObject(0) ?: return null
        val attrs = d.optJSONObject("attributes")
        val rows = d.optJSONObject("relationships")?.optJSONObject("tracks")?.optJSONArray("data") ?: return null
        val tracks = ArrayList<Track>()
        for (i in 0 until rows.length()) {
            val t = rows.optJSONObject(i)?.let { OnlineApi.appleWebTrack(it) } ?: continue
            tracks.add(t)
        }
        val list = tracks.distinctBy { OnlineApi.key(it) }.take(cap)
        val album = coll == "albums"
        // альбомы и синглы бывают короткими
        if (list.size < (if (album) 1 else MIX_MIN)) return null
        val curator = if (album) {
            attrs?.optString("artistName").orEmpty()
        } else {
            attrs?.optString("curatorName").orEmpty().ifEmpty { "Apple Music" }
        }
        val name = attrs?.optString("name").orEmpty().ifEmpty { title0 }
        val desc = attrs?.optJSONObject("description") ?: attrs?.optJSONObject("editorialNotes")
        val caption = (desc?.optString("short").orEmpty().ifEmpty { desc?.optString("standard").orEmpty() })
            .replace(Regex("<[^>]*>"), "")
            .trim()
        val video = AnimatedArtwork.videoFromAttributes(appCtx, attrs).orEmpty()
            .ifEmpty { AnimatedArtwork.videoFromAttributes(appCtx, hint).orEmpty() }
        val label = if (album) {
            if (attrs?.optBoolean("isSingle") == true) "СИНГЛ" else "АЛЬБОМ"
        } else {
            appleLabel(chart, attrs)
        }
        return OnlineMix(
            mixId,
            name,
            curator,
            OnlineApi.appleArt(attrs?.optJSONObject("artwork")),
            list,
            kind,
            video,
            label,
            curator,
            caption,
            section
        )
    }

    /** Метка над названием: чарты «ЧАРТ», плейлисты, изменённые за последние 8 дней, «ОБНОВЛЁННЫЙ ПЛЕЙЛИСТ», остальные «ПЛЕЙЛИСТ». */
    private fun appleLabel(chart: Boolean, attrs: JSONObject?): String {
        if (chart) return "ЧАРТ"
        val d = attrs?.optString("lastModifiedDate").orEmpty().take(10)
        val ms = try {
            java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).parse(d)?.time ?: 0L
        } catch (e: Exception) {
            0L
        }
        return if (ms > 0L && System.currentTimeMillis() - ms < 8L * 24 * 3_600_000L) "ОБНОВЛЁННЫЙ ПЛЕЙЛИСТ" else "ПЛЕЙЛИСТ"
    }

    /** Фоном ищет анимированные обложки для первых новых альбомов: iTunes находит альбом Apple Music, затем amp-api отдаёт editorialVideo. */
    private fun loadAlbumVideos(albums: List<OnlineApi.Album>) {
        val list = albums.take(ALBUM_VIDEO_MAX)
        if (list.isEmpty()) return
        scope.launch {
            val got = withContext(Dispatchers.IO) {
                val out = HashMap<String, String>()
                val now = System.currentTimeMillis()
                for (al in list) {
                    val cachedAt = prefs.getLong("avt|" + al.id, 0L)
                    if (cachedAt != 0L && now - cachedAt < AM_FIND_TTL) {
                        out[al.id] = prefs.getString("av|" + al.id, "").orEmpty()
                        continue
                    }
                    val url = try {
                        albumVideoFor(al)
                    } catch (e: Exception) {
                        null
                    } ?: continue
                    prefs.edit().putString("av|" + al.id, url).putLong("avt|" + al.id, now).apply()
                    out[al.id] = url
                }
                out
            }
            for ((k, v) in got) if (v.isNotEmpty()) albumVideos[k] = v
        }
    }

    /** Ссылка HLS, пустая строка если анимации нет, null при сетевой ошибке (тогда кэш не пишется). */
    private fun albumVideoFor(al: OnlineApi.Album): String? {
        val q = al.artist + " " + al.title
        val found = OnlineApi.itunesSearchAlbums(q, 5).firstOrNull { c ->
            c.id.startsWith("am:") &&
                OnlineApi.normName(c.title) == OnlineApi.normName(al.title) &&
                OnlineApi.artistMatches(c.artist, al.artist)
        } ?: return ""
        var failed = true
        for (sf in listOf("us", "kz")) {
            val o = AnimatedArtwork.ampGet(appCtx, "/$sf/albums/${found.rawId}?extend=editorialVideo" + (if (sf == "kz") "" else "&l=en-US")) ?: continue
            failed = false
            val attrs = o.optJSONArray("data")?.optJSONObject(0)?.optJSONObject("attributes")
            val v = AnimatedArtwork.videoFromAttributes(appCtx, attrs)
            if (v != null) return v
        }
        return if (failed) null else ""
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
        val pool: List<Track>,
        val kzChart: List<Track>,
        val mixes: List<OnlineMix>,
        val genres: List<OnlineApi.Genre>
    )

    private class Extras(
        val kz: List<Track>,
        val newRel: List<Track>,
        val mixes: List<OnlineMix>,
        val albums: List<OnlineApi.Album>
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

    /** Ключевые жанры главной: Поп, Рэп/Хип-хоп, Рок, Танцевальная, Электро (если чего-то нет в Deezer, первые доступные). */
    private fun keyGenres(all: List<OnlineApi.Genre>): List<OnlineApi.Genre> {
        val want = listOf("pop", "rap/hip hop", "rock", "dance", "electro")
        val picked = want.mapNotNull { w -> all.firstOrNull { it.name.equals(w, true) } }
        return (picked + all).distinctBy { it.id }.take(KEY_GENRES)
    }

    /**
     * Этап 1: чарты Apple Music (Казахстан, Россия, США по 100 песен) и Топ-100 подборки.
     * Хиты Казахстана: казахстанские исполнители из чарта первыми. Латиноамериканская музыка отсекается.
     */
    private fun loadHome(): Home? {
        val h = kotlinx.coroutines.runBlocking {
            val kzA = async(Dispatchers.IO) { safe { OnlineApi.appleSongs(100, "kz") } }
            val ruA = async(Dispatchers.IO) { safe { OnlineApi.appleSongs(100, "ru") } }
            val usA = async(Dispatchers.IO) { safe { OnlineApi.appleSongs(100, "us") } }
            val gl = async(Dispatchers.IO) { safe { OnlineApi.deezerGenres() } }
            var kzC = kzA.await()
            // пустой чарт Казахстана не принимаем: пробуем ещё раз
            if (kzC.isEmpty()) kzC = safe { OnlineApi.appleSongs(100, "kz") }
            val ruC = ruA.await()
            var usC = usA.await()
            if (kzC.isEmpty() && ruC.isEmpty() && usC.isEmpty()) {
                usC = safe { OnlineApi.deezerChart(100).tracks }
            }
            // «Мир»: чарт США и общий чарт Deezer как запас, чтобы после исключения повторов осталось 100 песен
            val worldC = (usC + safe { OnlineApi.deezerChart(100).tracks }).distinctBy { OnlineApi.key(it) }.take(MIX_WORLD_POOL)
            val kzL = (kzC.filter { OnlineApi.isKazakh(it) } + kzC).distinctBy { OnlineApi.key(it) }.take(KZ_LIMIT)
            val popular = mixAll(listOf(usC, ruC), 40)
            val hero = (kzL.take(6) + popular).distinctBy { OnlineApi.key(it) }.take(10)
            val pool = mixAll(listOf(kzC, usC, ruC), 150)
            val mixes = ArrayList<OnlineMix>()
            if (kzC.isNotEmpty()) mixes.add(OnlineMix("chart:kz", "Топ-100: Казахстан", "Что слушают в Казахстане", "", kzC.take(MIX_TOP), "chart"))
            if (ruC.isNotEmpty()) mixes.add(OnlineMix("chart:ru", "Топ-100: Россия", "Что слушают в России", "", ruC.take(MIX_TOP), "chart"))
            if (worldC.isNotEmpty()) mixes.add(OnlineMix("chart:world", "Топ-100: Мир", "Главные хиты мира", "", worldC, "chart"))
            Home(hero, buildTop(pool, emptyList()), kzL, ruC.take(50), worldC.take(50), pool, kzC, mixes, keyGenres(gl.await()))
        }
        if (h.hero.isEmpty() && h.top.isEmpty()) return null
        return h
    }

    /**
     * Этап 2: свежие релизы и альбомы Deezer, топы известных артистов Казахстана, подборки «Чилл», «Тренировка»,
     * «Фонк-микс» и жанровые подборки. Порядок extraMixes задаёт приоритет (треки не повторяются между подборками).
     * Запросы идут в порядке важности, Deezer получает их с паузой между стартами (см. OnlineApi.dzWait).
     */
    private fun loadExtras(h: Home): Extras = kotlinx.coroutines.runBlocking {
        val relA = async(Dispatchers.IO) { safe { OnlineApi.deezerNewReleases(40) } }
        val newA = async(Dispatchers.IO) { val rel = relA.await(); safe { freshReleases(rel) } }
        val genreA = h.genres.map { g ->
            async(Dispatchers.IO) { g to safe { OnlineApi.deezerGenreChart(g, MIX_GENRE_FETCH, 0).tracks } }
        }
        val chillA = async(Dispatchers.IO) { safe { queryMix("chill") } }
        val workoutA = async(Dispatchers.IO) { safe { queryMix("workout") } }
        val phonkA = async(Dispatchers.IO) { safe { phonkTracks() } }
        val kzArtistsA = OnlineApi.KZ_ARTISTS.map { n -> async(Dispatchers.IO) { safe { kzArtistTop(n) } } }
        val perArtist = kzArtistsA.map { it.await() }
        val nativeChart = h.kzChart.filter { OnlineApi.isKazakh(it) }
        val kzMix = mixAll(listOf(nativeChart) + perArtist, KZ_LIMIT)
        val kzL = (kzMix + h.kzChart).distinctBy { OnlineApi.key(it) }.take(KZ_LIMIT)
        val fresh = newA.await()
        val mixes = ArrayList<OnlineMix>()
        // блок 3 «Подборки для вас»
        if (kzMix.isNotEmpty()) mixes.add(OnlineMix("kz:wave", "Казахстанская волна", "Новое и любимое из Казахстана", "", kzMix, "kz"))
        val chill = chillA.await()
        if (chill.isNotEmpty()) mixes.add(OnlineMix("pick:chill", "Чилл", "Спокойное настроение", "", chill, "pick"))
        val workout = workoutA.await()
        if (workout.isNotEmpty()) mixes.add(OnlineMix("pick:workout", "Тренировка", "Заряд на весь день", "", workout, "pick"))
        // блок 5 «Популярные альбомы и миксы»
        if (fresh.isNotEmpty()) mixes.add(OnlineMix("new:week", "Новинки недели", "Свежие релизы", "", fresh, "new"))
        // блок 7 «По настроению и жанрам»
        val ph = phonkA.await()
        if (ph.isNotEmpty()) mixes.add(OnlineMix("mood:phonk", "Фонк-микс", "Фонк, дрифт и энергия", "", ph, "mood"))
        for ((g, list) in genreA.awaitAll()) {
            if (list.isNotEmpty()) mixes.add(OnlineMix("genre:${g.id}", genreTitle(g.name), "Лучшее в жанре", "", list, "genre"))
        }
        val albums = relA.await()
            .filter { it.cover.isNotEmpty() }
            .distinctBy { OnlineApi.normName(it.title) + "|" + OnlineApi.normName(it.artist) }
            .sortedByDescending { it.releaseDate }
            .take(ALBUM_CARDS)
        Extras(kzL, fresh, mixes, albums)
    }

    /** Подборка по запросу («phonk», «chill», «workout»): Deezer search и iTunes search без YouTube. */
    private fun queryMix(q: String): List<Track> {
        val dz = safe { OnlineApi.deezerSearch(q, 60).tracks }
        val itn = safe { OnlineApi.itunesSearchSongs(q, 30) }
        return mixAll(listOf(dz, itn), MIX_CARD + 20)
    }

    /** Фонк-микс. */
    private fun phonkTracks(): List<Track> = queryMix("phonk")

    /** Свежие релизы текущего года из редакции Deezer: по 1-2 первых трека каждого альбома, новые первыми. */
    private fun freshReleases(releases: List<OnlineApi.Album>): List<Track> {
        val year = OnlineApi.currentYear()
        val albums = releases
            .filter { it.year == year && it.dz }
            .sortedByDescending { it.releaseDate }
            .take(NEW_ALBUMS)
        if (albums.isEmpty()) return emptyList()
        val lists = kotlinx.coroutines.runBlocking {
            albums.map { al ->
                async(Dispatchers.IO) {
                    val n = if (al.kind == "album" && al.trackCount > 6) 1 else 2
                    safe { OnlineApi.deezerAlbumTracks(al.rawId, al.cover, al.releaseDate, 6).take(n) }
                }
            }.awaitAll()
        }
        return lists.flatten().distinctBy { OnlineApi.key(it) }
    }

    /**
     * «Лучшие новые треки»: релизы текущего года (по releaseDate) поднимаются наверх, самые свежие первыми;
     * хиты чартов и новинки Deezer идут вперемешку. Дальше остальные хиты, чтобы список не был пустым.
     */
    private fun buildTop(chart: List<Track>, newRel: List<Track>): List<Track> {
        val year = OnlineApi.currentYear()
        fun fresh(l: List<Track>) = l
            .filter { OnlineApi.releaseYear(it.id) == year }
            .sortedByDescending { OnlineApi.releaseDate(it.id) }
        val freshMix = mixAll(listOf(fresh(chart), fresh(newRel)), TOP_LIMIT)
        return (freshMix + chart + newRel).distinctBy { OnlineApi.key(it) }.take(TOP_LIMIT)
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
        val itn = safe { OnlineApi.itunesSearchSongs(q, 10) }
        return mix(p.tracks, itn, PAGE + 10)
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
        // На первой странице добавляем песни самых любимых артистов из iTunes: так попадают казахские и редкие треки.
        val itn = ArrayList<Track>()
        if (!row.primed) {
            row.primed = true
            for (n in tasteNames().take(2)) itn.addAll(safe { OnlineApi.itunesArtistSongs(n, 8) })
        }
        return mix(itn, deezer, 40)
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

    /** Верхний баннер (треки): хиты Казахстана, затем похожие на вкус пользователя, затем самые популярные. */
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

    // ---------- умные рекомендации для пользовательского плейлиста ----------

    /** Профиль одного трека плейлиста: исполнитель Deezer, ритм (bpm), громкость (gain) и жанры альбома. */
    private class SeedInfo(val artistId: Long, val bpm: Double, val gain: Double, val genres: List<Long>)

    /** Кандидат в рекомендации: трек, близость исполнителя к плейлисту (0..1) и итоговая оценка. */
    private class Cand(val track: Track, val artistScore: Double, val pos: Double) {
        var score = 0.0
    }

    private val seedCache = ConcurrentHashMap<String, SeedInfo>()
    private val relatedCache = ConcurrentHashMap<Long, List<OnlineApi.ArtistRef>>()
    private val topCache = ConcurrentHashMap<String, List<Track>>()
    private val albumTracksCache = ConcurrentHashMap<String, List<Track>>()

    private fun seedInfo(t: Track): SeedInfo {
        seedCache[t.id]?.let { return it }
        var dzId = if (t.id.startsWith("dz:")) t.id.removePrefix("dz:").toLongOrNull() ?: 0L else 0L
        if (dzId == 0L) dzId = safeOne { OnlineApi.deezerFindTrackId(t.artist, t.title) } ?: 0L
        val meta = if (dzId != 0L) safeOne { OnlineApi.deezerTrackMeta(dzId) } else null
        var artistId = meta?.artistId ?: 0L
        if (artistId == 0L) artistId = t.artistId
        val name = t.artist.trim()
        if (artistId == 0L && name.isNotEmpty() && !name.equals("Неизвестный", true) && !name.equals("Unknown", true)) {
            artistId = safeId(OnlineApi.primaryArtist(name))
        }
        val albumId = meta?.albumId ?: 0L
        val genres = if (albumId != 0L) safeOne { OnlineApi.deezerAlbumGenres(albumId) } ?: emptyList() else emptyList()
        val info = SeedInfo(artistId, meta?.bpm ?: 0.0, meta?.gain ?: 0.0, genres)
        if (artistId != 0L || meta != null) seedCache[t.id] = info
        return info
    }

    private fun relatedOf(artistId: Long): List<OnlineApi.ArtistRef> =
        relatedCache[artistId] ?: safe { OnlineApi.deezerRelated(artistId, 40) }.also {
            if (it.isNotEmpty()) relatedCache[artistId] = it
        }

    private fun topOf(artistId: Long, limit: Int): List<Track> =
        topCache["$artistId:$limit"] ?: safe { OnlineApi.deezerArtistTop(artistId, limit) }.also {
            if (it.isNotEmpty()) topCache["$artistId:$limit"] = it
        }

    private fun recentAlbumTracks(artistId: Long): List<Track> =
        albumTracksCache["$artistId"] ?: safe { OnlineApi.deezerArtistRecentAlbumTracks(artistId, 2, 8) }.also {
            if (it.isNotEmpty()) albumTracksCache["$artistId"] = it
        }

    /** Близость ритма 0..1: учитывается и вдвое быстрый/медленный счёт (с небольшим штрафом). Неизвестный bpm даёт нейтральные 0.5. */
    private fun bpmScore(seed: Double, bpm: Double): Double {
        if (seed <= 0.0 || bpm <= 0.0) return 0.5
        val d = minOf(
            kotlin.math.abs(bpm - seed),
            kotlin.math.abs(bpm * 2.0 - seed) + 8.0,
            kotlin.math.abs(bpm / 2.0 - seed) + 8.0
        )
        return (1.0 - d / 30.0).coerceIn(0.0, 1.0)
    }

    /** Совпадение жанров 0..1 с весами жанров плейлиста. Неизвестный жанр даёт нейтральные 0.4. */
    private fun genreScore(weights: Map<Long, Double>, genres: List<Long>): Double {
        if (weights.isEmpty() || genres.isEmpty()) return 0.4
        return genres.sumOf { weights[it] ?: 0.0 }.coerceIn(0.0, 1.0)
    }

    private fun gainScore(seed: Double, gain: Double): Double {
        if (seed == 0.0 || gain == 0.0) return 0.5
        return (1.0 - kotlin.math.abs(gain - seed) / 6.0).coerceIn(0.0, 1.0)
    }

    /**
     * Похожие треки для плейлиста, лучшие первыми.
     * Профиль плейлиста строится по последним трекам (bpm, gain, жанры альбома, исполнители Deezer).
     * Кандидаты: топ и свежие альбомы любимых исполнителей плейлиста и их похожих артистов (/artist/{id}/related).
     * Оценка: близость исполнителя, жанр, bpm (ритм), громкость и популярность. Треки из exclude и сам плейлист не возвращаются,
     * в начале списка стоят по одному треку каждого исполнителя. round растёт, когда прежние кандидаты закончились: берётся больше артистов и треков.
     */
    suspend fun similarTracks(playlist: List<Track>, exclude: Set<String>, round: Int): List<Track> =
        withContext(Dispatchers.IO) {
            try {
                buildSimilar(playlist, exclude, round)
            } catch (e: Exception) {
                emptyList()
            }
        }

    private fun buildSimilar(playlist: List<Track>, exclude: Set<String>, round: Int): List<Track> {
        if (playlist.isEmpty()) return emptyList()
        val seeds = playlist.takeLast(6).reversed()
        val infos = seeds.map { seedInfo(it) }

        // профиль плейлиста
        val bpms = infos.map { it.bpm }.filter { it > 0.0 }.sorted()
        val seedBpm = if (bpms.isEmpty()) 0.0 else bpms[bpms.size / 2]
        val gains = infos.map { it.gain }.filter { it != 0.0 }
        val seedGain = if (gains.isEmpty()) 0.0 else gains.average()
        val genreW = HashMap<Long, Double>()
        for (i in infos) for (g in i.genres.distinct()) genreW[g] = (genreW[g] ?: 0.0) + 1.0 / infos.size

        // исполнители плейлиста: чем свежее трек, тем важнее
        val seedArtists = LinkedHashMap<Long, Double>()
        infos.forEachIndexed { idx, i ->
            if (i.artistId != 0L) seedArtists[i.artistId] = (seedArtists[i.artistId] ?: 0.0) + 1.0 / (1 + idx)
        }
        val mainArtists = seedArtists.entries.sortedByDescending { it.value }.take(3)
        if (mainArtists.isEmpty()) return emptyList()
        val maxW = mainArtists.maxOf { it.value }

        // близость исполнителей: сами исполнители плейлиста и похожие на них
        val artistScore = LinkedHashMap<Long, Double>()
        val hits = HashMap<Long, Int>()
        for ((id, w) in mainArtists) {
            artistScore[id] = 0.75
            val rel = relatedOf(id).take(12 + 8 * round)
            val wn = 0.5 + 0.5 * (w / maxW)
            rel.forEachIndexed { idx, r ->
                if (r.id == id) return@forEachIndexed
                val sc = (0.95 - 0.55 * idx / maxOf(1, rel.size)) * wn
                hits[r.id] = (hits[r.id] ?: 0) + 1
                val prev = artistScore[r.id] ?: 0.0
                if (sc > prev) artistScore[r.id] = sc
            }
        }
        for ((id, n) in hits) if (n > 1) artistScore[id] = ((artistScore[id] ?: 0.0) + 0.15 * (n - 1)).coerceAtMost(1.0)
        val artists = artistScore.entries.sortedByDescending { it.value }.take(12 + 4 * round)

        // кандидаты: топ исполнителя, а для ближайших ещё и свежие альбомы
        val playKeys = playlist.map { OnlineApi.key(it) }.toHashSet()
        val seen = HashSet<String>()
        val cands = ArrayList<Cand>()
        fun addAll(list: List<Track>, sc: Double) {
            list.forEachIndexed { idx, t ->
                if (t.id in exclude || OnlineApi.key(t) in playKeys || OnlineApi.isLatin(t)) return@forEachIndexed
                if (!seen.add(t.id) || !seen.add(OnlineApi.key(t))) return@forEachIndexed
                cands.add(Cand(t, sc, 1.0 - idx.toDouble() / maxOf(1, list.size)))
            }
        }
        artists.forEachIndexed { idx, (id, sc) ->
            addAll(topOf(id, 6 + 4 * round), sc)
            if (round >= 1 && idx < 4) addAll(recentAlbumTracks(id), sc * 0.9)
        }
        if (cands.isEmpty()) return emptyList()

        // короткий список: быстрая оценка без запросов, не больше двух треков одного исполнителя
        val perArtist = HashMap<String, Int>()
        val shortlist = cands
            .sortedByDescending { it.artistScore * 0.7 + it.pos * 0.3 }
            .filter { c ->
                val n = (perArtist[c.track.artist] ?: 0) + 1
                perArtist[c.track.artist] = n
                n <= 2
            }
            .take(16 + 4 * round)

        // точная оценка: bpm, жанр и громкость по каждому треку короткого списка
        for (c in shortlist) {
            val dz = c.track.id.removePrefix("dz:").toLongOrNull() ?: 0L
            val meta = if (dz != 0L) safeOne { OnlineApi.deezerTrackMeta(dz) } else null
            val genres = if (meta != null && meta.albumId != 0L) {
                safeOne { OnlineApi.deezerAlbumGenres(meta.albumId) } ?: emptyList()
            } else {
                emptyList()
            }
            val pop = if (meta != null) (kotlin.math.ln(1.0 + meta.rank) / 14.0).coerceIn(0.0, 1.0) else 0.3
            c.score = 0.35 * c.artistScore +
                0.25 * genreScore(genreW, genres) +
                0.25 * bpmScore(seedBpm, meta?.bpm ?: 0.0) +
                0.10 * gainScore(seedGain, meta?.gain ?: 0.0) +
                0.05 * pop
        }
        val ranked = shortlist.sortedByDescending { it.score }.map { it.track }

        // разнообразие: сначала по одному треку каждого исполнителя, затем остальные
        val firstPass = ArrayList<Track>()
        val rest = ArrayList<Track>()
        val used = HashSet<String>()
        for (t in ranked) if (used.add(OnlineApi.normName(OnlineApi.primaryArtist(t.artist)))) firstPass.add(t) else rest.add(t)
        val out = firstPass + rest
        register(out)
        return out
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
        .put("rd", OnlineApi.releaseDate(t.id))
        .put("ia", OnlineApi.itArtistOf(t.id))

    private fun tracksJson(l: List<Track>, limit: Int = CACHE_ROW_LIMIT): JSONArray {
        val a = JSONArray()
        l.take(limit).forEach { a.put(trackJson(it)) }
        return a
    }

    private fun rowJson(row: OnlineRow): JSONObject = JSONObject()
        .put("tracks", tracksJson(row.tracks.toList()))
        .put("index", row.index)
        .put("done", row.done)

    private fun mixJson(m: OnlineMix): JSONObject = JSONObject()
        .put("id", m.id)
        .put("title", m.title)
        .put("sub", m.subtitle)
        .put("kind", m.kind)
        .put("cover", m.cover)
        .put("video", m.videoUrl)
        .put("label", m.label)
        .put("curator", m.curator)
        .put("caption", m.caption)
        .put("section", m.section)
        .put("tracks", tracksJson(m.tracks, MIX_CACHE_LIMIT))

    private fun albumJson(a: OnlineApi.Album): JSONObject = JSONObject()
        .put("id", a.id)
        .put("title", a.title)
        .put("artist", a.artist)
        .put("dza", a.dzArtistId)
        .put("ita", a.itArtistId)
        .put("cover", a.cover)
        .put("date", a.releaseDate)
        .put("n", a.trackCount)
        .put("kind", a.kind)
        .put("x", a.explicit)

    private fun albumsJson(l: List<OnlineApi.Album>): JSONArray {
        val a = JSONArray()
        l.take(ALBUM_CARDS).forEach { a.put(albumJson(it)) }
        return a
    }

    private fun parseAlbums(a: JSONArray?): List<OnlineApi.Album> {
        if (a == null) return emptyList()
        return (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("id")
            val title = o.optString("title")
            if (id.isEmpty() || title.isEmpty()) return@mapNotNull null
            OnlineApi.Album(
                id = id,
                title = title,
                artist = o.optString("artist"),
                dzArtistId = o.optLong("dza"),
                itArtistId = o.optLong("ita"),
                cover = o.optString("cover"),
                releaseDate = o.optString("date"),
                trackCount = o.optInt("n"),
                kind = o.optString("kind").ifEmpty { "album" },
                explicit = o.optBoolean("x")
            )
        }
    }

    private fun mixesJson(l: List<OnlineMix>): JSONArray {
        val a = JSONArray()
        l.forEach { a.put(mixJson(it)) }
        return a
    }

    private fun cardJson(c: AppleCard): JSONObject = JSONObject()
        .put("t", c.type)
        .put("id", c.id)
        .put("title", c.title)
        .put("sub", c.subtitle)
        .put("cover", c.cover)
        .put("video", c.videoUrl)
        .put("label", c.label)
        .put("cap", c.caption)

    private fun shelvesJson(l: List<AppleShelf>): JSONArray {
        val a = JSONArray()
        l.forEach { sh ->
            val cards = JSONArray()
            sh.cards.forEach { cards.put(cardJson(it)) }
            a.put(JSONObject().put("title", sh.title).put("kind", sh.kind).put("cards", cards).put("tracks", tracksJson(sh.tracks, MIX_CACHE_LIMIT)))
        }
        return a
    }

    private fun parseShelves(a: JSONArray?): List<AppleShelf> {
        if (a == null) return emptyList()
        return (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val ca = o.optJSONArray("cards")
            val cards = (0 until (ca?.length() ?: 0)).mapNotNull { k ->
                val c = ca?.optJSONObject(k) ?: return@mapNotNull null
                val id = c.optString("id")
                val title = c.optString("title")
                if (id.isEmpty() || title.isEmpty()) null
                else AppleCard(c.optString("t"), id, title, c.optString("sub"), c.optString("cover"), c.optString("video"), c.optString("label"), c.optString("cap"))
            }
            val tracks = parseTracks(o.optJSONArray("tracks"))
            if (cards.isEmpty() && tracks.isEmpty()) null else AppleShelf(o.optString("title"), o.optString("kind"), cards, tracks)
        }
    }

    private fun buildCache(): String? {
        // в режиме витрины heroes и top пусты: кэш пишется, пока есть хоть что-то из heroes, top или shelves
        if (heroes.isEmpty() && top.isEmpty() && shelves.isEmpty()) return null
        val o = JSONObject()
        o.put("v", CACHE_VERSION)
        o.put("cachedAt", cachedAt)
        o.put("hero", tracksJson(heroes.toList()))
        o.put("top", tracksJson(top.toList()))
        if (kz.isNotEmpty()) o.put("kz", tracksJson(kz.toList()))
        o.put("ru", tracksJson(ru.toList()))
        o.put("world", tracksJson(world.toList()))
        o.put("cmixes", mixesJson(chartMixes.toList()))
        o.put("xmixes", mixesJson(extraMixes.toList()))
        o.put("amixes", mixesJson(appleMixes.toList()))
        o.put("ashelves", shelvesJson(shelves.toList()))
        o.put("albums", albumsJson(newAlbums.toList()))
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
        OnlineApi.rememberRelease(id, o.optString("rd"))
        OnlineApi.rememberItArtist(id, o.optLong("ia"))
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

    private fun parseMixes(a: JSONArray?): List<OnlineMix> {
        if (a == null) return emptyList()
        return (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val tr = parseTracks(o.optJSONArray("tracks"))
            if (tr.isEmpty()) null else OnlineMix(o.optString("id"), o.optString("title"), o.optString("sub"), o.optString("cover"), tr, o.optString("kind"), o.optString("video"), o.optString("label"), o.optString("curator"), o.optString("caption"), o.optString("section"))
        }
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
        chartMixes.clear()
        extraMixes.clear()
        appleMixes.clear()
        shelves.clear()
        appleFresh = emptyList()
        freshRel = emptyList()
        newAlbums.clear()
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
            val sh = parseShelves(o.optJSONArray("ashelves"))
            // кэш с одной витриной (без чартов) тоже годится: Главная поднимается с диска мгновенно
            if (hero.isEmpty() && topList.isEmpty() && sh.isEmpty()) return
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
            val cm = parseMixes(o.optJSONArray("cmixes"))
            val xm = parseMixes(o.optJSONArray("xmixes"))
            chartMixes.addAll(cm)
            extraMixes.addAll(xm)
            val am = parseMixes(o.optJSONArray("amixes"))
            appleMixes.addAll(am)
            appleFresh = am.filter { it.kind == "new" }.flatMap { it.tracks.take(25) }
            am.forEach { register(it.tracks) }
            shelves.addAll(sh)
            sh.forEach { register(it.tracks) }
            newAlbums.addAll(parseAlbums(o.optJSONArray("albums")))
            cm.forEach { register(it.tracks) }
            xm.forEach { register(it.tracks) }
            mixRev++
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
            // кэш без Хитов Казахстана и без витрины считается устаревшим: список загрузится заново
            cachedAt = if (kz.isEmpty() && shelves.isEmpty()) 0L else o.optLong("cachedAt")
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
        private const val CACHE_VERSION = 6
        private const val ARTIST_LIMIT = 50
        private const val ARTIST_WEAK = 10
        private const val RELATED_LIMIT = 20
        private const val KZ_LIMIT = 30
        private const val KEY_GENRES = 5
        private const val TOP_LIMIT = 50
        private const val NEW_ALBUMS = 14
        private const val ALBUM_CARDS = 16
        private const val MIX_TOP = 100
        private const val MIX_WORLD_POOL = 150
        private const val MIX_CARD = 50
        private const val MIX_MIN = 5

        /** Сколько крупных баннеров в «Хиты сейчас» (HeroRow) при полном наборе подборок. */
        private const val HERO_MAX = 6

        /** Витрина Apple Music kz: минимум карточек, чтобы не добавлять прежний набор; число разделов; карточек на раздел; параллельных запросов. */
        private const val SHELF_MAX = 30
        private const val SHELF_ITEMS_MAX = 120
        private const val SHOW_PARALLEL = 6
        private const val SEARCH_URL = "https://music.apple.com/kz/search?l=ru"
        private const val WEB_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        private const val MIX_GENRE_FETCH = 100
        private const val MIX_CACHE_LIMIT = 150
        private const val ARTIST_RESULTS = 8
        private const val ALBUM_RESULTS = 12
        private const val TRACK_RESULTS = 40
        private const val AM_FIND_TTL = 7L * 24 * 3_600_000L
        private const val ALBUM_VIDEO_MAX = 8
        const val CACHE_TTL = 3_600_000L
        private const val RETRY_GAP = 60_000L
        private const val CACHE_ROW_LIMIT = 60
    }
}
