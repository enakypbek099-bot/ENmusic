package com.enmusic.app.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class TrackStore(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("enmusic", Context.MODE_PRIVATE)

    fun metaVersion(): Int = prefs.getInt("meta_v", 0)

    fun setMetaVersion(v: Int) {
        prefs.edit().putInt("meta_v", v).apply()
    }

    fun deviceType(): String? {
        val v = prefs.getString("adt", null)
        return if (v in listOf("headphones", "speaker", "car", "hearing", "other")) v else null
    }

    fun setDeviceType(k: String?) {
        prefs.edit().apply { if (k == null) remove("adt") else putString("adt", k) }.apply()
    }

    fun load(): List<Track> {
        val raw = prefs.getString("tracks", null) ?: return emptyList()
        return try {
            val a = JSONArray(raw)
            (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                Track(
                    id = o.getString("id"),
                    uri = o.getString("uri"),
                    fname = o.optString("fname"),
                    title = o.optString("title"),
                    artist = o.optString("artist"),
                    genre = o.optString("genre"),
                    fav = o.optBoolean("fav"),
                    lib = o.optBoolean("lib", true),
                    ord = o.optLong("ord"),
                    q = o.optString("q"),
                    exp = o.optBoolean("exp"),
                    atmos = o.optBoolean("atmos"),
                    rgTrackGain = o.optDouble("rgTg", Double.NaN).toFloat(),
                    rgTrackPeak = o.optDouble("rgTp", Double.NaN).toFloat(),
                    rgAlbumGain = o.optDouble("rgAg", Double.NaN).toFloat(),
                    rgAlbumPeak = o.optDouble("rgAp", Double.NaN).toFloat()
                )
            }.sortedBy { it.ord }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun save(list: List<Track>) {
        val a = JSONArray()
        list.forEach { t ->
            val jo = JSONObject()
                .put("id", t.id)
                .put("uri", t.uri)
                .put("fname", t.fname)
                .put("title", t.title)
                .put("artist", t.artist)
                .put("genre", t.genre)
                .put("fav", t.fav)
                .put("lib", t.lib)
                .put("ord", t.ord)
                .put("q", t.q)
                .put("exp", t.exp)
                .put("atmos", t.atmos)
            // NaN в JSON недопустим (JSONException): пустые поля просто не пишем.
            if (!t.rgTrackGain.isNaN()) jo.put("rgTg", t.rgTrackGain.toString().toDouble())
            if (!t.rgTrackPeak.isNaN()) jo.put("rgTp", t.rgTrackPeak.toString().toDouble())
            if (!t.rgAlbumGain.isNaN()) jo.put("rgAg", t.rgAlbumGain.toString().toDouble())
            if (!t.rgAlbumPeak.isNaN()) jo.put("rgAp", t.rgAlbumPeak.toString().toDouble())
            a.put(jo)
        }
        prefs.edit().putString("tracks", a.toString()).apply()
    }
}
