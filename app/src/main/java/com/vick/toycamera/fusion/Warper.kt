package com.vick.toycamera.fusion

import kotlin.math.abs
import kotlin.math.floor

/** Resamples a frame onto the reference grid. */
internal object Warper {
    private const val PHASES = 64

    // Catmull-Rom weights scaled to 128 per tap set; keeps detail that bilinear would blur.
    private val taps = IntArray(PHASES * 4).also { t ->
        for (p in 0 until PHASES) {
            val f = p / PHASES.toDouble()
            val w = doubleArrayOf(
                -0.5 * f + f * f - 0.5 * f * f * f,
                1 - 2.5 * f * f + 1.5 * f * f * f,
                0.5 * f + 2 * f * f - 1.5 * f * f * f,
                -0.5 * f * f + 0.5 * f * f * f,
            )
            for (i in 0..3) t[p * 4 + i] = Math.round(w[i] * 128).toInt()
            t[p * 4 + 1] += 128 - (0..3).sumOf { t[p * 4 + it] }
        }
    }

    fun warp(img: YuvImageData, t: Transform): YuvImageData {
        val still = abs(t.a - 1) < 1e-5 && abs(t.b) < 1e-5 && abs(t.tx) < 0.05 && abs(t.ty) < 0.05
        if (still) return img
        val half = t.copy(tx = t.tx / 2, ty = t.ty / 2)
        return YuvImageData(
            img.width, img.height,
            plane(img.y, img.width, img.height, t),
            plane(img.u, img.chromaWidth, img.chromaHeight, half),
            plane(img.v, img.chromaWidth, img.chromaHeight, half),
        )
    }

    private fun plane(src: ByteArray, w: Int, h: Int, t: Transform): ByteArray {
        val out = ByteArray(src.size)
        // Pixel centres sit at +0.5, which cancels out when both grids have the same size.
        val cx = (w - 1) / 2.0
        val cy = (h - 1) / 2.0
        Parallel.rows(h) { from, to ->
            for (y in from until to) {
                val ry = y - cy
                var fx = (t.a * -cx - t.b * ry + t.tx + cx) * PHASES + 0.5
                var fy = (t.b * -cx + t.a * ry + t.ty + cy) * PHASES + 0.5
                val stepX = t.a * PHASES
                val stepY = t.b * PHASES
                val o = y * w
                for (x in 0 until w) {
                    val ix = floor(fx).toInt()
                    val iy = floor(fy).toInt()
                    out[o + x] = sample(src, w, h, ix, iy)
                    fx += stepX
                    fy += stepY
                }
            }
        }
        return out
    }

    private fun sample(src: ByteArray, w: Int, h: Int, fx: Int, fy: Int): Byte {
        val x = Math.floorDiv(fx, PHASES)
        val y = Math.floorDiv(fy, PHASES)
        val px = Math.floorMod(fx, PHASES) * 4
        val py = Math.floorMod(fy, PHASES) * 4
        var sum = 0
        if (x >= 1 && y >= 1 && x < w - 2 && y < h - 2) {
            var i = (y - 1) * w + x - 1
            for (j in 0..3) {
                sum += taps[py + j] * (
                    taps[px] * (src[i].toInt() and 255) + taps[px + 1] * (src[i + 1].toInt() and 255) +
                        taps[px + 2] * (src[i + 2].toInt() and 255) + taps[px + 3] * (src[i + 3].toInt() and 255)
                    )
                i += w
            }
        } else {
            for (j in 0..3) {
                val row = (y - 1 + j).coerceIn(0, h - 1) * w
                for (k in 0..3) {
                    sum += taps[py + j] * taps[px + k] * (src[row + (x - 1 + k).coerceIn(0, w - 1)].toInt() and 255)
                }
            }
        }
        return ((sum + 8192) shr 14).coerceIn(0, 255).toByte()
    }
}
