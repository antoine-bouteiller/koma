package app.koma.data

import app.koma.testing.FakeBackend
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MediaRepositoryTest {
    private val fake = FakeBackend()
    private val db = KomaDatabase(memoryDriver())
    private val store = Store(db, Dispatchers.Unconfined)
    private var direction: ReadingDirection? = ReadingDirection.Rtl
    private val directionsAsked = mutableListOf<String>()
    private val unreachable = mutableSetOf<String>()
    private val backend =
        object : Backend by fake {
            override suspend fun readingDirection(ref: MediaRef): ReadingDirection? {
                directionsAsked += ref.id
                return direction
            }

            override suspend fun details(ref: MediaRef): MediaDetails {
                if (ref.id in unreachable) throw IOException("${ref.id} is unreachable.")
                return fake.details(ref)
            }
        }
    private val media = MediaRepository(store, backend)

    private fun detailsCalls() = fake.calls.count { it.startsWith("details(") }

    private fun storedDirection(ref: MediaRef) = store.read {
        mediaQueries.direction(ref.backend.name, ref.id).executeAsOneOrNull()?.direction
    }

    private fun storedEntry(ref: MediaRef) = store.read {
        libraryEntryQueries.entry(ref.backend.name, ref.id).executeAsOneOrNull()
    }

    @Test
    fun `details are fetched once when missing and then read from the store`() = runTest {
        val alpha = fake.add("α-1", "Alpha")

        assertEquals("Alpha", media.loadDetails(alpha).media.title)
        assertEquals("Alpha", media.loadDetails(alpha).media.title)

        assertEquals(1, detailsCalls())
        assertEquals("Alpha", media.details(alpha).first()?.media?.title)
    }

    @Test
    fun `a refresh stores the new details, entry and direction`() = runTest {
        val alpha = fake.add("α-1", "Old")
        media.loadDetails(alpha)
        fake.add("α-1", "New")
        fake.file(alpha, ListStatus.Completed, score = 4.0, progress = 9.0)

        media.refresh(alpha)

        assertEquals("New", media.details(alpha).first()?.media?.title)
        assertEquals("New", media.media(alpha).first()?.title)
        assertEquals("Completed", storedEntry(alpha)?.status)
        assertEquals("Rtl", storedDirection(alpha))
    }

    @Test
    fun `a refresh forgets an entry the backend no longer holds, and keeps the cover colors`() =
        runTest {
            val alpha = fake.add("α-1", "Alpha")
            val cover = media.loadDetails(alpha).media.cover
            media.cacheCoverColors(alpha, CoverColors(cover, 0xFF112233.toInt()))
            store.write { libraryEntryQueries.upsert("MangaBaka", "α-1", "Reading", null, null, 0) }

            media.refresh(alpha)

            assertNull(storedEntry(alpha))
            assertEquals(CoverColors(cover, 0xFF112233.toInt()), media.coverColors(alpha))
        }

    @Test
    fun `a long strip is not asked for its reading direction`() = runTest {
        val alpha = fake.add("α-1", "Alpha")
        media.cache(listOf(alpha))
        store.write { mediaQueries.upsert("MangaBaka", "α-1", "Alpha", "", "Manhwa", null, 0, 1) }

        media.refresh(alpha)

        assertEquals(emptyList<String>(), directionsAsked)
        assertNull(storedDirection(alpha))
    }

    @Test
    fun `a refresh whose request fails leaves what is stored`() = runTest {
        val alpha = fake.add("α-1", "Old")
        media.loadDetails(alpha)
        fake.add("α-1", "New")
        unreachable += "α-1"

        val failure = runCatching { media.refresh(alpha) }.exceptionOrNull()

        assertTrue(failure is IOException)
        assertEquals("Old", media.details(alpha).first()?.media?.title)
        assertNull(storedDirection(alpha))
    }

    @Test
    fun `a replaced title merges into its survivor, which keeps its binding and reading mode`() =
        runTest {
            val old = fake.add("ο-1", "Old")
            val survivor = fake.add("σ-2", "Survivor")
            fake.redirects[old] = survivor
            media.cache(listOf(old, survivor))
            store.write {
                chapterQueries.ensureManga(1, "old", "Old")
                chapterQueries.ensureManga(1, "survivor", "Survivor")
                val oldManga = chapterQueries.mangaId(1, "old").executeAsOne()
                val survivorManga = chapterQueries.mangaId(1, "survivor").executeAsOne()
                bindingQueries.put("MangaBaka", old.id, oldManga)
                bindingQueries.put("MangaBaka", survivor.id, survivorManga)
                readerQueries.putMode("MangaBaka", old.id, "PagedLtr")
                readerQueries.putMode("MangaBaka", survivor.id, "LongStrip")
            }

            media.refresh(old)

            assertEquals(survivor, store.read { canonical(old) })
            assertEquals(
                "survivor",
                store.read {
                    bindingQueries.one("MangaBaka", survivor.id).executeAsOne().manga_url
                },
            )
            assertEquals(
                "LongStrip",
                store.read { readerQueries.mode("MangaBaka", survivor.id).executeAsOneOrNull() },
            )
            assertEquals("Survivor", media.details(old).first()?.media?.title)
            assertNull(store.read { mediaQueries.one("MangaBaka", old.id).executeAsOneOrNull() })
        }

    @Test
    fun `a replaced title merges even when its own details fail, but not before its survivor answers`() =
        runTest {
            val old = fake.add("ο-1", "Old")
            val survivor = fake.add("σ-2", "Survivor")
            fake.redirects[old] = survivor
            media.cache(listOf(old, survivor))
            unreachable += old.id
            fake.file(old, ListStatus.Reading)
            store.write {
                libraryEntryQueries.upsert("MangaBaka", old.id, "Reading", null, null, 0)
            }

            unreachable += survivor.id
            assertTrue(runCatching { media.refresh(old) }.exceptionOrNull() is IOException)
            assertEquals(old, store.read { canonical(old) })
            assertEquals("Reading", storedEntry(old)?.status)

            unreachable -= survivor.id
            media.refresh(old)

            assertEquals(survivor, store.read { canonical(old) })
            assertNull(storedEntry(old))
            assertEquals("Survivor", media.details(old).first()?.media?.title)
        }

    @Test
    fun `a refresh begun before a sign-out stores no library entry`() = runTest {
        val alpha = fake.add("α-1", "Alpha")
        fake.file(alpha, ListStatus.Reading)
        val answer = fake.hold("entry")
        val refreshing = async { media.refresh(alpha) }
        yield()
        store.clearUserData()
        answer.complete(Unit)

        refreshing.await()

        assertNull(storedEntry(alpha))
        assertEquals("Alpha", media.details(alpha).first()?.media?.title)
    }
}
