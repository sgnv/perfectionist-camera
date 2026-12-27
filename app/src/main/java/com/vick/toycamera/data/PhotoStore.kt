package com.vick.toycamera.data

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import com.vick.toycamera.camera.Exposure
import com.vick.toycamera.fusion.YuvImageData
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Writes photos to Pictures/PerfectionistCamera. No storage permission is needed for the app's own files. */
class PhotoStore(private val context: Context) {
    fun newName(time: Date): String = "PERFECT_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(time)

    // Not the cache folder: the system may empty that while the user is still deciding.
    private val staged = File(context.filesDir, "pending")

    /** Writes a finished JPEG to private storage, where it waits for [publishStaged] or [clearStaged]. */
    fun stage(image: YuvImageData, name: String, rotation: Int, time: Date, exposure: Exposure): File {
        staged.mkdirs()
        return File(staged, "$name.jpg").also { writeJpeg(image, it, rotation, time, exposure) }
    }

    /** The gallery's name for the inserted SD card, or null without one. */
    fun sdCard(): String? =
        MediaStore.getExternalVolumeNames(context).firstOrNull { it != MediaStore.VOLUME_EXTERNAL_PRIMARY }

    /**
     * Moves staged files to the gallery. After a failure it can be called again without making duplicates.
     * Files that cannot go to the SD card go to the phone instead. Returns whether that happened.
     */
    fun publishStaged(files: MutableList<File>, toCard: Boolean): Boolean {
        var fellBack = false
        while (files.isNotEmpty()) {
            if (!(toCard && publishToCard(files[0]))) {
                publish(files[0], MediaStore.VOLUME_EXTERNAL_PRIMARY)
                if (toCard) fellBack = true
            }
            files.removeAt(0).delete()
        }
        return fellBack
    }

    private fun publishToCard(file: File): Boolean {
        try {
            publish(file, sdCard() ?: return false)
            return true
        } catch (e: Exception) {
            // Taken out, full or read-only.
            Log.w("ToyCam", "saving to the SD card failed", e)
            return false
        }
    }

    fun clearStaged() { staged.deleteRecursively() }

    /** An upright bitmap no larger than about [maxSize], for showing on screen. */
    fun preview(image: YuvImageData, rotation: Int, maxSize: Int = 2048): Bitmap {
        val temp = File.createTempFile("preview", ".jpg", context.cacheDir)
        try {
            temp.outputStream().use { encode(image, 92, it) }
            var sample = 1
            while (maxOf(image.width, image.height) / sample > maxSize) sample *= 2
            return decode(temp, rotation, sample)
        } finally {
            temp.delete()
        }
    }

    /** An upright bitmap of a staged photo at full size, so zooming in shows real detail. */
    fun fullSize(file: File, rotation: Int): Bitmap =
        // Mipmaps keep it smooth when it is drawn much smaller than it is.
        decode(file, rotation, 1).apply { setHasMipMap(true) }

    private fun decode(file: File, rotation: Int, sample: Int): Bitmap {
        val raw = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: throw IOException("Photo could not be decoded")
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(rotation.toFloat()) }, true)
    }

    private fun encode(image: YuvImageData, quality: Int, out: java.io.OutputStream) {
        val nv21 = image.y.copyOf(image.y.size * 3 / 2)
        var o = image.y.size
        for (i in image.v.indices) {
            nv21[o++] = image.v[i]
            nv21[o++] = image.u[i]
        }
        val ok = YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
            .compressToJpeg(Rect(0, 0, image.width, image.height), quality, out)
        if (!ok) throw IOException("JPEG encoding failed")
    }

    private fun writeJpeg(image: YuvImageData, file: File, rotation: Int, time: Date, exposure: Exposure) {
        file.outputStream().buffered().use { encode(image, 95, it) }
        val stamp = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(time)
        ExifInterface(file).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, when (rotation) {
                90 -> ExifInterface.ORIENTATION_ROTATE_90
                180 -> ExifInterface.ORIENTATION_ROTATE_180
                270 -> ExifInterface.ORIENTATION_ROTATE_270
                else -> ExifInterface.ORIENTATION_NORMAL
            }.toString())
            setAttribute(ExifInterface.TAG_DATETIME, stamp)
            setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, stamp)
            setAttribute(ExifInterface.TAG_EXPOSURE_TIME, (exposure.timeNs / 1e9).toString())
            setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, exposure.iso.toString())
            setAttribute(ExifInterface.TAG_SOFTWARE, "Perfectionist Camera")
            saveAttributes()
        }
    }

    private fun publish(file: File, volume: String): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, file.name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/PerfectionistCamera")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.getContentUri(volume), values)
            ?: throw IOException("Gallery refused the photo")
        try {
            (resolver.openOutputStream(uri) ?: throw IOException("Gallery file could not be opened")).use { out ->
                file.inputStream().use { it.copyTo(out) }
            }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            return uri
        } catch (e: Exception) {
            // Also fails if the SD card is gone. The first error is the one that matters.
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }
}
