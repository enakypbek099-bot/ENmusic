package com.enmusic.app

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.enmusic.app.data.AnimatedArtwork
import com.enmusic.app.data.LyricsApi
import com.enmusic.app.data.LyricsParser
import com.enmusic.app.data.LyricsStore
import com.enmusic.app.data.MetaReader
import com.enmusic.app.data.CoverCache
import com.enmusic.app.data.OnlineApi
import com.enmusic.app.data.OnlineCover
import com.enmusic.app.data.OnlineDownload
import com.enmusic.app.data.OnlineHub
import com.enmusic.app.data.Translator
import com.enmusic.app.data.Playlist
import com.enmusic.app.data.PlaylistStore
import com.enmusic.app.data.Track
import com.enmusic.app.data.TrackStore
import com.enmusic.app.player.AudioRoute
import com.enmusic.app.player.OnlineStreams
import com.enmusic.app.player.PlaybackService
import com.enmusic.app.player.RouteDevice
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val SEEK_CONFIRM_MS = 1500L
private const val SEEK_PENDING_MAX_MS = 2000L
private const val SEEK_END_GUARD_MS = 1000L
private const val ARTIST_PREFIX = "artist:"

/** Сколько следующих онлайн-треков очереди предзагружается заранее. */
private const val AHEAD = 2
private const val BACK_JITTER_MS = 2500L
private const val BACK_JITTER_TICKS = 4

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val store = TrackStore(app)
    private val plStore = PlaylistStore(app)
    private val lyStore = LyricsStore(app)
    private val mus = Regex(".*\\.(mp3|m4a|aac|flac|wav|ogg|opus|alac|ec3|eac3|ac3)$", RegexOption.IGNORE_CASE)
    private val bad = Regex(".*\\.(mp4|mkv|mov|avi|webm|3gp|jpe?g|png|gif|webp|heic|apk|pdf|zip)$", RegexOption.IGNORE_CASE)
    private val skipDir = Regex("^(\\.|android$|cache$|thumbnails?$)", RegexOption.IGNORE_CASE)
    private val smile = "🙂"
    private val onlinePrefs = app.getSharedPreferences("enmusic_online", Context.MODE_PRIVATE)

    init {
        OnlineStreams.attach(app)
    }

    /** Онлайн-каталог: хиты, лучшие новые треки, рекомендации и жанры. Работает только при включённом «Онлайн сервисе». */
    val hub = OnlineHub(app, viewModelScope)

    /** Проценты скачивания онлайн-треков: id -> 0..100. */
    val dl = mutableStateMapOf<String, Int>()
    private var seenFallback = OnlineStreams.fallbackTick

    val tracks = mutableStateListOf<Track>()
    val playlists = mutableStateListOf<Playlist>()
    val plays = mutableStateMapOf<String, Int>()
    val queueIds = mutableStateListOf<String>()
    val lyrics = mutableStateMapOf<String, String>()
    val lyBusy = mutableStateListOf<String>()
    val trMap = mutableStateMapOf<String, Map<Int, String>>()
    val trBusy = mutableStateListOf<String>()

    var trOn by mutableStateOf(false)
        private set

    var onlineOn by mutableStateOf(onlinePrefs.getBoolean("on", false))
        private set

    /** Качество онлайн-потока: 0 Авто, 1 Низкое, 2 Среднее, 3 Высокое. Одно на все треки и скачивания. */
    var quality by mutableIntStateOf(OnlineStreams.quality)
        private set

    var animOn by mutableStateOf(AnimatedArtwork.enabled(app))
        private set

    var mdBusy by mutableStateOf(false)
        private set
    var mdInfo by mutableStateOf("")
        private set

    var currentId by mutableStateOf<String?>(null)
        private set
    var isPlaying by mutableStateOf(false)
        private set
    var shuffle by mutableStateOf(false)
        private set
    var position by mutableLongStateOf(0L)
        private set
    var duration by mutableLongStateOf(0L)
        private set

    // Ожидаемая позиция после перемотки: пока плеер её не подтвердил, ползунок не откатывается назад.
    private var pendingSeek = -1L
    private var pendingSeekAt = 0L

    // Защита от дёрганья таймера: короткие откаты назад во время обычного воспроизведения не показываем.
    private var backTicks = 0
    var scan by mutableStateOf<Pair<Int, Int>?>(null)
        private set
    var scanName by mutableStateOf("")
        private set
    var toastMsg by mutableStateOf("")
        private set
    var toastSeq by mutableIntStateOf(0)
        private set

    var plOpen by mutableStateOf<String?>(null)
        private set
    var sheet by mutableStateOf<Sheet?>(null)
        private set
    var searchQuery by mutableStateOf("")
    var searchTick by mutableIntStateOf(0)
        private set

    var route by mutableStateOf<RouteDevice?>(null)
        private set

    private var counted: String? = null
    private var controller: MediaController? = null
    private val audioMgr = app.getSystemService(AudioManager::class.java)
    private val devCb = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            route = AudioRoute.detect(getApplication<Application>())
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            route = AudioRoute.detect(getApplication<Application>())
        }
    }

    init {
        route = AudioRoute.detect(app)
        audioMgr.registerAudioDeviceCallback(devCb, Handler(Looper.getMainLooper()))
        tracks.addAll(store.load())
        playlists.addAll(plStore.load())
        plays.putAll(plStore.loadPlays())
        tracks.forEach { t -> lyStore.get(t.id)?.let { lyrics[t.id] = it } }
        if (onlineOn) ensureOnline()
        val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
        val future = MediaController.Builder(app, token).buildAsync()
        future.addListener({
            try {
                val c = future.get()
                controller = c
                c.repeatMode = Player.REPEAT_MODE_ALL
                c.shuffleModeEnabled = shuffle
                c.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(playing: Boolean) {
                        isPlaying = playing
                    }

                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        restoreOnline(mediaItem)
                        currentId = mediaItem?.mediaId
                        counted = null
                        noteArtistNow(currentId)
                        pendingSeek = -1L
                        backTicks = 0
                        autoLyrics(currentId)
                        prefetchAnim(currentId)
                        prefetchAhead()
                    }

                    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                        refreshQueue()
                    }

                    override fun onShuffleModeEnabledChanged(enabled: Boolean) {
                        shuffle = enabled
                    }
                })
                isPlaying = c.isPlaying
                restoreOnline(c.currentMediaItem)
                currentId = c.currentMediaItem?.mediaId
                autoLyrics(currentId)
                prefetchAnim(currentId)
                refreshQueue()
            } catch (e: Exception) {
            }
        }, ContextCompat.getMainExecutor(app))

        viewModelScope.launch {
            while (true) {
                delay(250)
                val c = controller ?: continue
                val d = c.duration
                val dd = if (d > 0 && d != C.TIME_UNSET) d else 0L
                if (dd != duration) duration = dd
                var p = c.currentPosition
                if (pendingSeek >= 0L) {
                    val waited = android.os.SystemClock.elapsedRealtime() - pendingSeekAt
                    if (kotlin.math.abs(p - pendingSeek) <= SEEK_CONFIRM_MS || waited > SEEK_PENDING_MAX_MS) {
                        pendingSeek = -1L
                    } else {
                        p = pendingSeek
                    }
                }
                if (pendingSeek < 0L && c.isPlaying && p < position && position - p <= BACK_JITTER_MS && backTicks < BACK_JITTER_TICKS) {
                    // кратковременный откат назад: ждём подтверждения несколько тиков, показываем прежнее значение
                    backTicks++
                    p = position
                } else {
                    backTicks = 0
                }
                if (p != position) position = p
                val ft = OnlineStreams.fallbackTick
                if (ft != seenFallback) {
                    seenFallback = ft
                    toast("Полная версия не найдена, трек пропущен")
                }
                val cid = currentId
                if (cid != null && c.isPlaying && p > 30000L && counted != cid) {
                    counted = cid
                    trackById(cid)?.let { hub.noteListened(it) }
                    plays[cid] = (plays[cid] ?: 0) + 1
                    plStore.savePlays(plays.toMap())
                }
            }
        }

        viewModelScope.launch(Dispatchers.IO) {
            val redo = store.metaVersion() < 2
            var changed = false
            for (t in tracks.toList()) {
                if (!redo && t.q.isNotEmpty()) continue
                val p = MetaReader.probe(app, Uri.parse(t.uri), t.ext)
                if (p.q == t.q && p.atmos == t.atmos && p.exp == t.exp) continue
                withContext(Dispatchers.Main) {
                    val i = tracks.indexOfFirst { it.id == t.id }
                    if (i >= 0) tracks[i] = tracks[i].copy(q = p.q, atmos = p.atmos, exp = p.exp)
                }
                changed = true
            }
            if (changed) saveTracks()
            if (redo) store.setMetaVersion(2)
        }
    }

    override fun onCleared() {
        audioMgr.unregisterAudioDeviceCallback(devCb)
        super.onCleared()
    }

    /** В память попадают и онлайн-треки очереди, но на диск сохраняется только то, что лежит на телефоне. */
    private fun saveTracks() {
        store.save(tracks.filter { !it.online })
    }

    /**
     * Онлайн-трек играет в плеере, но в tracks его нет (приложение пересоздалось, пока музыка шла в фоне).
     * Восстанавливаем его из каталога или из ссылки элемента очереди, чтобы MiniPlayer и NowPlaying не пропадали.
     */
    private fun restoreOnline(item: MediaItem?) {
        if (item == null) return
        val id = item.mediaId
        if (id.isEmpty() || tracks.any { it.id == id }) return
        val t = hub.find(id) ?: OnlineApi.fromItem(item) ?: return
        tracks.add(t)
    }

    private fun refreshQueue() {
        val c = controller ?: return
        val have = tracks.mapTo(HashSet()) { it.id }
        for (i in 0 until c.mediaItemCount) {
            val item = c.getMediaItemAt(i)
            if (item.mediaId !in have) restoreOnline(item)
        }
        val ids = (0 until c.mediaItemCount).map { c.getMediaItemAt(it).mediaId }
        if (ids != queueIds.toList()) {
            queueIds.clear()
            queueIds.addAll(ids)
        }
    }

    fun toast(m: String) {
        toastMsg = m
        toastSeq++
    }

    private val lyRetry = LyricsStore.WEEK

    private fun durOf(t: Track): Long {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(getApplication<Application>(), Uri.parse(t.uri))
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (e: Exception) {
            0L
        } finally {
            try {
                r.release()
            } catch (e: Exception) {
            }
        }
    }

    // ---------- Онлайн сервис ----------

    private fun seedNames(): List<String> = tracks
        .filter { it.lib && !it.online && it.artist.isNotBlank() && !it.artist.equals("Неизвестный", true) }
        .groupBy { it.artist }
        .entries
        .sortedByDescending { e -> e.value.sumOf { (plays[it.id] ?: 0) + (if (it.fav) 5 else 0) } }
        .take(5)
        .map { it.key }

    /** Загружает главную онлайн-каталога, если она ещё не загружена. */
    fun ensureOnline() {
        hub.ensureLoaded { seedNames() }
    }

    @JvmName("applyQuality")
    fun setQuality(q: Int) {
        OnlineStreams.setQuality(q)
        quality = OnlineStreams.quality
        toast(
            when (quality) {
                OnlineStreams.Q_LOW -> "Качество: низкое"
                OnlineStreams.Q_MID -> "Качество: среднее"
                OnlineStreams.Q_HIGH -> "Качество: высокое"
                else -> "Качество: авто"
            }
        )
    }

    // ---------- Страница артиста ----------

    /** Имя исполнителя, чьи треки сейчас играют со страницы артиста: его слушание сразу идёт в историю. */
    private var artistQueue: String? = null

    /** Открывает страницу артиста: полные треки исполнителя (Deezer + YouTube Music). */
    fun openArtist(name: String) {
        val n = name.trim()
        if (n.isEmpty() || n.equals("Неизвестный", true) || n.equals("Unknown", true)) return
        if (!onlineOn) {
            toast("Включите Онлайн сервис")
            return
        }
        hub.loadArtist(n)
        plOpen = ARTIST_PREFIX + n
    }

    fun isArtistPage(id: String): Boolean = id.startsWith(ARTIST_PREFIX)

    fun artistName(id: String): String = id.removePrefix(ARTIST_PREFIX)

    /** Играет треки со страницы артиста; исполнитель сразу попадает в историю рекомендаций. */
    fun playArtist(list: List<Track>, id: String) {
        val t = list.firstOrNull { it.id == id }
        play(list, id)
        val name = plOpen?.takeIf { isArtistPage(it) }?.let { artistName(it) } ?: return
        artistQueue = name
        if (t != null) hub.noteListened(t.copy(artist = name), hub.artistIdOf(name))
    }

    /** Следующий трек той же очереди артиста: исполнитель снова поднимается в истории сразу, не дожидаясь 30 секунд. */
    private fun noteArtistNow(id: String?) {
        val name = artistQueue ?: return
        val t = id?.let { trackById(it) } ?: return
        val a = t.artist.lowercase()
        val n = name.lowercase()
        if (a.contains(n) || n.contains(a)) hub.noteListened(t.copy(artist = name), hub.artistIdOf(name)) else artistQueue = null
    }

    fun toggleOnline() {
        onlineOn = !onlineOn
        onlinePrefs.edit().putBoolean("on", onlineOn).apply()
        if (onlineOn) {
            ensureOnline()
            toast("Онлайн сервис включён")
        } else {
            toast("Онлайн сервис выключен")
        }
    }

    fun isDownloaded(id: String): Boolean = tracks.any { it.id == id && !it.online }

    /** Удаляет скачанный файл с устройства; в онлайне снова появляется кнопка загрузки. */
    fun deleteDownload(id: String) {
        val t = tracks.firstOrNull { it.id == id && !it.online } ?: return
        val ctx = getApplication<Application>()
        val isCurrent = currentId == id
        val c = controller
        if (!isCurrent && c != null) {
            for (i in c.mediaItemCount - 1 downTo 0) {
                if (c.getMediaItemAt(i).mediaId == id) c.removeMediaItem(i)
            }
            refreshQueue()
        }
        OnlineDownload.delete(ctx, t)
        val i = tracks.indexOfFirst { it.id == id && !it.online }
        if (i >= 0) {
            if (isCurrent) {
                // Играющий трек остаётся в памяти как онлайн-версия, чтобы мини-плеер не пропал
                tracks[i] = t.copy(
                    uri = com.enmusic.app.data.OnlineApi.streamUri(t.id, t.artist, t.title, (t.dur / 1000L).toInt(), ""),
                    online = true,
                    lib = false
                )
            } else {
                tracks.removeAt(i)
            }
        }
        saveTracks()
        toast("Удалено с устройства")
    }

    /** Скачивает онлайн-трек в память приложения; готовый трек попадает в медиатеку и в «Оффлайн музыка». */
    fun download(t: Track) {
        if (!t.online) return
        if (isDownloaded(t.id)) {
            toast("Уже скачано")
            return
        }
        if (dl.containsKey(t.id)) return
        dl[t.id] = 0
        toast("Скачиваю: ${t.title}")
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val r = OnlineDownload.fetch(ctx, t) { pc ->
                    viewModelScope.launch(Dispatchers.Main) { if (dl.containsKey(t.id)) dl[t.id] = pc }
                }
                withContext(Dispatchers.Main) {
                    val i = tracks.indexOfFirst { it.id == r.id }
                    val have = if (i >= 0) tracks[i] else null
                    val fresh = r.copy(fav = have?.fav ?: false)
                    if (i >= 0) tracks[i] = fresh else tracks.add(fresh)
                    saveTracks()
                    CoverCache.invalidate(t.id)
                    dl.remove(t.id)
                    toast("Скачано: ${t.title}")
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    dl.remove(t.id)
                    toast("Не удалось скачать. Проверьте интернет.")
                }
            }
        }
    }

    fun toggleAnim() {
        animOn = !animOn
        AnimatedArtwork.setEnabled(getApplication<Application>(), animOn)
        if (animOn) {
            toast("Анимированная обложка включена")
            prefetchAnim(currentId)
        }
    }

    /** Заранее ищет анимированную обложку, чтобы она появилась сразу при открытии страницы. */
    private fun prefetchAnim(id: String?) {
        if (!animOn || id == null) return
        val t = tracks.firstOrNull { it.id == id } ?: return
        val ctx = getApplication<Application>()
        if (AnimatedArtwork.cached(ctx, id) != null) return
        viewModelScope.launch {
            val d = withContext(Dispatchers.IO) { durOf(t) }
            AnimatedArtwork.resolve(ctx, t, d)
        }
    }

    private fun isSynced(raw: String?): Boolean = raw?.let { LyricsParser.parse(it)?.synced } == true

    /** Новый текст принимается, если своего нет, или он с таймингами, или старый тоже без таймингов. */
    private fun acceptLyrics(id: String, got: String, force: Boolean): Boolean {
        val old = lyrics[id]
        val gotSynced = isSynced(got)
        if (old != null && isSynced(old) && !gotSynced) return false
        if (old != null && !force && !gotSynced) return false
        lyStore.put(id, got, false)
        lyrics[id] = got
        trMap.remove(id)
        return true
    }

    fun autoLyrics(id: String?) {
        if (id == null) return
        val have = lyrics[id]
        if (have != null) {
            if (lyStore.isUser(id) || isSynced(have)) return
            if (System.currentTimeMillis() - lyStore.stampAt(id) < lyRetry) return
        } else {
            val miss = lyStore.missAt(id)
            if (miss != 0L && System.currentTimeMillis() - miss < lyRetry) return
        }
        fetchLyrics(id, false)
    }

    fun fetchLyrics(id: String, force: Boolean) {
        val t = tracks.firstOrNull { it.id == id } ?: return
        if (id in lyBusy) return
        if (!force && lyStore.isUser(id)) return
        lyBusy.add(id)
        if (force) toast("Ищем текст…")
        viewModelScope.launch(Dispatchers.IO) {
            var net = true
            val got: String? = try {
                LyricsApi.fetch(t.title, t.artist, durOf(t))
            } catch (e: Exception) {
                net = false
                null
            }
            withContext(Dispatchers.Main) {
                lyBusy.remove(id)
                if (got != null) {
                    val changed = acceptLyrics(id, got, force)
                    if (!changed) lyStore.touch(id)
                    if (force) toast(if (changed) "Текст найден и обновлён" else "Текст уже самый точный")
                } else if (!net) {
                    if (force) toast("Нужен интернет")
                } else {
                    if (lyrics[id] != null) lyStore.touch(id) else lyStore.setMiss(id)
                    if (force) toast("Этой песни нет в открытых базах")
                }
            }
        }
    }

    fun toggleTr(id: String) {
        if (trOn) {
            trOn = false
            return
        }
        val d = lyrics[id]?.let { LyricsParser.parse(it) }
        if (d == null) {
            toast("Сначала добавьте текст")
            return
        }
        trOn = true
        ensureTranslation(id)
    }

    fun ensureTranslation(id: String) {
        if (!trOn || trMap.containsKey(id) || id in trBusy) return
        val raw = lyrics[id] ?: return
        val d = LyricsParser.parse(raw) ?: return
        val cached = lyStore.getTr(id, raw.length)
        if (cached != null) {
            trMap[id] = cached
            return
        }
        val idx = ArrayList<Int>()
        val tx = ArrayList<String>()
        d.lines.forEachIndexed { k, l ->
            if (l.text.isNotEmpty()) {
                idx.add(k)
                tx.add(l.text)
            }
        }
        if (tx.isEmpty()) return
        trBusy.add(id)
        toast("Перевожу…")
        viewModelScope.launch(Dispatchers.IO) {
            var failed = false
            val res = try {
                Translator.translate(tx)
            } catch (e: Exception) {
                failed = true
                null
            }
            withContext(Dispatchers.Main) {
                trBusy.remove(id)
                if (res == null || failed) {
                    trOn = false
                    toast("Не удалось перевести. Проверьте интернет.")
                } else if (res.second == "ru") {
                    trOn = false
                    toast("Текст уже на русском")
                } else {
                    val m = HashMap<Int, String>()
                    idx.forEachIndexed { n, k -> m[k] = res.first.getOrNull(n)?.trim() ?: "" }
                    lyStore.putTr(id, raw.length, m)
                    trMap[id] = m
                }
            }
        }
    }

    fun refreshMetadata() {
        if (mdBusy) return
        val list = tracks.filter { !it.online }
        if (list.isEmpty()) {
            toast("Сначала добавьте песни")
            return
        }
        mdBusy = true
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            var lyFound = 0
            var cvFound = 0
            var net = true
            val now = System.currentTimeMillis()
            for ((i, t) in list.withIndex()) {
                withContext(Dispatchers.Main) { mdInfo = "${i + 1} / ${list.size} · ${t.title}" }
                var dur = -1L
                var fails = 0

                // Текст: свой и текст с таймингами не трогаем; без таймингов или без текста ищем заново,
                // но не чаще раза в неделю.
                val have = lyrics[t.id]
                val needLy = !lyStore.isUser(t.id) && !isSynced(have) && run {
                    val last = if (have != null) lyStore.stampAt(t.id) else lyStore.missAt(t.id)
                    last == 0L || now - last >= lyRetry
                }
                if (needLy) {
                    dur = durOf(t)
                    try {
                        val got = LyricsApi.fetch(t.title, t.artist, dur)
                        if (got != null) {
                            val changed = withContext(Dispatchers.Main) { acceptLyrics(t.id, got, false) }
                            if (changed) lyFound++ else lyStore.touch(t.id)
                        } else if (have != null) {
                            lyStore.touch(t.id)
                        } else {
                            lyStore.setMiss(t.id)
                        }
                    } catch (e: Exception) {
                        fails++
                    }
                }

                // Обложка: скачанная хранится и не удаляется; проверка не чаще раза в неделю.
                val coverDue = !OnlineCover.has(ctx, t.id) && now - OnlineCover.checkedAt(ctx, t.id) >= lyRetry
                if (coverDue) {
                    if (dur < 0L) dur = durOf(t)
                    try {
                        if (OnlineCover.update(ctx, t, dur)) {
                            File(ctx.cacheDir, "cover_${t.id}.jpg").delete()
                            withContext(Dispatchers.Main) { CoverCache.invalidate(t.id) }
                            cvFound++
                        }
                    } catch (e: Exception) {
                        fails++
                    }
                }
                if (fails >= 2) {
                    net = false
                    break
                }
            }
            withContext(Dispatchers.Main) {
                mdBusy = false
                mdInfo = ""
                toast(
                    if (!net && lyFound == 0 && cvFound == 0) "Нужен интернет"
                    else "Готово: тексты $lyFound, обложки $cvFound"
                )
            }
        }
    }

    fun openPlaylist(id: String) {
        plOpen = id
    }

    fun closePlaylist() {
        plOpen = null
    }

    fun openSheet(s: Sheet) {
        sheet = s
    }

    fun closeSheet() {
        sheet = null
    }

    fun focusSearch() {
        searchTick++
    }

    fun trackById(id: String): Track? = tracks.firstOrNull { it.id == id }

    fun isUserPl(id: String): Boolean =
        id != "q" && id != "fav" && id != "all" && id != "offline" && id != "topnew" && !isArtistPage(id)

    /** Подпись под названием на странице списка. */
    fun plSubtitle(id: String): String = when (id) {
        "q" -> "Текущая очередь"
        "offline" -> "Всё, что можно слушать без интернета"
        "topnew" -> "Онлайн каталог"
        else -> if (isArtistPage(id)) "Исполнитель" else "Мой плейлист"
    }

    fun plName(id: String): String = when (id) {
        "q" -> "Очередь"
        "all" -> "Вся библиотека"
        "fav" -> "Избранное"
        "offline" -> "Оффлайн музыка"
        "topnew" -> "Лучшие новые треки"
        else -> if (isArtistPage(id)) artistName(id) else playlists.firstOrNull { it.id == id }?.name ?: ""
    }

    fun plTracks(id: String): List<Track> = when (id) {
        "q" -> queueIds.mapNotNull { trackById(it) }.filter { it.lib || it.online }
        "offline" -> tracks.filter { it.lib && !it.online }
            .sortedWith(
                compareByDescending<Track> { it.fav }
                    .thenByDescending { plays[it.id] ?: 0 }
                    .thenByDescending { it.ord }
            )
        "topnew" -> hub.boost(hub.top.toList()).map { t -> tracks.firstOrNull { it.id == t.id && !it.online } ?: t }
        "fav" -> tracks.filter { it.lib && it.fav }
        "all" -> tracks.filter { it.lib }.sortedByDescending { plays[it.id] ?: 0 }
        else -> if (isArtistPage(id)) {
            hub.artistTracks(artistName(id)).map { t -> tracks.firstOrNull { it.id == t.id && !it.online } ?: t }
        } else {
            playlists.firstOrNull { it.id == id }?.ids?.mapNotNull { trackById(it) } ?: emptyList()
        }
    }

    /** Идёт ли загрузка страницы артиста. */
    fun plLoading(id: String): Boolean = isArtistPage(id) && hub.artistLoading(artistName(id))

    fun topOf(list: List<Track>): Track? {
        var b: Track? = null
        for (t in list) {
            if (b == null || (plays[t.id] ?: 0) > (plays[b.id] ?: 0)) b = t
        }
        return b
    }

    private fun savePl() {
        plStore.save(playlists.toList())
    }

    fun createPlaylist(name: String, firstId: String?): String {
        val id = UUID.randomUUID().toString()
        val n = name.trim().ifEmpty { "Новый плейлист" }
        val first = firstId?.takeIf { trackById(it)?.online != true }
        playlists.add(Playlist(id, n, if (first != null) listOf(first) else emptyList()))
        savePl()
        return id
    }

    fun renamePlaylist(id: String, name: String) {
        val i = playlists.indexOfFirst { it.id == id }
        if (i < 0) return
        val n = name.trim()
        if (n.isEmpty()) return
        playlists[i] = playlists[i].copy(name = n)
        savePl()
    }

    fun deletePlaylist(id: String) {
        playlists.removeAll { it.id == id }
        savePl()
        if (plOpen == id) plOpen = null
        sheet = null
    }

    fun togglePl(plId: String, trackId: String) {
        if (trackById(trackId)?.online == true) {
            toast("Сначала скачайте трек")
            return
        }
        val i = playlists.indexOfFirst { it.id == plId }
        if (i < 0) return
        val p = playlists[i]
        val ids = if (trackId in p.ids) p.ids.filter { it != trackId } else p.ids + trackId
        playlists[i] = p.copy(ids = ids)
        savePl()
    }

    fun removeFromPlaylist(plId: String, trackId: String) {
        val i = playlists.indexOfFirst { it.id == plId }
        if (i < 0) return
        playlists[i] = playlists[i].copy(ids = playlists[i].ids.filter { it != trackId })
        savePl()
        toast("Удалено из плейлиста")
    }

    fun applyPick(plId: String, sel: Set<String>) {
        val i = playlists.indexOfFirst { it.id == plId }
        if (i < 0) return
        val keep = playlists[i].ids.filter { it in sel }.toMutableList()
        tracks.filter { it.lib }.forEach {
            if (it.id in sel && it.id !in keep) keep.add(it.id)
        }
        playlists[i] = playlists[i].copy(ids = keep)
        savePl()
    }

    fun saveListAsPlaylist(listId: String) {
        val ids = plTracks(listId).filter { !it.online }.map { it.id }
        if (ids.isEmpty()) {
            toast("Сначала скачайте треки")
            return
        }
        playlists.add(Playlist(UUID.randomUUID().toString(), plName(listId), ids))
        savePl()
        toast("Плейлист сохранён")
    }

    private fun updateTrack(id: String, f: (Track) -> Track) {
        val i = tracks.indexOfFirst { it.id == id }
        if (i < 0) return
        tracks[i] = f(tracks[i])
        saveTracks()
    }

    fun libAdd(id: String) {
        val cur = trackById(id)
        if (cur != null && cur.online) {
            // Онлайн-трек в медиатеку попадает только скачанным
            download(cur)
            return
        }
        updateTrack(id) { it.copy(lib = true) }
        toast("Добавлено в медиатеку")
    }

    fun libRemove(id: String) {
        updateTrack(id) { it.copy(lib = false) }
        toast("Удалено из медиатеки")
    }

    fun editSong(id: String, title: String, artist: String, genre: String) {
        val a = title.trim()
        val b = artist.trim()
        val g = genre.trim()
        updateTrack(id) {
            it.copy(
                title = if (a.isNotEmpty()) a else it.title,
                artist = if (b.isNotEmpty()) b else it.artist,
                genre = if (g.isNotEmpty()) g else it.genre
            )
        }
    }

    /** Заранее ищет ссылки онлайн-треков списка: с позиции from и двух следующих (по кругу). */
    private fun warmOnline(list: List<Track>, from: Int) {
        if (list.isEmpty()) return
        for (k in 0..AHEAD) {
            val t = list[(from + k) % list.size]
            if (t.online) OnlineStreams.prefetch(t.id, t.artist, t.title, (t.dur / 1000L).toInt())
        }
    }

    /** Пока играет текущий трек, ссылки двух следующих онлайн-треков очереди уже ищутся: следующий стартует мгновенно. */
    private fun prefetchAhead() {
        val c = controller ?: return
        val n = c.mediaItemCount
        if (n < 2) return
        val first = c.nextMediaItemIndex
        if (first < 0) return
        for (k in 0 until AHEAD) {
            val item = c.getMediaItemAt((first + k) % n)
            val t = OnlineApi.fromItem(item) ?: continue
            OnlineStreams.prefetch(t.id, t.artist, t.title, (t.dur / 1000L).toInt())
        }
    }

    fun play(list: List<Track>, id: String) {
        val c = controller ?: return
        counted = null
        artistQueue = null
        // Скачанный трек играет из файла, а не из интернета
        val src = list.map { t ->
            if (t.online) tracks.firstOrNull { it.id == t.id && !it.online } ?: t else t
        }
        val ids = src.map { it.id }
        val idx = ids.indexOf(id).coerceAtLeast(0)
        // ссылки выбранного и двух следующих онлайн-треков ищутся параллельно с запуском плеера
        warmOnline(src, idx)
        if (c.mediaItemCount == ids.size && ids == queueIds.toList()) {
            c.seekTo(idx, 0L)
            c.repeatMode = Player.REPEAT_MODE_ALL
            c.prepare()
            c.play()
            return
        }
        // Онлайн-треки очереди временно живут в tracks, чтобы плеер, текст и обложка находили их по id
        for (t in src) if (t.online && tracks.none { it.id == t.id }) tracks.add(t)
        val keep = ids.toHashSet()
        val cur = currentId
        tracks.removeAll { it.online && it.id !in keep && it.id != cur }
        val items = src.map { t ->
            MediaItem.Builder()
                .setMediaId(t.id)
                .setUri(t.uri)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(t.title)
                        .setArtist(t.artist)
                        .setArtworkUri(
                            if (t.online && t.cover.isNotEmpty()) Uri.parse(t.cover)
                            else Uri.parse("content://com.enmusic.app.cover/${t.id}")
                        )
                        .build()
                )
                .build()
        }
        c.setMediaItems(items, idx, 0L)
        c.repeatMode = Player.REPEAT_MODE_ALL
        c.prepare()
        c.play()
    }

    fun togglePlay() {
        val c = controller ?: return
        if (c.isPlaying) c.pause() else c.play()
    }

    fun next() {
        controller?.seekToNextMediaItem()
    }

    fun prev() {
        controller?.seekToPreviousMediaItem()
    }

    fun seekTo(ms: Long) {
        val c = controller ?: return
        val d = c.duration
        // Не даём прыгнуть к самому концу: иначе плеер считает трек законченным и переключает на следующий.
        val maxPos = if (d > 0L && d != C.TIME_UNSET) (d - SEEK_END_GUARD_MS).coerceAtLeast(0L) else Long.MAX_VALUE
        val target = ms.coerceIn(0L, maxPos)
        pendingSeek = target
        pendingSeekAt = android.os.SystemClock.elapsedRealtime()
        c.seekTo(target)
        position = target
    }

    fun toggleShuffle() {
        shuffle = !shuffle
        controller?.shuffleModeEnabled = shuffle
        toast(if (shuffle) "Перемешивание включено" else "Перемешивание выключено")
    }

    fun toggleFav(id: String) {
        updateTrack(id) { it.copy(fav = !it.fav) }
    }

    fun addUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            val good = uris.filter { u ->
                val name = DocumentFile.fromSingleUri(app, u)?.name ?: u.lastPathSegment ?: ""
                val type = (app.contentResolver.getType(u) ?: "").lowercase()
                if (type.startsWith("image/") || type.startsWith("video/") || bad.matches(name)) {
                    false
                } else {
                    type.startsWith("audio/") || mus.matches(name)
                }
            }
            if (good.isEmpty()) {
                withContext(Dispatchers.Main) {
                    toast("Музыка не найдена $smile")
                }
                return@launch
            }
            importUris(good, true)
        }
    }

    fun scanTree(tree: Uri) {
        val app = getApplication<Application>()
        try {
            app.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) {
        }
        viewModelScope.launch(Dispatchers.IO) {
            withContext(Dispatchers.Main) {
                toast("Ищу музыку…")
            }
            val root = DocumentFile.fromTreeUri(app, tree)
            val found = ArrayList<Uri>()
            if (root != null) walk(root, found, 0)
            if (found.isEmpty()) {
                withContext(Dispatchers.Main) {
                    toast("Музыка не найдена $smile")
                }
                return@launch
            }
            importUris(found, false)
        }
    }

    private fun walk(dir: DocumentFile, out: MutableList<Uri>, depth: Int) {
        if (depth > 8) return
        for (f in dir.listFiles()) {
            val name = f.name ?: continue
            if (f.isDirectory) {
                if (!skipDir.containsMatchIn(name)) walk(f, out, depth + 1)
            } else if (mus.matches(name)) {
                out.add(f.uri)
            }
        }
    }

    private suspend fun importUris(uris: List<Uri>, persist: Boolean) {
        val app = getApplication<Application>()
        val have = tracks.map { it.uri }.toHashSet()
        val fresh = uris.filter { it.toString() !in have }
        if (fresh.isEmpty()) {
            withContext(Dispatchers.Main) {
                toast("Новых песен нет $smile")
            }
            return
        }
        withContext(Dispatchers.Main) {
            scan = 0 to fresh.size
            scanName = ""
        }
        var n = 0
        var ord = System.currentTimeMillis()
        for (u in fresh) {
            if (persist) {
                try {
                    app.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (e: Exception) {
                }
            }
            val name = DocumentFile.fromSingleUri(app, u)?.name ?: u.lastPathSegment ?: "track"
            val base = name.substringBeforeLast('.')
            val ext = name.substringAfterLast('.', "").lowercase()
            val parts = base.split(" - ")
            val m = MetaReader.read(app, u)
            val p = MetaReader.probe(app, u, ext)
            val t = Track(
                id = UUID.randomUUID().toString(),
                uri = u.toString(),
                fname = name,
                title = (m.title ?: if (parts.size > 1) parts.drop(1).joinToString(" - ") else base).trim(),
                artist = m.artist ?: if (parts.size > 1) parts[0].trim() else "Неизвестный",
                genre = m.genre ?: "Моя музыка",
                ord = ord++,
                q = p.q,
                exp = p.exp,
                atmos = p.atmos
            )
            n++
            withContext(Dispatchers.Main) {
                tracks.add(t)
                scan = n to fresh.size
                scanName = name
            }
        }
        saveTracks()
        withContext(Dispatchers.Main) {
            scanName = "Готово"
        }
        delay(500)
        withContext(Dispatchers.Main) {
            scan = null
        }
    }
}
