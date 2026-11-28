package app.koma.data

import app.koma.source.CatalogSource
import app.koma.testing.AppHarness
import app.koma.testing.FakeBackend
import app.koma.testing.TestSource
import app.koma.testing.chapter
import app.koma.testing.chapters
import app.koma.testing.mangas
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ReaderRepositoryTest {
    private val ref = MediaRef(BackendId.MangaBaka, "1")
    private val fake = FakeBackend()
    private val backend = LayoutBackend(fake)
    private val store = memoryStore()
    private val media = MediaRepository(store, backend)
    private val clock = Clock.fixed(Instant.ofEpochMilli(1_000), ZoneOffset.UTC)
    private val library = LibraryRepository(store, backend, media, clock)
    private val reader =
        ReaderRepository(
            store,
            backend,
            media,
            clock,
            library,
            SourceRepository(store, emptyList(), clock),
        )

    private fun reopened() =
        ReaderRepository(
            store,
            backend,
            MediaRepository(store, backend),
            clock,
            library,
            SourceRepository(store, emptyList(), clock),
        )

    @Test
    fun `finishing follows a remote reopening instead of the stale cached completion`() = runTest {
        val ref = fake.add("1", "Title")
        fake.file(ref, ListStatus.Completed, score = 2.5, progress = 3.0)
        library.sync()
        fake.file(ref, ListStatus.Reading, score = 2.5, progress = 3.0)
        val session = reader.begin(ref)
        reader.savePosition(session, 7, "/c4", 2)
        fake.calls.clear()

        reader.finish(session, 7, "/c4", 4f)

        assertNull(reader.position(session, 7, "/c4"))
        assertEquals(1, fake.calls.count { it == "entry(1)" })
        assertEquals(1, fake.calls.count { it == "updateEntry(1, Reading, progress=4.0)" })
        val remote = fake.entry(ref)!!
        assertEquals(ListStatus.Reading, remote.status)
        assertEquals(4.0, remote.progress)
        val local = library.entry(ref).first()!!
        assertEquals(ListStatus.Reading, local.status)
        assertEquals(4.0, local.progress)
        assertEquals(2.5, local.score)
        assertNull(store.read { readerQueries.outbox("MangaBaka", "1").executeAsOneOrNull() })
    }

    @Test
    fun `finishing an unnumbered, covered or remotely completed chapter only forgets its position`() =
        runTest {
            data class Case(val status: ListStatus?, val progress: Double?, val number: Float)
            val cases =
                listOf(
                    Case(ListStatus.Reading, 3.0, -1f),
                    Case(ListStatus.Reading, 3.0, 3f),
                    Case(ListStatus.Reading, 3.0, 2f),
                    Case(ListStatus.Completed, 3.0, 4f),
                    Case(null, null, 0f),
                )
            for ((index, case) in cases.withIndex()) {
                val ref = fake.add("t$index", "Title $index")
                if (case.status != null) fake.file(ref, case.status, progress = case.progress)
            }
            library.sync()
            fake.calls.clear()
            for ((index, case) in cases.withIndex()) {
                val ref = MediaRef(BackendId.MangaBaka, "t$index")
                val session = reader.begin(ref)
                reader.savePosition(session, 7, "/c1", 2)
                reader.savePosition(session, 7, "/c2", 1)
                reader.finish(session, 7, "/c1", case.number)
                assertNull(reader.position(session, 7, "/c1"))
                assertEquals(1, reader.position(session, 7, "/c2"))
                assertNull(
                    store.read { readerQueries.outbox("MangaBaka", ref.id).executeAsOneOrNull() }
                )
            }
            assertEquals(1, fake.calls.count { it == "entry(t3)" })
            assertEquals(
                0,
                fake.calls.count { it.startsWith("addEntry(") || it.startsWith("updateEntry(") },
            )
            val completed = MediaRef(BackendId.MangaBaka, "t3")
            assertEquals(ListStatus.Completed, fake.entry(completed)?.status)
            assertEquals(3.0, library.entry(completed).first()?.progress)
        }

    @Test
    fun `finishing forgets the position and queues the decimal number before the network answers`() =
        runTest {
            val ref = fake.add("1", "Title")
            val session = reader.begin(ref)
            reader.savePosition(session, 7, "/c1", 2)
            val answer = fake.hold("entry")
            val finishing = launch { reader.finish(session, 7, "/c1", 10.1f) }
            runCurrent()
            assertNull(reader.position(session, 7, "/c1"))
            assertEquals(10.1, library.effectiveProgress(ref).first(), 0.0)
            assertNull(library.entry(ref).first())
            answer.complete(Unit)
            finishing.join()
            assertEquals(10.1, fake.entry(ref)?.progress)
            assertEquals(ListStatus.Reading, library.entry(ref).first()?.status)
        }

    @Test
    fun `a chapter keeps the page last shown, the first page included`() = runTest {
        val session = reader.begin(ref)
        assertNull(reader.position(session, 7, "/c1"))

        reader.savePosition(session, 7, "/c1", 0)
        assertEquals(0, reader.position(session, 7, "/c1"))

        reader.savePosition(session, 7, "/c1", 2)
        assertEquals(2, reader.position(session, 7, "/c1"))
        assertNull(reader.position(session, 8, "/c1"))
        assertNull(reader.position(session, 7, "/c2"))
    }

    @Test
    fun `clearing a position forgets that chapter only`() = runTest {
        val session = reader.begin(ref)
        reader.savePosition(session, 7, "/c1", 2)
        reader.savePosition(session, 7, "/c2", 1)

        reader.clearPosition(session, 7, "/c1")
        reader.clearPosition(session, 7, "/c3")

        assertNull(reader.position(session, 7, "/c1"))
        assertEquals(1, reader.position(session, 7, "/c2"))
    }

    @Test
    fun `a session from before a sign-out neither reads nor changes the next person's positions`() =
        runTest {
            val before = reader.begin(ref)
            reader.savePosition(before, 7, "/c1", 2)
            store.clearUserData()
            val after = reader.begin(ref)
            reader.savePosition(after, 7, "/c1", 1)

            reader.savePosition(before, 7, "/c1", 5)
            reader.clearPosition(before, 7, "/c1")
            reader.finish(before, 7, "/c1", 5f)

            assertEquals(emptyList<String>(), fake.calls)
            assertEquals(0.0, library.effectiveProgress(ref).first(), 0.0)
            assertNull(reader.position(before, 7, "/c1"))
            assertEquals(1, reader.position(after, 7, "/c1"))
        }

    @Test
    fun `a page before the first is refused`() = runTest {
        val session = reader.begin(ref)
        val refusal = runCatching { reader.savePosition(session, 7, "/c1", -1) }.exceptionOrNull()
        assertTrue(refusal is IllegalArgumentException)
        assertNull(reader.position(session, 7, "/c1"))
    }

    @Test
    fun `a title opens in the mode its long strip flag, direction and kind give`() = runTest {
        data class Case(
            val kind: Kind,
            val longStrip: Boolean,
            val direction: ReadingDirection?,
            val mode: ReadingMode,
        )
        val cases =
            listOf(
                Case(Kind.Manga, false, null, ReadingMode.PagedRtl),
                Case(Kind.Manhwa, false, null, ReadingMode.PagedLtr),
                Case(Kind.Oel, false, null, ReadingMode.PagedLtr),
                Case(Kind.Manhwa, false, ReadingDirection.Rtl, ReadingMode.PagedRtl),
                Case(Kind.Manga, false, ReadingDirection.Ltr, ReadingMode.PagedLtr),
                Case(Kind.Manga, true, ReadingDirection.Rtl, ReadingMode.LongStrip),
            )
        for ((index, case) in cases.withIndex()) {
            val title = fake.add("t$index", "Title $index", kind = case.kind)
            if (case.longStrip) backend.longStrips += title
            backend.directions[title] = case.direction

            assertEquals("case $index", case.mode, reader.mode(title))

            assertEquals(
                "case $index reads",
                if (case.longStrip) emptyList<MediaRef>() else listOf(title),
                backend.reads.filter { it == title },
            )
            assertNull(
                store.read { readerQueries.mode("MangaBaka", title.id).executeAsOneOrNull() }
            )
        }
    }

    @Test
    fun `a chosen mode applies without the backend and survives reopening`() = runTest {
        val title = MediaRef(BackendId.MangaBaka, "unknown")

        reader.setMode(title, ReadingMode.LongStrip)
        assertEquals(ReadingMode.LongStrip, reopened().mode(title))
        reader.setMode(title, ReadingMode.PagedRtl)
        assertEquals(ReadingMode.PagedRtl, reopened().mode(title))

        assertEquals(emptyList<MediaRef>(), backend.reads)
        assertEquals(emptyList<String>(), fake.calls)
    }

    @Test
    fun `a direction is asked once per title, a missing one included`() = runTest {
        for ((index, case) in
            listOf(
                    ReadingDirection.Rtl to ReadingMode.PagedRtl,
                    null to ReadingMode.PagedLtr,
                )
                .withIndex()) {
            val (answer, expected) = case
            val title = fake.add("t$index", "Title $index")
            backend.directions[title] = answer
            assertEquals(expected, reader.mode(title))
            backend.directions[title] = ReadingDirection.Ltr
            backend.failure = IOException("Offline.")

            assertEquals(expected, reopened().mode(title))

            backend.failure = null
            assertEquals(listOf(title), backend.reads.filter { it == title })
        }
    }

    @Test
    fun `a failed direction read falls back to the kind and is asked again`() = runTest {
        val title = fake.add("1", "Berserk", kind = Kind.Manhwa)
        backend.directions[title] = ReadingDirection.Rtl
        backend.failure = IOException("Collections are down.")

        assertEquals(ReadingMode.PagedLtr, reader.mode(title))
        assertNull(store.read { cacheQueries.one(directionKey(title)).executeAsOneOrNull() })

        backend.failure = null
        assertEquals(ReadingMode.PagedRtl, reader.mode(title))
        assertEquals(listOf(title, title), backend.reads)
    }

    @Test
    fun `mode selection reports unavailable details rather than inventing a default`() = runTest {
        assertTrue(runCatching { reader.mode(ref) }.exceptionOrNull() is IOException)
        assertEquals(emptyList<MediaRef>(), backend.reads)
    }

    @Test
    fun `an unreadable cached direction is asked again`() = runTest {
        val title = fake.add("1", "Berserk", kind = Kind.Manhwa)
        backend.directions[title] = ReadingDirection.Rtl
        store.write { cacheQueries.put(directionKey(title), "sideways", 1) }

        assertEquals(ReadingMode.PagedRtl, reader.mode(title))
        assertEquals(listOf(title), backend.reads)
    }

    @Test
    fun `a merged title keeps its direction and chosen mode under the survivor`() = runTest {
        val old = fake.add("old", "Duplicate", kind = Kind.Manhwa)
        val survivor = fake.add("survivor", "Survivor", kind = Kind.Manhwa)
        backend.directions[survivor] = ReadingDirection.Rtl
        store.write { replaceMedia(old, survivor) }

        assertEquals(ReadingMode.PagedRtl, reader.mode(old))
        reader.setMode(old, ReadingMode.LongStrip)

        assertEquals(listOf(survivor), backend.reads)
        assertEquals(ReadingMode.LongStrip, reader.mode(survivor))
    }
}

