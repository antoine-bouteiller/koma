package app.koma.library

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.koma.testing.AppHarness
import app.koma.testing.BATCH
import app.koma.testing.CHANGES
import app.koma.testing.RECENT_EVENTS
import app.koma.testing.SERIES
import app.koma.testing.batch
import app.koma.testing.changes
import app.koma.testing.delete
import app.koma.testing.event
import app.koma.testing.events
import app.koma.testing.fullSeries
import app.koma.testing.series
import app.koma.testing.upsert
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LibraryTest {
    @get:Rule val app = AppHarness()

    private fun longShelf() {
        app.signedIn()
        val ids = 1..30
        app.network.answer(
            "$CHANGES?limit=1000",
            200,
            changes(
                "c1",
                false,
                *ids.map { upsert(it, "reading", "2026-01-01T00:00:00Z") }.toTypedArray(),
            ),
        )
        app.network.answer(BATCH, 200, batch(*ids.map { series(it, "Title $it") }.toTypedArray()))
        app.launch()
    }

    @Test
    fun `returning to the library after sign out does not replay the old shelves`() {
        longShelf()
        val model = LibraryViewModel(app.container)
        app.work { model.state.first { it is LibraryState.Shelves } }
        app.stubAuthServer()
        app.work { app.container.account.signOut() }
        assertEquals(LibraryState.Loading, app.work { model.state.first() })
    }

    private fun pull() {
        app.node("library-reading").performTouchInput { swipeDown(top + height / 4, bottom) }
        app.awaitIdle()
    }

    private fun barTop(): Dp = app.node("tabs").getUnclippedBoundsInRoot().top

    private fun rootBottom(): Dp = app.node("root").getUnclippedBoundsInRoot().bottom

    @Test
    fun `the shelves' tabs sit in the header, above the grid`() {
        longShelf()
        val header = app.node("header").getUnclippedBoundsInRoot()
        val shelves = app.node("shelves").getUnclippedBoundsInRoot()
        val first = app.node("manga-1").getUnclippedBoundsInRoot()
        assertTrue("${shelves.bottom} is in ${header.bottom}", shelves.bottom <= header.bottom)
        assertTrue("${first.top} is under ${header.bottom}", first.top >= header.bottom)
    }

    @Test
    fun `scrolling down hides the tab bar and the shelves' tabs, and scrolling up brings them back`() {
        longShelf()
        assertTrue(barTop() < rootBottom())
        app.node("library-reading").performTouchInput {
            swipeUp(centerY + height / 4, centerY - height / 4)
        }
        app.awaitIdle()
        assertEquals(rootBottom(), barTop())
        app.node("shelves").assertIsNotDisplayed()
        app.node("library-reading").performTouchInput {
            swipeDown(centerY - height / 4, centerY + height / 4)
        }
        app.awaitIdle()
        assertTrue(barTop() < rootBottom())
        app.node("shelves").assertIsDisplayed()
    }

    @Test
    fun `swiping to another shelf brings back the bars a scroll hid`() {
        app.signedIn()
        app.network.answer(
            "$CHANGES?limit=1000",
            200,
            changes(
                "c1",
                false,
                *(1..30).map { upsert(it, "reading", "2026-01-01T00:00:00Z") }.toTypedArray(),
                upsert(31, "paused", "2026-01-01T00:00:00Z"),
            ),
        )
        app.network.answer(
            BATCH,
            200,
            batch(*(1..31).map { series(it, "Title $it") }.toTypedArray()),
        )
        app.launch()
        app.node("library-reading").performTouchInput {
            swipeUp(centerY + height / 4, centerY - height / 4)
        }
        app.awaitIdle()
        app.node("shelves").assertIsNotDisplayed()
        app.node("shelf-pager").performTouchInput { swipeLeft() }
        app.awaitIdle()
        app.node("manga-31").assertIsDisplayed()
        app.node("shelves").assertIsDisplayed()
        assertTrue(barTop() < rootBottom())
    }

    private fun shelvesLeft(): Dp = app.node("shelves").getUnclippedBoundsInRoot().left

    @Test
    fun `the shelves' tabs slide with the library as a title opens and closes`() {
        longShelf()
        app.network.answer("$SERIES/1?schema=full", 200, fullSeries(1, "Title 1"))
        app.compose.mainClock.autoAdvance = false
        app.node("manga-1").performClick()
        app.compose.mainClock.advanceTimeBy(64)
        assertTrue("${shelvesLeft()} slides out", shelvesLeft() < 0.dp)
        app.compose.mainClock.autoAdvance = true
        app.awaitIdle()
        app.missing("shelves")

        app.compose.mainClock.autoAdvance = false
        app.node("back").performClick()
        app.compose.mainClock.advanceTimeBy(64)
        assertTrue("${shelvesLeft()} slides in", shelvesLeft() < 0.dp)
    }

    @Test
    fun `a title reopened as it closes slides in anew`() {
        longShelf()
        app.network.answer("$SERIES/1?schema=full", 200, fullSeries(1, "Title 1"))
        app.node("manga-1").performClick()
        app.awaitIdle()
        app.compose.mainClock.autoAdvance = false
        app.node("back").performClick()
        app.compose.mainClock.advanceTimeBy(96)
        app.node("manga-1").performClick()
        fun openingLeft() =
            app.compose.onAllNodesWithTag("title").fetchSemanticsNodes().last().boundsInRoot.left
        app.compose.mainClock.advanceTimeBy(32)
        val start = openingLeft()
        app.compose.mainClock.advanceTimeBy(32)
        assertTrue("${openingLeft()} slides in from $start", openingLeft() < start)
    }

    @Test
    fun `the grid holds still while a title opens over it and closes`() {
        longShelf()
        app.network.answer("$SERIES/1?schema=full", 200, fullSeries(1, "Title 1"))
        fun top() = app.node("manga-1").getUnclippedBoundsInRoot().top
        val top = top()
        app.compose.mainClock.autoAdvance = false
        app.node("manga-1").performClick()
        app.compose.mainClock.advanceTimeBy(64)
        assertEquals(top, top())
        app.compose.mainClock.autoAdvance = true
        app.awaitIdle()

        app.compose.mainClock.autoAdvance = false
        app.node("back").performClick()
        app.compose.mainClock.advanceTimeBy(32)
        assertEquals(top, top())
    }

    @Test
    fun `the library reads every page of the changes feed, sorts each shelf and leaves novels out`() {
        app.signedIn()
        app.network.answer(
            "$CHANGES?limit=1000",
            200,
            changes(
                "p2",
                true,
                upsert(1, "reading", "2026-01-01T00:00:00Z"),
                upsert(2, "rereading", "2026-01-03T00:00:00Z"),
                upsert(3, "completed", "2026-01-02T00:00:00Z"),
            ),
        )
        app.network.answer(
            "$CHANGES?limit=1000&cursor=p2",
            200,
            changes(
                "c1",
                false,
                upsert(4, "reading", "2026-01-04T00:00:00Z"),
                upsert(5, "rereading", "2026-01-05T00:00:00Z"),
                delete(1),
            ),
        )
        app.network.answer(
            BATCH,
            200,
            batch(
                series(2, "Berserk", "manga"),
                series(3, "Vagabond", "manga"),
                series(4, "Monster", "manga"),
                series(5, "Overlord", "novel"),
            ),
        )
        app.network.answer("$SERIES/1?schema=full", 404, """{"status":404}""")
        app.launch()
        assertEquals(listOf("manga-4", "manga-2"), app.childTags("library-reading"))
        app.text("manga-4", "Monster")
        app.missing("manga-1")
        app.missing("manga-5")
        app.tap("shelf-archived")
        assertEquals(listOf("manga-3"), app.childTags("library-archived"))
    }

    @Test
    fun `a shelf lists read titles by their last read, then the others by their last update`() {
        app.signedIn()
        app.network.answer(
            CHANGES,
            200,
            changes(
                "c1",
                false,
                upsert(1, "reading", "2026-01-05T00:00:00Z"),
                upsert(2, "reading", "2026-01-03T00:00:00Z"),
                upsert(3, "rereading", "2026-01-04T00:00:00Z"),
                upsert(4, "reading", "2026-01-01T00:00:00Z"),
            ),
        )
        app.network.answer(
            BATCH,
            200,
            batch(
                series(1, "Berserk"),
                series(2, "Vagabond"),
                series(3, "Pluto"),
                series(4, "Monster"),
            ),
        )
        app.network.answer(
            RECENT_EVENTS,
            200,
            events(
                50,
                "end",
                false,
                // Lowered progress is not a read.
                event(13, 4, 12, 10, "2026-01-06T00:00:00.000Z"),
                event(12, 2, 4, 5, "2026-01-03T00:00:00.000Z"),
                event(11, 1, 7, 8, "2026-01-02T00:00:00.000Z"),
            ),
        )
        app.launch()
        assertEquals(
            listOf("manga-2", "manga-1", "manga-3", "manga-4"),
            app.childTags("library-reading"),
        )
    }

    @Test
    fun `a later sync applies only library changes and keeps cached titles`() {
        app.signedIn()
        app.network.answer(
            "$CHANGES?limit=1000",
            200,
            changes(
                "c1",
                false,
                upsert(1, "reading", "2026-01-01T00:00:00Z"),
                upsert(2, "reading", "2026-01-02T00:00:00Z"),
            ),
        )
        app.network.answer(BATCH, 200, batch(series(1, "Berserk"), series(2, "Vagabond")))
        app.launch()
        app.text("manga-2", "Vagabond")
        app.network.fail("$CHANGES?limit=1000")
        app.network.answer(
            BATCH,
            200,
            batch(series(1, "Berserk"), series(2, "Changed title"), series(7, "Pluto")),
        )
        app.network.answer(
            "$CHANGES?limit=1000&cursor=c1",
            200,
            changes(
                "c2",
                false,
                upsert(7, "reading", "2026-01-03T00:00:00Z"),
                delete(1),
            ),
        )
        app.network.answer("$BATCH?id=7", 200, batch(series(7, "Pluto")))
        pull()
        app.text("manga-7", "Pluto")
        app.text("manga-2", "Vagabond")
        app.missing("manga-1")
    }

    @Test
    fun `a refused library cursor reads the whole library again`() {
        app.signedIn()
        app.network.answer(
            "$CHANGES?limit=1000",
            200,
            changes("c1", false, upsert(1, "reading", "2026-01-01T00:00:00Z")),
        )
        app.network.answer(BATCH, 200, batch(series(1, "Berserk"), series(2, "Vagabond")))
        app.launch()
        app.text("manga-1", "Berserk")
        app.network.answer(
            "$CHANGES?limit=1000&cursor=c1",
            400,
            """{"status":400,"message":"Invalid cursor: bootstrap again without one"}""",
        )
        app.network.answer(
            "$CHANGES?limit=1000",
            200,
            changes("c2", false, upsert(2, "reading", "2026-01-02T00:00:00Z")),
        )
        pull()
        app.text("manga-2", "Vagabond")
        app.missing("manga-1")
    }

    @Test
    fun `the library opens offline with what was stored`() {
        app.signedIn()
        app.network.answer(CHANGES, 200, changes("c1", false, upsert(1, "reading")))
        app.network.answer(BATCH, 200, batch(series(1, "Berserk")))
        app.launch()
        app.text("manga-1", "Berserk")
        app.network.fail(CHANGES)
        app.network.fail(BATCH)
        app.reload()
        app.text("manga-1", "Berserk")
        app.missing("library-retry")
    }

    @Test
    fun `a library MangaBaka never answered offers to try again`() {
        app.signedIn()
        app.network.fail(CHANGES)
        app.launch()
        app.has("library-retry")
        app.network.answer(CHANGES, 200, changes("c0", false))
        app.tap("library-retry")
        app.has("empty-library")
    }

    @Test
    fun `an empty MangaBaka library says what will show up there`() {
        app.signedIn()
        app.network.answer(CHANGES, 200, changes("c0", false))
        app.launch()
        app.has("empty-library")
        app.missing("signed-out")
    }

    @Test
    fun `a change of an unknown kind is skipped`() {
        app.signedIn()
        app.network.answer(
            CHANGES,
            200,
            changes(
                "c1",
                false,
                """{"type":"entry","action":"archive","revision":2,"current":{}}""",
                upsert(1, "reading"),
            ),
        )
        app.network.answer(BATCH, 200, batch(series(1, "Berserk")))
        app.launch()
        app.text("manga-1", "Berserk")
    }

    @Test
    fun `the selected shelf survives a visit to another tab`() {
        app.signedIn()
        app.network.answer(
            CHANGES,
            200,
            changes("c1", false, upsert(1, "reading"), upsert(5, "completed", revision = 5)),
        )
        app.network.answer(BATCH, 200, batch(series(1, "Berserk"), series(5, "Pluto")))
        app.launch()
        app.tap("shelf-archived")
        app.tap("tab-updates")
        app.tap("tab-library")
        app.selected("shelf-archived")
    }

    @Test
    fun `the later shelf lists planned and paused titles, the archived shelf completed and dropped`() {
        app.signedIn()
        app.network.answer(
            CHANGES,
            200,
            changes(
                "c1",
                false,
                upsert(1, "reading", "2026-01-01T00:00:00Z"),
                upsert(5, "completed", "2026-01-04T00:00:00Z"),
                upsert(6, "paused", "2026-01-03T00:00:00Z"),
                upsert(7, "dropped", "2026-01-02T00:00:00Z"),
                upsert(8, "plan_to_read", "2026-01-05T00:00:00Z"),
            ),
        )
        app.network.answer(
            BATCH,
            200,
            batch(
                series(1, "Berserk"),
                series(5, "Pluto"),
                series(6, "Monster"),
                series(7, "Vinland"),
                series(8, "Vagabond"),
            ),
        )
        app.launch()
        assertEquals(listOf("manga-1"), app.childTags("library-reading"))
        app.tap("shelf-later")
        app.selected("shelf-later")
        assertEquals(listOf("manga-8", "manga-6"), app.childTags("library-later"))
        app.tap("shelf-archived")
        app.selected("shelf-archived")
        assertEquals(listOf("manga-5", "manga-7"), app.childTags("library-archived"))
    }
}
