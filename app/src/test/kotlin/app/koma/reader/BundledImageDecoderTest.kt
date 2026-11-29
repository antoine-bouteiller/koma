package app.koma.reader

import app.koma.KomaApplication
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import okio.Buffer
import okio.ByteString.Companion.decodeHex
import okio.FileSystem
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class BundledImageDecoderTest {
    private val context
        get() = RuntimeEnvironment.getApplication() as KomaApplication

    @Test
    fun `AVIF, HEIF, JPEG XL and JPEG 2000 images decode with the bundled decoder`() {
        val headers =
            mapOf(
                // A 900x7458 Atsumaru page's, which Android's AV1 decoders refuse on some phones.
                "AVIF" to "0000001c6674797061766966000000006d696631617669666d696166",
                "HEIF" to "000000186674797068656963000000006d69663168656963",
                "JPEG XL" to "ff0a",
                "JPEG 2000" to "0000000c6a5020200d0a870a",
            )
        val loader = context.container.images
        for ((format, header) in headers) {
            val result =
                SourceFetchResult(
                    ImageSource(Buffer().write(header.decodeHex()), FileSystem.SYSTEM),
                    null,
                    DataSource.NETWORK,
                )
            val decoder = loader.components.newDecoder(result, Options(context), loader)?.first
            assertTrue("$format went to $decoder", decoder is BundledImageDecoder)
        }
    }
}
