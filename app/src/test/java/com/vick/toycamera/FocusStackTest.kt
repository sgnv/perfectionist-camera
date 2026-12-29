package com.vick.toycamera

import com.vick.toycamera.fusion.Aligner
import com.vick.toycamera.fusion.ExposureFusion
import com.vick.toycamera.fusion.FocusStack
import com.vick.toycamera.fusion.Gray
import com.vick.toycamera.fusion.Transform
import com.vick.toycamera.fusion.YuvImageData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin

class FocusStackTest {
    private val w = 1200
    private val h = 900
    private val noise = Random(3).let { r -> Array(3) { FloatArray(256 * 256) { r.nextFloat() } } }

    /** Random texture with fine detail, about 0.5..1.5. */
    private fun texture(x: Double, y: Double): Double {
        var v = 0.0
        for ((i, scale) in doubleArrayOf(3.5, 11.0, 47.0).withIndex()) {
            val fx = x / scale + 1000
            val fy = y / scale + 1000
            val ix = fx.toInt(); val iy = fy.toInt()
            val ax = fx - ix; val ay = fy - iy
            fun n(a: Int, b: Int) = noise[i][(b and 255) * 256 + (a and 255)].toDouble()
            v += (n(ix, iy) * (1 - ax) + n(ix + 1, iy) * ax) * (1 - ay) + (n(ix, iy + 1) * (1 - ax) + n(ix + 1, iy + 1) * ax) * ay
        }
        return 0.5 + v / 3
    }

    private fun isNear(x: Double, y: Double) = hypot(x - 600, y - 500) < 260

    /** A near disc in front of a far background, with a small dark thing at [mover]. */
    private fun scene(nearLight: Double = 0.25, farLight: Double = 0.35, mover: Double? = null) = { x: Double, y: Double ->
        when {
            mover != null && abs(x - mover) < 50 && abs(y - 120) < 50 -> 0.02
            isNear(x, y) -> nearLight * texture(x + 3000, y)
            else -> farLight * texture(x, y)
        }
    }

    private fun blur(src: DoubleArray, r: Int): DoubleArray {
        var a = src
        // Three passes come close to a round, smooth blur.
        repeat(3) {
            val b = DoubleArray(w * h)
            for (y in 0 until h) {
                var s = 0.0
                for (k in -r..r) s += a[y * w + k.coerceIn(0, w - 1)]
                for (x in 0 until w) {
                    b[y * w + x] = s / (2 * r + 1)
                    s += a[y * w + minOf(w - 1, x + r + 1)] - a[y * w + maxOf(0, x - r)]
                }
            }
            val c = DoubleArray(w * h)
            for (x in 0 until w) {
                var s = 0.0
                for (k in -r..r) s += b[k.coerceIn(0, h - 1) * w + x]
                for (y in 0 until h) {
                    c[y * w + x] = s / (2 * r + 1)
                    s += b[minOf(h - 1, y + r + 1) * w + x] - b[maxOf(0, y - r) * w + x]
                }
            }
            a = c
        }
        return a
    }

    /** Photographs [scene] with either the near or the far part in focus. Blur happens in linear light, as in a lens. */
    private fun shoot(nearFocus: Boolean, ev: Double = 0.0, t: Transform = Transform.Identity, seed: Long = 1, blur: Int = 4, behind: ((Double, Double) -> Double)? = null,
                      scene: (Double, Double) -> Double = scene()): YuvImageData {
        val d = t.a * t.a + t.b * t.b
        val light = DoubleArray(w * h)
        val near = DoubleArray(w * h)
        val back = DoubleArray(w * h)
        for (py in 0 until h) for (px in 0 until w) {
            val u = px - (w - 1) / 2.0 - t.tx
            val v = py - (h - 1) / 2.0 - t.ty
            val x = (t.a * u + t.b * v) / d + (w - 1) / 2.0
            val y = (-t.b * u + t.a * v) / d + (h - 1) / 2.0
            light[py * w + px] = scene(x, y)
            if (behind != null) back[py * w + px] = behind(x, y)
            near[py * w + px] = if (isNear(x, y)) 1.0 else 0.0
        }
        // With [behind], light passes the outline as it does in a lens: a sharp subject does not glow into its surroundings.
        val soft = blur(if (behind != null && nearFocus) back else light, blur)
        val spill = if (behind != null && !nearFocus) blur(DoubleArray(w * h) { near[it] * light[it] }, blur) else null
        val mask = if (nearFocus) near else blur(near, blur)
        val r = Random(seed)
        val out = ByteArray(w * h) {
            val a = mask[it]
            val v = if (spill != null) spill[it] + (1 - a) * back[it] else if (nearFocus) a * light[it] + (1 - a) * soft[it] else a * soft[it] + (1 - a) * light[it]
            (255 * (v * 2.0.pow(ev)).coerceIn(0.0, 1.0).pow(1 / 2.2) + r.nextGaussian() * 1.2).toInt().coerceIn(0, 255).toByte()
        }
        val c = ByteArray(w * h / 4) { 128.toByte() }
        return YuvImageData(w, h, out, c, c.copyOf())
    }

