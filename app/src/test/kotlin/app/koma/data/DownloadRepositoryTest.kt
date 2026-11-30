package app.koma.data

import app.koma.openKomaDriver
import app.koma.testing.FakeNetwork
import app.koma.testing.TestSource
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class DownloadRepositoryTest {
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val network = FakeNetwork()
    private val downloads
        get() = folder.root.resolve("downloads")

    @Test
    fun `manual batches append unique source manga and chapter keys in selection order`() =
        runBlocking {
            withQueue { queue, _, scheduled ->
                val a = request("A")
                val sameChapterOnAnotherManga = a.copy(key = a.key.copy(mangaUrl = "another"))
                val sameChapterOnAnotherSource = a.copy(key = a.key.copy(source = 19))
                val b = request("B")

                assertEquals(DownloadStatus.NotDownloaded, queue.status(a.key).first())
                queue.enqueue(listOf(a, b, a, sameChapterOnAnotherManga))
                queue.enqueue(listOf(b, sameChapterOnAnotherSource, a))
                queue.enqueue(listOf(a, b))

                assertEquals(DownloadStatus.Waiting, queue.status(a.key).first())
                assertEquals(
                    listOf(a, b, sameChapterOnAnotherManga, sameChapterOnAnotherSource),
                    queue.entries().first().map { it.request },
                )
                assertEquals(2, scheduled())
            }
        }

    @Test
    fun `updates can add queue rows atomically without scheduling before commit`() = runBlocking {
        withQueue { queue, store, scheduled ->
            val a = request("A")
            try {
                store.write {
                    assertTrue(queue.enqueueInTransaction(this, listOf(a)))
                    error("Later chapter write failed")
                }
            } catch (_: IllegalStateException) {
                // The unit of persistence is the caller's transaction.
            }
            assertEquals(DownloadStatus.NotDownloaded, queue.status(a.key).first())
            assertEquals(0, scheduled())
            store.write { assertTrue(queue.enqueueInTransaction(this, listOf(a))) }
            assertEquals(DownloadStatus.Waiting, queue.status(a.key).first())
            assertEquals(0, scheduled())
            queue.requestWork()
            assertEquals(1, scheduled())
        }
    }

    @Test
    fun `failure of the last page hides partial bytes and the queue continues before a manual retry`() =
        runBlocking {
            val a = request("A")
            val b = request("B")
            val source = source { chapter ->
                if (chapter.url == "A") listOf(Page(7, url = "first"), image("last"))
                else listOf(image("next"))
            }
            network.answer(
                "https://source.test/image?url=first",
                200,
                "\"https://source.test/first\"",
            )
            answer("first", "first page")
            network.fail("https://source.test/last")
            answer("next", "next chapter")
            withQueue(source) { queue, store, _ ->
                queue.enqueue(listOf(a, b))
                queue.drain()

                assertEquals(DownloadStatus.Failed, queue.status(a.key).first())
                assertNull(queue.localPages(a.key))
                assertEquals(
                    listOf("next chapter"),
                    queue.localPages(b.key)!!.use { it.pages.map { file -> file.readText() } },
                )
                assertEquals(
                    listOf("next chapter"),
                    downloads.walk().filter { it.isFile }.map { it.readText() }.toList(),
                )

                assertFalse(store.write { queue.enqueueInTransaction(this, listOf(a)) })
                queue.enqueue(listOf(b, a, a))
                assertEquals(listOf(b, a), queue.entries().first().map { it.request })
                answer("last", "last page")
                queue.drain()
                assertEquals(DownloadStatus.Downloaded, queue.status(a.key).first())
                assertEquals(
                    listOf("first page", "last page"),
                    queue.localPages(a.key)!!.use { it.pages.map { file -> file.readText() } },
                )
                assertEquals(1, network.requested("https://source.test/next").size)
            }
        }

    @Test
    fun `abandoned active work starts first after launch and old attempt cancellation is harmless`() =
        runBlocking {
            val (a, b, c, d) = listOf("A", "B", "C", "D").map(::request)
            val bStarted = CompletableDeferred<Unit>()
            val source = source { chapter ->
                if (chapter.url == "B") {
                    bStarted.complete(Unit)
                    awaitCancellation()
                }
                listOf(image(chapter.url))
            }
            answer("A", "a")
            answer("D", "d")
            withQueue { queue, store, _ ->
                queue.enqueue(listOf(a, b, c, d))
                // A killed process left a persisted claim and a partially written staged copy.
                store.write {
                    downloadQueries.claim(
                        "abandoned",
                        downloadQueries.firstWaiting().executeAsOne().id,
                    )
                }
                downloads.resolve("abandoned").apply {
                    mkdirs()
                    resolve("0").writeText("partial a")
                }
                queue.moveBefore(d.key, b.key)
                queue.moveBefore(a.key, null)
                queue.remove(c.key)
                assertEquals(listOf(a, d, b), queue.entries().first().map { it.request })
            }
            withQueue(source) { queue, _, scheduled ->
                queue.reconcileOnLaunch()
                assertEquals(1, scheduled())
                assertFalse(downloads.resolve("abandoned").exists())
                val worker = launch(Dispatchers.IO) { queue.drain() }
                try {
                    withTimeout(5_000) { bStarted.await() }
                    assertEquals(
                        listOf("https://source.test/A", "https://source.test/D"),
                        network.requests.map { it.url },
                    )
                    assertEquals(DownloadStatus.Downloading, queue.status(b.key).first())
                    assertNull(queue.activeProgress.value?.totalPages)
                    queue.cancelAttempt("abandoned")
                    assertEquals(DownloadStatus.Downloading, queue.status(b.key).first())
                    queue.cancelAttempt(checkNotNull(queue.activeProgress.value).attempt)
                    withTimeout(5_000) { worker.join() }
                    assertNull(queue.activeProgress.value)
                    assertEquals(DownloadStatus.NotDownloaded, queue.status(b.key).first())
                    assertNull(queue.localPages(b.key))
                    queue.remove(d.key)
                    assertNull(queue.localPages(d.key))
                    assertEquals(
                        listOf("a"),
                        downloads.walk().filter { it.isFile }.map { it.readText() }.toList(),
                    )
                } finally {
                    worker.cancelAndJoin()
                }
            }
        }

    @Test
    fun `stopping a worker restores its claim so the next worker starts it over before waiting work`() =
        runBlocking {
            val (a, b) = listOf("A", "B").map(::request)
            val started = CompletableDeferred<Unit>()
            val source = source { chapter ->
                if (chapter.url == "A" && started.complete(Unit)) awaitCancellation()
                listOf(image(chapter.url))
            }
            answer("A", "a")
            answer("B", "b")
            withQueue(source) { queue, _, _ ->
                queue.enqueue(listOf(a, b))
                val worker = launch(Dispatchers.IO) { queue.drain() }
                withTimeout(5_000) { started.await() }
                worker.cancelAndJoin()
                assertNull(queue.activeProgress.value)
                assertEquals(
                    listOf(
                        DownloadEntry(a, DownloadStatus.Waiting),
                        DownloadEntry(b, DownloadStatus.Waiting),
                    ),
                    queue.entries().first(),
                )
                queue.drain()
                assertEquals(
                    listOf("https://source.test/A", "https://source.test/B"),
                    network.requests.map { it.url },
                )
            }
        }

    @Test
    fun `a request that fails during network loss waits to restart without trying later chapters`() =
        runBlocking {
            val (a, b) = listOf("A", "B").map(::request)
            var connected = true
            val attempts = mutableListOf<String>()
            val source = source { chapter ->
                attempts += chapter.url
                if (attempts.size == 1) {
                    connected = false
                    throw IOException("Network lost")
                }
                listOf(image(chapter.url))
            }
            answer("A", "a")
            answer("B", "b")
            withQueue(source) { queue, _, _ ->
                queue.enqueue(listOf(a, b))
                assertFalse(queue.drain { connected })
                assertEquals(listOf("A"), attempts)
                assertEquals(
                    listOf(
                        DownloadEntry(a, DownloadStatus.Waiting),
                        DownloadEntry(b, DownloadStatus.Waiting),
                    ),
                    queue.entries().first(),
                )

                connected = true
                assertTrue(queue.drain { connected })
                assertEquals(listOf("A", "A", "B"), attempts)
                assertTrue(queue.entries().first().all { it.status == DownloadStatus.Downloaded })
            }
        }

    @Test
    fun `an empty list fails and retry uses the stored chapter metadata after restart`() =
        runBlocking {
            val a = request("A").copy(chapterNumber = 3.5, scanlator = "Group", uploaded = 1_000)
            withQueue(source { emptyList() }) { queue, _, _ ->
                queue.enqueue(listOf(a))
                queue.drain()
                assertEquals(DownloadStatus.Failed, queue.status(a.key).first())
                assertNull(queue.localPages(a.key))
            }
            val source = source { chapter ->
                assertEquals("A", chapter.url)
                assertEquals("A", chapter.name)
                assertEquals(3.5f, chapter.chapter_number)
                assertEquals("Group", chapter.scanlator)
                assertEquals(1_000L, chapter.date_upload)
                listOf(image("A"))
            }
            answer("A", "a")
            withQueue(source) { queue, _, scheduled ->
                queue.retry(a.key)
                assertEquals(1, scheduled())
                assertEquals(DownloadStatus.Waiting, queue.status(a.key).first())
                queue.drain()
                assertEquals(DownloadStatus.Downloaded, queue.status(a.key).first())
            }
        }

    @Test
    fun `cancelling a stalled response body closes its connection and lets the queue advance`() =
        runBlocking {
            val a = request("A")
            val b = request("B")
            val reading = CompletableDeferred<Unit>()
            val requeued = CompletableDeferred<Unit>()
            val disconnected = CompletableDeferred<Int>()
            val attempts = AtomicInteger()
            answer("first", "first page")
            answer("next", "next chapter")
            answer("replacement", "new attempt")
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 5_000
                val stalled = "http://127.0.0.1:${server.localPort}/stalled"
                val connection =
                    launch(Dispatchers.IO) {
                        server.accept().use { socket ->
                            socket.soTimeout = 5_000
                            val request = socket.getInputStream().bufferedReader()
                            while (!request.readLine().isNullOrEmpty()) {
                                /* Read through the blank line. */
                            }
                            socket.getOutputStream().apply {
                                write(
                                    "HTTP/1.1 200 OK\r\nContent-Length: 32768\r\n\r\n".toByteArray()
                                )
                                write(ByteArray(16384))
                                flush()
                            }
                            disconnected.complete(request.read())
                        }
                    }
                val source =
                    object : TestSource() {
                        override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder =
                            addInterceptor { chain ->
                                    if (chain.request().url.host == "127.0.0.1")
                                        chain.proceed(chain.request())
                                    else this@DownloadRepositoryTest.network.intercept(chain)
                                }
                                .eventListener(
                                    object : EventListener() {
                                        override fun responseBodyStart(call: Call) {
                                            if (call.request().url.toString() == stalled)
                                                reading.complete(Unit)
                                        }
                                    }
                                )

                        override suspend fun getPageList(chapter: SChapter): List<Page> =
                            when {
                                chapter.url == "B" -> {
                                    requeued.await()
                                    listOf(image("next"))
                                }
                                attempts.getAndIncrement() == 0 ->
                                    listOf(image("first"), Page(1, imageUrl = stalled))
                                else -> listOf(image("replacement"))
                            }
                    }
                withQueue(source) { queue, _, _ ->
                    queue.enqueue(listOf(a, b))
                    val worker = launch(Dispatchers.IO) { queue.drain() }
                    try {
                        withTimeout(4_000) {
                            reading.await()
                            val progress = checkNotNull(queue.activeProgress.value)
                            assertEquals(1, progress.storedPages)
                            assertEquals(2, progress.totalPages)
                            queue.remove(a.key)
                            queue.enqueue(listOf(a))
                            requeued.complete(Unit)
                            assertEquals(-1, disconnected.await())
                            worker.join()
                        }
                    } finally {
                        worker.cancelAndJoin()
                    }
                    assertNull(queue.activeProgress.value)
                    assertEquals(listOf(b, a), queue.entries().first().map { it.request })
                    assertEquals(
                        listOf("new attempt"),
                        queue.localPages(a.key)!!.use { it.pages.map { file -> file.readText() } },
                    )
                    assertEquals(
                        setOf("next chapter", "new attempt"),
                        downloads.walk().filter { it.isFile }.map { it.readText() }.toSet(),
                    )
                }
                connection.join()
            }
        }

    private fun image(path: String) = Page(0, imageUrl = "https://source.test/$path")

    private fun answer(path: String, bytes: String) =
        network.answer("https://source.test/$path", 200, bytes.toByteArray(), "image/png")

    private fun source(pages: suspend (SChapter) -> List<Page>): HttpSource =
        object : TestSource(transport = OkHttpClient.Builder().addInterceptor(network).build()) {
            override suspend fun getPageList(chapter: SChapter) = pages(chapter)
        }

    private suspend fun withQueue(
        source: HttpSource? = null,
        run: suspend (DownloadRepository, Store, () -> Int) -> Unit,
    ) {
        openKomaDriver(RuntimeEnvironment.getApplication(), folder.root).use { driver ->
            val store = Store(KomaDatabase(driver), Dispatchers.IO)
            var scheduled = 0
            val queue = DownloadRepository(store, downloads, { source }) { scheduled++ }
            run(queue, store) { scheduled }
        }
    }

    private fun request(name: String) =
        DownloadRequest(DownloadKey(77, "manga", name), "Title", name)
}
