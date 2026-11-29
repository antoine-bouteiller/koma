package app.koma.data

import app.koma.testing.FakeBackend
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class LibraryRepositoryTest {
    private val backend = FakeBackend()
    private val store = memoryStore()
    private val media = MediaRepository(store, backend)
    private val library =
        LibraryRepository(
            store,
            backend,
            media,
            Clock.fixed(Instant.parse("2026-01-01T12:00:00Z"), ZoneOffset.UTC),
        )

    private suspend fun stored() = library.library.first().items.map { it.media.ref to it.status }

    @Test
    fun `a refused cursor replaces the stored library with one full read`() = runTest {
        val alpha = backend.add("α-1", "Alpha")
        val beta = backend.add("β-2", "Beta")
        backend.file(alpha, ListStatus.Reading)
        library.sync()
        backend.refuseCursors = true
        backend.drop(alpha)
        backend.file(beta, ListStatus.Dropped)
        backend.calls.clear()
        library.sync()
        assertEquals(listOf("changes(c1)", "changes(null)"), backend.calls)
        assertEquals(listOf(beta to ListStatus.Dropped), stored())
    }

    @Test
    fun `a later sync applies only what changed`() = runTest {
        val alpha = backend.add("α-1", "Alpha")
        val beta = backend.add("β-2", "Beta")
        backend.file(alpha, ListStatus.Reading)
        library.sync()
        backend.drop(alpha)
        backend.file(beta, ListStatus.Paused)
        library.sync()
        assertEquals(listOf("changes(null)", "changes(c1)"), backend.calls)
        assertEquals(listOf(beta to ListStatus.Paused), stored())
    }

    @Test
    fun `media the backend no longer answers is left out`() = runTest {
        val alpha = backend.add("α-1", "Alpha")
        backend.file(alpha, ListStatus.Reading)
        backend.file(MediaRef(BackendId.MangaBaka, "gone"), ListStatus.Reading)
        library.sync()
        assertEquals(true, library.library.first().synced)
        assertEquals(listOf(alpha to ListStatus.Reading), stored())
    }

    @Test
    fun `a queued status is shown immediately but chooses add or update from the backend entry`() =
        runTest {
            val alpha = backend.add("α-1", "Alpha")
            val beta = backend.add("β-2", "Beta")
            backend.file(alpha, ListStatus.Reading)
            library.sync()
            media.cache(listOf(beta))
            backend.drop(alpha)
            backend.file(beta, ListStatus.Reading)
            backend.calls.clear()

            library.setStatus(alpha, ListStatus.Completed)
            library.setStatus(beta, ListStatus.Planning)

            assertEquals(emptyList<String>(), backend.calls)
            assertEquals(listOf(alpha to ListStatus.Completed), stored())
            val overlay = checkNotNull(library.entry(beta).first())
            assertEquals(ListStatus.Planning, overlay.entry.status)
            assertTrue(overlay.pending)

            library.flush()

            assertEquals(
                listOf("addEntry(α-1, Completed)", "updateEntry(β-2, Planning)"),
                backend.calls
                    .filter { it.startsWith("addEntry(") || it.startsWith("updateEntry(") }
                    .sorted(),
            )
            assertEquals(
                setOf(alpha to ListStatus.Completed, beta to ListStatus.Planning),
                stored().toSet(),
            )
            assertFalse(checkNotNull(library.entry(alpha).first()).pending)
            assertFalse(checkNotNull(library.entry(beta).first()).pending)
        }

    @Test
    fun `a sync queued behind a sign-out keeps nothing`() = runTest {
        backend.file(backend.add("α-1", "Alpha"), ListStatus.Reading)
        val answer = backend.hold("changes")
        val first = launch { library.sync() }
        runCurrent()
        val queued = launch { library.sync() }
        runCurrent()
        store.clearUserData()
        answer.complete(Unit)
        joinAll(first, queued)
        assertEquals(listOf("changes(null)"), backend.calls)
        assertEquals(Library(false, emptyList()), library.library.first())
    }

    @Test
    fun `a rating alone does not recreate an entry removed on the backend`() = runTest {
        val ref = backend.add("α-1", "Alpha")
        backend.file(ref, ListStatus.Reading, score = 2.0)
        library.sync()
        backend.drop(ref)
        backend.calls.clear()

        library.setScore(ref, 4.0)
        assertEquals(4.0, library.entry(ref).first()?.entry?.score)
        library.flush()

        assertEquals(listOf("entry(α-1)"), backend.calls)
        assertNull(library.entry(ref).first())
        assertEquals(emptyList<Pair<MediaRef, ListStatus>>(), stored())
    }
}
