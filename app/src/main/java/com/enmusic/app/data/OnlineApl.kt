package com.enmusic.app.data

import androidx.media3.common.MediaItem
import com.enmusic.app.player.OnlineStreams
import java.net.URLEncoder
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Открытые каталоги без ключей: Apple Music RSS, iTunes Search/Lookup API и Deezer Public API.
 * Все функции блокирующие, вызывать из Dispatchers.IO. Сетевые ошибки пробрасываются наружу.
 */
object OnlineApi {
    const val SCHEME = "enmusic-online"

    private const val APPLE = "https://rss.marketingtools.apple.com/api/v2"
    private const val DZ = "https://api.deezer.com"
    private const val IT = "https://itunes.apple.com"

    // Латиноамериканская музыка из мировых чартов не нужна: отсекаем по жанру Apple и по известным исполнителям.
    private val LATIN_GENRE = listOf(
        "latin", "latino", "urbano", "reggaeton", "mexican", "mexicana", "salsa", "bachata",
        "cumbia", "tropical", "banda", "corrido", "regional", "brazilian", "sertanejo"
    )
    private val LATIN_ARTISTS = setOf(
        "bad bunny", "peso pluma", "karol g", "feid", "anuel aa", "j balvin", "ozuna", "maluma",
        "rauw alejandro", "fuerza regida", "grupo frontera", "junior h", "natanael cano",
        "eslabon armado", "xavi", "yng lvcas", "tito double p", "gabito ballesteros", "myke towers",
        "quevedo", "bizarrap", "young miko", "ivan cornejo", "luis r conriquez", "danny ocean"
    )
    private val LATIN_DZ_IDS = setOf(122L, 197L, 1195L, 75L)

    fun isLatin(t: Track): Boolean {
        val a = t.artist.lowercase()
        if (LATIN_ARTISTS.any { a == it || a.startsWith("$it,") || a.startsWith("$it &") || a.contains(", $it") || a.contains("& $it") }) return true
        val g = t.genre.lowercase()
        return g.isNotEmpty() && LATIN_GENRE.any { g.contains(it) }
    }

    // ---------- модели ----------

    class Page(val tracks: List<Track>, val total: Int)

    class Genre(val id: Long, val name: String)

    class ArtistRef(val id: Long, val name: String, val fans: Long = 0L)

    /**
     * Исполнитель. dzId: id в Deezer, itId: artistId в iTunes (0, если в этом каталоге не найден).
     * Одноимённые артисты («Tenka» и «Tenka.») всегда имеют разные id и разные key.
     */
    class Artist(
        val dzId: Long,
        val itId: Long,
        val name: String,
        val cover: String,
        val fans: Long = 0L,
        val genre: String = ""
    ) {
        val key: String get() = artistKey(dzId, itId)

        fun withCover(c: String): Artist = Artist(dzId, itId, name, c, fans, genre)
    }

    /** Альбом, сингл или EP. id: «dz:123» (Deezer) или «am:456» (iTunes). kind: album, single, ep. */
    class Album(
        val id: String,
        val title: String,
        val artist: String,
        val dzArtistId: Long,
        val itArtistId: Long,
        val cover: String,
        val releaseDate: String,
        val trackCount: Int,
        val kind: String,
        val explicit: Boolean
    ) {
        val year: Int get() = yearOf(releaseDate)
        val dz: Boolean get() = id.startsWith("dz:")
        val rawId: Long get() = id.substringAfter(':').toLongOrNull() ?: 0L

        fun withInfo(date: String, count: Int): Album =
            Album(id, title, artist, dzArtistId, itArtistId, cover, date, if (count > 0) count else trackCount, kind, explicit)
    }

    class SearchResult(val artists: List<Artist>, val albums: List<Album>, val tracks: List<Track>)

    fun artistKey(dzId: Long, itId: Long): String = "dz$dzId|it$itId"

    // ---------- общее: сеть ----------

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    /** GET через OkHttp (OnlineStreams.http): редиректы Apple RSS и Deezer обрабатываются клиентом. null: не 2xx. */
    private fun httpOk(url: String): String? {
        val rq = okhttp3.Request.Builder()
            .url(url)
            .header("User-Agent", "ENmusic/1.0 (Android)")
            .build()
        OnlineStreams.http.newCall(rq).execute().use { r ->
            if (!r.isSuccessful) return null
            return r.body?.string()
        }
    }

    // Deezer пускает около 50 запросов за 5 секунд: старты запросов разносятся на ~110 мс.
    private val dzGate = Any()
    private var dzNext = 0L
    private const val DZ_GAP = 110L

    private fun dzWait() {
        val wait = synchronized(dzGate) {
            val now = System.currentTimeMillis()
            val start = if (now > dzNext) now else dzNext
            dzNext = start + DZ_GAP
            start - now
        }
        if (wait > 0L) Thread.sleep(wait)
    }

    private fun json(url: String): JSONObject? {
        val isDz = url.startsWith(DZ)
        var attempt = 0
        while (true) {
            if (isDz) dzWait()
            val body = httpOk(url) ?: return null
            val o = try {
                JSONObject(body)
            } catch (e: JSONException) {
                return null
            }
            val err = o.optJSONObject("error")
            if (err != null) {
                // код 4: превышена квота Deezer, один-два повтора через паузу
                if (isDz && err.optInt("code") == 4 && attempt < 2) {
                    attempt++
                    Thread.sleep(1200L)
                    continue
                }
                return null
            }
            if (o.has("error")) return null
            return o
        }
    }

