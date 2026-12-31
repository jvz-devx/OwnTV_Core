package tv.own.owntv.core.live

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.epg.EpgSourceStore
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.parser.XtreamClient
import tv.own.owntv.core.stalker.StalkerAuthManager
import tv.own.owntv.core.stalker.StalkerClient
import tv.own.owntv.core.stalker.StreamUrlResolver
import java.util.concurrent.ConcurrentLinkedQueue

/** What Live TV reads of the stored guide, and that the quick question never reaches the provider. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LiveEpgStoredTest {
    private val db = jvmTestDatabase()

    /** The channels the provider was asked about, in order. */
    private val asked = ConcurrentLinkedQueue<String>()
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        asked += chain.request().url.queryParameter("stream_id").orEmpty()
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body("""{"epg_listings":[]}""".toResponseBody("application/json".toMediaType())).build()
    }.build()
    private val reader = StalkerClient(http).let { stalker ->
        LiveEpgReader(
            db.epgDao(), EpgSourceStore(RuntimeEnvironment.getApplication()), db.sourceDao(), XtreamClient(HttpClient(http)),
            StreamUrlResolver(StalkerAuthManager(stalker), stalker),
        )
    }
    private val channel = ChannelEntity(id = 1, sourceId = 1, name = "C1", streamUrl = "u", remoteId = "1", epgChannelId = "one")
    private val cust = SectionCustomizations()

    @After
    fun close() = db.close()

    @Test
    fun `the quick question answers from the stored guide and nothing else`() = runBlocking<Unit> {
        insertSource()
        assertNull(reader.storedNowNext(channel, cust, 0))
        insertGuide()
        val quick = reader.storedNowNext(channel, cust, 0)
        assertEquals("Now", quick?.now?.title)
        assertEquals("Next", quick?.next?.title)
        assertEquals(emptyList<String>(), asked.toList())
        assertSame("the full question after it finds the same answer", quick, reader.nowNext(channel, cust, 0, withPast = false))
    }

    @Test
    fun `the quick question gives the kept answer of the provider`() = runBlocking<Unit> {
        insertSource()
        val full = reader.nowNext(channel, cust, 0)
        assertNotNull(full)
        assertSame(full, reader.storedNowNext(channel, cust, 0))
        assertEquals(listOf("1"), asked.toList())
    }

    @Test
    fun `an answer without the past is not given to who asks for it`() = runBlocking<Unit> {
        insertGuide()
        val short = reader.nowNext(channel, cust, 0, withPast = false)
        assertEquals("Now", short?.now?.title)
        assertNull(short?.previous)
        assertNull(short?.coverageDays)
        val whole = reader.nowNext(channel, cust, 0)
        assertEquals("Before", whole?.previous?.title)
        assertEquals(2, whole?.coverageDays)
        assertSame("but the other way round it is", whole, reader.nowNext(channel, cust, 0, withPast = false))
    }

    @Test
    fun `the programmes to rewind to come with or without their text`() = runBlocking<Unit> {
        insertGuide()
        val archived = channel.copy(catchup = true, catchupDays = 7)
        val whole = reader.catchupProgrammes(archived, cust, 0, listOf(1))
        assertEquals(listOf("Now", "Before", "Old"), whole.map { it.title })
        assertEquals("About Now", whole.first().description)
        val short = reader.catchupProgrammes(archived, cust, 0, listOf(1), withText = false)
        assertEquals(whole.map { it.copy(description = null) }, short)
    }

    private suspend fun insertSource() =
        db.sourceDao().insert(SourceEntity(id = 1, name = "P", type = SourceType.XTREAM, url = "http://h", username = "u", password = "p", createdAt = 1))

    /** Two days of guide, with something on air now. */
    private suspend fun insertGuide() {
        val hour = 3_600_000L
        val now = System.currentTimeMillis()
        fun row(title: String, from: Long, to: Long) =
            EpgProgrammeEntity(sourceId = 1, epgChannelId = "one", startMs = now + from * hour, stopMs = now + to * hour, title = title, description = "About $title")
        db.epgDao().upsertProgrammes(listOf(row("Old", -48, -47), row("Before", -2, -1), row("Now", -1, 1), row("Next", 1, 2)))
    }
}
