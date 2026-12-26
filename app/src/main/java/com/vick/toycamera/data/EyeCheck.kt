package com.vick.toycamera.data

import android.graphics.Bitmap
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.vick.toycamera.camera.Face
import java.util.concurrent.TimeUnit

/** Looks for faces and whether their eyes are open. Runs on the phone. */
object EyeCheck {
    /** The faces in each of the upright [photos]. It only helps choosing, so if it fails there are simply no faces. Blocks. */
    fun look(photos: List<Bitmap>): List<List<Face>> = try {
        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
            .build()
        FaceDetection.getClient(options).use { detector ->
            photos.map { photo ->
                Tasks.await(detector.process(InputImage.fromBitmap(photo, 0)), 5, TimeUnit.SECONDS)
                    .map { Face(it.leftEyeOpenProbability, it.rightEyeOpenProbability) }
            }
        }
    } catch (e: Throwable) {
        // Also when its native code does not load: the photos themselves are fine.
        Log.w("ToyCam", "eye check failed", e)
        photos.map { emptyList() }
    }
}
