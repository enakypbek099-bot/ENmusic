package com.enmusic.app

import com.enmusic.app.data.OnlineApi

sealed class Sheet {
    data class SongMenu(val id: String) : Sheet()
    data class AddToPlaylist(val id: String) : Sheet()
    data class NewPlaylist(val firstId: String?) : Sheet()
    data class RenamePlaylist(val plId: String) : Sheet()
    data class PlaylistMenu(val plId: String) : Sheet()
    data class PickTracks(val plId: String) : Sheet()
    data class EditSong(val id: String) : Sheet()

    /** Выбор исполнителя, когда найдено несколько разных одноимённых артистов (у каждого свой id). */
    data class PickArtist(val name: String, val artists: List<OnlineApi.Artist>) : Sheet()
}
