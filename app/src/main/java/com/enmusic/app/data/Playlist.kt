package com.enmusic.app.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class Playlist(val id: String, val name: String, val ids: List<String>)

class PlaylistStore(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("enmusic_pl", Context.MODE_PRIVATE)

    fun load(): List<Playlist> {
        val raw = prefs.getString("lists", null) ?: return emptyList()
        return try {
            val a = JSONArray(raw)
            (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                val k = o.optJSONArray("ids") ?: JSONArray()
                Playlist(o.getString("id"), o.optString("name"), (0 until k.length()).map { k.getString(it) })
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun save(list: List<Playlist>) {
        val a = JSONArray()
        list.forEach { p ->
            val k = JSONArray()
            p.ids.forEach { k.put(it) }
            a.put(JSONObject().put("id", p.id).put("name", p.name).put("ids", k))
        }
        prefs.edit().putString("lists", a.toString()).apply()
    }

    /** Онлайн-треки, добавленные в плейлисты: id в Playlist.ids, метаданные здесь (в медиатеку они не попадают). */
    fun loadOnline(): List<Track> {
        val raw = prefs.getString("online", null) ?: return emptyList()
        return try {
            val a = JSONArray(raw)
            (0 until a.length()).mapNotNull { i ->
                val o = a.getJSONObject(i)
                val id = o.optString("id")
                val title = o.optString("t")
                if (id.isEmpty() || title.isEmpty()) return@mapNotNull null
                val artist = o.optString("a")
                val dur = o.optLong("d")
                val pv = o.optString("p")
                OnlineApi.rememberItArtist(id, o.optLong("ia"))
                Track(
                    id = id,
                    uri = OnlineApi.streamUri(id, artist, title, (dur / 1000L).toInt(), pv),
                    fname = "",
                    title = title,
                    artist = artist,
                    genre = o.optString("g"),
                    lib = false,
                    fav = o.optBoolean("f"),
                    exp = o.optBoolean("x"),
                    online = true,
                    cover = o.optString("c"),
                    dur = dur,
                    preview = pv,
                    artistId = o.optLong("ai")
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun saveOnline(list: List<Track>) {
        val a = JSONArray()
        list.forEach { t ->
            a.put(
                JSONObject()
                    .put("id", t.id)
                    .put("t", t.title)
                    .put("a", t.artist)
                    .put("g", t.genre)
                    .put("c", t.cover)
                    .put("d", t.dur)
                    .put("p", t.preview)
                    .put("ai", t.artistId)
                    .put("x", t.exp)
                    .put("f", t.fav)
                    .put("ia", OnlineApi.itArtistOf(t.id))
            )
        }
        prefs.edit().putString("online", a.toString()).apply()
    }

    fun loadPlays(): Map<String, Int> {
        val raw = prefs.getString("plays", null) ?: return emptyMap()
        return try {
            val o = JSONObject(raw)
            o.keys().asSequence().associateWith { o.optInt(it) }
        } catch (e: Exception) {
            emptyMap()
        }
    }

    fun savePlays(m: Map<String, Int>) {
        val o = JSONObject()
        m.forEach { (k, v) -> o.put(k, v) }
        prefs.edit().putString("plays", o.toString()).apply()
    }
}
