package tv.own.owntv.core.backup

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tv.own.owntv.core.allocatedBy
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.util.Random

/** A backup is written while it is packed; what comes out is read by the same code as before. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BackupPackTest {

    private val file = File(Files.createTempDirectory("pack").toFile(), "backup.own")
    private val random = Random(1)
    private fun noise(size: Int) = ByteArray(size).also(random::nextBytes)

    // Two-unit characters at odd places, so that some lie across the end of a writer's buffer.
    private val json = (0 until 40_000).joinToString("", "{\"names\":\"", "\"}") { if (it % 3 == 0) "\uD83D\uDCFA" else "\u00E9n" }
    private val payload = BackupContainer.Payload(
        json,
        BackupContainer.Asset("background_1.jpg", noise(3_000_000)),
        mapOf("1_a.srt" to noise(70_000), "2_b.srt" to ByteArray(0)),
        mapOf("1_profile_1.jpg" to noise(50_000)),
    )

    private fun assertSame(read: BackupContainer.Payload) {
        assertEquals(json, read.json)
        assertEquals(payload.wallpaper, read.wallpaper)
        assertEquals(payload.subtitles.keys.toList(), read.subtitles.keys.toList())
        payload.subtitles.forEach { (name, bytes) -> assertArrayEquals(bytes, read.subtitles[name]) }
        payload.avatars.forEach { (name, bytes) -> assertArrayEquals(bytes, read.avatars[name]) }
    }

    @Test
    fun `a plain and a sealed backup hold what went in, and leave no half file`() {
        BackupManager.writeAtomically(file) { BackupContainer.pack(payload, null, it) }
        assertEquals(BackupContainer.Kind.CONTAINER, BackupContainer.probe(file))
        assertSame(BackupContainer.open(file))
        BackupManager.writeAtomically(file) { BackupContainer.pack(payload, "hunter2", it) }
        assertEquals(BackupContainer.Kind.ENCRYPTED_CONTAINER, BackupContainer.probe(file))
        assertSame(BackupContainer.open(file, "hunter2"))
        val before = file.readBytes()
        val failed = runCatching { BackupManager.writeAtomically(file) { it.write(1); error("disk full") } }
        assertTrue(failed.isFailure)
        assertArrayEquals(before, file.readBytes())
        assertEquals(setOf("backup.own", "backup.own.bak"), file.parentFile!!.list()!!.toSet())
    }

    @Test
    fun `packing makes no copies it does not need`() {
        val nowhere = object : OutputStream() {
            override fun write(b: Int) = Unit
            override fun write(b: ByteArray, off: Int, len: Int) = Unit
        }
        BackupContainer.pack(payload, "warm", nowhere)
        val plain = allocatedBy { BackupContainer.pack(payload, null, nowhere) }
        val sealed = allocatedBy { BackupContainer.pack(payload, "hunter2", nowhere) }
        assertTrue("$plain", plain < 1_000_000)
        // Most of this is the PC's own cipher; it was 47 MB with the copies.
        assertTrue("$sealed", sealed < 32_000_000)
    }

}
