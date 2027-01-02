package tv.own.owntv.core.content

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.customize.sealsItemIn
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.ChannelSearchResult
import tv.own.owntv.core.database.dao.EpgDao
import tv.own.owntv.core.database.dao.MovieDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.database.entity.nameKeyOf
import tv.own.owntv.core.epg.EpgDedupe
import tv.own.owntv.core.epg.EpgShift
import tv.own.owntv.core.live.epgKeyOf
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.repository.ActiveProfileSources
import tv.own.owntv.core.settings.SettingsRepository

/** Combined results of a global query (each list bounded). */
@Immutable
data class SearchResults(
    val channels: List<ChannelSearchResult> = emptyList(),
    val movies: List<MovieEntity> = emptyList(),
    val series: List<SeriesEntity> = emptyList(),
    /** Programmes on now or later today whose title matches, on now first. Only from a typed query. */
    val programmes: List<ProgrammeSearchResult> = emptyList(),
) {
    val isEmpty: Boolean get() = channels.isEmpty() && movies.isEmpty() && series.isEmpty() && programmes.isEmpty()

    /** How many results are of [kind] — the count each filter button shows. */
    fun count(kind: SearchKind): Int = when (kind) {
        SearchKind.LIVE -> channels.size
        SearchKind.TV_SHOWS -> programmes.size
        SearchKind.MOVIES -> movies.size
        SearchKind.SERIES -> series.size
    }

    /** Only the kinds in [kinds]. None picked is no filter at all: everything. */
    fun only(kinds: Set<SearchKind>): SearchResults = if (kinds.isEmpty()) this else SearchResults(
        channels = if (SearchKind.LIVE in kinds) channels else emptyList(),
        movies = if (SearchKind.MOVIES in kinds) movies else emptyList(),
        series = if (SearchKind.SERIES in kinds) series else emptyList(),
        programmes = if (SearchKind.TV_SHOWS in kinds) programmes else emptyList(),
    )
}

/**
 * What a typed search has found so far. Each step holds everything found, not only what is new.
 * [query] is the text it answers; while [programmesPending] the guide is still being searched, so
 * an empty result does not mean "nothing found" yet.
 */
@Immutable
data class SearchStep(
    val query: String,
    val results: SearchResults,
    val programmesPending: Boolean,
)

/** The search filter's buttons, each switched on and off on its own. TV shows are guide programmes. */
enum class SearchKind { LIVE, TV_SHOWS, MOVIES, SERIES }

/** A programme found by its title, with the channel showing it; times are on the user's clock. */
@Immutable
data class ProgrammeSearchResult(
    val programme: EpgProgrammeEntity,
    val channel: ChannelEntity,
)

/** The curated lists offered when nothing has been typed yet. */
enum class SearchIntent {
    CONTINUE,
    UNWATCHED,
    CHANNELS,
}

/**
 * Searching a profile's channels, films and shows at once.
 *
 * The queries themselves are the DAOs'; what lives here is everything that decides *which* of their
 * rows a user may see — the FTS expression, the hidden items, the hidden categories, a kids
 * profile's adult filter, and the renames a user made in Customize. Two apps searching the same
 * database have to agree on all five, so it is written once rather than in each app's search screen.
 */
