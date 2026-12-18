package app.koma.reader

import android.graphics.Bitmap
import android.view.ViewConfiguration
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onChild
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.exifinterface.media.ExifInterface
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.koma.KomaApplication
import app.koma.data.Backend
import app.koma.data.BackendId
import app.koma.data.DownloadRequest
import app.koma.data.ListStatus
import app.koma.data.MediaRef
import app.koma.data.ReaderPage
import app.koma.data.httpClient
import app.koma.data.mangabaka.MangaBakaBackend
import app.koma.source.sources
import app.koma.testing.AppHarness
import app.koma.testing.BATCH
import app.koma.testing.CHANGES
import app.koma.testing.COLLECTIONS
import app.koma.testing.EVENTS
import app.koma.testing.FakeBackend
import app.koma.testing.LIBRARY
import app.koma.testing.PROFILE
import app.koma.testing.SERIES
import app.koma.testing.batch
import app.koma.testing.changes
import app.koma.testing.collection
import app.koma.testing.collections
import app.koma.testing.delete
import app.koma.testing.event
import app.koma.testing.events
import app.koma.testing.fullSeries
import app.koma.testing.series
import app.koma.testing.tag
import app.koma.testing.upsert
import coil3.asImage
import coil3.decode.BitmapFactoryDecoder
import coil3.decode.DataSource
import coil3.getExtra
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.request.maxBitmapSize
import coil3.size.Dimension
import coil3.size.Size
import coil3.size.pxOrElse
import coil3.toBitmap
import java.io.ByteArrayOutputStream
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

private const val SEARCH = "https://atsu.moe/collections/manga/documents/search"
private const val SOURCE_CHAPTERS = "https://atsu.moe/api/manga/allChapters?mangaId=m"
private const val SOURCE_PAGES = "https://atsu.moe/api/read/chapter?mangaId=m&chapterId="
private const val IMAGE = "https://cdn.atsu.moe/static/pages/"

@RunWith(RobolectricTestRunner::class)
class ReaderTest {
    private val badgeQueries = AtomicInteger()

    @get:Rule
    val app = AppHarness { driver ->
        object : SqlDriver by driver {
            override fun <R> executeQuery(
                identifier: Int?,
                sql: String,
                mapper: (SqlCursor) -> QueryResult<R>,
                parameters: Int,
                binders: (SqlPreparedStatement.() -> Unit)?,
            ): QueryResult<R> {
                if (sql.contains("counts.next_position")) badgeQueries.incrementAndGet()
                return driver.executeQuery(identifier, sql, mapper, parameters, binders)
            }
        }
    }

    private val ref = MediaRef(BackendId.MangaBaka, "1")

    private fun fixture(
        vararg chapters: Pair<String, Float>,
        progress: Double = 10.0,
        state: String = "reading",
        kind: String = "manhwa",
        strip: Boolean = false,
        direction: String? = null,
    ) {
        app.signedIn()
        app.sources = ::sources
        app.network.answer(
            CHANGES,
            200,
            changes("cursor", false, upsert(1, state, progress = progress)),
        )
        app.network.answer(BATCH, 200, batch(series(1, "Title", type = kind)))
        app.network.answer(
            "$SERIES/1?schema=full",
            200,
            fullSeries(
                    1,
                    "Title",
                    tags = if (strip) arrayOf(tag("Longstrip", "1", id = 93)) else emptyArray(),
                )
                .replace("\"type\":\"manhwa\"", "\"type\":\"$kind\""),
        )
        app.network.answer(
            "$COLLECTIONS/1/collections",
            200,
            if (direction == null) collections() else collections(collection("ja", direction)),
        )
        app.network.answer(
            SEARCH,
            200,
            """{"page":1,"found":1,"request_params":{"per_page":40},"hits":[{"document":{"id":"m","title":"Title","posterMedium":"/static/posters/m.avif"}}]}""",
        )
        app.network.answer(
            "https://atsu.moe/api/manga/page?id=m",
            200,
            """{"mangaPage":{"id":"m","title":"Title","poster":{"largeImage":"posters/m.avif"},"authors":[],"genres":[],"tags":[],"otherNames":[],"scanlators":[],"mangaBakaId":"1"}}""",
        )
        listed(*chapters)
        remote(state, progress)
        app.image = { request ->
            val bitmap =
                Bitmap.createBitmap(8, 12, Bitmap.Config.ARGB_8888).apply {
                    eraseColor(0xffeeeeee.toInt())
                }
            SuccessResult(bitmap.asImage(), request, DataSource.MEMORY_CACHE)
        }
    }

    private fun listed(vararg chapters: Pair<String, Float>) {
        app.network.answer(
            SOURCE_CHAPTERS,
            200,
            """{"chapters":[${chapters.joinToString(",") { (url, number) -> """{"id":"$url","number":$number,"title":"Chapter $number","createdAt":0}""" }}]}""",
        )
    }

    private fun remote(
        state: String,
        progress: Double,
        missing: Boolean = false,
        confirmed: Pair<String, Double>? = null,
        writeStatus: Int = 200,
    ) {
        var written = false
        app.network.whileInFlight = { request ->
            if (request.url == "$LIBRARY/1") {
                if (request.method == "GET") {
                    val (entryState, entryProgress) =
                        confirmed?.takeIf { written } ?: (state to progress)
                    app.network.answer(
                        request.url,
                        if (missing && !written) 404 else 200,
                        """{"status":200,"data":{"id":1,"series_id":1,"user_id":"u","state":"$entryState","progress_chapter":$entryProgress,"rating":null,"updated_at":"2026-01-01T00:00:00Z"}}""",
                    )
                } else {
                    app.network.answer(request.url, writeStatus, """{"status":$writeStatus}""")
                    written = writeStatus == 200
                }
            }
        }
    }

    private fun backendRead() {
        app.network.answer(
            EVENTS,
            200,
            events(50, "end", false, event(9, 1, 4, 4.5, "2026-01-01T11:00:00Z")),
        )
    }

    private fun offline() {
        app.network.whileInFlight = {}
        app.network.fail("$LIBRARY/1")
        app.network.fail(EVENTS)
    }

    private fun titleEntry() = app.work { app.container.library.entry(ref).first() }

    private fun chapterRead(chapter: String) {
        app.node("title-content").performScrollToNode(hasTestTag("chapter-m/$chapter"))
        app.node("chapter-m/$chapter").assert(hasStateDescription("Read"))
    }

