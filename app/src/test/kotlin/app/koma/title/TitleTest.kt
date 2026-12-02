package app.koma.title

import android.graphics.Bitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import app.koma.data.ListStatus
import app.koma.source.CatalogSource
import app.koma.testing.AppHarness
import app.koma.testing.BATCH
import app.koma.testing.CHANGES
import app.koma.testing.COLLECTIONS
import app.koma.testing.FakeBackend
import app.koma.testing.FakeNetwork
import app.koma.testing.LIBRARY
import app.koma.testing.PROFILE
import app.koma.testing.SERIES
import app.koma.testing.TEST_SOURCE
import app.koma.testing.TestSource
import app.koma.testing.batch
import app.koma.testing.changes
import app.koma.testing.chapter
import app.koma.testing.chapters
import app.koma.testing.collection
import app.koma.testing.collections
import app.koma.testing.fullSeries
import app.koma.testing.mangas
import app.koma.testing.profile
import app.koma.testing.series
import app.koma.testing.tag
import app.koma.testing.upsert
import app.koma.ui.theme.ColorStyle
import app.koma.ui.theme.ThemeMode
import app.koma.ui.theme.ThemeSettings
import app.koma.ui.theme.colorScheme
import app.koma.ui.theme.seededColorScheme
import coil3.asImage
import coil3.decode.DataSource
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** MangaBaka's reply for title 1's library entry; [rating] is out of 100. */
internal fun entryReply(state: String, rating: Number? = null) =
    """{"status":200,"data":{"series_id":1,"state":"$state","progress_chapter":null,"rating":$rating,"updated_at":"2026-01-01T00:00:00Z"}}"""

/**
 * Answers reads of title 1's entry with [entry], and its writes with [writeStatus]; once a write
 * succeeds, reads answer [after]. Set [writeStatus] to change what the next write gets.
 */
internal class EntryStub(
    private val network: FakeNetwork,
    private var entry: String,
    var writeStatus: Int = 200,
    private val after: String = entry,
) {
    init {
        network.answer("$LIBRARY/1", 200, entry)
        network.whileInFlight = ::answer
    }

    private fun answer(request: FakeNetwork.Request) {
        if (request.url != "$LIBRARY/1") return
        if (request.method == "PATCH") {
            if (writeStatus in 200..299) entry = after
            network.answer(request.url, writeStatus, """{"status":$writeStatus}""")
        } else network.answer(request.url, 200, entry)
    }
}

@RunWith(RobolectricTestRunner::class)
class TitleTest {
    @get:Rule val app = AppHarness()

    private fun library(vararg entries: String) {
        app.signedIn()
        app.network.answer(CHANGES, 200, changes("c1", false, *entries))
        app.network.answer(BATCH, 200, batch(series(1, "Solo Leveling"), series(2, "Pluto")))
    }

    @Test
    fun `a library title shows MangaBaka's facts, its summary and its tags, genres first`() {
        library(upsert(1, "reading"))
        app.network.answer(
            "$SERIES/1?schema=full",
            200,
            fullSeries(
                1,
                "Solo Leveling",
                authors = listOf("Chu-Gong", "Jang Sung-Lak"),
                status = "completed",
                startDate = "2018-03-04",
                rating = 86.15,
                description = "Jinwoo levels up.",
                tag("Dungeon", "core"),
                tag("War", "core", spoiler = true),
                tag("Action", "defining", genre = true),
            ),
        )
        app.launch()
        app.tap("manga-1")
        app.text("title-name", "Solo Leveling")
        app.text("title-authors", "Chu-Gong, Jang Sung-Lak")
        app.text("title-publication", "Completed")
        app.text("title-year", "2018")
        app.text("title-rating", "4.3")
        app.text("title-status", "Reading")
        app.text("title-summary", "Jinwoo levels up.")
        assertEquals(
            listOf("tag-Action", "tag-Dungeon"),
            app.childTags("title-tags"),
        )
        val request = app.network.requests.last { it.url.startsWith(SERIES) }
        assertNull(request.headers["Authorization"])

        app.tap("back")
        app.has("library-reading")
    }

