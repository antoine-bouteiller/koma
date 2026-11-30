package app.koma

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContextWrapper
import android.content.Intent
import android.os.Build
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.koma.auth.KeystoreSecretStore
import app.koma.data.DownloadKey
import app.koma.data.DownloadRequest
import app.koma.data.DownloadStatus
import app.koma.data.mangabaka.MangaBakaBackend
import app.koma.source.CatalogSource
import app.koma.update.UpdateBody
import app.koma.update.UpdateViewModel
import coil3.ImageLoader
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import java.io.IOException
import java.nio.file.Files
import java.time.Clock
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import keiyoushi.source.KeiSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

private const val RELEASE =
    """{"tag_name":"v2.0.0","assets":[{"name":"koma.apk","browser_download_url":"https://files.test/koma.apk"}]}"""

@RunWith(AndroidJUnit4::class)
class DownloadNotificationsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val notifications = context.getSystemService(NotificationManager::class.java)

    @Test
    fun concurrentDownloadsCancelOnlyTheAttemptShownByTheNotification() = runBlocking {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName,
                Manifest.permission.POST_NOTIFICATIONS,
            )
        }
        assertTrue(notifications.areNotificationsEnabled())
        val installed = AtomicInteger()
        val apkRequests = AtomicInteger()
        val firstPageList = CompletableDeferred<Unit>()
        val lastPageList = CompletableDeferred<Unit>()
        val http =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val url = chain.request().url
                    chain.answer(
                        when {
                            url.host == "api.github.com" -> RELEASE.toResponseBody()
                            url.encodedPath == "/koma.apk" ->
                                stalledBody(
                                    chain,
                                    if (apkRequests.incrementAndGet() == 1) 16_384 else -1,
                                )
                            url.encodedPath == "/blocked" -> stalledBody(chain, 16_384)
                            else -> "image bytes".toResponseBody()
                        }
                    )
                }
                .build()
        val source =
            source(http) { chapter ->
                if (chapter.url == "first") {
                    firstPageList.await()
                    listOf(page(0, "image"), page(1, "blocked"))
                } else {
                    lastPageList.await()
                    listOf(page(0, "image"))
                }
            }
        val first =
            DownloadRequest(DownloadKey(source.id, "manga", "first"), "Manga One", "Chapter 1")
        val second =
            DownloadRequest(DownloadKey(source.id, "manga", "second"), "Manga One", "Chapter 2")
        val folder =
            Files.createTempDirectory(context.cacheDir.toPath(), "notification-test").toFile()
        val testContext =
            object : ContextWrapper(context) {
                override fun getCacheDir() = folder
            }
        val partial = folder.resolve("update/koma.apk.part")
        val driver = openKomaDriver(context, folder)
        val models = ViewModelStore()
        try {
            val container =
                AppContainer(
                    context = testContext,
                    http = http,
                    images = ImageLoader.Builder(context).build(),
                    driver = driver,
                    backend =
                        MangaBakaBackend(
                            http,
                            KeystoreSecretStore(context),
                            { _, _ -> null },
                            Clock.systemUTC(),
                        ),
                    sources = listOf(CatalogSource(source)),
                    preferences = SharedPreferenceStore(context),
                    permissions = AndroidPermissions(context),
                    clock = Clock.systemUTC(),
                    zone = { ZoneOffset.UTC },
                    installedVersion = "0.1.0",
                    installApk = { installed.incrementAndGet() },
                    startLibraryUpdate = {},
                    scheduleLibraryUpdate = {},
                    downloadDirectory = folder.resolve("downloads"),
                )
            val update = onMain {
                UpdateViewModel(container).also {
                    models.put("update", it)
                    it.openDialog()
                }
            }
            val queue = container.downloads
            queue.enqueue(listOf(first, second))
            val downloads = async {
                container.runChapterDownloads(
                    observe = container.downloadNotifications.observeChapters(queue::cancelAttempt)
                )
            }
            try {
                assertTrue(
                    notice("Manga One", "Chapter 1")
                        .extras
                        .getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE)
                )
                firstPageList.complete(Unit)
                val chapter = notice("Manga One", "Chapter 1", progress = 1)
                assertEquals(2, chapter.extras.getInt(Notification.EXTRA_PROGRESS_MAX))

                withTimeout(5_000) {
                    update.state.first { it?.dialog?.action?.label == "Download" }
                }
                onMain { update.act() }
                withTimeout(5_000) {
                    update.state.first { it?.dialog?.body is UpdateBody.Progress }
                }
                await("APK received its first bytes") { partial.length() == 8192L }
                val apk = notice("Koma update", "Koma 2.0.0", progress = 8192)
                assertEquals(chapter.channelId, apk.channelId)
                assertEquals(16_384, apk.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
                assertEquals(openIntent(DownloadTarget.Chapter), chapter.contentIntent)
                assertEquals(openIntent(DownloadTarget.Apk), apk.contentIntent)
                assertNotEquals(chapter.contentIntent, apk.contentIntent)

                val oldCancel = chapter.actions.single().actionIntent
                assertTrue(oldCancel.isImmutable)
                assertTrue(apk.actions.single().actionIntent.isImmutable)
                oldCancel.deliver()
                notice("Manga One", "Chapter 2")
                assertEquals(DownloadStatus.NotDownloaded, queue.status(first.key).first())
                assertEquals(8192L, partial.length())
                assertTrue(update.state.value?.dialog?.body is UpdateBody.Progress)

                // Deliver the first chapter's action again while the second chapter is stalled.
                oldCancel.deliver()
                apk.actions.single().actionIntent.deliver()
                withTimeout(5_000) {
                    update.state.first { it?.dialog?.action?.label == "Download" }
                }
                await("APK notice was removed") { active("Koma update") == null }
                assertFalse(partial.exists())
                assertEquals(0, installed.get())

                lastPageList.complete(Unit)
                assertTrue(withTimeout(5_000) { downloads.await() })
                assertEquals(DownloadStatus.Downloaded, queue.status(second.key).first())
                await("chapter notice was removed") { active("Manga One") == null }

                onMain { update.act() }
                val retry = notice("Koma update", "Koma 2.0.0 · 8192 bytes")
                assertTrue(retry.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
                retry.actions.single().actionIntent.deliver()
                withTimeout(5_000) {
                    update.state.first { it?.dialog?.action?.label == "Download" }
                }
                assertFalse(partial.exists())
                assertEquals(0, installed.get())
            } finally {
                downloads.cancelAndJoin()
            }
        } finally {
            onMain { models.clear() }
            driver.close()
            folder.deleteRecursively()
        }
    }

    private fun openIntent(target: DownloadTarget): PendingIntent =
        checkNotNull(
            PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).setAction(target.openAction),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE,
            )
        )

    private suspend fun <T> onMain(block: () -> T): T = withContext(Dispatchers.Main) { block() }

    private suspend fun PendingIntent.deliver() {
        val complete = CompletableDeferred<Unit>()
        send(0, { _, _, _, _, _ -> complete.complete(Unit) }, null)
        withTimeout(5_000) { complete.await() }
    }

    private suspend fun await(description: String, condition: () -> Boolean) {
        repeat(250) {
            if (condition()) return
            delay(20)
        }
        error("Timed out: $description")
    }

    private suspend fun notice(title: String, detail: String, progress: Int? = null): Notification {
        var notice: Notification? = null
        await("notification for $title / $detail at progress $progress") {
            notice =
                active(title)?.takeIf {
                    it.extras
                        .getCharSequence(Notification.EXTRA_TEXT)
                        .toString()
                        .startsWith(detail) &&
                        (progress == null ||
                            it.extras.getInt(Notification.EXTRA_PROGRESS) == progress)
                }
            notice != null
        }
        return checkNotNull(notice)
    }

    private fun active(title: String): Notification? =
        notifications.activeNotifications
            .map { it.notification }
            .singleOrNull { it.extras.getCharSequence(Notification.EXTRA_TITLE) == title }

    private fun Interceptor.Chain.answer(body: ResponseBody): Response =
        Response.Builder()
            .request(request())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body)
            .build()

    private fun page(index: Int, path: String) = Page(index, imageUrl = "https://source.test/$path")

    private fun source(http: OkHttpClient, pages: suspend (SChapter) -> List<Page>) =
        object : KeiSource() {
            override val name = "Download fixture"
            override val baseUrl = "https://source.test"
            override val lang = "en"

            override fun OkHttpClient.Builder.configureClient() = apply {
                http.interceptors.forEach { addInterceptor(it) }
            }

            override suspend fun getPageList(chapter: SChapter) = pages(chapter)

            override suspend fun getPopularManga(page: Int) = error("Unexpected browse request")

            override suspend fun getLatestUpdates(page: Int) = error("Unexpected browse request")

            override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList) =
                error("Unexpected browse request")

            override suspend fun fetchMangaUpdate(
                manga: SManga,
                chapters: List<SChapter>,
                fetchDetails: Boolean,
                fetchChapters: Boolean,
            ) = error("Unexpected manga request")
        }

    private fun stalledBody(chain: Interceptor.Chain, total: Long): ResponseBody =
        object : ResponseBody() {
            private val stream =
                object : Source {
                        private var first = true

                        override fun read(sink: Buffer, byteCount: Long): Long {
                            if (first) {
                                first = false
                                sink.write(ByteArray(8192))
                                return 8192
                            }
                            repeat(1_500) {
                                if (chain.call().isCanceled()) throw IOException("Canceled")
                                Thread.sleep(20)
                            }
                            throw IOException("Timed out without being canceled")
                        }

                        override fun timeout() = Timeout.NONE

                        override fun close() = Unit
                    }
                    .buffer()

            override fun contentLength() = total

            override fun contentType(): MediaType? = null

            override fun source() = stream
        }
}
