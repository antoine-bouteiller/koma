package app.koma.reader

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.koma.data.BackendId
import app.koma.data.Candidate
import app.koma.data.DownloadKey
import app.koma.data.DownloadRequest
import app.koma.data.DownloadStatus
import app.koma.data.ListStatus
import app.koma.data.MediaRef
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
import app.koma.testing.fullSeries
import app.koma.testing.mangas
import app.koma.testing.series
import app.koma.testing.upsert
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AutomaticDownloadReaderTest {
    @get:Rule val app = AppHarness()
    private val ref = MediaRef(BackendId.MangaBaka, "1")
    private val source = TestSource()
    private val store = ViewModelStore()
    private val otherCopy = DownloadKey(source.id, "other-manga", "finished")

    private fun launch(downloadFinished: Boolean = true) {
        app.signedIn()
        app.sources = { listOf(CatalogSource(source)) }
        app.network.answer(CHANGES, 200, changes("c1", false, upsert(1, "reading")))
        app.network.answer(BATCH, 200, batch(series(1, "Series")))
        app.network.answer("$SERIES/1?schema=full", 200, fullSeries(1, "Series"))
        app.network.answer("$COLLECTIONS/1/collections", 200, collections())
        app.network.fail(LIBRARY)
        app.network.answer("$TEST_SOURCE/search?q=Series", 200, mangas("series" to "Series"))
        app.network.answer(
            "$TEST_SOURCE/manga/series",
            200,
            chapters(
                chapter("outside", "Outside the window", 7f),
                chapter("another", "Another unread", 6f),
                chapter("hidden", "Hidden", 5f, "Hidden Team"),
                chapter("next", "Next unread", 4f),
                chapter("covered", "Covered on finishing", 2f),
                chapter("finished", "Finished", 3f),
                chapter("skipped", "Skipped", 1f),
            ),
        )
        listOf("finished", "skipped", "covered", "next", "another", "outside").forEach {
            app.network.answer(
                "$TEST_SOURCE/chapter/$it",
                200,
                """["$TEST_SOURCE/img/one","$TEST_SOURCE/img/two"]""",
            )
        }
        app.network.answer("$TEST_SOURCE/img/", 200, "page".toByteArray(), "image/png")
        app.launch()
        app.work {
            app.container.sources.showScanlator(ref, "Hidden Team", false)
            app.container.downloads.updateSettings {
                it.copy(autoDeleteOnRead = true, autoDownloadNext = 2)
            }
            val finished = request("finished")
            val copies = listOf(request("skipped"), finished.copy(key = otherCopy))
            app.container.downloads.enqueue(if (downloadFinished) copies + finished else copies)
            app.container.runChapterDownloads()
            app.container.downloads.enqueue(
                if (downloadFinished) listOf(request("next")) else listOf(finished, request("next"))
            )
        }
    }

    private suspend fun request(url: String): DownloadRequest {
        val chapter = app.container.reader.open(ref, url)
        return DownloadRequest(checkNotNull(chapter.binding), chapter.chapter)
    }

    private fun open(): ReaderViewModel = app.work {
        ViewModelProvider.create(
                store,
                viewModelFactory {
                    initializer { ReaderViewModel(app.container, ref, "finished") }
                },
            )[ReaderViewModel::class]
    }

    private fun leave() = app.work { store.clear() }

    private fun statuses() = app.work {
        app.container.downloads.entries().first().associate { it.request.key to it.status }
    }

    @Test
    fun `only the shown last page removes its own copy and queues the next unread window offline`() {
        launch()
        val before = statuses()
        val finishing = app.work { request("finished").key }
        val scheduled = app.downloadsScheduled.get()
        val firstOpening = open()
        val first = firstOpening.state.value.chapters.first()
        assertTrue(
            "the successor has already been preloaded",
            firstOpening.state.value.chapters.size > 1,
        )
        app.work { firstOpening.shown(first, 0) }
        leave()
        assertEquals(before, statuses())
        assertEquals(scheduled, app.downloadsScheduled.get())

        val secondOpening = open()
        val last = secondOpening.state.value.chapters.first()
        val page = checkNotNull(last.pages.last().localFile)
        app.work { secondOpening.shown(last, last.pages.lastIndex) }

        assertEquals(3.0, app.work { app.container.library.entry(ref).first()?.entry?.progress })
        val another = app.work { request("another").key }
        assertEquals(before - finishing + (another to DownloadStatus.Waiting), statuses())
        assertEquals(scheduled + 1, app.downloadsScheduled.get())
        assertTrue("the open reader still holds its page", page.isFile)
        leave()
        assertFalse("the removed copy is reclaimed after close", page.exists())
    }

    @Test
    fun `tracker progress and finishing with automation off leave the copies and queue alone`() {
        launch()
        val before = statuses()
        val scheduled = app.downloadsScheduled.get()
        app.network.answer(
            "$CHANGES?limit=1000&cursor=c1",
            200,
            changes("c2", false, upsert(ref.id.toInt(), "reading", progress = 2)),
        )
        app.work { app.container.library.sync() }
        assertEquals(2.0, app.work { app.container.library.entry(ref).first()?.entry?.progress })
        assertEquals(before, statuses())

        app.work {
            app.container.downloads.updateSettings {
                it.copy(autoDeleteOnRead = false, autoDownloadNext = null)
            }
        }
        val model = open()
        val loaded = model.state.value.chapters.first()
        app.work { model.shown(loaded, loaded.pages.lastIndex) }
        assertEquals(3.0, app.work { app.container.library.entry(ref).first()?.entry?.progress })
        assertEquals(before, statuses())
        assertEquals(scheduled, app.downloadsScheduled.get())
        leave()
    }

    @Test
    fun `a waiting copy is not deleted and read ahead does not wait for the tracker`() {
        val backend = FakeBackend().apply { file(add(ref.id, "Series"), ListStatus.Reading) }
        app.backend = backend
        launch(downloadFinished = false)
        val waiting = app.work { request("finished").key }
        assertEquals(DownloadStatus.Waiting, statuses()[waiting])
        val model = open()
        val loaded = model.state.value.chapters.first()
        assertNull(loaded.pages.first().localFile)
        backend.calls.clear()
        val tracker = backend.hold("entry")
        try {
            app.work { model.shown(loaded, loaded.pages.lastIndex) }

            assertTrue(backend.calls.contains("entry(${ref.id})"))
            assertEquals(1, app.work { app.container.account.pendingWrites.first() })
            assertEquals(DownloadStatus.Waiting, statuses()[waiting])
            assertEquals(DownloadStatus.Waiting, statuses()[app.work { request("another").key }])
        } finally {
            tracker.complete(Unit)
            leave()
        }
    }

    @Test
    fun `leaving immediately after seeing the last page still applies the recorded finish`() {
        launch()
        val before = statuses()
        val scheduled = app.downloadsScheduled.get()
        val model = open()
        val loaded = model.state.value.chapters.first()
        val finishing = checkNotNull(loaded.chapter.downloadKey)
        val page = checkNotNull(loaded.pages.last().localFile)

        app.work {
            model.shown(loaded, loaded.pages.lastIndex)
            store.clear()
        }

        assertEquals(3.0, app.work { app.container.library.entry(ref).first()?.entry?.progress })
        assertEquals(
            before - finishing + (app.work { request("another").key } to DownloadStatus.Waiting),
            statuses(),
        )
        assertEquals(scheduled + 1, app.downloadsScheduled.get())
        assertFalse(page.exists())
    }

    @Test
    fun `a late page callback cannot record a fresh finish after the reader closes`() {
        launch()
        val before = statuses()
        val model = open()
        val loaded = model.state.value.chapters.first()
        leave()

        app.work { model.shown(loaded, loaded.pages.lastIndex) }

        assertNull(app.work { app.container.library.entry(ref).first()?.entry?.progress })
        assertEquals(before, statuses())
    }

    @Test
    fun `a reader on a replaced source binding cannot delete its old copy or queue successors`() {
        launch()
        val before = statuses()
        val scheduled = app.downloadsScheduled.get()
        val model = open()
        val loaded = model.state.value.chapters.first()
        val manga =
            SManga.create().apply {
                url = "replacement"
                title = "Replacement"
            }

        app.work {
            app.container.sources.bind(ref, Candidate(source.id, source.name, manga))
            model.shown(loaded, loaded.pages.lastIndex)
        }

        assertEquals(before, statuses())
        assertEquals(scheduled, app.downloadsScheduled.get())
        leave()
    }

    @Test
    fun `a finish from a previous account cannot affect progress or downloads after signing back in`() {
        val backend = FakeBackend().apply { file(add(ref.id, "Series"), ListStatus.Reading) }
        app.backend = backend
        launch()
        val before = statuses()
        val scheduled = app.downloadsScheduled.get()
        val reader = app.container.reader
        val session = reader.begin(ref)
        val chapter = app.work { reader.open(ref, "finished") }
        app.work {
            app.container.account.signOut()
            assertTrue(app.container.account.signIn().ok)
            app.container.library.sync()
            reader.finish(session, chapter)
        }

        assertNull(app.work { app.container.library.entry(ref).first()?.entry?.progress })
        assertEquals(before, statuses())
        assertEquals(scheduled, app.downloadsScheduled.get())
        session.close()
    }
}
