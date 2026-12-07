package app.koma.title

import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import app.koma.data.Backend
import app.koma.data.Binding
import app.koma.data.ChapterDownloadProgress
import app.koma.data.DownloadEntry
import app.koma.data.DownloadKey
import app.koma.data.DownloadRequest
import app.koma.data.DownloadStatus
import app.koma.data.KomaDatabase
import app.koma.data.ListEntry
import app.koma.data.ListStatus
import app.koma.data.MediaRef
import app.koma.source.CatalogSource
import app.koma.testing.AppHarness
import app.koma.testing.FakeBackend
import app.koma.testing.TestSource
import eu.kanade.tachiyomi.source.model.SChapter
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

class ChapterRowTest {
    private fun bound(vararg numbers: Float) =
        boundChapters(
            numbers.map { n ->
                SChapter.create().apply {
                    url = n.toString()
                    name = "Chapter $n"
                    chapter_number = n
                }
            },
            changeable = false,
        )

    private fun read(chapters: Chapters?) =
        (chapters as Chapters.Bound).chapters.filter { it.read }.map { it.key }

    @Test
    fun `a decimal chapter compares exactly with progress`() {
        assertEquals(listOf("10.1"), read(readChapters(bound(10.1f, 10.2f), 10.1)))
        assertEquals(emptyList<String>(), read(readChapters(bound(4.5f), 4.0)))
    }

    @Test
    fun `no progress reads only chapter 0, and a chapter without a number is never read`() {
        assertEquals(listOf("0.0"), read(readChapters(bound(0f, 1f, -1f), null)))
        assertEquals(listOf("0.0"), read(readChapters(bound(0f, -1f), 5.0)))
    }

    @Test
    fun `a part chapter shows only while no later whole chapter is listed`() {
        assertEquals(listOf("126.2", "126.1", "126.0"), keys(bound(126.2f, 126.1f, 126f)))
        assertEquals(listOf("127.5", "127.0", "-1.0"), keys(bound(127.5f, 127f, 126.1f, -1f)))
    }

    private fun keys(chapters: Chapters) = (chapters as Chapters.Bound).chapters.map { it.key }

    @Test
    fun `only an unread chapter numbered past the next one skips ahead`() {
        val next = ChapterRow("a2", "Chapter 2", "A", 2.0)
        assertEquals(true, skipsAhead(ChapterRow("a3", "Chapter 3", "A", 3.0), next))
        assertEquals(false, skipsAhead(ChapterRow("b2", "Chapter 2", "B", 2.0), next))
        assertEquals(false, skipsAhead(ChapterRow("x", "Extra", "A", null), next))
    }

    @Test
    fun `hiding every scanlator says the chapters are filtered out`() {
        val chapters =
            boundChapters(
                listOf(
                    SChapter.create().apply {
                        url = "1"
                        name = "Chapter 1"
                        scanlator = "Y"
                    }
                ),
                changeable = false,
            )
        val shown = shownChapters(chapters, setOf("Y")) as Chapters.Bound
        assertEquals(emptyList<ChapterRow>(), shown.chapters)
        assertEquals("Every chapter is filtered out.", shown.note)
    }

    @Test
    fun `only the downloading row of the active transfer shows its page fraction`() {
        val binding = Binding(77, "a", "A")
        val chapters =
            Chapters.Bound(
                listOf("1", "2", "3").map { ChapterRow(it, "Chapter $it", null, null) },
                changeable = false,
                note = null,
                binding = binding,
            )
        fun request(key: String) = DownloadRequest(DownloadKey(binding, key), "A", "Chapter $key")
        val entries =
            listOf(
                DownloadEntry(request("1"), DownloadStatus.Downloading),
                DownloadEntry(request("2"), DownloadStatus.Waiting),
            )
        fun fractions(progress: ChapterDownloadProgress?) =
            (downloadedChapters(chapters, entries, progress) as Chapters.Bound).chapters.map {
                it.downloadFraction
            }

        assertEquals(
            listOf(0.25f, null, null),
            fractions(ChapterDownloadProgress("x", request("1"), storedPages = 1, totalPages = 4)),
        )
        assertEquals(
            listOf(null, null, null),
            fractions(
                ChapterDownloadProgress("x", request("1"), storedPages = 0, totalPages = null)
            ),
        )
        assertEquals(
            listOf(null, null, null),
            fractions(ChapterDownloadProgress("x", request("2"), storedPages = 1, totalPages = 4)),
        )
    }

    @Test
    fun `read state leaves other chapter states alone`() {
        assertEquals(Chapters.Loading, readChapters(Chapters.Loading, 3.0))
    }
}

@RunWith(RobolectricTestRunner::class)
class TitleProgressTest {
    @get:Rule val app = AppHarness()

    @Test
    fun `queued progress marks chapters read and leaves a library title's status and rating`() {
        val fake = FakeBackend()
        val planned = fake.add("planned", "Planned")
        val absent = fake.add("absent", "Absent")
        fake.file(planned, ListStatus.Planning, score = 3.5, progress = 4.0)
        app.backend =
            object : Backend by fake {
                override suspend fun entry(ref: MediaRef): ListEntry? = throw IOException("Offline")
            }
        app.sources = { listOf(CatalogSource(TestSource())) }
        val driver =
            AndroidSqliteDriver(
                KomaDatabase.Schema,
                RuntimeEnvironment.getApplication(),
                app.database.absolutePath,
            )
        val db = KomaDatabase(driver)
        for (ref in listOf(planned, absent)) {
            db.chapterQueries.ensureManga(77, ref.id, ref.id)
            val manga = db.chapterQueries.mangaId(77, ref.id).executeAsOne()
            db.bindingQueries.put("MangaBaka", ref.id, manga)
            db.chapterQueries.list(0, manga)
            listOf(4.6, 4.5, -1.0).forEachIndexed { index, number ->
                db.chapterQueries.put(
                    "Chapter",
                    null,
                    number.takeIf { it >= 0 },
                    0,
                    index.toLong(),
                    0,
                    manga,
                    "$number",
                    null,
                )
            }
        }
        driver.close()
        app.launch()
        for (ref in listOf(planned, absent)) {
            lateinit var model: TitleViewModel
            lateinit var watching: Job
            app.compose.runOnIdle {
                model = TitleViewModel(app.container, ref)
                watching = MainScope().launch { model.state.collect {} }
            }
            app.awaitIdle()
            app.compose.runOnIdle {
                MainScope().launch { app.container.library.queueProgress(ref, 4.5, 0) }
            }
            app.awaitIdle()
            val state = model.state.value
            assertEquals(
                mapOf("4.6" to false, "4.5" to true, "-1.0" to false),
                (state.chapters as Chapters.Bound).chapters.associate { it.key to it.read },
            )
            // A queued progress adds no status or rating of its own to a title in the library.
            if (ref == planned) {
                assertEquals(ListStatus.Planning, state.status?.status)
                assertEquals(3.5, state.rating?.score)
            }
            app.compose.runOnIdle { watching.cancel() }
        }
    }
}
