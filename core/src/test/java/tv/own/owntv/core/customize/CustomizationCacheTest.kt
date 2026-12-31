package tv.own.owntv.core.customize

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.epg.EpgMatcher
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.settings.SettingsRepository
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** The customizations are parsed once per change and shared, and nobody reads an old version. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CustomizationCacheTest {
    private val app = RuntimeEnvironment.getApplication()
    private val db = jvmTestDatabase()
    private val settings = SettingsRepository(app, LocaleStore.from(app))
    private val session = CategoryUnlockSession()
    private val store = CustomizationStore(app, CategoryLockView(settings, session, db.categoryDao(), db.profileDao()))

    @Before
    fun fill() = runBlocking<Unit> {
        store.importAll(emptyMap())
        settings.setCustomizePin(1, null)
        db.profileDao().insert(ProfileEntity(id = 1, name = "Me", avatarColor = 0))
        db.sourceDao().insert(SourceEntity(id = 1, name = "P", type = SourceType.M3U, url = "http://h/1", createdAt = 1))
        db.categoryDao().insertAll(listOf(CategoryEntity(id = 11, sourceId = 1, mediaType = MediaType.LIVE, name = "News", remoteId = "5")))
    }

    @After
    fun close() = db.close()

    @Test
    fun `ten reads parse once, also side by side`() = runBlocking {
        val parses = AtomicInteger()
        val sections = ParsedSections { parses.incrementAndGet(); CustomizationJson.parse(it) }
        val text = CustomizationJson.serialize(SectionCustomizations(hiddenCategories = setOf("1:5")))
        val read = (1..10).map { async(Dispatchers.Default) { sections.of("cust_1_LIVE", String(text.toCharArray())) } }.awaitAll()
        assertEquals(1, parses.get())
        read.forEach { assertSame(read.first(), it) }

        sections.of("cust_1_LIVE", CustomizationJson.serialize(SectionCustomizations(hiddenCategories = setOf("1:6"))))
        sections.of("cust_1_MOVIE", text)
        assertEquals(3, parses.get())
        assertTrue(sections.of("cust_1_SERIES", null).isEmpty)
        assertEquals("nothing stored, nothing parsed", 3, parses.get())
    }

    @Test
    fun `sections of earlier profiles are let go, the profile in use keeps its own`() {
        val parses = AtomicInteger()
        val sections = ParsedSections { parses.incrementAndGet(); CustomizationJson.parse(it) }
        listOf(1, 2).forEach { p -> listOf("LIVE", "MOVIE", "SERIES").forEach { sections.of("cust_${p}_$it", "{}") } }
        sections.of("cust_2_EPISODE", "{}")
        assertEquals(7, parses.get())
        sections.of("cust_2_LIVE", "{}")
        assertEquals(7, parses.get())
        sections.of("cust_1_LIVE", "{}")
        assertEquals(8, parses.get())
    }

    @Test
    fun `an edit is seen by the next read, and an edit elsewhere parses nothing again`() = runBlocking {
        store.setCategoryHidden(1, MediaType.LIVE, "1:5", hidden = true)
        val first = store.observe(1, MediaType.LIVE).first()
        assertEquals(setOf("1:5"), first.hiddenCategories)
        store.setCategoryHidden(1, MediaType.MOVIE, "1:7", hidden = true)
        assertSame(first, store.observe(1, MediaType.LIVE).first())
        assertSame(first, store.observeVisible(1, MediaType.LIVE).first())

        store.setCategoryHidden(1, MediaType.LIVE, "1:5", hidden = false)
        assertTrue(store.observe(1, MediaType.LIVE).first().isEmpty)
        store.setItemHidden(1, MediaType.LIVE, "1:9", "Nine", hidden = true)
        val second = store.observe(1, MediaType.LIVE).first()
        assertNotSame(first, second)
        assertEquals(mapOf("1:9" to "Nine"), second.hiddenItems)
    }

    @Test
    fun `a lock counts from the moment it or the PIN is there`() = runBlocking {
        store.setCategoryLocked(1, MediaType.LIVE, "1:5", locked = true)
        assertFalse("no PIN", store.sealsCategory(1, 11))
        assertFalse(store.sealsItem(1, ItemCategory.Unresolved))
        assertFalse(store.observeHasLocks(1).first())
        settings.setCustomizePin(1, "1234")
        assertTrue(store.sealsCategory(1, 11))
        assertTrue("a category that is gone is unknown", store.sealsCategory(1, 99))
        assertTrue(store.sealsItem(1, ItemCategory.Unresolved))
        assertTrue(store.observeHasLocks(1).first())
        assertFalse("filed under none", store.sealsCategory(1, null))
        session.unlock(1, MediaType.LIVE, "1:5")
        assertFalse(store.sealsCategory(1, 11))
        assertTrue(store.sealsCategory(1, 11, anySession = true))
        session.relockAll()
        store.setCategoryLocked(1, MediaType.LIVE, "1:5", locked = false)
        assertFalse(store.sealsCategory(1, 11))
    }

    @Test
    fun `copies of a section share the lookup of its guide matches, whoever reads in between`() = runBlocking {
        for (profile in 2L..3L) db.profileDao().insert(ProfileEntity(id = profile, name = "P$profile", avatarColor = 0))
        store.setEpgMatch(1, MediaType.LIVE, "1:5", "a")
        store.setCategoryLocked(1, MediaType.LIVE, "1:5", locked = true)
        settings.setCustomizePin(1, "1234")
        store.setEpgMatch(2, MediaType.LIVE, "1:5", "b")
        val stored = store.observe(1, MediaType.LIVE).first()
        val first = store.observeVisible(1, MediaType.LIVE).first()
        assertNotSame("the locks make a copy", stored, first)
        assertSame(stored.epgMatchResolver, first.epgMatchResolver)

        // What the clean-up of the guide does: ask every profile, one with other matches and one with none.
        val channel = ChannelEntity(sourceId = 1, remoteId = "5", name = "Five", streamUrl = "u")
        assertEquals("b", store.observe(2, MediaType.LIVE).first().epgMatchResolver.epgIdFor(channel))
        assertEquals(null, store.observe(3, MediaType.LIVE).first().epgMatchResolver.epgIdFor(channel))
        val second = store.observeVisible(1, MediaType.LIVE).first()
        assertNotSame(first, second)
        assertSame(first.epgMatchResolver, second.epgMatchResolver)
        assertEquals("a", second.epgMatchResolver.epgIdFor(channel))

        store.setEpgMatch(1, MediaType.LIVE, "1:5", "c")
        assertEquals("an edit has its own lookup", "c", store.observeVisible(1, MediaType.LIVE).first().epgMatchResolver.epgIdFor(channel))
    }

    /** The lookup as it was before it skipped names and remembered answers. */
    private fun plainAnswer(matches: Map<String, String>, ch: ChannelEntity): String? {
        fun agreed(keyOf: (String) -> String) = matches.entries.groupBy({ keyOf(it.key) }, { it.value })
            .filter { (key, ids) -> key.isNotEmpty() && ids.distinct().size == 1 }.mapValues { it.value.first() }
        val key = CustomizeKeys.channel(ch)
        return matches[key] ?: agreed(CustomizeKeys::tailOf)[CustomizeKeys.tailOf(key)]
            ?: agreed { EpgMatcher.normalizeForEpg(CustomizeKeys.tailOf(it)) }[EpgMatcher.normalizeForEpg(ch.name)]
    }

    @Test
    fun `every channel keeps the guide match it had`() {
        val random = Random(7)
        val words = listOf("One", "two", "TEN", "Someone", "News", "HD", "FHD", "24", "7", "UK|", "[4K]", "-", "\u2460", "\u00b2", "\u0662", "\u041f\u0435\u0440\u0432\u044b\u0439", "One.", "x265", "1080", "(3)", "US:")
        fun name() = (1..random.nextInt(1, 4)).joinToString(if (random.nextBoolean()) " " else "") { words.random(random) }
        val numbers = (1..60).associate { "${random.nextInt(1, 4)}:${random.nextInt(1, 40)}" to "g${random.nextInt(4)}" }
        val names = (1..60).associate { "${random.nextInt(1, 4)}:${name()}" to "g${random.nextInt(4)}" }
        var found = 0
        listOf(numbers, names, numbers + names, mapOf("1:" to "g")).forEach { matches ->
            val resolver = EpgMatchResolver(matches).apply { prepare() }
            repeat(600) {
                val ch = ChannelEntity(
                    sourceId = random.nextLong(1, 6), name = name(), streamUrl = "u",
                    remoteId = when (random.nextInt(4)) { 0 -> null; 1 -> ""; else -> "${random.nextInt(1, 80)}" },
                )
                val expected = plainAnswer(matches, ch)
                if (expected != null) found++
                assertEquals("$ch", expected, resolver.epgIdFor(ch))
                assertEquals("asked again", expected, resolver.epgIdFor(ch))
            }
        }
        assertTrue("$found found", found > 200)
    }

    @Test
    fun `every number word the matcher knows is still asked for`() {
        listOf("one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "eleven", "twelve", "zero").forEach { word ->
            val number = EpgMatcher.normalizeForEpg(word).all { it.isDigit() }
            assertEquals(word, number, EpgMatchResolver.canNormaliseToNumber("The ${word.uppercase()}"))
        }
    }
}
