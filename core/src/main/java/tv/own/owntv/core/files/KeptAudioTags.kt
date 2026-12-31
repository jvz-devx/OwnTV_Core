package tv.own.owntv.core.files

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.LruCache
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * What was read from music files: the texts of many, the covers only up to [coverBytes] together. The texts
 * are kept once per file whatever cover was asked for, and also whether the file has a cover at all, so a
 * file without one is not opened again to look for it.
 *
 * The last [LARGE_COVERS] covers stay however large they are: a page of large tiles would otherwise lose a
 * cover before it is scrolled back to. That is 25 MB at the most, with covers of 720 px.
 */
internal class KeptAudioTags(
    private val coverBytes: Int = 8 * 1024 * 1024,
    files: Int = 400,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {

    /** [tags] never hold the cover. [hasCover] is null until somebody asked for it. */
    private class Kept(val tags: AudioTags, val hasCover: Boolean?)

    private data class FileCover(val file: LocalFile, val px: Int)
    private data class AlbumCover(val artist: String, val album: String)

    private val texts = LruCache<LocalFile, Kept>(files)
    private val covers = object : LruCache<Any, Bitmap>(coverBytes) {
        override fun sizeOf(key: Any, value: Bitmap): Int = minOf(value.allocationByteCount, coverBytes / LARGE_COVERS)
    }

    /** When a file could not be read. */
    private val unreadable = LruCache<LocalFile, Long>(files)

    /** A page of music asks for all its files at once; more than two at a time only fight over the disk. */
    private val opening = Semaphore(2)

    /** What is kept of [file], or else what [open] reads from it. Empty when it cannot be read. */
    suspend fun read(file: LocalFile, coverPx: Int, open: () -> AudioTags): AudioTags =
        get(file, coverPx) ?: opening.withPermit {
            get(file, coverPx) ?: runCatching(open).fold(
                onSuccess = { it.also { put(file, coverPx, it) } },
                onFailure = {
                    unreadable.put(file, now())
                    texts.get(file)?.tags ?: NOTHING
                },
            )
        }

    /** Null when the file has to be opened: never read, or its cover is not kept in this size. */
    fun get(file: LocalFile, coverPx: Int): AudioTags? {
        val kept = texts.get(file)
        if (kept != null) {
            if (coverPx <= 0 || kept.hasCover == false) return kept.tags
            covers.get(FileCover(file, coverPx))?.let { return kept.tags.copy(artwork = it) }
        }
        val failedAt = unreadable.get(file) ?: return null
        return if (now() - failedAt < TRY_AGAIN_MS) kept?.tags ?: NOTHING else null
    }

    fun put(file: LocalFile, coverPx: Int, tags: AudioTags) {
        val cover = tags.artwork
        unreadable.remove(file)
        texts.put(file, Kept(tags.copy(artwork = null), if (coverPx > 0) cover != null else texts.get(file)?.hasCover))
        if (cover != null) covers.put(FileCover(file, coverPx), cover)
    }

    fun albumCover(artist: String, album: String): Bitmap? = covers.get(AlbumCover(artist, album))

    fun putAlbumCover(artist: String, album: String, cover: Bitmap) {
        covers.put(AlbumCover(artist, album), cover)
    }

    /** Not recycled: a page may still be drawing one. */
    fun dropCovers() = covers.evictAll()

    private companion object {
        const val LARGE_COVERS = 12

        /** Long enough not to open a damaged file with every pass of the list, short enough for a drive just plugged in. */
        const val TRY_AGAIN_MS = 30_000L

        val NOTHING = AudioTags(null, null, null, null, null)
    }
}
