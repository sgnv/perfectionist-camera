package com.vick.toycamera

import com.vick.toycamera.fusion.Aligner
import com.vick.toycamera.fusion.ExposureFusion
import com.vick.toycamera.fusion.Gray
import com.vick.toycamera.fusion.Transform
import com.vick.toycamera.fusion.YuvImageData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import java.util.Random

class FusionTest {
    private val w = 1200
    private val h = 900

    /** Smooth random texture, about 0.5..1.5. */
    private val noise = Random(7).let { r -> Array(3) { FloatArray(128 * 128) { r.nextFloat() } } }

    private fun texture(x: Double, y: Double): Double {
        var v = 0.0
        for ((i, scale) in doubleArrayOf(9.0, 23.0, 61.0).withIndex()) {
            val fx = x / scale + 1000
            val fy = y / scale + 1000
            val ix = fx.toInt(); val iy = fy.toInt()
            val ax = fx - ix; val ay = fy - iy
            fun n(a: Int, b: Int) = noise[i][(b and 127) * 128 + (a and 127)].toDouble()
            v += (n(ix, iy) * (1 - ax) + n(ix + 1, iy) * ax) * (1 - ay) + (n(ix, iy + 1) * (1 - ax) + n(ix + 1, iy + 1) * ax) * ay
        }
        return 0.5 + v / 3
    }

    private fun isSubject(x: Double, y: Double) = y > 250 && abs(x - 600) < 260

    /** Backlit: dark subject at 0.03, sky at 1.8 (1.0 clips). */
    private fun backlit(x: Double, y: Double) = texture(x, y) * if (isSubject(x, y)) 0.03 else 1.8

    private fun shoot(ev: Double, t: Transform = Transform.Identity, seed: Long = 1, scene: (Double, Double) -> Double): YuvImageData {
        val r = Random(seed)
        val y = ByteArray(w * h)
        // t maps reference to source, so invert it to know which scene point lands on a source pixel.
        val d = t.a * t.a + t.b * t.b
        for (py in 0 until h) for (px in 0 until w) {
            val u = px - (w - 1) / 2.0 - t.tx
            val v = py - (h - 1) / 2.0 - t.ty
            val x = (t.a * u + t.b * v) / d + (w - 1) / 2.0
            val yy = (-t.b * u + t.a * v) / d + (h - 1) / 2.0
            val linear = (scene(x, yy) * 2.0.pow(ev)).coerceIn(0.0, 1.0)
            y[py * w + px] = (255 * linear.pow(1 / 2.2) + r.nextGaussian() * 1.2).toInt().coerceIn(0, 255).toByte()
        }
        val c = ByteArray(w / 2 * (h / 2)) { 128.toByte() }
        return YuvImageData(w, h, y, c, c.copyOf())
    }

    private fun region(img: YuvImageData, x0: Int, y0: Int, x1: Int, y1: Int): Pair<Double, Double> {
        var s = 0.0; var ss = 0.0; var n = 0
        for (y in y0 until y1) for (x in x0 until x1) {
            val v = (img.y[y * w + x].toInt() and 255).toDouble()
            s += v; ss += v * v; n++
        }
        return s / n to sqrt(ss / n - s / n * (s / n))
    }

    @Test
    fun backlitSceneGainsDetailInSkyAndSubject() {
        val base = shoot(0.0, seed = 1, scene = ::backlit)
        val r = ExposureFusion.merge(mutableListOf(base, shoot(-3.0, seed = 2, scene = ::backlit), shoot(3.0, seed = 3, scene = ::backlit)))
        assertEquals(0, r.droppedFrames)
        val (skyBefore, skyDetailBefore) = region(base, 50, 50, 1150, 200)
        val (skyAfter, skyDetailAfter) = region(r.image, 50, 50, 1150, 200)
        val (subBefore, subDetailBefore) = region(base, 420, 400, 780, 850)
        val (subAfter, subDetailAfter) = region(r.image, 420, 400, 780, 850)
        println("sky $skyBefore/$skyDetailBefore -> $skyAfter/$skyDetailAfter, subject $subBefore/$subDetailBefore -> $subAfter/$subDetailAfter")
        assertTrue(skyAfter < skyBefore - 15 && skyDetailAfter > skyDetailBefore * 1.5)
        assertTrue(subAfter > subBefore + 25 && subDetailAfter > subDetailBefore * 1.2)
        assertTrue("sky must stay brighter than the subject", skyAfter > subAfter)
    }

