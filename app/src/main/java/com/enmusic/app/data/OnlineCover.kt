package com.enmusic.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import java.io.File
import java.net.URLEncoder
import org.json.JSONException
import org.json.JSONObject

/**
 * Обложки из интернета (открытый поиск iTunes). Родная обложка из файла не трогается.
 * Скачанная обложка хранится в filesDir/covers и не удаляется.
 */
object OnlineCover {
    private val artistSplit = Regex("\\s*(,|&|;|/|\\sfeat\\.?\\s|\\sft\\.?\\s|\\sx\\s)\\s*", RegexOption.IGNORE_CASE)

    private fun file(ctx: Context, id: String): File = File(File(ctx.filesDir, "covers"), "$id.jpg")

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("enmusic_covers", Context.MODE_PRIVATE)

    fun saved(ctx: Context, id: String): ByteArray? {
        val f = file(ctx, id)
        if (!f.exists() || f.length() == 0L) return null
        return try {
            f.readBytes()
        } catch (e: Exception) {
            null
        }
    }

    /** Сохраняет готовую обложку (байты JPEG/PNG) для трека с этим id. */
    fun saveBytes(ctx: Context, id: String, bytes: ByteArray) {
        val f = file(ctx, id)
        f.parentFile?.mkdirs()
        f.writeBytes(bytes)
    }

    fun has(ctx: Context, id: String): Boolean = saved(ctx, id) != null

    fun checkedAt(ctx: Context, id: String): Long = prefs(ctx).getLong("c|$id", 0L)

    private fun markChecked(ctx: Context, id: String) {
        prefs(ctx).edit().putLong("c|$id", System.currentTimeMillis()).apply()
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun embedded(ctx: Context, t: Track): ByteArray? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(ctx, Uri.parse(t.uri))
            r.embeddedPicture
        } catch (e: Exception) {
            null
        } finally {
            try {
                r.release()
            } catch (e: Exception) {
            }
        }
    }

    private fun find(t: Track, durMs: Long, tolSec: Double): String? {
        val title = cleanName(t.title)
        var artist = cleanName(t.artist)
        if (artist.equals("Неизвестный", true) || artist.equals("Unknown", true)) artist = ""
        if (title.isEmpty() || artist.isEmpty()) return null
        val first = artist.split(artistSplit).firstOrNull()?.trim() ?: artist
        val sec = durMs / 1000L
        for (cc in listOf("US", "KZ", "RU")) {
            val body = httpGet("https://itunes.apple.com/search?term=${enc("$first $title")}&entity=song&limit=10&country=$cc")
                ?: continue
            val arr = try {
                JSONObject(body).optJSONArray("results")
            } catch (e: JSONException) {
                null
            } ?: continue
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (!sameTitle(title, cleanName(o.optString("trackName")))) continue
                if (!sameArtist(artist, o.optString("artistName"))) continue
                val got = o.optLong("trackTimeMillis", 0L) / 1000.0
                if (sec > 0 && got > 0.0) {
                    if (!durationOk(sec, got, tolSec)) continue
                } else if (tolSec < 5.0) {
                    continue
                }
                val url = o.optString("artworkUrl100")
                if (url.isNotEmpty()) return url.replace("100x100bb", "600x600bb")
            }
        }
        return null
    }

    private fun hash(data: ByteArray): BooleanArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        val side = minOf(bounds.outWidth, bounds.outHeight)
        if (side <= 0) return null
        val opts = BitmapFactory.Options().apply { inSampleSize = maxOf(1, side / 64) }
        val bmp = BitmapFactory.decodeByteArray(data, 0, data.size, opts) ?: return null
        val sm = Bitmap.createScaledBitmap(bmp, 8, 8, true)
        val g = IntArray(64) {
            val p = sm.getPixel(it % 8, it / 8)
            (Color.red(p) * 299 + Color.green(p) * 587 + Color.blue(p) * 114) / 1000
        }
        val avg = g.average()
        return BooleanArray(64) { g[it] > avg }
    }

    /** Число несовпадающих клеток из 64. Чем больше, тем сильнее картинки отличаются. */
    private fun distance(a: ByteArray, b: ByteArray): Int? {
        val x = hash(a) ?: return null
        val y = hash(b) ?: return null
        var d = 0
        for (i in 0 until 64) if (x[i] != y[i]) d++
        return d
    }

    /**
     * true: обложка сохранена или заменена.
     * Нет своей обложки: берём из интернета.
     * Своя есть: меняем только если песня найдена точно (название, исполнитель, длительность ±3 с),
     * а картинка совсем не похожа. Иначе родная обложка остаётся.
     * Сетевые ошибки пробрасываются наружу.
     */
    fun update(ctx: Context, t: Track, durMs: Long): Boolean {
        if (has(ctx, t.id)) return false
        val own = embedded(ctx, t)
        val url = find(t, durMs, if (own == null) 6.0 else 3.0)
        markChecked(ctx, t.id)
        if (url == null) return false
        val bytes = httpBytes(url) ?: return false
        if (bytes.size < 2000) return false
        if (own != null) {
            val d = distance(own, bytes) ?: return false
            if (d < 20) return false
        }
        val f = file(ctx, t.id)
        f.parentFile?.mkdirs()
        f.writeBytes(bytes)
        return true
    }
}
