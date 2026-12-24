package com.vick.toycamera.fusion

internal class Plane(val width: Int, val height: Int, val data: FloatArray = FloatArray(width * height))

/** Gaussian reduce and expand with the 1-4-6-4-1 kernel. */
internal object PyramidOps {
    fun levelsFor(w: Int, h: Int): Int {
        var n = 1
        var m = minOf(w, h)
        while (m > 16) {
            m = (m + 1) / 2
            n++
        }
        return n
    }

    fun reduce(src: Plane): Plane {
        val w = src.width
        val h = src.height
        val out = Plane((w + 1) / 2, (h + 1) / 2)
        val s = src.data
        Parallel.rows(out.height) { from, to ->
            val row = FloatArray(w)
            for (y in from until to) {
                val c = 2 * y
                val r0 = maxOf(0, c - 2) * w
                val r1 = maxOf(0, c - 1) * w
                val r2 = c * w
                val r3 = minOf(h - 1, c + 1) * w
                val r4 = minOf(h - 1, c + 2) * w
                for (x in 0 until w) {
                    row[x] = (s[r0 + x] + s[r4 + x] + 4f * (s[r1 + x] + s[r3 + x]) + 6f * s[r2 + x]) * 0.0625f
                }
                val o = y * out.width
                for (x in 0 until out.width) {
                    val i = 2 * x
                    out.data[o + x] = if (i >= 2 && i + 2 < w) {
                        (row[i - 2] + row[i + 2] + 4f * (row[i - 1] + row[i + 1]) + 6f * row[i]) * 0.0625f
                    } else {
                        (row[maxOf(0, i - 2)] + row[minOf(w - 1, i + 2)] +
                            4f * (row[maxOf(0, i - 1)] + row[minOf(w - 1, i + 1)]) + 6f * row[i]) * 0.0625f
                    }
                }
            }
        }
        return out
    }

    /** Calls [body] with each row of [src] enlarged to [w] x [h]. The row buffer is reused. */
    inline fun expandRows(src: Plane, w: Int, h: Int, crossinline body: (y: Int, row: FloatArray) -> Unit) {
        Parallel.rows(h) { from, to ->
            val narrow = FloatArray(src.width)
            val row = FloatArray(w)
            for (y in from until to) {
                expandRow(src, y, narrow, row)
                body(y, row)
            }
        }
    }

    fun expandRow(src: Plane, y: Int, narrow: FloatArray, row: FloatArray) {
        val cw = src.width
        val s = src.data
        val c = y / 2
        val below = minOf(src.height - 1, c + 1) * cw
        val mid = c * cw
        if (y and 1 == 0) {
            val above = maxOf(0, c - 1) * cw
            for (x in 0 until cw) narrow[x] = (s[above + x] + 6f * s[mid + x] + s[below + x]) * 0.125f
        } else {
            for (x in 0 until cw) narrow[x] = (s[mid + x] + s[below + x]) * 0.5f
        }
        for (x in row.indices) {
            val i = x shr 1
            val r = if (i + 1 < cw) narrow[i + 1] else narrow[i]
            row[x] = if (x and 1 == 0) {
                ((if (i > 0) narrow[i - 1] else narrow[i]) + 6f * narrow[i] + r) * 0.125f
            } else {
                (narrow[i] + r) * 0.5f
            }
        }
    }
}