    @Test
    fun `a title waits for its details before showing its content`() {
        val backend = FakeBackend()
        val ref = backend.add("alpha", "Alpha")
        backend.file(ref, ListStatus.Reading)
        val details = backend.hold("details")
        app.backend = backend
        app.launch()
        app.tap("manga-alpha")
        app.has("title-loading")
        app.missing("title-name")
        app.missing("title-status")

        app.compose.runOnIdle { details.complete(Unit) }
        app.awaitIdle()
        app.text("title-name", "Alpha")
        app.missing("title-loading")
    }

    @Test
    fun `a title's loading indicator shows only once the wait passes 150 ms`() {
        val backend = FakeBackend()
        val ref = backend.add("alpha", "Alpha")
        backend.file(ref, ListStatus.Reading)
        val details = backend.hold("details")
        app.backend = backend
        app.launch()
        app.pauseClock()
        app.node("manga-alpha").performClick()
        app.frames { app.count("title-loading") > 0 }
        app.pauseClock()
        app.compose.mainClock.advanceTimeBy(140)
        app.compose.waitForIdle()
        assertEquals(0, app.loaders)
        app.compose.mainClock.advanceTimeBy(30)
        app.compose.waitForIdle()
        assertEquals(1, app.loaders)
        app.compose.mainClock.autoAdvance = true
        app.compose.runOnIdle { details.complete(Unit) }
        app.awaitIdle()
    }

    @Test
    fun `a title with stored details and colors opens without a loading indicator`() {
        library(upsert(1, "reading"))
        app.network.answer("$SERIES/1?schema=full", 200, fullSeries(1, "Solo Leveling"))
        app.image = { request -> solidCover(request, 0xFF43A047.toInt()) }
        app.launch()
        app.tap("manga-1")
        app.text("title-name", "Solo Leveling")
        app.tap("back")
        app.pauseClock()
        app.node("manga-1").performClick()
        app.frames(each = { assertEquals(0, app.loaders) }) { app.count("title-name") > 0 }
    }

    @Test
    fun `a tap lands on the Library the frame after Back from a title`() {
        library(upsert(1, "reading"), upsert(2, "reading"))
        app.network.answer("$SERIES/1?schema=full", 200, fullSeries(1, "Solo Leveling"))
        app.network.answer("$SERIES/2?schema=full", 200, fullSeries(2, "Pluto"))
        app.launch()
        app.tap("manga-1")
        app.text("title-name", "Solo Leveling")
        app.pauseClock()
        app.node("back").performClick()
        app.frames(limit = 3) { app.count("manga-2") > 0 }
        app.pauseClock()
        app.node("manga-2").performClick()
        app.compose.mainClock.autoAdvance = true
        app.awaitIdle()
        app.text("title-name", "Pluto")
    }

    @Test
    fun `a title waits for its cover colors and reveals its final palette`() {
        library(upsert(1, "reading"))
        app.network.answer("$SERIES/1?schema=full", 200, fullSeries(1, "Solo Leveling"))
        app.launch()
        val colors = CompletableDeferred<Unit>()
        val argb = 0xFF43A047.toInt()
        app.image = { request ->
            colors.await()
            solidCover(request, argb)
        }
        app.tap("manga-1")
        app.has("title-loading")
        app.missing("title-name")
        app.missing("title-status")

        app.compose.mainClock.autoAdvance = false
        app.compose.runOnIdle { colors.complete(Unit) }
        app.compose.waitUntil(timeoutMillis = 5_000) {
            app.compose.mainClock.advanceTimeByFrame()
            app.compose.onAllNodesWithTag("title-status").fetchSemanticsNodes().isNotEmpty()
        }
        val expected = seededColorScheme(ThemeSettings(), dark = false, argb)!!.secondaryContainer
        assertEquals(expected, statusColor())
        app.compose.mainClock.autoAdvance = true
        app.awaitIdle()
        assertEquals(expected, statusColor())
        app.text("title-name", "Solo Leveling")
        app.missing("title-loading")
    }