    private fun value(img: YuvImageData, i: Int) = img.y[i].toInt() and 255

    /** Mean strength of pixel-scale detail. */
    private fun detail(img: YuvImageData, x0: Int, y0: Int, x1: Int, y1: Int): Double {
        var s = 0.0
        for (y in y0 until y1) for (x in x0 until x1) {
            val i = y * w + x
            s += abs(value(img, i + 2) - value(img, i)) + abs(value(img, i + 2 * w) - value(img, i))
        }
        return s / ((y1 - y0) * (x1 - x0))
    }

    private fun mean(img: YuvImageData, x0: Int, y0: Int, x1: Int, y1: Int): Double {
        var s = 0.0
        for (y in y0 until y1) for (x in x0 until x1) s += value(img, y * w + x)
        return s / ((y1 - y0) * (x1 - x0))
    }

    private val handheld = Math.toRadians(0.6).let { Transform(1.03 * cos(it), 1.03 * sin(it), 14.0, -9.0) }

    @Test
    fun bothPartsComeOutSharp() {
        for (t in listOf(Transform.Identity, handheld)) for (nearFirst in listOf(true, false)) {
            val first = shoot(nearFirst, seed = 1)
            val second = shoot(!nearFirst, t = t, seed = 2)
            // The same view as the first picture, so that both can be measured in the same places.
            val sharpNear = if (nearFirst) first else shoot(true, seed = 4)
            val sharpFar = if (nearFirst) shoot(false, seed = 4) else first
            val r = FocusStack.merge(mutableListOf(first, second))
            assertEquals(0, r.droppedImages)
            val near = detail(r.image, 450, 350, 750, 650) / detail(sharpNear, 450, 350, 750, 650)
            val far = detail(r.image, 60, 60, 1100, 200) / detail(sharpFar, 60, 60, 1100, 200)
            val single = if (nearFirst) detail(first, 60, 60, 1100, 200) / detail(sharpFar, 60, 60, 1100, 200)
                else detail(first, 450, 350, 750, 650) / detail(sharpNear, 450, 350, 750, 650)
            println("nearFirst=$nearFirst moved=${t != Transform.Identity}: near $near far $far, blurred part before $single")
            assertTrue("near $near far $far", near > 0.85 && far > 0.85)
            assertTrue("the test scene must start out blurred: $single", single < 0.6)
        }
    }

    /** Average difference from [ideal] in a ring around the outline of the disc, from [from] to [to] pixels outside it. */
    private fun ringError(img: YuvImageData, ideal: YuvImageData, from: Int, to: Int): Double {
        var s = 0.0
        var n = 0
        for (y in 0 until h) for (x in 0 until w) {
            val d = hypot(x - 600.0, y - 500.0) - 260
            if (d < from || d >= to) continue
            s += abs(value(img, y * w + x) - value(ideal, y * w + x))
            n++
        }
        return s / n
    }

    /** Everything sharp at once, which no single photo can be. */
    private fun ideal(scene: (Double, Double) -> Double) = YuvImageData(w, h,
        ByteArray(w * h) { (255 * scene((it % w).toDouble(), (it / w).toDouble()).coerceIn(0.0, 1.0).pow(1 / 2.2)).toInt().toByte() },
        ByteArray(w * h / 4), ByteArray(w * h / 4))

    @Test
    fun outlinesStayClean() {
        for (blur in listOf(4, 12)) for ((nearLight, farLight) in listOf(0.25 to 0.35, 0.05 to 0.6, 0.6 to 0.05)) {
            val s = scene(nearLight, farLight)
            val behind = { x: Double, y: Double -> farLight * texture(x, y) }
            val want = ideal(s)
            val near = shoot(true, seed = 1, blur = blur, behind = behind, scene = s)
            val far = shoot(false, seed = 2, blur = blur, behind = behind, scene = s)
            // The nearest first, as the app does it.
            val got = FocusStack.merge(mutableListOf(near, far)).image
            for ((a, b) in listOf(-24 to -8, -8 to 0, 0 to 8, 8 to 24, 24 to 60)) {
                val merged = ringError(got, want, a, b)
                val best = minOf(ringError(near, want, a, b), ringError(far, want, a, b))
                println("outline blur=$blur light=$nearLight/$farLight $a..$b: %.1f, best photo %.1f".format(merged, best))
                assertTrue("$a..$b is off by $merged, a single photo only by $best", merged < best + 5)
            }
        }
    }

    @Test
    fun fivePicturesWorkTogether() {
        val images = MutableList(5) { shoot(it % 2 == 0, t = if (it == 0) Transform.Identity else handheld, seed = it + 1L) }
        val sharpFar = shoot(false, seed = 9)
        val sharpNear = images[0]
        val r = FocusStack.merge(images)
        assertEquals(0, r.droppedImages)
        assertTrue(detail(r.image, 450, 350, 750, 650) > 0.85 * detail(sharpNear, 450, 350, 750, 650))
        assertTrue(detail(r.image, 60, 60, 1100, 200) > 0.85 * detail(sharpFar, 60, 60, 1100, 200))
    }

