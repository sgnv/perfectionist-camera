package com.vick.toycamera

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.vick.toycamera.camera.CameraController
import com.vick.toycamera.camera.CameraStatus
import com.vick.toycamera.camera.CapturedFrame
import com.vick.toycamera.camera.EvRange
import com.vick.toycamera.camera.ExposurePlanner
import com.vick.toycamera.data.PhotoStore
import com.vick.toycamera.fusion.ExposureFusion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Date
import java.util.Locale

sealed interface Work {
    data object Idle : Work
    data object Capturing : Work
    data class Merging(val percent: Int) : Work
    data object Saving : Work
}

enum class Problem { Capture, Save }

/** [files] are the JPEGs still waiting to go to the gallery; empty once saved. */
class Shot(val merged: Bitmap, val normal: Bitmap, val files: MutableList<File>, val dropped: Int, val used: Int)

class CameraViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
    // Files left over from a review that never finished, for example because the app was killed.
    private val store = PhotoStore(app).apply { clearStaged() }
    val controller = CameraController(app) { s -> viewModelScope.launch { status = s } }

    var status by mutableStateOf(CameraStatus.Closed)
        private set
    var work by mutableStateOf<Work>(Work.Idle)
        private set
    var problem by mutableStateOf<Problem?>(null)
        private set
    /** A new photo waiting for the user to save or discard it. */
    var pending by mutableStateOf<Shot?>(null)
        private set
    /** The last photo that was saved. */
    var lastShot by mutableStateOf<Shot?>(null)
        private set
    /** Whether [lastShot] is open for viewing. */
    var reviewing by mutableStateOf(false)
    var zoom by mutableFloatStateOf(1f)
        private set
    var front by mutableStateOf(false)
        private set

    /** 0 means automatic. */
    var range by mutableStateOf(prefs.getInt("range", 0))
        private set
    var frames by mutableStateOf(prefs.getInt("frames", 3))
        private set
    var keepOriginals by mutableStateOf(prefs.getBoolean("originals", false))
        private set

    /** Phone rotation in degrees, kept up to date by the screen. */
    var deviceDegrees by mutableStateOf(0)

    private var texture: SurfaceTexture? = null

    fun chooseRange(value: Int) { range = value; prefs.edit { putInt("range", value) } }
    fun chooseFrames(value: Int) { frames = value; prefs.edit { putInt("frames", value) } }
    fun chooseOriginals(value: Boolean) { keepOriginals = value; prefs.edit { putBoolean("originals", value) } }

    fun start(surface: SurfaceTexture) {
        texture = surface
        zoom = 1f
        controller.open(surface, front)
    }

    fun stop() {
        texture = null
        controller.close()
    }

    fun retry() { texture?.let(::start) }

    fun switchCamera() {
        if (work != Work.Idle) return
        front = !front
        retry()
    }

    fun changeZoom(factor: Float) {
        val limits = controller.zoomRange
        // Far beyond 10x there is only blur.
        zoom = (zoom * factor).coerceIn(limits.start, minOf(limits.endInclusive, 10f).coerceAtLeast(limits.start))
        controller.setZoom(zoom)
    }

    fun shoot() {
        if (work != Work.Idle || status != CameraStatus.Ready) return
        work = Work.Capturing
        problem = null
        val rotation = controller.photoRotation(deviceDegrees)
        viewModelScope.launch {
            try {
                val span = if (range == 0) controller.suggestedRange() else EvRange(range, range)
                val time = Date()
                val captured = try {
                    controller.capture(ExposurePlanner.steps(span, frames)).toMutableList()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "capture failed", e)
                    problem = Problem.Capture
                    return@launch
                }
                work = Work.Merging(0)
                withContext(Dispatchers.Default) { process(captured, time, rotation) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Includes running out of memory: tell the user instead of closing the app.
                Log.e(TAG, "processing failed", e)
                store.clearStaged()
                problem = Problem.Save
            } finally {
                work = Work.Idle
            }
        }
    }

    fun savePending() {
        val shot = pending ?: return
        if (work != Work.Idle) return
        work = Work.Saving
        problem = null
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { store.publishStaged(shot.files) }
                lastShot = shot
                pending = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "saving failed", e)
                problem = Problem.Save
            } finally {
                work = Work.Idle
            }
        }
    }

    fun discardPending() {
        if (work != Work.Idle) return
        pending = null
        problem = null
        store.clearStaged()
    }

    private fun process(captured: MutableList<CapturedFrame>, time: Date, rotation: Int) {
        val name = store.newName(time)
        val exposure = captured[0].exposure
        val normal = store.preview(captured[0].image, rotation)
        val files = mutableListOf<File>()
        if (keepOriginals) {
            for (f in captured) {
                files += store.stage(f.image, name + "_EV" + String.format(Locale.US, "%+.1f", f.ev), rotation, time, f.exposure)
            }
        }
        val images = captured.mapTo(ArrayList()) { it.image }
        // Drop our references so the merge can free each frame as it goes.
        captured.clear()
        val started = System.nanoTime()
        val result = ExposureFusion.merge(images) { work = Work.Merging(it) }
        Log.i(TAG, "merged used=${result.usedFrames} dropped=${result.droppedFrames} in ${(System.nanoTime() - started) / 1_000_000}ms" +
            " heap=${(Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) shr 20}MB")
        val merged = store.stage(result.image, name, rotation, time, exposure)
        // First, so it is the one that gets saved if storage runs out halfway.
        files.add(0, merged)
        pending = Shot(store.fullSize(merged, rotation), normal, files, result.droppedFrames, result.usedFrames)
        Log.i(TAG, "staged ${files.size} file(s) total=${System.currentTimeMillis() - time.time}ms")
    }

    override fun onCleared() = controller.release()

    private companion object {
        const val TAG = "ToyCam"
    }
}
