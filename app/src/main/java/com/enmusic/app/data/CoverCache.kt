package com.enmusic.app.data

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object CoverCache {
    private val cache = LruCache<String, ImageBitmap>(80)
    private val big = LruCache<String, ImageBitmap>(16)
    private val none = ConcurrentHashMap.newKeySet<String>()

    fun peek(t: Track): ImageBitmap? = cache.get(t.id)

    fun peekBig(t: Track): ImageBitmap? = big.get(t.id)

    fun isNone(t: Track): Boolean = none.contains(t.id)

    suspend fun load(ctx: Context, t: Track): ImageBitmap? = withContext(Dispatchers.IO) {
        cache.get(t.id)?.let { return@withContext it }
        if (none.contains(t.id)) return@withContext null
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(ctx, Uri.parse(t.uri))
            val data = r.embeddedPicture
            if (data == null) {
                none.add(t.id)
                return@withContext null
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            val side = minOf(bounds.outWidth, bounds.outHeight)
            val opts = BitmapFactory.Options().apply { inSampleSize = maxOf(1, side / 400) }
            val bmp = BitmapFactory.decodeByteArray(data, 0, data.size, opts)
            if (bmp == null) {
                none.add(t.id)
                null
            } else {
                val img = bmp.asImageBitmap()
                cache.put(t.id, img)
                img
            }
        } catch (e: Exception) {
            none.add(t.id)
            null
        } finally {
            try {
                r.release()
            } catch (e: Exception) {
            }
        }
    }

    suspend fun loadBig(ctx: Context, t: Track): ImageBitmap? = withContext(Dispatchers.IO) {
        big.get(t.id)?.let { return@withContext it }
        if (none.contains(t.id)) return@withContext null
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(ctx, Uri.parse(t.uri))
            val data = r.embeddedPicture
            if (data == null) {
                none.add(t.id)
                return@withContext null
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            val side = minOf(bounds.outWidth, bounds.outHeight)
            val opts = BitmapFactory.Options().apply { inSampleSize = maxOf(1, side / 900) }
            val bmp = BitmapFactory.decodeByteArray(data, 0, data.size, opts)
            if (bmp == null) {
                none.add(t.id)
                null
            } else {
                val img = bmp.asImageBitmap()
                big.put(t.id, img)
                img
            }
        } catch (e: Exception) {
            none.add(t.id)
            null
        } finally {
            try {
                r.release()
            } catch (e: Exception) {
            }
        }
    }
}