    @Test
    fun `a title is named as in the library, not by an alternate title`() {
        library(upsert(1, "reading"))
        app.network.answer(
            "$SERIES/1?schema=full",
            200,
            fullSeries(1, "Solo Leveling", alternateTitle = "Only I Level Up"),
        )
        app.launch()
        app.text("manga-1", "Solo Leveling")
        app.tap("manga-1")
        app.text("title-name", "Solo Leveling")
    }

    @Test
    fun `a new status is saved on MangaBaka and files the title on its shelf`() {
        library(upsert(1, "reading"), upsert(2, "reading", "2026-01-02T00:00:00Z"))
        app.network.answer("$SERIES/1?schema=full", 200, fullSeries(1, "Solo Leveling"))
        EntryStub(app.network, entryReply("reading"), after = entryReply("completed"))
        app.launch()
        app.tap("manga-1")
        app.tap("title-status")
        app.node("status-reading").assertIsSelected()
        app.tap("status-completed")
        app.text("title-status", "Completed")
        val write = app.network.requests.single { it.method == "PATCH" }
        assertEquals("PATCH", write.method)
        assertEquals("""{"state":"completed"}""", write.body)
        assertEquals("Bearer access", write.headers["Authorization"])

        app.tap("back")
        assertEquals(listOf("manga-2"), app.childTags("library-reading"))
        app.tap("shelf-archived")
        assertEquals(listOf("manga-1"), app.childTags("library-archived"))
    }

    @Test
    fun `a title stays open on the Library while another tab shows, and outlives a restart`() {
        library(upsert(1, "reading"))
        app.network.answer("$SERIES/1?schema=full", 200, fullSeries(1, "Solo Leveling"))
        app.launch()
        app.tap("manga-1")
        app.tap("tab-updates")
        app.tap("tab-library")
        app.text("title-name", "Solo Leveling")
        app.reload()
        app.selected("tab-library")
        app.text("title-name", "Solo Leveling")
        app.back()
        app.has("library-reading")
    }

    @Test
    fun `back from another tab opens the Library's open title`() {
        library(upsert(1, "reading"))
        app.network.answer("$SERIES/1?schema=full", 200, fullSeries(1, "Solo Leveling"))
        app.launch()
        app.tap("manga-1")
        app.tap("tab-updates")
        app.back()
        app.selected("tab-library")
        app.text("title-name", "Solo Leveling")
    }

    @Test
    fun `signing out closes the title open on the Library`() {
        library(upsert(1, "reading"))
        app.stubAuthServer()
        app.network.answer(PROFILE, 200, profile("reader"))
        app.network.answer("$SERIES/1?schema=full", 200, fullSeries(1, "Solo Leveling"))
        app.launch()
        app.tap("manga-1")
        app.tap("tab-settings")
        app.tap("settings-account")
        app.tap("sign-out")
        app.tap("tab-library")
        app.has("sign-in")
        app.missing("title-name")
    }

    @Test
    fun `a status MangaBaka refuses is not kept`() {
        library(upsert(1, "reading"))
        app.network.answer("$SERIES/1?schema=full", 200, fullSeries(1, "Solo Leveling"))
        EntryStub(app.network, entryReply("reading"), writeStatus = 422)
        app.launch()
        app.tap("manga-1")
        app.tap("title-status")
        app.tap("status-dropped")
        app.has("title-status-error")
        app.text("title-status", "Reading")
    }

    @Test
    fun `a status MangaBaka cannot take now stays shown without a failure`() {
        library(upsert(1, "reading"))
        app.network.answer("$SERIES/1?schema=full", 200, fullSeries(1, "Solo Leveling"))
        EntryStub(app.network, entryReply("reading"), writeStatus = 503)
        app.launch()
        app.tap("manga-1")
        app.tap("title-status")
        app.tap("status-dropped")
        app.text("title-status", "Dropped")
        app.missing("title-status-error")
    }

