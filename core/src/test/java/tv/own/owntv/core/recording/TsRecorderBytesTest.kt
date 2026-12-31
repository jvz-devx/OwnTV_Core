package tv.own.owntv.core.recording

import android.content.ContextWrapper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.allocatedBy
import tv.own.owntv.core.storage.MediaTarget
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.PMT_PID
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.VIDEO_PID
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.packet
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.patPayload
import tv.own.owntv.core.timeshift.TsCutterTest.Companion.pmtPayload
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Random

/** A recording's bytes, pinned: made with the recorder as it was before its buffers were reused. */
class TsRecorderBytesTest {

    private val dir = Files.createTempDirectory("recorder-bytes").toFile()
    private val file = File(dir, "News.ts")

    @After
    fun cleanUp() { dir.deleteRecursively() }

    private fun output(limit: Long? = null, open: (MediaTarget) -> OutputStream = { it.openOutput(append = true) }) =
        RecordingOutput(MediaTarget.Path(file), RecordingParts(ContextWrapper(null), MediaTarget.Path(file)), limit, open)

    /** Tables every second, a keyframe every two, [filler] packets of noise behind each picture's first. */
    private fun ts(from: Long, until: Long, seed: Long, filler: Int, dirty: Boolean = false): ByteArray {
        val random = Random(seed)
        val out = ByteArrayOutputStream()
        val noise = ByteArray(184)
        for (ms in from until until step 500) {
            if (ms % 1_000 == 0L) {
                out.write(packet(pid = 0, pusi = true, payload = patPayload()))
                out.write(packet(pid = PMT_PID, pusi = true, payload = pmtPayload()))
            }
            out.write(packet(pid = VIDEO_PID, pusi = true, rai = ms % 2_000 == 0L, pcrMs = ms))
            repeat(filler) {
                random.nextBytes(noise)
                out.write(packet(pid = VIDEO_PID, pusi = false, payload = noise))
            }
            if (dirty && random.nextInt(4) == 0) out.write(ByteArray(1 + random.nextInt(300)).also(random::nextBytes))
        }
        return out.toByteArray()
    }

    private fun record(memory: TsJoin, output: RecordingOutput, bytes: ByteArray, seed: Long) {
        val recorder = TsRecorder(memory, output, { 0L })
        val random = Random(seed)
        // One array for every read, as the engine has it: nothing may be kept of it behind a feed.
        val buffer = ByteArray(64 * 1024)
        var at = 0
        while (at < bytes.size) {
            val n = minOf(1 + random.nextInt(buffer.size), bytes.size - at)
            System.arraycopy(bytes, at, buffer, 0, n)
            recorder.feed(buffer, n)
            at += n
        }
        output.close()
    }

    private fun digest(): String {
        val sha = MessageDigest.getInstance("SHA-256")
        val files = dir.listFiles().orEmpty().sortedBy { it.name }
        files.forEach { sha.update(it.name.toByteArray()); sha.update(it.readBytes()) }
        return "${files.size} files, ${files.sumOf { it.length() }} bytes, " + sha.digest().take(8).joinToString("") { "%02x".format(it) }
    }

    @Test
    fun `three connections come out byte for byte as before`() {
        val memory = TsJoin()
        val output = output(limit = 700_000)
        record(memory, output, ts(0, 60_000, seed = 1, filler = 40), seed = 11)
        record(memory, output, ts(30_000, 120_000, seed = 2, filler = 40, dirty = true), seed = 12)
        record(memory, output, ts(100_000, 160_000, seed = 3, filler = 40), seed = 13)
        assertEquals("4 files, 2576916 bytes, f9dd274a8cade378", digest())
    }

    @Test
    fun `another kind of stream on the second connection comes out as before`() {
        val memory = TsJoin()
        val output = output()
        record(memory, output, ts(0, 20_000, seed = 4, filler = 40), seed = 14)
        val noise = ByteArray(1_500_000).also(Random(5)::nextBytes)
        for (i in noise.indices) if (noise[i] == 0x47.toByte()) noise[i] = 0
        record(memory, output, noise, seed = 15)
        assertEquals("1 files, 1815840 bytes, 801eeacc304b67d4", digest())
    }

    @Test
    fun `a recording that was joined goes on without new buffers`() {
        val memory = TsJoin()
        val nowhere = object : OutputStream() {
            override fun write(b: Int) = Unit
            override fun write(b: ByteArray, off: Int, len: Int) = Unit
        }
        val output = output { nowhere }
        record(memory, output, ts(0, 20_000, seed = 6, filler = 40), seed = 16)
        val again = ts(10_000, 130_000, seed = 7, filler = 200)
        val allocated = allocatedBy { record(memory, output, again, seed = 17) }
        assertTrue("$allocated bytes for ${again.size}", allocated < again.size / 20)
    }
}