/** A [FakeBackend] that also answers long strips and reading directions, which it cannot hold. */
private class LayoutBackend(private val inner: FakeBackend) : Backend by inner {
    val directions = mutableMapOf<MediaRef, ReadingDirection?>()
    val longStrips = mutableSetOf<MediaRef>()
    val reads = mutableListOf<MediaRef>()
    var failure: IOException? = null

    override suspend fun details(ref: MediaRef): MediaDetails =
        inner.details(ref).let {
            if (ref in longStrips) it.copy(media = it.media.copy(longStrip = true)) else it
        }

    override suspend fun readingDirection(ref: MediaRef): ReadingDirection? {
        reads += ref
        failure?.let { throw it }
        return directions[ref]
    }
}

@RunWith(RobolectricTestRunner::class)
class ReaderContentTest {
    @get:org.junit.Rule val app = AppHarness()

    @Test
    fun `an unbound title or removed source reports a reader load failure`() {
        app.backend = FakeBackend()
        app.launch()
        val ref = MediaRef(BackendId.MangaBaka, "reader")
        assertTrue(
            app.work { runCatching { app.container.reader.open(ref, "m/1") }.exceptionOrNull() }
                is IOException
        )
        val manga =
            eu.kanade.tachiyomi.source.model.SManga.create().apply {
                url = "m"
                title = "Title"
            }
        app.work { app.container.sources.bind(ref, Candidate(9, "Removed", manga)) }
        assertEquals(9L, app.work { app.container.sources.binding(ref).first() }!!.source)
        assertTrue(
            app.work { runCatching { app.container.reader.open(ref, "m/1") }.exceptionOrNull() }
                is IOException
        )
    }

