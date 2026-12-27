package com.vick.toycamera.fusion

/** Shape of the photo. It follows the picture: a wide one stays wide, a tall one stays tall. */
enum class PhotoRatio(val label: String, private val long: Int, private val short: Int) {
    Square("1:1", 1, 1),
    TwoThree("2:3", 3, 2),
    ThreeFour("3:4", 4, 3),
    SixteenNine("16:9", 16, 9);

    /**
     * The largest size of this shape within [width] x [height]. The side that is cut is
     * a multiple of 4, because merging halves the picture twice and needs whole pixels each time.
     */
    fun within(width: Int, height: Int): Pair<Int, Int> {
        val across = if (width >= height) long else short
        val down = if (width >= height) short else long
        return if (width.toLong() * down > height.toLong() * across) {
            (height.toLong() * across / down).toInt() / 4 * 4 to height
        } else {
            width to (width.toLong() * down / across).toInt() / 4 * 4
        }
    }
}

/** The middle of the picture in the shape of [ratio]. Returns the same image if there is nothing to cut off. */
fun YuvImageData.crop(ratio: PhotoRatio): YuvImageData {
    val (w, h) = ratio.within(width, height)
    if (w == width && h == height) return this
    // In half-size pixels, so that colour and brightness are cut at the same place.
    val left = (width - w) / 4
    val top = (height - h) / 4
    return YuvImageData(
        w, h,
        cut(y, width, left * 2, top * 2, w, h),
        cut(u, chromaWidth, left, top, w / 2, h / 2),
        cut(v, chromaWidth, left, top, w / 2, h / 2),
    )
}

private fun cut(plane: ByteArray, stride: Int, left: Int, top: Int, w: Int, h: Int): ByteArray {
    val out = ByteArray(w * h)
    for (row in 0 until h) System.arraycopy(plane, (top + row) * stride + left, out, row * w, w)
    return out
}