    private fun rate(score: Float) {
        app.node("rating-gauge").performSemanticsAction(SemanticsActions.SetProgress) {
            it(score)
        }
        app.awaitIdle()
    }

    @Test
    fun `a rating set on the gauge is saved on MangaBaka`() {
        library(upsert(1, "reading", rating = 87))
        app.network.answer("$SERIES/1?schema=full", 200, fullSeries(1, "Solo Leveling"))
        EntryStub(app.network, entryReply("reading", 87), after = entryReply("reading", 70))
        app.launch()
        app.tap("manga-1")
        app.text("title-score", "4.4")
        app.tap("title-score")
        app.text("rating-score", "4.4")
        app.node("rating-save").assertIsNotEnabled()
        rate(3.4f)
        app.text("rating-score", "3.5")
        app.text("rating-word", "Liked it")
        app.tap("rating-save")
        app.text("title-score", "3.5")
        val write = app.network.requests.single { it.method == "PATCH" }
        assertEquals("PATCH" to """{"rating":70}""", write.method to write.body)
    }

    @Test
    fun `a rating taken back to 0 is cleared`() {
        library(upsert(1, "reading", rating = 90))
        app.network.answer("$SERIES/1?schema=full", 200, fullSeries(1, "Solo Leveling"))
        EntryStub(app.network, entryReply("reading", 90), after = entryReply("reading"))
        app.launch()
        app.tap("manga-1")
        app.tap("title-score")
        rate(0f)
        app.text("rating-word", "Not rated")
        app.tap("rating-save")
        app.text("title-score", "Rate")
        assertEquals("""{"rating":0}""", app.network.requests.last { it.method == "PATCH" }.body)
    }

    @Test
    fun `a rating MangaBaka refuses is not kept`() {
        library(upsert(1, "reading"))
        app.network.answer("$SERIES/1?schema=full", 200, fullSeries(1, "Solo Leveling"))
        EntryStub(app.network, entryReply("reading"), writeStatus = 422)
        app.launch()
        app.tap("manga-1")
        app.text("title-score", "Rate")
        app.tap("title-score")
        rate(5f)
        app.text("rating-word", "Loved it")
        app.tap("rating-save")
        app.text("title-status-error", "MangaBaka did not save the rating. Try again.")
        app.text("title-score", "Rate")
    }

    @Test
    fun `a long summary folds until it is tapped`() {
        library(upsert(1, "reading"))
        app.network.answer(
            "$SERIES/1?schema=full",
            200,
            fullSeries(1, "Solo Leveling", description = "Jinwoo levels up. ".repeat(40)),
        )
        app.launch()
        app.tap("manga-1")
        app.node("title-summary").assertContentDescriptionEquals("Show more")
        app.tap("title-summary")
        app.node("title-summary").assertContentDescriptionEquals("Show less")
    }

    @Test
    fun `cached details open offline and a failed cover sample can be retried`() {
        library(upsert(1, "reading"))
        app.network.answer(
            "$SERIES/1?schema=full",
            200,
            fullSeries(1, "Solo Leveling", authors = listOf("Chu-Gong")),
        )
        app.launch()
        app.tap("manga-1")
        app.text("title-authors", "Chu-Gong")
        app.network.fail("$SERIES/1?schema=full")
        val argb = 0xFF43A047.toInt()
        app.image = { request -> solidCover(request, argb) }
        val expected = seededColorScheme(ThemeSettings(), dark = false, argb)!!.secondaryContainer
        app.tap("back")
        app.tap("manga-1")
        app.text("title-authors", "Chu-Gong")
        assertEquals(expected, statusColor())
        app.reload()
        app.text("title-authors", "Chu-Gong")
        assertEquals(expected, statusColor())
        assertEquals(1, app.network.requested("$SERIES/1?schema=full").size)
    }

