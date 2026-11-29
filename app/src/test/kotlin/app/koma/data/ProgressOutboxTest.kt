package app.koma.data

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import app.koma.testing.AppHarness
import app.koma.testing.FakeBackend
import app.koma.testing.readerChapter
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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
            library.flushProgress()
            fake.signOut()
            library.queueProgress(ref, 4.5, store.generation)
            assertNull(queued(ref))
            store.write { readerQueries.putOutbox("MangaBaka", "1", 4.5, 0) }
            library.flushProgress()
            assertEquals(4.5, queued(ref))
            val before = store.generation
            val account = AccountRepository(store, backend)
            account.signOut()
            account.signIn()
            library.queueProgress(ref, 4.5, before)
            library.flushProgress()
            assertNull(queued(ref))
            assertEquals(emptyList<String>(), fake.calls)
        }

    @Test
    fun `a flush waiting on the mutex retains its original account generation`() = runTest {
        val ref = fake.add("1", "Title")
        val answer = fake.hold("entry")
        val first = launch { library.queueProgress(ref, 4.5, store.generation) }
        runCurrent()
        val waiting = launch { library.flushProgress() }
        runCurrent()
        val account = AccountRepository(store, backend)
        account.signOut()
        account.signIn()
        store.write { readerQueries.putOutbox("MangaBaka", "1", 5.0, 99) }
        answer.complete(Unit)
        first.join()
        waiting.join()
        assertEquals(listOf("entry(1)"), fake.calls)
        assertEquals(5.0, queued(ref))
        assertNull(library.entry(ref).first())
    }

    @Test
    fun `each failed stage keeps its row while independent titles flush and recovery retries`() =
        runTest {
            for ((index, phase) in
                listOf("entry", "details", "media", "addEntry", "updateEntry").withIndex()) {
                val broken = fake.add("broken$index", "Broken")
                val healthy = fake.add("healthy$index", "Healthy")
                if (phase == "updateEntry")
                    fake.file(broken, ListStatus.Planning, score = 3.5, progress = 4.0)
                backend.failures[broken] = phase
                store.write {
                    readerQueries.putOutbox("MangaBaka", broken.id, 4.5, 0)
                    readerQueries.putOutbox("MangaBaka", healthy.id, 4.5, 1)
                }
                library.flushProgress()
                assertEquals("failed $phase", 4.5, queued(broken))
                assertNull(library.entry(broken).first())
                assertNull(queued(healthy))
                assertEquals(4.5, fake.entry(healthy)?.progress)
                backend.failures.clear()
                library.flushProgress()
                assertNull(queued(broken))
                assertEquals(4.5, fake.entry(broken)?.progress)
                assertEquals(
                    if (phase == "updateEntry") 3.5 else null,
                    library.entry(broken).first()?.score,
                )
            }
        }

    @Test
    fun `cancelling a flush propagates and retains unsent rows for retry`() = runTest {
        val first = fake.add("1", "First")
        val second = fake.add("2", "Second")
        store.write {
            readerQueries.putOutbox("MangaBaka", "1", 4.5, 0)
            readerQueries.putOutbox("MangaBaka", "2", 5.0, 1)
        }
        val answer = fake.hold("entry")
        val flushing = launch { library.flushProgress() }
        runCurrent()
        flushing.cancel()
        flushing.join()
        assertTrue(flushing.isCancelled)
        assertEquals(listOf("entry(1)"), fake.calls)
        assertEquals(4.5, queued(first))
        assertEquals(5.0, queued(second))
        answer.complete(Unit)
        library.flushProgress()
        assertNull(queued(first))
        assertNull(queued(second))
        assertEquals(5.0, fake.entry(second)?.progress)
    }

    @Test
    fun `a merge during a flush never resurrects the old id or defeats the survivor's queued value`() =
        runTest {
            for ((index, phase) in
                listOf("entry", "details", "media", "acknowledgement").withIndex()) {
                val old = fake.add("old$index", "Old")
                val survivor = fake.add("new$index", "Survivor")
                fake.file(old, ListStatus.Reading, progress = 1.0)
                fake.file(survivor, ListStatus.Reading, score = 3.5, progress = 2.0)
                store.write {
                    libraryEntryQueries.upsert("MangaBaka", survivor.id, "Reading", 2.0, 3.5, 0)
                }
                val release =
                    when (phase) {
                        "entry",
                        "details" -> fake.hold(phase)
                        "media" -> CompletableDeferred<Unit>().also { backend.mediaReply = it }
                        else -> CompletableDeferred<Unit>().also { backend.progressAck = it }
                    }
                fake.calls.clear()
                val finishing = launch { library.queueProgress(old, 4.5, store.generation) }
                runCurrent()
                store.write {
                    if (index % 2 == 0) readerQueries.putOutbox("MangaBaka", survivor.id, 3.0, 9)
                    replaceMedia(old, survivor)
                }
                val expected = if (index % 2 == 0) 3.0 else 4.5
                release.complete(Unit)
                finishing.join()
                assertEquals(
                    "old writes $phase",
                    if (phase == "acknowledgement") 1 else 0,
                    fake.calls.count { it.startsWith("updateEntry(${old.id},") },
                )
                assertNull(
                    store.read {
                        libraryEntryQueries.entry("MangaBaka", old.id).executeAsOneOrNull()
                    }
                )
                assertNull(queued(old))
                assertEquals("survivor $phase", expected, queued(survivor))
                backend.mediaReply = null
                backend.progressAck = null

                library.flushProgress()
                assertEquals(expected, fake.entry(survivor)?.progress)
                assertNull(queued(survivor))
                assertEquals(expected, library.effectiveProgress(old).first(), 0.0)
                assertEquals(3.5, library.entry(old).first()?.score)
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
            val answer = fake.hold("entry")
            val first = launch { library.queueProgress(ref, 4.5, store.generation) }
            runCurrent()
            val second = launch { library.queueProgress(ref, 5.0, store.generation) }
            runCurrent()
            library.queueProgress(ref, 4.6, store.generation)
            assertEquals(5.0, queued(ref))
            assertEquals(listOf("entry(1)"), fake.calls)

            answer.complete(Unit)
            first.join()
            second.join()
            assertEquals(5.0, fake.entry(ref)?.progress)
            assertEquals(5.0, library.entry(ref).first()?.progress)
            assertNull(queued(ref))
        }

    @Test
    fun `sign-out at each suspension stops the old flush from writing or deleting the next account's queue`() =
        runTest {
            val account = AccountRepository(store, backend)
            for (phase in listOf("entry", "details", "media", "acknowledgement")) {
                val ref = fake.add(phase, "Title $phase")
                fake.file(ref, ListStatus.Reading, progress = 4.0)
                val release =
                    when (phase) {
                        "entry",
                        "details" -> fake.hold(phase)
                        "media" -> CompletableDeferred<Unit>().also { backend.mediaReply = it }
                        else -> CompletableDeferred<Unit>().also { backend.progressAck = it }
                    }
                fake.calls.clear()
                val finishing = launch { library.queueProgress(ref, 4.5, store.generation) }
                runCurrent()
                assertEquals(4.5, queued(ref))
                account.signOut()
                account.signIn()
                fake.file(ref, ListStatus.Planning, score = 2.0, progress = 1.0)
                store.write {
                    libraryEntryQueries.upsert("MangaBaka", ref.id, "Planning", 1.0, 2.0, 99)
                    readerQueries.putOutbox("MangaBaka", ref.id, 4.5, 99)
                }
                release.complete(Unit)
                finishing.join()
                assertEquals(
                    "writes $phase",
                    if (phase == "acknowledgement") 1 else 0,
                    fake.calls.count {
                        it.startsWith("updateEntry(") || it.startsWith("addEntry(")
                    },
                )
                assertEquals("queue $phase", 4.5, queued(ref))
                assertEquals("cached $phase", 1.0, library.entry(ref).first()?.progress)
                backend.mediaReply = null
                backend.progressAck = null
                store.clearUserData()
            }
        }

    @Test
    fun `newer remote or synced progress is never lowered before a write or its acknowledgement`() =
        runTest {
            for (phase in listOf("lookup", "details", "acknowledgement")) {
                val ref = fake.add(phase, "Title $phase")
                fake.file(ref, ListStatus.Reading, progress = 4.0)
                library.sync()
                var release: CompletableDeferred<Unit>? = null
                when (phase) {
                    "lookup" -> fake.file(ref, ListStatus.Rereading, progress = 6.0)
                    "details" -> release = fake.hold("details")
                    else -> release = CompletableDeferred<Unit>().also { backend.progressAck = it }
                }
                fake.calls.clear()
                val finishing = launch { library.queueProgress(ref, 4.5, store.generation) }
                runCurrent()
                if (phase != "lookup") {
                    fake.file(ref, ListStatus.Rereading, progress = 6.0)
                    library.sync()
                }
                release?.complete(Unit)
                finishing.join()
                assertEquals("remote $phase", 6.0, fake.entry(ref)?.progress)
                if (phase != "lookup") {
                    val local = library.entry(ref).first()!!
                    assertEquals("cached $phase", 6.0, local.progress)
                    assertEquals("status $phase", ListStatus.Rereading, local.status)
                }
                assertEquals(
                    "writes $phase",
                    if (phase == "acknowledgement") 1 else 0,
                    fake.calls.count { it.startsWith("updateEntry(") },
                )
                assertNull(queued(ref))
                backend.progressAck = null
            }
        }

    @Test
    fun `a completion saved during a flush prevents a later progress write or stale acknowledgement`() =
        runTest {
            for (phase in listOf("details", "acknowledgement")) {
                val ref = fake.add(phase, "Title")
                fake.file(ref, ListStatus.Reading, score = 2.5, progress = 3.0)
                library.sync()
                val answer =
                    if (phase == "details") fake.hold("details")
                    else CompletableDeferred<Unit>().also { backend.progressAck = it }
                fake.calls.clear()
                val finishing = launch { library.queueProgress(ref, 4.0, store.generation) }
                runCurrent()

                library.setStatus(ref, ListStatus.Completed)
                answer.complete(Unit)
                finishing.join()

                assertEquals(
                    if (phase == "details") 0 else 1,
                    fake.calls.count { it.startsWith("updateEntry(") && "progress=" in it },
                )
                assertEquals(ListStatus.Completed, fake.entry(ref)?.status)
                val local = library.entry(ref).first()!!
                assertEquals(ListStatus.Completed, local.status)
                assertEquals(if (phase == "details") 3.0 else 4.0, local.progress)
                assertEquals(2.5, local.score)
                assertNull(queued(ref))
                backend.progressAck = null
            }
        }

    @Test
    fun `a progress acknowledgement preserves a rating saved while the write was in flight`() =
        runTest {
            val ref = fake.add("1", "Title")
            fake.file(ref, ListStatus.Reading, score = 1.5, progress = 4.0)
            library.sync()
            val ack = CompletableDeferred<Unit>()
            backend.progressAck = ack
            val finishing = launch { library.queueProgress(ref, 4.5, store.generation) }
            runCurrent()
            assertEquals(4.5, fake.entry(ref)?.progress)

            library.setScore(ref, 3.5)
            ack.complete(Unit)
            finishing.join()

            val entry = library.entry(ref).first()!!
            assertEquals(3.5, entry.score)
            assertEquals(4.5, entry.progress)
            assertEquals(3.5, fake.entry(ref)?.score)
            assertNull(queued(ref))
        }

    @Test
    fun `only Reading completes at a known total including an exact decimal boundary`() = runTest {
        data class Case(val status: ListStatus?, val total: Double?, val expected: ListStatus)
        val cases =
            listOf(
                Case(ListStatus.Reading, 4.5, ListStatus.Completed),
                Case(ListStatus.Reading, 4.4, ListStatus.Completed),
                Case(ListStatus.Reading, 4.6, ListStatus.Reading),
                Case(ListStatus.Reading, null, ListStatus.Reading),
                Case(ListStatus.Rereading, 4.5, ListStatus.Rereading),
                Case(ListStatus.Planning, 4.5, ListStatus.Completed),
                Case(null, 4.5, ListStatus.Completed),
            )
        for ((index, case) in cases.withIndex()) {
            val ref = fake.add("t$index", "Title $index")
            backend.totals[ref] = case.total
            if (case.status != null) fake.file(ref, case.status, progress = 4.0)
        }
        library.sync()
        for ((index, case) in cases.withIndex()) {
            val ref = MediaRef(BackendId.MangaBaka, "t$index")
            library.queueProgress(ref, 4.5, store.generation)
            assertEquals("case $index", case.expected, fake.entry(ref)?.status)
            assertEquals("cached case $index", case.expected, library.entry(ref).first()?.status)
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
            if (status == ListStatus.Completed) {
                store.write { readerQueries.putOutbox("MangaBaka", ref.id, 4.5, 0) }
                library.flushProgress()
            } else library.queueProgress(ref, 4.5, store.generation)
            val expected =
                when (status) {
                    ListStatus.Completed -> ListStatus.Completed
                    ListStatus.Rereading -> ListStatus.Rereading
                    else -> ListStatus.Reading
                }
            val remote = fake.entry(ref)!!
            val local = library.entry(ref).first()!!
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
        backend.entryFailure = IOException("Offline")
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
        assertEquals(ListStatus.Planning, library.entry(ref).first()?.status)
        assertEquals(4.0, library.entry(ref).first()?.progress)
    }

    private fun queued(ref: MediaRef) = store.read {
        readerQueries.outbox(ref.backend.name, ref.id).executeAsOneOrNull()
    }

    @Test
    fun `unread counts react to queued progress while keeping unknown chapters unread`() = runTest {
        val ref = fake.add("1", "Title")
        fake.file(ref, ListStatus.Planning)
        library.sync()
        store.write {
            libraryEntryQueries.upsert("MangaBaka", "1", "Planning", 4.0, null, 0)
            bindingQueries.put("MangaBaka", "1", 7, "/m", "Title")
            chapterQueries.list(7, "/m")
            listOf(4.6, 4.5, 4.0, -1.0).forEachIndexed { index, number ->
                chapterQueries.put(7, "/m", index.toLong(), "/c$index", "Chapter", null, number, 0)
            }
        }
        val seen = mutableListOf<Map<MediaRef, Int>>()
        val watching =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                library.unread.collect { seen += it }
            }
        assertEquals(mapOf(ref to 3), seen.last())
        store.write { readerQueries.putOutbox("MangaBaka", "1", 4.5, 9) }
        assertEquals(mapOf(ref to 2), seen.last())
        store.write { libraryEntryQueries.upsert("MangaBaka", "1", "Reading", 4.6, null, 0) }
        assertEquals(mapOf(ref to 1), seen.last())
        watching.cancel()
    }

    @Test
    fun `effective progress watches the larger stored or queued value without inventing an entry`() =
        runTest {
            val ref = MediaRef(BackendId.MangaBaka, "1")
            val seen = mutableListOf<Double>()
            val watching =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    library.effectiveProgress(ref).collect { seen += it }
                }
            store.write { readerQueries.putOutbox("MangaBaka", "1", 4.5, 9) }
            assertEquals(4.5, seen.last(), 0.0)
            assertNull(library.entry(ref).first())

            store.write { libraryEntryQueries.upsert("MangaBaka", "1", "Planning", 5.0, 3.5, 10) }
            assertEquals(5.0, seen.last(), 0.0)
            store.write { libraryEntryQueries.upsert("MangaBaka", "1", "Planning", 4.0, 3.5, 11) }
            assertEquals(4.5, seen.last(), 0.0)
            store.write { readerQueries.clearOutbox() }
            assertEquals(4.0, seen.last(), 0.0)
            val survivor = MediaRef(BackendId.MangaBaka, "2")
            store.write {
                libraryEntryQueries.upsert("MangaBaka", "2", "Reading", 6.0, null, 12)
                replaceMedia(ref, survivor)
            }
            assertEquals(6.0, seen.last(), 0.0)
            store.write { readerQueries.putOutbox("MangaBaka", "2", 6.5, 13) }
            assertEquals(6.5, seen.last(), 0.0)
            assertEquals(0.0, seen.first(), 0.0)
            watching.cancel()
        }
}