    private fun pages(chapter: String, count: Int) {
        app.network.answer(
            "$SOURCE_PAGES$chapter",
            200,
            """{"readChapter":{"pages":[${(1..count).joinToString(",") { """{"image":"pages/$chapter-$it.png"}""" }}]}}""",
        )
    }

    private fun open(chapter: String, shelf: String? = null) {
        app.launch()
        shelf?.let { app.tap("shelf-$it") }
        app.tap("manga-1")
        enter(chapter)
    }

    private fun enter(chapter: String) {
        app.node("title-content").performScrollToNode(hasTestTag("chapter-m/$chapter"))
        app.tap("chapter-m/$chapter")
    }

    private fun next() {
        app.node("reader-pages").performTouchInput { swipeLeft() }
        app.awaitIdle()
    }

    private fun previous() {
        app.node("reader-pages").performTouchInput { swipeRight() }
        app.awaitIdle()
    }

    /** Where [tag] draws, zoom included, unclipped by the screen. */
    private fun drawn(tag: String): Rect {
        val layout = app.node(tag).fetchSemanticsNode().layoutInfo.coordinates
        return Rect(
            layout.localToRoot(Offset.Zero),
            layout.localToRoot(Offset(layout.size.width.toFloat(), layout.size.height.toFloat())),
        )
    }

    private fun zoomIn() {
        app.node("reader-pages").performTouchInput {
            pinch(
                center - Offset(40f, 0f),
                center - Offset(width * 0.45f, 0f),
                center + Offset(40f, 0f),
                center + Offset(width * 0.45f, 0f),
            )
        }
        app.awaitIdle()
    }

    /** Taps the middle of the page, then waits out the double tap it could begin. */
    private fun tapMiddle() {
        app.node("reader-pages").performTouchInput { click(center) }
        app.compose.mainClock.advanceTimeBy(ViewConfiguration.getDoubleTapTimeout() + 1L)
        app.awaitIdle()
    }

    private fun doubleTap(at: TouchInjectionScope.() -> Offset) {
        app.node("reader-pages").performTouchInput { doubleClick(at()) }
        app.awaitIdle()
    }

    private fun current(page: Int, count: Int) =
        app.node("reader").assert(hasStateDescription("Page $page of $count"))

    private fun writes() =
        app.network.requests.filter {
            it.url == "$LIBRARY/1" && it.method in listOf("POST", "PATCH")
        }

    private suspend fun save(chapter: String, page: Int) {
        val reader = app.container.reader
        reader.savePosition(reader.begin(ref), reader.open(ref, "m/$chapter"), page)
    }

    private suspend fun position(chapter: String): Int? {
        val reader = app.container.reader
        return reader.position(reader.begin(ref), reader.open(ref, "m/$chapter"))
    }

    private fun choose(mode: String) {
        tapMiddle()
        app.has("reader-controls")
        app.tap("reader-mode-menu")
        app.tap("reader-mode-$mode")
    }

    @Test
    fun `opens a stored title after restart and reads into the next download without the source`() {
        fixture("two" to 2f, "one" to 1f, progress = 0.0)
        pages("one", 2)
        pages("two", 2)
        val red = 0xffdd0000.toInt()
        val green = 0xff00dd00.toInt()
        val blue = 0xff0000dd.toInt()
        val yellow = 0xffdddd00.toInt()
        val expected =
            mapOf("m/one:0" to red, "m/one:1" to green, "m/two:0" to blue, "m/two:1" to yellow)
        expected.forEach { (page, color) ->
            val chapter = page.substringAfter('/').substringBefore(':')
            val index = page.substringAfter(':').toInt() + 1
            val png =
                ByteArrayOutputStream().also { output ->
                    Bitmap.createBitmap(8, 12, Bitmap.Config.ARGB_8888)
                        .apply { eraseColor(color) }
                        .compress(Bitmap.CompressFormat.PNG, 100, output)
                }
            app.network.answer("$IMAGE$chapter-$index.png", 200, png.toByteArray(), "image/png")
        }
        app.launch()
        app.tap("manga-1")
        val requests = app.work {
            val binding = app.container.sources.binding(ref).first()!!
            app.container.sources
                .chapters(binding)!!
                .reversed()
                .map { DownloadRequest(binding, it) }
                .also {
                    app.container.downloads.enqueue(it)
                    app.container.runChapterDownloads()
                }
        }
        app.back()
        val sourceRequests =
            app.network.requests.count {
                it.url.startsWith("https://atsu.moe/") || it.url.startsWith(IMAGE)
            }
        offline()
        app.network.fail(CHANGES)
        app.network.fail(PROFILE)
        app.network.fail("$SERIES/1?schema=full")
        app.network.fail("$COLLECTIONS/1/collections")
        app.network.fail(SOURCE_CHAPTERS)
        app.network.fail("${SOURCE_PAGES}one")
        app.network.fail("${SOURCE_PAGES}two")
        listOf("one-1", "one-2", "two-1", "two-2").forEach { app.network.fail("$IMAGE$it.png") }
        val rendered = ConcurrentHashMap<String, Int>()
        val covers = app.image
        val loader =
            (RuntimeEnvironment.getApplication() as KomaApplication)
                .container
                .images
                .newBuilder()
                .diskCache(null)
                .memoryCache(null)
                // Robolectric's native ImageDecoder crashes when it opens a file descriptor.
                .components {
                    add(SourcePageKeyer())
                    add(SourcePageFetcher.Factory())
                    add(BitmapFactoryDecoder.Factory())
                }
                .build()
        try {
            app.image = { request ->
                val page = request.data as? ReaderPage
                if (page == null) covers(request)
                else
                    loader.execute(request.newBuilder().allowHardware(false).build()).also { image
                        ->
                        if (image is SuccessResult) {
                            assertEquals(DataSource.DISK, image.dataSource)
                            rendered["${page.chapterUrl}:${page.index}"] =
                                image.image.toBitmap().getPixel(0, 0)
                        }
                    }
            }
            fun checkPage(chapter: String, index: Int) {
                val key = "m/$chapter:$index"
                current(index + 1, 2)
                app.compose.waitUntil("decoded pixels for $key", 5_000) { key in rendered.keys }
                assertEquals(expected[key], rendered[key])
            }
            app.reload()
            app.tap("manga-1")
            enter("one")
            checkPage("one", 0)
            next()
            checkPage("one", 1)
            next()
            checkPage("two", 0)
            next()
            checkPage("two", 1)
            tapMiddle()
            app.node("reader-controls").assert(hasAnyDescendant(hasText("Chapter 2.0")))
            assertEquals(
                sourceRequests,
                app.network.requests.count {
                    it.url.startsWith("https://atsu.moe/") || it.url.startsWith(IMAGE)
                },
            )

            val file = app.work {
                val reader = app.container.reader
                reader.pages(reader.open(ref, "m/two")).use { it.first().localFile!! }
            }
            app.work { app.container.downloads.remove(requests.last().key) }
            assertTrue("The open reader still owns its pages", file.exists())
            assertNull(app.work { app.container.downloads.localPages(requests.last().key) })
            app.back()
            assertFalse("Leaving the reader releases removed files", file.exists())
        } finally {
            loader.shutdown()
        }
    }

