package com.vick.toycamera

import com.vick.toycamera.camera.EvRange
import com.vick.toycamera.camera.ExposurePlanner
import com.vick.toycamera.camera.FocusPlanner
import com.vick.toycamera.camera.FocusSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.exp

class FocusPlannerTest {
    /** Tiles at the given depths; null is a blank tile. */
    private fun scan(depths: List<Float?>) = FocusPlanner.scanSteps(10f).map { d ->
        FocusSample(d, FloatArray(depths.size) { t ->
            val peak = depths[t]
            if (peak == null) 8f else 10f + 200f * exp(-(d - peak) * (d - peak) / 3)
        })
    }

    private fun plan(depths: List<Float?>, current: Float, keep: Boolean = false, most: Int = 3) =
        FocusPlanner.plan(scan(depths), current, keep, 0.4f, most)

    @Test
    fun flatSceneNeedsOneDistance() {
        val stops = plan(List(192) { 1.5f }, 1.4f)
        assertEquals(1, stops.size)
        assertEquals(1.5f, stops[0], 0.2f)
    }

    @Test
    fun nearAndFarNeedTwoStartingWithTheOneInFocus() {
        val scene = List(192) { if (it < 60) 4.3f else 0.2f }
        val fromNear = plan(scene, 4.1f)
        assertEquals("$fromNear", 2, fromNear.size)
        assertEquals(4.3f, fromNear[0], 0.35f)
        assertEquals(0.2f, fromNear[1], 0.35f)
        assertEquals(0.2f, plan(scene, 0f)[0], 0.35f)
    }

    @Test
    fun blankAndStrayTilesAreIgnored() {
        val scene = List(192) { if (it < 100) null else if (it < 102) 7f else 1f }
        assertEquals(1, plan(scene, 1f).size)
        assertEquals(listOf(2f), plan(List(192) { null }, 2f))
    }

    @Test
    fun touchedDistanceIsKeptExactly() {
        val stops = plan(List(192) { if (it < 60) 5f else 0.5f }, 2.5f, keep = true)
        assertEquals(2.5f, stops[0])
        assertEquals(3, stops.size)
        assertTrue("$stops", stops.any { abs(it - 5f) < 0.4f } && stops.any { abs(it - 0.5f) < 0.4f })
    }

    @Test
    fun deepSceneStopsAtTheLimit() {
        val scene = List(192) { it * 9f / 191 }
        assertEquals(3, plan(scene, 0f).toSet().size)
        assertEquals(2, plan(scene, 0f, most = 2).size)
        assertEquals(listOf(0f), plan(scene, 0f, most = 1))
    }

    @Test
    fun chosenPointsAreAllUsedStartingWithTheFirst() {
        assertEquals(listOf(4f, 2f, 0.5f, 9f), FocusPlanner.fromPoints(listOf(4f, 9f, 0.5f, 2f), 0.4f))
        assertEquals(listOf(3f, 3.3f), FocusPlanner.fromPoints(listOf(3f, 3.3f), 0.4f))
        assertEquals(listOf(2f), FocusPlanner.fromPoints(listOf(2f), 0.4f))
    }

    @Test
    fun chosenPointsAtTheSameDistanceShareOnePhoto() {
        assertEquals(listOf(2f, 6f), FocusPlanner.fromPoints(listOf(2f, 2.05f, 6f, 5.95f), 0.4f))
    }

    @Test
    fun smallFarBackgroundIsNotForgotten() {
        val stops = plan(List(150) { if (it < 8) 0.5f else 4.5f + (it - 8) * 5.5f / 141 }, 10f)
        assertTrue("$stops", stops.any { it < 1.2f } && stops.any { it > 7.5f })
    }

    @Test
    fun sharpPictureScoresHigher() {
        val sharp = ByteArray(640 * 480) { if ((it / 4 + it / 640 / 4) % 2 == 0) 60 else 100 }
        val flat = ByteArray(640 * 480) { 80 }
        assertTrue(FocusPlanner.sharpness(sharp, 640, 480).min() > 100)
        assertEquals(0f, FocusPlanner.sharpness(flat, 640, 480).max())
    }

    @Test
    fun oneShotIsTheNormalExposure() = assertEquals(listOf(0.0), ExposurePlanner.steps(EvRange(2, 2), 1))
}
