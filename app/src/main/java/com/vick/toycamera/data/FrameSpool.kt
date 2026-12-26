package com.vick.toycamera.data

import com.vick.toycamera.fusion.YuvImageData
import java.io.DataInputStream
import java.io.File

/** Parks uncompressed frames on disk while there is not enough memory for all of them. */
class FrameSpool(private val folder: File) {
    private var count = 0

    /** Writes [image] to disk and returns a function that reads it back: once, or with [keep] any number of times until [clear]. */
    fun park(image: YuvImageData, keep: Boolean = false): () -> YuvImageData {
        folder.mkdirs()
        val file = File(folder, "${count++}.yuv")
        val w = image.width
        val h = image.height
        file.outputStream().use { out -> for (plane in listOf(image.y, image.u, image.v)) out.write(plane) }
        return {
            DataInputStream(file.inputStream()).use { from ->
                fun plane(size: Int) = ByteArray(size).also(from::readFully)
                YuvImageData(w, h, plane(w * h), plane(w * h / 4), plane(w * h / 4))
            }.also { if (!keep) file.delete() }
        }
    }

    fun clear() { folder.deleteRecursively() }
}
