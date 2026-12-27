package com.vick.toycamera

import com.vick.toycamera.fusion.ExposureFusion
import com.vick.toycamera.fusion.FocusStack
import com.vick.toycamera.fusion.PhotoRatio
import com.vick.toycamera.fusion.YuvImageData
import com.vick.toycamera.fusion.crop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class PhotoRatioTest {
    @Test fun sizesInAWidePicture() {
        assertEquals(3000 to 3000, PhotoRatio.Square.within(4000, 3000))
        assertEquals(4000 to 2664, PhotoRatio.TwoThree.within(4000, 3000))
        assertEquals(4000 to 3000, PhotoRatio.ThreeFour.within(4000, 3000))
        assertEquals(4000 to 2248, PhotoRatio.SixteenNine.within(4000, 3000))
    }

    @Test fun sizesInATallPicture() {
        for (ratio in PhotoRatio.entries) {
            val (w, h) = ratio.within(4000, 3000)
            assertEquals(h to w, ratio.within(3000, 4000))
        }
    }

    @Test fun sizesCanBeHalvedTwice() {
        for (ratio in PhotoRatio.entries) for (n in 8..60 step 4) {
            val (w, h) = ratio.within(n * 4, n * 3)
            assertEquals(0, w % 4 + h % 4)
        }
    }

    /** Every pixel says where it was, so a shift between brightness and colour would show. */
    private fun marked(w: Int, h: Int) = YuvImageData(
        w, h,
        ByteArray(w * h) { (it % w / 2 + it / w / 2 * 3).toByte() },
        ByteArray(w * h / 4) { (it % (w / 2) + it / (w / 2) * 3).toByte() },
        ByteArray(w * h / 4) { (it % (w / 2) + it / (w / 2) * 3 + 1).toByte() },
    )

    @Test fun keepsTheMiddleInAllPlanes() {
        for (ratio in PhotoRatio.entries) for ((w, h) in listOf(160 to 120, 120 to 160)) {
            val cut = marked(w, h).crop(ratio)
            assertEquals(ratio.within(w, h), cut.width to cut.height)
            val left = (w - cut.width) / 4
            val top = (h - cut.height) / 4
            for (y in 0 until cut.height) for (x in 0 until cut.width) {
                val value = (left + x / 2 + (top + y / 2) * 3).toByte()
                assertEquals(value, cut.y[y * cut.width + x])
                val c = y / 2 * cut.chromaWidth + x / 2
                assertEquals(value, cut.u[c])
                assertEquals((value + 1).toByte(), cut.v[c])
            }
        }
    }

    @Test fun fullShapeIsLeftAlone() {
        val image = marked(160, 120)
        assertSame(image, image.crop(PhotoRatio.ThreeFour))
    }

    /** At the real size, because whether the halved copies fit together depends on it. */
    @Test fun everyShapeCanBeMerged() {
        for (ratio in PhotoRatio.entries) {
            val (w, h) = ratio.within(4000, 3000)
            fun shots() = mutableListOf(marked(4000, 3000).crop(ratio), marked(4000, 3000).crop(ratio))
            val exposures = ExposureFusion.merge(shots())
            assertEquals(2, exposures.usedFrames)
            assertEquals(w to h, exposures.image.width to exposures.image.height)
            val focus = FocusStack.merge(shots())
            assertEquals(0, focus.droppedImages)
            assertEquals(w to h, focus.image.width to focus.image.height)
        }
    }
}
