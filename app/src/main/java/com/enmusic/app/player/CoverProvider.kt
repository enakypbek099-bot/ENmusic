package com.enmusic.app.player

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.graphics.ColorUtils
import com.enmusic.app.data.OnlineCover
import com.enmusic.app.data.Track
import com.enmusic.app.data.TrackStore
import java.io.ByteArrayOutputStream
import java.io.File

class CoverProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = "image/jpeg"

    override fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int = 0

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val ctx = context ?: return null
        val id = uri.lastPathSegment ?: return null
        val out = File(ctx.cacheDir, "cover_$id.jpg")
        if (!out.exists() || out.length() == 0L) {
            val t = TrackStore(ctx).load().firstOrNull { it.id == id } ?: return null
            out.writeBytes(embedded(ctx, t) ?: generated(t))
        }
        return ParcelFileDescriptor.open(out, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    private fun jpeg(bmp: Bitmap): ByteArray {
        val s = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 90, s)
        return s.toByteArray()
    }

    private fun embedded(ctx: Context, t: Track): ByteArray? {
        val r = MediaMetadataRetriever()
        return try {
            val data = OnlineCover.saved(ctx, t.id) ?: run {
                r.setDataSource(ctx, Uri.parse(t.uri))
                r.embeddedPicture
            } ?: return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            val side = minOf(bounds.outWidth, bounds.outHeight)
            val opts = BitmapFactory.Options().apply { inSampleSize = maxOf(1, side / 700) }
            val bmp = BitmapFactory.decodeByteArray(data, 0, data.size, opts) ?: return null
            jpeg(bmp)
        } catch (e: Exception) {
            null
        } finally {
            try {
                r.release()
            } catch (e: Exception) {
            }
        }
    }

    private fun generated(t: Track): ByteArray {
        var h = 0
        for (ch in t.title) h = (h * 31 + ch.code) % 360
        val c1 = ColorUtils.HSLToColor(floatArrayOf(h.toFloat(), 0.6f, 0.4f))
        val c2 = ColorUtils.HSLToColor(floatArrayOf(((h + 50) % 360).toFloat(), 0.55f, 0.18f))
        val size = 512
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG)
        bg.shader = LinearGradient(0f, 0f, size.toFloat(), size.toFloat(), c1, c2, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), bg)
        val tp = Paint(Paint.ANTI_ALIAS_FLAG)
        tp.color = 0xD9FFFFFF.toInt()
        tp.textSize = 220f
        tp.textAlign = Paint.Align.CENTER
        val y = size / 2f - (tp.ascent() + tp.descent()) / 2f
        canvas.drawText("♪", size / 2f, y, tp)
        return jpeg(bmp)
    }
}
