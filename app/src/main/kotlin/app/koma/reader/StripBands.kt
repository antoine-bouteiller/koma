package app.koma.reader

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import coil3.BitmapImage
import coil3.Extras
import coil3.Image
import coil3.ImageLoader
import coil3.decode.DecodeResult
import coil3.decode.Decoder
import coil3.fetch.SourceFetchResult
import coil3.getExtra
import coil3.request.ImageRequest
import coil3.request.Options

/**
 * Decodes the page as bands of at most [BandHeight] rows, so the GPU uploads only the bands on
 * screen rather than every row of a page that shows at all.
 */
fun ImageRequest.Builder.inBands(): ImageRequest.Builder = apply {
    extras[InBands] = true
    memoryCacheKeyExtra("koma#bands", "true")
}

internal val InBands = Extras.Key(default = false)

internal const val BandHeight = 1024

/** A page drawn as [bands] stacked top to bottom. */
class BandedImage(val bands: List<Bitmap>) : Image {
    override val width = bands.first().width
    override val height = bands.sumOf { it.height }
    override val size = bands.sumOf { it.allocationByteCount.toLong() }
    override val shareable = true

    override fun draw(canvas: Canvas) {
        var top = 0f
        for (band in bands) {
            canvas.drawBitmap(band, 0f, top, BandPaint)
            top += band.height
        }
    }
}

// Antialiased, the row where two bands meet would blend with the backdrop into a seam.
private val BandPaint = Paint(Paint.FILTER_BITMAP_FLAG)

/** Splits the page [decoder] decodes into bands. */
class BandedDecoder(private val decoder: Decoder) : Decoder {
    override suspend fun decode(): DecodeResult? {
        val result = decoder.decode() ?: return null
        val page = (result.image as? BitmapImage)?.bitmap ?: return result
        if (page.height <= BandHeight) return result
        val bands =
            (0 until page.height step BandHeight).map { top ->
                val cut =
                    Bitmap.createBitmap(
                        page,
                        0,
                        top,
                        page.width,
                        minOf(BandHeight, page.height - top),
                    )
                // The renderer uploads every mutable bitmap a page draws before each frame, on
                // screen or not; an immutable one only once it shows. A cut comes out mutable.
                cut.copy(cut.config ?: Bitmap.Config.ARGB_8888, false).also {
                    if (it !== cut) cut.recycle()
                }
            }
        page.recycle()
        return DecodeResult(BandedImage(bands), result.isSampled)
    }

    /** Wraps the decoder after it for requests made [inBands], so it must precede the others. */
    class Factory : Decoder.Factory {
        override fun create(
            result: SourceFetchResult,
            options: Options,
            imageLoader: ImageLoader,
        ): Decoder? {
            if (!options.getExtra(InBands)) return null
            val components = imageLoader.components
            val next = components.decoderFactories.indexOf(this) + 1
            return components.newDecoder(result, options, imageLoader, next)?.first?.let {
                BandedDecoder(it)
            }
        }
    }
}
