package com.enmusic.app.data

import android.content.Context
import android.net.Uri
import com.enmusic.app.player.NpDownloader
import com.enmusic.app.player.OnlineStreams
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Скачивание онлайн-треков во внутреннее хранилище: filesDir/offline (звук) и filesDir/covers (обложка). */
object OnlineDownload {
    private const val CHUNK = 1_000_000L

    fun dir(ctx: Context): File = File(ctx.filesDir, "offline")

    /** Скачанный трек лежит в нашей папке; обычные файлы с телефона сюда не попадают. */
    fun isDownloaded(ctx: Context, t: Track): Boolean {
        if (t.online || !t.uri.startsWith("file:")) return false
        val path = Uri.parse(t.uri).path ?: return false
        return path.startsWith(dir(ctx).absolutePath)
    }

    private fun safe(s: String): String = s.replace(Regex("[^A-Za-z0-9_-]"), "_")

    private fun fileName(t: Track, ext: String): String {
        val n = "${t.artist} - ${t.title}".replace(Regex("[\\\\/:*?\"<>|]"), "").trim().take(120)
        return "$n.$ext"
    }

    /**
     * Блокирующая загрузка. Возвращает готовую запись для TrackStore (id тот же, что у онлайн-версии).
     * onProgress получает проценты 0..100.
     */
    fun fetch(ctx: Context, t: Track, onProgress: (Int) -> Unit): Track {
        val folder = dir(ctx).apply { mkdirs() }
        val part = File(folder, "${safe(t.id)}.part")
        var ext = ""
        // 1) трек уже закэширован на 100%: копируем из кэша мгновенно, без сети
        val cachedExt = AudioCache.fullExt(ctx, t.id, OnlineStreams.quality)
        if (cachedExt != null) {
            try {
                part.delete()
                part.outputStream().use { o -> AudioCache.copyTo(ctx, t.id, OnlineStreams.quality, o, onProgress) }
                if (part.length() >= 20_000L) ext = cachedExt else part.delete()
            } catch (e: Exception) {
                part.delete()
            }
        }
        // 2) в кэше нет (или копия не удалась): качаем как обычно
        if (ext.isEmpty()) {
            val res = OnlineStreams.resolve(t.id, t.artist, t.title, (t.dur / 1000L).toInt())
            try {
                part.delete()
                try {
                    part.outputStream().use { o -> copyWhole(res.url, o, onProgress) }
                } catch (e: IOException) {
                    // Некоторые ссылки отдают файл только кусками через параметр range.
                    part.delete()
                    part.outputStream().use { o -> copyChunked(res.url, o, onProgress) }
                }
                if (part.length() < 20_000L) throw IOException("Файл слишком мал")
            } catch (e: Exception) {
                part.delete()
                OnlineStreams.invalidate(t.id)
                throw e
            }
            ext = res.ext
        }
        val out = File(folder, "${safe(t.id)}.$ext")
        try {
            out.delete()
            if (!part.renameTo(out)) throw IOException("Не удалось сохранить файл")
        } catch (e: Exception) {
            part.delete()
            throw e
        }

        if (t.cover.isNotEmpty()) {
            try {
                // сохраняем самую чёткую версию обложки
                val b = CoverCache.sharp(t.cover, true).firstNotNullOfOrNull { u ->
                    try {
                        httpBytes(u)?.takeIf { it.size > 2000 }
                    } catch (e: Exception) {
                        null
                    }
                }
                if (b != null) {
                    OnlineCover.saveBytes(ctx, t.id, b)
                    CoverCache.invalidate(t.id)
                }
            } catch (e: Exception) {
            }
        }

        val uri = Uri.fromFile(out)
        val p = try {
            MetaReader.probe(ctx, uri, ext)
        } catch (e: Exception) {
            null
        }
        onProgress(100)
        return Track(
            id = t.id,
            uri = uri.toString(),
            fname = fileName(t, ext),
            title = t.title,
            artist = t.artist,
            genre = t.genre.ifEmpty { "Онлайн" },
            lib = true,
            ord = System.currentTimeMillis(),
            q = p?.q.orEmpty(),
            exp = t.exp,
            atmos = p?.atmos ?: false
        )
    }

    fun delete(ctx: Context, t: Track) {
        try {
            Uri.parse(t.uri).path?.let { File(it).delete() }
        } catch (e: Exception) {
        }
        try {
            File(File(ctx.filesDir, "covers"), "${t.id}.jpg").delete()
        } catch (e: Exception) {
        }
        CoverCache.invalidate(t.id)
    }

    private fun get(url: String): okhttp3.Response {
        val rq = okhttp3.Request.Builder().url(url).header("User-Agent", NpDownloader.USER_AGENT).build()
        val r = OnlineStreams.http.newCall(rq).execute()
        if (!r.isSuccessful) {
            val code = r.code
            r.close()
            throw IOException("HTTP $code")
        }
        return r
    }

    private fun copy(ins: InputStream, out: OutputStream, onBytes: (Int) -> Unit) {
        val buf = ByteArray(32 * 1024)
        while (true) {
            val n = ins.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            onBytes(n)
        }
    }

    private fun copyWhole(url: String, out: OutputStream, onProgress: (Int) -> Unit) {
        get(url).use { r ->
            val body = r.body ?: throw IOException("Пустой ответ")
            val total = body.contentLength()
            var done = 0L
            var last = -1
            copy(body.byteStream(), out) { n ->
                done += n
                if (total > 0) {
                    val pc = (done * 99L / total).toInt()
                    if (pc != last) {
                        last = pc
                        onProgress(pc)
                    }
                }
            }
        }
    }

    private fun copyChunked(url: String, out: OutputStream, onProgress: (Int) -> Unit) {
        var pos = 0L
        var ticks = 0
        while (true) {
            val sep = if (url.contains('?')) "&" else "?"
            val n = get("$url${sep}range=$pos-${pos + CHUNK - 1}").use { r ->
                val body = r.body ?: throw IOException("Пустой ответ")
                var got = 0L
                copy(body.byteStream(), out) { got += it }
                got
            }
            pos += n
            ticks++
            onProgress(minOf(95, ticks * 8))
            if (n < CHUNK) break
        }
    }
}