    @Test
    fun identicalFramesStayUnchanged() {
        val base = shoot(-1.0, scene = ::texture)
        val r = ExposureFusion.merge(mutableListOf(base, shoot(-1.0, scene = ::texture), shoot(-1.0, scene = ::texture)))
        assertEquals(3, r.usedFrames)
        val worst = base.y.indices.maxOf { abs((base.y[it].toInt() and 255) - (r.image.y[it].toInt() and 255)) }
        assertTrue("worst difference $worst", worst <= 2)
    }

    @Test
    fun recoversShiftAndRotation() {
        val base = shoot(0.0, scene = ::backlit)
        val ref = Aligner.Pyramid(Gray(w, h, base.y))
        for ((deg, tx, ty) in listOf(Triple(0.0, 0.0, 0.0), Triple(0.0, 37.0, -22.0), Triple(0.7, -14.5, 9.3), Triple(-1.2, 25.0, 30.0))) {
            val rad = Math.toRadians(deg)
            val truth = Transform(cos(rad), sin(rad), tx, ty)
            for (ev in listOf(-2.0, 2.0)) {
                val got = Aligner.align(ref, Aligner.Pyramid(Gray(w, h, shoot(ev, truth, 5, ::backlit).y)))
                assertNotNull("no match for $truth at $ev", got)
                // Error at the corners, where rotation mistakes are largest.
                val worst = listOf(-600.0 to -450.0, 600.0 to -450.0, -600.0 to 450.0, 600.0 to 450.0).maxOf { (x, y) ->
                    maxOf(abs((got!!.a - truth.a) * x - (got.b - truth.b) * y + got.tx - tx),
                        abs((got.b - truth.b) * x + (got.a - truth.a) * y + got.ty - ty))
                }
                println("$truth ev=$ev corner error $worst")
                assertTrue("corner error $worst for $truth at $ev", worst < 1.0)
            }
        }
    }

    @Test
    fun unrelatedFramesAreDropped() {
        val base = shoot(0.0, scene = ::texture)
        val other = shoot(0.0, seed = 9) { x, y -> texture(y * 1.7 + 5000, x * 0.6 + 9000) }
        val r = ExposureFusion.merge(mutableListOf(base, other))
        assertEquals(1, r.droppedFrames)
        assertTrue(r.image === base)
    }

    @Test
    fun movingObjectLeavesNoGhost() {
        fun scene(cx: Double) = { x: Double, y: Double ->
            if (abs(x - cx) < 60 && abs(y - 450) < 60) 0.02 else 0.35 * texture(x, y)
        }
        val base = shoot(0.0, seed = 1, scene = scene(400.0))
        val still = ExposureFusion.merge(mutableListOf(base,
            shoot(-2.0, seed = 2, scene = scene(400.0)), shoot(2.0, seed = 3, scene = scene(400.0)))).image
        val movedResult = ExposureFusion.merge(mutableListOf(base,
            shoot(-2.0, seed = 2, scene = scene(700.0)), shoot(2.0, seed = 3, scene = scene(800.0))))
        assertEquals(0, movedResult.droppedFrames)
        val moved = movedResult.image
        for (cx in listOf(700, 800)) {
            val a = region(base, cx - 40, 410, cx + 40, 490).first
            val s = region(still, cx - 40, 410, cx + 40, 490).first
            val m = region(moved, cx - 40, 410, cx + 40, 490).first
            println("at $cx: base $a, still $s, moved $m")
            assertTrue("ghost at $cx", abs(m - s) < 20 && abs(m - a) < 25)
        }
    }

}
