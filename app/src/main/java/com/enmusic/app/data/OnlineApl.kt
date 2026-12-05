package com.enmusic.app.data

import androidx.media3.common.MediaItem
import com.enmusic.app.player.OnlineStreams
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Открытые каталоги без ключей: Apple Music RSS (хиты) и Deezer Public API (чарты, жанры, похожие артисты).
 * Все функции блокирующие, вызывать из Dispatchers.IO. Сетевые ошибки пробрасываются наружу.
 */
object OnlineApi {
    const val SCHEME = "enmusic-online"

    private const val APPLE = "https://rss.marketingtools.apple.com/api/v2"
    private const val DZ = "https://api.deezer.com"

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

    class Page(val tracks: List<Track>, val total: Int)

    class Genre(val id: Long, val name: String)

    class ArtistRef(val id: Long, val name: String)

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

    private fun json(url: String): JSONObject? {
        val body = httpOk(url) ?: return null
        return try {
            val o = JSONObject(body)
            if (o.has("error")) null else o
        } catch (e: JSONException) {
            null
        }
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
        explicit: Boolean
    ): Track = Track(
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

    /** Хиты витрины Apple Music: country = kz, ru, us ... Латиноамериканские треки пропускаются. */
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
            val art = r.optString("artworkUrl100").replace(Regex("/\\d+x\\d+bb"), "/600x600bb")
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
                    explicit = r.optString("contentAdvisoryRating").startsWith("expl", true)
                )
            )
        }
        return out.filter { !isLatin(it) }.take(limit)
    }

    // ---------- Deezer ----------

    private fun dzTrack(o: JSONObject, genre: String = ""): Track? {
        val id = o.optLong("id", 0L)
        val title = o.optString("title")
        val ar = o.optJSONObject("artist")
        val artist = ar?.optString("name").orEmpty()
        if (id == 0L || title.isEmpty() || artist.isEmpty()) return null
        val al = o.optJSONObject("album")
        val cover = al?.optString("cover_xl").orEmpty().ifEmpty { al?.optString("cover_big").orEmpty() }
            .ifEmpty { al?.optString("cover_medium").orEmpty() }
        return make(
            id = "dz:$id",
            title = title,
            artist = artist,
            genre = genre,
            cover = cover,
            durMs = o.optLong("duration", 0L) * 1000L,
            preview = o.optString("preview"),
            artistId = ar?.optLong("id", 0L) ?: 0L,
            explicit = o.optBoolean("explicit_lyrics")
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

    /** Поиск в YouTube Music (NewPipeExtractor): находит казахские, русские и редкие треки, которых нет в Deezer. */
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
        val arr = o.optJSONArray("data") ?: return emptyList()
        val out = ArrayList<Genre>()
        for (i in 0 until arr.length()) {
            val g = arr.optJSONObject(i) ?: continue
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

    fun deezerArtistId(name: String): Long {
        val o = json("$DZ/search/artist?q=${enc(name)}&limit=1") ?: return 0L
        return o.optJSONArray("data")?.optJSONObject(0)?.optLong("id", 0L) ?: 0L
    }

    /** Поиск исполнителя: /search/artist?q=.. (до 5 вариантов). */
    fun deezerArtistSearch(name: String, limit: Int = 5): List<ArtistRef> {
        val o = json("$DZ/search/artist?q=${enc(name)}&limit=$limit") ?: return emptyList()
        val arr = o.optJSONArray("data") ?: return emptyList()
        val out = ArrayList<ArtistRef>()
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            val id = a.optLong("id", 0L)
            if (id != 0L) out.add(ArtistRef(id, a.optString("name")))
        }
        return out
    }

    /** Похожие артисты: /artist/{id}/related */
    fun deezerRelated(artistId: Long, limit: Int): List<ArtistRef> {
        val o = json("$DZ/artist/$artistId/related?limit=$limit") ?: return emptyList()
        val arr = o.optJSONArray("data") ?: return emptyList()
        val out = ArrayList<ArtistRef>()
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            val id = a.optLong("id", 0L)
            if (id != 0L) out.add(ArtistRef(id, a.optString("name")))
        }
        return out
    }

    fun deezerArtistTop(artistId: Long, limit: Int): List<Track> {
        val o = json("$DZ/artist/$artistId/top?limit=$limit") ?: return emptyList()
        return dzTracks(o.optJSONArray("data"))
    }

    // ---------- общее ----------

    private val nonWord = Regex("[^\\p{L}\\p{N}]+")

    /** Ключ для поиска дублей: исполнитель и название без скобок «feat.», «remix» и знаков. */
    fun key(t: Track): String =
        (t.artist.lowercase().replace(nonWord, " ").trim() + "|" + cleanName(t.title).lowercase().replace(nonWord, " ").trim())
}
