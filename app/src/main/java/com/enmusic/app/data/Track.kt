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
    val artistId: Long = 0L,
    // ReplayGain 2.0 / EBU R128 из тегов файла. NaN: тега нет. Gain в дБ (опора -18 LUFS), peak линейный.
    val rgTrackGain: Float = Float.NaN,
    val rgTrackPeak: Float = Float.NaN,
    val rgAlbumGain: Float = Float.NaN,
    val rgAlbumPeak: Float = Float.NaN
) {
    val ext: String get() = fname.substringAfterLast('.', "").lowercase()
}
