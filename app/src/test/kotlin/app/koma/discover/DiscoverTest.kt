package app.koma.discover

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import app.koma.data.Feed
import app.koma.data.Kind
import app.koma.data.ListStatus
import app.koma.data.Paged
import app.koma.testing.AppHarness
import app.koma.testing.BATCH
import app.koma.testing.CHANGES
import app.koma.testing.FakeBackend
import app.koma.testing.batch
import app.koma.testing.changes
import app.koma.testing.series
import java.io.IOException
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CompletableDeferred
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val SEARCH = "https://api.mangabaka.org/v2/series/search"
private const val TRENDING = "$SEARCH?sort_by=trending_7d"
private const val TOP = "$SEARCH?sort_by=score_desc"
private const val POPULAR = "$SEARCH?sort_by=popularity_desc"
private const val FOR_ME = "https://api.mangabaka.org/v1/my/series/recommendations"
private const val EXCLUSIONS = "&not_content_rating=erotica&not_content_rating=pornographic"
private val ADULT_RATINGS = listOf("erotica", "pornographic")

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w420dp-h820dp")
class DiscoverTest {
    @get:Rule val app = AppHarness()

    @Test
    fun `Discover header icons reveal search and filters only on demand`() {
        listOf(TRENDING, TOP, POPULAR).forEachIndexed { index, feed ->
            app.network.answer(feed, 200, page(card(index + 1, "Card $index")))
        }
        openDiscover()
        app.missing("discover-search")
        app.missing("discover-kind-manhwa")
        val title = app.node("title-discover").getUnclippedBoundsInRoot()
        for (action in listOf("discover-toggle-filters", "discover-toggle-search")) {
            val bounds = app.node(action).getUnclippedBoundsInRoot()
            assertTrue(
                bounds.left >= title.right && bounds.top < title.bottom && bounds.bottom > title.top
            )
        }

        app.tap("discover-toggle-filters")
        app.node("discover-kind-manhwa").assertIsDisplayed()
        app.missing("discover-search")
        app.compose.mainClock.autoAdvance = false
        app.node("discover-toggle-search").performClick()
        app.compose.mainClock.advanceTimeBy(64)
        app.has("discover-kind-manhwa")
        app.missing("discover-search")
        app.compose.mainClock.autoAdvance = true
        app.awaitIdle()
        app.node("discover-search").assertIsDisplayed()
        app.missing("discover-kind-manhwa")
        app.tap("discover-toggle-search")
        app.missing("discover-search")

        app.node("discover-feed-rows").performTouchInput { swipeUp() }
        app.tap("discover-toggle-filters")
        app.node("discover-kind-manhwa").assertIsDisplayed()
    }

