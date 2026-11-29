package app.koma.data.mangabaka

import app.koma.data.BackendId
import app.koma.data.ExpiredCursorException
import app.koma.data.HttpException
import app.koma.data.ListChange
import app.koma.data.ListEntry
import app.koma.data.ListStatus
import app.koma.data.MediaRef
import app.koma.data.ReadingDirection
import app.koma.data.RejectedWriteException
import app.koma.data.httpClient
import app.koma.testing.BATCH
import app.koma.testing.CHANGES
import app.koma.testing.COLLECTIONS
import app.koma.testing.FakeBrowser
import app.koma.testing.FakeNetwork
import app.koma.testing.LIBRARY
import app.koma.testing.MemorySecretStore
import app.koma.testing.SERIES
import app.koma.testing.batch
import app.koma.testing.changes
import app.koma.testing.collection
import app.koma.testing.collections
import app.koma.testing.fullSeries
import app.koma.testing.series
import app.koma.testing.tag
import app.koma.testing.upsert
import java.io.IOException
import java.time.Clock
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MangaBakaBackendTest {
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

    private fun ref(id: Int) = MediaRef(BackendId.MangaBaka, id.toString())

    private suspend fun failure(work: suspend () -> Unit): Throwable? =
        try {
            work()
            null
        } catch (e: IOException) {
            e
        }

    @Test
    fun `an entry reads fractional progress and its library fields`() = runTest {
        network.answer(
            "$LIBRARY/1",
            200,
            """{"status":200,"data":{"series_id":1,"state":"plan_to_read","progress_chapter":4.5,"rating":87,"updated_at":"2026-01-01T00:00:00Z"}}""",
        )
        assertEquals(
            ListEntry(ref(1), ListStatus.Planning, 4.5, 4.4, 1767225600000),
            backend.entry(ref(1)),
        )
        val request = network.requests.single()
        assertEquals("GET", request.method)
        assertEquals("Bearer access", request.headers["Authorization"])
    }

    @Test
    fun `a missing library entry is null`() = runTest {
        network.answer("$LIBRARY/1", 404, "not a success envelope")
        assertNull(backend.entry(ref(1)))
    }

    @Test
    fun `entry fields that the library does not know stay null`() = runTest {
        network.answer(
            "$LIBRARY/1",
            200,
            """{"status":200,"data":{"series_id":1,"state":"reading","progress_chapter":null,"rating":null,"updated_at":""}}""",
        )
        assertEquals(ListEntry(ref(1), ListStatus.Reading, null, null, 0), backend.entry(ref(1)))
        network.answer("$LIBRARY/1", 200, """{"data":{"series_id":1,"state":"future_state"}}""")
        assertNull(backend.entry(ref(1)))
    }

    @Test
    fun `entry failures other than a missing entry are IOExceptions`() = runTest {
        for ((status, reply) in
            listOf(
                500 to "not JSON",
                403 to """{"status":403}""",
                200 to """{"data":"nope"}""",
                200 to """{"data":null}""",
                200 to """{"data":{}}""",
                200 to """{"data":{"series_id":1,"state":"reading","updated_at":"yesterday"}}""",
            )) {
            network.answer("$LIBRARY/1", status, reply)
            assertTrue("$status: $reply", failure { backend.entry(ref(1)) } is IOException)
        }
        network.fail("$LIBRARY/1")
        assertTrue(failure { backend.entry(ref(1)) } is IOException)
    }

    @Test
    fun `library writes send MangaBaka's state names`() = runTest {
        network.answer("$LIBRARY/1", 200, """{"status":200,"data":true}""")
        backend.addEntry(ref(1), ListStatus.Planning)
        backend.updateEntry(ref(1), ListStatus.Completed)
        val (add, update) = network.requests.toList()
        assertEquals("POST" to """{"state":"plan_to_read"}""", add.method to add.body)
        assertEquals("PATCH" to """{"state":"completed"}""", update.method to update.body)
    }

    @Test
    fun `a rating is sent out of 100, and 0 clears it`() = runTest {
        network.answer("$LIBRARY/1", 200, """{"status":200,"data":true}""")
        backend.updateEntry(ref(1), score = 4.3)
        backend.updateEntry(ref(1), score = 0.0)
        assertEquals(
            listOf("""{"rating":86}""", """{"rating":0}"""),
            network.requests.map { it.body },
        )
    }

    @Test
    fun `a library change reads MangaBaka's state names and the rating out of five`() = runTest {
        network.answer(
            CHANGES,
            200,
            changes("c1", false, upsert(1, "plan_to_read", rating = 87)),
        )
        val change = backend.changes(null).items.single() as ListChange.Upsert
        assertEquals(ListStatus.Planning, change.entry.status)
        assertEquals(4.4, change.entry.score)
    }

    @Test
    fun `a refused cursor is an expired cursor`() = runTest {
        network.answer(
            "$CHANGES?limit=1000&cursor=c1",
            400,
            """{"status":400,"message":"Invalid cursor: bootstrap again without one"}""",
        )
        assertTrue(failure { backend.changes("c1") } is ExpiredCursorException)
    }

    @Test
    fun `a reply that cannot be read is an IOException`() = runTest {
        network.answer(CHANGES, 200, """{"status":200,"data":"nope"}""")
        assertTrue(failure { backend.changes(null) } is IOException)
    }

    @Test
    fun `direction lookup failures are IOExceptions rather than an unknown direction`() = runTest {
        for ((status, reply) in
            listOf(
                500 to "not JSON",
                404 to """{"status":404}""",
                200 to """{"data":"nope"}""",
                200 to """{"data":null}""",
                200 to """{}""",
                200 to collections("""{"language":"ja","reading":"rtl"}"""),
                200 to collections("""{"language":{"iso":"ja"},"reading":42}"""),
            )) {
            network.answer("$COLLECTIONS/1/collections", status, reply)
            assertTrue(
                "$status: $reply",
                failure { backend.readingDirection(ref(1)) } is IOException,
            )
        }
        network.fail("$COLLECTIONS/1/collections")
        assertTrue(failure { backend.readingDirection(ref(1)) } is IOException)
        network.answer("$COLLECTIONS/1/collections", 200, collections(collection("ja", "rtl")))
        for ((status, reply) in
            listOf(
                500 to "not JSON",
                404 to """{"status":404}""",
                200 to """{"data":null}""",
                200 to """{"data":{"id":1,"original_language":{}}}""",
            )) {
            network.answer("$SERIES/1?schema=full", status, reply)
            assertTrue(
                "$status: $reply",
                failure { backend.readingDirection(ref(1)) } is IOException,
            )
        }
        network.fail("$SERIES/1?schema=full")
        assertTrue(failure { backend.readingDirection(ref(1)) } is IOException)
    }

    @Test
    fun `collection reading values map to backend directions without credentials`() = runTest {
        network.answer(
            "$SERIES/1?schema=full",
            200,
            fullSeries(1, "Title", originalLanguage = "ja"),
        )
        for ((reading, direction) in
            listOf("ltr" to ReadingDirection.Ltr, "rtl" to ReadingDirection.Rtl)) {
            network.answer(
                "$COLLECTIONS/1/collections",
                200,
                collections(collection("ja", reading)),
            )
            assertEquals(direction, backend.readingDirection(ref(1)))
        }
        assertTrue(
            network.requests.all { it.method == "GET" && it.headers["Authorization"] == null }
        )
    }

    @Test
    fun `the first collection in the original language wins over other editions`() = runTest {
        network.answer(
            "$SERIES/1?schema=full",
            200,
            fullSeries(1, "Title", originalLanguage = "ja"),
        )
        network.answer(
            "$COLLECTIONS/1/collections",
            200,
            collections(collection("en", "ltr"), collection("ja", "rtl"), collection("ja", "ltr")),
        )
        assertEquals(ReadingDirection.Rtl, backend.readingDirection(ref(1)))
        assertTrue(network.requests.all { it.headers["Authorization"] == null })
    }

    @Test
    fun `the first original-language collection can be on a later page`() = runTest {
        val secondPage = "$COLLECTIONS/1/collections?page=2&limit=25"
        val thirdPage = "$COLLECTIONS/1/collections?page=3&limit=25"
        network.answer(
            "$SERIES/1?schema=full",
            200,
            fullSeries(1, "Title", originalLanguage = "ja"),
        )
        network.answer(
            "$COLLECTIONS/1/collections",
            200,
            collections(collection("en", "ltr"), next = secondPage),
        )
        network.answer(
            secondPage,
            200,
            collections(
                collection("de", "ltr"),
                collection("ja", "rtl"),
                collection("ja", "ltr"),
                next = thirdPage,
                page = 2,
            ),
        )
        network.fail(thirdPage)
        assertEquals(ReadingDirection.Rtl, backend.readingDirection(ref(1)))
        assertTrue(
            network.requests.all { it.method == "GET" && it.headers["Authorization"] == null }
        )
    }

    @Test
    fun `the first collection is used when the original language is absent or unmatched`() =
        runTest {
            for ((id, originalLanguage) in listOf(1 to "ko", 2 to null)) {
                val firstPage = "$COLLECTIONS/$id/collections"
                val secondPage = "$firstPage?page=2&limit=25"
                val thirdPage = "$firstPage?page=3&limit=25"
                network.answer(
                    "$SERIES/$id?schema=full",
                    200,
                    fullSeries(id, "Title", originalLanguage = originalLanguage),
                )
                network.answer(
                    firstPage,
                    200,
                    collections(collection("en", "ltr"), next = secondPage),
                )
                network.answer(
                    secondPage,
                    200,
                    collections(collection("de", "rtl"), next = thirdPage, page = 2),
                )
                network.answer(thirdPage, 200, collections(collection("ja", "rtl"), page = 3))
                assertEquals(ReadingDirection.Ltr, backend.readingDirection(ref(id)))
                assertEquals(
                    if (originalLanguage == null) listOf(firstPage)
                    else listOf(firstPage, secondPage, thirdPage),
                    network.requested(firstPage),
                )
            }
        }

    @Test
    fun `a later collection page failure is an IOException instead of the fallback direction`() =
        runTest {
            val secondPage = "$COLLECTIONS/1/collections?page=2&limit=25"
            network.answer(
                "$SERIES/1?schema=full",
                200,
                fullSeries(1, "Title", originalLanguage = "ja"),
            )
            network.answer(
                "$COLLECTIONS/1/collections",
                200,
                collections(collection("en", "ltr"), next = secondPage),
            )
            for ((status, reply) in
                listOf(
                    500 to "not JSON",
                    404 to """{"status":404}""",
                    200 to """{"data":null}""",
                    200 to
                        """{"data":[],"pagination":{"count":0,"page":2,"limit":25,"next":42,"previous":null}}""",
                )) {
                network.answer(secondPage, status, reply)
                assertTrue(
                    "$status: $reply",
                    failure { backend.readingDirection(ref(1)) } is IOException,
                )
            }
            network.fail(secondPage)
            assertTrue(failure { backend.readingDirection(ref(1)) } is IOException)
            assertTrue(network.requests.all { it.headers["Authorization"] == null })
        }

    @Test
    fun `malformed collection pagination is an IOException even when the page has a match`() =
        runTest {
            network.answer(
                "$SERIES/1?schema=full",
                200,
                fullSeries(1, "Title", originalLanguage = "ja"),
            )
            val pagination = """{"count":1,"page":1,"limit":25,"next":null,"previous":null}"""
            for (invalid in
                listOf(
                    "null",
                    "{}",
                    """{"next":null}""",
                    pagination.replace("\"count\":1", "\"count\":\"many\""),
                    pagination.replace("\"page\":1", "\"page\":null"),
                    pagination.replace("\"limit\":25", "\"limit\":{}"),
                    pagination.replace("\"next\":null", "\"next\":\"not a URL\""),
                    pagination.replace("\"previous\":null", "\"previous\":42"),
                )) {
                network.answer(
                    "$COLLECTIONS/1/collections",
                    200,
                    """{"status":200,"data":[${collection("ja", "rtl")}],"pagination":$invalid}""",
                )
                assertTrue(invalid, failure { backend.readingDirection(ref(1)) } is IOException)
            }
        }

    @Test
    fun `no collections means an unknown direction even when series details are unavailable`() =
        runTest {
            network.answer("$COLLECTIONS/1/collections", 200, collections())
            network.answer("$SERIES/1?schema=full", 404, """{"status":404}""")
            assertNull(backend.readingDirection(ref(1)))
        }

    @Test
    fun `a selected collection with no known reading does not borrow another direction`() =
        runTest {
            network.answer(
                "$SERIES/1?schema=full",
                200,
                fullSeries(1, "Title", originalLanguage = "ja"),
            )
            for (reading in listOf(null, "unknown")) {
                network.answer(
                    "$COLLECTIONS/1/collections",
                    200,
                    collections(
                        collection("en", "ltr"),
                        collection("ja", reading),
                        collection("ja", "rtl"),
                    ),
                )
                assertNull(backend.readingDirection(ref(1)))
            }
        }

    @Test
    fun `direction uses the original language already loaded with details`() = runTest {
        for ((language, direction) in
            listOf("ja" to ReadingDirection.Rtl, null to ReadingDirection.Ltr)) {
            network.answer(
                "$SERIES/1?schema=full",
                200,
                fullSeries(1, "Title", originalLanguage = language),
            )
            backend.details(ref(1))
            network.fail("$SERIES/1?schema=full")
            network.answer(
                "$COLLECTIONS/1/collections",
                200,
                collections(collection("en", "ltr"), collection("ja", "rtl")),
            )
            assertEquals(direction, backend.readingDirection(ref(1)))
        }
    }

    @Test
    fun `media is looked up 50 ids at a time`() = runTest {
        network.answer(BATCH, 200, batch())
        backend.media((1..120).map(::ref))
        val ids = network.requested(BATCH).map { it.toHttpUrl().queryParameterValues("id") }
        assertEquals(
            listOf((1..50), (51..100), (101..120)).map { chunk -> chunk.map { "$it" } },
            ids,
        )
    }

    @Test
    fun `replacement lookup follows chains and omits unchanged and unavailable ids`() = runTest {
        network.answer(BATCH, 200, batch(series(234, "Survivor"), series(1, "Unchanged")))
        network.answer(
            "$SERIES/245?schema=full",
            200,
            """{"data":{"id":245,"state":"merged","merged_with":244}}""",
        )
        network.answer(
            "$SERIES/244?schema=full",
            200,
            """{"data":{"id":244,"state":"merged","merged_with":234}}""",
        )
        network.answer("$SERIES/999?schema=full", 404, """{"status":404}""")

        assertEquals(
            mapOf(ref(245) to ref(234), ref(244) to ref(234)),
            backend.replacements(listOf(ref(245), ref(234), ref(1), ref(999))),
        )
        assertTrue(network.requests.all { it.headers["Authorization"] == null })
    }

    @Test
    fun `a replacement with no active survivor is an IOException`() = runTest {
        network.answer(BATCH, 200, batch())
        network.answer(
            "$SERIES/245?schema=full",
            200,
            """{"data":{"id":245,"state":"merged","merged_with":234}}""",
        )
        for ((status, reply) in
            listOf(
                200 to """{"data":{"id":234,"state":"deleted","merged_with":null}}""",
                404 to """{"status":404}""",
                200 to """{"data":{"id":234,"state":"merged","merged_with":null}}""",
                200 to """{"data":{"id":234,"state":"merged","merged_with":245}}""",
            )) {
            network.answer("$SERIES/234?schema=full", status, reply)
            assertTrue(failure { backend.replacements(listOf(ref(245))) } is IOException)
        }
    }

    @Test
    fun `details detect long strips by raw tag id while cards stay unclassified`() = runTest {
        network.answer(
            "$SERIES/1?schema=full",
            200,
            fullSeries(1, "Title", tags = arrayOf(tag("Vertical pages", "unweighted", id = 93))),
        )
        network.answer(BATCH, 200, batch(series(1, "Title")))
        val details = backend.details(ref(1))
        assertTrue(details.media.longStrip)
        assertTrue(details.tags.isEmpty())
        assertEquals(false, backend.media(listOf(ref(1))).single().longStrip)
        network.answer(
            "$SERIES/2?schema=full",
            200,
            fullSeries(2, "Other", tags = arrayOf(tag("Longstrip", "core", id = 94))),
        )
        assertEquals(false, backend.details(ref(2)).media.longStrip)
    }

    @Test
    fun `details map total chapters without rounding and leave unknown totals null`() = runTest {
        for ((total, expected) in listOf(12 to 12.0, 4.5 to 4.5, 0 to 0.0, null to null)) {
            network.answer(
                "$SERIES/1?schema=full",
                200,
                fullSeries(1, "Title", totalChapters = total),
            )
            val details = backend.details(ref(1))
            assertEquals(expected, details.chapters)
            assertEquals(false, details.media.longStrip)
        }
        network.answer("$SERIES/1?schema=full", 200, """{"data":{"id":1}}""")
        assertNull(backend.details(ref(1)).chapters)
    }

    @Test
    fun `details reject failed requests and malformed chapter totals or tag ids as IOExceptions`() =
        runTest {
            for ((status, reply) in
                listOf(
                    500 to "not JSON",
                    404 to """{"status":404}""",
                    200 to """{"data":null}""",
                    200 to """{"data":{"id":1,"total_chapters":"unknown"}}""",
                    200 to """{"data":{"id":1,"tags":[{"id":{},"name":"Longstrip"}]}}""",
                )) {
                network.answer("$SERIES/1?schema=full", status, reply)
                assertTrue("$status: $reply", failure { backend.details(ref(1)) } is IOException)
            }
            network.fail("$SERIES/1?schema=full")
            assertTrue(failure { backend.details(ref(1)) } is IOException)
        }

    @Test
    fun `ratings are out of five to one decimal and only genre and core tags stay`() = runTest {
        network.answer(
            "$SERIES/1?schema=full",
            200,
            fullSeries(
                1,
                "Solo Leveling",
                emptyList(),
                "releasing",
                null,
                87.6,
                null,
                tag("Monsters", "defining"),
                tag("Dungeon", "core"),
                tag("Action", "unweighted", genre = true),
            ),
        )
        val details = backend.details(ref(1))
        assertEquals(4.4, details.media.score)
        assertEquals(
            listOf("Dungeon" to 100, "Action" to null),
            details.tags.map { it.name to it.rank },
        )
    }

    @Test
    fun `a refused write is rejected but a transient or auth failure keeps its exception`() =
        runTest {
            for (status in listOf(400, 403, 404, 409, 422, 499)) {
                network.answer("$LIBRARY/1", status, "{}")
                assertTrue(
                    "add $status",
                    failure { backend.addEntry(ref(1), ListStatus.Dropped) }
                        is RejectedWriteException,
                )
                assertTrue(
                    "update $status",
                    failure { backend.updateEntry(ref(1), ListStatus.Dropped) }
                        is RejectedWriteException,
                )
            }
            for (status in listOf(408, 429, 500, 503)) {
                network.answer("$LIBRARY/1", status, "{}")
                val e = failure { backend.updateEntry(ref(1), ListStatus.Dropped) }
                assertTrue("$status", e is HttpException && e.status == status)
            }
        }
}
