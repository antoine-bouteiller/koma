package app.koma.data

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performSemanticsAction
import app.koma.testing.AppHarness
import app.koma.testing.BATCH
import app.koma.testing.CHANGES
import app.koma.testing.LIBRARY
import app.koma.testing.SERIES
import app.koma.testing.batch
import app.koma.testing.changes
import app.koma.testing.fullSeries
import app.koma.testing.readerChapter
import app.koma.testing.series
import app.koma.testing.upsert
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

private const val ENTRY = "$LIBRARY/1"

@RunWith(RobolectricTestRunner::class)
class OutboxLifecycleTest {
    @get:Rule val app = AppHarness()
    private val ref = MediaRef(BackendId.MangaBaka, "1")

    @Test
    fun `an offline status and rating survive a restart and flush as one write`() {
        openTitle()
        app.network.fail(ENTRY)

        status("completed")
        app.tap("title-score")
        app.node("rating-gauge").performSemanticsAction(SemanticsActions.SetProgress) { it(4f) }
        app.tap("rating-save")
        app.text("title-status", "Completed")
        app.text("title-score", "4.0")
        app.missing("title-status-error")
        assertEquals(1, pendingTitles())

        app.reload()
        app.text("title-status", "Completed")
        app.text("title-score", "4.0")
        app.missing("title-status-error")
        assertTrue(entryRequests().none { it.method == "PATCH" })

        answerEntryWrites(stateAfter = "completed", ratingAfter = 80)
        assertTrue(app.runOutbox())
        assertWriteAndReadback("""{"state":"completed","rating":80}""")
        assertEquals(0, pendingTitles())
    }

    @Test
    fun `two chapters finished offline and a manual status flush as one write`() {
        openTitle()
        app.network.fail(ENTRY)

        app.work {
            val reader = app.container.reader
            val session = reader.begin(ref)
            reader.finish(session, readerChapter("/4.5", 4.5f))
            reader.finish(session, readerChapter("/4.6", 4.6f))
        }
        status("paused")
        assertEquals(1, pendingTitles())

        answerEntryWrites(stateAfter = "paused", progressAfter = 4.6)
        assertTrue(app.runOutbox())
        assertWriteAndReadback("""{"state":"paused","progress_chapter":4.6}""")
        val confirmed = app.work { checkNotNull(app.container.library.entry(ref).first()) }
        assertEquals(4.6, confirmed.entry.progress)
        assertEquals(ListStatus.Paused, confirmed.entry.status)
        assertFalse(confirmed.pending)
    }

    @Test
    fun `a refused status is replaced by the freshly read entry and reports the save failure`() {
        openTitle()
        answerEntryWrites(patchCode = 422, stateAfter = "paused")

        status("dropped")

        assertWriteAndReadback("""{"state":"dropped"}""")
        app.text("title-status", "Paused")
        app.has("title-status-error")
        assertEquals(0, pendingTitles())
    }

    @Test
    fun `a temporarily failed status stays visible and the worker seam asks to retry`() {
        openTitle()
        answerEntryWrites(patchCode = 503)

        status("dropped")
        app.text("title-status", "Dropped")
        app.missing("title-status-error")
        assertEquals(1, app.outboxScheduled.get())
        assertFalse(app.runOutbox())
        assertEquals(1, pendingTitles())

        answerEntryWrites(stateAfter = "dropped")
        assertTrue(app.runOutbox())
        assertWriteAndReadback("""{"state":"dropped"}""")
        assertEquals(0, pendingTitles())
    }

    private fun openTitle() {
        app.signedIn()
        app.network.answer(CHANGES, 200, changes("c1", false, upsert(1, "reading", progress = 4)))
        app.network.answer(BATCH, 200, batch(series(1, "Title")))
        app.network.answer("$SERIES/1?schema=full", 200, fullSeries(1, "Title"))
        app.launch()
        app.tap("manga-1")
        app.text("title-status", "Reading")
    }

    private fun status(state: String) {
        app.tap("title-status")
        app.tap("status-$state")
    }

    private fun pendingTitles() = app.work { app.container.account.pendingWrites.first() }

    private fun entryRequests() = app.network.requests.filter { it.url == ENTRY }

    private fun assertWriteAndReadback(body: String) {
        val requests = entryRequests()
        assertEquals(listOf("GET", "PATCH", "GET"), requests.map { it.method })
        assertEquals(Json.parseToJsonElement(body), Json.parseToJsonElement(requests[1].body))
    }

    private fun answerEntryWrites(
        patchCode: Int = 200,
        stateAfter: String = "reading",
        progressAfter: Double = 4.0,
        ratingAfter: Int? = null,
    ) {
        app.network.requests.clear()
        var attempted = false
        app.network.whileInFlight = { request ->
            if (request.url == ENTRY) {
                when (request.method) {
                    "GET" -> {
                        val state = if (attempted) stateAfter else "reading"
                        val progress = if (attempted) progressAfter else 4.0
                        val rating = if (attempted) ratingAfter else null
                        app.network.answer(
                            ENTRY,
                            200,
                            """{"data":{"series_id":1,"state":"$state","progress_chapter":$progress,"rating":$rating}}""",
                        )
                    }
                    "PATCH" -> {
                        app.network.answer(
                            ENTRY,
                            patchCode,
                            """{"status":$patchCode,"data":true}""",
                        )
                        attempted = true
                    }
                    else -> error("Unexpected entry request: ${request.method}")
                }
            }
        }
    }
}