    @Test
    fun `colorful and grey covers reuse their colors after reopening and restarting`() {
        val backend = FakeBackend()
        val green = backend.add("green", "Green")
        val grey = backend.add("grey", "Grey")
        backend.file(green, ListStatus.Reading)
        backend.file(grey, ListStatus.Reading)
        app.backend = backend
        app.preferences.set("theme.mode", "Light")
        app.preferences.set("theme.style", "Default")
        app.launch()
        val argb = 0xFF43A047.toInt()
        app.image = { request ->
            solidCover(
                request,
                if (request.data.toString().contains("green")) argb else 0xFF808080.toInt(),
            )
        }
        val settings = ThemeSettings(mode = ThemeMode.Light, style = ColorStyle.Default)
        val containers =
            mapOf(
                "green" to seededColorScheme(settings, dark = false, argb)!!.secondaryContainer,
                "grey" to colorScheme(settings, dark = false, wallpaper = null).secondaryContainer,
            )
        for ((id, expected) in containers) {
            app.tap("manga-$id")
            assertEquals(expected, statusColor())
            app.tap("back")
        }

        val unavailable = CompletableDeferred<Unit>()
        val missingImage = app.image
        app.image = { request ->
            unavailable.await()
            missingImage(request)
        }
        fun reopen() {
            for ((id, expected) in containers) {
                app.tap("manga-$id")
                app.has("title-name")
                app.missing("title-loading")
                assertEquals(expected, statusColor())
                app.tap("back")
            }
        }
        reopen()
        app.reload()
        reopen()
        app.compose.runOnIdle { unavailable.complete(Unit) }
        app.awaitIdle()
    }

    private fun solidCover(request: ImageRequest, color: Int): SuccessResult {
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        return SuccessResult(bitmap.asImage(), request, DataSource.MEMORY_CACHE)
    }

    private fun statusColor(): Color {
        val pixels = app.node("title-status").captureToImage().toPixelMap()
        return pixels[pixels.width / 2, 2]
    }

    @Test
    fun `details MangaBaka did not send can be asked for again`() {
        library(upsert(1, "reading"))
        app.network.fail("$SERIES/1?schema=full")
        app.launch()
        app.tap("manga-1")
        app.text("title-name", "Solo Leveling")
        app.missing("title-authors")
        app.network.answer(
            "$SERIES/1?schema=full",
            200,
            fullSeries(1, "Solo Leveling", authors = listOf("Chu-Gong")),
        )
        app.tap("title-retry")
        app.text("title-authors", "Chu-Gong")
    }

    @Test
    fun `a status filed over an entry added elsewhere updates it`() {
        val backend = FakeBackend()
        val gamma = backend.add("γ-3", "Gamma")
        backend.file(gamma, ListStatus.Reading)
        app.backend = backend
        app.launch()
        app.tap("manga-γ-3")
        // Removed, then filed again elsewhere, while the title screen stays open.
        backend.drop(gamma)
        runBlocking { app.container.library.sync() }
        app.awaitIdle()
        app.text("title-status", "Add to Library")
        app.missing("title-score")
        backend.file(gamma, ListStatus.Paused)
        backend.calls.clear()

        app.tap("title-status")
        app.tap("status-completed")

        // The backend's entry is read before the write, so it updates rather than adds.
        assertEquals(
            listOf("updateEntry(γ-3, Completed)"),
            backend.calls.filter { it.startsWith("addEntry(") || it.startsWith("updateEntry(") },
        )
        app.text("title-status", "Completed")
        app.missing("title-status-error")
    }

    private fun source(vararg listed: String) {
        app.sources = { listOf(CatalogSource(TestSource())) }
        app.network.answer(
            "$TEST_SOURCE/search?q=Solo%20Leveling",
            200,
            mangas("a" to "Solo Leveling"),
        )
        app.network.answer("$TEST_SOURCE/manga/a", 200, chapters(*listed))
        app.network.answer("$COLLECTIONS/1/collections", 200, collections(collection("ko", "ltr")))
    }

