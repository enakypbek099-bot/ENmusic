package com.enmusic.app.data

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import com.enmusic.app.player.OnlineStreams
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Автоматический кэш прослушанных онлайн-треков: Media3 SimpleCache в cacheDir/audio_cache (LRU, до 1.5 ГБ).
 * Кэш один на весь процесс (им пользуются PlaybackService, скачивание и будущие Настройки).
 * В кэш попадают только онлайн-треки (схема enmusic-online): локальные и скачанные файлы идут мимо него,
 * поэтому их воспроизведение кэш не очищает и не трогает.
 * Рядом лежит лёгкий JSON-индекс cacheDir/audio_cache_index.json: ключ кэша -> id, название, исполнитель, обложка, формат.
 */
@OptIn(UnstableApi::class)
object AudioCache {
    private const val DIR = "audio_cache"
    private const val INDEX = "audio_cache_index.json"
    private const val PREFIX = "track:"
    private const val MB = 1024L * 1024L

    /** Лимит по умолчанию 1.5 ГБ; при нехватке места на устройстве снижается до 500 МБ или 300 МБ. */
    const val DEFAULT_LIMIT = 1536L * 1024L * 1024L
    private const val MID_LIMIT = 500L * 1024L * 1024L
    private const val LOW_LIMIT = 300L * 1024L * 1024L
    private const val INDEX_MAX = 3000

    private const val PREFS = "enmusic_audiocache"
    private const val KEY_OFF = "disabled"

    private val lock = Any()

    /** Лимит, с которым создан SimpleCache. */
    @Volatile
    private var limit = DEFAULT_LIMIT

    /** Флаг «Не кэшировать»: читается из SharedPreferences один раз, дальше из памяти. */
    @Volatile
    private var disabled: Boolean? = null

    @Volatile
    private var cache: SimpleCache? = null

    @Volatile
    private var failed = false

    private class Meta(val id: String, val title: String, val artist: String, val cover: String, val ext: String)

    private val meta = ConcurrentHashMap<String, Meta>()

