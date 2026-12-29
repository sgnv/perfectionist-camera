package com.vick.toycamera.fusion

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Maps a reference pixel to a source pixel, both relative to the image centre:
 * sx = a*x - b*y + tx, sy = b*x + a*y + ty.
 */
data class Transform(val a: Double, val b: Double, val tx: Double, val ty: Double) {
    companion object {
        val Identity = Transform(1.0, 0.0, 0.0, 0.0)
    }
}

/**
 * Finds the handheld movement (shift and rotation) between two differently exposed frames.
 * The darker frame is first brightened to match the other, so whatever is clipped in one becomes
 * flat in both. The whole picture is then lined up from small copies to large ones, which still
 * works when the sky is blown out and the subject is nearly black.
 */
object Aligner {
    private const val MAX_ROTATION = 0.06
    private const val MAX_ZOOM = 0.1
    private const val MIN_SIMILARITY = 0.7

    class Pyramid(luma: Gray) {
        /** Index 0 is full size, each next level is half. */
        val levels: List<Gray> = buildList {
            add(luma)
            while (minOf(last().width, last().height) >= 80) add(last().half())
        }
    }

    /**
     * Returns null when the frames cannot be matched reliably.
     */
    fun align(reference: Pyramid, source: Pyramid): Transform? {
        val top = reference.levels.lastIndex
        val sketch = minOf(2, top)
        // First on small copies. Then again with brightness matched only where the two frames overlap,
        // because scenery entering at the edges would otherwise throw the matching off.
        val (r0, s0) = matchTones(reference.levels[sketch], source.levels[sketch], reference, source, Transform.Identity)
        var t = coarseShift(r0.levels.last(), s0.levels.last())
        t = refineDown(r0, s0, t, r0.levels.lastIndex, 0, zoom = false) ?: return null

        val scale = (1 shl sketch).toDouble()
        val fullShift = t.copy(tx = t.tx * scale, ty = t.ty * scale)
        val (ref, src) = matchTones(reference.levels[0], source.levels[0], reference, source, fullShift)
        t = refineToFull(ref, src, t, sketch, zoom = false) ?: return null
        return t.takeIf { plausible(ref, src, it) }
    }

    /**
     * Like [align] for frames of equal brightness that are focused at different distances. Also looks for a
     * difference in size, which appears when the lens focuses elsewhere.
     *
     * Works in linear light: there, blur spreads evenly to both sides of an outline. In the photo's own tones, or after
     * matching the tones of a blurred frame to a sharp one, bright things seem to grow, which looks like a change of size.
     */
    fun alignFocus(reference: Pyramid, source: Pyramid): Transform? {
        val ref = Pyramid(remap(reference.levels[0], LINEAR))
        val src = Pyramid(remap(source.levels[0], LINEAR))
        val t = refineToFull(ref, src, coarseShift(ref.levels.last(), src.levels.last()), ref.levels.lastIndex, zoom = true)
        return t?.takeIf { plausible(reference, source, it) }
    }

    private val LINEAR = IntArray(256) { (255 * (it / 255.0).pow(2.2)).roundToInt() }

    /** Refines [start], given in pixels of level [from], and returns it in pixels of the full size. */
    private fun refineToFull(ref: Pyramid, src: Pyramid, start: Transform, from: Int, zoom: Boolean): Transform? {
        // Half size is precise enough on large photos, because positions are found to a fraction of a pixel.
        val finest = if (ref.levels[1].width >= 1000) 1 else 0
        val t = refineDown(ref, src, start, from, finest, zoom) ?: return null
        return if (finest == 1) t.copy(tx = t.tx * 2, ty = t.ty * 2) else t
    }

    /** Whether [t] is a movement a hand can make, and the frames really look alike after it. */
    private fun plausible(ref: Pyramid, src: Pyramid, t: Transform): Boolean {
        val full = ref.levels[0]
        if (abs(t.b) > MAX_ROTATION || hypot(t.tx, t.ty) > max(full.width, full.height) * 0.12) return false
        val check = (ref.levels.lastIndex downTo 0).first { ref.levels[it].width >= 400 || it == 0 }
        val k = 1.0 / (1 shl check)
        val s = similarity(ref.levels[check], src.levels[check], t.copy(tx = t.tx * k, ty = t.ty * k), ignoreMovement = true)
        return s >= MIN_SIMILARITY
    }

    /** Refines [start], given in pixels of level [from], and returns it in pixels of level [to]. */
    private fun refineDown(ref: Pyramid, src: Pyramid, start: Transform, from: Int, to: Int, zoom: Boolean): Transform? {
        var t = start
        for (level in from downTo to) {
            if (level != from) t = t.copy(tx = t.tx * 2, ty = t.ty * 2)
            t = refine(ref.levels[level], src.levels[level], t, 20, zoom) ?: return null
        }
        return t
    }

