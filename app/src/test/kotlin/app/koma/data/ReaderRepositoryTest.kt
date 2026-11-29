package app.koma.data

import app.koma.source.CatalogSource
import app.koma.testing.AppHarness
import app.koma.testing.FakeBackend
import app.koma.testing.TestSource
import app.koma.testing.chapter
import app.koma.testing.chapters
import app.koma.testing.mangas
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import keiyoushi.source.SMangaUpdate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ReaderRepositoryTest {
    private val ref = MediaRef(BackendId.MangaBaka, "1")
    private val fake = FakeBackend()
    private val backend = LayoutBackend(fake)
    private val store = memoryStore()
    private val media = MediaRepository(store, backend)
    private val clock = Clock.fixed(Instant.ofEpochMilli(1_000), ZoneOffset.UTC)
    private val library = LibraryRepository(store, backend, media, clock)
    private val source = ReaderFixtureSource()
    private val sources = SourceRepository(store, listOf(CatalogSource(source)), clock)
    private val reader =
        ReaderRepository(
            store,
            backend,
            media,
            clock,
            library,
            sources,
        )

    private fun reopened() =
        ReaderRepository(
            store,
            backend,
            MediaRepository(store, backend),
            clock,
            library,
            sources,
        )

    private suspend fun shown(ref: MediaRef, vararg listed: Pair<String, Float>) =
        source.bind(sources, ref, *listed)

    private fun pending(ref: MediaRef) = store.read {
        pendingWriteQueries.one(ref.backend.name, ref.id).executeAsOneOrNull()
    }

    @Test
    fun `finishing follows a remote reopening instead of the stale cached completion`() = runTest {
        val ref = fake.add("1", "Title")
        fake.file(ref, ListStatus.Completed, score = 2.5, progress = 3.0)
        library.sync()
        fake.file(ref, ListStatus.Reading, score = 2.5, progress = 3.0)
        val session = reader.begin(ref)
        shown(ref, "/c4" to 4f, "/c3" to 3f)
        val c4 = reader.open(ref, "/c4")
        reader.savePosition(session, c4, 2)
        fake.calls.clear()

        reader.finish(session, c4)
        library.flush()

        assertNull(reader.position(session, c4))
        assertEquals(2, fake.calls.count { it == "entry(1)" })
        assertEquals(1, fake.calls.count { it == "updateEntry(1, Reading, progress=4.0)" })
        val remote = fake.entry(ref)!!
        assertEquals(ListStatus.Reading, remote.status)
        assertEquals(4.0, remote.progress)
        val local = library.entry(ref).first()!!
        assertEquals(ListStatus.Reading, local.entry.status)
        assertEquals(4.0, local.entry.progress)
        assertEquals(2.5, local.entry.score)
        assertFalse(local.pending)
    }

    @Test
    fun `finishing an unnumbered, covered or remotely completed chapter writes no progress`() =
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
                shown(ref, "/c1" to case.number)
                reader.finish(reader.begin(ref), reader.open(ref, "/c1"))
                if (case.status != ListStatus.Completed) assertNull(pending(ref))
            }
            library.flush()
            for ((index, _) in cases.withIndex()) {
                assertNull(pending(MediaRef(BackendId.MangaBaka, "t$index")))
            }
            assertEquals(listOf("entry(t3)"), fake.calls.filter { it.startsWith("entry(") })
            assertEquals(
                0,
                fake.calls.count { it.startsWith("addEntry(") || it.startsWith("updateEntry(") },
            )
            val completed = MediaRef(BackendId.MangaBaka, "t3")
            assertEquals(ListStatus.Completed, fake.entry(completed)?.status)
            assertEquals(3.0, library.entry(completed).first()?.entry?.progress)
        }

    @Test
    fun `finishing clears a saved page and keeps the decimal progress pending before a flush`() =
        runTest {
            val ref = fake.add("1", "Title")
            val session = reader.begin(ref)
            shown(ref, "/c1" to 10.1f)
            val c1 = reader.open(ref, "/c1")
            reader.savePosition(session, c1, 2)
            assertEquals(2, reader.position(session, c1))

            reader.finish(session, c1)

            assertNull(reader.savedPage(ref).first())
            val local = library.entry(ref).first()!!
            assertEquals(10.1, local.entry.progress)
            assertTrue(local.pending)
            assertTrue(fake.calls.isEmpty())

            library.flush()
            assertEquals(10.1, fake.entry(ref)?.progress)
            val confirmed = library.entry(ref).first()!!
            assertEquals(ListStatus.Reading, confirmed.entry.status)
            assertFalse(confirmed.pending)
        }

    @Test
    fun `the next chapter keeps the page last shown, the first page included`() = runTest {
        val session = reader.begin(ref)
        shown(ref, "/c2" to 2f, "/c1" to 1f)
        val c1 = reader.open(ref, "/c1")
        assertNull(reader.position(session, c1))

        reader.savePosition(session, c1, 0)
        assertEquals(0, reader.position(session, c1))

        reader.savePosition(session, c1, 2)
        assertEquals(2, reader.position(session, c1))
        assertNull(reader.position(session, c1.copy(source = TestSource(key = 8L))))
        assertNull(reader.position(session, reader.open(ref, "/c2")))
    }

    @Test
    fun `only the next chapter to read keeps a page, and a read one reopens at its start`() =
        runTest {
            val ref = fake.add("1", "Title")
            fake.file(ref, ListStatus.Reading, progress = 1.0)
            library.sync()
            val session = reader.begin(ref)
            shown(ref, "/c3" to 3f, "/c2" to 2f, "/c1" to 1f, "/extra" to -1f)
            val c1 = reader.open(ref, "/c1")
            val extra = reader.open(ref, "/extra")
            val c3 = reader.open(ref, "/c3")
            val c2 = reader.open(ref, "/c2")

            for (chapter in listOf(c1, extra, c3)) {
                reader.savePosition(session, chapter, 2)
                assertNull(reader.position(session, chapter))
            }

            reader.savePosition(session, c2, 1)
            reader.finish(session, c1)
            reader.finish(session, extra)
            assertEquals(1, reader.position(session, c2))

            fake.file(ref, ListStatus.Reading, progress = 2.0)
            library.sync()
            assertNull(reader.position(session, c2))
        }

    @Test
    fun `reading the next chapter or finishing an unread one counts the title as read then`() =
        runTest {
            val titles = (1..5).map { fake.add("$it", "Title $it") }
            titles.forEach { fake.file(it, ListStatus.Reading, progress = 1.0) }
            library.sync()
            store.write {
                titleActivityQueries.ensure("MangaBaka", "1")
                titleActivityQueries.raiseRead(2_000, "MangaBaka", "1")
                titleActivityQueries.ensure("MangaBaka", "2")
                titleActivityQueries.raiseRead(500, "MangaBaka", "2")
            }
            titles.drop(2).forEach { shown(it, "/c2" to 2f, "/c1" to 1f) }
            val laterClock = Clock.fixed(Instant.ofEpochMilli(1_500), ZoneOffset.UTC)
            val laterLibrary = LibraryRepository(store, backend, media, laterClock)
            val later = ReaderRepository(store, backend, media, laterClock, laterLibrary, sources)

            reader.savePosition(reader.begin(titles[2]), reader.open(titles[2], "/c2"), 0)
            later.finish(later.begin(titles[3]), later.open(titles[3], "/c2"))
            val read = reader.open(titles[4], "/c1")
            reader.savePosition(reader.begin(titles[4]), read, 0)
            reader.finish(reader.begin(titles[4]), read)

            assertEquals(
                listOf("1", "4", "3", "2", "5"),
                library.library.first().items.map { it.media.ref.id },
            )
        }

    @Test
    fun `a session from before a sign-out neither reads nor changes the next person's positions`() =
        runTest {
            shown(ref, "/c1" to 5f)
            val c1 = reader.open(ref, "/c1")
            val before = reader.begin(ref)
            reader.savePosition(before, c1, 2)
            store.clearUserData()
            val after = reader.begin(ref)
            reader.savePosition(after, c1, 1)

            reader.savePosition(before, c1, 4)
            reader.finish(before, c1)

            assertEquals(emptyList<String>(), fake.calls)
            assertNull(library.entry(ref).first())
            assertNull(reader.position(before, c1))
            assertEquals(1, reader.position(after, c1))
        }

    @Test
    fun `a page before the first is refused`() = runTest {
        val session = reader.begin(ref)
        shown(ref, "/c1" to 1f)
        val c1 = reader.open(ref, "/c1")
        val refusal = runCatching { reader.savePosition(session, c1, -1) }.exceptionOrNull()
        assertTrue(refusal is IllegalArgumentException)
        assertNull(reader.position(session, c1))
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
        assertNull(store.read { mediaQueries.one("MangaBaka", title.id).executeAsOne().direction })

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
        media.cache(listOf(title))
        store.write { mediaQueries.setDirection("sideways", title.backend.name, title.id) }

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

/** A source list available without network transport, stored through the real source repository. */
internal class ReaderFixtureSource : TestSource(key = 7L) {
    private val lists = mutableMapOf<String, List<SChapter>>()

    suspend fun bind(sources: SourceRepository, ref: MediaRef, vararg listed: Pair<String, Float>) {
        val manga =
            SManga.create().apply {
                url = "m-${ref.id}"
                title = "Title ${ref.id}"
            }
        lists[manga.url] = listed.map { (url, number) ->
            SChapter.create().apply {
                this.url = url
                name = "Chapter $number"
                chapter_number = number
            }
        }
        sources.bind(ref, Candidate(id, name, manga))
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate = SMangaUpdate(manga, lists.getValue(manga.url))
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
