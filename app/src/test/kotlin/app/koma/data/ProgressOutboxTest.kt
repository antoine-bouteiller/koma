package app.koma.data

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import app.koma.source.CatalogSource
import app.koma.testing.AppHarness
import app.koma.testing.FakeBackend
import app.koma.testing.TestSource
import app.koma.testing.readerChapter
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import keiyoushi.source.SMangaUpdate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ProgressOutboxTest {
    private val fake = FakeBackend()
    private val backend = ProgressBackend(fake)
    private val store = memoryStore()
    private val media = MediaRepository(store, backend)
    private val clock = Clock.fixed(Instant.ofEpochMilli(1_000), ZoneOffset.UTC)
    private val library = LibraryRepository(store, backend, media, clock)

    @Test
    fun `an empty or signed-out flush and stale queue generation make no backend calls`() =
        runTest {
            val ref = fake.add("1", "Title")
            library.flush()
            fake.signOut()
            library.queueProgress(ref, 4.5, store.generation)
            assertNull(queued(ref))
            store.write { pendingWriteQueries.put("MangaBaka", "1", null, 4.5, null, 1, 0) }
            library.flush()
            assertEquals(4.5, queued(ref))
            val before = store.generation
            val account = AccountRepository(store, backend)
            account.signOut()
            account.signIn()
            library.queueProgress(ref, 4.5, before)
            library.flush()
            assertNull(queued(ref))
            assertEquals(emptyList<String>(), fake.calls)
        }

    @Test
    fun `a flush waiting on the mutex retains its original account generation`() = runTest {
        val ref = fake.add("1", "Title")
        fake.file(ref, ListStatus.Reading, progress = 4.5)
        library.queueProgress(ref, 4.5, store.generation)
        val answer = fake.hold("entry")
        val first = launch { library.flush() }
        runCurrent()
        val waiting = launch { library.flush() }
        runCurrent()
        val account = AccountRepository(store, backend)
        account.signOut()
        account.signIn()
        library.queueProgress(ref, 5.0, store.generation)
        answer.complete(Unit)
        first.join()
        waiting.join()
        assertEquals(listOf("entry(1)"), fake.calls)
        assertEquals(5.0, queued(ref))
        assertNull(confirmed(ref))
    }

    @Test
    fun `a refused status does not discard a rating queued while that write was in flight`() =
        runTest {
            val ref = fake.add("1", "Title")
            fake.file(ref, ListStatus.Reading)
            val started = CompletableDeferred<Unit>()
            val reply = CompletableDeferred<Unit>()
            val refusing =
                object : Backend by fake {
                    override suspend fun updateEntry(
                        ref: MediaRef,
                        status: ListStatus?,
                        progress: Double?,
                        score: Double?,
                    ) {
                        if (status == ListStatus.Dropped) {
                            started.complete(Unit)
                            reply.await()
                            throw RejectedWriteException("Status refused")
                        }
                        fake.updateEntry(ref, status, progress, score)
                    }
                }
            val library =
                LibraryRepository(store, refusing, MediaRepository(store, refusing), clock)
            library.setStatus(ref, ListStatus.Dropped)
            val flush = launch { library.flush() }
            started.await()
            library.setScore(ref, 4.0)
            reply.complete(Unit)
            flush.join()
            val entry = checkNotNull(library.entry(ref).first())
            assertEquals(ListStatus.Reading, entry.entry.status)
            assertEquals(4.0, entry.entry.score)
            assertFalse(entry.pending)
        }

    @Test
    fun `an IOException at any write stage stops the flush and recovery retries the queued titles`() =
        runTest {
            for ((index, phase) in
                listOf("entry", "details", "addEntry", "updateEntry", "readback").withIndex()) {
                val broken = fake.add("broken$index", "Broken")
                val healthy = fake.add("healthy$index", "Healthy")
                if (phase == "updateEntry")
                    fake.file(broken, ListStatus.Planning, score = 3.5, progress = 4.0)
                backend.failures[broken] = phase
                store.write {
                    pendingWriteQueries.put("MangaBaka", broken.id, null, 4.5, null, 1, 0)
                    pendingWriteQueries.put("MangaBaka", healthy.id, null, 4.5, null, 1, 1)
                }
                fake.calls.clear()

                val result = runCatching { library.flush() }
                assertTrue("failed $phase", result.exceptionOrNull() is IOException)
                assertEquals("pending $phase", 4.5, queued(broken))
                assertNull(confirmed(broken))
                assertEquals(4.5, library.entry(broken).first()?.entry?.progress)
                assertEquals(4.5, queued(healthy))
                assertFalse(fake.calls.contains("entry(${healthy.id})"))

                backend.failures.clear()
                library.flush()
                assertNull(queued(broken))
                assertNull(queued(healthy))
                if (phase == "readback") {
                    assertEquals(1, fake.calls.count { it.startsWith("addEntry(${broken.id},") })
                }
                assertEquals(4.5, fake.entry(healthy)?.progress)
                assertEquals(4.5, fake.entry(broken)?.progress)
                assertEquals(
                    if (phase == "updateEntry") 3.5 else null,
                    library.entry(broken).first()?.entry?.score,
                )
            }
        }

    @Test
    fun `cancelling a flush propagates and retains unsent rows for retry`() = runTest {
        val first = fake.add("1", "First")
        val second = fake.add("2", "Second")
        store.write {
            pendingWriteQueries.put("MangaBaka", "1", null, 4.5, null, 1, 0)
            pendingWriteQueries.put("MangaBaka", "2", null, 5.0, null, 1, 1)
        }
        val answer = fake.hold("entry")
        val flushing = launch { library.flush() }
        runCurrent()
        flushing.cancel()
        flushing.join()
        assertTrue(flushing.isCancelled)
        assertEquals(listOf("entry(1)"), fake.calls)
        assertEquals(4.5, queued(first))
        assertEquals(5.0, queued(second))
        answer.complete(Unit)
        library.flush()
        assertNull(queued(first))
        assertNull(queued(second))
        assertEquals(5.0, fake.entry(second)?.progress)
    }

    @Test
    fun `a merge during a flush never resurrects the old id or defeats the survivor's queued value`() =
        runTest {
            for ((index, phase) in
                listOf("entry", "details", "acknowledgement", "readback").withIndex()) {
                val old = fake.add("old$index", "Old")
                val survivor = fake.add("new$index", "Survivor")
                fake.file(old, ListStatus.Reading, progress = 1.0)
                fake.file(survivor, ListStatus.Reading, score = 3.5, progress = 2.0)
                store.write {
                    libraryEntryQueries.upsert("MangaBaka", survivor.id, "Reading", 2.0, 3.5, 0)
                }
                library.queueProgress(old, 4.5, store.generation)
                val release = hold(phase)
                fake.calls.clear()
                val finishing = async { runCatching { library.flush() } }
                runCurrent()

                val survivorHasProgress = index % 2 == 0
                // Keep the survivor's row observable before letting a later flush send it.
                backend.failures[survivor] = "entry"
                store.write {
                    if (survivorHasProgress) {
                        pendingWriteQueries.put("MangaBaka", survivor.id, null, 5.0, null, 1, 9)
                    }
                    replaceMedia(old, survivor)
                }
                val expected = if (survivorHasProgress) 5.0 else 4.5
                release.complete(Unit)
                val result = finishing.await()
                assertTrue(result.isSuccess || result.exceptionOrNull() is IOException)
                assertEquals(
                    "old writes $phase",
                    if (phase == "acknowledgement" || phase == "readback") 1 else 0,
                    fake.calls.count { it.startsWith("updateEntry(${old.id},") },
                )
                assertNull(confirmed(old))
                assertNull(queued(old))
                assertEquals("survivor $phase", expected, queued(survivor))

                backend.failures.clear()
                library.flush()
                assertEquals(expected, fake.entry(survivor)?.progress)
                assertNull(queued(survivor))
                assertEquals(expected, library.entry(old).first()?.entry?.progress)
                assertEquals(3.5, library.entry(old).first()?.entry?.score)
                store.clearUserData()
            }
        }

    @Test
    fun `flushes do not overlap and a higher queued value survives an older acknowledgement`() =
        runTest {
            val ref = fake.add("1", "Title")
            fake.file(ref, ListStatus.Reading, progress = 4.0)
            library.sync()
            fake.calls.clear()
            library.queueProgress(ref, 4.5, store.generation)
            val answer = fake.hold("entry")
            val first = launch { library.flush() }
            runCurrent()
            library.queueProgress(ref, 5.0, store.generation)
            val second = launch { library.flush() }
            runCurrent()
            library.queueProgress(ref, 4.6, store.generation)
            assertEquals(5.0, queued(ref))
            assertEquals(listOf("entry(1)"), fake.calls)

            answer.complete(Unit)
            first.join()
            second.join()
            assertEquals(5.0, fake.entry(ref)?.progress)
            assertEquals(5.0, library.entry(ref).first()?.entry?.progress)
            assertNull(queued(ref))
        }

    @Test
    fun `sign-out at each suspension stops the old flush from writing or deleting the next account's queue`() =
        runTest {
            val account = AccountRepository(store, backend)
            for (phase in listOf("entry", "details", "acknowledgement", "readback")) {
                val ref = fake.add(phase, "Title $phase")
                fake.file(ref, ListStatus.Reading, progress = 4.0)
                library.queueProgress(ref, 4.5, store.generation)
                val release = hold(phase)
                fake.calls.clear()
                val finishing = launch { library.flush() }
                runCurrent()
                assertEquals(4.5, queued(ref))
                account.signOut()
                account.signIn()
                fake.file(ref, ListStatus.Planning, score = 2.0, progress = 1.0)
                store.write {
                    libraryEntryQueries.upsert("MangaBaka", ref.id, "Planning", 1.0, 2.0, 99)
                    pendingWriteQueries.put("MangaBaka", ref.id, null, 4.5, null, 1, 99)
                }
                release.complete(Unit)
                finishing.join()
                assertEquals(
                    "writes $phase",
                    if (phase == "acknowledgement" || phase == "readback") 1 else 0,
                    fake.calls.count {
                        it.startsWith("updateEntry(") || it.startsWith("addEntry(")
                    },
                )
                assertEquals("queue $phase", 4.5, queued(ref))
                assertEquals("cached $phase", 1.0, confirmed(ref)?.progress)
                assertEquals("overlay $phase", 4.5, library.entry(ref).first()?.entry?.progress)
                store.clearUserData()
            }
        }

    @Test
    fun `the backend's higher progress wins at lookup or at readback`() = runTest {
        for (beforeWrite in listOf(true, false)) {
            val ref = fake.add("$beforeWrite", "Title")
            fake.file(ref, ListStatus.Reading, progress = 4.0)
            library.sync()
            library.queueProgress(ref, 4.5, store.generation)
            fake.calls.clear()

            if (beforeWrite) {
                fake.file(ref, ListStatus.Rereading, progress = 6.0)
                library.flush()
            } else {
                val ack = hold("acknowledgement")
                val finishing = launch { library.flush() }
                runCurrent()
                fake.file(ref, ListStatus.Rereading, progress = 6.0)
                library.sync()
                ack.complete(Unit)
                finishing.join()
            }

            assertEquals(
                if (beforeWrite) 0 else 1,
                fake.calls.count { it.startsWith("updateEntry(") },
            )
            assertEquals(6.0, fake.entry(ref)?.progress)
            val local = checkNotNull(library.entry(ref).first())
            assertEquals(6.0, local.entry.progress)
            assertEquals(ListStatus.Rereading, local.entry.status)
            assertFalse(local.pending)
        }
    }

    @Test
    fun `a completion queued during a progress flush stays visible and is sent`() = runTest {
        val ref = fake.add("1", "Title")
        fake.file(ref, ListStatus.Reading, score = 2.5, progress = 3.0)
        library.sync()
        library.queueProgress(ref, 4.0, store.generation)
        val answer = hold("readback")
        val finishing = launch { library.flush() }
        runCurrent()

        library.setStatus(ref, ListStatus.Completed)
        val pending = checkNotNull(library.entry(ref).first())
        assertEquals(ListStatus.Completed, pending.entry.status)
        assertTrue(pending.pending)
        answer.complete(Unit)
        finishing.join()

        assertEquals(ListStatus.Completed, fake.entry(ref)?.status)
        val local = checkNotNull(library.entry(ref).first())
        assertEquals(ListStatus.Completed, local.entry.status)
        assertEquals(4.0, local.entry.progress)
        assertEquals(2.5, local.entry.score)
        assertFalse(local.pending)
    }

    @Test
    fun `a progress acknowledgement preserves a rating saved while the write was in flight`() =
        runTest {
            val ref = fake.add("1", "Title")
            fake.file(ref, ListStatus.Reading, score = 1.5, progress = 4.0)
            library.sync()
            val ack = CompletableDeferred<Unit>()
            backend.progressAck = ack
            library.queueProgress(ref, 4.5, store.generation)
            val finishing = launch { library.flush() }
            runCurrent()
            assertEquals(4.5, fake.entry(ref)?.progress)

            library.setScore(ref, 3.5)
            ack.complete(Unit)
            finishing.join()

            val entry = checkNotNull(library.entry(ref).first()).entry
            assertEquals(3.5, entry.score)
            assertEquals(4.5, entry.progress)
            assertEquals(3.5, fake.entry(ref)?.score)
            assertNull(queued(ref))
        }

    @Test
    fun `only Reading completes at a final total including an exact decimal boundary`() = runTest {
        data class Case(
            val status: ListStatus?,
            val total: Double?,
            val expected: ListStatus,
            val publication: Publication = Publication.Completed,
        )
        val cases =
            listOf(
                Case(ListStatus.Reading, 4.5, ListStatus.Completed),
                Case(ListStatus.Reading, 4.4, ListStatus.Completed),
                Case(ListStatus.Reading, 4.6, ListStatus.Reading),
                Case(ListStatus.Reading, null, ListStatus.Reading),
                Case(ListStatus.Rereading, 4.5, ListStatus.Rereading),
                Case(ListStatus.Planning, 4.5, ListStatus.Completed),
                Case(null, 4.5, ListStatus.Completed),
                Case(ListStatus.Reading, 4.4, ListStatus.Reading, Publication.Releasing),
            )
        for ((index, case) in cases.withIndex()) {
            val ref = fake.add("t$index", "Title $index")
            backend.totals[ref] = case.total
            backend.publications[ref] = case.publication
            if (case.status != null) fake.file(ref, case.status, progress = 4.0)
        }
        library.sync()
        for ((index, case) in cases.withIndex()) {
            val ref = MediaRef(BackendId.MangaBaka, "t$index")
            library.queueProgress(ref, 4.5, store.generation)
            library.flush()
            assertEquals("case $index", case.expected, fake.entry(ref)?.status)
            assertEquals(
                "cached case $index",
                case.expected,
                library.entry(ref).first()?.entry?.status,
            )
            assertNull(queued(ref))
        }
    }

    @Test
    fun `flushing adds missing entries and promotes only inactive reading states`() = runTest {
        val statuses = listOf(null) + ListStatus.entries
        for ((index, status) in statuses.withIndex()) {
            val ref = fake.add("t$index", "Title $index")
            if (status != null) fake.file(ref, status, score = 3.5, progress = 4.0)
        }
        library.sync()
        fake.calls.clear()
        for ((index, status) in statuses.withIndex()) {
            val ref = MediaRef(BackendId.MangaBaka, "t$index")
            library.queueProgress(ref, 4.5, store.generation)
            library.flush()
            val expected =
                when (status) {
                    ListStatus.Completed -> ListStatus.Completed
                    ListStatus.Rereading -> ListStatus.Rereading
                    else -> ListStatus.Reading
                }
            val remote = fake.entry(ref)!!
            val local = checkNotNull(library.entry(ref).first()).entry
            assertEquals("status $status", expected, remote.status)
            assertEquals("cached status $status", expected, local.status)
            assertEquals(if (status == ListStatus.Completed) 4.0 else 4.5, remote.progress)
            assertEquals(remote.progress, local.progress)
            assertEquals(if (status == null) null else 3.5, local.score)
            assertNull(queued(ref))
        }
        assertEquals(1, fake.calls.count { it.startsWith("addEntry(") })
        assertEquals(6, fake.calls.count { it.startsWith("updateEntry(") })
    }

    @Test
    fun `queueing raises the canonical maximum only above effective progress`() = runTest {
        val old = fake.add("old", "Old")
        val ref = fake.add("1", "Title")
        store.write {
            replaceMedia(old, ref)
            libraryEntryQueries.upsert("MangaBaka", "1", "Planning", 4.0, null, 0)
        }
        for (number in listOf(0.0, 4.0)) {
            library.queueProgress(old, number, store.generation)
            assertNull(queued(ref))
        }
        library.queueProgress(old, 4.5, store.generation)
        assertEquals(4.5, queued(ref))
        library.queueProgress(ref, 4.2, store.generation)
        library.queueProgress(old, 4.6, store.generation)
        assertEquals(4.6, queued(ref))
        assertNull(queued(old))
        val overlay = checkNotNull(library.entry(ref).first())
        assertEquals(ListStatus.Planning, overlay.entry.status)
        assertEquals(4.6, overlay.entry.progress)
        assertTrue(overlay.pending)
        assertEquals(4.0, confirmed(ref)?.progress)
    }

    private fun queued(ref: MediaRef) = store.read {
        pendingWriteQueries.one(ref.backend.name, ref.id).executeAsOneOrNull()?.progress
    }

    private fun confirmed(ref: MediaRef) = store.read {
        libraryEntryQueries.entry(ref.backend.name, ref.id).executeAsOneOrNull()
    }

    private fun hold(phase: String): CompletableDeferred<Unit> =
        when (phase) {
            "acknowledgement" -> CompletableDeferred<Unit>().also { backend.progressAck = it }
            "readback" -> CompletableDeferred<Unit>().also { backend.readback = it }
            else -> fake.hold(phase)
        }

    @Test
    fun `unread counts react to queued progress while keeping unknown chapters unread`() = runTest {
        val ref = fake.add("1", "Title")
        fake.file(ref, ListStatus.Planning, progress = 4.0)
        library.sync()
        val source =
            object : TestSource() {
                override suspend fun fetchMangaUpdate(
                    manga: SManga,
                    chapters: List<SChapter>,
                    fetchDetails: Boolean,
                    fetchChapters: Boolean,
                ) =
                    SMangaUpdate(
                        manga,
                        listOf(4.6f, 4.5f, 4f, -1f).map { readerChapter("/$it", it, this).chapter },
                    )
            }
        val sources = SourceRepository(store, listOf(CatalogSource(source)), clock)
        val manga =
            SManga.create().apply {
                url = "/m"
                title = "Title"
            }
        sources.bind(ref, Candidate(source.id, source.name, manga))
        sources.chapters(checkNotNull(sources.binding(ref).first()))

        val seen = mutableListOf<Badge?>()
        val watching =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                library.badges.collect { seen += it[ref] }
            }
        assertEquals(Badge(3, "/4.5", false), seen.last())
        library.queueProgress(ref, 4.5, store.generation)
        assertEquals(Badge(2, "/4.6", false), seen.last())
        store.write { libraryEntryQueries.upsert("MangaBaka", "1", "Reading", 4.6, null, 0) }
        assertEquals(Badge(1, null, false), seen.last())
        watching.cancel()
    }

    @Test
    fun `a title's overlay watches confirmed and pending progress across a redirect`() = runTest {
        val ref = MediaRef(BackendId.MangaBaka, "1")
        val seen = mutableListOf<TitleEntry?>()
        val watching =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                library.entry(ref).collect { seen += it }
            }
        assertNull(seen.last())
        library.queueProgress(ref, 4.5, store.generation)
        assertEquals(4.5, seen.last()?.entry?.progress)
        assertTrue(checkNotNull(seen.last()).pending)
        assertNull(confirmed(ref))

        store.write { libraryEntryQueries.upsert("MangaBaka", "1", "Planning", 5.0, 3.5, 10) }
        assertEquals(5.0, seen.last()?.entry?.progress)
        store.write { libraryEntryQueries.upsert("MangaBaka", "1", "Planning", 4.0, 3.5, 11) }
        assertEquals(4.5, seen.last()?.entry?.progress)
        store.write { pendingWriteQueries.clear() }
        assertEquals(4.0, seen.last()?.entry?.progress)
        assertFalse(checkNotNull(seen.last()).pending)

        val survivor = MediaRef(BackendId.MangaBaka, "2")
        store.write {
            libraryEntryQueries.upsert("MangaBaka", "2", "Reading", 6.0, null, 12)
            replaceMedia(ref, survivor)
        }
        assertEquals(6.0, seen.last()?.entry?.progress)
        library.queueProgress(survivor, 6.5, store.generation)
        assertEquals(6.5, seen.last()?.entry?.progress)
        watching.cancel()
    }
}

