package com.vick.toycamera

import com.vick.toycamera.data.FrameSpool
import com.vick.toycamera.fusion.YuvImageData
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random

class FrameSpoolTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun framesComeBackUnchangedAndLeaveNoFiles() {
        val folder = File(temp.root, "frames")
        val spool = FrameSpool(folder)
        val r = Random(1)
        fun bytes(n: Int) = ByteArray(n).also(r::nextBytes)
        val frames = List(3) { YuvImageData(64, 48, bytes(64 * 48), bytes(32 * 24), bytes(32 * 24)) }
        for ((frame, read) in frames.map { it to spool.park(it) }) {
            val back = read()
            assertEquals(64 to 48, back.width to back.height)
            assertArrayEquals(frame.y, back.y)
            assertArrayEquals(frame.u, back.u)
            assertArrayEquals(frame.v, back.v)
        }
        assertEquals(0, folder.list()!!.size)
    }

    @Test
    fun keptFramesCanBeReadAgainUntilCleared() {
        val folder = File(temp.root, "kept")
        val spool = FrameSpool(folder)
        val frame = YuvImageData(4, 2, ByteArray(8) { it.toByte() }, byteArrayOf(9, 10), byteArrayOf(11, 12))
        val read = spool.park(frame, keep = true)
        repeat(2) {
            val back = read()
            assertArrayEquals(frame.y, back.y)
            assertArrayEquals(frame.v, back.v)
        }
        spool.clear()
        assertEquals(false, folder.exists())
    }
}
