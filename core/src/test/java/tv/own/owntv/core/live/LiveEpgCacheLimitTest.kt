package tv.own.owntv.core.live

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.entity.ChannelEntity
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

/** The two guide caches end at 500 channels, and the channel used longest ago is the one that goes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LiveEpgCacheLimitTest {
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

    @After
    fun close() = db.close()

    @Test
    fun `now and next`() = holdsFiveHundred { reader.nowNext(it, SectionCustomizations(), 0) }

    @Test
    fun `the rows of the guide`() = holdsFiveHundred { reader.providerProgrammes(it, SectionCustomizations(), 0) }

    private fun holdsFiveHundred(ask: suspend (ChannelEntity) -> Unit) = runBlocking {
        db.sourceDao().insert(SourceEntity(id = 1, name = "P", type = SourceType.XTREAM, url = "http://h", username = "u", password = "p", createdAt = 1))
        suspend fun channel(id: Int) = ask(ChannelEntity(id = id.toLong(), sourceId = 1, name = "C$id", streamUrl = "u", remoteId = "$id"))

        for (id in 1..500) channel(id)
        channel(1) // used again, so channel 2 is now the oldest
        assertEquals((1..500).map { "$it" }, asked.toList())
        asked.clear()

        channel(501)
        for (id in listOf(1, 3, 500, 501)) channel(id)
        assertEquals("all but the oldest are still there", listOf("501"), asked.toList())
        channel(2)
        assertEquals(listOf("501", "2"), asked.toList())
    }
}