private class ProgressBackend(private val inner: FakeBackend) : Backend by inner {
    var entryFailure: IOException? = null
    var progressAck: CompletableDeferred<Unit>? = null
    var readback: CompletableDeferred<Unit>? = null
    val totals = mutableMapOf<MediaRef, Double?>()
    val publications = mutableMapOf<MediaRef, Publication>()
    val failures = mutableMapOf<MediaRef, String>()
    private val written = mutableSetOf<MediaRef>()

    override suspend fun entry(ref: MediaRef): ListEntry? {
        val entry = inner.entry(ref)
        entryFailure?.let { throw it }
        if (failures[ref] == "entry" || (failures[ref] == "readback" && ref in written))
            throw IOException("Entry unavailable")
        if (ref in written) readback?.await()
        return entry
    }

    override suspend fun updateEntry(
        ref: MediaRef,
        status: ListStatus?,
        progress: Double?,
        score: Double?,
    ) {
        if (failures[ref] == "updateEntry") throw IOException("Update unavailable")
        inner.updateEntry(ref, status, progress, score)
        written += ref
        if (progress != null) progressAck?.await()
    }

    override suspend fun addEntry(
        ref: MediaRef,
        status: ListStatus,
        progress: Double?,
        score: Double?,
    ) {
        if (failures[ref] == "addEntry") throw IOException("Add unavailable")
        inner.addEntry(ref, status, progress, score)
        written += ref
    }

