package app.koma.data

import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import app.koma.openKomaDriver
import app.koma.source.CatalogSource
import app.koma.testing.AppHarness
import app.koma.testing.BATCH
import app.koma.testing.CHANGES
import app.koma.testing.COLLECTIONS
import app.koma.testing.FakeBackend
import app.koma.testing.LIBRARY
import app.koma.testing.SERIES
import app.koma.testing.TEST_SOURCE
import app.koma.testing.TestSource
import app.koma.testing.batch
import app.koma.testing.changes
import app.koma.testing.chapter
import app.koma.testing.chapters
import app.koma.testing.collections
import app.koma.testing.delete
import app.koma.testing.fullSeries
import app.koma.testing.mangas
import app.koma.testing.series
import app.koma.testing.upsert
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import keiyoushi.source.SMangaUpdate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AutomaticDownloadRefreshTest {
    @get:Rule val app = AppHarness()
    private val ref = MediaRef(BackendId.MangaBaka, "1")
    private val listing = "$TEST_SOURCE/manga/series"
    private val firstChapter = chapter("start", "First", 1f)

    private fun launch(source: TestSource = TestSource()) {
        app.signedIn()
        app.network.answer(CHANGES, 200, changes("c1", false, upsert(1, "reading", progress = 1)))
        app.network.answer("$CHANGES?limit=1000&cursor=c1", 200, changes("c1", false))
        app.network.answer(BATCH, 200, batch(series(1, "Series")))
        app.network.answer("$SERIES/1?schema=full", 200, fullSeries(1, "Series"))
        app.network.answer("$COLLECTIONS/1/collections", 200, collections())
        app.network.fail(LIBRARY)
        app.network.answer("$TEST_SOURCE/search?q=Series", 200, mangas("series" to "Series"))
        app.network.fail(listing)
        app.sources = { listOf(CatalogSource(source)) }
        app.launch()
        app.work {
            app.container.downloads.updateSettings { it.copy(autoDownloadNew = true) }
            app.container.sources.showScanlator(ref, "Hidden Team", false)
        }
    }

    private fun queued() = app.work {
        app.container.downloads.entries().first().map { it.request.key.chapterUrl }
    }

    @Test
    fun `a library refresh queues only new shown unread chapters in reading order`() {
        launch()
        discover { app.work { app.container.updater.refresh() } }
    }

    @Test
    fun `a relisted chapter replaces its downloaded copy even with automatic downloads off`() {
        launch()
        app.network.answer(listing, 200, chapters(chapter("old", "First", 1f, "Team A")))
        app.network.answer("$TEST_SOURCE/chapter/old", 200, """["$TEST_SOURCE/img/old"]""")
        app.network.answer("$TEST_SOURCE/img/old", 200, "old page".toByteArray(), "image/png")
        val downloads = app.container.downloads
        val binding = app.work {
            downloads.updateSettings { it.copy(autoDownloadNew = false) }
            app.container.updater.refresh()
            checkNotNull(app.container.sources.binding(ref).first())
        }
        val original = DownloadKey(binding, "old")
        val replacement = DownloadKey(binding, "new")
        val oldPage = app.work {
            downloads.enqueue(listOf(DownloadRequest(original, "Series", "First")))
            app.container.runChapterDownloads()
            checkNotNull(downloads.localPages(original)).use { it.pages.single() }
        }

        app.network.answer(listing, 200, chapters(chapter("new", "First", 1f, "Team B")))
        app.network.answer("$TEST_SOURCE/chapter/new", 200, """["$TEST_SOURCE/img/new"]""")
        app.network.answer("$TEST_SOURCE/img/new", 200, "new page".toByteArray(), "image/png")
        app.work { app.container.updater.refresh() }

        assertEquals(listOf("new"), queued())
        assertFalse(oldPage.exists())
        assertEquals(2, app.downloadsScheduled.get())
        app.work {
            app.container.runChapterDownloads()
            assertEquals(
                "new page",
                downloads.localPages(replacement)?.use { it.pages.single().readText() },
            )
        }
    }

    @Test
    fun `a title pull queues discoveries and does not backfill on repeated pulls`() {
        launch()
        app.tap("manga-${ref.id}")
        discover(::pullTitle)
    }

    @Test
    fun `retrying a failed title refresh queues unread discoveries on the established list`() {
        launch()
        app.network.answer(listing, 200, chapters(firstChapter))
        app.work { app.container.updater.refresh() }
        app.tap("manga-${ref.id}")
        app.network.fail(listing)
        pullTitle()
        app.has("chapters-retry")

        app.network.answer(listing, 200, chapters(chapter("new", "New chapter", 2f), firstChapter))
        app.tap("chapters-retry")

        app.has("chapter-new")
        assertEquals(listOf("new"), queued())
        assertEquals(1, app.downloadsScheduled.get())
    }

    @Test
    fun `a title no longer in the library still refreshes but queues nothing`() {
        launch()
        app.network.answer(listing, 200, chapters(firstChapter))
        app.work { app.container.updater.refresh() }
        app.tap("manga-${ref.id}")
        app.network.answer(
            "$CHANGES?limit=1000&cursor=c1",
            200,
            changes("c2", false, delete(ref.id.toInt())),
        )
        app.work { app.container.library.sync() }
        app.network.answer(listing, 200, chapters(chapter("new", "New chapter", 2f), firstChapter))

        pullTitle()

        app.has("chapter-new")
        assertEquals(emptyList<String>(), queued())
        assertEquals(0, app.downloadsScheduled.get())
    }

    @Test
    fun `a failed queue write rolls back discoveries so the next refresh can queue them`() {
        launch()
        app.network.answer(listing, 200, chapters(firstChapter))
        app.work { app.container.updater.refresh() }
        val binding = app.work { checkNotNull(app.container.sources.binding(ref).first()) }
        app.network.answer(listing, 200, chapters(chapter("new", "New chapter", 2f), firstChapter))

        val context = app.container.context
        openKomaDriver(context, app.database.parentFile!!).use { driver ->
            driver.execute(
                null,
                """
                CREATE TRIGGER block_download BEFORE INSERT ON download
                BEGIN SELECT RAISE(ABORT, 'queue write failed'); END
                """
                    .trimIndent(),
                0,
            )
            app.work { app.container.updater.refresh() }
            assertNull(app.container.sources.chapterId(binding, "new"))
            assertEquals(0, app.downloadsScheduled.get())
            driver.execute(null, "DROP TRIGGER block_download", 0)
        }

        app.work { app.container.updater.refresh() }
        assertNotNull(app.container.sources.chapterId(binding, "new"))
        assertEquals(listOf("new"), queued())
        assertEquals(1, app.downloadsScheduled.get())
    }

    @Test
    fun `a refresh that returns after rebinding updates the source list but queues nothing`() {
        val source = HeldSource()
        launch(source)
        app.network.answer(listing, 200, chapters(firstChapter))
        app.work { app.container.updater.refresh() }
        val old = app.work { checkNotNull(app.container.sources.binding(ref).first()) }
        app.network.answer(listing, 200, chapters(chapter("new", "New chapter", 2f), firstChapter))

        source.hold = CompletableDeferred()
        val refresh = app.work { MainScope().launch { app.container.updater.refresh() } }
        assertTrue(refresh.isActive)
        app.work {
            val replacement =
                SManga.create().apply {
                    url = "replacement"
                    title = "Replacement"
                }
            app.container.sources.bind(ref, Candidate(source.id, source.name, replacement))
        }
        source.hold?.complete(Unit)
        app.work { refresh.join() }

        assertNotNull(app.container.sources.chapterId(old, "new"))
        assertEquals(emptyList<String>(), queued())
        assertEquals(0, app.downloadsScheduled.get())
    }

    @Test
    fun `a source response from the previous account cannot queue for the current account`() {
        app.backend = FakeBackend().apply { file(add(ref.id, "Series"), ListStatus.Reading) }
        val source = HeldSource()
        launch(source)
        app.network.answer(listing, 200, chapters(firstChapter))
        app.work { app.container.updater.refresh() }
        val binding = app.work { checkNotNull(app.container.sources.binding(ref).first()) }
        app.network.answer(listing, 200, chapters(chapter("new", "New chapter", 2f), firstChapter))

        source.hold = CompletableDeferred()
        val refresh = app.work { MainScope().launch { app.container.updater.refresh() } }
        assertTrue(refresh.isActive)
        app.work {
            assertTrue(app.container.account.signIn().ok)
            app.container.library.sync()
            assertEquals(ref, app.container.library.library.first().items.single().media.ref)
        }
        source.hold?.complete(Unit)
        app.work { refresh.join() }

        assertNotNull(app.container.sources.chapterId(binding, "new"))
        assertEquals(emptyList<String>(), queued())
        assertEquals(0, app.downloadsScheduled.get())
    }

    @Test
    fun `enabling automatic downloads does not backfill and discovery does not retry failed jobs`() {
        launch()
        app.network.answer(listing, 200, chapters(firstChapter))
        app.work { app.container.updater.refresh() }
        val binding = app.work { checkNotNull(app.container.sources.binding(ref).first()) }
        val failed = DownloadRequest(DownloadKey(binding, "failed"), "Series", "Failed chapter")
        app.network.fail("$TEST_SOURCE/chapter/failed")
        app.work {
            app.container.downloads.enqueue(listOf(failed))
            app.container.runChapterDownloads()
            app.container.downloads.updateSettings { it.copy(autoDownloadNew = false) }
        }
        val missed = chapter("missed", "Discovered while off", 2f)
        app.network.answer(listing, 200, chapters(missed, firstChapter))
        app.work { app.container.updater.refresh() }
        assertEquals(listOf("failed"), queued())

        app.work { app.container.downloads.updateSettings { it.copy(autoDownloadNew = true) } }
        app.network.answer(
            listing,
            200,
            chapters(
                chapter("new", "Fresh", 4f),
                chapter("failed", "Failed chapter", 3f),
                missed,
                firstChapter,
            ),
        )
        app.work { app.container.updater.refresh() }

        assertEquals(listOf("failed", "new"), queued())
        assertEquals(
            DownloadStatus.Failed,
            app.work { app.container.downloads.status(failed.key).first() },
        )
        assertEquals(2, app.downloadsScheduled.get())
    }

    private fun pullTitle() {
        app.node("title-content").performTouchInput { swipeDown(top + height / 4, bottom) }
        app.awaitIdle()
    }

    private fun discover(refresh: () -> Unit) {
        app.network.answer(listing, 200, chapters(firstChapter))
        refresh()
        assertEquals(emptyList<String>(), queued())
        assertEquals(0, app.downloadsScheduled.get())

        // The tracker is down: only the local overlay knows that chapter 2 was read.
        app.work { app.container.library.queueProgress(ref, 2.0, app.container.accountGeneration) }
        app.network.answer(
            listing,
            200,
            chapters(
                chapter("late", "Later", 6f),
                chapter("hidden", "Hidden", 5f, "Hidden Team"),
                chapter("early", "Earlier", 4f),
                chapter("part", "Outdated", 3.5f),
                chapter("read", "Read", 2f),
                firstChapter,
            ),
        )
        refresh()
        assertEquals(listOf("early", "late"), queued())
        assertEquals(1, app.downloadsScheduled.get())

        // A repeat must not backfill even when a job has since been removed.
        app.work {
            val jobs = app.container.downloads.entries().first()
            app.container.downloads.remove(jobs.first().request.key)
        }
        refresh()
        assertEquals(listOf("late"), queued())
        assertEquals(1, app.downloadsScheduled.get())
    }

    private class HeldSource : TestSource() {
        var hold: CompletableDeferred<Unit>? = null

        override suspend fun fetchMangaUpdate(
            manga: SManga,
            chapters: List<SChapter>,
            fetchDetails: Boolean,
            fetchChapters: Boolean,
        ): SMangaUpdate {
            hold?.await()
            return super.fetchMangaUpdate(manga, chapters, fetchDetails, fetchChapters)
        }
    }
}