    @Test
    fun `leaving cancels an unfinished prefetched image without queuing progress`() {
        fixture("c45" to 4.5f, progress = 4.0)
        pages("c45", 3)
        val success = app.image
        val pending = kotlinx.coroutines.CompletableDeferred<Unit>()
        var cancelled = false
        app.image = { request ->
            if (request.data.toString() == "${IMAGE}c45-3.png") {
                try {
                    pending.await()
                } catch (error: kotlinx.coroutines.CancellationException) {
                    cancelled = true
                    throw error
                }
            }
            success(request)
        }
        open("c45")
        next()
        assertTrue(app.images.contains("${IMAGE}c45-3.png"))
        app.back()
        assertTrue(cancelled)
        assertTrue(writes().isEmpty())
        assertFalse(titleEntry()!!.pending)
        app.reload()
        assertTrue(writes().isEmpty())
    }

    @Test
    fun `a strip treats repeated image URLs as distinct pages`() {
        fixture("c1" to 1f, strip = true)
        app.network.answer(
            "${SOURCE_PAGES}c1",
            200,
            """{"readChapter":{"pages":[{"image":"pages/shared.png"},{"image":"pages/shared.png"}]}}""",
        )
        open("c1")
        current(1, 2)
        app.node("reader-pages").performScrollToIndex(1)
        app.awaitIdle()
        current(2, 2)
        app.node("reader-image-1").assertIsDisplayed()
    }

    @Test
    fun `opening a tall strip requests only the visible page even before its size is known`() {
        fixture("following" to 2f, "tall" to 1f, strip = true)
        pages("tall", 2)
        pages("following", 2)
        val first = CompletableDeferred<Unit>()
        val covers = app.image
        app.image = { request ->
            if (request.data !is ReaderPage) covers(request)
            else {
                first.await()
                val tall = Bitmap.createBitmap(9, 100, Bitmap.Config.ARGB_8888)
                SuccessResult(tall.asImage(), request, DataSource.NETWORK)
            }
        }
        fun requests() = app.images.filter { it.startsWith(IMAGE) }
        open("tall")
        assertEquals(listOf("${IMAGE}tall-1.png"), requests())
        app.compose.runOnIdle { first.complete(Unit) }
        app.awaitIdle()
        assertEquals(listOf("${IMAGE}tall-1.png"), requests())
        app.node("reader-pages").performScrollToIndex(1)
        app.awaitIdle()
        assertEquals(listOf("${IMAGE}tall-1.png", "${IMAGE}tall-2.png"), requests())

        // Back on page one without a disk hit, reserve its known size during the new request.
        app.back()
        app.image = { request ->
            if (request.data is ReaderPage) awaitCancellation() else covers(request)
        }
        enter("tall")
        val page = drawn("reader-image-0")
        assertEquals(page.width * 100 / 9, page.height, 1f)
    }

    @Test
    fun `a cached strip page reserves its oriented height before the image arrives`() {
        fixture("rotated" to 1f, strip = true)
        pages("rotated", 1)
        app.launch()
        app.tap("manga-1")
        val key = app.work {
            val reader = app.container.reader
            reader.pages(reader.open(ref, "m/rotated")).use { it.single().cacheKey }
        }
        val cache = checkNotNull(app.container.images.diskCache)
        val editor = checkNotNull(cache.openEditor(key))
        val file = editor.data.toFile()
        file.outputStream().use {
            Bitmap.createBitmap(60, 10, Bitmap.Config.ARGB_8888)
                .compress(Bitmap.CompressFormat.JPEG, 90, it)
        }
        ExifInterface(file).apply {
            setAttribute(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_ROTATE_90.toString(),
            )
            saveAttributes()
        }
        editor.commit()
        val pending = CompletableDeferred<Unit>()
        val success = app.image
        app.image = { request ->
            if (request.data !is ReaderPage) success(request)
            else {
                pending.await()
                ErrorResult(null, request, java.io.IOException("Bad image"))
            }
        }
        enter("rotated")
        val page = drawn("reader-image-0")
        assertEquals(page.width * 6, page.height, 1f)
        app.compose.runOnIdle { pending.complete(Unit) }
        app.awaitIdle()
        app.node("reader-image-retry-0").assertIsDisplayed()
        app.image = success
        app.tap("reader-image-retry-0")
        app.missing("reader-image-retry-0")
    }

    @Test
    fun `a downloaded strip reserves its PNG height without requesting the source image again`() {
        fixture("local" to 1f, strip = true)
        pages("local", 2)
        val png =
            ByteArrayOutputStream().apply {
                Bitmap.createBitmap(9, 100, Bitmap.Config.ARGB_8888)
                    .compress(Bitmap.CompressFormat.PNG, 100, this)
            }
        app.network.answer("${IMAGE}local-", 200, png.toByteArray(), "image/png")
        app.launch()
        app.tap("manga-1")
        app.work {
            val chapter = app.container.reader.open(ref, "m/local")
            app.container.downloads.enqueue(
                listOf(DownloadRequest(chapter.binding!!, chapter.chapter))
            )
            app.container.runChapterDownloads()
        }
        val covers = app.image
        app.image = { request ->
            if (request.data is ReaderPage) awaitCancellation() else covers(request)
        }
        enter("local")
        val page = drawn("reader-image-0")
        assertEquals(page.width * 100 / 9, page.height, 1f)
        assertEquals(
            listOf("${IMAGE}local-1.png", "${IMAGE}local-2.png"),
            app.network.requested(IMAGE),
        )
    }

