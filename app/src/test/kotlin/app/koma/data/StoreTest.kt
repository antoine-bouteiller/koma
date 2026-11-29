package app.koma.data

import androidx.sqlite.db.SupportSQLiteDatabase
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import app.koma.testing.FakeBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** An in-memory driver with foreign keys on, as the app opens its database. */
fun memoryDriver(): AndroidSqliteDriver =
    AndroidSqliteDriver(
        KomaDatabase.Schema,
        RuntimeEnvironment.getApplication(),
        null,
        callback =
            object : AndroidSqliteDriver.Callback(KomaDatabase.Schema) {
                override fun onConfigure(db: SupportSQLiteDatabase) {
                    super.onConfigure(db)
                    db.setForeignKeyConstraintsEnabled(true)
                }
            },
    )

/** A store over a fresh in-memory database. */
fun memoryStore(driver: AndroidSqliteDriver = memoryDriver()): Store =
    Store(KomaDatabase(driver), Dispatchers.Unconfined)

/** Inserts a source manga with an explicit id, straight into the schema. */
fun AndroidSqliteDriver.seedManga(id: Long, source: Long, url: String, title: String) {
    execute(
        null,
        "INSERT INTO source_manga (id, source, url, title) VALUES ($id, $source, '$url', '$title')",
        0,
    )
}

/** Inserts a chapter with an explicit id under source manga [manga]. */
fun AndroidSqliteDriver.seedChapter(id: Long, manga: Long, url: String) {
    execute(
        null,
        "INSERT INTO chapter (id, manga, url, name, scanlator, number, uploaded, position, outdated, found_at) VALUES ($id, $manga, '$url', 'Ch', NULL, 1.0, 0, 0, 0, NULL)",
        0,
    )
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class StoreTest {
    private val driver = memoryDriver()
    private val store = memoryStore(driver)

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
    fun `clearing user data drops queued writes and saved pages but keeps modes and directions`() =
        runTest {
            val ref = MediaRef(BackendId.MangaBaka, "1")
            driver.seedManga(1, 1, "/m", "Berserk")
            driver.seedChapter(9, 1, "/m/c1")
            store.write {
                upsert(Media(ref, "Berserk", "", Kind.Manga, null, false, false))
                mediaQueries.setDirection("Rtl", "MangaBaka", "1")
                pendingWriteQueries.put("MangaBaka", "1", null, 4.5, null, 1, 9)
                titleActivityQueries.ensure("MangaBaka", "1")
                titleActivityQueries.raiseRead(9, "MangaBaka", "1")
                titleActivityQueries.savePage(9, 2, "MangaBaka", "1")
                readerQueries.putMode("MangaBaka", "1", "LongStrip")
            }
            store.clearUserData()
            store.read {
                assertNull(pendingWriteQueries.one("MangaBaka", "1").executeAsOneOrNull())
                assertNull(titleActivityQueries.one("MangaBaka", "1").executeAsOneOrNull())
                assertEquals(
                    "LongStrip",
                    readerQueries.mode("MangaBaka", "1").executeAsOneOrNull(),
                )
                assertEquals("Rtl", mediaQueries.one("MangaBaka", "1").executeAsOne().direction)
            }
        }

    @Test
    fun `reader state keeps the latest write`() {
        driver.seedManga(1, 1, "/m", "Berserk")
        driver.seedChapter(7, 1, "/m/c1")
        val db = KomaDatabase(driver)
        db.titleActivityQueries.ensure("MangaBaka", "1")
        db.titleActivityQueries.savePage(7, 0, "MangaBaka", "1")
        db.titleActivityQueries.savePage(7, 2, "MangaBaka", "1")
        assertEquals(2L, db.titleActivityQueries.one("MangaBaka", "1").executeAsOne().page)
        db.readerQueries.putMode("MangaBaka", "1", "LongStrip")
        db.readerQueries.putMode("MangaBaka", "1", "PagedRtl")
        assertEquals("PagedRtl", db.readerQueries.mode("MangaBaka", "1").executeAsOne())
    }

    @Test
    fun `details fetched again keep their cover sample`() = runTest {
        val backend = FakeBackend()
        val ref = backend.add("1", "Berserk")
        store.write {
            upsert(Media(ref, "Berserk", "cover.png", Kind.Manga, 4.0, false, false))
            mediaQueries.cacheColors("cover.png", 0xFF123456L, "MangaBaka", "1")
        }
        backend.calls.clear()
        val media = MediaRepository(store, backend)

        assertEquals("Berserk", media.loadDetails(ref).media.title)

        assertEquals(listOf("details(1)"), backend.calls)
        assertEquals(CoverColors("cover.png", 0xFF123456.toInt()), media.coverColors(ref))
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