    @Test
    fun `opening fetches missing chapters and pages preserve empty and failed source replies`() {
        app.backend = FakeBackend()
        app.sources = { listOf(CatalogSource(TestSource())) }
        app.network.answer("https://source.test/manga/m", 200, chapters(chapter("m/1", "One", 1f)))
        app.network.answer("https://source.test/chapter/m/1", 200, "[]")
        app.launch()
        val ref = MediaRef(BackendId.MangaBaka, "reader")
        val manga =
            eu.kanade.tachiyomi.source.model.SManga.create().apply {
                url = "m"
                title = "Title"
            }
        val opened = app.work {
            app.container.sources.bind(ref, Candidate(77, "Test Source", manga))
            app.container.reader.open(ref, "m/1")
        }
        assertEquals("m/1", opened.chapter.url)
        assertTrue(app.work { app.container.reader.pages(opened) }.isEmpty())
        app.network.answer("https://source.test/chapter/m/1", 500, "{}")
        assertEquals(
            500,
            (app.work { runCatching { app.container.reader.pages(opened) }.exceptionOrNull() }
                    as eu.kanade.tachiyomi.network.HttpException)
                .code,
        )
        assertTrue(
            app.work {
                runCatching { app.container.reader.open(ref, "m/missing") }.exceptionOrNull()
            } is IOException
        )
    }