    @Test
    fun `the catalog rating sits in a badge at the bottom left of the cover`() {
        app.network.answer(TRENDING, 200, page(card(1, "Rated title")))
        openDiscover()

        app.node("discover-card-1").assertTextContains("4.2")
        val card = app.node("discover-card-1").getUnclippedBoundsInRoot()
        val title =
            app.compose
                .onNodeWithText("Rated title", useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
        val badge =
            app.compose
                .onNodeWithTag("discover-rating-1", useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
        assertTrue(badge.left - card.left in 0.dp..12.dp)
        assertTrue(title.top - badge.bottom in 0.dp..20.dp)
    }

    @Test
    fun `Discover cards show the current library status on the top left`() {
        val backend = FakeBackend()
        val saved = backend.add("saved", "Saved title")
        val unsaved = backend.add("unsaved", "Unsaved title")
        backend.file(saved, ListStatus.Reading)
        backend.onDiscover = { feed, _, _ ->
            if (feed == Feed.Trending) Paged(backend.media(listOf(saved, unsaved)), false) else null
        }
        app.backend = backend
        openDiscover()

        val status = app.compose.onNodeWithTag("discover-status-saved", useUnmergedTree = true)
        status.assertContentDescriptionEquals("Reading")
        val card = app.node("discover-card-saved").getUnclippedBoundsInRoot()
        val badge = status.getUnclippedBoundsInRoot()
        assertTrue(badge.left - card.left in 0.dp..16.dp)
        assertTrue(badge.top - card.top in 0.dp..16.dp)
        app.compose
            .onNodeWithTag("discover-status-unsaved", useUnmergedTree = true)
            .assertDoesNotExist()

        app.work { app.container.library.setStatus(saved, ListStatus.Paused) }
        status.assertContentDescriptionEquals("Paused")
        app.tap("discover-title-trending")
        app.has("discover-grid")
        status.assertContentDescriptionEquals("Paused")
        app.work { app.container.account.signOut() }
        app.has("discover-card-saved")
        status.assertDoesNotExist()
    }

    @Test
    fun `long Discover card titles are ellipsized on one line`() {
        val title = "A very long Discover title that cannot fit on a single card"
        app.network.answer(TRENDING, 200, page(card(1, title)))
        openDiscover()
        val layouts = mutableListOf<TextLayoutResult>()
        app.compose.onNodeWithText(title, useUnmergedTree = true).performSemanticsAction(
            SemanticsActions.GetTextLayoutResult
        ) {
            it(layouts)
        }
        assertEquals(1, layouts.single().lineCount)
        assertTrue(layouts.single().isLineEllipsized(0))
    }

    @Test
    @Config(qualifiers = "w420dp-h1500dp")
    fun `feed rows stay in place while public feeds and slower recommendations load`() {
        val replies = Feed.entries.associateWith { CompletableDeferred<Unit>() }
        val rows = listOf("for-me", "trending", "top", "popular")
        app.backend =
            FakeBackend().apply {
                val titles = Feed.entries.associateWith { add(it.name, it.name) }
                onDiscover = { feed, _, _ ->
                    replies.getValue(feed).await()
                    Paged(media(listOf(titles.getValue(feed))), false)
                }
            }
        openDiscover()
        rows.forEach { app.has("discover-loading-$it") }
        fun rowBounds() = rows.map {
            app.node("discover-feed-$it").getUnclippedBoundsInRoot()
        }
        val initialBounds = rowBounds()

        app.compose.runOnIdle {
            replies.filterKeys { it != Feed.ForMe }.values.forEach { it.complete(Unit) }
        }
        app.has("discover-card-Trending")
        app.has("discover-loading-for-me")
        assertEquals(initialBounds, rowBounds())

        app.compose.runOnIdle { replies.getValue(Feed.ForMe).complete(Unit) }
        app.has("discover-card-ForMe")
        app.missing("discover-loading-for-me")
        assertEquals(initialBounds, rowBounds())
    }

    @Test
    @Config(qualifiers = "w420dp-h1500dp")
    fun `shows feeds and cards in backend order and sends the selected kind`() {
        signedInRecommendations(21, 22)
        app.network.answer(TRENDING, 200, page(card(1, "Trend one"), card(2, "Trend two")))
        app.network.answer(TOP, 200, page(card(4, "Top one"), card(3, "Top two")))
        app.network.answer(POPULAR, 200, page(card(6, "Popular one"), card(5, "Popular two")))
        openDiscover()

        assertEquals(
            listOf("for-me", "trending", "top", "popular").map { "discover-feed-$it" },
            app.childTags("discover-feed-rows"),
        )
        assertEquals(
            listOf("discover-card-21", "discover-card-22"),
            app.childTags("discover-row-for-me"),
        )
        assertEquals(
            listOf("discover-card-1", "discover-card-2"),
            app.childTags("discover-row-trending"),
        )
        assertEquals(
            listOf("discover-card-4", "discover-card-3"),
            app.childTags("discover-row-top"),
        )
        assertEquals(
            listOf("discover-card-6", "discover-card-5"),
            app.childTags("discover-row-popular"),
        )
        app.text("discover-title-for-me", "For Me")
        app.text("discover-title-trending", "Trending")
        app.text("discover-title-top", "Top rated")
        app.text("discover-title-popular", "Popular")
        app.node("discover-card-1").assertTextContains("4.2")

        app.tap("discover-toggle-filters")
        app.tap("discover-kind-manhwa")
        val requests =
            app.network.requests.filter { it.url.startsWith(SEARCH) || it.url.startsWith(FOR_ME) }
        assertEquals(8, requests.size)
        for (request in requests) {
            assertEquals(listOf("20"), params(request.url, "limit"))
            assertEquals(listOf("novel"), params(request.url, "type_not"))
            if (request.url.startsWith(SEARCH)) assertNull(request.headers["Authorization"])
        }
        for (prefix in listOf(FOR_ME, TRENDING, TOP, POPULAR)) {
            assertEquals(
                listOf("manhwa"),
                params(requests.last { it.url.startsWith(prefix) }.url, "type"),
            )
        }
    }

    @Test
    fun `uses an injected backend and hides an unsupported feed`() {
        app.backend =
            FakeBackend(signedIn = false).apply {
                val trend = add("shelf:hot", "An Impossible Trend", 4.7)
                val top = add("shelf:high", "An Impossible Top Title")
                onDiscover = { feed, _, _ ->
                    when (feed) {
                        Feed.Trending -> Paged(media(listOf(trend)), false)
                        Feed.Top -> Paged(media(listOf(top)), false)
                        else -> null
                    }
                }
            }
        openDiscover()
        app.node("discover-card-shelf:hot").assertTextContains("An Impossible Trend")
        app.node("discover-card-shelf:high").assertTextContains("An Impossible Top Title")
        app.missing("discover-feed-popular")
        app.tap("discover-card-shelf:hot")
        app.text("title-name", "An Impossible Trend")
    }

    @Test
    fun `shows kind-filtered recommendations in backend order with ratings`() {
        app.backend =
            FakeBackend().apply {
                val first = add("shelf:b", "Earlier Recommendation", 3.2)
                val second = add("shelf:a", "Later Recommendation", 4.6)
                onDiscover = { feed, filters, _ ->
                    if (feed == Feed.ForMe && filters.kinds == setOf(Kind.Manhwa)) {
                        Paged(media(listOf(first, second)), false)
                    } else null
                }
            }
        openDiscover()
        app.missing("discover-feed-for-me")
        app.tap("discover-toggle-filters")
        app.tap("discover-kind-manhwa")
        assertEquals(
            listOf("discover-card-shelf:b", "discover-card-shelf:a"),
            app.childTags("discover-row-for-me"),
        )
        app.node("discover-card-shelf:b").assertTextContains("3.2")
        app.node("discover-card-shelf:a").assertTextContains("4.6")
    }

    @Test
    fun `keeps public feeds usable when recommendations are unsupported empty or fail and clears them on sign-out`() {
        var reply: Continuation<Unit>? = null
        var waiting = false
        val backend =
            FakeBackend().apply {
                val trend = add("public", "Public Card")
                val recommendation = add("private", "Recommendation")
                onDiscover = { feed, filters, _ ->
                    when (feed) {
                        Feed.Trending -> Paged(media(listOf(trend)), false)
                        Feed.ForMe ->
                            when (filters.kinds?.singleOrNull()) {
                                Kind.Manga ->
                                    if (waiting) {
                                        suspendCoroutine<Unit> { reply = it }
                                        Paged(media(listOf(recommendation)), false)
                                    } else throw IOException("No recommendations today")
                                Kind.Manhwa -> Paged(emptyList(), false)
                                Kind.Manhua -> Paged(media(listOf(recommendation)), false)
                                else -> null
                            }
                        else -> null
                    }
                }
            }
        app.backend = backend
        openDiscover()
        app.missing("discover-feed-for-me")
        app.has("discover-card-public")
        app.tap("discover-toggle-filters")
        for (kind in listOf("manga", "manhwa")) {
            app.tap("discover-kind-$kind")
            app.missing("discover-feed-for-me")
            app.has("discover-card-public")
            app.tap("discover-kind-$kind")
        }
        app.tap("discover-kind-manhua")
        app.has("discover-card-private")
        app.work { app.container.account.signOut() }
        app.missing("discover-card-private")
        app.has("discover-card-public")
        app.work { app.container.account.signIn() }
        app.has("discover-card-private")
        app.compose.runOnIdle { waiting = true }
        app.tap("discover-kind-manhua")
        app.tap("discover-kind-manga")
        val pending = checkNotNull(reply)
        app.work { app.container.account.signOut() }
        app.missing("discover-card-private")
        val forMeCount = backend.calls.count { it.startsWith("discover(ForMe,") }
        app.compose.runOnIdle { pending.resume(Unit) }
        app.awaitIdle()
        app.missing("discover-feed-for-me")
        app.tap("discover-kind-manga")
        app.tap("discover-kind-manhua")
        app.has("discover-card-public")
        app.missing("discover-feed-for-me")
        assertEquals(forMeCount, backend.calls.count { it.startsWith("discover(ForMe,") })
    }

    @Test
    fun `a failed public row can retry without losing another row`() {
        app.network.answer(TRENDING, 200, page(card(1, "Available")))
        app.network.answer(TOP, 500, "{}")
        openDiscover()
        app.has("discover-card-1")
        app.missing("discover-feed-top")
        app.network.answer(TOP, 200, page(card(2, "Recovered")))
        app.tap("discover-retry-top")
        app.has("discover-card-1")
        app.has("discover-card-2")
        assertEquals(1, app.network.requested(TRENDING).size)
    }

    @Test
    fun `an offline restart restores the public cache but not recommendations`() {
        signedInRecommendations(21)
        app.network.answer(TRENDING, 200, page(card(1, "From the public feed")))
        openDiscover()
        app.has("discover-card-21")
        app.has("discover-card-1")

        app.epoch = app.epoch.plusSeconds(15 * 60L)
        app.network.fail(FOR_ME)
        app.network.fail(TRENDING)
        app.reload()
        app.has("discover-card-1")
        app.missing("discover-card-21")
        assertEquals(2, app.network.requested(FOR_ME).size)
    }

    @Test
    fun `opens a feed from its title or Show more and stops paging at the end`() {
        app.network.answer(
            TOP,
            200,
            page(*(100..119).map { card(it, "Title $it") }.toTypedArray(), next = true),
        )
        app.network.answer(
            "$TOP&page=2",
            200,
            page(card(119, "Title 119"), card(201, "Last Title")),
        )
        app.network.answer(POPULAR, 200, page(card(300, "One Popular Title")))
        openDiscover()
        app.tap("discover-toggle-filters")
        app.tap("discover-kind-manhwa")
        app.has("discover-card-300")
        app.missing("discover-show-more-popular")
        val sectionTitle =
            app.compose
                .onNodeWithText("Top rated", useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
        val sectionArrow =
            app.compose
                .onNodeWithTag("discover-title-arrow-top", useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
        assertTrue(sectionArrow.left >= sectionTitle.right)
        app.tap("discover-title-top")
        app.has("discover-card-100")
        val beforeScroll = app.network.requested(TOP)
        assertTrue(beforeScroll.none { params(it, "page") == listOf("2") })
        app.node("discover-grid").performScrollToIndex(19)
        app.awaitIdle()
        app.node("discover-grid").performScrollToIndex(21)
        app.node("discover-card-201").assertTextContains("Last Title")
        app.compose.onAllNodesWithTag("discover-card-119").assertCountEquals(2)
        val appended = app.network.requested(TOP).filter { params(it, "page") != listOf("1") }
        assertEquals(1, appended.size)
        assertEquals(listOf("2"), params(appended.single(), "page"))
        assertEquals(listOf("manhwa"), params(appended.single(), "type"))

        app.back()
        val row = app.node("discover-row-top")
        row.performScrollToNode(hasTestTag("discover-show-more-top"))
        val rowBounds = row.getUnclippedBoundsInRoot()
        val more = app.node("discover-show-more-top").getUnclippedBoundsInRoot()
        assertTrue((more.top + more.bottom) - (rowBounds.top + rowBounds.bottom) in (-1).dp..1.dp)
        val label =
            app.compose
                .onNodeWithText("Show more", useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
        val arrow =
            app.compose
                .onNodeWithTag("discover-show-more-arrow-top", useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
        assertTrue(arrow.left >= label.right)
        app.tap("discover-show-more-top")
        app.has("discover-card-100")
    }

    @Test
    fun `submits search and pages through the results in relevance order`() {
        val search = "$SEARCH?q=berserk"
        app.network.answer(
            search,
            200,
            page(
                card(22, "Best Match"),
                card(21, "Second Match"),
                *(100..117).map { card(it, "Match $it") }.toTypedArray(),
                next = true,
            ),
        )
        app.network.answer("$search&page=2", 200, page(card(200, "Later Match")))
        openDiscover()
        app.tap("discover-toggle-filters")
        app.tap("discover-kind-manhwa")
        app.tap("discover-toggle-search")
        val field = app.node("discover-search")
        field.performTextInput("berserk")
        app.awaitIdle()
        assertTrue(app.network.requested(search).isEmpty())
        field.performImeAction()
        app.awaitIdle()

        val first = app.network.requests.single { it.url.startsWith(search) }
        assertEquals(listOf("berserk"), params(first.url, "q"))
        assertTrue(params(first.url, "sort_by").isEmpty())
        assertNull(first.headers["Authorization"])
        assertEquals(listOf("manhwa"), params(first.url, "type"))
        assertEquals(
            listOf("discover-card-22", "discover-card-21"),
            app.childTags("discover-grid").take(2),
        )
        app.node("discover-grid").performScrollToIndex(19)
        app.awaitIdle()
        app.node("discover-grid").performScrollToIndex(20)
        app.node("discover-card-200").assertTextContains("Later Match")
        assertEquals(
            listOf("1", "2"),
            app.network.requested(search).map { params(it, "page").single() },
        )
    }

    @Test
    fun `hides adult titles by default and reloads open lists with the persisted library setting`() {
        signedInRecommendations(21)
        val search = "$SEARCH?q=berserk"
        app.network.answer(
            "$TRENDING&page=1&limit=20&type_not=novel$EXCLUSIONS",
            200,
            page(card(1, "Filtered Feed Card")),
        )
        app.network.answer(TRENDING, 200, page(card(2, "Unfiltered Feed Card")))
        app.network.answer(
            "$search&page=1&limit=20&type_not=novel$EXCLUSIONS",
            200,
            page(card(3, "Filtered Search Card")),
        )
        app.network.answer(search, 200, page(card(4, "Unfiltered Search Card")))
        openDiscover()
        app.has("discover-card-1")
        app.tap("discover-toggle-search")
        val field = app.node("discover-search")
        field.performTextInput("berserk")
        field.performImeAction()
        app.awaitIdle()
        app.has("discover-card-3")
        assertEquals(
            List(5) { ADULT_RATINGS },
            app.network.requests
                .filter { it.url.startsWith(SEARCH) || it.url.startsWith(FOR_ME) }
                .map { params(it.url, "not_content_rating") },
        )

        app.tap("tab-settings")
        app.tap("settings-library")
        app.node("discover-hide-adult").performScrollTo().assertIsOn()
        app.tap("discover-hide-adult")
        app.node("discover-hide-adult").assertIsOff()
        app.back()
        app.tap("tab-discover")
        app.selected("tab-discover")
        app.text("title-discover-search-results", "berserk")
        app.has("discover-card-4")
        app.missing("discover-card-3")
        assertTrue(params(app.network.requested(search).last(), "not_content_rating").isEmpty())
        app.reload()
        app.has("discover-card-4")
        assertTrue(params(app.network.requested(search).last(), "not_content_rating").isEmpty())
        app.back()
        app.has("discover-card-2")
        app.missing("discover-card-1")
        for (prefix in listOf(TRENDING, TOP, POPULAR, FOR_ME)) {
            assertTrue(params(app.network.requested(prefix).last(), "not_content_rating").isEmpty())
        }
    }

    /** How many Discover rows show placeholders. */
    private fun loadingRows(): Int =
        app.compose
            .onAllNodes(
                SemanticsMatcher("a loading row") {
                    it.config
                        .getOrNull(SemanticsProperties.TestTag)
                        ?.startsWith("discover-loading-") == true
                }
            )
            .fetchSemanticsNodes()
            .size

    /** Opens [card]'s title, then comes back, checking every frame back with [each]. */
    private fun visitAndReturn(card: String, each: () -> Unit, back: () -> Boolean) {
        app.tap(card)
        app.has("title-name")
        app.pauseClock()
        app.node("back").performClick()
        app.frames(each = each, done = back)
        app.awaitIdle()
    }

    @Test
    fun `Discover rows come back at once and refresh in place`() {
        var forMe: suspend () -> String = { "ForMe" }
        app.backend =
            FakeBackend().apply {
                val titles = (Feed.entries.map { it.name } + "Fresh").associateWith { add(it, it) }
                onDiscover = { feed, _, _ ->
                    val title = if (feed == Feed.ForMe) forMe() else feed.name
                    Paged(media(listOf(titles.getValue(title))), false)
                }
            }
        openDiscover()
        app.has("discover-card-ForMe")

        val reply = CompletableDeferred<Unit>()
        forMe = {
            reply.await()
            "Fresh"
        }
        visitAndReturn("discover-card-Trending", { assertEquals(0, loadingRows()) }) {
            app.count("discover-card-ForMe") > 0
        }
        app.has("discover-card-ForMe")
        app.compose.runOnIdle { reply.complete(Unit) }
        app.has("discover-card-Fresh")
        app.missing("discover-card-ForMe")

        forMe = { throw IOException("Unreachable.") }
        visitAndReturn("discover-card-Trending", { assertEquals(0, loadingRows()) }) {
            app.count("discover-card-Fresh") > 0
        }
        app.has("discover-card-Fresh")
        app.missing("discover-retry-for-me")
    }

    @Test
    fun `a feed page and search results keep their pages and place after a title`() {
        val backend =
            FakeBackend(signedIn = false).apply {
                val titles = (1..25).map { add("t$it", "Title $it") }
                suspend fun paged(page: Int) =
                    if (page == 1) Paged(media(titles.take(20)), true)
                    else Paged(media(titles.drop(20)), false)
                onDiscover = { _, _, page -> paged(page) }
                onSearch = { _, _, page -> paged(page) }
            }
        app.backend = backend
        openDiscover()
        fun keepsPlace() {
            app.node("discover-grid").performScrollToNode(hasTestTag("discover-card-t23"))
            app.awaitIdle()
            val left = app.node("discover-card-t23").getUnclippedBoundsInRoot()
            fun lists() = backend.calls.filterNot { it.startsWith("details(") }
            val calls = lists()
            visitAndReturn("discover-card-t23", { assertEquals(0, app.loaders) }) {
                app.count("discover-card-t23") > 0
            }
            assertEquals(left, app.node("discover-card-t23").getUnclippedBoundsInRoot())
            assertEquals(calls, lists())
        }

        app.tap("discover-title-top")
        keepsPlace()
        app.back()
        app.tap("discover-toggle-search")
        app.node("discover-search").performTextInput("title")
        app.node("discover-search").performImeAction()
        app.awaitIdle()
        keepsPlace()
    }

    private fun openDiscover() {
        app.network.answer(SEARCH, 200, page())
        app.launch()
        app.tap("tab-discover")
    }

    private fun signedInRecommendations(vararg ids: Int) {
        app.signedIn()
        app.network.answer(CHANGES, 200, changes("synced", false))
        app.network.answer(
            FOR_ME,
            200,
            """{"pagination":{"next":null},"results":[${ids.joinToString(",") { """{"id":$it}""" }}]}""",
        )
        app.network.answer(
            BATCH,
            200,
            batch(*ids.reversed().map { series(it, "Recommendation $it") }.toTypedArray()),
        )
    }
}

private fun params(url: String, name: String) = url.toHttpUrl().queryParameterValues(name)

private fun card(id: Int, title: String) =
    """{"id":$id,"state":"active","titles":[{"language":"en","title":"$title","is_primary":true}],"type":"manhwa","rating":84,"content_rating":"safe"}"""

private fun page(vararg titles: String, next: Boolean = false) =
    """{"pagination":{"next":${if (next) "\"$SEARCH?page=2\"" else "null"}},"data":[${titles.joinToString(",")}]}"""
