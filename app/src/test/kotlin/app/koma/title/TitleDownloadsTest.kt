package app.koma.title

import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import app.koma.data.BackendId
import app.koma.data.DownloadKey
import app.koma.data.DownloadRequest
import app.koma.data.MediaRef
import app.koma.source.CatalogSource
import app.koma.testing.AppHarness
import app.koma.testing.BATCH
import app.koma.testing.CHANGES
import app.koma.testing.LIBRARY
import app.koma.testing.SERIES
import app.koma.testing.TEST_SOURCE
import app.koma.testing.TestSource
import app.koma.testing.batch
import app.koma.testing.changes
import app.koma.testing.chapter
import app.koma.testing.chapters
import app.koma.testing.fullSeries
import app.koma.testing.mangas
import app.koma.testing.series
import app.koma.testing.upsert
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

private val SOLO = MediaRef(BackendId.MangaBaka, "1")

/** A source whose chapter pages wait for [gate], then fail while [failing], else load. */
private class GatedSource(
    var gate: CompletableDeferred<Unit>? = null,
    var failing: Boolean = false,
) : TestSource() {
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        gate?.await()
        if (failing) throw IOException("Source down.")
        return super.getPageList(chapter)
    }
}

@RunWith(RobolectricTestRunner::class)
class TitleDownloadsTest {
    @get:Rule val app = AppHarness()

    /** Solo Leveling, read to 5 on MangaBaka, whose source lists chapters 64 down to 1. */
    private fun solo(source: TestSource = TestSource(), withScanlators: Boolean = true) {
        app.signedIn()
        app.network.answer(
            CHANGES,
            200,
            changes("c1", false, upsert(1, "reading", progress = 5)),
        )
        app.network.answer(BATCH, 200, batch(series(1, "Solo Leveling")))
        app.network.answer("$SERIES/1?schema=full", 200, fullSeries(1, "Solo Leveling"))
        app.network.fail(LIBRARY)
        app.network.answer(
            "$TEST_SOURCE/search?q=Solo%20Leveling",
            200,
            mangas("a" to "Solo Leveling"),
        )
        val team = "Team".takeIf { withScanlators }
        val listed =
            (64 downTo 1).map { chapter("c/$it", "Chapter $it", it.toFloat(), team) } +
                chapter("c/63.5", "Chapter 63.5", 63.5f, team) +
                listOfNotNull(chapter("h/7", "Hidden 7", 7f, "Other").takeIf { withScanlators })
        app.network.answer("$TEST_SOURCE/manga/a", 200, chapters(*listed.toTypedArray()))
        app.sources = { listOf(CatalogSource(source)) }
    }

    private fun open() {
        app.launch()
        app.work { app.container.sources.showScanlator(SOLO, "Other", false) }
        app.tap("manga-1")
    }

    private fun scrollTo(tag: String) {
        app.node("title-content").performScrollToNode(hasTestTag(tag))
    }

    private fun tapRow(tag: String) {
        scrollTo(tag)
        app.tap(tag)
    }

    private fun label(tag: String, expected: String) {
        scrollTo(tag)
        app.node(tag).assertContentDescriptionEquals(expected)
    }

    private fun queued(): List<String> = app.work {
        app.container.downloads.entries().first().map { it.request.key.chapterUrl }
    }

    private fun clearQueue() = app.work {
        app.container.downloads.entries().first().forEach {
            app.container.downloads.remove(it.request.key)
        }
    }

    private fun chapters(range: IntProgression) = range.map { "c/$it" }

    @Test
    fun `the batch download button sits beside the scanlator filter`() {
        solo()
        open()

        val batch = app.node("chapters-download").getUnclippedBoundsInRoot()
        val filter = app.node("title-scanlators").getUnclippedBoundsInRoot()
        assertEquals(filter.top, batch.top)
        assertTrue(batch.right <= filter.left || filter.right <= batch.left)
    }

    @Test
    fun `the title can open batch downloads without scanlators`() {
        solo(withScanlators = false)
        open()
        app.missing("title-scanlators")
        app.tap("chapters-download")
        app.tap("download-next-10")
        assertEquals(chapters(6..15), queued())
    }