    @Test
    fun `opening uses the title's filtered order and the source's page order`() {
        val fake = FakeBackend()
        val ref = fake.add("reader", "Title")
        app.backend = fake
        val source =
            object : TestSource() {
                override suspend fun getPageList(
                    chapter: eu.kanade.tachiyomi.source.model.SChapter
                ) =
                    super.getPageList(chapter).mapIndexed { index, page ->
                        eu.kanade.tachiyomi.source.model.Page(91 - index, page.url, page.imageUrl)
                    }
            }
        app.sources = { listOf(CatalogSource(source)) }
        app.network.answer("https://source.test/search", 200, mangas("m" to "Title"))
        app.network.answer(
            "https://source.test/manga/m",
            200,
            chapters(
                chapter("m/6", "Hidden whole", 6f, "Hidden"),
                chapter("m/5.5", "Outdated", 5.5f),
                chapter("m/5", "Five", 5f),
                chapter("m/unknown", "Extra", -1f),
                chapter("m/2", "Two", 2f),
            ),
        )
        app.network.answer(
            "https://source.test/chapter/m/5",
            200,
            "[\"https://source.test/b.png\",\"https://source.test/a.png\"]",
        )
        app.launch()
        app.work {
            val binding = app.container.sources.resolve(fake.details(ref))!!
            app.container.sources.chapters(binding)
            app.container.sources.showScanlator(ref, "Hidden", false)
            val opened = app.container.reader.open(ref, "m/5")
            assertEquals(listOf("m/5", "m/unknown", "m/2"), opened.shownChapters.map { it.url })
            val pages = app.container.reader.pages(opened)
            assertEquals(
                listOf("https://source.test/b.png", "https://source.test/a.png"),
                pages.map { it.toString() },
            )
            assertEquals(listOf(0, 1), pages.map { it.index })
            assertTrue(pages.all { it.source === opened.source })
        }
    }
}