class SearchReader(
    private val channelDao: ChannelDao,
    private val categoryDao: CategoryDao,
    private val movieDao: MovieDao,
    private val seriesDao: SeriesDao,
    private val profileDao: ProfileDao,
    private val customize: CustomizationStore,
    private val epgDao: EpgDao,
    private val settings: SettingsRepository,
) {
    // The database finishes the statement it is at, also for a search that was left. So the next search waits for its turn
    // here: however fast someone types, at most one search reads the catalogue and one the guide, and the rest of the
    // app keeps the other connections. Apart from each other, because a statement in the guide can take long.
    private val catalogueTurn = Mutex()
    private val guideTurn = Mutex()

    /**
     * Results for a typed query, already filtered and renamed for [profileId].
     *
     * [sources] is the profile's active playlists, per section, so a section switched Off never
     * surfaces. Returns nothing at all when the profile has no sources — there is nothing to search.
     */
    suspend fun search(
        profileId: Long,
        sources: ActiveProfileSources,
        query: String,
        limit: Int = MATCH_LIMIT,
    ): SearchResults = searchSteps(profileId, sources, query, limit).last().results

    /**
     * [search] in steps, so the catalogue can be shown before the guide has been searched: the channels,
     * films and shows first, then the same with the programmes. The last step has nothing pending and
     * equals what [search] returns. A collector that goes away stops the search of the guide.
     */
    fun searchSteps(
        profileId: Long,
        sources: ActiveProfileSources,
        query: String,
        limit: Int = MATCH_LIMIT,
    ): Flow<SearchStep> = flow {
        if (profileId < 0 || !sources.hasAny) {
            emit(SearchStep(query, SearchResults(), programmesPending = false))
            return@flow
        }
        val fts = ftsQuery(query)
        val liveSourceIds = sources.liveSourceIds
        val custLive: SectionCustomizations
        val hiddenLiveCats: Set<Long>
        val catalogue: SearchResults
        catalogueTurn.withLock {
            custLive = customize.observeVisible(profileId, MediaType.LIVE).first()
            val custMovie = customize.observeVisible(profileId, MediaType.MOVIE).first()
            val custSeries = customize.observeVisible(profileId, MediaType.SERIES).first()
            val isKids = profileDao.getById(profileId)?.isKids == true
            hiddenLiveCats = hiddenCategoryIds(liveSourceIds, MediaType.LIVE, custLive, isKids)
            catalogue = SearchResults(
                channels = channels(query, fts, liveSourceIds, custLive, hiddenLiveCats, limit),
                movies = movies(query, fts, sources.movieSourceIds, custMovie, isKids, limit),
                series = series(query, fts, sources.seriesSourceIds, custSeries, isKids, limit),
            )
        }
        if (liveSourceIds.isEmpty()) {
            emit(SearchStep(query, catalogue, programmesPending = false))
            return@flow
        }
        emit(SearchStep(query, catalogue, programmesPending = true))
        val programmes = guideTurn.withLock { programmes(query.trim(), liveSourceIds, custLive, hiddenLiveCats) }
        emit(SearchStep(query, catalogue.copy(programmes = programmes), programmesPending = false))
    }.flowOn(Dispatchers.Default)

    private suspend fun channels(
        query: String, fts: String?, sourceIds: List<Long>, cust: SectionCustomizations, hiddenCats: Set<Long>, limit: Int,
    ): List<ChannelSearchResult> {
        if (sourceIds.isEmpty()) return emptyList()
        val rows = if (fts != null) channelDao.searchListDetailedFts(fts, sourceIds, limit)
        else channelDao.searchListDetailed(nameKeyOf(query), sourceIds, limit)
        return rows.sameNamesInPlaylistOrder(sourceIds, { it.channel.nameKey }) { it.channel.sourceId }
            .filter {
                CustomizeKeys.channel(it.channel) !in cust.hiddenItems &&
                    (it.channel.categoryId == null || it.channel.categoryId !in hiddenCats)
            }
            .map { row ->
                cust.itemNames[CustomizeKeys.channel(row.channel)]
                    ?.let { row.copy(channel = row.channel.copy(name = it)) } ?: row
            }
    }

    private suspend fun movies(
        query: String, fts: String?, sourceIds: List<Long>, cust: SectionCustomizations, isKids: Boolean, limit: Int,
    ): List<MovieEntity> {
        if (sourceIds.isEmpty()) return emptyList()
        val hiddenCats = hiddenCategoryIds(sourceIds, MediaType.MOVIE, cust, isKids)
        val rows = if (fts != null) movieDao.searchListFts(fts, sourceIds, limit) else movieDao.searchList(nameKeyOf(query), sourceIds, limit)
        return rows.sameNamesInPlaylistOrder(sourceIds, { it.nameKey }) { it.sourceId }
            .filter { CustomizeKeys.movie(it) !in cust.hiddenItems && (it.categoryId == null || it.categoryId !in hiddenCats) }
            .map { m -> cust.itemNames[CustomizeKeys.movie(m)]?.let { m.copy(name = it) } ?: m }
    }

    private suspend fun series(
        query: String, fts: String?, sourceIds: List<Long>, cust: SectionCustomizations, isKids: Boolean, limit: Int,
    ): List<SeriesEntity> {
        if (sourceIds.isEmpty()) return emptyList()
        val hiddenCats = hiddenCategoryIds(sourceIds, MediaType.SERIES, cust, isKids)
        val rows = if (fts != null) seriesDao.searchListFts(fts, sourceIds, limit) else seriesDao.searchList(nameKeyOf(query), sourceIds, limit)
        return rows.sameNamesInPlaylistOrder(sourceIds, { it.nameKey }) { it.sourceId }
            .filter { CustomizeKeys.series(it) !in cust.hiddenItems && (it.categoryId == null || it.categoryId !in hiddenCats) }
            .map { s -> cust.itemNames[CustomizeKeys.series(s)]?.let { s.copy(name = it) } ?: s }
    }

    /**
     * Programmes whose title contains [query], from now until [PROGRAMME_HORIZON_MS] ahead, each on a
     * channel this profile may see. Only the stored (XMLTV) guide is searched — the provider's own
     * short EPG is fetched per channel and is never in the table.
     *
     * A channel reads its guide by its manual match first and its own id second (as the Guide does), so
     * both are looked up. One feed carried by two playlists is one programme: it is listed once.
     */
    private suspend fun programmes(
        query: String,
        liveSourceIds: List<Long>,
        cust: SectionCustomizations,
        hiddenCats: Set<Long>,
    ): List<ProgrammeSearchResult> {
        val now = System.currentTimeMillis()
        // The stored window is widened by [PROGRAMME_SHIFT_SLACK_MS] on both sides, so a shifted channel
        // still finds its rows; the exact window is applied after the shift, on the user's clock. The
        // slack stays small: rows that ended before it would use up [PROGRAMME_ROWS] and push out what
        // is on now.
        val rows = epgDao.searchTitles(
            query,
            now - PROGRAMME_SHIFT_SLACK_MS,
            now + PROGRAMME_HORIZON_MS + PROGRAMME_SHIFT_SLACK_MS,
            PROGRAMME_ROWS,
        )
        if (rows.isEmpty()) return emptyList()
        val byKey = rows.groupBy { it.epgChannelId }
        val keys = byKey.keys.toList()
        val matchedTails = cust.epgMatches
            .filterValues { it.trim().lowercase() in byKey }
            .keys.map { CustomizeKeys.tailOf(it) }.filter { it.isNotEmpty() }.distinct()
        val candidates = keys.chunked(KEY_CHUNK).flatMap { channelDao.byEpgKeys(liveSourceIds, it) } +
            matchedTails.chunked(KEY_CHUNK).flatMap { channelDao.byRemoteIdsOrNames(liveSourceIds, it) }
        val globalShift = settings.epgOffsetMinutes.first()
        return candidates
            .distinctBy { it.id }
            .filter { CustomizeKeys.channel(it) !in cust.hiddenItems && (it.categoryId == null || it.categoryId !in hiddenCats) }
            .sortedWith(compareBy({ liveSourceIds.indexOf(it.sourceId) }, { it.sortOrder }))
            .flatMap { ch ->
                val key = epgKeyOf(ch, cust) ?: return@flatMap emptyList()
                val shift = EpgShift.minutesFor(cust, ch, globalShift)
                val named = cust.itemNames[CustomizeKeys.channel(ch)]?.let { ch.copy(name = it) } ?: ch
                EpgShift.apply(EpgDedupe.collapse(byKey[key].orEmpty()), shift)
                    .filter { it.stopMs > now && it.startMs < now + PROGRAMME_HORIZON_MS }
                    .map { key to ProgrammeSearchResult(it, named) }
            }
            .distinctBy { (key, found) -> Triple(key, found.programme.startMs, found.programme.title) }
            .map { it.second }
            .sortedWith(compareBy({ it.programme.startMs > now }, { it.programme.startMs }))
            .take(PROGRAMME_LIMIT)
    }

    /** One of the curated lists shown before anything is typed. Bounded, and already source-filtered. */
    suspend fun curated(
        profileId: Long,
        sources: ActiveProfileSources,
        intent: SearchIntent,
        limit: Int = LIMIT,
    ): SearchResults {
        if (profileId < 0 || !sources.hasAny) return SearchResults()
        // Curated lists never dropped user-hidden categories; only a locked one's items are kept out.
        val live = customize.observeVisible(profileId, MediaType.LIVE).first()
        val movie = customize.observeVisible(profileId, MediaType.MOVIE).first()
        val series = customize.observeVisible(profileId, MediaType.SERIES).first()
        return when (intent) {
            SearchIntent.CONTINUE -> SearchResults(
                channels = channelDao.recentlyWatched(profileId, limit).first()
                    .filter { it.sourceId in sources.liveSourceIds && !live.sealsItemIn(it.categoryId) }
                    .map { ChannelSearchResult(it, null) },
                movies = if (sources.movieSourceIds.isEmpty()) emptyList()
                else movieDao.recentlyWatchedSnapshot(profileId, sources.movieSourceIds, limit)
                    .filterNot { movie.sealsItemIn(it.categoryId) },
                series = if (sources.seriesSourceIds.isEmpty()) emptyList()
                else seriesDao.recentlyWatchedSnapshot(profileId, sources.seriesSourceIds, limit)
                    .filterNot { series.sealsItemIn(it.categoryId) },
            )
            SearchIntent.UNWATCHED -> SearchResults(
                movies = if (sources.movieSourceIds.isEmpty()) emptyList()
                else movieDao.unwatchedFavorites(profileId, sources.movieSourceIds, limit)
                    .filterNot { movie.sealsItemIn(it.categoryId) },
                series = if (sources.seriesSourceIds.isEmpty()) emptyList()
                else seriesDao.unwatchedFavorites(profileId, sources.seriesSourceIds, limit)
                    .filterNot { series.sealsItemIn(it.categoryId) },
            )
            SearchIntent.CHANNELS -> SearchResults(
                channels = channelDao.favoritesListAlpha(profileId).first()
                    .filter { it.sourceId in sources.liveSourceIds && !live.sealsItemIn(it.categoryId) }
                    .take(limit)
                    .map { ChannelSearchResult(it, null) },
            )
        }
    }

    /** DB ids of this profile's hidden categories for [type] (so hidden groups drop out of search too). */
    private suspend fun hiddenCategoryIds(
        sourceIds: List<Long>,
        type: MediaType,
        cust: SectionCustomizations,
        isKidsProfile: Boolean,
    ): Set<Long> {
        if (cust.hiddenCategories.isEmpty() && !isKidsProfile) return emptySet()
        // A folder the user hid but follows in a category of their own is still theirs to find. A locked
        // folder, or an adult one on a Kids profile, never counts as followed.
        return AdultCategoryClassifier.hiddenCategoryIds(
            categoryDao.observe(sourceIds, type).first(),
            cust.hiddenCategories,
            isKidsProfile,
        ) - cust.shownLinkedFolderIds
    }

    companion object {
        /** How many rows of each kind a curated list returns. */
        const val LIMIT = 40

        /**
         * How many rows of each kind a typed search returns. High enough that a title search lists
         * every match ("Spider" found more than 40 films, and the rest were never shown); the cap is
         * only for a two-letter query that matches most of a 170k-row catalogue.
         */
        const val MATCH_LIMIT = 500

        /** How far ahead "On TV" looks, and how many programmes it lists. */
        private const val PROGRAMME_HORIZON_MS = 12 * 60 * 60_000L
        private const val PROGRAMME_LIMIT = 20

        /** The largest guide shift "On TV" still allows for when reading stored times. */
        private const val PROGRAMME_SHIFT_SLACK_MS = 2 * 60 * 60_000L

        /** Raw rows read before mapping to channels; one programme can be on many guide channels. */
        private const val PROGRAMME_ROWS = 300

        /** Keys per IN (…) lookup, inside SQLite's variable limit. */
        private const val KEY_CHUNK = 400

        private val NOT_A_WORD = Regex("[^\\p{L}\\p{Nd}]+")

        /**
         * A sanitized FTS4 MATCH expression: the text is split at every character that is not a letter
         * or digit and each word becomes a prefix term ("harry pot" → "harry* pot*", implicit AND). The
         * index splits names at punctuation too, so "Spider-M" must be "Spider* M*" — stripping the
         * hyphen instead gave "SpiderM*", which no indexed word starts with.
         * Null when nothing tokenizable remains (symbols-only input) — the caller then falls back to
         * the substring LIKE queries. Prefix terms match word starts rather than mid-word substrings,
         * which is the accepted trade-off for an index-served search over ~220k rows per keystroke.
         */
        fun ftsQuery(query: String): String? {
            val tokens = query.split(NOT_A_WORD).filter { it.isNotEmpty() }
            if (tokens.isEmpty()) return null
            return tokens.joinToString(" ") { "$it*" }
        }
    }
}

/** True when the profile has at least one playlist a search could look in. */
private val ActiveProfileSources.hasAny: Boolean
    get() = liveSourceIds.isNotEmpty() || movieSourceIds.isNotEmpty() || seriesSourceIds.isNotEmpty()
