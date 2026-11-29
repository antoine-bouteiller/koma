package app.koma.reader

import ca.mpreg.imagedecoder.ImageDecoder
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DecodeResult
import coil3.decode.DecodeUtils
import coil3.decode.Decoder
import coil3.decode.ImageSource
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import coil3.request.maxBitmapSize
import coil3.util.component1
import coil3.util.component2
import okio.Buffer
import okio.BufferedSource
import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.encodeUtf8

/**
 * Decodes AVIF, HEIF, JPEG XL and JPEG 2000 with the native libraries `ca.mpreg:imagedecoder`
 * bundles, as Mihon does. Android lacks some of them, and on some phones its AV1 decoders refuse
 * tall AVIF pages.
 */
class BundledImageDecoder(private val source: ImageSource, private val options: Options) : Decoder {
    override suspend fun decode(): DecodeResult =
        source.source().use { bytes ->
            ImageDecoder.open(bytes.inputStream()).use { image ->
                // Within maxBitmapSize, like Coil's own decoders, so a strip page stays drawable.
                val (width, height) =
                    DecodeUtils.computeDstSize(
                        image.width,
                        image.height,
                        options.size,
                        options.scale,
                        options.maxBitmapSize,
                    )
                val sampleSize =
                    DecodeUtils.calculateInSampleSize(
                        image.width,
                        image.height,
                        width,
                        height,
                        options.scale,
                    )
                DecodeResult(
                    image = image.decodeToBitmap(null, sampleSize).asImage(),
                    isSampled = sampleSize > 1,
                )
            }
        }

    class Factory : Decoder.Factory {
        override fun create(
            result: SourceFetchResult,
            options: Options,
            imageLoader: ImageLoader,
        ): Decoder? =
            if (isBundledFormat(result.source.source())) BundledImageDecoder(result.source, options)
            else null
    }
}

/**
 * Told from the header here: the library reads a whole file to name its format, and cannot load on
 * the JVM that runs the tests.
 */
private fun isBundledFormat(source: BufferedSource): Boolean {
    val head =
        source.peek().run {
            request(HeaderBytes)
            buffer.snapshot()
        }
    if (Signatures.any { head.startsWith(it) }) return true
    if (head.size < 12 || head.substring(4, 8) != Ftyp) return false
    val boxEnd = minOf(head.size.toLong(), Buffer().write(head, 0, 4).readInt().toLong())
    // The major brand, then, past the minor version, the compatible ones.
    return (sequenceOf(8) + (16 until boxEnd.toInt() step 4)).any {
        it + 4 <= boxEnd && head.substring(it, it + 4).utf8() in HeifBrands
    }
}

private const val HeaderBytes = 64L

private val Ftyp = "ftyp".encodeUtf8()

/** JPEG XL's codestream and container, then JPEG 2000's container and codestream. */
private val Signatures =
    listOf("ff0a", "0000000c4a584c200d0a870a", "0000000c6a5020200d0a870a", "ff4fff51").map {
        it.decodeHex()
    }

/** AVIF's and HEIF's, still and sequence. */
private val HeifBrands =
    setOf(
        "avif",
        "avis",
        "heic",
        "heix",
        "heim",
        "heis",
        "hevc",
        "hevx",
        "hevm",
        "hevs",
        "mif1",
        "msf1",
    )
