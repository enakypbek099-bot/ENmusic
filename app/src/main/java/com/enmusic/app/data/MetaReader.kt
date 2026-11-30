package com.enmusic.app.data

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri

data class Meta(val title: String?, val artist: String?, val genre: String?)

object MetaReader {
    fun read(ctx: Context, uri: Uri): Meta {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(ctx, uri)
            val genre = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE)
                ?.replace(Regex("\\(\\d+\\)"), "")
                ?.trim()
                ?.takeIf { it.isNotEmpty() && !it.all { c -> c.isDigit() } }
            Meta(
                title = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.trim()?.takeIf { it.isNotEmpty() },
                artist = (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                    ?: r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST))?.trim()?.takeIf { it.isNotEmpty() },
                genre = genre
            )
        } catch (e: Exception) {
            Meta(null, null, null)
        } finally {
            try {
                r.release()
            } catch (e: Exception) {
            }
        }
    }
}
