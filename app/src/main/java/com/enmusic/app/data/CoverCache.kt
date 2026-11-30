package com.enmusic.app.data

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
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

    fun peek(t: Track): ImageBitmap? = cache.get(t.id)

    fun peekBig(t: Track): ImageBitmap? = big.get(t.id)

    fun isNone(t: Track): Boolean = none.contains(t.id)

    private fun decode(ctx: Context, t: Track, target: Int): ImageBitmap? {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(ctx, Uri.parse(t.uri))
            val data = r.embeddedPicture
            if (data == null) {
                none.add(t.id)
                return null
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            val side = minOf(bounds.outWidth, bounds.outHeight)
            val opts = BitmapFactory.Options().apply { inSampleSize = maxOf(1, side / target) }
            val bmp = BitmapFactory.decodeByteArray(data, 0, data.size, opts)
            if (bmp == null) {
                none.add(t.id)
                return null
            }
            return bmp.asImageBitmap()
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
