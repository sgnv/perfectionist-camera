package com.vick.toycamera.fusion

/** Blends lined-up pictures by weight, separately per detail scale, so there are no visible seams. */
internal object PyramidBlend {
    /** [weights] are half the size of [images]. They are changed: scaled to add up to 1 everywhere. */
    fun blend(images: List<YuvImageData>, weights: List<Plane>, progress: (Int) -> Unit = {}): YuvImageData {
        val w = images[0].width
        val h = images[0].height
        normalise(weights)
        val weightPyramids = weights.map { base ->
            buildList {
                add(base)
                repeat(PyramidOps.levelsFor(base.width, base.height) - 1) { add(PyramidOps.reduce(last())) }
            }
        }
        progress(10)
        val y = fuse(images.map { it.y }, w, h, weightPyramids, weightOffset = 1)
        progress(65)
        val u = fuse(images.map { it.u }, w / 2, h / 2, weightPyramids, weightOffset = 0)
        progress(80)
        val v = fuse(images.map { it.v }, w / 2, h / 2, weightPyramids, weightOffset = 0)
        progress(95)
        return YuvImageData(w, h, y, u, v)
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
}
