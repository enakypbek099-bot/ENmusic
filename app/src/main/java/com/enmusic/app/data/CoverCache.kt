package com.enmusic.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.LruCache
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

object CoverCache {
    private fun budget(div: Long): Int =
        (Runtime.getRuntime().maxMemory() / div).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    private val cache = object : LruCache<String, ImageBitmap>(budget(5L)) {
        override fun sizeOf(key: String, value: ImageBitmap): Int = value.asAndroidBitmap().byteCount
    }
    private val big = object : LruCache<String, ImageBitmap>(budget(8L)) {
        override fun sizeOf(key: String, value: ImageBitmap): Int = value.asAndroidBitmap().byteCount
    }
    private val none = ConcurrentHashMap.newKeySet<String>()
    private val gate = Semaphore(3)

    private val appleSize = Regex("/\\d+x\\d+bb")
    private val dzSize = Regex("/\\d+x\\d+-")
    private val gSize = Regex("=w\\d+-h\\d+[^&]*$")
    private val ytVideo = Regex("/vi/([^/]+)/")

    /**
     * Ссылки на обложку онлайн-трека от самой чёткой к исходной: Apple до 1400 px, Deezer до 1500 px,
     * YouTube Music до 1200 px, у видео YouTube сначала maxresdefault (без чёрных полос).
     * Исходная ссылка всегда идёт последней, если чёткой версии нет.
     */
    fun sharp(url: String, big: Boolean): List<String> {
        val out = ArrayList<String>()
        when {
            url.contains("mzstatic.com") -> {
                val s = if (big) 1400 else 700
                out.add(url.replace(appleSize, "/${s}x${s}bb"))
            }
            url.contains("dzcdn.net") -> {
                val s = if (big) 1500 else 1000
                out.add(url.replace(dzSize, "/${s}x${s}-"))
            }
            url.contains("googleusercontent.com") || url.contains("ggpht.com") -> {
                val s = if (big) 1200 else 600
                out.add(url.replace(gSize, "=w$s-h$s-l90-rj"))
            }
            url.contains("ytimg.com") -> {
                ytVideo.find(url)?.let { out.add("https://i.ytimg.com/vi/${it.groupValues[1]}/maxresdefault.jpg") }
            }
        }
        out.add(url)
        return out.distinct()
    }

    /** Растёт, когда обложка трека обновилась из интернета. */
    var rev by mutableIntStateOf(0)
        private set

    fun invalidate(id: String) {
        cache.remove(id)
        big.remove(id)
        none.remove(id)
        rev++
    }

    fun peek(t: Track): ImageBitmap? = cache.get(t.id)

    fun peekBig(t: Track): ImageBitmap? = big.get(t.id)

    fun isNone(t: Track): Boolean = none.contains(t.id)