    /** Pixels between where [got] and [truth] put the corner they disagree about most. */
    private fun cornerError(got: Transform, truth: Transform) =
        listOf(-600.0 to -450.0, 600.0 to -450.0, -600.0 to 450.0, 600.0 to 450.0).maxOf { (x, y) ->
            hypot((got.a - truth.a) * x - (got.b - truth.b) * y + got.tx - truth.tx,
                (got.b - truth.b) * x + (got.a - truth.a) * y + got.ty - truth.ty)
        }

    @Test
    fun blurredOutlinesDoNotUpsetAlignment() {
        for (blur in listOf(4, 12)) for ((nearLight, farLight) in listOf(0.25 to 0.35, 0.05 to 0.6, 0.6 to 0.05)) for (truth in listOf(Transform.Identity, handheld)) {
            val s = scene(nearLight, farLight)
            val behind = { x: Double, y: Double -> farLight * texture(x, y) }
            for (nearFirst in listOf(true, false)) {
                val p = Aligner.Pyramid(Gray(w, h, shoot(nearFirst, seed = 1, blur = blur, behind = behind, scene = s).y))
                val q = Aligner.Pyramid(Gray(w, h, shoot(!nearFirst, t = truth, seed = 2, blur = blur, behind = behind, scene = s).y))
                val got = Aligner.alignFocus(p, q)
                assertNotNull(got)
                val error = cornerError(got!!, truth)
                println("alignment blur=$blur light=$nearLight/$farLight moved=${truth != Transform.Identity} nearFirst=$nearFirst: %.2f".format(error))
                // A blurred bright subject on black hides where its outline is; that one only has to stay usable.
                if (nearLight / farLight < 2 || blur == 4) assertTrue("off by $error", error < 2)
            }
        }
    }

    @Test
    fun findsSizeDifference() {
        val got = Aligner.alignFocus(Aligner.Pyramid(Gray(w, h, shoot(true).y)),
            Aligner.Pyramid(Gray(w, h, shoot(false, t = handheld, seed = 2).y)))
        assertNotNull(got)
        val worst = cornerError(got!!, handheld)
        println("size difference: corner error $worst")
        assertTrue("corner error $worst", worst < 1.0)
    }

    @Test
    fun movingObjectLeavesNoGhost() {
        val first = shoot(true, seed = 1, scene = scene(mover = 300.0))
        val r = FocusStack.merge(mutableListOf(first, shoot(false, seed = 2, scene = scene(mover = 850.0))))
        assertEquals(0, r.droppedImages)
        for (x in listOf(300, 850)) {
            val want = mean(first, x - 35, 85, x + 35, 155)
            val got = mean(r.image, x - 35, 85, x + 35, 155)
            println("mover at $x: first $want, merged $got")
            assertEquals(want, got, 8.0)
        }
    }

    @Test
    fun unrelatedPictureIsDropped() {
        val first = shoot(true)
        val r = FocusStack.merge(mutableListOf(first, shoot(false, seed = 2) { x, y -> 0.3 * texture(y * 1.7 + 5000, x * 0.6 + 9000) }))
        assertEquals(1, r.droppedImages)
        assertTrue(r.image === first)
    }

    @Test
    fun worksTogetherWithExposures() {
        // Dark near subject in front of a background that clips.
        val scene = scene(nearLight = 0.03, farLight = 1.6)
        fun group(near: Boolean, t: Transform, seed: Long) = ExposureFusion.merge(
            listOf(0.0, -2.0, 2.0).mapIndexedTo(ArrayList()) { n, ev -> shoot(near, ev, t, seed + n, scene = scene) }, anchor = false)
        val normal = shoot(true, seed = 10, scene = scene)
        val near = group(true, Transform.Identity, 10)
        val far = group(false, handheld, 20)
        assertEquals(0, near.droppedFrames + far.droppedFrames)
        val r = FocusStack.merge(mutableListOf(near.image, far.image))
        ExposureFusion.anchorTones(r.image, Gray(w, h, normal.y).histogram())
        assertEquals(0, r.droppedImages)
        val sharpFar = group(false, Transform.Identity, 30).image
        val farDetail = detail(r.image, 60, 60, 1100, 200)
        println("far detail: normal ${detail(normal, 60, 60, 1100, 200)}, merged $farDetail, best ${detail(sharpFar, 60, 60, 1100, 200)}; " +
            "near brightness ${mean(normal, 450, 350, 750, 650)} -> ${mean(r.image, 450, 350, 750, 650)}")
        assertTrue(farDetail > 0.8 * detail(sharpFar, 60, 60, 1100, 200))
        assertTrue(mean(r.image, 450, 350, 750, 650) > mean(normal, 450, 350, 750, 650) + 15)
        assertTrue(detail(r.image, 450, 350, 750, 650) > detail(normal, 450, 350, 750, 650))
    }

    @Test
    fun singleExposurePassesThrough() {
        val only = shoot(true)
        val r = ExposureFusion.merge(mutableListOf(only))
        assertTrue(r.image === only && r.droppedFrames == 0 && r.usedFrames == 1)
    }
}
