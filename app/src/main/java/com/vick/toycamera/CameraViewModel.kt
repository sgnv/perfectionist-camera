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
import com.vick.toycamera.data.FrameSpool
import com.vick.toycamera.data.PhotoStore
import com.vick.toycamera.fusion.ExposureFusion
import com.vick.toycamera.fusion.FocusStack
import com.vick.toycamera.fusion.Gray
import com.vick.toycamera.fusion.YuvImageData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Date
import java.util.Locale

sealed interface Work {
    data object Idle : Work
    data object Scanning : Work
    data object Capturing : Work
    data class Merging(val percent: Int) : Work
    data object Saving : Work
}

enum class Problem { Capture, Save }

/**
 * [files] are the JPEGs still waiting to go to the gallery; empty once saved.
 * [dropped] counts exposures and [focusDropped] focus distances that did not line up.
 */
class Shot(
    val merged: Bitmap, val normal: Bitmap, val files: MutableList<File>,
    val dropped: Int, val focusDropped: Int,
    /** Several shots were taken, but only one could be used. */
    val single: Boolean,
    /** Made from more than one focus distance. */
    val stacked: Boolean,
)

class CameraViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
    // Files left over from a review that never finished, for example because the app was killed.
    private val store = PhotoStore(app).apply { clearStaged() }
    private val spool = FrameSpool(File(app.cacheDir, "frames")).apply { clear() }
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
    /** Whether to combine several focus distances. Has no effect when the lens cannot be moved. */
    var focusStack by mutableStateOf(prefs.getBoolean("focusStack", false))
        private set
    var keepOriginals by mutableStateOf(prefs.getBoolean("originals", false))
        private set

    /** Phone rotation in degrees, kept up to date by the screen. */
    var deviceDegrees by mutableStateOf(0)

    private var texture: SurfaceTexture? = null

    fun chooseRange(value: Int) { range = value; prefs.edit { putInt("range", value) } }
    fun chooseFrames(value: Int) { frames = value; prefs.edit { putInt("frames", value) } }
    fun chooseFocusStack(value: Boolean) { focusStack = value; prefs.edit { putBoolean("focusStack", value) } }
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
        val stack = focusStack && controller.canStackFocus
        work = if (stack) Work.Scanning else Work.Capturing
        problem = null
        val rotation = controller.photoRotation(deviceDegrees)
        viewModelScope.launch {
            try {
                val span = if (range == 0) controller.suggestedRange() else EvRange(range, range)
                val time = Date()
                val captured = try {
                    val steps = ExposurePlanner.steps(span, frames)
                    if (stack) {
                        controller.captureAllInFocus(steps, mostDistances(steps.size)) { work = Work.Capturing }
                    } else {
                        listOf(controller.capture(steps))
                    }.mapTo(ArrayList()) { it.toMutableList() }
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
                spool.clear()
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

    /** As many focus distances as fit in memory while shooting, at most three. */
    private fun mostDistances(shots: Int): Int {
        val group = shots * controller.photoPixels * 3L / 2
        return if (group == 0L) 1 else (Runtime.getRuntime().maxMemory() * 7 / 10 / group).toInt().coerceIn(1, 3)
    }

    /** Whether merging one group would run out of memory with all the others still loaded. */
    private fun mustPark(groups: Int, shots: Int): Boolean {
        // Per pixel: 1.5 bytes a frame, and while merging about 3 more for each frame of the group plus 13 of work space.
        val needed = controller.photoPixels * (groups * shots * 1.5 + shots * 3 + 13)
        return needed > Runtime.getRuntime().maxMemory() * 0.85
    }

    /** [captured] has one group per focus distance, each with the normal exposure first. */
    private fun process(captured: MutableList<MutableList<CapturedFrame>>, time: Date, rotation: Int) {
        val name = store.newName(time)
        val exposure = captured[0][0].exposure
        val normal = store.preview(captured[0][0].image, rotation)
        val files = mutableListOf<File>()
        val groups = captured.size
        val shots = captured[0].size
        if (keepOriginals) {
            for ((n, group) in captured.withIndex()) for (f in group) {
                val focus = if (groups > 1) "_F${n + 1}" else ""
                files += store.stage(f.image, name + focus + "_EV" + String.format(Locale.US, "%+.1f", f.ev), rotation, time, f.exposure)
            }
        }
        val started = System.nanoTime()
        val park = groups > 1 && mustPark(groups, shots)
        val waiting = ArrayDeque<List<() -> YuvImageData>>()
        while (captured.isNotEmpty()) {
            // Drop our references so the merge can free each frame as it goes.
            val group = captured.removeAt(0)
            waiting += group.map { f ->
                val image = f.image
                if (park && waiting.isNotEmpty()) spool.park(image) else ({ image })
            }
        }
        val before = if (groups > 1) waiting[0][0]().let { Gray(it.width, it.height, it.y).histogram() } else null
        var dropped = 0
        var single = false
        val sharp = mutableListOf<YuvImageData>()
        for (n in 0 until groups) {
            val images = waiting.removeFirst().mapTo(ArrayList()) { it() }
            val r = ExposureFusion.merge(images, anchor = groups == 1) {
                work = Work.Merging(if (groups == 1) it else (n * 100 + it) * 7 / (groups * 10))
            }
            dropped += r.droppedFrames
            if (n == 0) single = shots > 1 && r.usedFrames == 1
            sharp += r.image
        }
        var image = sharp[0]
        var focusDropped = 0
        if (before != null) {
            val r = FocusStack.merge(sharp) { work = Work.Merging(70 + it * 3 / 10) }
            image = r.image
            focusDropped = r.droppedImages
            ExposureFusion.anchorTones(image, before)
        }
        val stacked = groups - focusDropped > 1
        Log.i(TAG, "merged groups=$groups shots=$shots parked=$park dropped=$dropped focusDropped=$focusDropped" +
            " in ${(System.nanoTime() - started) / 1_000_000}ms" +
            " heap=${(Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) shr 20}MB")
        val merged = store.stage(image, name, rotation, time, exposure)
        // First, so it is the one that gets saved if storage runs out halfway.
        files.add(0, merged)
        pending = Shot(store.fullSize(merged, rotation), normal, files, dropped, focusDropped, single && !stacked, stacked)
        Log.i(TAG, "staged ${files.size} file(s) total=${System.currentTimeMillis() - time.time}ms")
    }

    override fun onCleared() = controller.release()

    private companion object {
        const val TAG = "ToyCam"
    }
}
