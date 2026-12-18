package app.koma.reader

import androidx.compose.animation.core.animate
import androidx.compose.foundation.MutatorMutex
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.util.lerp
import kotlin.math.abs

/** How far a page or strip is zoomed in about its center, and how far it has panned. */
@Stable
class Zoom {
    var scale by mutableFloatStateOf(1f)
        private set

    var offset by mutableStateOf(Offset.Zero)
        private set

    private val animation = MutatorMutex()

    /** Scales by [factor] about [centroid], then pans by [pan], over a viewport of [size]. */
    fun transform(centroid: Offset, pan: Offset, factor: Float, size: IntSize) {
        val next = (scale * factor).coerceIn(1f, MaxZoom)
        val fromCenter = centroid - Offset(size.width / 2f, size.height / 2f)
        offset = clamp(fromCenter - (fromCenter - offset) * (next / scale) + pan, next, size)
        scale = next
    }

    /** Pans by [pan] as far as the zoomed content reaches, and answers how far it moved. */
    fun pan(pan: Offset, size: IntSize): Offset {
        val before = offset
        offset = clamp(offset + pan, scale, size)
        return offset - before
    }

    /** Zooms in about [point], or back out once zoomed in, over a viewport of [size]. */
    suspend fun toggle(point: Offset, size: IntSize) = animation.mutate {
        val fromScale = scale
        val fromOffset = offset
        val toScale = if (scale > 1f) 1f else DoubleTapZoom
        val center = Offset(size.width / 2f, size.height / 2f)
        val toOffset = clamp((center - point) * (toScale - 1), toScale, size)
        animate(0f, 1f) { fraction, _ ->
            scale = lerp(fromScale, toScale, fraction)
            offset = lerp(fromOffset, toOffset, fraction)
        }
    }

    suspend fun reset() = animation.mutate {
        scale = 1f
        offset = Offset.Zero
    }

    private fun clamp(offset: Offset, scale: Float, size: IntSize): Offset {
        val x = (scale - 1) * size.width / 2
        val y = (scale - 1) * size.height / 2
        return Offset(offset.x.coerceIn(-x, x), offset.y.coerceIn(-y, y))
    }
}

private const val MaxZoom = 4f
private const val DoubleTapZoom = 2f

/** Draws the content as [zoom] has it. */
fun Modifier.zoomed(zoom: Zoom): Modifier = graphicsLayer {
    scaleX = zoom.scale
    scaleY = zoom.scale
    translationX = zoom.offset.x
    translationY = zoom.offset.y
}

/**
 * Two fingers zoom a page; once zoomed, one finger pans it. A swipe that finds the page already at
 * its edge is left to the pager, which turns the page.
 */
fun Modifier.zoomablePage(zoom: Zoom): Modifier =
    pointerInput(zoom) {
        zoomGestures(zoom, PointerEventPass.Main) { event, pan ->
            val moved = zoom.pan(pan, size)
            val along = if (abs(pan.x) >= abs(pan.y)) moved.x else moved.y
            if (along != 0f) event.changes.forEach { it.consume() }
        }
    }

/**
 * Two fingers zoom a strip, before its list can scroll; once zoomed, a sideways swipe the list has
 * left alone pans it across.
 */
fun Modifier.zoomableStrip(zoom: Zoom): Modifier =
    pointerInput(zoom) { zoomGestures(zoom, PointerEventPass.Initial) { _, _ -> } }
        .pointerInput(zoom) {
            zoomGestures(zoom, PointerEventPass.Main, pinch = false) { event, pan ->
                if (zoom.pan(Offset(pan.x, 0f), size).x != 0f) {
                    event.changes.forEach { it.consume() }
                }
            }
        }

/**
 * Applies pinches to [zoom] when [pinch], and hands [onPan] each one-finger move past the touch
 * slop while zoomed in.
 */
private suspend fun PointerInputScope.zoomGestures(
    zoom: Zoom,
    pass: PointerEventPass,
    pinch: Boolean = true,
    onPan: (PointerEvent, Offset) -> Unit,
) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = pass)
        var travel = Offset.Zero
        do {
            val event = awaitPointerEvent(pass)
            if (event.changes.any { it.isConsumed }) continue
            val fingers = event.changes.count { it.pressed }
            if (fingers > 1) {
                if (pinch) {
                    zoom.transform(
                        event.calculateCentroid(),
                        event.calculatePan(),
                        event.calculateZoom(),
                        size,
                    )
                    event.changes.forEach { it.consume() }
                }
            } else if (fingers == 1 && zoom.scale > 1f) {
                val pan = event.calculatePan()
                travel += pan
                // Short of the slop, the move may still be a tap.
                if (travel.getDistance() > viewConfiguration.touchSlop) onPan(event, pan)
            }
        } while (event.changes.any { it.pressed })
    }
}