    private fun rowsOf(o: JSONObject?, key: String): List<JSONObject> {
        val arr = o?.optJSONArray(key) ?: return emptyList()
        val out = ArrayList<JSONObject>(arr.length())
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(it) }
        return out
    }

    private val IT_COUNTRIES = listOf("us", "kz", "ru")

    /** iTunes: пробует витрины по очереди, пока не будет непустого ответа. */
    private fun <T> itTry(f: (String) -> List<T>): List<T> {
        for (c in IT_COUNTRIES) {
            val r = f(c)
            if (r.isNotEmpty()) return r
        }
        return emptyList()
    }

    // ---------- общее: обложки, даты, имена ----------

    private val sizeRx = Regex("/\\d+x\\d+bb")

    /** Квадратная обложка iTunes 600x600. */
    fun sq600(url: String): String = if (url.isEmpty()) "" else url.replace(sizeRx, "/600x600bb")

    /** Хеши «пустой» картинки Deezer: по ним отдаётся серый силуэт, а не фото исполнителя или обложка. */
    private val blankImgHashes = listOf(
        "d41d8cd98f00b204e9800998ecf8427e",
        "00000000000000000000000000000000"
    )

    private fun validImg(u: String): Boolean =
        u.isNotEmpty() && !u.contains("/cover//") && !u.contains("/artist//") && !u.contains("/misc//") &&
            blankImgHashes.none { u.contains(it, ignoreCase = true) }

    /** Квадратная обложка альбома Deezer: cover_xl (1000x1000), затем cover_big. */
    private fun dzCover(o: JSONObject?): String {
        if (o == null) return ""
        for (k in listOf("cover_xl", "cover_big", "cover_medium")) {
            val u = o.optString(k)
            if (validImg(u)) return u
        }
        return ""
    }

    private fun dzPicture(o: JSONObject?): String {
        if (o == null) return ""
        for (k in listOf("picture_xl", "picture_big", "picture_medium")) {
            val u = o.optString(k)
            if (validImg(u)) return u
        }
        return ""
    }

    /** «2023-05-12T07:00:00Z» -> «2023-05-12»; пустая строка, если даты нет. */
    fun normDate(s: String): String {
        val d = s.trim().take(10)
        if (d.length < 4) return ""
        val y = d.take(4).toIntOrNull() ?: return ""
        return if (y < 1900) "" else d
    }

    fun yearOf(date: String): Int = if (date.length >= 4) date.take(4).toIntOrNull() ?: 0 else 0

    fun currentYear(): Int = Calendar.getInstance().get(Calendar.YEAR)

    // Даты релизов и iTunes-артисты треков: Track не меняется, данные лежат в этих таблицах.
    private val releaseById = ConcurrentHashMap<String, String>()
    private val albumOfTrack = ConcurrentHashMap<String, Long>()
    private val albumDate = ConcurrentHashMap<Long, String>()
    private val itArtistOfTrack = ConcurrentHashMap<String, Long>()

    /** Полная дата релиза трека («2025-11-21») или пустая строка. */
    fun releaseDate(trackId: String): String {
        releaseById[trackId]?.let { return it }
        val a = albumOfTrack[trackId] ?: return ""
        return albumDate[a].orEmpty()
    }

    fun releaseYear(trackId: String): Int = yearOf(releaseDate(trackId))

    fun rememberRelease(trackId: String, date: String) {
        val d = normDate(date)
        if (d.isNotEmpty()) releaseById[trackId] = d
    }

    /** artistId трека в iTunes (Track.artistId хранит только id Deezer). */
    fun itArtistOf(trackId: String): Long = itArtistOfTrack[trackId] ?: 0L

    fun rememberItArtist(trackId: String, itId: Long) {
        if (itId != 0L) itArtistOfTrack[trackId] = itId
    }

    private val spaces = Regex("\\s+")

    /** Имя без нормализации знаков: «Tenka.» и «Tenka» остаются разными. */
    fun rawName(s: String): String = s.trim().lowercase().replace(spaces, " ")

    private val nonWord = Regex("[^\\p{L}\\p{N}]+")

    fun normName(s: String): String = s.lowercase().replace(nonWord, " ").trim()

    private fun nameScore(q: String, name: String): Int {
        if (rawName(q) == rawName(name)) return 3
        val nq = normName(q)
        val nn = normName(name)
        if (nq.isNotEmpty() && nq == nn) return 2
        if (nq.isNotEmpty() && nn.startsWith(nq)) return 1
        return 0
    }

    /** Доля слов запроса, найденных в полях (0.0 .. 1.0). */
    fun relevance(q: String, vararg fields: String): Double {
        val tokens = normName(q).split(' ').filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return 1.0
        val hay = " " + normName(fields.joinToString(" ")) + " "
        return tokens.count { hay.contains(it) }.toDouble() / tokens.size
    }

    /** URI, по которому плеер сам найдёт полный поток: PlaybackService разбирает его в OnlineResolver. */
    fun streamUri(id: String, artist: String, title: String, durSec: Int, preview: String): String =
        "$SCHEME://t?id=${enc(id)}&a=${enc(artist)}&t=${enc(title)}&d=$durSec&pv=${enc(preview)}"

    private fun make(
        id: String,
        title: String,
        artist: String,
        genre: String,
        cover: String,
        durMs: Long,
        preview: String,
        artistId: Long,
        explicit: Boolean,
        release: String = "",
        itArtist: Long = 0L
    ): Track {
        rememberRelease(id, release)
        rememberItArtist(id, itArtist)
        return Track(
            id = id,
            uri = streamUri(id, artist, title, (durMs / 1000L).toInt(), preview),
            fname = "",
            title = title,
            artist = artist,
            genre = genre,
            lib = false,
            exp = explicit,
            online = true,
            cover = cover,
            dur = durMs,
            preview = preview,
            artistId = artistId
        )
    }

    /** Восстанавливает онлайн-трек из элемента очереди плеера (если приложение пересоздалось, а плеер играет). */
    fun fromItem(item: MediaItem): Track? {
        val u = item.localConfiguration?.uri ?: return null
        if (u.scheme != SCHEME) return null
        val id = u.getQueryParameter("id") ?: return null
        val artist = u.getQueryParameter("a").orEmpty()
        val title = u.getQueryParameter("t").orEmpty()
        val dur = (u.getQueryParameter("d")?.toLongOrNull() ?: 0L) * 1000L
        val pv = u.getQueryParameter("pv").orEmpty()
        val cover = item.mediaMetadata.artworkUri?.toString().orEmpty()
        return make(id, title, artist, "", cover, dur, pv, 0L, false)
    }

    // ---------- Apple Music RSS ----------

    /** Хиты витрины Apple Music: country = kz, ru, us ... Латиноамериканские треки пропускаются. Даты релизов сохраняются. */
    fun appleSongs(limit: Int, country: String = "kz"): List<Track> {
        val n = if (limit <= 10) 10 else if (limit <= 25) 25 else if (limit <= 50) 50 else 100
        val o = json("$APPLE/$country/music/most-played/$n/songs.json") ?: return emptyList()
        val arr = o.optJSONObject("feed")?.optJSONArray("results") ?: return emptyList()
        val out = ArrayList<Track>()
        for (i in 0 until arr.length()) {
            val r = arr.optJSONObject(i) ?: continue
            val id = r.optString("id")
            val title = r.optString("name")
            val artist = r.optString("artistName")
            if (id.isEmpty() || title.isEmpty() || artist.isEmpty()) continue
            val art = sq600(r.optString("artworkUrl100"))
            val gs = r.optJSONArray("genres")
            val names = (0 until (gs?.length() ?: 0)).map { k -> gs?.optJSONObject(k)?.optString("name").orEmpty() }
            val g = names.firstOrNull { !it.equals("Music", true) }.orEmpty()
            if (names.any { n0 -> LATIN_GENRE.any { n0.lowercase().contains(it) } }) continue
            out.add(
                make(
                    id = "am:$id",
                    title = title,
                    artist = artist,
                    genre = g,
                    cover = art,
                    durMs = 0L,
                    preview = "",
                    artistId = 0L,
                    explicit = r.optString("contentAdvisoryRating").startsWith("expl", true),
                    release = r.optString("releaseDate")
                )
            )
        }
        return out.filter { !isLatin(it) }.take(limit)
    }

    // ---------- Apple Music web API (amp-api) ----------

    /** Обложка из artwork.url шаблона «.../{w}x{h}bb.jpg»: квадрат size x size. */
    fun appleArt(art: JSONObject?, size: Int = 600): String {
        val u = art?.optString("url").orEmpty()
        if (u.isEmpty()) return ""
        return sq600(
            u.replace("{w}", size.toString()).replace("{h}", size.toString()).replace("{c}", "bb").replace("{f}", "jpg")
        )
    }

    /** Песня из data[] ответа amp-api (type = songs). Латиноамериканские жанры и исполнители пропускаются. */
    fun appleWebTrack(o: JSONObject): Track? {
        if (o.optString("type") != "songs") return null
        val a = o.optJSONObject("attributes") ?: return null
        val id = o.optString("id")
        val title = a.optString("name")
        val artist = a.optString("artistName")
        if (id.isEmpty() || title.isEmpty() || artist.isEmpty()) return null
        val gs = a.optJSONArray("genreNames")
        val names = (0 until (gs?.length() ?: 0)).map { k -> gs?.optString(k).orEmpty() }
        if (names.any { n0 -> LATIN_GENRE.any { n0.lowercase().contains(it) } }) return null
        val pv = a.optJSONArray("previews")?.optJSONObject(0)?.optString("url").orEmpty()
        val t = make(
            id = "am:$id",
            title = title,
            artist = artist,
            genre = names.firstOrNull { it.isNotEmpty() && !it.equals("Music", true) }.orEmpty(),
            cover = appleArt(a.optJSONObject("artwork")),
            durMs = a.optLong("durationInMillis", 0L),
            preview = pv,
            artistId = 0L,
            explicit = a.optString("contentRating").equals("explicit", true),
            release = a.optString("releaseDate")
        )
        return if (isLatin(t)) null else t
    }

    // ---------- витрина music.apple.com/kz/new (editorial/kz/groupings?name=new) ----------

    /** Ссылка на плейлист, альбом или песню из полки. type: playlists | albums | songs. attrs: attributes редакционной карточки (там может лежать editorialVideo). */
    class ShowRef(val type: String, val id: String, val attrs: JSONObject?)

    /** Полка витрины в порядке страницы. title пустой у верхней карусели без заголовка. */
    class ShowShelf(val title: String, val items: List<ShowRef>)

    /** Типы, которые в ленту не попадают: радио, радиошоу, эпизоды, подкасты, артисты и прочее, кроме плейлистов, альбомов и песен. */
    private val SHOW_SKIP_TYPES = setOf(
        "stations", "radio-shows", "shows", "episodes", "podcasts", "podcast-episodes", "apple-curators",
        "curators", "artists", "music-videos", "uploaded-videos", "radio", "radio-episodes"
    )

    private fun isRadioShowTitle(t: String): Boolean {
        val n = normName(t)
        return n.contains("радиошоу") || n.contains("радио шоу") || n.contains("radio show")
    }

    private fun isPodcastTitle(t: String): Boolean {
        val n = normName(t)
        return n.contains("подкаст") || n.contains("podcast") || n.contains("эпизод") || n.contains("episode")
    }

    private class ShelfBuf(val title: String) {
        val items = ArrayList<ShowRef>()
    }

    /**
     * Разбирает ответ editorial/{sf}/groupings?name=new в порядке страницы: полки сверху вниз, в каждой плейлисты, альбомы и песни.
     * Разбор терпимый к форме ответа: берутся relationships tabs / children / contents / items, а «тонкие» ссылки
     * (только type и id) достраиваются из resources. Как только встречается полка «Новые выпуски радиошоу», разбор
     * останавливается; радио, радиошоу, эпизоды и подкасты пропускаются. Пустой список: форма ответа не распознана.
     */
    fun appleShowcase(root: JSONObject): List<ShowShelf> {
        val res = root.optJSONObject("resources")
        val shelves = LinkedHashMap<String, ShelfBuf>()
        val seen = HashSet<String>()
        var stop = false

        fun full(o: JSONObject): JSONObject {
            if (o.has("attributes")) return o
            return res?.optJSONObject(o.optString("type"))?.optJSONObject(o.optString("id")) ?: o
        }

        fun titleOf(a: JSONObject?): String {
            if (a == null) return ""
            for (k in listOf("name", "title", "designTitle", "displayName")) {
                val v = a.optString(k).trim()
                if (v.isNotEmpty()) return v
            }
            return ""
        }

        fun children(o: JSONObject): List<JSONObject> {
            val rel = o.optJSONObject("relationships") ?: return emptyList()
            val list = ArrayList<JSONObject>()
            for (k in listOf("tabs", "children", "contents", "items")) {
                val arr = rel.optJSONObject(k)?.optJSONArray("data") ?: continue
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { list.add(it) }
            }
            return list
        }

        fun visit(node: JSONObject, section: String, key: String, hint: JSONObject?, depth: Int) {
            if (stop || depth > 9) return
            val o = full(node)
            val type = o.optString("type").ifEmpty { node.optString("type") }
            if (type in SHOW_SKIP_TYPES) return
            val a = o.optJSONObject("attributes")
            if (type == "playlists" || type == "albums" || type == "songs") {
                val id = o.optString("id").ifEmpty { node.optString("id") }
                if (id.isEmpty() || id.startsWith("l.") || id.startsWith("i.")) return
                if (!seen.add("$type|$id")) return
                shelves.getOrPut(key) { ShelfBuf(section) }.items.add(ShowRef(type, id, hint))
                return
            }
            val kids = children(o)
            var sec = section
            var k = key
            var h = hint
            val t = if (type == "editorial-items") "" else titleOf(a)
            if (t.isNotEmpty() && kids.isNotEmpty()) {
                if (isRadioShowTitle(t)) {
                    stop = true
                    return
                }
                if (isPodcastTitle(t)) return
                sec = t
                k = "$key>$t"
            }
            if (type == "editorial-items" && a != null) h = a
            for (c in kids) visit(c, sec, k, h, depth + 1)
        }

        val data = root.optJSONArray("data") ?: return emptyList()
        for (i in 0 until data.length()) data.optJSONObject(i)?.let { visit(it, "", "", null, 0) }
        return shelves.values.map { ShowShelf(it.title, it.items) }
    }

    // ---------- витрина из HTML страницы music.apple.com/kz/new?l=ru ----------

    /** Ссылка на плейлист, альбом или песню внутри адреса страницы Apple Music: /kz/playlist/имя/pl.xxx, /kz/album/имя/123, ...?i=456 (песня). */
    private val SHOW_URL_RE = Regex("music\\.apple\\.com/[a-z]{2}/(playlist|album|song)/[^/\"?\\\\]*/(pl\\.[A-Za-z0-9]+|\\d+)(\\?i=(\\d+))?")

    /** Первая ссылка на плейлист, альбом или песню внутри объекта элемента полки. null: в элементе таких ссылок нет. */
    private fun showRefFromItem(item: JSONObject): ShowRef? {
        val m = SHOW_URL_RE.find(item.toString().replace("\\/", "/")) ?: return null
        val kind = m.groupValues[1]
        val id = m.groupValues[2]
        val song = m.groupValues.getOrNull(4).orEmpty()
        if (kind == "song") return ShowRef("songs", id, null)
        if (kind == "album" && song.isNotEmpty()) return ShowRef("songs", song, null)
        return ShowRef(if (kind == "album") "albums" else "playlists", id, null)
    }

    /** Заголовок секции из serialized-server-data: header.item.titleLink.title, header.item.title, header.title, title. */
    private fun htmlSectionTitle(sec: JSONObject): String {
        val header = sec.optJSONObject("header")
        val item = header?.optJSONObject("item")
        val cands = listOf(
            item?.optJSONObject("titleLink")?.optString("title"),
            item?.optString("title"),
            header?.optJSONObject("titleLink")?.optString("title"),
            header?.optString("title"),
            sec.optString("title")
        )
        for (c in cands) {
            val v = c?.trim().orEmpty()
            if (v.isNotEmpty() && v != "null") return v
        }
        return ""
    }

    /**
     * Разбирает JSON из <script type="application/json" id="serialized-server-data"> страницы music.apple.com/kz/new?l=ru.
     * Секции ищутся по форме (объект с непустым массивом items), в каждом элементе берётся первая ссылка на плейлист,
     * альбом или песню. Как только встречается секция «Новые выпуски радиошоу», разбор останавливается; радио, радиошоу
     * и подкасты пропускаются. Результат того же вида, что у appleShowcase. Пустой список: форма не распознана.
     */
    fun appleShowcaseHtml(root: Any?): List<ShowShelf> {
        val out = ArrayList<ShowShelf>()
        val seen = HashSet<String>()
        var stop = false

        fun walk(x: Any?, depth: Int) {
            if (stop || depth > 14 || x == null) return
            if (x is JSONArray) {
                for (i in 0 until x.length()) walk(x.opt(i), depth + 1)
                return
            }
            if (x !is JSONObject) return
            val items = x.optJSONArray("items")
            if (items != null && items.length() > 0 && items.optJSONObject(0) != null) {
                val title = htmlSectionTitle(x)
                if (title.isNotEmpty() && isRadioShowTitle(title)) {
                    stop = true
                    return
                }
                if (title.isNotEmpty() && isPodcastTitle(title)) return
                val refs = ArrayList<ShowRef>()
                for (i in 0 until items.length()) {
                    val it = items.optJSONObject(i) ?: continue
                    val r = showRefFromItem(it) ?: continue
                    if (r.id.startsWith("l.") || r.id.startsWith("i.")) continue
                    if (seen.add(r.type + "|" + r.id)) refs.add(r)
                }
                if (refs.isNotEmpty()) {
                    out.add(ShowShelf(title, refs))
                    return
                }
            }
            val ks = x.keys()
            while (ks.hasNext()) {
                val k = ks.next()
                walk(x.opt(k), depth + 1)
                if (stop) return
            }
        }

        walk(root, 0)
        return out
    }

    /** Достаёт JSON из HTML страницы: содержимое <script type="application/json" id="serialized-server-data">. null: блока нет или JSON не разобрался. */
    fun serializedServerData(html: String): Any? {
        val m = Regex("<script[^>]*id=\"serialized-server-data\"[^>]*>(.*?)</script>", RegexOption.DOT_MATCHES_ALL).find(html) ?: return null
        val raw = m.groupValues[1].trim()
        return try {
            if (raw.startsWith("[")) JSONArray(raw) else JSONObject(raw)
        } catch (e: JSONException) {
            null
        }
    }

    // ---------- Deezer: треки ----------

    private fun dzTrack(
        o: JSONObject,
        genre: String = "",
        cover0: String = "",
        release: String = "",
        albumId0: Long = 0L
    ): Track? {
        val id = o.optLong("id", 0L)
        val title = o.optString("title")
        val ar = o.optJSONObject("artist")
        val artist = ar?.optString("name").orEmpty()
        if (id == 0L || title.isEmpty() || artist.isEmpty()) return null
        val al = o.optJSONObject("album")
        val cover = cover0.ifEmpty { dzCover(al) }
        val albumId = (al?.optLong("id", 0L) ?: 0L).let { if (it != 0L) it else albumId0 }
        val tid = "dz:$id"
        if (albumId != 0L) albumOfTrack[tid] = albumId
        return make(
            id = tid,
            title = title,
            artist = artist,
            genre = genre,
            cover = cover,
            durMs = o.optLong("duration", 0L) * 1000L,
            preview = o.optString("preview"),
            artistId = ar?.optLong("id", 0L) ?: 0L,
            explicit = o.optBoolean("explicit_lyrics"),
            release = release.ifEmpty { o.optString("release_date") }
        )
    }

    private fun dzTracks(arr: JSONArray?, genre: String = ""): List<Track> {
        if (arr == null) return emptyList()
        val out = ArrayList<Track>()
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i)?.let { dzTrack(it, genre) } ?: continue
            out.add(t)
        }
        return out
    }

    private fun page(url: String, genre: String = ""): Page {
        val o = json(url) ?: return Page(emptyList(), 0)
        return Page(dzTracks(o.optJSONArray("data"), genre), o.optInt("total", 0))
    }

    /** Общий чарт Deezer: /chart/0/tracks. */
    fun deezerChart(limit: Int, index: Int = 0): Page {
        val p = page("$DZ/chart/0/tracks?limit=$limit&index=$index")
        return Page(p.tracks.filter { !isLatin(it) }, p.total)
    }

    /** Поиск треков в Deezer: /search?q=.. */
    fun deezerSearch(q: String, limit: Int, index: Int = 0): Page =
        page("$DZ/search?q=${enc(q)}&limit=$limit&index=$index")

    /** Поиск в YouTube Music (NewPipeExtractor): только как запасной вариант для артистов, которых нет в каталогах. */
    fun youtubeSearch(q: String, limit: Int): List<Track> =
        OnlineStreams.searchSongs(q, limit).map { h ->
            make(
                id = "yt:${h.videoId}",
                title = h.title,
                artist = h.artist,
                genre = "",
                cover = h.thumb,
                durMs = h.durSec * 1000L,
                preview = "",
                artistId = 0L,
                explicit = false
            )
        }

    /** Настоящие жанры Deezer: /genre (без «Все»). */
    fun deezerGenres(): List<Genre> {
        val o = json("$DZ/genre") ?: return emptyList()
        val out = ArrayList<Genre>()
        for (g in rowsOf(o, "data")) {
            val id = g.optLong("id", 0L)
            val name = g.optString("name")
            val nl = name.lowercase()
            val latin = id in LATIN_DZ_IDS || LATIN_GENRE.any { nl.contains(it) }
            if (id != 0L && name.isNotEmpty() && !latin) out.add(Genre(id, name))
        }
        return out
    }

    /** Чарт жанра: /chart/{genreId}/tracks?limit=..&index=.. */
    fun deezerGenreChart(genre: Genre, limit: Int, index: Int): Page =
        page("$DZ/chart/${genre.id}/tracks?limit=$limit&index=$index", genre.name)

    // ---------- Deezer: исполнители ----------

    private fun dzArtist(a: JSONObject): Artist? {
        val id = a.optLong("id", 0L)
        val name = a.optString("name")
        if (id == 0L || name.isEmpty()) return null
        return Artist(id, 0L, name, dzPicture(a), a.optLong("nb_fan", 0L))
    }

    /** Id исполнителя Deezer только при точном совпадении имени (без «Grupo Tenka» вместо «Tenka»). 0: не найден. */
    fun deezerArtistId(name: String): Long = deezerArtistExact(name)?.id ?: 0L

    /** Поиск исполнителя: /search/artist?q=.. (до 5 вариантов). */
    fun deezerArtistSearch(name: String, limit: Int = 5): List<ArtistRef> =
        deezerSearchArtists(name, limit).map { ArtistRef(it.dzId, it.name, it.fans) }

    /** Исполнители Deezer с фото (picture_xl). */
    fun deezerSearchArtists(q: String, limit: Int): List<Artist> {
        val o = json("$DZ/search/artist?q=${enc(q)}&limit=$limit") ?: return emptyList()
        return rowsOf(o, "data").mapNotNull { dzArtist(it) }
    }

    /** Карточка исполнителя по id: /artist/{id}. */
    fun deezerArtistInfo(id: Long): Artist? {
        val o = json("$DZ/artist/$id") ?: return null
        return dzArtist(o)
    }

    /** Похожие исполнители: /artist/{id}/related (без id самого артиста). */
    fun deezerRelatedArtists(artistId: Long, limit: Int): List<Artist> {
        val o = json("$DZ/artist/$artistId/related?limit=$limit") ?: return emptyList()
        return rowsOf(o, "data").mapNotNull { dzArtist(it) }.filter { it.dzId != artistId }
    }

    /** Похожие артисты (только id): /artist/{id}/related */
    fun deezerRelated(artistId: Long, limit: Int): List<ArtistRef> =
        deezerRelatedArtists(artistId, limit).map { ArtistRef(it.dzId, it.name) }

    /** Топ-треки исполнителя строго по его id: /artist/{id}/top */
    fun deezerArtistTop(artistId: Long, limit: Int): List<Track> {
        val o = json("$DZ/artist/$artistId/top?limit=$limit") ?: return emptyList()
        return dzTracks(o.optJSONArray("data"))
    }

    // ---------- Deezer: ритм и жанр для рекомендаций ----------

    /** Данные трека для подбора похожих: bpm (0, если Deezer не знает), gain (0, если нет), исполнитель, альбом, рейтинг. */
    class TrackMeta(
        val trackId: Long,
        val bpm: Double,
        val gain: Double,
        val artistId: Long,
        val albumId: Long,
        val rank: Long
    )

    private val metaCache = ConcurrentHashMap<Long, TrackMeta>()
    private val albumGenreCache = ConcurrentHashMap<Long, List<Long>>()

    /** Карточка трека: /track/{id} (bpm, gain, artist.id, album.id, rank). Результат кэшируется. */
    fun deezerTrackMeta(trackId: Long): TrackMeta? {
        metaCache[trackId]?.let { return it }
        val o = json("$DZ/track/$trackId") ?: return null
        val m = TrackMeta(
            trackId = trackId,
            bpm = o.optDouble("bpm", 0.0),
            gain = o.optDouble("gain", 0.0),
            artistId = o.optJSONObject("artist")?.optLong("id", 0L) ?: 0L,
            albumId = o.optJSONObject("album")?.optLong("id", 0L) ?: 0L,
            rank = o.optLong("rank", 0L)
        )
        metaCache[trackId] = m
        return m
    }

    /** Id жанров альбома: /album/{id} (genre_id и genres.data). Пустой список, если жанр неизвестен. */
    fun deezerAlbumGenres(albumId: Long): List<Long> {
        albumGenreCache[albumId]?.let { return it }
        val o = json("$DZ/album/$albumId") ?: return emptyList()
        val ids = LinkedHashSet<Long>()
        val main = o.optLong("genre_id", -1L)
        if (main > 0L) ids.add(main)
        rowsOf(o.optJSONObject("genres"), "data").forEach { g ->
            val gid = g.optLong("id", 0L)
            if (gid > 0L) ids.add(gid)
        }
        val out = ids.toList()
        albumGenreCache[albumId] = out
        return out
    }

    /** Id трека Deezer по исполнителю и названию (для треков не из Deezer). 0: не найден. */
    fun deezerFindTrackId(artist: String, title: String): Long {
        val a = primaryArtist(artist)
        val strict = deezerSearch("artist:\"$a\" track:\"${cleanName(title)}\"", 5).tracks
            .firstOrNull { artistMatches(it.artist, a) }
        val found = strict ?: deezerSearch("$a ${cleanName(title)}", 5).tracks.firstOrNull { artistMatches(it.artist, a) }
        return found?.id?.removePrefix("dz:")?.toLongOrNull() ?: 0L
    }

    /** Треки последних альбомов исполнителя: /artist/{id}/albums, затем /album/{id}/tracks (свежие релизы первыми). */
    fun deezerArtistRecentAlbumTracks(artistId: Long, albumLimit: Int, trackLimit: Int): List<Track> {
        val o = json("$DZ/artist/$artistId/albums?limit=12") ?: return emptyList()
        val rows = rowsOf(o, "data").sortedByDescending { it.optString("release_date") }.take(albumLimit)
        val out = ArrayList<Track>()
        for (r in rows) {
            val aid = r.optLong("id", 0L)
            if (aid == 0L) continue
            out.addAll(deezerAlbumTracks(aid, dzCover(r), r.optString("release_date"), trackLimit))
        }
        return out
    }

    /** Точный исполнитель Deezer: полное совпадение имени, при равенстве предпочтение дословному («Tenka.» не равно «Tenka»), затем популярность. */
    fun deezerFindArtist(name: String): Artist? {
        for (q in listOf(name.trim(), primaryArtist(name)).distinct()) {
            val w = normName(q)
            if (w.isEmpty()) continue
            val same = deezerSearchArtists(q, 10).filter { normName(it.name) == w }
            if (same.isEmpty()) continue
            val raw = rawName(q)
            val strict = same.filter { rawName(it.name) == raw }
            return (if (strict.isNotEmpty()) strict else same).maxByOrNull { it.fans }
        }
        return null
    }

    fun deezerArtistExact(name: String): ArtistRef? =
        deezerFindArtist(name)?.let { ArtistRef(it.dzId, it.name, it.fans) }

    // ---------- Deezer: альбомы ----------

    private fun dzAlbum(o: JSONObject, artistName: String = "", artistId: Long = 0L): Album? {
        val id = o.optLong("id", 0L)
        val title = o.optString("title")
        if (id == 0L || title.isEmpty()) return null
        val ar = o.optJSONObject("artist")
        val aid = (ar?.optLong("id", 0L) ?: 0L).let { if (it != 0L) it else artistId }
        val kind = when (o.optString("record_type").lowercase()) {
            "single" -> "single"
            "ep" -> "ep"
            else -> "album"
        }
        val date = normDate(o.optString("release_date"))
        if (date.isNotEmpty()) albumDate[id] = date
        return Album(
            id = "dz:$id",
            title = title,
            artist = ar?.optString("name").orEmpty().ifEmpty { artistName },
            dzArtistId = aid,
            itArtistId = 0L,
            cover = dzCover(o),
            releaseDate = date,
            trackCount = o.optInt("nb_tracks", 0),
            kind = kind,
            explicit = o.optBoolean("explicit_lyrics")
        )
    }

    /** Поиск альбомов: /search/album?q=.. (даты релиза в этой выдаче нет, см. deezerAlbumInfo). */
    fun deezerSearchAlbums(q: String, limit: Int): List<Album> {
        val o = json("$DZ/search/album?q=${enc(q)}&limit=$limit") ?: return emptyList()
        return rowsOf(o, "data").mapNotNull { dzAlbum(it) }
    }

    /** Полная карточка альбома (с датой выпуска): /album/{id}. */
    fun deezerAlbumInfo(albumId: Long): Album? {
        val o = json("$DZ/album/$albumId") ?: return null
        return dzAlbum(o)
    }

    /** Все релизы исполнителя строго по его id: /artist/{id}/albums (до 300 штук). */
    fun deezerArtistAlbums(artistId: Long, artistName: String): List<Album> {
        val out = ArrayList<Album>()
        var index = 0
        while (index < 300) {
            val o = json("$DZ/artist/$artistId/albums?limit=100&index=$index") ?: break
            val rows = rowsOf(o, "data")
            rows.forEach { r -> dzAlbum(r, artistName, artistId)?.let { out.add(it) } }
            if (rows.size < 100) break
            index += 100
        }
        return out
    }

    /** Треки альбома: /album/{id}/tracks. Обложка и дата берутся из альбома (в выдаче их нет). */
    fun deezerAlbumTracks(albumId: Long, cover: String, date: String, limit: Int = 200): List<Track> {
        val o = json("$DZ/album/$albumId/tracks?limit=$limit") ?: return emptyList()
        return rowsOf(o, "data").mapNotNull { dzTrack(it, "", cover, date, albumId) }
    }

    /** Свежие релизы Deezer (редакция): /editorial/0/releases. Альбомы без даты дозапрашиваются по /album/{id} (не больше 12). */
    fun deezerNewReleases(limit: Int): List<Album> {
        val o = json("$DZ/editorial/0/releases?limit=$limit") ?: return emptyList()
        val list = rowsOf(o, "data").mapNotNull { dzAlbum(it) }
        var left = 12
        return list.map { a ->
            if (a.releaseDate.isEmpty() && left > 0) {
                left--
                val full = try {
                    deezerAlbumInfo(a.rawId)
                } catch (e: Exception) {
                    null
                }
                if (full != null) a.withInfo(full.releaseDate, full.trackCount) else a
            } else a
        }
    }

    // ---------- iTunes ----------

    private fun itTrack(r: JSONObject): Track? {
        if (r.optString("wrapperType") != "track" || r.optString("kind") != "song") return null
        val id = r.optLong("trackId", 0L)
        val title = r.optString("trackName")
        val artist = r.optString("artistName")
        if (id == 0L || title.isEmpty() || artist.isEmpty()) return null
        return make(
            id = "am:$id",
            title = title,
            artist = artist,
            genre = r.optString("primaryGenreName"),
            cover = sq600(r.optString("artworkUrl100")),
            durMs = r.optLong("trackTimeMillis", 0L),
            preview = r.optString("previewUrl"),
            artistId = 0L,
            explicit = r.optString("trackExplicitness").equals("explicit", true),
            release = r.optString("releaseDate"),
            itArtist = r.optLong("artistId", 0L)
        )
    }

    private val albumSuffix = Regex("\\s+-\\s+(Single|EP)$", RegexOption.IGNORE_CASE)

    private fun itAlbum(r: JSONObject): Album? {
        if (r.optString("wrapperType") != "collection") return null
        val id = r.optLong("collectionId", 0L)
        val raw = r.optString("collectionName")
        if (id == 0L || raw.isEmpty()) return null
        val kind = when {
            raw.endsWith(" - Single", true) -> "single"
            raw.endsWith(" - EP", true) -> "ep"
            else -> "album"
        }
        return Album(
            id = "am:$id",
            title = raw.replace(albumSuffix, ""),
            artist = r.optString("artistName"),
            dzArtistId = 0L,
            itArtistId = r.optLong("artistId", 0L),
            cover = sq600(r.optString("artworkUrl100")),
            releaseDate = normDate(r.optString("releaseDate")),
            trackCount = r.optInt("trackCount", 0),
            kind = kind,
            explicit = r.optString("collectionExplicitness").equals("explicit", true)
        )
    }

    /** Исполнители iTunes: entity=musicArtist (фото в этой выдаче нет, см. itunesArtistCover). */
    fun itunesSearchArtists(q: String, limit: Int): List<Artist> = itTry { c ->
        val o = json("$IT/search?term=${enc(q)}&media=music&entity=musicArtist&limit=$limit&country=$c")
        rowsOf(o, "results").mapNotNull { r ->
            val id = r.optLong("artistId", 0L)
            val name = r.optString("artistName")
            if (id == 0L || name.isEmpty()) null else Artist(0L, id, name, "", 0L, r.optString("primaryGenreName"))
        }
    }

    /** Альбомы iTunes: entity=album, обложка 600x600. */
    fun itunesSearchAlbums(q: String, limit: Int): List<Album> = itTry { c ->
        val o = json("$IT/search?term=${enc(q)}&media=music&entity=album&limit=$limit&country=$c")
        rowsOf(o, "results").mapNotNull { itAlbum(it) }
    }

    /** Песни iTunes: entity=song. */
    fun itunesSearchSongs(q: String, limit: Int): List<Track> = itTry { c ->
        val o = json("$IT/search?term=${enc(q)}&media=music&entity=song&limit=$limit&country=$c")
        rowsOf(o, "results").mapNotNull { itTrack(it) }
    }

    /** Песни исполнителя строго по его artistId: lookup?id=..&entity=song. */
    fun itunesArtistSongsById(itId: Long, limit: Int): List<Track> = itTry { c ->
        val o = json("$IT/lookup?id=$itId&entity=song&limit=$limit&country=$c")
        rowsOf(o, "results").filter { it.optLong("artistId", 0L) == itId }.mapNotNull { itTrack(it) }
    }

    /** Все релизы исполнителя строго по его artistId: lookup?id=..&entity=album. */
    fun itunesArtistAlbums(itId: Long): List<Album> = itTry { c ->
        val o = json("$IT/lookup?id=$itId&entity=album&limit=200&country=$c")
        rowsOf(o, "results").mapNotNull { itAlbum(it) }
    }

    /** Треки альбома iTunes по порядку: lookup?id=..&entity=song. */
    fun itunesAlbumTracks(collectionId: Long): List<Track> {
        val rows = itTry { c ->
            val o = json("$IT/lookup?id=$collectionId&entity=song&limit=200&country=$c")
            rowsOf(o, "results").filter { it.optString("wrapperType") == "track" }
        }
        return rows
            .sortedWith(compareBy<JSONObject> { it.optInt("discNumber", 1) }.thenBy { it.optInt("trackNumber", 0) })
            .mapNotNull { itTrack(it) }
    }

    /** Имя исполнителя iTunes по artistId. */
    fun itunesArtistName(itId: Long): String {
        val rows = itTry { c -> rowsOf(json("$IT/lookup?id=$itId&country=$c"), "results") }
        return rows.firstOrNull()?.optString("artistName").orEmpty()
    }

    /** Исполнитель iTunes только при дословном совпадении имени («Tenka» не подменяется на «Tenka.»). */
    fun itunesFindArtist(name: String): Artist? {
        val raw = rawName(name)
        if (raw.isEmpty()) return null
        return itunesSearchArtists(name.trim(), 10).firstOrNull { rawName(it.name) == raw }
    }

    /** Обложка для исполнителя без фото: обложка его первого релиза в iTunes (600x600). */
    fun itunesArtistCover(itId: Long): String {
        val rows = itTry { c -> rowsOf(json("$IT/lookup?id=$itId&entity=album&limit=1&country=$c"), "results") }
        return rows.firstNotNullOfOrNull { r -> sq600(r.optString("artworkUrl100")).ifEmpty { null } }.orEmpty()
    }

    /** Песни исполнителя из iTunes Search API; остаются только строки, где исполнитель совпал по имени точно. */
    fun itunesArtistSongs(name: String, limit: Int, country: String = "us"): List<Track> {
        val who = primaryArtist(name)
        val url = "$IT/search?term=${enc(who)}&media=music&entity=song&attribute=artistTerm" +
            "&limit=$limit&country=$country"
        val o = json(url) ?: return emptyList()
        return rowsOf(o, "results").mapNotNull { itTrack(it) }.filter { artistMatches(it.artist, name) }
    }

    // ---------- артист: определение id ----------

    /**
     * Приводит артиста к паре (Deezer id, iTunes artistId). Известные id принимаются как есть, недостающий
     * ищется по дословному совпадению имени. Оба 0: артиста нет в каталогах.
     */
    fun resolveArtist(dzId: Long, itId: Long, name: String): Artist {
        var dz = dzId
        var itn = itId
        var nm = name.trim()
        var cover = ""
        var fans = 0L
        var genre = ""
        if (dz != 0L) {
            val info = try {
                deezerArtistInfo(dz)
            } catch (e: Exception) {
                null
            }
            if (info != null) {
                nm = info.name
                cover = info.cover
                fans = info.fans
            }
        }
        if (nm.isEmpty() && itn != 0L) {
            nm = try {
                itunesArtistName(itn)
            } catch (e: Exception) {
                ""
            }
        }
        if (dz == 0L && nm.isNotEmpty()) {
            val f = try {
                deezerFindArtist(nm)
            } catch (e: Exception) {
                null
            }
            if (f != null) {
                dz = f.dzId
                cover = f.cover
                fans = f.fans
            }
        }
        if (itn == 0L && nm.isNotEmpty()) {
            val f = try {
                itunesFindArtist(nm)
            } catch (e: Exception) {
                null
            }
            if (f != null) {
                itn = f.itId
                genre = f.genre
            }
        }
        return Artist(dz, itn, nm, cover, fans, genre)
    }

    // ---------- слияние результатов ----------

    /** Исполнители двух каталогов: пара склеивается только при дословно равном имени; «Tenka» и «Tenka.» остаются двумя артистами. */
    fun mergeArtists(dz: List<Artist>, itn: List<Artist>, q: String, limit: Int): List<Artist> {
        val usedIt = HashSet<Long>()
        val merged = ArrayList<Artist>()
        for (d in dz.sortedByDescending { it.fans }) {
            val m = itn.firstOrNull { it.itId !in usedIt && rawName(it.name) == rawName(d.name) }
            if (m != null) {
                usedIt.add(m.itId)
                merged.add(Artist(d.dzId, m.itId, d.name, d.cover, d.fans, m.genre))
            } else {
                merged.add(d)
            }
        }
        for (a in itn) if (a.itId !in usedIt) merged.add(a)
        return merged
            .distinctBy { it.key }
            .sortedWith(compareByDescending<Artist> { nameScore(q, it.name) }.thenByDescending { it.fans })
            .take(limit)
    }

    private fun albumKey(a: Album): String = normName(a.title) + "|" + a.year + "|" + a.kind

    /** Релизы из нескольких каталогов без повторов, новые первыми; альбомы без даты в конце. */
    fun mergeAlbumLists(vararg lists: List<Album>): List<Album> {
        val seen = HashSet<String>()
        val out = ArrayList<Album>()
        for (l in lists) for (a in l) if (a.cover.isNotEmpty() && seen.add(albumKey(a))) out.add(a)
        for (l in lists) for (a in l) if (a.cover.isEmpty() && seen.add(albumKey(a))) out.add(a)
        return out.sortedWith(compareByDescending<Album> { it.releaseDate.isNotEmpty() }.thenByDescending { it.releaseDate })
    }

    /** Результаты поиска альбомов: сначала самые подходящие по запросу. */
    fun mergeAlbums(dz: List<Album>, itn: List<Album>, q: String, limit: Int): List<Album> {
        val merged = mergeAlbumLists(itn, dz)
        return merged
            .filter { it.cover.isNotEmpty() }
            .sortedByDescending { relevance(q, it.title, it.artist) }
            .take(limit)
    }

    /** Релизы по годам: самый новый год первым; релизы без даты (год 0) в конце. */
    fun groupByYear(list: List<Album>): List<Pair<Int, List<Album>>> =
        list.groupBy { it.year }.entries
            .sortedWith(compareByDescending<Map.Entry<Int, List<Album>>> { it.key != 0 }.thenByDescending { it.key })
            .map { it.key to it.value }

    // ---------- точный поиск по имени (запасной путь) ----------

    private val artistSplit = Regex(
        "\\s+(feat\\.?|ft\\.?|featuring|with|x|и)\\s+|\\s*(,|&|;|/|×)\\s*",
        RegexOption.IGNORE_CASE
    )

    /** Первый (главный) исполнитель из строки «A, B feat. C». */
    fun primaryArtist(name: String): String =
        name.trim().split(artistSplit).firstOrNull { it.isNotBlank() }?.trim() ?: name.trim()

    /**
     * Жёсткая проверка: имя искомого артиста должно совпасть с одним из исполнителей трека целиком.
     * «Tenka» подходит к «Tenka» и «Tenka, Foo», но не к «Grupo Tenka» и «Izumo Tenka».
     */
    fun artistMatches(trackArtist: String, wanted: String): Boolean {
        val w = normName(wanted)
        if (w.isEmpty()) return false
        val main = normName(primaryArtist(wanted))
        val parts = (listOf(trackArtist) + trackArtist.split(artistSplit)).map { normName(it) }.filter { it.isNotEmpty() }
        return parts.any { it == w || it == main }
    }

    /** Треки именно этого исполнителя через поиск Deezer artist:"..": чужие исполнители отбрасываются. */
    fun deezerArtistSearchTracks(name: String, limit: Int): List<Track> {
        val q = "artist:\"${primaryArtist(name)}\""
        return deezerSearch(q, limit).tracks.filter { artistMatches(it.artist, name) }
    }

    private val coverMemo = ConcurrentHashMap<String, String>()

    private fun titleTokens(s: String): List<String> =
        normName(cleanName(s)).split(' ').filter { it.length > 1 }

    /**
     * Квадратная обложка альбома для трека из YouTube: сначала iTunes (до 600 px), затем Deezer (cover_xl).
     * Берётся только результат с тем же исполнителем и похожим названием. Пустая строка: не нашли.
     */
    fun squareCover(artist: String, title: String): String {
        val k = key0(artist, title)
        coverMemo[k]?.let { return it }
        var found = ""
        var failed = false
        try {
            val tt = titleTokens(title)
            val it0 = json("$IT/search?term=${enc("$artist $title")}&media=music&entity=song&limit=6")
            for (r in rowsOf(it0, "results")) {
                if (!artistMatches(r.optString("artistName"), artist)) continue
                val n = " " + normName(r.optString("trackName")) + " "
                if (tt.isNotEmpty() && tt.count { n.contains(" $it ") } * 2 < tt.size) continue
                val art = sq600(r.optString("artworkUrl100"))
                if (art.isNotEmpty()) {
                    found = art
                    break
                }
            }
            if (found.isEmpty()) {
                val d = deezerSearch("artist:\"${primaryArtist(artist)}\" track:\"${cleanName(title)}\"", 5).tracks
                val m = d.firstOrNull { artistMatches(it.artist, artist) && it.cover.isNotEmpty() }
                if (m != null) found = m.cover
            }
        } catch (e: Exception) {
            failed = true
        }
        // сетевая ошибка не запоминается: только успешный ответ (в т.ч. пустой) попадает в память
        if (!failed) coverMemo[k] = found
        return found
    }

    private fun key0(artist: String, title: String): String = normName(artist) + "|" + normName(cleanName(title))

    // ---------- Исполнители Казахстана ----------

    private val KZ_LETTERS = Regex("[әңғүұқөһӘҢҒҮҰҚӨҺ]")

    /** Известные исполнители Казахстана: из них набирается блок «Хиты Казахстана». */
    val KZ_ARTISTS: List<String> = listOf(
        "Ninety One", "Dimash Kudaibergen", "Jah Khalib", "Скриптонит", "Imanbek", "Miras Zhugunusov",
        "Qairat Nurtas", "Almas Kishkenbayev", "Zhanar Dugalova", "A-Studio", "Ayau", "Erke Esmahan"
    )

    private val KZ_ALIASES: Set<String> = (KZ_ARTISTS + listOf(
        "Димаш Кудайберген", "Dimash Qudaibergen", "Dimash", "Джа Халиб", "Scriptonite", "91",
        "Мирас Жугунусов", "Кайрат Нуртас", "Жанар Дугалова", "Ерке Есмахан", "А-Студио"
    )).map { normName(it) }.toSet()

    /** Казахстанский исполнитель: по списку известных или по казахским буквам в имени и названии. */
    fun isKazakh(t: Track): Boolean {
        if (KZ_LETTERS.containsMatchIn(t.artist) || KZ_LETTERS.containsMatchIn(t.title)) return true
        val parts = (listOf(t.artist) + t.artist.split(artistSplit)).map { normName(it) }
        return parts.any { it in KZ_ALIASES }
    }

    // ---------- общее ----------

    /** Ключ для поиска дублей: исполнитель и название без скобок «feat.», «remix» и знаков. */
    fun key(t: Track): String =
        (t.artist.lowercase().replace(nonWord, " ").trim() + "|" + cleanName(t.title).lowercase().replace(nonWord, " ").trim())
}
