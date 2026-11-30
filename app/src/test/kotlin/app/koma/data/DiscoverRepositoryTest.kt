package app.koma.data

import androidx.paging.PagingData
import androidx.paging.testing.asSnapshot
import app.cash.sqldelight.db.QueryResult
import app.koma.testing.FakeBackend
import app.koma.testing.MemoryPreferenceStore
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DiscoverRepositoryTest {
    private var now = 1_000_000L
    private val clock =
        object : Clock() {
            override fun instant(): Instant = Instant.ofEpochMilli(now)

            override fun getZone() = ZoneOffset.UTC

            override fun withZone(zone: java.time.ZoneId?): Clock = this
        }
    private val fake = FakeBackend()
    private val driver = memoryDriver()
    private val store = Store(KomaDatabase(driver), Dispatchers.Unconfined)
    private val preferences = MemoryPreferenceStore()
    private val discover = repository()
    private var offline = false

    @After fun closeStore() = driver.close()

    private fun repository() =
        DiscoverRepository(
            store,
            object : Backend by fake {
                override suspend fun discover(feed: Feed, filters: Filters, page: Int) =
                    if (offline) throw IOException("Offline.")
                    else fake.discover(feed, filters, page)
            },
            preferences,
            clock,
            Dispatchers.Unconfined,
        )

    private fun title(id: String) =
        Media(
            MediaRef(BackendId.MangaBaka, id),
            "Title $id",
            "cover/$id",
            Kind.Manhwa,
            4.2,
            false,
            false,
        )

    private fun paged(vararg ids: String, hasNext: Boolean = false) =
        Paged(ids.map(::title), hasNext)

    private fun discoverCalls() = fake.calls.filter { it.startsWith("discover(") }

    @Test
    fun `a public page is reused until it is fifteen minutes old, then fetched again`() = runTest {
        fake.onDiscover = { _, _, _ -> paged("a") }

        discover.preview(Feed.Top, null)
        now += 15 * 60_000 - 1
        discover.preview(Feed.Top, null)
        assertEquals(1, discoverCalls().size)

        now += 1
        discover.preview(Feed.Top, null)
        assertEquals(2, discoverCalls().size)
    }

    @Test
    fun `an old page answers when the refresh fails, and a failure with nothing cached throws`() =
        runTest {
            fake.onDiscover = { _, _, _ -> paged("a", hasNext = true) }
            discover.preview(Feed.Top, null)
            now += 60 * 60_000
            offline = true

            assertEquals(Paged(listOf(title("a")), true), discover.preview(Feed.Top, null))
            try {
                discover.preview(Feed.Popular, null)
                fail("Nothing was cached for Popular.")
            } catch (_: IOException) {}
        }

    @Test
    fun `a cached preview answers only the same feed kinds and adult setting`() = runTest {
        fake.onDiscover = { feed, _, page -> paged("${feed.name}$page") }
        discover.preview(Feed.Top, setOf(Kind.Manga, Kind.Manhwa))
        discover.preview(Feed.Top, setOf(Kind.Manhwa, Kind.Manga))
        assertEquals(1, discoverCalls().size)

        discover.preview(Feed.Popular, setOf(Kind.Manga, Kind.Manhwa))
        discover.preview(Feed.Top, setOf(Kind.Manga))
        discover.preview(Feed.Top, null)
        assertEquals(1 + 3, discoverCalls().size)

        discover.setHideAdult(false)
        discover.preview(Feed.Top, setOf(Kind.Manga, Kind.Manhwa))
        assertEquals(1 + 3 + 1, discoverCalls().size)
        assertEquals(
            "discover(Top, [Manga, Manhwa], adult=true, 1)",
            discoverCalls().last(),
        )
    }

    @Test
    fun `hide adult is on by default, filters every request and survives a restart`() = runTest {
        fake.onDiscover = { _, _, _ -> paged("a") }
        fake.onSearch = { _, _, _ -> paged("s") }
        assertTrue(discover.hideAdult.value)

        discover.preview(Feed.Trending, null)
        discover.feed(Feed.Top, null).asSnapshot()
        discover.search("berserk", null).asSnapshot()
        assertTrue(fake.calls.filter { "adult=" in it }.all { "adult=false" in it })
        assertEquals(3, fake.calls.count { "adult=false" in it })

        discover.setHideAdult(false)
        assertEquals(false, repository().hideAdult.value)
        assertEquals(false, discover.hideAdult.value)
        discover.preview(Feed.Trending, null)
        assertEquals("discover(Trending, null, adult=true, 1)", discoverCalls().last())
    }

    @Test
    fun `for me and search pages are never stored`() = runTest {
        fake.onDiscover = { _, _, _ -> paged("a") }
        fake.onSearch = { _, _, _ -> paged("s") }

        discover.preview(Feed.ForMe, null)
        discover.search("berserk", null).asSnapshot()
        discover.feed(Feed.ForMe, null).asSnapshot()
        discover.preview(Feed.ForMe, null)
        discover.search("berserk", null).asSnapshot()
        assertEquals(3, discoverCalls().size)
        assertEquals(2, fake.calls.count { it.startsWith("search(") })
        val cached =
            driver
                .executeQuery(
                    null,
                    "SELECT count(*) FROM cache",
                    { cursor ->
                        cursor.next()
                        QueryResult.Value(cursor.getLong(0))
                    },
                    0,
                )
                .value
        assertEquals(0L, cached)

        // A restart while offline finds nothing to restore.
        offline = true
        try {
            repository().preview(Feed.ForMe, null)
            fail("For Me must not come from disk.")
        } catch (_: IOException) {}
    }

    @Test
    fun `an unsupported or empty for me reply hides the row`() = runTest {
        fake.onDiscover = { _, _, _ -> null }
        assertNull(discover.preview(Feed.ForMe, null))
        assertNull(discover.preview(Feed.Top, null))

        fake.onDiscover = { _, _, _ -> paged() }
        assertNull(discover.preview(Feed.ForMe, null))
    }

    @Test
    fun `signing out while for me is in flight drops the late reply`() = runTest {
        fake.onDiscover = { _, _, _ -> paged("a") }
        val release = fake.hold("discover")
        val late = async(start = CoroutineStart.UNDISPATCHED) { discover.preview(Feed.ForMe, null) }

        store.clearUserData()
        fake.signOut()
        release.complete(Unit)

        assertNull(late.await())
        assertNull(discover.preview(Feed.ForMe, null))
        assertEquals(1, discoverCalls().size)
        assertEquals(emptyList<DiscoverItem>(), discover.feed(Feed.ForMe, null).asSnapshot())
        assertEquals(1, discoverCalls().size)
    }

    @Test
    fun `a for me reply that fails or lands after the session ended is not an error`() = runTest {
        fake.onDiscover = { _, _, _ -> throw IOException("Unreachable.") }
        val release = fake.hold("discover")
        val late = async(start = CoroutineStart.UNDISPATCHED) { discover.preview(Feed.ForMe, null) }

        fake.signOut()
        release.complete(Unit)

        assertNull(late.await())
    }

    @Test
    fun `a feed starts at page one, loads the next page while there is one and no other`() =
        runTest {
            fake.onDiscover = { _, _, page ->
                when (page) {
                    1 -> paged("a", "b", hasNext = true)
                    else -> paged("c")
                }
            }

            val loaded = discover.feed(Feed.Top, setOf(Kind.Manhwa)).asSnapshot { scrollTo(2) }

            assertEquals(listOf("a", "b", "c"), loaded.map { it.media.ref.id })
            assertEquals(
                listOf(
                    "discover(Top, [Manhwa], adult=false, 1)",
                    "discover(Top, [Manhwa], adult=false, 2)",
                ),
                discoverCalls(),
            )
        }

    @Test
    fun `an open for me list drops loaded titles when the session ends`() = runTest {
        fake.onDiscover = { _, _, _ -> paged("recommendation") }
        val pages = mutableListOf<PagingData<DiscoverItem>>()
        backgroundScope.launch { discover.feed(Feed.ForMe, null).collect { pages += it } }
        runCurrent()
        assertEquals(
            listOf(title("recommendation")),
            flowOf(pages.last()).asSnapshot().map(DiscoverItem::media),
        )

        store.clearUserData()
        fake.signOut()
        runCurrent()
        assertEquals(2, pages.size)
        assertEquals(emptyList<DiscoverItem>(), flowOf(pages.last()).asSnapshot())
        assertEquals(1, discoverCalls().size)
    }

    @Test
    fun `previews and paging send blocking backend reads to the repository dispatcher`() = runTest {
        var catalogThread: Thread? = null
        Executors.newSingleThreadExecutor { Thread(it).also { catalogThread = it } }
            .asCoroutineDispatcher()
            .use { work ->
                fun recordThread() =
                    paged(if (Thread.currentThread() == catalogThread) "catalog-work" else "caller")
                fake.onDiscover = { _, _, _ -> recordThread() }
                fake.onSearch = { _, _, _ -> recordThread() }
                val repository = DiscoverRepository(store, fake, preferences, clock, work)
                assertEquals(
                    listOf(title("catalog-work")),
                    repository.preview(Feed.ForMe, null)?.items,
                )
                assertEquals(
                    listOf(title("catalog-work")),
                    repository.feed(Feed.Top, null).asSnapshot().map(DiscoverItem::media),
                )
                assertEquals(
                    listOf(title("catalog-work")),
                    repository.search("title", null).asSnapshot().map(DiscoverItem::media),
                )
            }
    }

    @Test
    fun `a long scroll keeps bounded memory and reloads a dropped page from its previous key`() =
        runTest {
            val titles = 20
            fake.onDiscover = { _, _, page ->
                Paged(List(titles) { title("p$page-$it") }, hasNext = page < 12)
            }

            val loaded =
                discover.feed(Feed.Popular, null).asSnapshot {
                    scrollTo(12 * titles - 1)
                    repeat(12) { scrollTo(0) }
                }

            assertEquals("p1-0", loaded.first().media.ref.id)
            assertTrue("${loaded.size} items held", loaded.size <= 120)
        }

    @Test
    fun `searching sends the query, kinds and adult setting to the backend, page by page`() =
        runTest {
            fake.onSearch = { _, _, page ->
                if (page == 1) paged("a", hasNext = true) else paged("b")
            }

            val loaded = discover.search("berserk", setOf(Kind.Manga)).asSnapshot { scrollTo(1) }

            assertEquals(listOf("a", "b"), loaded.map { it.media.ref.id })
            assertEquals(
                listOf(
                    "search(berserk, [Manga], adult=false, 1)",
                    "search(berserk, [Manga], adult=false, 2)",
                ),
                fake.calls.filter { it.startsWith("search(") },
            )
        }
}
