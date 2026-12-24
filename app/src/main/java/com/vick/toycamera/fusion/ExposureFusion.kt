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
     */
    fun merge(frames: MutableList<YuvImageData>, progress: (Int) -> Unit = {}): Result {
        val reference = frames.removeAt(0)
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
        normalise(weights)
        val weightPyramids = weights.map { base ->
            buildList {
                add(base)
                repeat(PyramidOps.levelsFor(base.width, base.height) - 1) { add(PyramidOps.reduce(last())) }
            }
        }
        progress(50)
        val y = fuse(images.map { it.y }, w, h, weightPyramids, weightOffset = 1)
        progress(80)
        val u = fuse(images.map { it.u }, w / 2, h / 2, weightPyramids, weightOffset = 0)
        progress(88)
        val v = fuse(images.map { it.v }, w / 2, h / 2, weightPyramids, weightOffset = 0)
        val out = YuvImageData(w, h, y, u, v)
        anchorTones(out, reference)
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

    private fun normalise(weights: List<Plane>) {
        val w = weights[0].width
        Parallel.rows(weights[0].height) { from, to ->
            for (i in from * w until to * w) {
                // The reference never drops to zero, so there is always something to show.
                weights[0].data[i] += 1e-3f
                var sum = 0f
                for (p in weights) sum += p.data[i]
                val k = 1f / sum
                for (p in weights) p.data[i] *= k
            }
        }
    }

    /**
     * Laplacian pyramid blend of one colour plane.
     * [weightOffset] is 1 when the plane is twice the size of the weight maps.
     */
    private fun fuse(
        planes: List<ByteArray>, w: Int, h: Int, weights: List<List<Plane>>, weightOffset: Int,
    ): ByteArray {
        val levels = weights[0].size + weightOffset
        val sums = arrayOfNulls<Plane>(levels)
        val base = Plane(w, h)
        for ((n, bytes) in planes.withIndex()) {
            Parallel.rows(h) { from, to ->
                for (i in from * w until to * w) base.data[i] = (bytes[i].toInt() and 255).toFloat()
            }
            var current = base
            for (level in 0 until levels) {
                val sum = sums[level] ?: Plane(current.width, current.height).also { sums[level] = it }
                val next = if (level < levels - 1) PyramidOps.reduce(current) else null
                addWeighted(sum, current, next, weights[n], level - weightOffset)
                if (next != null) current = next
            }
        }
        for (level in levels - 2 downTo 0) {
            val fine = sums[level]!!
            PyramidOps.expandRows(sums[level + 1]!!, fine.width, fine.height) { y, row ->
                val o = y * fine.width
                for (x in row.indices) fine.data[o + x] += row[x]
            }
            sums[level + 1] = null
        }
        val out = ByteArray(w * h)
        val result = sums[0]!!.data
        Parallel.rows(h) { from, to ->
            for (i in from * w until to * w) out[i] = (result[i] + 0.5f).toInt().coerceIn(0, 255).toByte()
        }
        return out
    }

    private fun addWeighted(sum: Plane, current: Plane, next: Plane?, weights: List<Plane>, weightLevel: Int) {
        val w = current.width
        Parallel.rows(current.height) { from, to ->
            val low = FloatArray(w)
            val narrow = next?.let { FloatArray(it.width) }
            val scale = if (weightLevel < 0) FloatArray(w) else null
            val scaleNarrow = if (weightLevel < 0) FloatArray(weights[0].width) else null
            for (y in from until to) {
                val o = y * w
                if (next != null) PyramidOps.expandRow(next, y, narrow!!, low)
                if (scale != null) {
                    PyramidOps.expandRow(weights[0], y, scaleNarrow!!, scale)
                    for (x in 0 until w) sum.data[o + x] += (current.data[o + x] - low[x]) * scale[x]
                } else {
                    val weight = weights[weightLevel].data
                    for (x in 0 until w) sum.data[o + x] += (current.data[o + x] - low[x]) * weight[o + x]
                }
            }
        }
    }

    /** Fusion lifts blacks and dulls whites. Pull both ends back towards the normal exposure, gently. */
    private fun anchorTones(img: YuvImageData, reference: YuvImageData) {
        val before = Gray(img.width, img.height, reference.y).histogram()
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
