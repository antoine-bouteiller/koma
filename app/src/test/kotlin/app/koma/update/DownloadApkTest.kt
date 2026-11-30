package app.koma.update

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DownloadApkTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun `a failed response body removes the partial APK and preserves the existing APK`() {
        val apk = folder.newFile("koma.apk").apply { writeText("previous APK") }
        val http =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val body =
                        object : ResponseBody() {
                            private val stream =
                                object : Source {
                                        private var first = true

                                        override fun read(sink: Buffer, byteCount: Long): Long {
                                            if (!first)
                                                throw IOException("The response ended early")
                                            first = false
                                            sink.write(ByteArray(8192))
                                            return 8192
                                        }

                                        override fun timeout() = Timeout.NONE

                                        override fun close() = Unit
                                    }
                                    .buffer()

                            override fun contentLength() = 16_384L

                            override fun contentType(): MediaType? = null

                            override fun source() = stream
                        }
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(body)
                        .build()
                }
                .build()
        var received = 0L
        assertThrows(IOException::class.java) {
            downloadApk(http, "https://files.test/koma.apk", apk) { done, _ -> received = done }
        }
        assertEquals(8192L, received)
        assertEquals("previous APK", apk.readText())
        assertFalse(apk.resolveSibling("koma.apk.part").exists())
    }

    @Test
    fun `canceling a stalled response closes its socket and removes partial bytes`() = runBlocking {
        val apk = folder.root.resolve("koma.apk")
        val partial = apk.resolveSibling("koma.apk.part")
        val received = CompletableDeferred<Unit>()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val disconnected =
                async(Dispatchers.IO) {
                    server.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val request = socket.getInputStream().bufferedReader()
                        while (request.readLine()?.isNotEmpty() == true) {}
                        socket.getOutputStream().apply {
                            write("HTTP/1.1 200 OK\r\nContent-Length: 32768\r\n\r\n".toByteArray())
                            write(ByteArray(16_384))
                            flush()
                        }
                        request.read() == -1
                    }
                }
            val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.SECONDS).build()
            val transfer =
                launch(Dispatchers.IO) {
                    downloadApkCancellable(
                        client,
                        "http://127.0.0.1:${server.localPort}/apk",
                        apk,
                    ) { done, _ ->
                        if (done == 16_384L) received.complete(Unit)
                    }
                }
            withTimeout(5_000) {
                received.await()
                assertTrue(partial.length() > 0)
                transfer.cancelAndJoin()
                assertTrue(disconnected.await())
            }
            assertFalse(partial.exists())
            assertFalse(apk.exists())
        }
    }
}
