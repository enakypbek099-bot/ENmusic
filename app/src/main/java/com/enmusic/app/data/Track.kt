package com.enmusic.app.data

data class Track(
    val id: String,
    val uri: String,
    val fname: String,
    val title: String,
    val artist: String,
    val genre: String,
    val fav: Boolean = false,
    val lib: Boolean = true,
    val ord: Long = 0L,
    val q: String = "",
    val exp: Boolean = false,
    val atmos: Boolean = false
) {
    val ext: String get() = fname.substringAfterLast('.', "").lowercase()
}
