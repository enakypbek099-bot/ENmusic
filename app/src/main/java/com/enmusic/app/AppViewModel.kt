package com.enmusic.app

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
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
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.enmusic.app.data.MetaReader
import com.enmusic.app.data.Track
import com.enmusic.app.data.TrackStore
import com.enmusic.app.player.AudioRoute
import com.enmusic.app.player.PlaybackService
import com.enmusic.app.player.RouteDevice
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val store = TrackStore(app)
    private val mus = Regex(".*\\.(mp3|m4a|aac|flac|wav|ogg|opus|alac|ec3|eac3|ac3)$", RegexOption.IGNORE_CASE)
    private val bad = Regex(".*\\.(mp4|mkv|mov|avi|webm|3gp|jpe?g|png|gif|webp|heic|apk|pdf|zip)$", RegexOption.IGNORE_CASE)
    private val skipDir = Regex("^(\\.|android$|cache$|thumbnails?$)", RegexOption.IGNORE_CASE)
    private val smile = "\uD83D\uDE42"

    val tracks = mutableStateListOf<Track>()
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
    var scan by mutableStateOf<Pair<Int, Int>?>(null)
        private set
    var scanName by mutableStateOf("")
        private set
    var toastMsg by mutableStateOf("")
        private set
    var toastSeq by mutableIntStateOf(0)
        private set

    var route by mutableStateOf<RouteDevice?>(null)
        private set
    var devType by mutableStateOf<String?>(store.deviceType())
        private set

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
                        currentId = mediaItem?.mediaId
                    }

                    override fun onShuffleModeEnabledChanged(enabled: Boolean) {
                        shuffle = enabled
                    }
                })
                isPlaying = c.isPlaying
                currentId = c.currentMediaItem?.mediaId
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
                val p = c.currentPosition
                if (p != position) position = p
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
            if (changed) store.save(tracks.toList())
            if (redo) store.setMetaVersion(2)
        }
    }

    override fun onCleared() {
        audioMgr.unregisterAudioDeviceCallback(devCb)
        super.onCleared()
    }

    fun chooseDevType(k: String?) {
        devType = k
        store.setDeviceType(k)
    }

    fun toast(m: String) {
        toastMsg = m
        toastSeq++
    }

    fun play(list: List<Track>, id: String) {
        val c = controller ?: return
        val items = list.map { t ->
            MediaItem.Builder()
                .setMediaId(t.id)
                .setUri(t.uri)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(t.title)
                        .setArtist(t.artist)
                        .setArtworkUri(Uri.parse("content://com.enmusic.app.cover/${t.id}"))
                        .build()
                )
                .build()
        }
        c.setMediaItems(items, list.indexOfFirst { it.id == id }.coerceAtLeast(0), 0L)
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
        controller?.seekTo(ms.coerceAtLeast(0L))
        position = ms.coerceAtLeast(0L)
    }

    fun toggleShuffle() {
        shuffle = !shuffle
        controller?.shuffleModeEnabled = shuffle
        toast(if (shuffle) "Перемешивание включено" else "Перемешивание выключено")
    }

    fun toggleFav(id: String) {
        val i = tracks.indexOfFirst { it.id == id }
        if (i < 0) return
        tracks[i] = tracks[i].copy(fav = !tracks[i].fav)
        store.save(tracks.toList())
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
                toast("Ищу музыку\u2026")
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
        store.save(tracks.toList())
        withContext(Dispatchers.Main) {
            scanName = "Готово"
        }
        delay(500)
        withContext(Dispatchers.Main) {
            scan = null
        }
    }
}