    @Volatile
    private var loaded = false
    private val savePending = AtomicBoolean(false)
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "enmusic-audiocache").apply { isDaemon = true } }

    /** Закэшированный трек для списка в Настройках. bytes: сколько лежит на диске; full: трек закэширован целиком. */
    class Entry(
        val key: String,
        val id: String,
        val title: String,
        val artist: String,
        val cover: String,
        val bytes: Long,
        val full: Boolean
    )

    // ---------- кэш ----------

    /** Лимит по свободной памяти: >= 4 ГБ свободно: 1.5 ГБ; >= 2 ГБ: 500 МБ; иначе 300 МБ. */
    fun limitBytes(ctx: Context): Long {
        val free = try {
            ctx.applicationContext.cacheDir.usableSpace
        } catch (e: Exception) {
            0L
        }
        return when {
            free >= 4096L * MB -> DEFAULT_LIMIT
            free >= 2048L * MB -> MID_LIMIT
            else -> LOW_LIMIT
        }
    }

    /** Общий SimpleCache. null: кэш создать не удалось (тогда плеер работает без кэша, как раньше). */
    fun get(ctx: Context): SimpleCache? {
        cache?.let { return it }
        synchronized(lock) {
            cache?.let { return it }
            if (failed) return null
            return try {
                val app = ctx.applicationContext
                val lim = limitBytes(app)
                val c = SimpleCache(
                    File(app.cacheDir, DIR),
                    LeastRecentlyUsedCacheEvictor(lim),
                    StandaloneDatabaseProvider(app)
                )
                limit = lim
                cache = c
                c
            } catch (e: Exception) {
                failed = true
                null
            }
        }
    }

    /** Лимит кэша, байт: тот, с которым кэш создан (до создания: расчёт по свободной памяти). */
    fun limitOf(ctx: Context): Long = if (cache != null) limit else limitBytes(ctx)

    /** «Не кэшировать»: включено, значит новые онлайн-треки не пишутся в кэш; уже сохранённое играет из кэша как обычно. */
    fun isCacheDisabled(ctx: Context): Boolean {
        disabled?.let { return it }
        val v = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_OFF, false)
        disabled = v
        return v
    }

    /** Включает или выключает запись в кэш. Действует на ближайшую загрузку трека (следующий трек или повторный запуск). */
    fun setCacheDisabled(ctx: Context, off: Boolean) {
        disabled = off
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_OFF, off).apply()
    }

    /** Стабильный ключ кэша трека: track:{id}:q{качество}. */
    fun key(id: String, quality: Int): String = "$PREFIX$id:q$quality"

    private fun idOf(key: String): String = key.removePrefix(PREFIX).substringBeforeLast(":q")

    /** Ключ по адресу онлайн-трека (enmusic-online://t?id=...) и текущему качеству. */
    private fun keyFor(uri: Uri): String = key(uri.getQueryParameter("id").orEmpty(), OnlineStreams.quality)

    // ---------- источник данных для плеера ----------

    /**
     * Фабрика источников для ExoPlayer. Онлайн-треки идут через CacheDataSource (ключ кэша ставится при открытии,
     * по текущему качеству), всё остальное (локальные файлы, скачанные треки) напрямую, мимо кэша.
     * online: источник со ссылкой-резолвером; plain: обычный источник. Если кэш не создался, отдаётся online как есть.
     */
    fun dataSourceFactory(ctx: Context, online: DataSource.Factory, plain: DataSource.Factory): DataSource.Factory {
        val c = get(ctx) ?: return online
        val app = ctx.applicationContext
        // обычный режим: чтение и запись кэша
        val rw = CacheDataSource.Factory()
            .setCache(c)
            .setUpstreamDataSourceFactory(online)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        // «Не кэшировать»: только чтение (cacheWriteDataSinkFactory = null), новые данные в кэш не пишутся
        val ro = CacheDataSource.Factory()
            .setCache(c)
            .setUpstreamDataSourceFactory(online)
            .setCacheWriteDataSinkFactory(null)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        return DataSource.Factory {
            val cached = if (isCacheDisabled(app)) ro.createDataSource() else rw.createDataSource()
            RoutingDataSource(cached, plain.createDataSource())
        }
    }

    private class RoutingDataSource(private val online: DataSource, private val plain: DataSource) : DataSource {
        private var cur: DataSource? = null

        override fun addTransferListener(transferListener: TransferListener) {
            online.addTransferListener(transferListener)
            plain.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val isOnline = dataSpec.uri.scheme == OnlineApi.SCHEME
            val ds = if (isOnline) online else plain
            cur = ds
            val spec = if (isOnline) dataSpec.buildUpon().setKey(keyFor(dataSpec.uri)).build() else dataSpec
            return ds.open(spec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            cur?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT

        override fun getUri(): Uri? = cur?.uri

        override fun getResponseHeaders(): Map<String, List<String>> = cur?.responseHeaders ?: emptyMap()

        override fun close() {
            try {
                cur?.close()
            } finally {
                cur = null
            }
        }
    }

    // ---------- индекс ----------

    private fun loadIndex(ctx: Context) {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            try {
                val f = File(ctx.applicationContext.cacheDir, INDEX)
                if (f.exists()) {
                    val o = JSONObject(f.readText())
                    val ks = o.keys()
                    while (ks.hasNext()) {
                        val k = ks.next()
                        val m = o.optJSONObject(k) ?: continue
                        meta[k] = Meta(
                            m.optString("id").ifEmpty { idOf(k) },
                            m.optString("title"),
                            m.optString("artist"),
                            m.optString("cover"),
                            m.optString("ext")
                        )
                    }
                }
            } catch (e: Exception) {
            }
            loaded = true
        }
    }

    /** Запись индекса откладывается и пишется одним файлом из фонового потока: очередь из сотен треков не даёт сотен записей. */
    private fun scheduleSave(ctx: Context) {
        val app = ctx.applicationContext
        if (!savePending.compareAndSet(false, true)) return
        io.execute {
            try {
                Thread.sleep(800)
            } catch (e: InterruptedException) {
            }
            savePending.set(false)
            try {
                if (meta.size > INDEX_MAX) pruneIndex(app)
                val o = JSONObject()
                for ((k, m) in meta) {
                    o.put(
                        k,
                        JSONObject()
                            .put("id", m.id)
                            .put("title", m.title)
                            .put("artist", m.artist)
                            .put("cover", m.cover)
                            .put("ext", m.ext)
                    )
                }
                val f = File(app.cacheDir, INDEX)
                val tmp = File(app.cacheDir, "$INDEX.tmp")
                tmp.writeText(o.toString())
                if (!tmp.renameTo(f)) f.writeText(o.toString())
            } catch (e: Exception) {
            }
        }
    }

    /** Индекс разросся: остаются только записи, чьи треки реально лежат в кэше. */
    private fun pruneIndex(ctx: Context) {
        val c = get(ctx) ?: return
        val have = c.keys.toHashSet()
        for (k in meta.keys.toList()) if (k !in have) meta.remove(k)
    }

    /** Запоминает данные онлайн-трека для списка кэша. Вызывается при постановке трека в очередь; дешёвый вызов. */
    fun note(ctx: Context, t: Track) {
        if (!t.online) return
        loadIndex(ctx)
        val k = key(t.id, OnlineStreams.quality)
        val old = meta[k]
        if (old != null && old.title == t.title && old.artist == t.artist && old.cover == t.cover) return
        meta[k] = Meta(t.id, t.title, t.artist, t.cover, old?.ext.orEmpty())
        scheduleSave(ctx)
    }

    /** Запоминает формат (расширение) потока, который лёг в кэш: по нему «Скачать» даёт файлу правильный тип. */
    fun noteExt(ctx: Context, id: String, quality: Int, ext: String) {
        if (id.isEmpty() || ext.isEmpty()) return
        loadIndex(ctx)
        val k = key(id, quality)
        val old = meta[k]
        if (old != null && old.ext == ext) return
        meta[k] = Meta(id, old?.title.orEmpty(), old?.artist.orEmpty(), old?.cover.orEmpty(), ext)
        scheduleSave(ctx)
    }

    // ---------- список, размеры, удаление (для Настроек) ----------

    /** Сколько места занимает весь кэш, байт. */
    fun totalBytes(ctx: Context): Long = get(ctx)?.cacheSpace ?: 0L

    /** Закэшированные онлайн-треки с размером на диске; сначала те, что лежат целиком. */
    fun list(ctx: Context): List<Entry> {
        val c = get(ctx) ?: return emptyList()
        loadIndex(ctx)
        val out = ArrayList<Entry>()
        for (k in c.keys.toList()) {
            if (!k.startsWith(PREFIX)) continue
            val bytes = c.getCachedSpans(k).sumOf { it.length }
            if (bytes <= 0L) continue
            val id = idOf(k)
            val m = meta[k] ?: meta.values.firstOrNull { it.id == id && it.title.isNotEmpty() }
            val len = ContentMetadata.getContentLength(c.getContentMetadata(k))
            val full = len > 0L && c.isCached(k, 0L, len)
            out.add(Entry(k, id, m?.title.orEmpty().ifEmpty { id }, m?.artist.orEmpty(), m?.cover.orEmpty(), bytes, full))
        }
        return out.sortedWith(compareByDescending<Entry> { it.full }.thenBy { it.title.lowercase() })
    }

    /** Удаляет один трек из кэша (по ключу кэша). */
    fun remove(ctx: Context, key: String) {
        val c = get(ctx) ?: return
        try {
            c.removeResource(key)
        } catch (e: Exception) {
        }
        meta.remove(key)
        scheduleSave(ctx)
    }

    /** Удаляет трек из кэша во всех качествах. */
    fun removeTrack(ctx: Context, id: String) {
        val c = get(ctx) ?: return
        for (k in c.keys.toList()) {
            if (k.startsWith(PREFIX) && idOf(k) == id) {
                try {
                    c.removeResource(k)
                } catch (e: Exception) {
                }
                meta.remove(k)
            }
        }
        scheduleSave(ctx)
    }

    /** Полная очистка кэша онлайн-треков. Скачанные и локальные файлы не затрагиваются. */
    fun clear(ctx: Context) {
        val c = get(ctx) ?: return
        for (k in c.keys.toList()) {
            try {
                c.removeResource(k)
            } catch (e: Exception) {
            }
        }
        meta.clear()
        scheduleSave(ctx)
    }

    // ---------- «Скачать» из кэша ----------

    /** Расширение файла, если трек в этом качестве закэширован на 100% и формат известен; иначе null (качать из сети). */
    fun fullExt(ctx: Context, id: String, quality: Int): String? {
        val c = get(ctx) ?: return null
        loadIndex(ctx)
        val k = key(id, quality)
        val len = ContentMetadata.getContentLength(c.getContentMetadata(k))
        if (len <= 0L || !c.isCached(k, 0L, len)) return null
        return meta[k]?.ext?.takeIf { it.isNotEmpty() }
    }

    /**
     * Копирует закэшированный трек в out без сети (только чтение из кэша). onProgress: 0..99.
     * Бросает IOException, если в кэше трека нет целиком: вызывающий тогда качает из сети.
     */
    fun copyTo(ctx: Context, id: String, quality: Int, out: OutputStream, onProgress: (Int) -> Unit) {
        val c = get(ctx) ?: throw IOException("Кэша нет")
        val k = key(id, quality)
        val total = ContentMetadata.getContentLength(c.getContentMetadata(k))
        if (total <= 0L || !c.isCached(k, 0L, total)) throw IOException("Трек не закэширован целиком")
        val ds = CacheDataSource.Factory().setCache(c).createDataSource()
        val spec = DataSpec.Builder()
            .setUri(Uri.parse("${OnlineApi.SCHEME}://t?id=${Uri.encode(id)}"))
            .setKey(k)
            .build()
        var done = 0L
        var last = -1
        DataSourceInputStream(ds, spec).use { ins ->
            val buf = ByteArray(32 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                done += n
                val pc = (done * 99L / total).toInt()
                if (pc != last) {
                    last = pc
                    onProgress(pc)
                }
            }
        }
        if (done != total) throw IOException("Кэш прочитан не полностью")
    }
}
