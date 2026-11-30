package app.koma.settings

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import app.koma.data.DownloadKey
import app.koma.data.DownloadRequest
import app.koma.data.DownloadSettings
import app.koma.source.CatalogSource
import app.koma.testing.AppHarness
import app.koma.testing.TEST_SOURCE
import app.koma.testing.TestSource
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import java.io.IOException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Chapters named like their url, of a manga no title lists. */
private fun request(name: String) =
    DownloadRequest(DownloadKey(77, "listing", name), "Solo Leveling", "Chapter $name")

private fun tag(name: String) = "queue-77-listing-$name"

/** Every chapter has 3 pages and stalls on its third image. */
private class StallingSource : TestSource() {
    override suspend fun getPageList(chapter: SChapter): List<Page> =
        List(3) { Page(it, url = "${chapter.url}-$it") }

    override suspend fun getImageUrl(page: Page): String {
        if (page.index == 2) awaitCancellation()
        return super.getImageUrl(page)
    }
}

/** Chapter "bad" fails while [failing]; the others store one page. */
private class FlakySource(var failing: Boolean = true) : TestSource() {
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        if (failing && chapter.url == "bad") throw IOException("Source down.")
        return listOf(Page(0, imageUrl = "$TEST_SOURCE/img/${chapter.url}"))
    }
}

@RunWith(RobolectricTestRunner::class)
class DownloadsTest {
    @get:Rule val app = AppHarness()

    private fun openDownloads() {
        app.launch()
        app.tap("tab-settings")
        app.tap("settings-downloads")
        app.text("title-downloads", "Downloads")
    }

    // A row scrolled to the screen's edge can sit under the floating tabs, which a touch would hit.
    private fun tapIn(tag: String) {
        app.node(tag).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        app.awaitIdle()
    }

    /** The queue rows under [section], in order. */
    private fun rows(section: String): List<String> {
        fun titles(node: SemanticsNode): List<String> =
            listOfNotNull(node.config.getOrNull(SemanticsProperties.TestTag))
                .filter { it.endsWith("-title") }
                .map { it.removeSuffix("-title") } + node.children.flatMap(::titles)
        return titles(app.node(section).fetchSemanticsNode())
    }

    private fun queue() = app.work {
        app.container.downloads.entries().first().map { it.request.chapterName }
    }

    @Test
    fun `the queue shows the active chapter over the waiting ones, which reorder, remove and cancel`() {
        app.network.answer("$TEST_SOURCE/image?url=", 200, "\"$TEST_SOURCE/img\"")
        app.network.answer("$TEST_SOURCE/img", 200, "page".toByteArray(), "image/png")
        app.sources = { listOf(CatalogSource(StallingSource())) }
        app.launch()
        app.work { app.container.downloads.enqueue(listOf("A", "B", "C", "D").map(::request)) }
        val worker = app.startDownloads()
        app.tap("tab-settings")
        app.tap("settings-downloads")

        app.text("downloads-active-title", "Chapter A")
        app.text("downloads-active-progress", "2 of 3 pages")
        assertEquals(listOf(tag("B"), tag("C"), tag("D")), rows("downloads-waiting"))

        tapIn("${tag("D")}-up")
        tapIn("${tag("D")}-up")
        tapIn("${tag("C")}-remove")
        assertEquals(listOf(tag("D"), tag("B")), rows("downloads-waiting"))
        tapIn("${tag("D")}-down")
        assertEquals(listOf(tag("B"), tag("D")), rows("downloads-waiting"))
        tapIn("${tag("D")}-up")
        app.text("downloads-active-title", "Chapter A")
        assertEquals(listOf("A", "D", "B"), queue().map { it.removePrefix("Chapter ") })

        // The next waiting chapter takes over, and it can be cancelled too.
        tapIn("downloads-active-cancel")
        app.text("downloads-active-title", "Chapter D")
        assertEquals(listOf(tag("B")), rows("downloads-waiting"))
        tapIn("${tag("B")}-remove")
        tapIn("downloads-active-cancel")
        app.has("downloads-empty")
        assertEquals(emptyList<String>(), queue())
        for (name in listOf("A", "B", "D")) {
            assertNull(app.work { app.container.downloads.localPages(request(name).key) })
        }
        worker.cancel()
    }

    @Test
    fun `failed downloads retry and remove, and completed copies remove without a title page`() {
        val source = FlakySource()
        app.network.answer("$TEST_SOURCE/img/", 200, "page".toByteArray(), "image/png")
        app.sources = { listOf(CatalogSource(source)) }
        app.launch()
        app.work { app.container.downloads.enqueue(listOf("good", "bad").map(::request)) }
        val first = app.startDownloads()
        app.work { first.join() }
        app.tap("tab-settings")
        app.tap("settings-downloads")

        assertEquals(listOf(tag("bad")), rows("downloads-failed"))
        assertEquals(listOf(tag("good")), rows("downloads-downloaded"))

        source.failing = false
        tapIn("${tag("bad")}-retry")
        assertEquals(listOf(tag("bad")), rows("downloads-waiting"))
        val second = app.startDownloads()
        app.work { second.join() }
        assertEquals(listOf(tag("good"), tag("bad")), rows("downloads-downloaded"))

        tapIn("${tag("good")}-remove")
        assertEquals(listOf(tag("bad")), rows("downloads-downloaded"))
        assertNull(app.work { app.container.downloads.localPages(request("good").key) })
        assertNotNull(app.work { app.container.downloads.localPages(request("bad").key) })
    }

    @Test
    fun `read ahead presets work signed out and persist across restart`() {
        openDownloads()
        app.node("downloads-auto-delete").assertIsOff()
        app.node("downloads-auto-new").assertIsOff()
        app.node("downloads-next-count").assertTextContains("Off")
        assertEquals(DownloadSettings(), stored())

        app.tap("downloads-auto-delete")
        app.tap("downloads-auto-new")
        for (count in listOf(10, 50, 25)) {
            tapIn("downloads-next-count")
            app.tap("downloads-next-$count")
            assertEquals(count, stored().autoDownloadNext)
        }
        app.reload()
        app.node("downloads-auto-delete").assertIsOn()
        app.node("downloads-auto-new").assertIsOn()
        app.node("downloads-next-count").assertTextContains("25 chapters")

        tapIn("downloads-next-count")
        app.tap("downloads-next-off")
        assertEquals(DownloadSettings(true, true, null), stored())
    }

    @Test
    fun `a previously saved custom read ahead count stays in effect until a preset is chosen`() {
        openDownloads()
        app.work { app.container.downloads.updateSettings { it.copy(autoDownloadNext = 7) } }
        app.reload()
        app.node("downloads-next-count").assertTextContains("7 chapters")
        assertEquals(7, stored().autoDownloadNext)

        tapIn("downloads-next-count")
        app.missing("downloads-next-7")
        app.tap("downloads-next-10")
        assertEquals(10, stored().autoDownloadNext)
    }

    private fun stored() = app.work { app.container.downloads.settings().first() }
}
