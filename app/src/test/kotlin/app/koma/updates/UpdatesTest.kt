package app.koma.updates

import androidx.paging.testing.asSnapshot
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import app.koma.data.BackendId
import app.koma.data.KomaDatabase
import app.koma.data.LibraryChapters
import app.koma.data.Store
import app.koma.source.CatalogSource
import app.koma.testing.AppHarness
import app.koma.testing.BATCH
import app.koma.testing.CHANGES
import app.koma.testing.SERIES
import app.koma.testing.TEST_SOURCE
import app.koma.testing.TestSource
import app.koma.testing.batch
import app.koma.testing.changes
import app.koma.testing.chapter
import app.koma.testing.fullSeries
import app.koma.testing.mangas
import app.koma.testing.series
import app.koma.testing.upsert
import java.time.Instant
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class UpdatesTest {
    @get:Rule val app = AppHarness()

    @Test
    fun `the first snapshot of a long updates feed holds only a page of chapters`() = runTest {
        val work = StandardTestDispatcher(testScheduler)
        val backend = BackendId.MangaBaka
        val driver =
            AndroidSqliteDriver(KomaDatabase.Schema, RuntimeEnvironment.getApplication(), null)
        try {
            val store = Store(KomaDatabase(driver), work)
            store.write {
                val id = "1"
                mediaQueries.upsert(backend.name, id, "Solo", "cover", "Manga", null, 0, 0)
                libraryEntryQueries.upsert(backend.name, id, "Reading", null, null, 0)
                chapterQueries.ensureManga(77, "solo", "Solo")
                val manga = chapterQueries.mangaId(77, "solo").executeAsOne()
                bindingQueries.put(backend.name, id, manga)
                for (number in 1L..1000L) {
                    chapterQueries.put(
                        "Chapter $number",
                        null,
                        number.toDouble(),
                        0,
                        1000 - number,
                        0,
                        manga,
                        "solo/$number",
                        number,
                    )
                }
            }
            val loaded = LibraryChapters(store, backend, work).newChapters().asSnapshot()
            assertTrue("Expected fewer than 100 rows, got ${loaded.size}", loaded.size < 100)
            assertEquals(listOf("solo/1000", "solo/999"), loaded.take(2).map { it.url })
        } finally {
            driver.close()
        }
    }

    @Test
    fun `updates shows the newest day's header and chapters first`() {
        app.signedIn()
        app.sources = { listOf(CatalogSource(TestSource())) }
        app.network.answer(CHANGES, 200, changes("c1", false, upsert(1, "reading")))
        app.network.answer("$CHANGES?limit=1000&cursor=c1", 200, changes("c1", false))
        app.network.answer(BATCH, 200, batch(series(1, "Solo")))
        app.network.answer("$SERIES/1?schema=full", 200, fullSeries(1, "Solo"))
        app.network.answer("$TEST_SOURCE/search?q=Solo", 200, mangas("solo" to "Solo"))
        answerChapters(1)
        app.launch()

        answerChapters(2)
        updateChapters()
        app.epoch = Instant.parse("2026-01-02T12:00:00Z")
        app.reload()
        answerChapters(3)
        updateChapters()

        app.tap("tab-updates")
        assertEquals(
            listOf(
                "updates-day-2026-01-02",
                "update-1:solo/3",
                "updates-day-2026-01-01",
                "update-1:solo/2",
            ),
            app.childTags("updates").drop(1).take(4),
        )
        app.text("updates-day-2026-01-02", "Today")
        app.text("updates-day-2026-01-01", "Yesterday")
    }

    private fun answerChapters(newest: Int) {
        app.network.answer(
            "$TEST_SOURCE/manga/solo",
            200,
            (newest downTo 1).joinToString(",", "[", "]") {
                chapter("solo/$it", "Chapter $it", it.toFloat())
            },
        )
    }

    private fun updateChapters() {
        MainScope().launch { app.container.updater.updateChapters() }
        app.awaitIdle()
    }
}
