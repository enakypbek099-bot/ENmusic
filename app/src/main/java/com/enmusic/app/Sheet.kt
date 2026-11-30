package com.enmusic.app

sealed class Sheet {
    data class SongMenu(val id: String) : Sheet()
    data class AddToPlaylist(val id: String) : Sheet()
    data class NewPlaylist(val firstId: String?) : Sheet()
    data class RenamePlaylist(val plId: String) : Sheet()
    data class PlaylistMenu(val plId: String) : Sheet()
    data class PickTracks(val plId: String) : Sheet()
    data class EditSong(val id: String) : Sheet()
}
