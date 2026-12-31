package tv.own.owntv.core.home

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.customize.CategoryLockView
import tv.own.owntv.core.customize.CategoryUnlockSession
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.EpisodeEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.PlaybackProgressEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.ProfileSourceCrossRef
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.epg.EpgSourceStore
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.launcher.LauncherContinuationItem
import tv.own.owntv.core.launcher.LauncherContinuationKind
import tv.own.owntv.core.launcher.LauncherRecommendationPlanner
import tv.own.owntv.core.launcher.LauncherWatchNextType
import tv.own.owntv.core.live.GuideReader
import tv.own.owntv.core.live.LiveEpgReader
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.parser.XtreamClient
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.stalker.StalkerAuthManager
import tv.own.owntv.core.stalker.StalkerClient
import tv.own.owntv.core.stalker.StreamUrlResolver
import kotlin.random.Random

/** Continue watching stops reading once it has ten items, and they are the ten that reading everything gave. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ContinueWatchingTest {
    private val app = RuntimeEnvironment.getApplication()
    private val db = jvmTestDatabase()
    private val settings = SettingsRepository(app, LocaleStore.from(app))
    private val store = CustomizationStore(app, CategoryLockView(settings, CategoryUnlockSession(), db.categoryDao(), db.profileDao()))
    private val planner = LauncherRecommendationPlanner(
        db.sourceDao(), db.movieDao(), db.seriesDao(), db.progressDao(), db.categoryDao(), db.profileDao(), store, settings,
    )
    private val random = Random(21)

    private data class Item(val kind: LauncherContinuationKind, val from: Long, val to: Long, val at: Long, val type: LauncherWatchNextType)

    private fun LauncherContinuationItem.brief() = Item(kind, sourceItemId, targetItemId, lastEngagementAt, watchNextType)

    /** Categories 1-3 of each section: an ordinary one, one that is locked in some tests, an adult one. */
    private fun categoryId(source: Long, type: MediaType, n: Int) = source * 100 + type.ordinal * 10 + n

    @Before
    fun fill() = runBlocking<Unit> {
        store.importAll(emptyMap())
        settings.setCustomizePin(1, null)
        settings.setDefaultSource(-1)
        for (type in listOf(MediaType.MOVIE, MediaType.SERIES)) settings.setHistoryEnabled(1, type, true)
        db.profileDao().insert(ProfileEntity(id = 1, name = "Me", avatarColor = 0))
        db.profileDao().insert(ProfileEntity(id = 2, name = "Kid", avatarColor = 0, isKids = true))
        for (s in 1L..3L) {
            db.sourceDao().insert(SourceEntity(id = s, name = "P$s", type = SourceType.M3U, url = "http://h/$s", createdAt = s))
            for (type in listOf(MediaType.MOVIE, MediaType.SERIES)) {
                db.categoryDao().insertAll(listOf("Action", "Drama", "XXX").mapIndexed { i, name -> CategoryEntity(id = categoryId(s, type, i + 1), sourceId = s, mediaType = type, name = name, remoteId = "$i") })
            }
        }
        // The third playlist belongs to nobody here.
        for (profile in 1L..2L) for (s in 1L..2L) db.sourceDao().link(ProfileSourceCrossRef(profile, s))
        fun category(source: Long, type: MediaType) = random.nextInt(0, 4).takeIf { it > 0 }?.let { categoryId(source, type, it) }
        db.movieDao().insertAll((1L..150L).map { id -> (id % 3 + 1).let { s -> MovieEntity(id = id, sourceId = s, categoryId = category(s, MediaType.MOVIE), name = "Film $id", streamUrl = "u", remoteId = "$id") } })
        db.seriesDao().insertSeries((1L..40L).map { id -> (id % 3 + 1).let { s -> SeriesEntity(id = id, sourceId = s, categoryId = category(s, MediaType.SERIES), name = "Show $id", remoteId = "$id") } })
        db.seriesDao().upsertEpisodes(
            (1L..40L).flatMap { show ->
                (0..5).map { EpisodeEntity(id = show * 10 + it, seriesId = show, seasonNumber = if (it == 0) 0 else 1, episodeNumber = it, name = "E$it", streamUrl = "u", remoteId = "${show * 10 + it}") }
            },
        )
        // 200 positions a profile, saved in no order of time; every fourth film shares its moment with an episode.
        val items = (1L..150L).shuffled(random).take(90).map { MediaType.MOVIE to it } +
            (1L..40L).flatMap { show -> (0..5).map { MediaType.EPISODE to show * 10 + it } }.shuffled(random).take(108) +
            listOf(MediaType.MOVIE to 9_999L, MediaType.EPISODE to 9_999L)
        for (profile in 1L..2L) for ((i, item) in items.shuffled(random).withIndex()) {
            val (type, id) = item
            val at = 1_000L + if (type == MediaType.MOVIE) i / 4 * 4 else i
            db.progressDao().save(PlaybackProgressEntity(profileId = profile, mediaType = type, itemId = id, positionMs = random.nextLong(0, 140_000), durationMs = if (random.nextInt(12) == 0) 0 else 100_000, updatedAt = at))
        }
    }

    @After
    fun close() = db.close()

    /** What reading every saved position gave: the rules as they were written before. */
    private suspend fun readingEverything(profile: Long, movieSources: Set<Long>, seriesSources: Set<Long>): List<Item> {
        val all = db.progressDao().getAllOnce().filter { it.profileId == profile }
        val movies = all.filter { it.mediaType == MediaType.MOVIE }.mapNotNull { p ->
            val movie = db.movieDao().getById(p.itemId)?.takeIf { it.sourceId in movieSources } ?: return@mapNotNull null
            if (!planner.isCategoryVisibleToProfile(profile, movie.categoryId) || !planner.eligibleForWatchNext(p.positionMs, p.durationMs)) return@mapNotNull null
            Item(LauncherContinuationKind.MOVIE, movie.id, movie.id, p.updatedAt, LauncherWatchNextType.CONTINUE)
        }
        val latest = LinkedHashMap<Long, PlaybackProgressEntity>()
        for (p in all.filter { it.mediaType == MediaType.EPISODE }) {
            val show = db.seriesDao().getEpisodeById(p.itemId)?.let { db.seriesDao().getSeriesById(it.seriesId) } ?: continue
            if (show.sourceId !in seriesSources || !planner.isCategoryVisibleToProfile(profile, show.categoryId)) continue
            if (latest[show.id].let { it == null || p.updatedAt >= it.updatedAt }) latest[show.id] = p
        }
        val episodes = latest.mapNotNull { (show, p) ->
            val list = planner.orderedEpisodes(show)
            val at = list.indexOfFirst { it.id == p.itemId }
            val complete = planner.isCompleted(p)
            if (!complete && !planner.eligibleForWatchNext(p.positionMs, p.durationMs)) return@mapNotNull null
            if (complete && at == list.lastIndex) return@mapNotNull null
            Item(LauncherContinuationKind.EPISODE, p.itemId, if (complete) list[at + 1].id else p.itemId, p.updatedAt, if (complete) LauncherWatchNextType.NEXT else LauncherWatchNextType.CONTINUE)
        }
        return (movies + episodes).sortedByDescending { it.at }.take(10)
    }

    private suspend fun planned(profile: Long) = planner.buildContinuationItems(profile).map { it.brief() }

    @Test
    fun `the same ten items, also with locks and for a child`() = runBlocking {
        val mine = setOf(1L, 2L)
        val open = planned(1)
        assertEquals(readingEverything(1, mine, mine), open)
        assertEquals(10, open.size)
        assertEquals("films and shows, a next episode among them", 3, open.map { it.kind to it.type }.distinct().size)

        assertEquals(readingEverything(2, mine, mine), planned(2))

        settings.setCustomizePin(1, "1234")
        for (s in mine) for (type in listOf(MediaType.MOVIE, MediaType.SERIES)) for (key in listOf("0", "2")) store.setCategoryLocked(1, type, "$s:$key", locked = true)
        val locked = planned(1)
        assertEquals(readingEverything(1, mine, mine), locked)
        assertTrue("the locks took something out", locked != open)

        settings.setHistoryEnabled(1, MediaType.MOVIE, false)
        assertEquals(readingEverything(1, emptySet(), mine), planned(1))
        settings.setHistoryEnabled(1, MediaType.MOVIE, true)
        settings.setHistoryEnabled(1, MediaType.SERIES, false)
        assertEquals(readingEverything(1, mine, emptySet()), planned(1))
        settings.setHistoryEnabled(1, MediaType.MOVIE, false)
        assertEquals(emptyList<Item>(), planned(1))
    }

    @Test
    fun `Home leaves out what is hidden or in another playlist, and uses the names the user gave`() = runBlocking {
        val http = OkHttpClient()
        val stalker = StalkerClient(http)
        val epgSources = EpgSourceStore(app)
        val live = LiveEpgReader(db.epgDao(), epgSources, db.sourceDao(), XtreamClient(HttpClient(http)), StreamUrlResolver(StalkerAuthManager(stalker), stalker))
        val home = HomeFeedReader(
            planner, db.movieDao(), db.seriesDao(), db.channelDao(), db.categoryDao(), store, db.sourceDao(), settings, db.profileDao(), db.trendingDao(),
            GuideReader(db.epgDao(), epgSources, db.sourceDao(), live),
        )
        suspend fun HomeFeed.ids() = (continueMovies + continueSeries).map { it.brief() }.sortedByDescending { it.at }.toSet()
        suspend fun sourceOf(item: Item) =
            if (item.kind == LauncherContinuationKind.MOVIE) db.movieDao().getById(item.from)!!.let { Triple(it.sourceId, it.categoryId, it.id) }
            else db.seriesDao().getSeriesById(db.seriesDao().getEpisodeById(item.to)!!.seriesId)!!.let { Triple(it.sourceId, it.categoryId, it.id) }

        val ten = planned(1)
        val all = home.load(1)
        assertEquals(ten.toSet(), all.ids())
        assertEquals(ten.map { it.at }, all.heroItems.map { it.lastEngagementAt })
        assertEquals(ten.map { it.to }, all.heroItems.map { if (it is HeroItem.SeriesHero) it.episode.id else (it as HeroItem.MovieHero).movie.id })

        settings.setDefaultSource(2)
        assertEquals(ten.filter { sourceOf(it).first == 2L }.toSet(), home.load(1).ids())
        settings.setDefaultSource(77)
        assertEquals("a playlist that is gone counts as none chosen", ten.toSet(), home.load(1).ids())

        val film = ten.first { it.kind == LauncherContinuationKind.MOVIE }.let { db.movieDao().getById(it.from)!! }
        val show = sourceOf(ten.first { it.kind == LauncherContinuationKind.EPISODE })
        store.setItemHidden(1, MediaType.MOVIE, "${film.sourceId}:${film.id}", film.name, hidden = true)
        store.setCategoryHidden(1, MediaType.SERIES, "2:0", hidden = true)
        store.renameItem(1, MediaType.SERIES, "${show.first}:${show.third}", "Mine")
        val hidden = home.load(1)
        val left = ten.filter { it.kind == LauncherContinuationKind.MOVIE && it.from != film.id || it.kind == LauncherContinuationKind.EPISODE && sourceOf(it).second != categoryId(2, MediaType.SERIES, 1) }
        assertEquals(left.toSet(), hidden.ids())
        assertTrue(left.size < ten.size)
        assertEquals(left.size, hidden.heroItems.size)
        assertEquals(if (show.second == categoryId(2, MediaType.SERIES, 1)) 0 else 1, hidden.continueSeries.count { it.containerTitle == "Mine" })
        assertEquals(planned(2).toSet(), home.load(2).ids())
    }
}