    /** Pyramids of [r] and [s] with the darker one brightened, judged on the part they share after [shift]. */
    private fun matchTones(r: Gray, s: Gray, reference: Pyramid, source: Pyramid, shift: Transform): Pair<Pyramid, Pyramid> {
        val a = reference.levels[1]
        val b = source.levels[1]
        val dx = (shift.tx / 2).roundToInt()
        val dy = (shift.ty / 2).roundToInt()
        val hr = histogram(a, max(0, -dx), max(0, -dy), minOf(a.width, a.width - dx), minOf(a.height, a.height - dy))
        val hs = histogram(b, max(0, dx), max(0, dy), minOf(b.width, b.width + dx), minOf(b.height, b.height + dy))
        fun brightness(h: IntArray) = h.indices.sumOf { it.toLong() * h[it] }
        return if (brightness(hs) < brightness(hr)) {
            Pyramid(r) to Pyramid(remap(s, Deghost.matchHistogram(hs, hr)))
        } else {
            Pyramid(remap(r, Deghost.matchHistogram(hr, hs))) to Pyramid(s)
        }
    }

    private fun histogram(g: Gray, x0: Int, y0: Int, x1: Int, y1: Int): IntArray {
        // A shift beyond the limit is rejected later; until then just avoid an empty area.
        if (x1 - x0 < 8 || y1 - y0 < 8) return g.histogram()
        val hist = IntArray(256)
        for (y in y0 until y1) for (i in y * g.width + x0 until y * g.width + x1) hist[g.data[i].toInt() and 255]++
        return hist
    }

    private fun remap(img: Gray, lut: IntArray): Gray {
        val out = ByteArray(img.data.size)
        Parallel.rows(img.height) { from, to ->
            for (i in from * img.width until to * img.width) out[i] = lut[img.data[i].toInt() and 255].toByte()
        }
        return Gray(img.width, img.height, out)
    }

    /** Tries whole-pixel shifts on the smallest copy, enough for about 12% of the picture width. */
    private fun coarseShift(ref: Gray, src: Gray): Transform {
        val radius = ref.width / 9
        val results = arrayOfNulls<Pair<Double, Transform>>(2 * radius + 1)
        Parallel.rows(results.size) { from, to ->
            for (n in from until to) {
                var best = -2.0 to Transform.Identity
                for (dx in -radius..radius) {
                    val t = Transform(1.0, 0.0, dx.toDouble(), (n - radius).toDouble())
                    val s = similarity(ref, src, t) - 1e-4 * hypot(t.tx, t.ty)
                    if (s > best.first) best = s to t
                }
                results[n] = best
            }
        }
        return results.maxBy { it!!.first }!!.second
    }

    /** Correlation of the overlapping area, -1..1, or 1 when there is nothing to compare. */
    private fun similarity(ref: Gray, src: Gray, t: Transform, ignoreMovement: Boolean = false): Double {
        val w = ref.width
        val h = ref.height
        var overlap = 0L
        var n = 0L
        var sa = 0L
        var sb = 0L
        var saa = 0L
        var sbb = 0L
        var sab = 0L
        for (y in 0 until h) for (x in 0 until w) {
            val rx = x - (w - 1) / 2.0
            val ry = y - (h - 1) / 2.0
            val sx = floor(t.a * rx - t.b * ry + t.tx + (w - 1) / 2.0 + 0.5).toInt()
            val sy = floor(t.b * rx + t.a * ry + t.ty + (h - 1) / 2.0 + 0.5).toInt()
            if (sx < 0 || sy < 0 || sx >= w || sy >= h) continue
            val a = ref.data[y * w + x].toInt() and 255
            val b = src.data[sy * w + sx].toInt() and 255
            overlap++
            // Something that moved must not make an otherwise good match look bad.
            if (ignoreMovement && abs(a - b) > 40) continue
            n++
            sa += a
            sb += b
            saa += a * a
            sbb += b * b
            sab += a * b
        }
        if (overlap < w.toLong() * h / 3 || n < overlap * 0.6) return -1.0
        val va = saa - sa.toDouble() * sa / n
        val vb = sbb - sb.toDouble() * sb / n
        // A blank wall: any position is as good as another.
        if (va < n * 2.0 && vb < n * 2.0) return 1.0
        if (va <= 0.0 || vb <= 0.0) return -1.0
        return (sab - sa.toDouble() * sb / n) / sqrt(va * vb)
    }

