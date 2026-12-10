package app.koma.reader

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import app.koma.KomaApplication
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class StripBandsTest {
    private val context
        get() = RuntimeEnvironment.getApplication() as KomaApplication

    @Test
    fun `a page loaded in bands draws whole from bitmaps no taller than a band`() = runBlocking {
        val page =
            Bitmap.createBitmap(3, 2500, Bitmap.Config.ARGB_8888).apply {
                for (y in 0 until height) {
                    for (x in 0 until width) setPixel(x, y, Color.rgb(y % 256, y / 256, x * 80))
                }
            }
        val png =
            ByteArrayOutputStream()
                .also { page.compress(Bitmap.CompressFormat.PNG, 100, it) }
                .toByteArray()
        val result =
            context.container.images.execute(
                ImageRequest.Builder(context)
                    .data(png)
                    .allowHardware(false)
                    .memoryCachePolicy(CachePolicy.DISABLED)
                    .inBands()
                    .build()
            )
        val image = (result as SuccessResult).image as BandedImage
        assertTrue(image.bands.all { it.height <= BandHeight })
        assertTrue(image.bands.none { it.isMutable })
        val drawn = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
        image.draw(Canvas(drawn))
        assertTrue(drawn.sameAs(page))
    }
}
