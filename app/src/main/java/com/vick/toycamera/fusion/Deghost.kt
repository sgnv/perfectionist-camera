package com.vick.toycamera.fusion

import kotlin.math.abs

/**
 * Finds places where a frame shows something different from the reference,
 * for example a person who moved, so that they can be left out of the merge.
 */
internal object Deghost {
    private const val LOW = 12f
    private const val HIGH = 30f

    /** Returns 1 where the frame agrees with the reference and 0 where it does not. */
    fun agreement(reference: Gray, frame: Gray): FloatArray {
        val w = reference.width
        val h = reference.height
        val hr = reference.histogram()
        val hf = frame.histogram()
        val toRef = matchHistogram(hf, hr)
        val toFrame = matchHistogram(hr, hf)
        val diff = FloatArray(w * h)
        Parallel.rows(h) { from, to ->
            for (i in from * w until to * w) {
                val r = reference.data[i].toInt() and 255
                val f = frame.data[i].toInt() and 255
                // Checked both ways: the brighter direction amplifies noise, the darker one does not.
                val e = minOf(abs(toRef[f] - r), abs(toFrame[r] - f)).toFloat()
                diff[i] = ((e - LOW) / (HIGH - LOW)).coerceIn(0f, 1f)
            }
        }
        return spread(diff, w, h, grow = 4, blur = 3)
    }

    /**
     * Like [agreement] for frames of equal brightness that are focused at different distances.
     * A spot only counts as different when no amount of blur on either frame explains it.
     */
    fun agreementDespiteBlur(reference: Plane, frame: Plane): Plane {
        val w = reference.width
        val h = reference.height
        val r = boxBlur(reference.data, w, h, 1)
        val f = boxBlur(frame.data, w, h, 1)
        val least = FloatArray(w * h) { abs(r[it] - f[it]) }
        for (radius in intArrayOf(1, 2, 3, 5)) {
            val rb = boxBlur(r, w, h, radius)
            val fb = boxBlur(f, w, h, radius)
            for (i in least.indices) least[i] = minOf(least[i], abs(rb[i] - f[i]), abs(r[i] - fb[i]))
        }
        for (i in least.indices) least[i] = ((least[i] - LOW) / (HIGH - LOW)).coerceIn(0f, 1f)
        return Plane(w, h, spread(least, w, h, grow = 5, blur = 1))
    }

    /** Turns differences into agreement, covering the whole outline of whatever moved. */
    private fun spread(diff: FloatArray, w: Int, h: Int, grow: Int, blur: Int): FloatArray {
        // Erode single-pixel misalignment along edges, then grow what is left past the object's outline.
        var grown = filter3(diff, w, h, max = false)
        repeat(grow) { grown = filter3(grown, w, h, max = true) }
        val soft = boxBlur(grown, w, h, blur)
        for (i in soft.indices) soft[i] = 1f - soft[i]
        return soft
    }

    internal fun matchHistogram(from: IntArray, to: IntArray): IntArray {
        val nFrom = from.sumOf { it.toLong() }.toDouble()
        val nTo = to.sumOf { it.toLong() }.toDouble()
        val lut = IntArray(256)
        var j = 0
        var cFrom = 0.0
        var cTo = to[0] / nTo
        for (i in 0..255) {
            val mid = cFrom + from[i] / nFrom / 2
            cFrom += from[i] / nFrom
            while (j < 255 && cTo < mid) cTo += to[++j] / nTo
            lut[i] = j
        }
        return lut
    }

    private fun filter3(src: FloatArray, w: Int, h: Int, max: Boolean): FloatArray {
        val out = FloatArray(src.size)
        Parallel.rows(h) { from, to ->
            for (y in from until to) for (x in 0 until w) {
                var v = src[y * w + x]
                for (yy in maxOf(0, y - 1)..minOf(h - 1, y + 1)) for (xx in maxOf(0, x - 1)..minOf(w - 1, x + 1)) {
                    val s = src[yy * w + xx]
                    if (if (max) s > v else s < v) v = s
                }
                out[y * w + x] = v
            }
        }
        return out
    }

    private fun boxBlur(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(src.size)
        val out = FloatArray(src.size)
        val n = 2 * r + 1
        Parallel.rows(h) { from, to ->
            for (y in from until to) for (x in 0 until w) {
                var s = 0f
                for (k in -r..r) s += src[y * w + (x + k).coerceIn(0, w - 1)]
                tmp[y * w + x] = s / n
            }
        }
        Parallel.rows(h) { from, to ->
            for (y in from until to) for (x in 0 until w) {
                var s = 0f
                for (k in -r..r) s += tmp[(y + k).coerceIn(0, h - 1) * w + x]
                out[y * w + x] = s / n
            }
        }
        return out
    }
}
