package com.vick.toycamera.fusion

import kotlin.math.abs

/** Combines pictures focused at different distances, taking each spot from the picture where it is sharpest. */
object FocusStack {
    class Result(val image: YuvImageData, val droppedImages: Int)

    /** Added to the reference's sharpness, so that areas without detail come from one picture only. */
    private const val REFERENCE_BONUS = 0.5f

    /** Detail weaker than this may be nothing but noise. */
    private const val MAX_NOISE = 3f

    /**
     * [images] must have the same brightness and is emptied while working.
     * [images]`[0]` is the one the others are lined up to, and is used wherever something moved.
     */
    fun merge(images: MutableList<YuvImageData>, progress: (Int) -> Unit = {}): Result {
        val reference = images.removeAt(0)
        val total = images.size
        val w = reference.width
        val h = reference.height
        val refPyramid = Aligner.Pyramid(Gray(w, h, reference.y))
        val used = mutableListOf(reference)
        val sharpness = mutableListOf(sharpness(refPyramid.levels[1]))
        // One per extra picture: 1 where it may be used, 0 where something moved or it has no picture.
        val usable = mutableListOf<Plane>()
        val refSmall = small(refPyramid.levels[1])
        while (images.isNotEmpty()) {
            val source = images.removeAt(0)
            require(source.width == w && source.height == h) { "Pictures differ in size" }
            val t = Aligner.align(refPyramid, Aligner.Pyramid(Gray(w, h, source.y)), zoom = true)
            if (t != null) {
                val warped = Warper.warp(source, t)
                val half = Gray(w, h, warped.y).half()
                used += warped
                sharpness += sharpness(half)
                usable += Deghost.agreementDespiteBlur(refSmall, small(half)).also { clearOutside(it, t, w, h) }
            }
            progress(45 * (total - images.size) / total)
        }
        val dropped = total + 1 - used.size
        if (used.size == 1) {
            progress(100)
            return Result(reference, dropped)
        }
        val out = PyramidBlend.blend(used, weights(sharpness, usable, w / 2, h / 2)) { progress(45 + it * 55 / 100) }
        progress(100)
        return Result(out, dropped)
    }

    /** An eighth of the full size. */
    private fun small(half: Gray): Plane {
        val p = Plane(half.width, half.height)
        for (i in p.data.indices) p.data[i] = (half.data[i].toInt() and 255).toFloat()
        return PyramidOps.reduce(PyramidOps.reduce(p))
    }

    /** Amount of fine detail around each spot, at an eighth of the full size. */
    private fun sharpness(half: Gray): Plane {
        val w = half.width
        val h = half.height
        val d = half.data
        val detail = Plane(w, h)
        Parallel.rows(h - 2) { from, to ->
            for (y in from + 1..to) for (i in y * w + 1 until y * w + w - 1) {
                val c = 2 * (d[i].toInt() and 255)
                detail.data[i] = (abs(c - (d[i - 1].toInt() and 255) - (d[i + 1].toInt() and 255)) +
                    abs(c - (d[i - w].toInt() and 255) - (d[i + w].toInt() and 255))).toFloat()
            }
        }
        val near = PyramidOps.reduce(PyramidOps.reduce(detail))
        // A little of the wider surroundings decides where the spot itself has hardly any detail.
        val steps = mutableListOf(near)
        repeat(3) { steps += PyramidOps.reduce(steps.last()) }
        var wide = steps.last()
        for (n in 2 downTo 0) wide = expand(wide, steps[n].width, steps[n].height)
        for (i in near.data.indices) near.data[i] += 0.15f * wide.data[i]
        val noise = near.data.copyOf().also { it.sort() }[near.data.size / 20].coerceAtMost(MAX_NOISE)
        for (i in near.data.indices) near.data[i] = (near.data[i] - noise).coerceAtLeast(0f)
        return near
    }

    private fun expand(p: Plane, w: Int, h: Int): Plane {
        val out = Plane(w, h)
        PyramidOps.expandRows(p, w, h) { y, row -> row.copyInto(out.data, y * w) }
        return out
    }

    private fun clearOutside(p: Plane, t: Transform, w: Int, h: Int) {
        // One spot of this map covers 8 pixels and blends into its neighbours.
        val margin = 12
        for (y in 0 until p.height) for (x in 0 until p.width) {
            val rx = x * 8 - w / 2.0
            val ry = y * 8 - h / 2.0
            val sx = t.a * rx - t.b * ry + t.tx + w / 2.0
            val sy = t.b * rx + t.a * ry + t.ty + h / 2.0
            // Edges that line up with the reference's own edges are fine.
            val outside = (sx < margin && sx < x * 8 - 0.5) || (sy < margin && sy < y * 8 - 0.5) ||
                (sx > w - margin && sx > x * 8 + 0.5) || (sy > h - margin && sy > y * 8 + 0.5)
            if (outside) p.data[y * p.width + x] = 0f
        }
    }

    /** Half-size weight maps that strongly favour the sharpest picture. */
    private fun weights(sharpness: List<Plane>, usable: List<Plane>, w: Int, h: Int): List<Plane> {
        val first = sharpness[0]
        for (i in first.data.indices) {
            first.data[i] += REFERENCE_BONUS
            var best = 0f
            for (n in sharpness.indices) {
                // Squared so that partial disagreement already counts strongly against the picture.
                if (n > 0) sharpness[n].data[i] *= usable[n - 1].data[i].let { it * it }
                best = maxOf(best, sharpness[n].data[i])
            }
            for (p in sharpness) {
                val r = p.data[i] / best
                p.data[i] = r * r * r * r * r * r
            }
        }
        val middleW = (w + 1) / 2
        val middleH = (h + 1) / 2
        return sharpness.map { expand(expand(it, middleW, middleH), w, h) }
    }
}
