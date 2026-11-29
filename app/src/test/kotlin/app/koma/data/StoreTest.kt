package app.koma.data

import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import app.koma.testing.FakeBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** A store over a fresh in-memory database. */
fun memoryStore(): Store =
    Store(
        KomaDatabase(
            AndroidSqliteDriver(KomaDatabase.Schema, RuntimeEnvironment.getApplication(), null)
        ),
        Dispatchers.Unconfined,
    )

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class StoreTest {
    private val store = memoryStore()

    @Test
    fun `clearing user data keeps media and drops stale writes`() = runTest {
        val ref = MediaRef(BackendId.MangaBaka, "1")
        store.write { upsert(Media(ref, "Berserk", "", Kind.Manga, null, false, false)) }
        val before = store.generation
        store.write { metaQueries.put("library_cursor", "c1") }
        store.clearUserData()
        assertNull(store.meta("library_cursor"))
        assertEquals(listOf("1"), store.read { mediaQueries.ids(ref.backend.name).executeAsList() })
        assertFalse(store.write(before) { metaQueries.put("library_cursor", "c2") })
        assertNull(store.meta("library_cursor"))
    }

    @Test
    fun `clearing user data drops queued progress and positions but keeps modes and the cache`() =
        runTest {
            store.write {
                readerQueries.putOutbox("MangaBaka", "1", 4.5, 9)
                readerQueries.putPosition("MangaBaka", "1", 9, 7, "/c1", 2)
                readerQueries.putMode("MangaBaka", "1", "LongStrip")
                cacheQueries.put("k", "null", 9)
            }
            store.clearUserData()
            store.read {
                assertNull(readerQueries.outbox("MangaBaka", "1").executeAsOneOrNull())
                assertNull(readerQueries.position("MangaBaka", "1").executeAsOneOrNull())
                assertEquals(
                    "LongStrip",
                    readerQueries.mode("MangaBaka", "1").executeAsOneOrNull(),
                )
                assertEquals("null", cacheQueries.one("k").executeAsOneOrNull()?.json)
            }
        }

    @Test
    fun `migrating to version 3 rescales stored scores out of five to one decimal`() {
        val driver =
            AndroidSqliteDriver(KomaDatabase.Schema, RuntimeEnvironment.getApplication(), null)
        driver.execute(null, "DROP TABLE media", 0)
        driver.execute(
            null,
            "CREATE TABLE media (backend TEXT NOT NULL, id TEXT NOT NULL, title TEXT NOT NULL, cover TEXT NOT NULL, kind TEXT NOT NULL, score INTEGER, adult INTEGER NOT NULL, long_strip INTEGER NOT NULL, PRIMARY KEY (backend, id))",
            0,
        )
        driver.execute(
            null,
            "INSERT INTO media VALUES ('MangaBaka', '1', 'Berserk', '', 'Manga', 87, 0, 0)",
            0,
        )
        KomaDatabase.Schema.migrate(driver, 2, 3)
        val media =
            KomaDatabase(driver).mediaQueries.one("MangaBaka", "1", ::mediaOf).executeAsOne()
        assertEquals(4.4, media.score)
    }

    @Test
    fun `migrating to version 4 makes room for ratings and reads the library whole again`() {
        val driver =
            AndroidSqliteDriver(KomaDatabase.Schema, RuntimeEnvironment.getApplication(), null)
        driver.execute(null, "DROP TABLE library_entry", 0)
        driver.execute(
            null,
            "CREATE TABLE library_entry (backend TEXT NOT NULL, media_id TEXT NOT NULL, status TEXT NOT NULL, progress REAL, updated_at INTEGER NOT NULL, PRIMARY KEY (backend, media_id))",
            0,
        )
        driver.execute(
            null,
            "INSERT INTO library_entry VALUES ('MangaBaka', '1', 'Reading', NULL, 0)",
            0,
        )
        driver.execute(null, "INSERT INTO meta VALUES ('library_cursor', 'c1')", 0)
        KomaDatabase.Schema.migrate(driver, 3, 4)
        val db = KomaDatabase(driver)
        val entry = db.libraryEntryQueries.entry("MangaBaka", "1").executeAsOne()
        assertEquals("Reading" to null, entry.status to entry.score)
        assertNull(db.metaQueries.value("library_cursor").executeAsOneOrNull())
    }

    @Test
    fun `the media redirect migration preserves existing library data and its cursor`() {
        val driver =
            AndroidSqliteDriver(KomaDatabase.Schema, RuntimeEnvironment.getApplication(), null)
        driver.execute(null, "DROP TABLE media_redirect", 0)
        driver.execute(
            null,
            "INSERT INTO media VALUES ('MangaBaka', '245', 'Duplicate', '', 'Manga', 4.0, 0, 0)",
            0,
        )
        driver.execute(
            null,
            "INSERT INTO library_entry VALUES ('MangaBaka', '245', 'Reading', 12, 99, 4.5)",
            0,
        )
        driver.execute(null, "INSERT INTO meta VALUES ('library_cursor', 'before')", 0)

        KomaDatabase.Schema.migrate(driver, 11, 12)

        val db = KomaDatabase(driver)
        assertNull(db.mediaReplacementQueries.survivor("MangaBaka", "245").executeAsOneOrNull())
        assertEquals("Duplicate", db.mediaQueries.one("MangaBaka", "245").executeAsOne().title)
        val entry = db.libraryEntryQueries.entry("MangaBaka", "245").executeAsOne()
        assertEquals(
            listOf("Reading", 12.0, 4.5, 99L),
            listOf(entry.status, entry.progress, entry.score, entry.updated_at),
        )
        assertEquals("before", db.metaQueries.value("library_cursor").executeAsOne())
    }

    @Test
    fun `the reader migration keeps the library and cover samples, empties stored details and adds its tables`() {
        val driver = twelve()
        KomaDatabase.Schema.migrate(driver, 12, 14)

        val db = KomaDatabase(driver)
        assertEquals("Berserk", db.mediaQueries.one("MangaBaka", "1").executeAsOne().title)
        assertEquals(12.0, db.libraryEntryQueries.entry("MangaBaka", "1").executeAsOne().progress)
        assertEquals("before", db.metaQueries.value("library_cursor").executeAsOne())
        assertEquals("", db.mediaDetailsQueries.one("MangaBaka", "1").executeAsOne())
        val colors = db.mediaDetailsQueries.colors("MangaBaka", "1").executeAsOne()
        assertEquals("cover.png" to 0xFF123456L, colors.color_cover to colors.color_seed)
        db.readerQueries.putOutbox("MangaBaka", "1", 4.0, 9)
        db.readerQueries.putOutbox("MangaBaka", "1", 4.5, 10)
        assertEquals(4.5, db.readerQueries.outbox("MangaBaka", "1").executeAsOne(), 0.0)
        db.readerQueries.putPosition("MangaBaka", "1", 9, 7, "/c1", 0)
        db.readerQueries.putPosition("MangaBaka", "1", 10, 7, "/c1", 2)
        assertEquals(2L, db.readerQueries.position("MangaBaka", "1").executeAsOne().page)
        db.readerQueries.putMode("MangaBaka", "1", "LongStrip")
        db.readerQueries.putMode("MangaBaka", "1", "PagedRtl")
        assertEquals("PagedRtl", db.readerQueries.mode("MangaBaka", "1").executeAsOne())
        db.cacheQueries.put("k", "null", 9)
        db.cacheQueries.put("k", "\"Rtl\"", 10)
        assertEquals("\"Rtl\"", db.cacheQueries.one("k").executeAsOne().json)
    }

    @Test
    fun `details fetched again after the reader migration keep their cover sample`() = runTest {
        val backend = FakeBackend()
        val ref = backend.add("1", "Berserk")
        val driver = twelve(json.encodeToString(backend.details(ref)))
        backend.calls.clear()
        KomaDatabase.Schema.migrate(driver, 12, 13)
        val media = MediaRepository(Store(KomaDatabase(driver), Dispatchers.Unconfined), backend)

        assertEquals("Berserk", media.loadDetails(ref).media.title)

        assertEquals(listOf("details(1)"), backend.calls)
        assertEquals(CoverColors("cover.png", 0xFF123456.toInt()), media.coverColors(ref))
    }

    /** The database as version 12 left it, holding a title whose [details] are stored. */
    private fun twelve(details: String = "{}"): AndroidSqliteDriver {
        val driver =
            AndroidSqliteDriver(KomaDatabase.Schema, RuntimeEnvironment.getApplication(), null)
        listOf("progress_outbox", "reader_position", "last_read", "reading_mode", "cache").forEach {
            driver.execute(null, "DROP TABLE IF EXISTS $it", 0)
        }
        listOf(
                "INSERT INTO media VALUES ('MangaBaka', '1', 'Berserk', 'cover.png', 'Manga', 4.0, 0, 0)",
                "INSERT INTO library_entry VALUES ('MangaBaka', '1', 'Reading', 12, 99, 4.5)",
                "INSERT INTO media_details VALUES ('MangaBaka', '1', '${details.replace("'", "''")}', 'cover.png', 4279383126)",
                "INSERT INTO meta VALUES ('library_cursor', 'before')",
            )
            .forEach { driver.execute(null, it, 0) }
        return driver
    }

    @Test
    fun `a watch answers again after each write`() = runTest {
        val seen = mutableListOf<String?>()
        val watching =
            launch(UnconfinedTestDispatcher(testScheduler)) {
                store
                    .watch({ listOf(metaQueries.value("k")) }) {
                        metaQueries.value("k").executeAsOneOrNull()
                    }
                    .collect { seen += it }
            }
        store.write { metaQueries.put("k", "v") }
        watching.cancel()
        assertEquals(listOf(null, "v"), seen)
    }
}