    override suspend fun details(ref: MediaRef): MediaDetails {
        val details = inner.details(ref)
        if (failures[ref] == "details") throw IOException("Details unavailable")
        return details.copy(
            publication = publications[ref] ?: details.publication,
            chapters = totals[ref],
        )
    }
}

@RunWith(RobolectricTestRunner::class)
class ProgressLifecycleTest {
    @get:Rule val app = AppHarness()

    @Test
    fun `launch, relaunch and foreground retry queued progress without reader UI`() {
        val fake = FakeBackend()
        val backend = ProgressBackend(fake)
        val ref = fake.add("1", "Title")
        fake.file(ref, ListStatus.Planning, progress = 4.0)
        app.backend = backend
        val driver =
            AndroidSqliteDriver(
                KomaDatabase.Schema,
                RuntimeEnvironment.getApplication(),
                app.database.absolutePath,
            )
        KomaDatabase(driver).pendingWriteQueries.put("MangaBaka", "1", null, 4.5, null, 1, 0)
        driver.close()
        app.launch()
        assertEquals(1, fake.calls.count { it.startsWith("updateEntry(") })

        fun finishOffline(number: Float) {
            backend.entryFailure = IOException("Offline")
            app.compose.runOnIdle {
                val session = app.container.reader.begin(ref)
                MainScope().launch {
                    app.container.reader.finish(session, readerChapter("/$number", number))
                }
            }
            app.awaitIdle()
            assertEquals(1, fake.calls.count { it.startsWith("updateEntry(") })
            backend.entryFailure = null
        }
        finishOffline(4.6f)
        app.reload()
        assertEquals(2, fake.calls.count { it.startsWith("updateEntry(") })
        fake.calls.clear()
        backend.entryFailure = IOException("Offline")
        app.compose.runOnIdle {
            val session = app.container.reader.begin(ref)
            MainScope().launch {
                app.container.reader.finish(session, readerChapter("/4.7", 4.7f))
            }
        }
        app.awaitIdle()
        assertEquals(0, fake.calls.count { it.startsWith("updateEntry(") })
        backend.entryFailure = null
        app.compose.runOnIdle {
            val owner =
                ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED)
                    .single() as LifecycleOwner
            val lifecycle = owner.lifecycle as LifecycleRegistry
            lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }
        app.awaitIdle()
        assertEquals(1, fake.calls.count { it == "updateEntry(1, Reading, progress=4.7)" })
    }
}
