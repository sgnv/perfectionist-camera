package com.vick.toycamera.fusion

/** Full-range planar YUV 4:2:0. Chroma planes are half size in each direction. */
class YuvImageData(
    val width: Int,
    val height: Int,
    val y: ByteArray,
    val u: ByteArray,
    val v: ByteArray,
) {
    val chromaWidth get() = width / 2
    val chromaHeight get() = height / 2

    init {
        require(width % 2 == 0 && height % 2 == 0) { "Dimensions must be even" }
        require(y.size == width * height)
        require(u.size == chromaWidth * chromaHeight && v.size == u.size)
    }
}

/** Single-channel 8-bit image stored as ints-in-bytes. */
class Gray(val width: Int, val height: Int, val data: ByteArray) {
    /** 2x2 box average. */
    fun half(): Gray {
        val w = width / 2
        val h = height / 2
        val out = ByteArray(w * h)
        Parallel.rows(h) { from, to ->
            for (y in from until to) {
                var a = y * 2 * width
                var b = a + width
                val o = y * w
                for (x in 0 until w) {
                    val sum = (data[a].toInt() and 255) + (data[a + 1].toInt() and 255) +
                        (data[b].toInt() and 255) + (data[b + 1].toInt() and 255)
                    out[o + x] = ((sum + 2) shr 2).toByte()
                    a += 2
                    b += 2
                }
            }
        }
        return Gray(w, h, out)
    }

    fun histogram(): IntArray {
        val hist = IntArray(256)
        for (p in data) hist[p.toInt() and 255]++
        return hist
    }
}
