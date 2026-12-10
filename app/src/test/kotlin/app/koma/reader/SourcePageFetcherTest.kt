package app.koma.reader

import android.graphics.Bitmap
import androidx.exifinterface.media.ExifInterface
import app.koma.KomaApplication
import app.koma.data.ReaderPage
import app.koma.testing.FakeNetwork
import app.koma.testing.TestSource
import coil3.decode.DataSource
import coil3.disk.DiskCache
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import eu.kanade.tachiyomi.source.model.Page
import java.io.ByteArrayOutputStream
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okio.Path.Companion.toOkioPath
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class SourcePageFetcherTest {
    @get:Rule val network = FakeNetwork()
    @get:Rule val folder = TemporaryFolder()
    private val context
        get() = (RuntimeEnvironment.getApplication() as KomaApplication)

    private val source
        get() =
            TestSource(
                transport =
                    OkHttpClient.Builder()
                        .addInterceptor {
                            it.proceed(
                                it.request()
                                    .newBuilder()
                                    .header("X-Source", "source-client")
                                    .build()
                            )
                        }
                        .addInterceptor(network)
                        .build()
            )

    private fun request(page: ReaderPage, retry: Boolean = false) =
        ImageRequest.Builder(context)
            .data(page)
            .allowHardware(false)
            .memoryCachePolicy(CachePolicy.DISABLED)
            .diskCachePolicy(if (retry) CachePolicy.WRITE_ONLY else CachePolicy.ENABLED)
            .build()

    private fun png(color: Int): ByteArray =
        ByteArrayOutputStream()
            .also { output ->
                Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
                    .apply { eraseColor(color) }
                    .compress(Bitmap.CompressFormat.PNG, 100, output)
            }
            .toByteArray()

    private fun pixel(result: coil3.request.ImageResult): Int {
        assertTrue(result.toString(), result is SuccessResult)
        return result.image!!.toBitmap().getPixel(0, 0)
    }

    @Test
    fun `an unavailable size hint falls back without masking cancellation or VM errors`() {
        val page = ReaderPage(source, "hint", 0, Page(0))
        val disk = checkNotNull(context.container.images.diskCache)
        fun readWith(failure: Throwable) =
            page.cachedRatio(
                object : DiskCache by disk {
                    override fun openSnapshot(key: String): DiskCache.Snapshot? = throw failure
                }
            )
        assertNull(readWith(IllegalStateException("Cache closed")))
        assertThrows(CancellationException::class.java) { readWith(CancellationException()) }
        assertThrows(OutOfMemoryError::class.java) { readWith(OutOfMemoryError()) }
    }

    @Test
    fun `a PNG keeps its pixel bounds even if it carries a rotation tag`() {
        val file = folder.newFile()
        file.outputStream().use {
            Bitmap.createBitmap(4, 16, Bitmap.Config.ARGB_8888)
                .compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        ExifInterface(file).apply {
            setAttribute(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_ROTATE_90.toString(),
            )
            saveAttributes()
        }
        assertEquals(0.25f, ReaderPage(source, "png", 0, Page(0), file).cachedRatio(null))
    }

    @Test
    fun `cache policies control disk and network reads and writes`() = runBlocking {
        val cache =
            DiskCache.Builder()
                .directory(folder.newFolder().toOkioPath())
                .maxSizeBytes(1024 * 1024)
                .build()
        val loader = context.container.images.newBuilder().diskCache { cache }.build()
        val page =
            ReaderPage(source, "policies", 0, Page(0, imageUrl = "https://source.test/policy.png"))
        network.answer("https://source.test/policy.png", 200, png(0xffff0000.toInt()), "image/png")
        assertEquals(
            0xffff0000.toInt(),
            pixel(
                loader.execute(
                    request(page).newBuilder().diskCachePolicy(CachePolicy.READ_ONLY).build()
                )
            ),
        )
        assertNull(cache.openSnapshot(page.cacheKey))
        pixel(loader.execute(request(page)))
        network.answer("https://source.test/policy.png", 200, png(0xff0000ff.toInt()), "image/png")
        assertEquals(0xff0000ff.toInt(), pixel(loader.execute(request(page, retry = true))))
        val attempts = network.requests.size
        network.fail("https://source.test/policy.png")
        assertEquals(
            0xff0000ff.toInt(),
            pixel(
                loader.execute(
                    request(page)
                        .newBuilder()
                        .diskCachePolicy(CachePolicy.READ_ONLY)
                        .networkCachePolicy(CachePolicy.DISABLED)
                        .build()
                )
            ),
        )
        assertTrue(
            loader.execute(
                request(page)
                    .newBuilder()
                    .diskCachePolicy(CachePolicy.DISABLED)
                    .networkCachePolicy(CachePolicy.DISABLED)
                    .build()
            ) is coil3.request.ErrorResult
        )
        assertEquals(attempts, network.requests.size)
        loader.shutdown()
        cache.shutdown()
    }

    @Test
    fun `failed resolution and image transport can recover without caching failures`() =
        runBlocking {
            val loader = context.container.images
            val page = ReaderPage(source, "failures", 0, Page(0, url = "resolve"))
            val request = request(page).newBuilder().diskCachePolicy(CachePolicy.DISABLED).build()
            network.fail("https://source.test/image?url=resolve")
            assertTrue(loader.execute(request) is coil3.request.ErrorResult)
            assertNull(page.page.imageUrl)
            network.answer(
                "https://source.test/image?url=resolve",
                200,
                "\"https://source.test/recover.png\"",
            )
            network.answer("https://source.test/recover.png", 500, "")
            assertTrue(loader.execute(request) is coil3.request.ErrorResult)
            network.answer(
                "https://source.test/recover.png",
                200,
                png(0xff00ff00.toInt()),
                "image/png",
            )
            assertEquals(0xff00ff00.toInt(), pixel(loader.execute(request)))
            assertEquals(2, network.requested("https://source.test/image?url=resolve").size)
            assertEquals(2, network.requested("https://source.test/recover.png").size)
        }

    @Test
    fun `a corrupt cached image is replaced by an explicit fresh retry`() = runBlocking {
        val cache =
            DiskCache.Builder()
                .directory(folder.newFolder().toOkioPath())
                .maxSizeBytes(1024 * 1024)
                .build()
        val loader = context.container.images.newBuilder().diskCache { cache }.build()
        val page =
            ReaderPage(source, "corrupt", 0, Page(0, imageUrl = "https://source.test/corrupt.png"))
        network.answer("https://source.test/corrupt.png", 200, byteArrayOf(1, 2, 3), "image/png")
        assertTrue(loader.execute(request(page)) is coil3.request.ErrorResult)
        cache.openEditor(page.cacheKey).let { editor ->
            assertNotNull(editor)
            editor!!.abort()
        }
        network.answer("https://source.test/corrupt.png", 200, png(0xff00ff00.toInt()), "image/png")
        assertTrue(loader.execute(request(page)) is coil3.request.ErrorResult)
        assertEquals(1, network.requests.size)
        assertEquals(0xff00ff00.toInt(), pixel(loader.execute(request(page, retry = true))))
        network.fail("https://source.test/corrupt.png")
        assertEquals(0xff00ff00.toInt(), pixel(loader.execute(request(page))))
        assertEquals(2, network.requests.size)
        loader.shutdown()
        cache.shutdown()
    }

    @Test
    fun `read and cache write failures release response bodies and cache editors`() = runBlocking {
        for (failure in listOf("read", "write", "cancel")) {
            var closed = 0
            val files =
                object : okio.ForwardingFileSystem(okio.FileSystem.SYSTEM) {
                    override fun sink(file: okio.Path, mustCreate: Boolean): okio.Sink {
                        val sink = super.sink(file, mustCreate)
                        return object : okio.ForwardingSink(sink) {
                            override fun write(source: okio.Buffer, byteCount: Long) {
                                if (file.name.endsWith(".1.tmp") && failure != "read") {
                                    if (failure == "cancel")
                                        throw kotlinx.coroutines.CancellationException(
                                            "Cancelled write."
                                        )
                                    throw java.io.IOException("Disk write failed.")
                                }
                                super.write(source, byteCount)
                            }
                        }
                    }
                }
            val client =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val response = chain.proceed(chain.request())
                        val body = response.body
                        val bytes =
                            object : okio.ForwardingSource(body.source()) {
                                    override fun read(sink: okio.Buffer, byteCount: Long): Long {
                                        if (failure == "read")
                                            throw java.io.IOException("Body read failed.")
                                        return super.read(sink, byteCount)
                                    }

                                    override fun close() {
                                        closed++
                                        super.close()
                                    }
                                }
                                .let { it.buffer() }
                        response
                            .newBuilder()
                            .body(
                                object : okhttp3.ResponseBody() {
                                    override fun contentType() = body.contentType()

                                    override fun contentLength() = body.contentLength()

                                    override fun source() = bytes
                                }
                            )
                            .build()
                    }
                    .addInterceptor(network)
                    .build()
            val cache =
                DiskCache.Builder()
                    .directory(folder.newFolder().toOkioPath())
                    .fileSystem(files)
                    .maxSizeBytes(1024 * 1024)
                    .build()
            val loader = context.container.images.newBuilder().diskCache { cache }.build()
            val page =
                ReaderPage(
                    TestSource(transport = client),
                    failure,
                    0,
                    Page(0, imageUrl = "https://source.test/resource.png"),
                )
            network.answer(
                "https://source.test/resource.png",
                200,
                png(0xffff0000.toInt()),
                "image/png",
            )
            val result = runCatching { loader.execute(request(page)) }
            if (failure == "cancel")
                assertTrue(result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
            else assertTrue(result.getOrThrow() is coil3.request.ErrorResult)
            assertEquals("response closed after $failure", 1, closed)
            val editor = cache.openEditor(page.cacheKey)
            assertNotNull("cache editor released after $failure", editor)
            editor!!.abort()
            loader.shutdown()
            cache.shutdown()
        }
    }

    @Test
    fun `disk bytes survive loader recreation but a changed image URL loads new pixels`() =
        runBlocking {
            val directory = folder.newFolder().toOkioPath()
            fun cache() = DiskCache.Builder().directory(directory).maxSizeBytes(1024 * 1024).build()
            val firstCache = cache()
            val first = context.container.images.newBuilder().diskCache { firstCache }.build()
            val source = source
            val a =
                ReaderPage(source, "chapter", 0, Page(0, imageUrl = "https://source.test/a.png"))
            network.answer("https://source.test/a.png", 200, png(0xffff0000.toInt()), "image/png")
            assertEquals(0xffff0000.toInt(), pixel(first.execute(request(a))))
            first.shutdown()
            firstCache.shutdown()
            network.fail("https://source.test/a.png")
            val secondCache = cache()
            val second = context.container.images.newBuilder().diskCache { secondCache }.build()
            val cached = second.execute(request(a))
            assertEquals(0xffff0000.toInt(), pixel(cached))
            assertEquals(DataSource.DISK, (cached as SuccessResult).dataSource)
            assertEquals(1, network.requested("https://source.test/a.png").size)
            val b =
                ReaderPage(source, "chapter", 0, Page(0, imageUrl = "https://source.test/b.png"))
            network.answer("https://source.test/b.png", 200, png(0xff0000ff.toInt()), "image/png")
            assertEquals(0xff0000ff.toInt(), pixel(second.execute(request(b))))
            assertEquals(1, network.requested("https://source.test/b.png").size)
            second.shutdown()
            secondCache.shutdown()
        }

    @Test
    fun `the production loader resolves and loads a page through its original source`() =
        runBlocking {
            val loader = context.container.images
            val original = Page(91, url = "opaque")
            val page = ReaderPage(source, "chapter", 0, original)
            val key = page.cacheKey
            network.answer(
                "https://source.test/image?url=opaque",
                200,
                "\"https://source.test/a.png\"",
            )
            network.answer("https://source.test/a.png", 200, png(0xffff0000.toInt()), "image/png")
            assertEquals(
                0xffff0000.toInt(),
                pixel(
                    loader.execute(
                        request(page).newBuilder().diskCachePolicy(CachePolicy.DISABLED).build()
                    )
                ),
            )
            assertEquals(key, page.cacheKey)
            assertEquals("https://source.test/a.png", original.imageUrl)
            assertEquals(
                listOf("https://source.test/image?url=opaque", "https://source.test/a.png"),
                network.requests.map { it.url },
            )
            assertEquals("source-client", network.requests.last().headers["X-Source"])
            assertEquals("https://source.test/", network.requests.last().headers["Referer"])
        }
}
