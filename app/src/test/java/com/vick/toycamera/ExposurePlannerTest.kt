package com.vick.toycamera

import com.vick.toycamera.camera.EvRange
import com.vick.toycamera.camera.Exposure
import com.vick.toycamera.camera.ExposurePlanner
import com.vick.toycamera.camera.SensorLimits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExposurePlannerTest {
    private val limits = SensorLimits(100_000, 1_000_000_000, 25, 3200)

    @Test
    fun hitsRequestedStopsInNormalLight() {
        val base = Exposure(5_000_000, 100)
        for (ev in listOf(-3.0, -1.5, 0.0, 1.5, 3.0)) {
            assertEquals(ev, ExposurePlanner.expose(base, ev, limits).evFrom(base), 0.05)
        }
    }

    @Test
    fun neverLeavesSensorLimits() {
        for (time in listOf(100_000L, 1_000_000L, 66_000_000L, 1_000_000_000L)) for (iso in listOf(25, 400, 3200, 6400)) {
            for (ev in listOf(-3.0, 0.0, 3.0)) {
                val e = ExposurePlanner.expose(Exposure(time, iso), ev, limits)
                assertTrue("$e", e.timeNs in limits.minTimeNs..limits.maxTimeNs && e.iso in limits.minIso..limits.maxIso)
            }
        }
    }

    @Test
    fun brightFrameStaysHandheld() {
        val e = ExposurePlanner.expose(Exposure(20_000_000, 200), 3.0, limits)
        assertTrue(e.timeNs <= 67_000_000 && e.iso > 200)
    }

    @Test
    fun backlightWidensTheRange() {
        val backlit = IntArray(256).also { it[255] = 30; it[20] = 50; it[128] = 20 }
        val flat = IntArray(256).also { it[128] = 100 }
        assertEquals(EvRange(3, 3), ExposurePlanner.autoRange(backlit))
        assertEquals(EvRange(1, 1), ExposurePlanner.autoRange(flat))
        assertEquals(listOf(0.0, -1.5, -3.0, 1.0, 2.0), ExposurePlanner.steps(EvRange(3, 2), 5))
    }
}
