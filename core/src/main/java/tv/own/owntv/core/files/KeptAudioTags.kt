package tv.own.owntv.core.files

import android.graphics.Bitmap
import android.util.LruCache

/**
 * What was read from music files: the texts of many, the covers only up to [coverBytes] together. The texts
 * are kept once per file whatever cover was asked for, and also whether the file has a cover at all, so a
 * file without one is not opened again to look for it.
 */
internal class KeptAudioTags(coverBytes: Int = 8 * 1024 * 1024, files: Int = 400) {

    /** [tags] never hold the cover. [hasCover] is null until somebody asked for it. */
    private class Kept(val tags: AudioTags, val hasCover: Boolean?)

    private data class FileCover(val file: LocalFile, val px: Int)
    private data class AlbumCover(val artist: String, val album: String)

    private val texts = LruCache<LocalFile, Kept>(files)
    private val covers = object : LruCache<Any, Bitmap>(coverBytes) {
        override fun sizeOf(key: Any, value: Bitmap): Int = value.allocationByteCount
    }

    /** Null when the file has to be opened: never read, or its cover is not kept in this size. */
    fun get(file: LocalFile, coverPx: Int): AudioTags? {
        val kept = texts.get(file) ?: return null
        if (coverPx <= 0 || kept.hasCover == false) return kept.tags
        return covers.get(FileCover(file, coverPx))?.let { kept.tags.copy(artwork = it) }
    }

    fun put(file: LocalFile, coverPx: Int, tags: AudioTags) {
        val cover = tags.artwork
        texts.put(file, Kept(tags.copy(artwork = null), if (coverPx > 0) cover != null else texts.get(file)?.hasCover))
        if (cover != null) covers.put(FileCover(file, coverPx), cover)
    }

    fun albumCover(artist: String, album: String): Bitmap? = covers.get(AlbumCover(artist, album))

    fun putAlbumCover(artist: String, album: String, cover: Bitmap) {
        covers.put(AlbumCover(artist, album), cover)
    }

    /** Not recycled: a page may still be drawing one. */
    fun dropCovers() = covers.evictAll()
}
