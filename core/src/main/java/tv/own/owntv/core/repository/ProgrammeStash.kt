package tv.own.owntv.core.repository

import android.util.Log
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile

/**
 * The programmes a saved guide gives for each channel, held back until the whole file is read: a channel's
 * old rows make way for all its new ones at once. Matching a whole lineup asks for hundreds of thousands,
 * more than the heap of a small box holds, so beyond [limit] rows they wait in a file in [dir].
 *
 * Rows have no id and no content hash here, and come back without.
 */
internal class ProgrammeStash(
    private val dir: File,
    private val limit: Int = LIMIT,
    private val freeSpace: () -> Long = dir::getUsableSpace,
    private val openFile: (File) -> RandomAccessFile = { RandomAccessFile(it, "rw") },
) : Closeable {
    private class Waiting {
        val rows = ArrayList<EpgProgrammeEntity>()
        /** Its stretches of the file: start, length in bytes and number of rows, three numbers each. */
        var filed = LongArray(0)
    }

    private val byChannel = HashMap<String, Waiting>()
    private var held = 0
    private var file: RandomAccessFile? = null
    private var end = 0L
    /** No room for the file. The rest stays in memory, as everything did before there was one. */
    private var noFile = false

    val channels: Set<String> get() = byChannel.keys

    fun add(row: EpgProgrammeEntity) {
        byChannel.getOrPut(row.epgChannelId) { Waiting() }.rows.add(row)
        if (++held >= limit && !noFile) moveToFile()
    }

    private fun moveToFile() {
        val stretches = HashMap<Waiting, LongArray>()
        try {
            // The database takes about as much again when these rows are stored, mostly on the same storage.
            if (freeSpace() < RESERVE + end) throw IOException("Little storage left")
            val target = file ?: open().also { file = it }
            target.seek(end)
            val out = DataOutputStream(
                object : OutputStream() {
                    override fun write(b: Int) = target.write(b)
                    override fun write(b: ByteArray, off: Int, len: Int) = target.write(b, off, len)
                }.buffered(BUFFER),
            )
            var start = end
            for (waiting in byChannel.values) {
                if (waiting.rows.isEmpty()) continue
                for (row in waiting.rows) out.writeRow(row)
                val stop = end + out.size()
                stretches[waiting] = longArrayOf(start, stop - start, waiting.rows.size.toLong())
                start = stop
            }
            out.flush()
            end = start
        } catch (e: IOException) {
            Log.w("ProgrammeStash", "Guide rows stay in memory: ${e.message}")
            noFile = true
            // What did get written is of no use, and the database needs the room.
            runCatching { file?.setLength(end) }
            return
        }
        for ((waiting, stretch) in stretches) {
            waiting.filed += stretch
            waiting.rows.clear()
            waiting.rows.trimToSize()
        }
        held = 0
    }

    /** Deleted as soon as it is open: it lives on until it is closed, also when the app is killed. */
    private fun open(): RandomAccessFile {
        val path = File.createTempFile("guide", null, dir)
        return try { openFile(path) } finally { path.delete() }
    }

    /** The rows of [channel] in the order they were added. */
    fun rows(channel: String): List<EpgProgrammeEntity> {
        val waiting = byChannel[channel] ?: return emptyList()
        if (waiting.filed.isEmpty()) return waiting.rows
        val rows = ArrayList<EpgProgrammeEntity>()
        val from = checkNotNull(file)
        for (i in waiting.filed.indices step 3) {
            val bytes = ByteArray(waiting.filed[i + 1].toInt())
            from.seek(waiting.filed[i])
            from.readFully(bytes)
            val input = DataInputStream(ByteArrayInputStream(bytes))
            repeat(waiting.filed[i + 2].toInt()) { rows.add(input.readRow(channel)) }
        }
        rows.addAll(waiting.rows)
        return rows
    }

    override fun close() {
        file?.close()
    }

    private fun DataOutputStream.writeRow(row: EpgProgrammeEntity) {
        writeLong(row.sourceId)
        writeLong(row.startMs)
        writeLong(row.stopMs)
        writeText(row.title)
        writeOptional(row.description) { writeText(it) }
        writeOptional(row.categories) { writeText(it) }
        writeOptional(row.year) { writeInt(it) }
        writeOptional(row.rating) { writeText(it) }
        writeOptional(row.lengthMin) { writeInt(it) }
        writeOptional(row.episode) { writeText(it) }
    }

    private fun DataInputStream.readRow(channel: String) = EpgProgrammeEntity(
        sourceId = readLong(),
        epgChannelId = channel,
        startMs = readLong(),
        stopMs = readLong(),
        title = readText(),
        description = readOptional { readText() },
        categories = readOptional { readText() },
        year = readOptional { readInt() },
        rating = readOptional { readText() },
        lengthMin = readOptional { readInt() },
        episode = readOptional { readText() },
    )

    private inline fun <T : Any> DataOutputStream.writeOptional(value: T?, write: (T) -> Unit) {
        writeBoolean(value != null)
        if (value != null) write(value)
    }

    private inline fun <T : Any> DataInputStream.readOptional(read: () -> T): T? = if (readBoolean()) read() else null

    /** `writeUTF` keeps every char as it is, also half of a surrogate pair, but takes 65,535 bytes at most. */
    private fun DataOutputStream.writeText(text: String) {
        writeInt(text.length)
        for (from in text.indices step PIECE) writeUTF(text.substring(from, minOf(from + PIECE, text.length)))
    }

    private fun DataInputStream.readText(): String {
        val length = readInt()
        if (length == 0) return ""
        val first = readUTF()
        if (first.length == length) return first
        return buildString(length) {
            append(first)
            while (this.length < length) append(readUTF())
        }
    }

    private companion object {
        /** Two weeks of guide for some fifty channels: one match or a handful never touches the file. */
        const val LIMIT = 20_000
        /** Storage left to the database and the rest of the box. */
        const val RESERVE = 200L * 1024 * 1024
        const val PIECE = 0xFFFF / 3
        const val BUFFER = 1 shl 16
    }
}
