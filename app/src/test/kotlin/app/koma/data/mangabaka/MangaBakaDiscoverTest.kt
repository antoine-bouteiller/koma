package app.koma.data.mangabaka

import app.koma.data.BackendId
import app.koma.data.Feed
import app.koma.data.Filters
import app.koma.data.HttpException
import app.koma.data.Kind
import app.koma.data.Media
import app.koma.data.MediaRef
import app.koma.data.Paged
import app.koma.data.SignedOutException
import app.koma.data.httpClient
import app.koma.testing.BATCH
import app.koma.testing.FakeBrowser
import app.koma.testing.FakeNetwork
import app.koma.testing.MemorySecretStore
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

private const val SEARCH_PATH = "/v2/series/search"
private const val SEARCH = "https://api.mangabaka.org$SEARCH_PATH"
private const val RECOMMENDATIONS = "https://api.mangabaka.org/v1/my/series/recommendations"

private fun searchReply(
    vararg data: String,
    page: Int = 1,
    count: Int = data.size,
    next: Int? = null,
) =
    """{"status":200,"pagination":{"count":$count,"page":$page,"limit":20,"next":${next?.let { "\"$SEARCH?page=$it\"" } ?: "null"},"previous":${if (page > 1) "\"$SEARCH?page=${page - 1}\"" else "null"}},"data":[${data.joinToString(",")}]}"""

private fun recommendations(
    vararg ids: Int,
    next: String? = null,
    coldStart: Boolean = false,
    stale: Boolean = false,
) =
    """{"status":200,"pagination":{"count":${ids.size},"page":1,"limit":20,"next":${next?.let { "\"$it\"" } ?: "null"},"previous":null},"cold_start":$coldStart,"profile_stale":$stale,"results":[${ids.joinToString(",") { """{"id":$it,"media_type":"manhwa","score":0.9}""" }}]}"""

private fun rated(id: Int, rating: Int) =
    """{"id":$id,"type":"manhwa","titles":[{"language":"en","traits":[],"title":"Title $id","is_primary":true}],"cover":{"x350":"https://cdn.mangabaka.dev/$id.jpg"},"rating":$rating}"""

private fun batchReply(vararg series: String) =
    """{"status":200,"data":[${series.joinToString(",")}]}"""

@RunWith(RobolectricTestRunner::class)
class MangaBakaDiscoverTest {
    @get:Rule val network = FakeNetwork()
    private val retryAfter = HashMap<String, String>()
    private val backend =
        MangaBakaBackend(
            httpClient()
                .newBuilder()
                .addInterceptor(
                    Interceptor { chain ->
                        val response = chain.proceed(chain.request())
                        val wait = retryAfter[chain.request().url.encodedPath]
                        if (response.code == 429 && wait != null)
                            response.newBuilder().header("Retry-After", wait).build()
                        else response
                    }
                )
                .addInterceptor(network)
                .build(),
            MemorySecretStore().apply {
                set("mangabaka.session", """{"accessToken":"access","refreshToken":"refresh"}""")
            },
            FakeBrowser(),
            Clock.fixed(Instant.parse("2026-01-01T12:00:00Z"), ZoneOffset.UTC),
        )

    private fun ref(id: Int) = MediaRef(BackendId.MangaBaka, id.toString())

    private fun query(url: String, name: String) = url.toHttpUrl().queryParameterValues(name)

    @Test
    fun `search maps compact cards in response order without credentials`() = runTest {
        network.answer(
            SEARCH,
            200,
            searchReply(
                """{
                    "id":9,"state":"active","merged_with":null,"type":"manhwa","rating":83.5,
                    "content_rating":"safe","titles":[
                        {"language":"ko","title":"솔로","is_primary":true},
                        {"language":"en","title":"Alias","is_primary":false},
                        {"language":"en","title":"Solo","is_primary":true}
                    ],"cover":{"x350":"https://cdn.example/9-350.jpg",
                              "x250":"https://cdn.example/9-250.jpg","raw":"https://cdn.example/9.jpg"}
                }""",
                """{
                    "id":4,"state":"active","type":"manga","rating":null,"content_rating":"erotica",
                    "titles":[{"language":"en","title":"Alias","is_primary":false},
                              {"language":"ja","title":"原題","is_primary":true}],
                    "cover":{"x350":null,"x250":null,"raw":null}
                }""",
                """{"id":3,"state":"active","type":"manhua","titles":null,"cover":null}""",
                """{"id":2,"state":"active","type":"manga"}""",
                count = 40,
                next = 2,
            ),
        )
        val text = "솔로 & Solo+?"
        assertEquals(
            Paged(
                listOf(
                    Media(
                        ref(9),
                        "Solo",
                        "https://cdn.example/9-350.jpg",
                        Kind.Manhwa,
                        4.2,
                        false,
                        false,
                    ),
                    Media(ref(4), "原題", "", Kind.Manga, null, true, false),
                    Media(ref(3), "", "", Kind.Manhua, null, false, false),
                    Media(ref(2), "", "", Kind.Manga, null, false, false),
                ),
                hasNext = true,
            ),
            backend.search(text, Filters(), 1),
        )
        val request = network.requests.single()
        assertEquals(listOf(text), query(request.url, "q"))
        assertTrue(query(request.url, "sort_by").isEmpty())
        assertTrue(query(request.url, "schema").isEmpty())
        assertNull(request.headers["Authorization"])
        assertNull(request.headers["x-api-key"])
    }

