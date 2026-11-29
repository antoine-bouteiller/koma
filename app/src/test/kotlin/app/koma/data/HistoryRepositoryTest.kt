package app.koma.data

import androidx.paging.testing.asSnapshot
import app.koma.data.mangabaka.MangaBakaBackend
import app.koma.testing.BATCH
import app.koma.testing.EVENTS
import app.koma.testing.FakeBackend
import app.koma.testing.FakeBrowser
import app.koma.testing.FakeNetwork
import app.koma.testing.MemorySecretStore
import app.koma.testing.RECENT_EVENTS
import app.koma.testing.batch
import app.koma.testing.event
import app.koma.testing.events
import app.koma.testing.series
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class HistoryRepositoryTest {
    @get:Rule val network = FakeNetwork()
    private val backend =
        MangaBakaBackend(
            httpClient().newBuilder().addInterceptor(network).build(),
            MemorySecretStore().apply {
                set("mangabaka.session", """{"accessToken":"access","refreshToken":"refresh"}""")
            },
            FakeBrowser(),
            Clock.systemUTC(),
        )
    private val store = memoryStore()
    private val history = history(backend)

    private fun history(backend: Backend) =
        HistoryRepository(
            store,
            backend,
            MediaRepository(store, backend),
            { ZoneOffset.UTC },
            Dispatchers.Unconfined,
        )

    @Test
    fun `the first sync stops at the first page holding a read`() = runTest {
        network.answer(BATCH, 200, batch(series(1, "Berserk")))
        network.answer(
            RECENT_EVENTS,
            200,
            events(50, "p2", true, event(1, 1, 12, 10, "2026-01-01T10:00:00Z")),
        )
        network.answer(
            "$RECENT_EVENTS&cursor=p2",
            200,
            events(50, "p3", true, event(2, 1, 10, 11, "2026-01-01T09:00:00Z")),
        )
        network.answer("$RECENT_EVENTS&cursor=p3", 200, events(50, "end", false))
        history.syncNewer()
        assertEquals(listOf(RECENT_EVENTS, "$RECENT_EVENTS&cursor=p2"), network.requested(EVENTS))
        assertEquals("p3", store.meta("history_cursor"))
        assertEquals(
            "2",
            store.read { historyRowQueries.page(backend.id.name, 50, 0).executeAsOne().run_id },
        )
    }

    @Test
    fun `a newer walk resumes its failed page and does not reingest opaque ids at since`() =
        runTest {
            val fake = FakeBackend()
            val ref = fake.add("berserk", "Berserk")
            val other = fake.add("vagabond", "Vagabond")
            val since = Instant.parse("2026-01-01T10:00:00Z").toEpochMilli()
            val head = ReadEvent("old-head", ref, since, 4.0, 5.0)
            val hiddenMember = ReadEvent("old-member", ref, since, 3.0, 4.0)
            val tail = ReadEvent("old-tail", ref, since - 1, 2.0, 3.0)
            val newest = ReadEvent("new-head", ref, since + 1, 6.0, 7.0)
            val unseenTie = ReadEvent("00-new", other, since, 0.0, 1.0)
            var failing = true
            val requests = mutableListOf<Pair<String?, Long?>>()
            val scripted =
                object : Backend by fake {
                    override suspend fun readEvents(
                        cursor: String?,
                        since: Long?,
                        limit: Int,
                    ): CursorPage<ReadEvent> {
                        requests += cursor to since
                        return when {
                            since == null ->
                                CursorPage(listOf(head, hiddenMember, tail), "end", false)
                            cursor == null -> CursorPage(listOf(newest), "p2", true)
                            failing -> throw IOException("offline")
                            else -> CursorPage(listOf(head, unseenTie, hiddenMember), "end", false)
                        }
                    }
                }

            history(scripted).syncNewer()
            val failed = runCatching { history(scripted).syncNewer() }
            assertTrue(failed.exceptionOrNull() is IOException)
            val first = history(scripted).history().asSnapshot().first()
            assertEquals("new-head", first.id)

            failing = false
            history(scripted).syncNewer()
            assertEquals(
                listOf(null to null, null to since, "p2" to since, "p2" to since),
                requests,
            )
            val runs = history(scripted).history().asSnapshot().associateBy { it.id }
            assertEquals(setOf("new-head", "00-new", "old-head"), runs.keys)
            assertEquals(6.0, runs.getValue("new-head").from)
            assertEquals(2.0, runs.getValue("old-head").from)
        }

    @Test
    fun `a refresh that fails after a nonread page leaves the prior history intact`() = runTest {
        network.answer(BATCH, 200, batch(series(1, "Berserk")))
        network.answer(
            RECENT_EVENTS,
            200,
            events(50, "end", false, event(1, 1, 10, 11, "2026-01-01T10:00:00Z")),
        )
        history.syncNewer()

        val next = "$RECENT_EVENTS&cursor=nonread"
        network.answer(
            RECENT_EVENTS,
            200,
            events(50, "nonread", true, event(2, 1, 11, 10, "2026-01-01T11:00:00Z")),
        )
        network.answer(next, 500, "{}")
        val failed = runCatching { history.history().asSnapshot { refresh() } }
        assertTrue(failed.exceptionOrNull() is IOException)
        assertEquals("end", store.meta("history_cursor"))
        assertEquals(listOf("1"), history.history().asSnapshot().map { it.id })

        network.answer(next, 200, events(50, "empty", false))
        assertTrue(history.history().asSnapshot { refresh() }.isEmpty())
        assertEquals("empty", store.meta("history_cursor"))
        assertEquals(
            Instant.parse("2026-01-01T10:00:00Z").toEpochMilli(),
            store.read { titleActivityQueries.one(backend.id.name, "1").executeAsOne().read_at },
        )
    }

    @Test
    fun `a newer sync swaps only local runs covered by its backend reads`() = runTest {
        val fake = FakeBackend()
        val ref = fake.add("berserk", "Berserk")
        val name = ref.backend.name
        val history = history(fake)
        val at = Instant.parse("2026-01-01T10:00:00Z").toEpochMilli()
        val day = 86_400_000L
        fake.reads += ReadEvent("not-read", ref, at - 1, 4.0, 4.0)
        history.syncNewer()
        MediaRepository(store, fake).cache(listOf(ref))
        store.write {
            historyRowQueries.put(
                name,
                "local:berserk:2026-01-01",
                ref.id,
                "2026-01-01",
                at,
                at,
                4.0,
                4.5,
                1,
            )
            historyRowQueries.put(
                name,
                "local:berserk:2026-01-02",
                ref.id,
                "2026-01-02",
                at + day,
                at + day,
                4.5,
                5.0,
                1,
            )
            titleActivityQueries.ensure(name, ref.id)
            titleActivityQueries.raiseRead(at + day, name, ref.id)
        }

        fake.reads.add(0, ReadEvent("confirmed", ref, at, 4.0, 4.5))
        history.syncNewer()
        val runs = history.history().asSnapshot()
        assertEquals(listOf("local:berserk:2026-01-02", "confirmed"), runs.map { it.id })
        assertEquals(listOf(true, false), runs.map { it.local })
        assertEquals(
            at + day,
            store.read { titleActivityQueries.one(name, ref.id).executeAsOne().read_at },
        )
    }

    @Test
    fun `opening local history makes no request and a pull keeps only queued progress`() = runTest {
        val fake = FakeBackend()
        val queued = fake.add("berserk", "Berserk")
        val finished = fake.add("vagabond", "Vagabond")
        val name = fake.id.name
        val at = Instant.parse("2026-01-01T10:00:00Z").toEpochMilli()
        val day = "2026-01-01"
        MediaRepository(store, fake).cache(listOf(queued, finished))
        store.write {
            historyRowQueries.put(name, "local:berserk:$day", queued.id, day, at, at, 4.0, 5.0, 1)
            historyRowQueries.put(
                name,
                "local:vagabond:$day",
                finished.id,
                day,
                at,
                at,
                1.0,
                2.0,
                1,
            )
            pendingWriteQueries.put(name, queued.id, null, 5.0, null, 1, at)
            pendingWriteQueries.put(name, finished.id, "Paused", null, null, 1, at)
        }

        val history = history(fake)
        assertEquals(
            setOf(queued, finished),
            history.history().asSnapshot().map { it.media.ref }.toSet(),
        )
        assertTrue(fake.calls.isEmpty())

        assertEquals(
            listOf(queued),
            history.history().asSnapshot { refresh() }.map { it.media.ref },
        )
        assertEquals(listOf("readEvents(null, null)"), fake.calls)
    }

    @Test
    fun `only raised chapter progress is a read`() {
        assertTrue(isRead(4.0, 4.5))
        assertTrue(isRead(null, 1.0))
        assertFalse(isRead(12.0, 10.0))
        assertFalse(isRead(3.0, 3.0))
        assertFalse(isRead(3.0, null))
    }
}