    /** Декодирует обложку; прямоугольное превью (например, видео YouTube 16:9) обрезается по центру до квадрата. */
    private fun fromBytes(data: ByteArray, target: Int): ImageBitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        val side = minOf(bounds.outWidth, bounds.outHeight)
        val opts = BitmapFactory.Options().apply { inSampleSize = maxOf(1, side / target) }
        val bmp = BitmapFactory.decodeByteArray(data, 0, data.size, opts) ?: return null
        val w = bmp.width
        val h = bmp.height
        if (w == h || kotlin.math.abs(w - h) <= 8) return bmp.asImageBitmap()
        val s = minOf(w, h)
        val sq = try {
            Bitmap.createBitmap(bmp, (w - s) / 2, (h - s) / 2, s, s)
        } catch (e: Exception) {
            bmp
        }
        return sq.asImageBitmap()
    }

    // ---------- дисковый кэш обложек онлайн-треков (cacheDir/online_covers) ----------

    private const val DISK_DIR = "online_covers"
    private const val DISK_LIMIT = 160L * 1024L * 1024L

    @Volatile
    private var diskWrites = 0

    private fun diskFile(ctx: Context, url: String): File {
        val md = MessageDigest.getInstance("MD5").digest(url.toByteArray())
        val name = md.joinToString("") { "%02x".format(it) }
        return File(File(ctx.cacheDir, DISK_DIR), "$name.img")
    }

    private fun diskRead(ctx: Context, url: String): ByteArray? {
        val f = diskFile(ctx, url)
        if (!f.exists() || f.length() == 0L) return null
        return try {
            f.setLastModified(System.currentTimeMillis())
            f.readBytes()
        } catch (e: Exception) {
            null
        }
    }

    private fun diskWrite(ctx: Context, url: String, data: ByteArray) {
        try {
            val f = diskFile(ctx, url)
            f.parentFile?.mkdirs()
            val tmp = File(f.path + ".tmp")
            tmp.writeBytes(data)
            if (!tmp.renameTo(f)) {
                f.writeBytes(data)
                tmp.delete()
            }
            // раз в 40 записей кэш обрезается до лимита: старые файлы удаляются первыми
            if (++diskWrites % 40 == 0) trimDisk(ctx)
        } catch (e: Exception) {
        }
    }

    private fun trimDisk(ctx: Context) {
        try {
            val files = File(ctx.cacheDir, DISK_DIR).listFiles() ?: return
            var total = files.sumOf { it.length() }
            if (total <= DISK_LIMIT) return
            for (f in files.sortedBy { it.lastModified() }) {
                if (total <= DISK_LIMIT * 3 / 4) break
                total -= f.length()
                f.delete()
            }
        } catch (e: Exception) {
        }
    }

    /** Картинка по ссылке: сначала с диска, иначе из сети с сохранением в cacheDir. */
    private fun fetchCover(ctx: Context, url: String): ByteArray? {
        diskRead(ctx, url)?.let { return it }
        val data = try {
            httpBytes(url)
        } catch (e: Exception) {
            null
        } ?: return null
        if (data.isNotEmpty()) diskWrite(ctx, url, data)
        return data
    }

    private fun decode(ctx: Context, t: Track, target: Int): ImageBitmap? {
        if (t.online) {
            // Онлайн-трек: обложка берётся по ссылке из каталога (Deezer / iTunes, квадратная), копия лежит в cacheDir
            if (t.cover.isEmpty()) return null
            for (u in sharp(t.cover, target > 500)) {
                val data = fetchCover(ctx, u) ?: continue
                val img = fromBytes(data, target)
                if (img != null) return img
            }
            return null
        }
        val online = OnlineCover.saved(ctx, t.id)
        if (online != null) {
            val img = fromBytes(online, target)
            if (img != null) return img
        }
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(ctx, Uri.parse(t.uri))
            val data = r.embeddedPicture
            if (data == null) {
                none.add(t.id)
                return null
            }
            val img = fromBytes(data, target)
            if (img == null) none.add(t.id)
            return img
        } catch (e: Exception) {
            return null
        } finally {
            try {
                r.release()
            } catch (e: Exception) {
            }
        }
    }

    suspend fun load(ctx: Context, t: Track): ImageBitmap? {
        cache.get(t.id)?.let { return it }
        if (none.contains(t.id)) return null
        return gate.withPermit {
            withContext(Dispatchers.IO) {
                cache.get(t.id) ?: run {
                    val img = decode(ctx, t, 400)
                    if (img != null) cache.put(t.id, img)
                    img
                }
            }
        }
    }

    suspend fun loadBig(ctx: Context, t: Track): ImageBitmap? {
        big.get(t.id)?.let { return it }
        if (none.contains(t.id)) return null
        return gate.withPermit {
            withContext(Dispatchers.IO) {
                big.get(t.id) ?: run {
                    val img = decode(ctx, t, 1100)
                    if (img != null) big.put(t.id, img)
                    img
                }
            }
        }
    }
}
