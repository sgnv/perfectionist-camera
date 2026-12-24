package com.vick.toycamera

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import com.vick.toycamera.ui.ZoomState
import org.junit.Assert.assertEquals
import org.junit.Test

class ZoomStateTest {
    private val view = Size(1000f, 2000f)
    private val fitted = ZoomState.fit(3000, 4000, view)

    private fun ZoomState.step(centroid: Offset = Offset.Zero, pan: Offset = Offset.Zero, zoom: Float = 1f) =
        transform(centroid, pan, zoom, view, fitted)

    @Test fun fitsInsideTheView() {
        assertEquals(1000f, fitted.width, 0.1f)
        assertEquals(1333.3f, fitted.height, 0.1f)
    }

    @Test fun scaleStaysWithinLimits() {
        assertEquals(1f, ZoomState().step(zoom = 0.2f).scale, 0f)
        assertEquals(ZoomState.MAX_SCALE, ZoomState().step(zoom = 50f).scale, 0f)
    }

    @Test fun pointUnderFingersStaysPut() {
        val before = ZoomState(3f, Offset(100f, -50f))
        val finger = Offset(200f, 150f)
        val after = before.step(centroid = finger, zoom = 1.5f)
        val a = (finger - before.offset) / before.scale
        val b = (finger - after.offset) / after.scale
        assertEquals(a.x, b.x, 0.01f)
        assertEquals(a.y, b.y, 0.01f)
    }

    @Test fun panFollowsFingerThenStopsAtEdges() {
        val zoomed = ZoomState(2f)
        assertEquals(30f, zoomed.step(centroid = Offset(80f, 0f), pan = Offset(30f, 0f)).offset.x, 0.01f)
        val far = zoomed.step(pan = Offset(9999f, -9999f)).offset
        assertEquals(500f, far.x, 0.1f)
        assertEquals(-333.3f, far.y, 0.1f)
    }

    @Test fun cannotPanUnzoomedAndZoomingOutRecentres() {
        assertEquals(Offset.Zero, ZoomState().step(pan = Offset(300f, 300f)).offset)
        assertEquals(ZoomState(), ZoomState(4f, Offset(900f, 500f)).step(zoom = 0.1f))
    }
}