    @Test
    fun `an empty search is an empty last page`() = runTest {
        network.answer(SEARCH, 200, searchReply())
        assertEquals(Paged(emptyList<Media>(), false), backend.search("nothing", Filters(), 1))
    }

    @Test
    fun `merged and deleted series are not cards and do not terminate paging`() = runTest {
        network.answer(
            SEARCH,
            200,
            searchReply(
                """{"id":245,"state":"merged","merged_with":234}""",
                """{"id":7,"state":"deleted"}""",
                count = 21,
                next = 2,
            ),
        )
        assertEquals(Paged(emptyList<Media>(), true), backend.search("series", Filters(), 1))

        network.answer(SEARCH, 200, searchReply(rated(234, 84), page = 2, count = 21))
        val page = backend.search("series", Filters(), 2)
        assertEquals(listOf(ref(234)), page.items.map { it.ref })
        assertEquals(false, page.hasNext)
        assertEquals(listOf("1", "2"), network.requests.map { query(it.url, "page").single() })
    }

    @Test
    fun `a public feed stops at the server's result window even when total count is larger`() =
        runTest {
            network.answer(
                SEARCH,
                200,
                searchReply(
                    *(1..20).map { rated(it, 84) }.toTypedArray(),
                    page = 600,
                    count = 147_793,
                ),
            )
            val page = backend.discover(Feed.Top, Filters(), 600)!!
            assertEquals(20, page.items.size)
            assertEquals(false, page.hasNext)
        }

    @Test
    fun `a failed or unreadable search throws an IOException`() = runTest {
        network.answer(SEARCH, 500, "oops")
        try {
            backend.search("a", Filters(), 1)
            fail()
        } catch (e: HttpException) {
            assertEquals(500, e.status)
        }
        network.answer(SEARCH, 200, """{"status":200,"data":"nope"}""")
        try {
            backend.search("a", Filters(), 1)
            fail()
        } catch (_: IOException) {}
    }

    @Test
    fun `each public feed sorts by its own key`() = runTest {
        network.answer(SEARCH, 200, searchReply(rated(1, 84)))
        for (feed in listOf(Feed.Trending, Feed.Top, Feed.Popular)) {
            assertEquals(1, backend.discover(feed, Filters(), 1)!!.items.size)
        }
        assertEquals(
            listOf("trending_7d", "score_desc", "popularity_desc"),
            network.requests.map { query(it.url, "sort_by").single() },
        )
        for (request in network.requests) {
            assertTrue(query(request.url, "schema").isEmpty())
            assertNull(request.headers["Authorization"])
            assertNull(request.headers["x-api-key"])
        }
    }

    @Test
    fun `page requests carry the page, limit and every filter`() = runTest {
        network.answer(SEARCH, 200, searchReply())
        network.answer(RECOMMENDATIONS, 200, recommendations())
        val filters = Filters(setOf(Kind.Manhwa, Kind.Manga), adult = false)
        backend.search("q", filters, 3)
        backend.discover(Feed.Top, filters, 2)
        backend.discover(Feed.ForMe, filters, 2)
        val search = network.requests[0].url
        assertEquals(listOf("3"), query(search, "page"))
        val feed = network.requests[1].url
        assertEquals(listOf("2"), query(feed, "page"))
        val forMe = network.requests[2].url
        assertEquals(listOf("2"), query(forMe, "page"))
        for (url in listOf(search, feed, forMe)) {
            assertEquals(listOf("20"), query(url, "limit"))
            assertEquals(listOf("novel"), query(url, "type_not"))
            assertEquals(setOf("manhwa", "manga"), query(url, "type").toSet())
            assertEquals(
                listOf("erotica", "pornographic"),
                query(url, "not_content_rating"),
            )
        }
    }

    @Test
    fun `adult titles are not filtered out by default and every kind is allowed`() = runTest {
        network.answer(SEARCH, 200, searchReply())
        backend.discover(Feed.Trending, Filters(), 1)
        val url = network.requests.single().url
        assertTrue(query(url, "not_content_rating").isEmpty())
        assertTrue(query(url, "type").isEmpty())
    }

    @Test
    fun `for me returns recommendations with catalog ratings in recommendation order`() = runTest {
        network.answer(
            RECOMMENDATIONS,
            200,
            recommendations(
                32,
                71,
                next = "https://api.mangabaka.org/v1/my/series/recommendations?page=2",
                stale = true,
            ),
        )
        network.answer(BATCH, 200, batchReply(rated(71, 84), rated(32, 66)))
        val page = backend.discover(Feed.ForMe, Filters(setOf(Kind.Manhwa)), 1)!!
        assertEquals(listOf(ref(32), ref(71)), page.items.map { it.ref })
        assertEquals(listOf(3.3, 4.2), page.items.map { it.score })
        assertTrue(page.hasNext)
        val forMe = network.requests.first { it.url.startsWith(RECOMMENDATIONS) }
        assertEquals("Bearer access", forMe.headers["Authorization"])
        assertEquals(listOf("1"), query(forMe.url, "page"))
        assertEquals(listOf("manhwa"), query(forMe.url, "type"))
        assertEquals(listOf("novel"), query(forMe.url, "type_not"))
        val lookup = network.requests.first { it.url.startsWith(BATCH) }
        assertNull(lookup.headers["Authorization"])
    }

