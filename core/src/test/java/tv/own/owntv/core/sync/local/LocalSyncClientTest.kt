package tv.own.owntv.core.sync.local

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.URI
import java.nio.file.Files
import java.util.Random
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/** What goes over the wire between two devices: the same bytes as ever, a piece at a time. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LocalSyncClientTest {

    private val dir = Files.createTempDirectory("local-sync").toFile()
    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    private val got = LinkedBlockingQueue<ByteArray>()
    @Volatile private var status = "200 OK"
    @Volatile private var answer = ByteArray(0)

    init {
        thread(isDaemon = true) {
            while (true) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                // A refused client hangs up in the middle of the answer.
                runCatching {
                    socket.use {
                        val input = it.getInputStream().buffered()
                        val length = headers(input)["content-length"]?.toInt() ?: 0
                        val body = ByteArrayOutputStream()
                        val buffer = ByteArray(8_192)
                        while (body.size() < length) body.write(buffer, 0, input.read(buffer, 0, minOf(buffer.size, length - body.size())))
                        got += body.toByteArray()
                        val head = "HTTP/1.1 $status\r\nContent-Length: ${answer.size}\r\nConnection: close\r\n\r\n"
                        it.getOutputStream().run { write(head.toByteArray()); write(answer); flush() }
                    }
                }
            }
        }
    }

    private fun headers(input: InputStream): Map<String, String> {
        val text = StringBuilder()
        while (!text.endsWith("\r\n\r\n")) text.append(input.read().toChar())
        return text.lines().filter { ':' in it }.associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
    }

    @After
    fun cleanUp() {
        server.close()
        dir.deleteRecursively()
    }

    private val client = LocalSyncClient()

    @Test
    fun `a backup is sent as the text the other side has always read`() = runBlocking {
        for (size in listOf(1, 2, 3, 24_575, 24_576, 24_577, 700_000)) {
            val bytes = ByteArray(size).also(Random(size.toLong())::nextBytes)
            val file = File(dir, "out.own").apply { writeBytes(bytes) }
            assertTrue(client.send("127.0.0.1", server.localPort, "pin", file).isSuccess)
            val expected = "data:application/octet-stream;base64," + android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            assertEquals(expected, got.take().toString(Charsets.UTF_8))
        }
    }

    @Test
    fun `a backup deleted or replaced while connecting is still sent as it was`() = runBlocking {
        val bytes = ByteArray(100_000).also(Random(2)::nextBytes)
        val file = File(dir, "out.own")
        val expected = "data:application/octet-stream;base64," + android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        for (replacement in listOf(null, ByteArray(100_000), ByteArray(5))) {
            file.writeBytes(bytes)
            var connecting = 0
            whileConnecting({
                connecting++
                file.delete()
                if (replacement != null) file.writeBytes(replacement)
            }) { client.send("127.0.0.1", server.localPort, "pin", file).getOrThrow() }
            assertEquals(1, connecting)
            assertEquals(expected, got.take().toString(Charsets.UTF_8))
        }
    }

    /** The connection asks for a proxy just before it is made, on the thread that sends. */
    private inline fun whileConnecting(crossinline change: () -> Unit, send: () -> Unit) {
        val before = ProxySelector.getDefault()
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> = listOf(Proxy.NO_PROXY).also { change() }
            override fun connectFailed(uri: URI, address: SocketAddress, error: IOException) = Unit
        })
        try { send() } finally { ProxySelector.setDefault(before) }
    }

    @Test
    fun `a backup is fetched whole, and nothing is left of one that was refused or empty`() = runBlocking {
        val into = File(dir, "in.own")
        answer = ByteArray(700_000).also(Random(1)::nextBytes)
        assertEquals(into, client.fetch("127.0.0.1", server.localPort, "pin", into).getOrThrow())
        assertArrayEquals(answer, into.readBytes())

        status = "401 Unauthorized"
        assertEquals(401, (client.fetch("127.0.0.1", server.localPort, "pin", into).exceptionOrNull() as LocalSyncHttpException).code)
        assertFalse(into.exists())
        status = "200 OK"
        answer = ByteArray(0)
        assertTrue(client.fetch("127.0.0.1", server.localPort, "pin", into).isFailure)
        assertFalse(into.exists())
    }
}
