package com.vick.toycamera

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.util.Log
import android.widget.Toast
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
import com.vick.toycamera.camera.Exposure
import com.vick.toycamera.camera.ExposurePlanner
import com.vick.toycamera.camera.FocusPick
import com.vick.toycamera.camera.TakePicker
import com.vick.toycamera.data.EyeCheck
import com.vick.toycamera.data.FrameSpool
import com.vick.toycamera.data.PhotoStore
import com.vick.toycamera.fusion.ExposureFusion
import com.vick.toycamera.fusion.FocusStack
import com.vick.toycamera.fusion.Gray
import com.vick.toycamera.fusion.PhotoRatio
import com.vick.toycamera.fusion.YuvImageData
import com.vick.toycamera.fusion.crop
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Date
import java.util.Locale

sealed interface Work {
    data object Idle : Work
    data object Scanning : Work
    /** [take] counts from 1. */
    data class Capturing(val take: Int = 1, val takes: Int = 1) : Work
    data object Checking : Work
    data class Merging(val percent: Int) : Work
    data object Saving : Work
}

enum class Problem { Capture, Save }

/**
 * Something the user wants sharp. [x] and [y] count from the middle of the preview, in preview widths and heights
 * without zoom. [distance] is where the lens has to be, in diopters.
 */
class FocusPoint(val x: Float, val y: Float, val distance: Float)

/** Why a touch did not add a focus point, or why one went away. */
sealed interface FocusNote {
    data object NotSharp : FocusNote
    data class Full(val most: Int) : FocusNote
}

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

class ParkedFrame(val read: () -> YuvImageData, val exposure: Exposure, val ev: Double)

/** One complete photo, not merged yet. The frames wait on disk, the normal exposure first. */
class Take(val preview: Bitmap, val frames: List<ParkedFrame>, val time: Date)

/** Several photos from one press, of which the user keeps one. */
class Choice(val takes: List<Take>, val rotation: Int, val verdict: TakePicker.Verdict) {
    /** The photo to show first. */
    var current = verdict.best
    /** With a single exposure there is nothing to merge, so the chosen photo is saved right away. */
    val direct = takes[0].frames.size == 1
}

private class ParkingFailed(cause: Exception) : Exception(cause)

class CameraViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
    // Files left over from a review that never finished, for example because the app was killed.
    private val store = PhotoStore(app).apply { clearStaged() }
    private val spool = FrameSpool(File(app.cacheDir, "frames")).apply { clear() }
    // Not the cache folder: the system may empty that while the user is still choosing.
    private val takeSpool = FrameSpool(File(app.filesDir, "takes")).apply { clear() }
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
    /** Photos to choose from. Stays set while the chosen one is [pending], so that another can be chosen instead. */
    var choosing by mutableStateOf<Choice?>(null)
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

    var ratio by mutableStateOf(PhotoRatio.entries.find { it.name == prefs.getString("ratio", null) } ?: PhotoRatio.ThreeFour)
        private set
    /** 0 means automatic. */
    var range by mutableStateOf(prefs.getInt("range", 0))
        private set
    var frames by mutableStateOf(prefs.getInt("frames", 3))
        private set
    /** Whether to combine several focus distances. Has no effect when the lens cannot be moved. */
    var focusStack by mutableStateOf(prefs.getBoolean("focusStack", false))
        private set
    /** What the user touched to have it sharp. While empty, the focus distances are found automatically. */
    var points by mutableStateOf(emptyList<FocusPoint>())
        private set
    /** The point the camera is focusing on right now; its distance is not known yet. */
    var focusing by mutableStateOf<FocusPoint?>(null)
        private set
    var focusNote by mutableStateOf<FocusNote?>(null)
        private set
    private var focusJob: Job? = null
    /** Whether touching the preview adds a point instead of only focusing there. */
    val picksFocus: Boolean get() = focusStack && controller.canPickFocus
    /** Whether to take several photos to choose from. Has no effect while combining focus distances. */
    var avoidBlinks by mutableStateOf(prefs.getBoolean("avoidBlinks", false))
        private set
    var keepOriginals by mutableStateOf(prefs.getBoolean("originals", false))
        private set
    /** Whether to save to the SD card. Without a usable card, photos go to the phone. */
    var saveToCard by mutableStateOf(prefs.getBoolean("saveToCard", false))
        private set
    var hasCard by mutableStateOf(store.sdCard() != null)
        private set
    /** Whether the settings are shown, or collapsed to one line. */
    var menuOpen by mutableStateOf(prefs.getBoolean("menuOpen", true))
        private set

    /** Phone rotation in degrees, kept up to date by the screen. */
    var deviceDegrees by mutableStateOf(0)

    private var texture: SurfaceTexture? = null

    fun chooseRatio(value: PhotoRatio) { ratio = value; prefs.edit { putString("ratio", value.name) } }
    fun chooseRange(value: Int) { range = value; prefs.edit { putInt("range", value) } }
    fun chooseFrames(value: Int) {
        frames = value
        prefs.edit { putInt("frames", value) }
        val most = mostDistances(value, MOST_PICKED)
        if (points.size > most) {
            points = points.take(most)
            focusNote = FocusNote.Full(most)
        }
    }
    fun chooseFocusStack(value: Boolean) {
        focusStack = value
        prefs.edit { putBoolean("focusStack", value) }
        clearPoints()
    }
    fun chooseAvoidBlinks(value: Boolean) { avoidBlinks = value; prefs.edit { putBoolean("avoidBlinks", value) } }
    fun chooseOriginals(value: Boolean) { keepOriginals = value; prefs.edit { putBoolean("originals", value) } }
    fun chooseSaveToCard(value: Boolean) { saveToCard = value; prefs.edit { putBoolean("saveToCard", value) } }
    fun chooseMenuOpen(value: Boolean) { menuOpen = value; prefs.edit { putBoolean("menuOpen", value) } }

    /** Notices an SD card that was put in or taken out. */
    fun checkCard() { hasCard = store.sdCard() != null }

    fun start(surface: SurfaceTexture) {
        texture = surface
        zoom = 1f
        forgetPoints()
        controller.open(surface, front)
    }

    fun stop() {
        texture = null
        forgetPoints()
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

    /** Focuses at a point of the preview, both coordinates 0..1, and remembers the distance for the next photo. */
    fun addPoint(x: Float, y: Float) {
        if (work != Work.Idle || status != CameraStatus.Ready || focusing != null) return
        val most = mostDistances(frames, MOST_PICKED)
        if (points.size >= most) {
            focusNote = FocusNote.Full(most)
            return
        }
        focusNote = null
        val at = FocusPoint((x - 0.5f) / zoom, (y - 0.5f) / zoom, 0f)
        focusing = at
        focusJob = viewModelScope.launch {
            val distance = controller.focusPoint(x, y)
            focusing = null
            if (distance != null) {
                points = points + FocusPoint(at.x, at.y, distance)
            } else {
                focusNote = FocusNote.NotSharp
                if (points.isEmpty()) controller.clearFocus()
            }
        }
    }

    fun removePoint(point: FocusPoint) {
        if (work != Work.Idle || focusing != null) return
        points = points - point
        focusNote = null
        if (points.isEmpty()) controller.clearFocus()
    }

    fun clearPoints() {
        forgetPoints()
        controller.clearFocus()
    }

    fun clearFocusNote() { focusNote = null }

    private fun forgetPoints() {
        focusJob?.cancel()
        focusing = null
        points = emptyList()
        focusNote = null
    }

    fun shoot() {
        if (work != Work.Idle || status != CameraStatus.Ready || focusing != null) return
        val stack = focusStack && controller.canStackFocus
        val several = avoidBlinks && !stack
        val picked = if (stack) points.map { FocusPick(0.5f + it.x * zoom, 0.5f + it.y * zoom, it.distance) } else emptyList()
        work = if (stack && picked.isEmpty()) Work.Scanning else Work.Capturing()
        focusNote = null
        problem = null
        val rotation = controller.photoRotation(deviceDegrees)
        val shape = ratio
        viewModelScope.launch {
            try {
                val span = if (range == 0) controller.suggestedRange() else EvRange(range, range)
                val time = Date()
                val steps = ExposurePlanner.steps(span, frames)
                if (several) {
                    takeSeveral(steps, rotation, shape)
                    return@launch
                }
                val captured = try {
                    if (stack) {
                        controller.captureAllInFocus(steps, picked, mostDistances(steps.size, MOST_FOUND)) { work = Work.Capturing() }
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
                // By the next photo the phone or the subject will have moved, and the distances would be wrong.
                if (picked.isNotEmpty()) clearPoints()
                work = Work.Merging(0)
                pending = withContext(Dispatchers.Default) {
                    // One at a time, so that each full picture can be freed.
                    for (group in captured) group.replaceAll { CapturedFrame(it.image.crop(shape), it.exposure, it.ev, it.lens) }
                    process(captured, time, rotation)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Includes running out of memory: tell the user instead of closing the app.
                Log.e(TAG, "processing failed", e)
                store.clearStaged()
                takeSpool.clear()
                problem = Problem.Save
            } finally {
                spool.clear()
                work = Work.Idle
            }
        }
    }

    /** Takes [TAKES] photos and lets the user choose. */
    private suspend fun takeSeveral(steps: List<Double>, rotation: Int, shape: PhotoRatio) {
        val shots = mutableListOf<Pair<Date, List<ParkedFrame>>>()
        var time = Date()
        try {
            controller.captureTakes(steps, TAKES, onStart = {
                time = Date()
                work = Work.Capturing(it + 1, TAKES)
            }) { captured ->
                shots += time to withContext(Dispatchers.IO) {
                    try {
                        captured.map { ParkedFrame(takeSpool.park(it.image.crop(shape), keep = true), it.exposure, it.ev) }
                    } catch (e: IOException) {
                        throw ParkingFailed(e)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ParkingFailed) {
            // Most likely the storage is full, which is a different message than a camera failure.
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "capture failed", e)
            takeSpool.clear()
            problem = Problem.Capture
            return
        }
        work = Work.Checking
        choosing = withContext(Dispatchers.Default) {
            // Large enough to judge the eyes when zoomed in.
            val takes = shots.map { (time, frames) -> Take(store.preview(frames[0].read(), rotation, 2600), frames, time) }
            val verdict = TakePicker.pick(EyeCheck.look(takes.map { it.preview }))
            Log.i(TAG, "takes=${takes.size} closed=${verdict.closed} best=${verdict.best}")
            Choice(takes, rotation, verdict)
        }
    }

    /** Merges photo [n] of the ones being chosen from, or saves it if there is nothing to merge. */
    fun useTake(n: Int) {
        val choice = choosing ?: return
        if (work != Work.Idle) return
        choice.current = n
        work = if (choice.direct) Work.Saving else Work.Merging(0)
        problem = null
        viewModelScope.launch {
            try {
                val shot = withContext(Dispatchers.Default) {
                    val take = choice.takes[n]
                    // No reference to the frames is kept here, so the merge can free each one as it goes.
                    process(mutableListOf(take.frames.mapTo(ArrayList()) { CapturedFrame(it.read(), it.exposure, it.ev) }), take.time, choice.rotation)
                }
                if (choice.direct) publish(shot) else pending = shot
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "processing failed", e)
                store.clearStaged()
                problem = Problem.Save
            } finally {
                work = Work.Idle
            }
        }
    }

    /** Goes back from the merged photo to the ones it was chosen from. */
    fun chooseAnother() {
        if (work != Work.Idle || choosing == null) return
        pending = null
        problem = null
        store.clearStaged()
    }

    private suspend fun publish(shot: Shot) {
        try {
            val toCard = saveToCard
            val fellBack = withContext(Dispatchers.IO) { store.publishStaged(shot.files, toCard) }
            if (fellBack) Toast.makeText(getApplication(), R.string.card_unavailable, Toast.LENGTH_LONG).show()
            checkCard()
            lastShot = shot
            pending = null
            forgetTakes()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "saving failed", e)
            // Keeps what is left to save, so that trying again makes no duplicates.
            pending = shot
            problem = Problem.Save
        }
    }

    private fun forgetTakes() {
        choosing = null
        takeSpool.clear()
    }

    fun savePending() {
        val shot = pending ?: return
        if (work != Work.Idle) return
        work = Work.Saving
        problem = null
        viewModelScope.launch {
            try {
                publish(shot)
            } finally {
                work = Work.Idle
            }
        }
    }

    /** Throws away the new photo, along with any others it was chosen from. */
    fun discardPending() {
        if (work != Work.Idle) return
        pending = null
        problem = null
        store.clearStaged()
        forgetTakes()
    }

    /** As many focus distances as fit in memory while shooting, up to [limit]. */
    private fun mostDistances(shots: Int, limit: Int): Int {
        val group = shots * controller.photoPixels * 3L / 2
        return if (group == 0L) 1 else (Runtime.getRuntime().maxMemory() * 7 / 10 / group).toInt().coerceIn(1, limit)
    }

    /** Whether merging one group would run out of memory with all the others still loaded. */
    private fun mustPark(groups: Int, shots: Int): Boolean {
        // Per pixel: 1.5 bytes a frame, and while merging about 3 more for each frame of the group plus 13 of work space.
        val needed = controller.photoPixels * (groups * shots * 1.5 + shots * 3 + 13)
        return needed > Runtime.getRuntime().maxMemory() * 0.85
    }

    /** [captured] has one group per focus distance, each with the normal exposure first. */
    private fun process(captured: MutableList<MutableList<CapturedFrame>>, time: Date, rotation: Int): Shot {
        val name = store.newName(time)
        val exposure = captured[0][0].exposure
        val normal = store.preview(captured[0][0].image, rotation)
        val files = mutableListOf<File>()
        val groups = captured.size
        val nearest = captured.indices.maxBy { captured[it][0].lens }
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
        val sharp = mutableListOf<() -> YuvImageData>()
        for (n in 0 until groups) {
            val images = waiting.removeFirst().mapTo(ArrayList()) { it() }
            val r = ExposureFusion.merge(images, anchor = groups == 1) {
                if (groups * shots > 1) work = Work.Merging(if (groups == 1) it else (n * 100 + it) * 7 / (groups * 10))
            }
            dropped += r.droppedFrames
            if (n == 0) single = shots > 1 && r.usedFrames == 1
            val image = r.image
            // The last one is needed again right away.
            sharp += if (park && n < groups - 1) spool.park(image) else ({ image })
        }
        val images = ArrayList<YuvImageData>()
        while (sharp.isNotEmpty()) images += sharp.removeAt(0)()
        // The others are lined up to the nearest one. Where a near thing is blurred it glows over what is behind it,
        // and with such a picture underneath, that glow would stay around the sharp outline.
        images.add(0, images.removeAt(nearest))
        var image = images[0]
        var focusDropped = 0
        if (before != null) {
            val r = FocusStack.merge(images) { work = Work.Merging(70 + it * 3 / 10) }
            image = r.image
            focusDropped = r.droppedImages
            ExposureFusion.anchorTones(image, before)
        }
        val stacked = groups - focusDropped > 1
        Log.i(TAG, "merged groups=$groups shots=$shots parked=$park dropped=$dropped focusDropped=$focusDropped" +
            " nearest=$nearest in ${(System.nanoTime() - started) / 1_000_000}ms" +
            " heap=${(Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) shr 20}MB")
        val merged = store.stage(image, name, rotation, time, exposure)
        // First, so it is the one that gets saved if storage runs out halfway.
        files.add(0, merged)
        Log.i(TAG, "staged ${files.size} file(s) total=${System.currentTimeMillis() - time.time}ms")
        return Shot(store.fullSize(merged, rotation), normal, files, dropped, focusDropped, single && !stacked, stacked)
    }

    override fun onCleared() = controller.release()

    private companion object {
        const val TAG = "ToyCam"

        /** Most focus distances the app chooses by itself, and most the user can choose. */
        const val MOST_FOUND = 3
        const val MOST_PICKED = 5

        /** Photos per press when avoiding blinks. */
        const val TAKES = 3
    }
}