    private fun pull() {
        app.node("title-content").performTouchInput { swipeDown(top + height / 4, bottom) }
        app.awaitIdle()
    }

    private fun titleRequests(from: Int) =
        app.network.requests.drop(from).map { it.method to it.url }

    @Test
    fun `pulling a title asks again for its details, entry, direction and source chapters`() {
        library(upsert(1, "reading"))
        source(chapter("a/1", "Prologue", 1f))
        app.network.answer("$SERIES/1?schema=full", 200, fullSeries(1, "Old"))
        app.network.answer("$TEST_SOURCE/search?q=Old", 200, mangas("a" to "Old"))
        app.launch()
        app.tap("manga-1")
        app.text("title-name", "Old")
        app.has("chapter-a/1")
        app.network.answer("$SERIES/1?schema=full", 200, fullSeries(1, "New"))
        app.network.answer("$LIBRARY/1", 200, entryReply("paused"))
        app.network.answer(
            "$TEST_SOURCE/manga/a",
            200,
            chapters(chapter("a/2", "Chapter 2", 2f), chapter("a/1", "Prologue", 1f)),
        )
        val before = app.network.requests.size

        pull()

        app.text("title-name", "New")
        app.text("title-status", "Paused")
        app.has("chapter-a/2")
        val asked = titleRequests(before)
        assertEquals(5, asked.size)
        assertEquals(
            setOf(
                "GET" to "$BATCH?id=1",
                "GET" to "$SERIES/1?schema=full",
                "GET" to "$LIBRARY/1",
                "GET" to "$COLLECTIONS/1/collections",
            ),
            asked.dropLast(1).toSet(),
        )
        assertEquals("GET" to "$TEST_SOURCE/manga/a", asked.last())
    }

    @Test
    fun `a queued write is sent before a title pull asks anything`() {
        library(upsert(1, "reading"))
        source(chapter("a/1", "Prologue", 1f))
        app.network.answer("$SERIES/1?schema=full", 200, fullSeries(1, "Solo Leveling"))
        val entry =
            EntryStub(
                app.network,
                entryReply("reading"),
                writeStatus = 503,
                after = entryReply("paused"),
            )
        app.launch()
        app.tap("manga-1")
        app.tap("title-status")
        app.tap("status-paused")
        app.text("title-status", "Paused")
        val before = app.network.requests.size
        entry.writeStatus = 200

        pull()

        val asked = titleRequests(before)
        val write = asked.indexOfFirst { it.first == "PATCH" }
        val reads =
            asked.indices.filter { i ->
                listOf(BATCH, SERIES, COLLECTIONS, TEST_SOURCE).any {
                    asked[i].second.startsWith(it)
                }
            }
        assertTrue(write >= 0 && reads.isNotEmpty() && reads.all { it > write })
    }

    @Test
    fun `a title pull whose backend answers nothing offers to try again and keeps the stored details`() {
        library(upsert(1, "reading"))
        source(chapter("a/1", "Prologue", 1f))
        app.network.answer(
            "$SERIES/1?schema=full",
            200,
            fullSeries(1, "Solo Leveling", authors = listOf("Chu-Gong")),
        )
        app.launch()
        app.tap("manga-1")
        app.text("title-authors", "Chu-Gong")
        app.network.fail("$SERIES/1?schema=full")
        app.network.answer("$LIBRARY/1", 200, entryReply("reading"))

        pull()

        app.text("title-name", "Solo Leveling")
        app.has("title-retry")
        app.network.answer(
            "$SERIES/1?schema=full",
            200,
            fullSeries(1, "Solo Leveling", authors = listOf("Chu-Gong")),
        )
        app.tap("title-retry")
        app.text("title-authors", "Chu-Gong")
        app.missing("title-retry")
    }
}
