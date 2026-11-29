package app.koma.update

import app.koma.data.HttpException
import app.koma.data.httpClient
import app.koma.testing.FakeNetwork
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test

private const val LATEST = "https://api.github.com/repos/antoine-bouteiller/koma/releases/latest"

class NewerReleaseTest {
    @get:Rule val network = FakeNetwork()
    private val http = httpClient().newBuilder().addInterceptor(network).build()

    private fun latest(tag: String, vararg assets: String = arrayOf("koma.apk")) {
        val list =
            assets.joinToString(",") {
                """{"name":"$it","browser_download_url":"https://example.com/$it"}"""
            }
        network.answer(LATEST, 200, """{"tag_name":"$tag","assets":[$list]}""")
    }

    private val abis = listOf("arm64-v8a", "armeabi-v7a")

    @Test
    fun `a newer stable release is offered, asking GitHub as koma`() {
        latest("v0.2.0")
        assertEquals(
            Release("0.2.0", "https://example.com/koma.apk"),
            newerRelease(http, "0.1.0", abis),
        )
        assertEquals("koma", network.requests.single().headers["User-Agent"])
    }

    @Test
    fun `the APK for the device's most preferred ABI is offered, else the universal one`() {
        latest("v0.2.0", "koma.apk", "koma-armeabi-v7a.apk", "koma-arm64-v8a.apk")
        assertEquals(
            "https://example.com/koma-arm64-v8a.apk",
            newerRelease(http, "0.1.0", abis)?.url,
        )
        latest("v0.2.0", "koma.apk", "koma-arm64-v8a.apk")
        assertEquals(
            "https://example.com/koma.apk",
            newerRelease(http, "0.1.0", listOf("x86_64", "x86"))?.url,
        )
    }

    @Test
    fun `the installed release or an older one is not offered`() {
        latest("v0.1.0")
        assertNull(newerRelease(http, "0.1.0", abis))
        assertNull(newerRelease(http, "0.2.0-beta.1", abis))
    }

    @Test
    fun `no release yet offers nothing`() {
        network.answer(LATEST, 404, """{"message":"Not Found"}""")
        assertNull(newerRelease(http, "0.1.0", abis))
    }

    @Test
    fun `a release without koma apk or a failing GitHub is an error`() {
        latest("v9.0.0", "other.apk", "koma-x86_64.apk")
        assertThrows(IOException::class.java) { newerRelease(http, "0.1.0", abis) }
        network.answer(LATEST, 500, "{}")
        assertEquals(
            500,
            assertThrows(HttpException::class.java) { newerRelease(http, "0.1.0", abis) }.status,
        )
    }
}
