package com.vick.toycamera.fusion

import kotlin.math.exp

/**
 * Blends differently exposed frames into one (Mertens exposure fusion).
 * Each frame counts most where it is well exposed. Blending happens per detail scale,
 * so there are no visible seams.
 */
object ExposureFusion {
    class Result(val image: YuvImageData, val droppedFrames: Int, val usedFrames: Int)

    private const val SIGMA = 0.22f * 255f

    /** Favouring the normal exposure keeps the picture from looking like obvious HDR. */
    private const val REFERENCE_BONUS = 1.6f

    /**
     * [frames] is emptied while working so that the originals can be freed early.
     * [frames]`[0]` is the normal exposure that everything else is lined up to.
     * Without [anchor] the caller has to call [anchorTones] itself.
     */
    fun merge(frames: MutableList<YuvImageData>, anchor: Boolean = true, progress: (Int) -> Unit = {}): Result {
        val reference = frames.removeAt(0)
        if (frames.isEmpty()) {
            progress(100)
            return Result(reference, 0, 1)
        }
        val w = reference.width
        val h = reference.height
        val refPyramid = Aligner.Pyramid(Gray(w, h, reference.y))
        val images = mutableListOf(reference)
        val weights = mutableListOf(weight(refPyramid.levels[1], null, null, null, REFERENCE_BONUS))
        var dropped = 0
        val total = frames.size
        while (frames.isNotEmpty()) {
            val source = frames.removeAt(0)
            require(source.width == w && source.height == h) { "Frames differ in size" }
            val transform = Aligner.align(refPyramid, Aligner.Pyramid(Gray(w, h, source.y)))
            if (transform == null) {
                dropped++
            } else {
                val warped = Warper.warp(source, transform)
                val half = Gray(w, h, warped.y).half()
                val quarter = half.half()
                val agreement = Plane(quarter.width, quarter.height, Deghost.agreement(refPyramid.levels[2], quarter))
                images += warped
                weights += weight(half, agreement, transform, reference, 1f)
            }
            progress(45 * (total - frames.size) / total)
        }
        if (images.size == 1) {
            progress(100)
            return Result(reference, dropped, 1)
        }
        val out = PyramidBlend.blend(images, weights) { progress(45 + it * 55 / 100) }
        if (anchor) anchorTones(out, Gray(w, h, reference.y).histogram())
        progress(100)
        return Result(out, dropped, images.size)
    }

    /** Half-size weight map: how well exposed each spot is, minus anything that moved or is outside the frame. */
    private fun weight(half: Gray, agreement: Plane?, t: Transform?, ref: YuvImageData?, bonus: Float): Plane {
        val out = Plane(half.width, half.height)
        val curve = FloatArray(256) {
            val d = it - 127.5f
            bonus * exp(-d * d / (2 * SIGMA * SIGMA))
        }
        val w = half.width
        val h = half.height
        fun fill(y: Int, row: FloatArray?) {
            val o = y * w
            for (x in 0 until w) {
                var v = curve[half.data[o + x].toInt() and 255]
                if (row != null) {
                    // Squared so that partial disagreement already counts strongly against the frame.
                    val a = row[x]
                    v *= a * a
                    val rx = x - w / 2.0
                    val ry = y - h / 2.0
                    val sx = t!!.a * rx - t.b * ry + t.tx / 2 + w / 2.0
                    val sy = t.b * rx + t.a * ry + t.ty / 2 + h / 2.0
                    if (sx < 1 || sy < 1 || sx > w - 2 || sy > h - 2) v = 0f
                }
                out.data[o + x] = v
            }
        }
        if (agreement == null || ref == null) {
            Parallel.rows(h) { from, to -> for (y in from until to) fill(y, null) }
        } else {
            PyramidOps.expandRows(agreement, w, h) { y, row -> fill(y, row) }
        }
        return out
    }

    /** Fusion lifts blacks and dulls whites. Pull both ends back towards the normal exposure, whose brightness is [before], gently. */
    fun anchorTones(img: YuvImageData, before: IntArray) {
        val after = Gray(img.width, img.height, img.y).histogram()
        val lo = quantile(after, 0.005)
        val hi = quantile(after, 0.995)
        val wantLo = maxOf(minOf(lo, quantile(before, 0.005)), lo - 20)
        val wantHi = minOf(maxOf(hi, minOf(quantile(before, 0.995), 245)), hi + 20)
        if (hi - lo < 40 || (wantLo == lo && wantHi == hi)) return
        val gain = ((wantHi - wantLo).toFloat() / (hi - lo)).coerceAtMost(1.2f)
        val lut = ByteArray(256) { ((it - lo) * gain + wantLo + 0.5f).toInt().coerceIn(0, 255).toByte() }
        val chroma = ByteArray(256) { ((it - 128) * gain + 128.5f).toInt().coerceIn(0, 255).toByte() }
        apply(img.y, lut)
        apply(img.u, chroma)
        apply(img.v, chroma)
    }

    private fun apply(data: ByteArray, lut: ByteArray) {
        Parallel.rows(data.size / 1024 + 1) { from, to ->
            for (i in from * 1024 until minOf(to * 1024, data.size)) data[i] = lut[data[i].toInt() and 255]
        }
    }
}
