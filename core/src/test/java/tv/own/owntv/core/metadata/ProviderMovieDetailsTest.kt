package tv.own.owntv.core.metadata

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
import org.robolectric.annotation.Config
import tv.own.owntv.core.database.dao.MovieDao
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.parser.XtreamClient

/** What a panel knows about a film fills the empty fields, and a panel that adds nothing causes no write. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProviderMovieDetailsTest {
    private val db = jvmTestDatabase()
    private var answer = "[]"
    private var writes = 0
    private val movies = object : MovieDao by db.movieDao() {
        override suspend fun fillDetails(id: Long, plot: String?, year: Int?, rating: Double?, durationSecs: Int?, backdropUrl: String?, posterUrl: String?) {
            writes++
            db.movieDao().fillDetails(id, plot, year, rating, durationSecs, backdropUrl, posterUrl)
        }
    }
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(answer.toResponseBody("application/json".toMediaType())).build()
    }.build()

    @After
    fun close() = db.close()

    @Test
    fun `only an answer that adds something is written`() = runBlocking {
        db.sourceDao().insert(SourceEntity(id = 1, name = "P", type = SourceType.XTREAM, url = "http://h", username = "u", password = "p", createdAt = 1))
        db.movieDao().insertAll((1L..3L).map { MovieEntity(id = it, sourceId = 1, name = "Film $it", streamUrl = "u", remoteId = "$it", year = 1999, plot = if (it == 2L) "" else null) })
        val details = ProviderMovieDetails(db.sourceDao(), XtreamClient(HttpClient(http)), movies)
        suspend fun film(id: Long) = db.movieDao().getById(id)!!

        answer = """{"info":[]}"""
        assertEquals(film(1), details.complete(film(1)))
        answer = """{"info":{"year":"2005","plot":""}}"""
        assertEquals("the list's own year stays", film(2), details.complete(film(2)))
        assertEquals(0, writes)

        answer = """{"info":{"plot":"A film.","year":"2005"}}"""
        val filled = details.complete(film(3))
        assertEquals(1, writes)
        assertEquals("A film." to 1999, filled.plot to filled.year)
        assertEquals(film(3), filled)
    }
}