private class ProgressBackend(private val inner: FakeBackend) : Backend by inner {
    var entryFailure: IOException? = null
    var progressAck: CompletableDeferred<Unit>? = null
    var mediaReply: CompletableDeferred<Unit>? = null
    val totals = mutableMapOf<MediaRef, Double?>()
    val failures = mutableMapOf<MediaRef, String>()

    override suspend fun entry(ref: MediaRef): ListEntry? {
        val entry = inner.entry(ref)
        entryFailure?.let { throw it }
        if (failures[ref] == "entry") throw IOException("Entry unavailable")
        return entry
    }

    override suspend fun media(refs: List<MediaRef>): List<Media> {
        val media = inner.media(refs)
        if (refs.any { failures[it] == "media" }) throw IOException("Media unavailable")
        mediaReply?.await()
        return media
    }

    override suspend fun updateEntry(
        ref: MediaRef,
        status: ListStatus?,
        progress: Double?,
        score: Double?,
    ) {
        if (failures[ref] == "updateEntry") throw IOException("Update unavailable")
        inner.updateEntry(ref, status, progress, score)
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
    }

    override suspend fun details(ref: MediaRef): MediaDetails {
        val details = inner.details(ref)
        if (failures[ref] == "details") throw IOException("Details unavailable")
        return details.copy(chapters = totals[ref])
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
        KomaDatabase(driver).readerQueries.putOutbox("MangaBaka", "1", 4.5, 0)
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