    /** Gauss-Newton minimisation of the brightness difference; large differences (movement) are played down. */
    private fun refine(ref: Gray, src: Gray, start: Transform, iterations: Int, zoom: Boolean): Transform? {
        var t = start
        val w = ref.width
        val h = ref.height
        val cx = (w - 1) / 2.0
        val cy = (h - 1) / 2.0
        // Rows are skipped on the largest copies; there are far more pixels than needed.
        val step = if (w >= 1500) 3 else 1
        val rows = (h - 2) / step
        repeat(iterations) {
            val total = DoubleArray(14)
            Parallel.rows(rows) { from, to ->
                val s = DoubleArray(14)
                for (row in from until to) {
                    val y = 1 + row * step
                    val ry = y - cy
                    for (x in 1 until w - 1) {
                        val rx = x - cx
                        val sx = t.a * rx - t.b * ry + t.tx + cx
                        val sy = t.b * rx + t.a * ry + t.ty + cy
                        val ix = sx.toInt()
                        val iy = sy.toInt()
                        if (sx < 1 || sy < 1 || ix >= w - 2 || iy >= h - 2) continue
                        val i = y * w + x
                        val gx = ((ref.data[i + 1].toInt() and 255) - (ref.data[i - 1].toInt() and 255)) * 0.5
                        val gy = ((ref.data[i + w].toInt() and 255) - (ref.data[i - w].toInt() and 255)) * 0.5
                        val g2 = gx * gx + gy * gy
                        // Mostly noise, which would slow the steps down.
                        if (g2 < 2.0) continue
                        val fx = sx - ix
                        val fy = sy - iy
                        val j = iy * w + ix
                        val v = ((src.data[j].toInt() and 255) * (1 - fx) + (src.data[j + 1].toInt() and 255) * fx) * (1 - fy) +
                            ((src.data[j + w].toInt() and 255) * (1 - fx) + (src.data[j + w + 1].toInt() and 255) * fx) * fy
                        val e = v - (ref.data[i].toInt() and 255)
                        // A sharp edge gives a large difference even when it is only a fraction of a pixel off.
                        val q = 1 + e * e / (400 + 4 * g2)
                        val k = 1 / (q * q)
                        val gr = gy * rx - gx * ry
                        s[0] += k * gr * gr
                        s[1] += k * gr * gx
                        s[2] += k * gr * gy
                        s[3] += k * gx * gx
                        s[4] += k * gx * gy
                        s[5] += k * gy * gy
                        s[6] -= k * gr * e
                        s[7] -= k * gx * e
                        s[8] -= k * gy * e
                        if (zoom) {
                            val gz = gx * rx + gy * ry
                            s[9] += k * gz * gz
                            s[10] += k * gz * gr
                            s[11] += k * gz * gx
                            s[12] += k * gz * gy
                            s[13] -= k * gz * e
                        }
                    }
                }
                synchronized(total) { for (n in s.indices) total[n] += s[n] }
            }
            val d = (if (zoom) solveWithZoom(total) else solve(total)) ?: return t
            val b = t.b + d[0]
            if (abs(b) > 2 * MAX_ROTATION || abs(d[1]) > w * 0.1 || abs(d[2]) > w * 0.1) return null
            val a = if (zoom) t.a + d[3] else sqrt(1 - b * b)
            if (abs(a - 1) > MAX_ZOOM) return null
            t = Transform(a, b, t.tx + d[1], t.ty + d[2])
            if ((!zoom || abs(d[3]) * w / 2 < 0.01) && abs(d[0]) * w / 2 < 0.01 && abs(d[1]) < 0.01 && abs(d[2]) < 0.01) return t
        }
        return t
    }

    /** Like [solve], with the size change as a fourth unknown. Gaussian elimination with pivoting. */
    private fun solveWithZoom(s: DoubleArray): DoubleArray? {
        val m = arrayOf(
            doubleArrayOf(s[0], s[1], s[2], s[10], s[6]),
            doubleArrayOf(s[1], s[3], s[4], s[11], s[7]),
            doubleArrayOf(s[2], s[4], s[5], s[12], s[8]),
            doubleArrayOf(s[10], s[11], s[12], s[9], s[13]),
        )
        // Rotation and size are in radians, shifts in pixels; bring all to a similar scale first.
        val unit = DoubleArray(4) { sqrt(m[it][it]) }
        if (unit.any { !(it > 0) }) return null
        for (i in 0..3) {
            for (j in 0..3) m[i][j] /= unit[i] * unit[j]
            m[i][4] /= unit[i]
        }
        for (c in 0..3) {
            val pivot = (c..3).maxBy { abs(m[it][c]) }
            if (abs(m[pivot][c]) < 1e-6) return null
            m[c] = m[pivot].also { m[pivot] = m[c] }
            for (i in 0..3) if (i != c) {
                val f = m[i][c] / m[c][c]
                for (j in c..4) m[i][j] -= f * m[c][j]
            }
        }
        return DoubleArray(4) { m[it][4] / m[it][it] / unit[it] }
    }

    /** Solves the symmetric 3x3 system by Cramer's rule; null when the picture has no usable structure. */
    private fun solve(s: DoubleArray): DoubleArray? {
        val (a, b, c, d, e) = s
        val f = s[5]
        val m0 = d * f - e * e
        val m1 = c * e - b * f
        val m2 = b * e - c * d
        val det = a * m0 + b * m1 + c * m2
        if (det <= 1e-9 * a * d * f || det.isNaN() || det == 0.0) return null
        val m3 = a * f - c * c
        val m4 = b * c - a * e
        val m5 = a * d - b * b
        return doubleArrayOf(
            (m0 * s[6] + m1 * s[7] + m2 * s[8]) / det,
            (m1 * s[6] + m3 * s[7] + m4 * s[8]) / det,
            (m2 * s[6] + m4 * s[7] + m5 * s[8]) / det,
        )
    }
}

internal fun quantile(hist: IntArray, q: Double): Int {
    val target = hist.sumOf { it.toLong() } * q
    var sum = 0L
    for (i in hist.indices) {
        sum += hist[i]
        if (sum > target) return i
    }
    return hist.lastIndex
}