    @Test
    fun `an extreme strip page fits the viewport while pending and after decode`() {
        fixture("extreme" to 1f, strip = true)
        pages("extreme", 1)
        app.launch()
        app.tap("manga-1")
        val key = app.work {
            val reader = app.container.reader
            reader.pages(reader.open(ref, "m/extreme")).use { it.single().cacheKey }
        }
        val extreme = Bitmap.createBitmap(1, 2000, Bitmap.Config.ARGB_8888)
        val cache = checkNotNull(app.container.images.diskCache)
        val editor = checkNotNull(cache.openEditor(key))
        editor.data.toFile().outputStream().use {
            extreme.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        editor.commit()
        val pending = CompletableDeferred<Unit>()
        val covers = app.image
        app.image = { request ->
            if (request.data !is ReaderPage) covers(request)
            else {
                pending.await()
                SuccessResult(extreme.asImage(), request, DataSource.DISK)
            }
        }
        enter("extreme")
        val height = drawn("reader-pages").height
        assertEquals(height, drawn("reader-image-0").height, 1f)
        app.compose.runOnIdle { pending.complete(Unit) }
        app.awaitIdle()
        assertEquals(height, drawn("reader-image-0").height, 1f)
    }

    @Test
    fun `a strip decodes tall pages at its full width, in bands`() {
        fixture("c1" to 1f, strip = true)
        pages("c1", 1)
        val requests = CopyOnWriteArrayList<ImageRequest>()
        val success = app.image
        app.image = { request ->
            requests += request
            success(request)
        }
        open("c1")
        val width = app.node("reader-pages").fetchSemanticsNode().size.width
        val request = requests.last { it.data.toString() == "${IMAGE}c1-1.png" }
        assertEquals(Size(width, Dimension.Undefined), app.work { request.sizeResolver.size() })
        // Coil's default would shrink a 1:15 page to 4096 pixels tall.
        assertTrue(request.maxBitmapSize.height.pxOrElse { Int.MAX_VALUE } >= width * 15)
        assertTrue(request.getExtra(InBands))
    }

    @Test
    fun `an empty chapter shows no pages and cannot finish`() {
        fixture("c1" to 1f, progress = 0.0)
        pages("c1", 0)
        open("c1")
        current(0, 0)
        app.compose.onNodeWithText("No pages.").assertIsDisplayed()
        assertTrue(writes().isEmpty())
        assertFalse(titleEntry()!!.pending)
        assertTrue(app.images.none { it.startsWith(IMAGE) })
    }

    @Test
    fun `a stored position beyond the refreshed list is clamped to its final page`() {
        fixture("c1" to 1f, progress = 0.0)
        pages("c1", 3)
        app.launch()
        app.work { save("c1", 99) }
        app.tap("manga-1")
        enter("c1")
        current(3, 3)
    }

    @Test
    fun `the strip runs on into the next chapter and crosses back to the previous's last page`() {
        fixture("c2" to 2f, "c1" to 1f, strip = true)
        pages("c1", 2)
        pages("c2", 2)
        open("c1")
        assertEquals(1, app.network.requested("${SOURCE_PAGES}c2").size)
        app.node("reader-pages").performScrollToIndex(2)
        app.awaitIdle()
        current(1, 2)
        assertTrue(app.images.contains("${IMAGE}c2-1.png"))
        app.node("reader-pages").performScrollToIndex(1)
        app.awaitIdle()
        current(2, 2)
        assertEquals(1, app.network.requested("${SOURCE_PAGES}c1").size)
        app.back()
        enter("c2")
        app.node("reader-pages").performScrollToIndex(0)
        app.awaitIdle()
        current(2, 2)
        assertTrue(app.images.contains("${IMAGE}c1-2.png"))
    }

    @Test
    fun `a next chapter that failed to load takes its place in the strip once retried`() {
        fixture("c2" to 2f, "c1" to 1f, strip = true)
        pages("c1", 2)
        app.network.answer("${SOURCE_PAGES}c2", 500, "{}")
        open("c1")
        app.node("reader-pages").performScrollToIndex(2)
        app.awaitIdle()
        app.missing("reader-end")
        pages("c2", 2)
        app.tap("reader-following-retry")
        assertTrue(app.images.contains("${IMAGE}c2-1.png"))
        tapMiddle()
        app.node("reader-controls").assert(hasAnyDescendant(hasText("Chapter 2.0")))
    }

    @Test
    fun `a small reverse strip scroll does not cross to the previous chapter`() {
        fixture("c2" to 2f, "c1" to 1f, strip = true)
        pages("c1", 2)
        pages("c2", 2)
        open("c2")
        app.node("reader-pages").performTouchInput {
            down(center)
            moveTo(center.copy(y = center.y + height * 0.2f), delayMillis = 200)
        }
        app.awaitIdle()
        app.node("reader-pages").performTouchInput {
            advanceEventTime(250)
            up()
        }
        app.awaitIdle()
        assertTrue(app.network.requested("${SOURCE_PAGES}c1").isEmpty())
    }

    @Test
    fun `right to left crossings follow the same shown chapter order`() {
        fixture("c2" to 2f, "c1" to 1f, direction = "rtl")
        pages("c1", 2)
        pages("c2", 2)
        open("c1")
        previous()
        previous()
        current(1, 2)
        assertTrue(app.images.contains("${IMAGE}c2-1.png"))
        next()
        current(2, 2)
        assertTrue(app.images.contains("${IMAGE}c1-2.png"))
    }

    @Test
    fun `the middle tap toggles chapter controls and direction changes keep the current page`() {
        fixture("c1" to 1f)
        pages("c1", 3)
        open("c1")
        next()
        choose("PagedRtl")
        current(2, 3)
        app.node("reader-controls").assert(hasAnyDescendant(hasText("Chapter 1.0")))
        app.tap("reader-mode-menu")
        app.tap("reader-mode-PagedLtr")
        current(2, 3)
        tapMiddle()
        app.missing("reader-controls")
    }

    @Test
    fun `the controls name the title and chapter and lead back`() {
        fixture("c1" to 1f)
        pages("c1", 2)
        open("c1")
        tapMiddle()
        app.node("reader-controls").assert(hasAnyDescendant(hasText("Title")))
        app.node("reader-controls").assert(hasAnyDescendant(hasText("Chapter 1.0")))
        app.tap("reader-back")
        app.missing("reader")
        app.has("title")
    }

    @Test
    fun `paged, the slider runs along the bottom and jumps to a page`() {
        fixture("c1" to 1f)
        pages("c1", 3)
        open("c1")
        tapMiddle()
        val screen = app.node("reader").fetchSemanticsNode().boundsInRoot
        val slider = app.node("reader-slider").fetchSemanticsNode().boundsInRoot
        assertTrue(slider.width > slider.height)
        assertTrue(slider.top > screen.height * 0.75f)
        app.node("reader-slider").performSemanticsAction(SemanticsActions.SetProgress) { it(2f) }
        app.awaitIdle()
        current(3, 3)
    }

    @Test
    fun `in a strip, the slider runs down the right edge and jumps to a page`() {
        fixture("c1" to 1f, strip = true)
        pages("c1", 3)
        open("c1")
        tapMiddle()
        val screen = app.node("reader").fetchSemanticsNode().boundsInRoot
        val slider = app.node("reader-slider").fetchSemanticsNode().boundsInRoot
        assertTrue(slider.height > slider.width)
        assertTrue(slider.left > screen.width * 0.75f)
        app.node("reader-slider").performSemanticsAction(SemanticsActions.SetProgress) { it(1f) }
        app.awaitIdle()
        current(2, 3)
        app.node("reader-slider").performTouchInput {
            swipeDown(startY = height * 0.2f, endY = height * 0.95f)
        }
        app.awaitIdle()
        current(3, 3)
    }

    @Test
    fun `the chapter buttons open the next and previous chapters`() {
        fixture("c2" to 2f, "c1" to 1f)
        pages("c1", 2)
        pages("c2", 3)
        open("c1")
        next()
        tapMiddle()
        app.node("reader-previous-chapter").assertIsNotEnabled()
        app.tap("reader-next-chapter")
        current(1, 3)
        assertTrue(app.images.contains("${IMAGE}c2-1.png"))
        app.node("reader-controls").assert(hasAnyDescendant(hasText("Chapter 2.0")))
        app.node("reader-next-chapter").assertIsNotEnabled()
        app.tap("reader-previous-chapter")
        // Finished on its last page, chapter 1 kept no position and opens at its start.
        current(1, 2)
        app.node("reader-controls").assert(hasAnyDescendant(hasText("Chapter 1.0")))
    }

    @Test
    fun `a pinched page zooms and pans before the next swipe turns it`() {
        fixture("c1" to 1f)
        pages("c1", 3)
        val requests = CopyOnWriteArrayList<ImageRequest>()
        val success = app.image
        app.image = { request ->
            requests += request
            success(request)
        }
        open("c1")
        val screen = drawn("reader")
        zoomIn()
        val zoomed = drawn("reader-image-0")
        assertTrue(zoomed.width > screen.width * 1.5f)
        next()
        current(1, 3)
        val panned = drawn("reader-image-0")
        assertTrue(panned.left < zoomed.left)
        next()
        current(2, 3)
        previous()
        current(1, 3)
        assertEquals(screen.width, drawn("reader-image-0").width, 0.5f)
        // Decoded at its own size rather than the screen's, a zoomed page stays sharp.
        val request = requests.last { it.data.toString() == "${IMAGE}c1-1.png" }
        assertEquals(Size.ORIGINAL, app.work { request.sizeResolver.size() })
    }

    @Test
    fun `a pinched strip zooms`() {
        fixture("c1" to 1f, strip = true)
        pages("c1", 2)
        open("c1")
        val screen = drawn("reader")
        zoomIn()
        val zoomed = drawn("reader-image-0")
        assertTrue(zoomed.width > screen.width * 1.5f)
    }

    @Test
    fun `a double tap zooms a page in about the tap and another zooms it back out`() {
        fixture("c1" to 1f)
        pages("c1", 2)
        open("c1")
        val screen = drawn("reader")
        doubleTap { Offset(width * 0.25f, height * 0.5f) }
        val zoomed = drawn("reader-image-0")
        assertEquals(screen.width * 2f, zoomed.width, 0.5f)
        // The tapped quarter stays under the finger.
        assertEquals(screen.left - screen.width * 0.25f, zoomed.left, 0.5f)
        app.missing("reader-controls")
        doubleTap { center }
        assertEquals(screen, drawn("reader-image-0"))
        app.missing("reader-controls")
    }

    @Test
    fun `a double tap zooms a strip in and another zooms it back out`() {
        fixture("c1" to 1f, strip = true)
        pages("c1", 2)
        open("c1")
        val screen = drawn("reader")
        val before = drawn("reader-image-0")
        doubleTap { center }
        assertEquals(screen.width * 2f, drawn("reader-image-0").width, 0.5f)
        doubleTap { center }
        assertEquals(before, drawn("reader-image-0"))
    }

    @Test
    fun `the reader hides the header and tabs until it closes`() {
        fixture("c1" to 1f)
        pages("c1", 2)
        open("c1")
        app.missing("header")
        app.missing("tabs")
        app.back()
        app.has("header")
        app.has("tabs")
    }

    @Test
    fun `a pending finish does not block navigation or lose its queue when popped`() {
        fixture("c2" to 2f, "c1" to 1f, progress = 0.0)
        pages("c1", 2)
        pages("c2", 3)
        val fake = FakeBackend()
        val title = fake.add("1", "Title")
        fake.file(title, ListStatus.Reading, progress = 0.0)
        app.backend = fake
        val held = fake.hold("entry")
        open("c1")
        next()
        assertEquals(1.0, titleEntry()?.entry?.progress)
        assertTrue(titleEntry()!!.pending)
        next()
        current(1, 3)
        app.back()
        app.has("title")
        enter("c1")
        current(1, 2)
        app.compose.runOnIdle { held.complete(Unit) }
        app.awaitIdle()
        assertEquals(1.0, app.work { fake.entry(title)!!.progress }!!, 0.0)
        assertEquals(null, app.work { position("c1") })
    }

    @Test
    fun `a finish pending during sign out cannot write for the new session`() {
        fixture("c1" to 1f, progress = 0.0)
        pages("c1", 2)
        val fake = FakeBackend()
        val title = fake.add("1", "Title")
        fake.file(title, ListStatus.Reading, progress = 0.0)
        app.backend = fake
        val held = fake.hold("entry")
        open("c1")
        next()
        assertEquals(1.0, titleEntry()?.entry?.progress)
        assertTrue(titleEntry()!!.pending)
        assertTrue("entry(1)" in fake.calls)
        app.back()
        app.tap("tab-settings")
        app.tap("settings-account")
        app.tap("sign-out")
        app.tap("confirm-sign-out")
        app.tap("account-sign-in")
        assertTrue(app.container.account.sessions.value.signedIn)
        app.tap("tab-library")
        app.work { save("c1", 0) }
        app.compose.runOnIdle { held.complete(Unit) }
        app.awaitIdle()
        app.has("manga-1")
        assertTrue(fake.calls.none { it.startsWith("updateEntry") || it.startsWith("addEntry") })
        assertEquals(0.0, titleEntry()?.entry?.progress)
        assertFalse(titleEntry()!!.pending)
        assertEquals(0, app.work { position("c1") })
    }

    @Test
    fun `the final page marks the chapter read before the backend confirms its status and History`() {
        fixture("c45" to 4.5f, progress = 4.0, state = "plan_to_read")
        pages("c45", 2)
        remote("plan_to_read", 4.0, confirmed = "completed" to 4.5)
        val real =
            MangaBakaBackend(
                httpClient().newBuilder().addInterceptor(app.network).build(),
                app.secrets,
                app.browser,
                Clock.fixed(app.epoch, app.zone),
            )
        val patchReply = CompletableDeferred<Unit>()
        app.backend =
            object : Backend by real {
                override suspend fun updateEntry(
                    ref: MediaRef,
                    status: ListStatus?,
                    progress: Double?,
                    score: Double?,
                ) {
                    real.updateEntry(ref, status, progress, score)
                    // Let Compose run while the successful PATCH reply is held at the backend
                    // boundary.
                    patchReply.await()
                }
            }
        open("c45", "later")
        val requestsBefore = app.network.requests.size
        val readsBefore = app.network.requested(EVENTS).size

        try {
            next()
            assertEquals(
                listOf("GET", "PATCH"),
                app.network.requests
                    .drop(requestsBefore)
                    .filter { it.url == "$LIBRARY/1" }
                    .map { it.method },
            )
            assertTrue(writes().single().body.contains("\"state\":\"reading\""))
            assertTrue(titleEntry()!!.pending)
            app.back()
            chapterRead("c45")
            backendRead()
        } finally {
            app.compose.runOnIdle { patchReply.complete(Unit) }
        }
        app.awaitIdle()

        app.node("title-content").performScrollToIndex(0)
        app.text("title-status", "Completed")
        assertEquals(ListStatus.Completed, titleEntry()?.entry?.status)
        assertEquals(4.5, titleEntry()?.entry?.progress)
        assertFalse(titleEntry()!!.pending)
        assertEquals(readsBefore + 1, app.network.requested(EVENTS).size)
        app.back()
        app.tap("tab-history")
        app.text("history-chapters-9", "Ch. 4.5 · 11:00 AM")
        assertEquals(readsBefore + 1, app.network.requested(EVENTS).size)
    }

    @Test
    fun `an offline finish marks only its decimal chapter and its History row is replaced after restart`() {
        fixture("c46" to 4.6f, "c45" to 4.5f, progress = 4.0, state = "plan_to_read")
        pages("c45", 2)
        pages("c46", 1)
        // A non-read event sets the sync watermark without adding a visible History row.
        app.network.answer(
            EVENTS,
            200,
            events(50, "end", false, event(8, 1, 4, 4, "2026-01-01T10:00:00Z")),
        )
        open("c45", "later")
        offline()
        next()
        assertTrue(writes().isEmpty())
        app.back()
        chapterRead("c45")
        app.node("chapter-m/c46")
            .assert(
                SemanticsMatcher.keyNotDefined(
                    androidx.compose.ui.semantics.SemanticsProperties.StateDescription
                )
            )
        app.back()
        app.tap("tab-history")
        app.compose.onNodeWithText("Title").assertIsDisplayed()
        app.compose.onNodeWithText("Ch. 4.5 · 12:00 PM").assertIsDisplayed()

        app.reload()
        app.tap("tab-history")
        remote("plan_to_read", 4.0, confirmed = "reading" to 4.5)
        backendRead()
        assertTrue(app.work { app.container.flushOutbox() })

        val write = writes().single()
        assertEquals("PATCH", write.method)
        assertTrue(write.body.contains("\"progress_chapter\":4.5"))
        assertTrue(write.body.contains("\"state\":\"reading\""))
        app.text("history-chapters-9", "Ch. 4.5 · 11:00 AM")
        assertEquals(listOf("history-9"), historyRows())
    }

    @Test
    fun `a refused progress write removes its offline History row`() {
        fixture("c45" to 4.5f, progress = 4.0)
        pages("c45", 2)
        open("c45")
        offline()
        next()
        app.back()
        app.back()
        app.tap("tab-history")
        app.compose.onNodeWithText("Ch. 4.5 · 12:00 PM").assertIsDisplayed()

        remote("reading", 4.0, writeStatus = 422)
        assertTrue(app.work { app.container.flushOutbox() })

        assertEquals("PATCH", writes().single().method)
        app.has("empty-history")
        app.compose.onNodeWithText("Ch. 4.5 · 12:00 PM").assertDoesNotExist()
    }

    private fun historyRows() = app.childTags("history").filterNot { it.startsWith("history-day-") }

    @Test
    fun `a chapter the backend already counted stays read once finished`() {
        fixture("c2" to 2f, "c1" to 1f, progress = 0.0)
        pages("c1", 2)
        pages("c2", 2)
        remote("reading", 1.0)
        open("c1")
        next()
        assertTrue(writes().isEmpty())
        app.back()
        chapterRead("c1")
    }

    @Test
    fun `finishing adds a reading entry when the library lacks the title`() {
        fixture("c45" to 4.5f, progress = 4.0)
        pages("c45", 2)
        app.launch()
        app.tap("manga-1")
        app.network.answer(CHANGES, 200, changes("removed", false, delete(1)))
        app.work { app.container.library.sync() }
        remote("plan_to_read", 0.0, missing = true, confirmed = "reading" to 4.5)
        enter("c45")
        next()
        val write = writes().single()
        assertEquals("POST", write.method)
        assertTrue(write.body.contains("\"progress_chapter\":4.5"))
        assertTrue(write.body.contains("\"state\":\"reading\""))
    }

    @Test
    fun `finishing an older chapter does not lower progress or queue a later write`() {
        fixture("c3" to 3f, progress = 4.0, state = "plan_to_read")
        pages("c3", 2)
        open("c3", "later")
        next()
        assertTrue(writes().isEmpty())
        app.reload()
        current(1, 2)
        assertTrue(writes().isEmpty())
    }

    @Test
    fun `remote completion still takes progress and keeps its status`() {
        fixture("c4" to 4f, progress = 3.0, state = "completed")
        pages("c4", 2)
        remote("completed", 3.0, confirmed = "completed" to 4.0)
        open("c4", "archived")
        next()
        app.awaitIdle()
        assertEquals(listOf("""{"progress_chapter":4.0}"""), writes().map { it.body })
        assertEquals(ListStatus.Completed, titleEntry()?.entry?.status)
        assertEquals(4.0, titleEntry()?.entry?.progress)
        assertFalse(titleEntry()!!.pending)
    }

    @Test
    fun `signing out drops an offline reader write before another sign in`() {
        fixture("c45" to 4.5f, progress = 4.0)
        pages("c45", 2)
        app.stubAuthServer()
        open("c45")
        offline()
        next()
        assertTrue(writes().isEmpty())
        assertEquals(4.5, titleEntry()?.entry?.progress)
        assertTrue(titleEntry()!!.pending)
        app.back()
        app.tap("tab-settings")
        app.tap("settings-account")
        app.tap("sign-out")
        app.tap("confirm-sign-out")
        remote("reading", 4.0)
        app.network.answer(EVENTS, 200, events(50, "end", false))
        app.tap("account-sign-in")
        app.browser.authorize()
        app.awaitIdle()
        app.tap("tab-library")
        app.has("manga-1")
        app.missing("reader")
        assertTrue(writes().isEmpty())
        app.reload()
        assertTrue(app.work { app.container.flushOutbox() })
        assertTrue(writes().isEmpty())
    }

    @Test
    fun `a failed final image cannot finish until its explicit retry succeeds`() {
        fixture("c45" to 4.5f, progress = 4.0)
        pages("c45", 2)
        remote("reading", 4.0, confirmed = "reading" to 4.5)
        val success = app.image
        app.image = { request ->
            if (request.data.toString() == "${IMAGE}c45-2.png")
                ErrorResult(null, request, java.io.IOException("Image failed."))
            else success(request)
        }
        open("c45")
        next()
        current(2, 2)
        assertTrue(writes().isEmpty())
        assertFalse(titleEntry()!!.pending)
        app.node("reader-image-retry-1").assertIsDisplayed()
        val attempts = app.images.count { it == "${IMAGE}c45-2.png" }
        app.image = success
        app.tap("reader-image-retry-1")
        assertEquals(attempts + 1, app.images.count { it == "${IMAGE}c45-2.png" })
        assertEquals("PATCH", writes().single().method)
        app.back()
        enter("c45")
        current(1, 2)
    }

    @Test
    fun `a failed chapter page list can be retried after the source recovers`() {
        fixture("c1" to 1f)
        app.network.answer("${SOURCE_PAGES}c1", 500, "{}")
        open("c1")
        app.has("reader-retry")
        assertTrue(app.images.none { it.startsWith(IMAGE) })
        pages("c1", 3)
        app.tap("reader-retry")
        current(1, 3)
        assertTrue(app.images.contains("${IMAGE}c1-1.png"))
        assertEquals(2, app.network.requested("${SOURCE_PAGES}c1").size)
    }

    @Test
    fun `a raw longstrip tag opens the vertical reader`() {
        fixture("c1" to 1f, strip = true)
        pages("c1", 3)
        open("c1")
        app.has("reader-strip")
    }

    @Test
    fun `a manhwa default can be overridden per title without losing the page`() {
        fixture("c1" to 1f)
        pages("c1", 3)
        open("c1")
        app.has("reader-ltr")
        next()
        choose("LongStrip")
        app.has("reader-strip")
        current(2, 3)
        app.back()
        enter("c1")
        app.has("reader-strip")
        app.reload()
        app.has("reader-strip")
    }

    @Test
    fun `a manhwa collection opens right to left and advances leftward`() {
        fixture("c1" to 1f, direction = "rtl")
        pages("c1", 3)
        open("c1")
        app.has("reader-rtl")
        previous()
        current(2, 3)
    }

    @Test
    fun `a manga without a collection opens right to left`() {
        fixture("c1" to 1f, kind = "manga")
        pages("c1", 3)
        open("c1")
        app.has("reader-rtl")
    }

    @Test
    fun `a cold failed collection read keeps the manhwa kind default`() {
        fixture("c1" to 1f, direction = "rtl")
        app.network.answer("$COLLECTIONS/1/collections", 500, "{}")
        pages("c1", 3)
        open("c1")
        app.has("reader-ltr")
        assertEquals(1, app.network.requested("$COLLECTIONS/1/collections").size)
    }

    @Test
    fun `paging crosses the shown chapter order first forward and last backward`() {
        fixture("c2" to 2f, "c1" to 1f, progress = 1.0)
        pages("c1", 2)
        pages("c2", 2)
        app.launch()
        app.work { save("c2", 1) }
        app.tap("manga-1")
        enter("c1")
        next()
        next()
        current(1, 2)
        assertTrue(app.images.contains("${IMAGE}c2-1.png"))
        app.reload()
        current(1, 2)
        assertTrue(app.network.requested("${SOURCE_PAGES}c2").size >= 2)
        previous()
        current(2, 2)
        assertTrue(app.images.contains("${IMAGE}c1-2.png"))
        next()
        next()
        next()
        app.has("reader-end")
        app.back()
        app.has("title")
    }

    @Test
    fun `only a visible successful final image finishes and a reread starts over`() {
        fixture("c45" to 4.5f, progress = 4.0, state = "plan_to_read")
        pages("c45", 3)
        remote("plan_to_read", 4.0, confirmed = "reading" to 4.5)
        open("c45", "later")
        assertTrue(writes().isEmpty())
        next()
        assertTrue(app.images.contains("${IMAGE}c45-3.png"))
        assertTrue(writes().isEmpty())
        assertFalse(titleEntry()!!.pending)
        next()
        current(3, 3)
        val write = writes().single()
        assertEquals("PATCH", write.method)
        assertTrue(write.body.contains("\"progress_chapter\":4.5"))
        assertTrue(write.body.contains("\"state\":\"reading\""))
        app.back()
        enter("c45")
        current(1, 3)
    }

    @Test
    fun `an abandoned drag toward the final page does not finish the chapter`() {
        fixture("c45" to 4.5f, progress = 4.0)
        pages("c45", 2)
        open("c45")
        assertTrue(app.images.contains("${IMAGE}c45-2.png"))
        app.node("reader-pages").performTouchInput {
            down(center)
            moveTo(center.copy(x = center.x - width * 0.2f), delayMillis = 200)
        }
        app.awaitIdle()
        app.node("reader-pages").performTouchInput {
            advanceEventTime(250)
            up()
        }
        app.awaitIdle()
        current(1, 2)
        assertTrue(writes().isEmpty())
        assertFalse(titleEntry()!!.pending)
        next()
        assertEquals("PATCH", writes().single().method)
    }

    @Test
    fun `the next chapter resumes on the page last visible, which its row shows`() {
        fixture("c1" to 1f, progress = 0.0)
        pages("c1", 3)
        open("c1")
        next()
        current(2, 3)
        app.back()
        app.node("chapter-m/c1").assert(hasText("Page 2"))
        enter("c1")
        current(2, 3)
        app.reload()
        current(2, 3)
    }

    @Test
    fun `refreshing chapters keeps the saved page when reordered and drops it when removed`() {
        fixture("c5" to 5f, progress = 4.0)
        pages("c5", 3)
        open("c5")
        next()
        current(2, 3)
        app.back()
        app.node("chapter-m/c5").assert(hasText("Page 2"))
        val binding = app.work { checkNotNull(app.container.sources.binding(ref).first()) }
        val id = app.work { checkNotNull(app.container.sources.chapterId(binding, "m/c5")) }

        listed("c6" to 6f, "c5" to 5f)
        app.node("title-content").performScrollToIndex(0)
        app.node("title-content").performTouchInput { swipeDown(top + height / 4, bottom) }
        app.awaitIdle()
        app.node("title-content").performScrollToNode(hasTestTag("chapter-m/c6"))
        app.has("chapter-m/c6")
        app.node("title-content").performScrollToNode(hasTestTag("chapter-m/c5"))
        app.node("chapter-m/c5").assert(hasText("Page 2"))
        assertEquals(id, app.work { app.container.sources.chapterId(binding, "m/c5") })

        listed("c6" to 6f)
        app.node("title-content").performScrollToIndex(0)
        app.node("title-content").performTouchInput { swipeDown(top + height / 4, bottom) }
        app.awaitIdle()
        app.missing("chapter-m/c5")
        assertNull(app.work { app.container.reader.savedPage(ref).first() })
    }

    @Test
    fun `a cover's play button opens the next chapter to read where the user left it`() {
        fixture("c3" to 3f, "c2" to 2f, "c1" to 1f, progress = 1.0)
        pages("c2", 3)
        pages("c3", 1)
        app.launch()
        app.tap("play-1")
        current(1, 3)
        next()
        app.back()
        app.tap("play-1")
        current(2, 3)
    }

    @Test
    fun `library badges stop querying behind the reader and catch up on return`() {
        fixture("c11" to 11f)
        pages("c11", 3)
        app.launch()
        fun unread() = app.compose.onNodeWithTag("unread-1", useUnmergedTree = true).onChild()
        unread().assertTextEquals("1")
        assertTrue(badgeQueries.get() > 0)
        app.tap("play-1")
        current(1, 3)
        val beforeRefresh = badgeQueries.get()

        listed("c12" to 12f, "c11" to 11f)
        val found = app.work {
            val sources = app.container.sources
            val binding = checkNotNull(sources.binding(ref).first())
            sources.newChapters(binding, refresh = true)
        }
        assertEquals(listOf("m/c12"), found?.map { it.url })
        assertEquals(beforeRefresh, badgeQueries.get())

        app.back()
        unread().assertTextEquals("2")
        assertTrue(badgeQueries.get() > beforeRefresh)
    }

    @Test
    fun `a cover shows no play button once every chapter is read`() {
        fixture("c2" to 2f, "c1" to 1f, progress = 2.0)
        app.launch()
        app.has("manga-1")
        app.missing("play-1")
    }

    @Test
    fun `the title screen's play button opens the next chapter to read where the user left it`() {
        fixture("c3" to 3f, "c2" to 2f, "c1" to 1f, progress = 1.0)
        pages("c2", 3)
        pages("c3", 1)
        app.launch()
        app.tap("manga-1")
        app.tap("title-play")
        current(1, 3)
        next()
        app.back()
        app.tap("title-play")
        current(2, 3)
    }

    @Test
    fun `opening an unread chapter past the next one asks first`() {
        fixture("c3" to 3f, "c2" to 2f, "c1" to 1f, progress = 1.0)
        pages("c3", 1)
        open("c3")
        app.node("skip-chapter").assert(hasText("Chapter 2.0", substring = true))
        app.tap("cancel-skip")
        app.missing("skip-chapter")
        app.missing("reader")
        enter("c3")
        app.tap("confirm-skip")
        current(1, 1)
    }

    @Test
    fun `the title screen shows no play button once every chapter is read`() {
        fixture("c2" to 2f, "c1" to 1f, progress = 2.0)
        app.launch()
        app.tap("manga-1")
        chapterRead("c1")
        app.missing("title-play")
    }

    @Test
    fun `a read chapter left unfinished reopens on its first page`() {
        fixture("c2" to 2f, "c1" to 1f, progress = 1.0)
        pages("c1", 3)
        pages("c2", 1)
        open("c1")
        next()
        current(2, 3)
        app.back()
        app.node("chapter-m/c1").assert(!hasText("Page 2"))
        enter("c1")
        current(1, 3)
    }

    @Test
    fun `the reader visits all three Atsumaru page images`() {
        fixture("c1" to 1f)
        pages("c1", 3)
        open("c1")
        app.has("reader")
        current(1, 3)
        app.node("reader-image-0").assertIsDisplayed()
        next()
        current(2, 3)
        app.node("reader-image-1").assertIsDisplayed()
        next()
        current(3, 3)
        app.node("reader-image-2").assertIsDisplayed()
        assertTrue(
            app.images.containsAll(
                listOf("${IMAGE}c1-1.png", "${IMAGE}c1-2.png", "${IMAGE}c1-3.png")
            )
        )
    }
}
