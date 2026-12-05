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
    val atmos: Boolean = false,
    // Онлайн-трек (Apple Music / Deezer): в библиотеку не сохраняется, играет по ссылке enmusic-online://
    val online: Boolean = false,
    val cover: String = "",
    val dur: Long = 0L,
    val preview: String = "",
    val artistId: Long = 0L
) {
    val ext: String get() = fname.substringAfterLast('.', "").lowercase()
}