    @Test
    fun `a recommendation reply received after sign-out does not start its catalog lookup`() =
        runTest {
            val issuer = "https://mangabaka.org/auth"
            network.answer(
                "$issuer/.well-known/openid-configuration",
                200,
                """{"issuer":"$issuer","authorization_endpoint":"$issuer/authorize","token_endpoint":"$issuer/token"}""",
            )
            network.answer(RECOMMENDATIONS, 200, recommendations(32))
            network.answer(BATCH, 200, batchReply(rated(32, 66)))
            network.whileInFlight = { request ->
                if (request.url.startsWith(RECOMMENDATIONS)) runBlocking { backend.signOut() }
            }

            try {
                backend.discover(Feed.ForMe, Filters(), 1)
                fail("The originating session ended.")
            } catch (_: SignedOutException) {}
            assertTrue(network.requested(BATCH).isEmpty())
        }

    @Test
    fun `for me omits a recommendation the batch does not return`() = runTest {
        network.answer(RECOMMENDATIONS, 200, recommendations(5, 32))
        network.answer(BATCH, 200, batchReply(rated(32, 66)))
        val page = backend.discover(Feed.ForMe, Filters(), 1)!!
        assertEquals(listOf(ref(32)), page.items.map { it.ref })
        assertEquals(false, page.hasNext)
    }

    @Test
    fun `a cold start for me reply is an empty feed without a lookup`() = runTest {
        network.answer(
            RECOMMENDATIONS,
            200,
            recommendations(32, 71, next = "https://api.mangabaka.org/x", coldStart = true),
        )
        assertEquals(Paged(emptyList<Media>(), false), backend.discover(Feed.ForMe, Filters(), 1))
        assertTrue(network.requested(BATCH).isEmpty())
    }

    @Test
    fun `a rate limited public request is retried once after its Retry-After`() = runTest {
        retryAfter[SEARCH_PATH] = "7"
        network.answer(SEARCH, 429, "slow down")
        network.whileInFlight = {
            if (network.requests.size == 2) {
                network.answer(SEARCH, 200, searchReply(rated(1, 84), page = 2))
            }
        }
        val page = backend.search("a", Filters(setOf(Kind.Manhwa), adult = false), 2)
        assertEquals(listOf(ref(1)), page.items.map { it.ref })
        assertEquals(2, network.requests.size)
        assertEquals(network.requests.first(), network.requests.last())
        assertEquals(7_000, currentTime)
    }

    @Test
    fun `a rate limited public request waits until an HTTP-date Retry-After`() = runTest {
        retryAfter[SEARCH_PATH] = "Thu, 1 Jan 2026 12:00:05 GMT"
        network.answer(SEARCH, 429, "slow down")
        network.whileInFlight = {
            if (network.requests.size == 2) network.answer(SEARCH, 200, searchReply())
        }
        assertEquals(Paged(emptyList<Media>(), false), backend.search("a", Filters(), 1))
        assertEquals(2, network.requests.size)
        assertEquals(5_000, currentTime)
    }

    @Test
    fun `a rate limited public request without Retry-After fails at once`() = runTest {
        network.answer(SEARCH, 429, "slow down")
        try {
            backend.discover(Feed.Top, Filters(), 1)
            fail()
        } catch (e: HttpException) {
            assertEquals(429, e.status)
        }
        assertEquals(1, network.requests.size)
        assertEquals(0, currentTime)
    }

    @Test
    fun `a request limited twice fails after one retry`() = runTest {
        retryAfter[SEARCH_PATH] = "2"
        network.answer(SEARCH, 429, "slow down")
        try {
            backend.search("a", Filters(), 1)
            fail()
        } catch (e: HttpException) {
            assertEquals(429, e.status)
        }
        assertEquals(2, network.requests.size)
        assertEquals(2_000, currentTime)
    }

    @Test
    fun `a rate limited for me request is retried after its Retry-After`() = runTest {
        retryAfter["/v1/my/series/recommendations"] = "3"
        network.answer(RECOMMENDATIONS, 429, "slow down")
        network.answer(BATCH, 200, batchReply(rated(32, 66)))
        network.whileInFlight = {
            if (network.requested(RECOMMENDATIONS).size == 2) {
                network.answer(RECOMMENDATIONS, 200, recommendations(32))
            }
        }
        assertEquals(
            listOf(ref(32)),
            backend.discover(Feed.ForMe, Filters(), 1)!!.items.map { it.ref },
        )
        assertEquals(3_000, currentTime)
    }
}
