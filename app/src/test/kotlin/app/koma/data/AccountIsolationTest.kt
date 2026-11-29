package app.koma.data

import app.koma.data.mangabaka.MangaBakaBackend
import app.koma.source.CatalogSource
import app.koma.testing.BATCH
import app.koma.testing.FakeBrowser
import app.koma.testing.FakeNetwork
import app.koma.testing.LIBRARY
import app.koma.testing.MemorySecretStore
import app.koma.testing.SERIES
import app.koma.testing.batch
import app.koma.testing.fullSeries
import app.koma.testing.series
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class AccountIsolationTest {
    @get:Rule val network = FakeNetwork()

    @Test
    fun `a refused session cannot send its queued progress or positions to the next account`() =
        runTest {
            val issuer = "https://mangabaka.org/auth"
            val token = "$issuer/oauth2/token"
            network.answer(
                "$issuer/.well-known/openid-configuration",
                200,
                """{"issuer":"$issuer","authorization_endpoint":"$issuer/oauth2/authorize","token_endpoint":"$token"}""",
            )
            network.answer(token, 400, """{"error":"invalid_grant"}""")
            val secrets =
                MemorySecretStore().apply {
                    set(
                        "mangabaka.session",
                        """{"accessToken":"account-a","refreshToken":"refresh-a"}""",
                    )
                }
            val browser = FakeBrowser()
            val clock = Clock.fixed(Instant.parse("2026-01-01T12:00:00Z"), ZoneOffset.UTC)
            val real =
                MangaBakaBackend(
                    httpClient().newBuilder().addInterceptor(network).build(),
                    secrets,
                    browser,
                    clock,
                )
            val signInReply = CompletableDeferred<Unit>()
            val backend =
                object : Backend by real {
                    override suspend fun signIn(): SignInResult {
                        val result = real.signIn()
                        if (result.ok) signInReply.await()
                        return result
                    }
                }
            val store = memoryStore()
            val media = MediaRepository(store, backend)
            val library = LibraryRepository(store, backend, media, clock)
            val source = ReaderFixtureSource()
            val sources = SourceRepository(store, listOf(CatalogSource(source)), clock)
            val reader =
                ReaderRepository(
                    store,
                    backend,
                    media,
                    clock,
                    library,
                    sources,
                )
            val account = AccountRepository(store, backend)
            val ref = MediaRef(BackendId.MangaBaka, "1")
            source.bind(sources, ref, "/chapter" to 5f)
            val chapter = reader.open(ref, "/chapter")
            val previous = reader.begin(ref)
            library.queueProgress(ref, 4.5, store.generation)
            reader.savePosition(previous, chapter, 2)
            assertEquals(2, reader.position(previous, chapter))
            assertTrue(library.entry(ref).first()!!.pending)
            network.answer("$LIBRARY/1", 401, "{}")
            library.flush()
            assertFalse(account.sessions.value.signedIn)

            network.answer(
                token,
                200,
                """{"access_token":"account-b","refresh_token":"refresh-b"}""",
            )
            network.answer("$SERIES/1", 200, fullSeries(1, "Title"))
            network.answer(BATCH, 200, batch(series(1, "Title")))
            network.whileInFlight = { request ->
                if (
                    request.url == "$LIBRARY/1" &&
                        request.headers["Authorization"] == "Bearer account-b"
                ) {
                    network.answer(request.url, if (request.method == "GET") 404 else 200, "{}")
                }
            }
            val signingIn = async { account.signIn() }
            runCurrent()
            browser.authorize()
            runCurrent()
            assertTrue(account.sessions.value.signedIn)
            assertFalse(signingIn.isCompleted)
            library.flush()
            val writes =
                network.requests.filter {
                    it.url.startsWith(LIBRARY) && it.method in listOf("POST", "PATCH")
                }
            assertEquals(
                emptyList<String>(),
                writes.map { "${it.method}:${it.headers["Authorization"]}" },
            )
            assertNull(reader.position(reader.begin(ref), chapter))
            signInReply.complete(Unit)
            assertTrue(signingIn.await().ok)
            val current = reader.begin(ref)
            reader.savePosition(current, chapter, 1)
            reader.savePosition(previous, chapter, 2)
            assertEquals(1, reader.position(current, chapter))
        }
}
