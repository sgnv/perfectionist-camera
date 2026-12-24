package com.vick.toycamera.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size

/** How a photo is magnified. [offset] moves the photo's centre away from the centre of the view, in pixels. */
data class ZoomState(val scale: Float = 1f, val offset: Offset = Offset.Zero) {
    /**
     * Applies one step of a pinch or drag, keeping the point under the fingers in place.
     * [centroid] is where the fingers are now, measured from the centre of [view]. [fitted] is the photo's size at 1x.
     */
    fun transform(centroid: Offset, pan: Offset, zoom: Float, view: Size, fitted: Size): ZoomState {
        val newScale = (scale * zoom).coerceIn(1f, MAX_SCALE)
        val moved = centroid - (centroid - pan - offset) * (newScale / scale)
        // Never show empty space beyond an edge; a side that still fits stays centred.
        val limitX = ((fitted.width * newScale - view.width) / 2).coerceAtLeast(0f)
        val limitY = ((fitted.height * newScale - view.height) / 2).coerceAtLeast(0f)
        return ZoomState(newScale, Offset(moved.x.coerceIn(-limitX, limitX), moved.y.coerceIn(-limitY, limitY)))
    }

    companion object {
        const val MAX_SCALE = 8f

        /** The size of a [width] by [height] photo scaled to fit inside [view]. */
        fun fit(width: Int, height: Int, view: Size): Size {
            val s = minOf(view.width / width, view.height / height)
            return Size(width * s, height * s)
        }
    }
}