    @Test
    fun `each bulk option queues its window of unread chapters in reading order`() {
        solo()
        open()
        // Progress queued here and not yet sent reads 10 chapters, like the title shows.
        app.work { app.container.library.queueProgress(SOLO, 10.0, 0) }

        val windows =
            mapOf(
                "download-next-10" to chapters(11..20),
                "download-next-25" to chapters(11..35),
                "download-next-50" to chapters(11..60),
                // Neither Hidden 7 nor the outdated 63.5 is offered.
                "download-all-unread" to chapters(11..64),
            )
        for ((option, expected) in windows) {
            clearQueue()
            app.tap("chapters-download")
            app.tap(option)
            assertEquals(option, expected, queued())
        }
        assertEquals(4, app.downloadsScheduled.get())
    }

    @Test
    fun `repeating a bulk option counts queued chapters in its window and adds nothing past it`() {
        solo()
        open()
        tapRow("download-c/13")
        repeat(2) {
            app.tap("chapters-download")
            app.tap("download-next-10")
        }

        assertEquals(
            listOf("c/13", "c/6", "c/7", "c/8", "c/9", "c/10", "c/11", "c/12", "c/14", "c/15"),
            queued(),
        )
    }

    @Test
    fun `a read chapter's download button queues that chapter without opening the reader`() {
        solo()
        open()

        tapRow("download-c/2")

        assertEquals(listOf("c/2"), queued())
        assertEquals(1, app.downloadsScheduled.get())
        app.has("title")
        app.missing("reader")
        label("download-c/2", "Waiting")
        label("download-c/1", "Download")
    }

    @Test
    fun `a copy of the same chapter url under another source manga does not mark the row`() {
        solo()
        open()
        app.work {
            app.container.downloads.enqueue(
                listOf(
                    DownloadRequest(DownloadKey(77, "elsewhere", "c/6"), "Other", "Chapter 6"),
                    DownloadRequest(DownloadKey(78, "a", "c/6"), "Other", "Chapter 6"),
                )
            )
        }

        label("download-c/6", "Download")
        tapRow("download-c/6")
        label("download-c/6", "Waiting")
        assertEquals(3, queued().size)
    }

    @Test
    fun `a chapter shows progress without a text label and opens Delete from its downloaded control`() {
        val source = GatedSource(gate = CompletableDeferred())
        solo(source)
        app.network.answer("$TEST_SOURCE/chapter/c/6", 200, """["$TEST_SOURCE/img/6"]""")
        app.network.answer("$TEST_SOURCE/img/6", 200, "page".toByteArray(), "image/png")
        open()
        label("download-c/6", "Download")
        tapRow("download-c/6")
        label("download-c/6", "Waiting")

        val worker = app.startDownloads()
        app.awaitIdle()
        label("download-c/6", "Downloading")
        app.compose.onNodeWithText("Downloading").assertDoesNotExist()

        source.gate?.complete(Unit)
        app.work { worker.join() }
        label("download-c/6", "Downloaded")
        assertTrue(
            app.work {
                app.container.downloads.localPages(DownloadKey(77, "a", "c/6"))?.use {
                    it.pages.isNotEmpty()
                } == true
            }
        )

        app.missing("download-remove-c/6")
        tapRow("download-c/6")
        app.text("download-remove-c/6", "Delete")
        assertEquals(listOf("c/6"), queued())
        app.tap("download-remove-c/6")
        label("download-c/6", "Download")
        assertEquals(emptyList<String>(), queued())
    }

    @Test
    fun `a failed row offers retry, which queues it again`() {
        val source = GatedSource(failing = true)
        solo(source)
        app.network.answer("$TEST_SOURCE/chapter/c/6", 200, """["$TEST_SOURCE/img/6"]""")
        app.network.answer("$TEST_SOURCE/img/6", 200, "page".toByteArray(), "image/png")
        open()
        tapRow("download-c/6")
        val worker = app.startDownloads()
        app.work { worker.join() }

        label("download-c/6", "Retry")
        tapRow("download-c/6")
        label("download-c/6", "Waiting")

        source.failing = false
        val retried = app.startDownloads()
        app.work { retried.join() }
        label("download-c/6", "Downloaded")
    }
}
