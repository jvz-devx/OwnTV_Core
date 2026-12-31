package tv.own.owntv.core.database.dao

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tv.own.owntv.core.database.entity.DownloadEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.model.DownloadReason
import tv.own.owntv.core.model.DownloadStatus
import tv.own.owntv.core.model.MediaType

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WaitingDownloadTest {
    private val db = jvmTestDatabase()

    @After
    fun close() = db.close()

    @Test
    fun `only a download that is still in the queue is said to wait, and nothing else in its row changes`() = runBlocking {
        db.profileDao().insert(ProfileEntity(id = 1, name = "Me", avatarColor = 0))
        for (status in DownloadStatus.entries) {
            val row = DownloadEntity(
                id = 1, profileId = 1, mediaType = MediaType.MOVIE, itemId = 7, title = "Film", streamUrl = "u",
                status = status, downloadedBytes = 5, totalBytes = 9, createdAt = 1, updatedAt = 1,
            )
            db.downloadDao().upsert(row)
            db.downloadDao().updateReasonWhilePending(1, DownloadReason.WAITING_FOR_WATCHING, timestamp = 2)
            val pending = status == DownloadStatus.QUEUED || status == DownloadStatus.RUNNING
            assertEquals(if (pending) row.copy(reason = DownloadReason.WAITING_FOR_WATCHING, updatedAt = 2) else row, db.downloadDao().getById(1))
        }
    }
}
