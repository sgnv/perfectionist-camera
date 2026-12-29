package com.vick.toycamera.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics as CC
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import com.vick.toycamera.fusion.YuvImageData
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.Executor
import kotlin.math.abs

/** [lens] is the focus distance in diopters, 0 when the phone does not say. */
class CapturedFrame(val image: YuvImageData, val exposure: Exposure, val ev: Double, val lens: Float = 0f)

/** A point of the upright 3:4 preview, both coordinates 0..1, that was in focus with the lens at [lens] diopters. */
class FocusPick(val x: Float, val y: Float, val lens: Float)

enum class CameraStatus { Closed, Opening, Ready, Unsupported, Error }

/** Owns the camera: preview, metering, focus, and the burst of differently exposed frames. */
class CameraController(context: Context, private val onStatus: (CameraStatus) -> Unit) {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    // Everything below is only touched on the camera thread unless marked volatile.
    private var generation = 0
    private var device: CameraDevice? = null
    @Volatile private var session: CameraCaptureSession? = null
    private var photoReader: ImageReader? = null
    private var meterReader: ImageReader? = null
    private var previewTexture: SurfaceTexture? = null
    private var previewSurface: Surface? = null
    @Volatile private var info: Info? = null
    @Volatile private var lastResult: TotalCaptureResult? = null
    @Volatile private var histogram: IntArray? = null
    private var meterTick = 0
    private var regions: Array<MeteringRectangle>? = null
    /** Whether [regions] are only for focusing, and the light is still measured over the whole picture. */
    private var focusOnly = false
    private var pointWait: PointWait? = null
    @Volatile private var zoom = 1f
    @Volatile private var burst: Burst? = null
    @Volatile private var focusWait: CompletableDeferred<Unit>? = null
    /** Lens position in diopters while the app moves the lens itself; null leaves it to autofocus. */
    private var lensAt: Float? = null
    private var lensWait: CompletableDeferred<Unit>? = null
    private var lensFrames = 0
    private var scan: Scan? = null

    private class Info(val id: String, val c: CC) {
        val facingFront = c[CC.LENS_FACING] == CC.LENS_FACING_FRONT
        val orientation = c[CC.SENSOR_ORIENTATION] ?: 90
        val active: Rect = c[CC.SENSOR_INFO_ACTIVE_ARRAY_SIZE]!!
        val limits: SensorLimits? = run {
            val t = c[CC.SENSOR_INFO_EXPOSURE_TIME_RANGE]
            val s = c[CC.SENSOR_INFO_SENSITIVITY_RANGE]
            if (t == null || s == null) null else SensorLimits(t.lower, t.upper, s.lower, s.upper)
        }
        val manual = c[CC.REQUEST_AVAILABLE_CAPABILITIES]
            ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true && limits != null
        val afModes = c[CC.CONTROL_AF_AVAILABLE_MODES] ?: intArrayOf()
        val continuousAf = CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in afModes
        val touchAf = CaptureRequest.CONTROL_AF_MODE_AUTO in afModes && (c[CC.CONTROL_MAX_REGIONS_AF] ?: 0) > 0
        val touchAe = (c[CC.CONTROL_MAX_REGIONS_AE] ?: 0) > 0
        val presetCurve = c[CC.TONEMAP_AVAILABLE_TONE_MAP_MODES]
            ?.contains(CameraMetadata.TONEMAP_MODE_PRESET_CURVE) == true
        val nearestFocus = c[CC.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f
        val movableLens = nearestFocus > 0 && CaptureRequest.CONTROL_AF_MODE_OFF in afModes &&
            CaptureRequest.LENS_FOCUS_DISTANCE in c.availableCaptureRequestKeys
        val zoomRange = if (Build.VERSION.SDK_INT >= 30) c[CC.CONTROL_ZOOM_RATIO_RANGE] else null
        val yuvSizes: List<Size> = c[CC.SCALER_STREAM_CONFIGURATION_MAP]!!
            .getOutputSizes(ImageFormat.YUV_420_888).filter { it.width * 3 == it.height * 4 }
        val photoSize: Size? = yuvSizes.filter { it.width.toLong() * it.height <= 13_000_000 }.maxByOrNull { it.width }
        val meterSize: Size? = yuvSizes.filter { it.width >= 640 }.minByOrNull { it.width }
        val previewSize: Size? = c[CC.SCALER_STREAM_CONFIGURATION_MAP]!!.getOutputSizes(SurfaceTexture::class.java)
            .filter { it.width * 3 == it.height * 4 && it.height <= 1080 }.maxByOrNull { it.width }
    }

    /** Small pictures taken while the lens sweeps through its range. */
    private class Scan(val count: Int) {
        val tiles = HashMap<Long, FloatArray>()
        /** Lens position per frame, or null when the lens may have been moving. */
        val positions = HashMap<Long, Float?>()
        var failed = 0
        val done = CompletableDeferred<Unit>()

        fun check() {
            if (positions.size + failed >= count && tiles.keys.containsAll(positions.keys)) done.complete(Unit)
        }

        fun samples() = positions.mapNotNull { (time, at) ->
            val t = tiles[time]
            if (at == null || t == null) null else FocusSample(at, t)
        }
    }

    /** Waits for autofocus to finish at one point. */
    private class PointWait {
        val done = CompletableDeferred<Float?>()
        /** The frame that started the focusing. Earlier ones say nothing about this point. */
        var from = Long.MAX_VALUE
        var searched = false
    }

    /** What the light meter said; shared by all frames that are merged together. */
    private class Metered(val base: Exposure, val boost: Int)

    private class Burst(val evs: List<Double>, val base: Exposure) {
        val images = HashMap<Long, YuvImageData>()
        val results = HashMap<Long, Triple<Int, Exposure, Float>>()
        val done = CompletableDeferred<List<CapturedFrame>>()

        fun check() {
            if (results.size < evs.size || !images.keys.containsAll(results.keys)) return
            done.complete(results.entries.sortedBy { it.value.first }.map { (time, r) ->
                CapturedFrame(images.getValue(time), r.second, r.second.evFrom(base), r.third)
            })
        }
    }

    val hasTwoSides: Boolean by lazy { idFor(true) != null && idFor(false) != null }

    val zoomRange: ClosedFloatingPointRange<Float>
        get() = info?.zoomRange?.let { it.lower..it.upper } ?: 1f..1f

    /** Whether the lens can be moved to a chosen distance. */
    val canStackFocus: Boolean get() = info?.movableLens == true

    /** Whether the lens can focus on a chosen point and return to that distance later. */
    val canPickFocus: Boolean get() = info?.let { it.movableLens && it.touchAf } == true

    val photoPixels: Int get() = info?.photoSize?.let { it.width * it.height } ?: 0

    private fun idFor(front: Boolean): String? = try {
        manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it)[CC.LENS_FACING] == if (front) CC.LENS_FACING_FRONT else CC.LENS_FACING_BACK
        }
    } catch (e: CameraAccessException) {
        null
    }

    /** Clockwise rotation that makes the photo upright when the phone is turned by [deviceDegrees]. */
    fun photoRotation(deviceDegrees: Int): Int {
        val i = info ?: return 0
        return if (i.facingFront) (i.orientation - deviceDegrees + 360) % 360 else (i.orientation + deviceDegrees) % 360
    }

    // --- Opening and closing ---

    @SuppressLint("MissingPermission")
    fun open(texture: SurfaceTexture, front: Boolean) {
        handler.post {
            closeNow()
            val run = ++generation
            onStatus(CameraStatus.Opening)
            try {
                val id = idFor(front) ?: idFor(!front) ?: return@post onStatus(CameraStatus.Error)
                val i = Info(id, manager.getCameraCharacteristics(id))
                val preview = i.previewSize
                if (!i.manual || i.photoSize == null || i.meterSize == null || preview == null) {
                    return@post onStatus(CameraStatus.Unsupported)
                }
                info = i
                previewTexture = texture
                fixPreviewSize(texture)
                previewSurface = Surface(texture)
                photoReader = ImageReader.newInstance(i.photoSize.width, i.photoSize.height, ImageFormat.YUV_420_888, 6)
                    .apply { setOnImageAvailableListener(::onPhoto, handler) }
                meterReader = ImageReader.newInstance(i.meterSize.width, i.meterSize.height, ImageFormat.YUV_420_888, 4)
                    .apply { setOnImageAvailableListener(::onMeter, handler) }
                Log.i(TAG, "camera $id photo=${i.photoSize} preview=$preview limits=${i.limits}")
                manager.openCamera(id, executor, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (run != generation) return camera.close()
                        device = camera
                        guard { createSession(camera, run) }
                    }

                    override fun onDisconnected(camera: CameraDevice) = lost(camera)

                    override fun onError(camera: CameraDevice, error: Int) {
                        Log.w(TAG, "camera error $error")
                        lost(camera)
                    }

                    private fun lost(camera: CameraDevice) {
                        camera.close()
                        if (run == generation) {
                            closeNow()
                            onStatus(CameraStatus.Error)
                        }
                    }
                })
            } catch (e: Exception) {
                fail(e)
            }
        }
    }

    /**
     * Gives the preview buffer the camera's size again. TextureView changes it to its own size whenever it is
     * resized, and a session set up with that size shows a stretched picture. Safe to call from any thread.
     */
    fun fixPreviewSize(texture: SurfaceTexture) {
        val size = info?.previewSize ?: return
        texture.setDefaultBufferSize(size.width, size.height)
    }

    fun close() {
        handler.post {
            generation++
            closeNow()
            onStatus(CameraStatus.Closed)
        }
    }

    fun release() {
        handler.post {
            generation++
            closeNow()
            thread.quitSafely()
        }
    }

    private fun closeNow() {
        burst?.done?.completeExceptionally(IOException("Camera closed"))
        burst = null
        scan?.done?.complete(Unit)
        scan = null
        lensWait?.complete(Unit)
        lensWait = null
        lensAt = null
        pointWait?.done?.complete(null)
        pointWait = null
        session = null
        device?.close()
        device = null
        photoReader?.close()
        photoReader = null
        meterReader?.close()
        meterReader = null
        previewSurface?.release()
        previewSurface = null
        previewTexture = null
        lastResult = null
        histogram = null
        regions = null
        focusOnly = false
        zoom = 1f
    }

    private fun fail(e: Exception) {
        Log.e(TAG, "camera failure", e)
        closeNow()
        onStatus(CameraStatus.Error)
    }

    private inline fun guard(block: () -> Unit) {
        try {
            block()
        } catch (e: CameraAccessException) {
            fail(e)
        } catch (e: IllegalStateException) {
            fail(e)
        } catch (e: IllegalArgumentException) {
            fail(e)
        }
    }

    private fun createSession(camera: CameraDevice, run: Int) {
        // The view may have been resized while the camera was opening.
        previewTexture?.let(::fixPreviewSize)
        val outputs = listOf(previewSurface!!, meterReader!!.surface, photoReader!!.surface).map { OutputConfiguration(it) }
        camera.createCaptureSession(
            SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (run != generation) return
                        session = s
                        guard {
                            startPreview()
                            onStatus(CameraStatus.Ready)
                        }
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        if (run == generation) fail(IllegalStateException("Session configuration failed"))
                    }
                }),
        )
    }

    // --- Preview ---

    private fun previewRequest(): CaptureRequest.Builder {
        val b = device!!.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        b.addTarget(previewSurface!!)
        b.addTarget(meterReader!!.surface)
        applyCommon(b)
        b[CaptureRequest.CONTROL_AE_MODE] = CaptureRequest.CONTROL_AE_MODE_ON
        return b
    }

    /** Settings the preview and every burst frame share, so that only the exposure differs. */
    private fun applyCommon(b: CaptureRequest.Builder) {
        val i = info!!
        b[CaptureRequest.CONTROL_MODE] = CaptureRequest.CONTROL_MODE_AUTO
        val touch = regions
        val lens = lensAt
        if (lens != null) {
            b[CaptureRequest.CONTROL_AF_MODE] = CaptureRequest.CONTROL_AF_MODE_OFF
            b[CaptureRequest.LENS_FOCUS_DISTANCE] = lens
            // Keeps the colours the same from one focus distance to the next.
            b[CaptureRequest.CONTROL_AWB_LOCK] = true
        } else if (touch != null && i.touchAf) {
            b[CaptureRequest.CONTROL_AF_MODE] = CaptureRequest.CONTROL_AF_MODE_AUTO
            b[CaptureRequest.CONTROL_AF_REGIONS] = touch
        } else if (i.continuousAf) {
            b[CaptureRequest.CONTROL_AF_MODE] = CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        }
        if (touch != null && i.touchAe && !focusOnly) b[CaptureRequest.CONTROL_AE_REGIONS] = touch
        if (i.presetCurve) {
            // A fixed curve: the automatic one may brighten each frame differently and undo the bracketing.
            b[CaptureRequest.TONEMAP_MODE] = CaptureRequest.TONEMAP_MODE_PRESET_CURVE
            b[CaptureRequest.TONEMAP_PRESET_CURVE] = CaptureRequest.TONEMAP_PRESET_CURVE_SRGB
        }
        if (Build.VERSION.SDK_INT >= 30 && i.zoomRange != null) b[CaptureRequest.CONTROL_ZOOM_RATIO] = zoom
    }

    private fun startPreview() {
        session?.setRepeatingRequest(previewRequest().build(), previewCallback, handler)
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            if (s !== session) return
            lastResult = result
            val af = result[CaptureResult.CONTROL_AF_STATE]
            if (af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED || af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED) {
                focusWait?.complete(Unit)
            }
            pointWait?.let { checkPoint(it, request, result) }
            val lens = lensAt
            if (lens != null && request[CaptureRequest.LENS_FOCUS_DISTANCE] == lens) {
                // The first frames may still carry the state from before the move.
                if (++lensFrames >= 4 && isStill(result) && isNear(result, lens)) lensWait?.complete(Unit)
            }
        }
    }

    /** Not every phone reports the lens state; those that do not are taken at their word. */
    private fun isStill(result: TotalCaptureResult) =
        (result[CaptureResult.LENS_STATE] ?: CaptureResult.LENS_STATE_STATIONARY) == CaptureResult.LENS_STATE_STATIONARY

    /** Some phones say the lens is still before it has even started to move. */
    private fun isNear(result: TotalCaptureResult, distance: Float) =
        result[CaptureResult.LENS_FOCUS_DISTANCE]?.let { abs(it - distance) <= 0.1f } ?: true

    private fun checkPoint(wait: PointWait, request: CaptureRequest, result: TotalCaptureResult) {
        if (request.tag === wait) wait.from = result.frameNumber
        if (result.frameNumber <= wait.from) return
        when (result[CaptureResult.CONTROL_AF_STATE]) {
            CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN -> wait.searched = true
            CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> {
                // Until the search shows up, this may still be about the point before. A very quick search may never show up.
                if ((wait.searched || result.frameNumber > wait.from + 10) && isStill(result)) {
                    wait.done.complete(result[CaptureResult.LENS_FOCUS_DISTANCE])
                }
            }
            CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> {
                if (wait.searched || result.frameNumber > wait.from + 10) wait.done.complete(null)
            }
        }
    }

    private fun onMeter(reader: ImageReader) {
        val scanning = scan
        if (scanning != null) {
            // Every picture counts here, not just the latest.
            reader.acquireNextImage()?.use {
                scanning.tiles[it.timestamp] = FocusPlanner.sharpness(plane(it.planes[0], it.width, it.height), it.width, it.height)
                scanning.check()
            }
            return
        }
        val image = reader.acquireLatestImage() ?: return
        image.use {
            if (meterTick++ % 4 != 0) return
            val plane = it.planes[0]
            val row = ByteArray(it.width)
            val hist = IntArray(256)
            for (y in 0 until it.height step 2) {
                plane.buffer.position(y * plane.rowStride)
                plane.buffer.get(row)
                for (x in row.indices step 2) hist[row[x].toInt() and 255]++
            }
            histogram = hist
        }
    }

    fun setZoom(value: Float) {
        handler.post {
            val range = info?.zoomRange ?: return@post
            zoom = range.clamp(value)
            if (session != null && burst == null) guard { startPreview() }
        }
    }

    /** Focus and meter at a point of the upright 3:4 preview, both coordinates 0..1. */
    fun focusAt(x: Float, y: Float) {
        handler.post {
            val i = info ?: return@post
            val s = session ?: return@post
            if (burst != null || !(i.touchAf || i.touchAe)) return@post
            regions = arrayOf(regionAt(i, x, y, i.active.width() / 8))
            focusOnly = false
            guard {
                startPreview()
                if (i.touchAf) {
                    s.capture(previewRequest().apply {
                        this[CaptureRequest.CONTROL_AF_TRIGGER] = CaptureRequest.CONTROL_AF_TRIGGER_START
                    }.build(), previewCallback, handler)
                }
            }
        }
    }

    /**
     * Focuses on a small area around a point of the upright 3:4 preview and stays there.
     * Returns the lens distance in diopters, or null when nothing there could be brought into focus.
     */
    suspend fun focusPoint(x: Float, y: Float): Float? {
        val wait = PointWait()
        handler.post {
            val i = info
            val s = session
            if (i == null || s == null || burst != null || !canPickFocus) {
                wait.done.complete(null)
                return@post
            }
            pointWait = wait
            regions = arrayOf(regionAt(i, x, y, i.active.width() / 12))
            focusOnly = true
            guard {
                // Forget the point before, so that its result is not taken for this one.
                s.capture(previewRequest().apply {
                    this[CaptureRequest.CONTROL_AF_TRIGGER] = CaptureRequest.CONTROL_AF_TRIGGER_CANCEL
                }.build(), previewCallback, handler)
                startPreview()
                s.capture(previewRequest().apply {
                    this[CaptureRequest.CONTROL_AF_TRIGGER] = CaptureRequest.CONTROL_AF_TRIGGER_START
                    setTag(wait)
                }.build(), previewCallback, handler)
            }
        }
        try {
            // In dim light a search takes a few seconds.
            val at = withTimeoutOrNull(6_000) { wait.done.await() }
            Log.i(TAG, "focus point %.2f,%.2f lens=%s".format(x, y, at))
            return at
        } finally {
            handler.post { if (pointWait === wait) pointWait = null }
        }
    }

    /** Forgets any touched point and lets the camera focus by itself again. */
    fun clearFocus() {
        handler.post {
            if (burst != null || regions == null) return@post
            regions = null
            focusOnly = false
            unlockFocus()
        }
    }

    private fun regionAt(i: Info, x: Float, y: Float, size: Int): MeteringRectangle {
        // Undo the front preview's mirroring, then rotate from upright view to sensor coordinates.
        val vx = if (i.facingFront) 1 - x else x
        val (sx, sy) = when (i.orientation) {
            90 -> y to 1 - vx
            270 -> 1 - y to vx
            180 -> 1 - vx to 1 - y
            else -> vx to y
        }
        val left = (sx * i.active.width() - size / 2).toInt().coerceIn(0, i.active.width() - size)
        val top = (sy * i.active.height() - size / 2).toInt().coerceIn(0, i.active.height() - size)
        return MeteringRectangle(left, top, size, size, MeteringRectangle.METERING_WEIGHT_MAX - 1)
    }

    // --- Burst ---

    fun suggestedRange(): EvRange = histogram?.let(ExposurePlanner::autoRange) ?: EvRange(2, 2)

    /** Takes one frame per EV step, back to back. The first step must be 0. */
    suspend fun capture(evs: List<Double>): List<CapturedFrame> {
        lockFocus()
        try {
            return runBurst(evs, null)
        } finally {
            handler.post { unlockFocus() }
        }
    }

    /**
     * Takes [takes] complete photos of one frame per EV step, all with the same focus and light.
     * They start at least [TAKE_GAP_MS] apart. The next one waits until [onTake] is done with the frames.
     */
    suspend fun captureTakes(evs: List<Double>, takes: Int, onStart: (Int) -> Unit, onTake: suspend (List<CapturedFrame>) -> Unit) {
        lockFocus()
        try {
            val metered = lastResult?.let(::meter)
            var next = SystemClock.elapsedRealtime()
            for (n in 0 until takes) {
                delay(next - SystemClock.elapsedRealtime())
                next = SystemClock.elapsedRealtime() + TAKE_GAP_MS
                onStart(n)
                onTake(runBurst(evs, metered))
            }
        } finally {
            handler.post { unlockFocus() }
        }
    }

    /**
     * Takes one frame per EV step at each of the [picked] distances, the first one first. If none were picked, it finds
     * the distances at which there is something to see, and starts where the camera was already focused.
     * A flat scene gives one group.
     */
    suspend fun captureAllInFocus(
        evs: List<Double>, picked: List<FocusPick>, mostDistances: Int, onScanned: () -> Unit,
    ): List<List<CapturedFrame>> {
        lockFocus()
        val metered = lastResult?.let(::meter)
        // Autofocus can report going closer than the lens may be sent by hand.
        val current = lastResult?.get(CaptureResult.LENS_FOCUS_DISTANCE)?.coerceIn(0f, info?.nearestFocus ?: 0f)
        try {
            if (metered == null || current == null || !canStackFocus) return listOf(runBurst(evs, null))
            val distances = if (picked.isEmpty()) findDistances(metered, current, mostDistances)
                else FocusPlanner.fromPoints(picked.map { it.lens }, tolerance())
            Log.i(TAG, "focus at $current, picked ${picked.map { it.lens }}, using $distances")
            onScanned()
            return distances.map {
                val pick = picked.find { p -> p.lens == it }
                if (pick == null || !focusAgain(pick)) moveLens(it.coerceAtMost(info?.nearestFocus ?: 0f))
                runBurst(evs, metered)
            }
        } finally {
            handler.post {
                lensAt = null
                lensWait = null
                scan = null
                unlockFocus(moved = true)
            }
        }
    }

    private suspend fun findDistances(metered: Metered, current: Float, most: Int): List<Float> {
        val started = CompletableDeferred<Scan?>()
        handler.post {
            started.complete(try {
                startScan(metered)
            } catch (e: Exception) {
                Log.w(TAG, "focus scan failed", e)
                scan = null
                null
            })
        }
        val running = started.await() ?: return listOf(current)
        withTimeoutOrNull(5_000) { running.done.await() }
        val plan = CompletableDeferred<List<Float>>()
        handler.post {
            if (scan === running) scan = null
            val samples = running.samples()
            Log.i(TAG, "focus scan usable at ${samples.map { it.distance }.sorted()}")
            // After a touch the user has already said what matters most.
            plan.complete(FocusPlanner.plan(samples, current, regions != null, tolerance(), most))
        }
        return plan.await()
    }

    private fun tolerance(): Float {
        val i = info
        val focal = i?.c?.get(CC.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val aperture = i?.c?.get(CC.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull()
        val sensor = i?.c?.get(CC.SENSOR_INFO_PHYSICAL_SIZE)?.width
        val photo = i?.photoSize?.width
        if (focal == null || aperture == null || sensor == null || photo == null) return 0.5f
        return FocusPlanner.tolerance(focal, aperture, sensor, photo, zoom)
    }

    private fun startScan(metered: Metered): Scan {
        val i = checkNotNull(info)
        val s = checkNotNull(session)
        // Short enough that the sweep is quick and hand movement does not blur it.
        val usual = metered.base
        val time = minOf(usual.timeNs, 1_000_000_000L / 30)
        val iso = usual.iso.toDouble() * usual.timeNs / time
        val exposure = ExposurePlanner.expose(Exposure(time, iso.toInt()), 0.0, i.limits!!)
        val requests = FocusPlanner.scanSteps(i.nearestFocus).flatMapIndexed { n, distance ->
            // The lens does not move in step with the frames: on some phones it is two frames early, on others late.
            // So only frames in the middle of each step are used; two, because a busy phone sometimes drops one. Getting to the first step takes longer.
            val repeats = if (n == 0) 8 else 5
            List(repeats) { turn ->
                previewRequest().apply {
                    this[CaptureRequest.CONTROL_AF_MODE] = CaptureRequest.CONTROL_AF_MODE_OFF
                    this[CaptureRequest.LENS_FOCUS_DISTANCE] = distance
                    setExposure(this, exposure)
                    setTag(turn == repeats - 4 || turn == repeats - 3)
                }.build()
            }
        }
        val running = Scan(requests.size)
        // Stops ordinary preview frames from slipping in between and moving the lens back.
        s.stopRepeating()
        scan = running
        s.captureBurst(requests, object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(cs: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                val time = result[CaptureResult.SENSOR_TIMESTAMP]!!
                running.positions[time] = if (request.tag == true) result[CaptureResult.LENS_FOCUS_DISTANCE] else null
                running.check()
            }

            override fun onCaptureFailed(cs: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                running.failed++
                running.check()
            }
        }, handler)
        return running
    }

    /**
     * Autofocus can go closer than the lens may be sent by hand on some phones. Such a point has to be focused on again.
     * Returns false when that is not needed or did not work.
     */
    private suspend fun focusAgain(pick: FocusPick): Boolean {
        if (pick.lens <= (info?.nearestFocus ?: 0f) + 0.05f) return false
        handler.post { lensAt = null }
        return focusPoint(pick.x, pick.y) != null
    }

    private suspend fun moveLens(distance: Float) {
        val wait = CompletableDeferred<Unit>()
        handler.post {
            lensAt = distance
            lensWait = wait
            lensFrames = 0
            guard { startPreview() }
        }
        // If the lens never reports that it stopped, it has had plenty of time by then.
        withTimeoutOrNull(1_000) { wait.await() }
    }

    private suspend fun runBurst(evs: List<Double>, metered: Metered?): List<CapturedFrame> {
        val b = CompletableDeferred<Burst>()
        handler.post {
            try {
                b.complete(startBurst(evs, metered ?: meter(checkNotNull(lastResult) { "No metering yet" })))
            } catch (e: Exception) {
                burst = null
                b.completeExceptionally(IOException("Burst could not start", e))
            }
        }
        val running = b.await()
        try {
            return withTimeout(8_000) { running.done.await() }
        } catch (e: TimeoutCancellationException) {
            throw IOException("Burst timed out", e)
        } finally {
            handler.post { if (burst === running) burst = null }
        }
    }

    private suspend fun lockFocus() {
        val wait = CompletableDeferred<Unit>()
        handler.post {
            val i = info
            val s = session
            // After a touch the lens is already locked.
            if (i == null || s == null || !i.continuousAf || regions != null) {
                wait.complete(Unit)
                return@post
            }
            focusWait = wait
            try {
                s.capture(previewRequest().apply {
                    this[CaptureRequest.CONTROL_AF_TRIGGER] = CaptureRequest.CONTROL_AF_TRIGGER_START
                }.build(), previewCallback, handler)
            } catch (e: Exception) {
                Log.w(TAG, "focus lock failed", e)
                wait.complete(Unit)
            }
        }
        withTimeoutOrNull(900) { wait.await() }
        focusWait = null
    }

    /** [moved] means the lens is no longer where the user's touch put it. */
    private fun unlockFocus(moved: Boolean = false) {
        val s = session ?: return
        guard {
            if (moved && regions != null && info?.touchAf == true) {
                startPreview()
                s.capture(previewRequest().apply {
                    this[CaptureRequest.CONTROL_AF_TRIGGER] = CaptureRequest.CONTROL_AF_TRIGGER_START
                }.build(), previewCallback, handler)
                return
            }
            if (regions == null && info?.continuousAf == true) {
                s.capture(previewRequest().apply {
                    this[CaptureRequest.CONTROL_AF_TRIGGER] = CaptureRequest.CONTROL_AF_TRIGGER_CANCEL
                }.build(), previewCallback, handler)
            }
            startPreview()
        }
    }

    private fun meter(result: TotalCaptureResult): Metered {
        // Some phones brighten after the sensor; count that as ISO.
        val boost = result[CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST] ?: 100
        return Metered(Exposure(result[CaptureResult.SENSOR_EXPOSURE_TIME]!!, result[CaptureResult.SENSOR_SENSITIVITY]!! * boost / 100), boost)
    }

    private fun setExposure(b: CaptureRequest.Builder, e: Exposure) {
        b[CaptureRequest.CONTROL_AE_MODE] = CaptureRequest.CONTROL_AE_MODE_OFF
        b[CaptureRequest.SENSOR_EXPOSURE_TIME] = e.timeNs
        b[CaptureRequest.SENSOR_SENSITIVITY] = e.iso
        b[CaptureRequest.SENSOR_FRAME_DURATION] = 0L
        if (CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST in info!!.c.availableCaptureRequestKeys) {
            b[CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST] = 100
        }
        b[CaptureRequest.CONTROL_AWB_LOCK] = true
    }

    private fun startBurst(evs: List<Double>, metered: Metered): Burst {
        val i = checkNotNull(info)
        val s = checkNotNull(session)
        val limits = i.limits!!
        val base = metered.base
        val b = Burst(evs, ExposurePlanner.expose(base, 0.0, limits))
        val requests = evs.mapIndexed { n, ev ->
            val e = ExposurePlanner.expose(base, ev, limits)
            device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(photoReader!!.surface)
                applyCommon(this)
                setExposure(this, e)
                setTag(n)
            }.build()
        }
        burst = b
        Log.i(TAG, "burst metered=$base boost=${metered.boost} lens=$lensAt evs=$evs")
        s.captureBurst(requests, object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(cs: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                val got = Exposure(result[CaptureResult.SENSOR_EXPOSURE_TIME]!!, result[CaptureResult.SENSOR_SENSITIVITY]!!)
                val n = request.tag as Int
                val time = result[CaptureResult.SENSOR_TIMESTAMP]!!
                Log.i(TAG, "frame $n wanted ev=%.2f asked=%d/%d got=%d/%d actual ev=%.2f lens=%s t=%dms".format(
                    evs[n], request[CaptureRequest.SENSOR_EXPOSURE_TIME], request[CaptureRequest.SENSOR_SENSITIVITY],
                    got.timeNs, got.iso, got.evFrom(b.base), result[CaptureResult.LENS_FOCUS_DISTANCE], time / 1_000_000))
                b.results[time] = Triple(n, got, result[CaptureResult.LENS_FOCUS_DISTANCE] ?: 0f)
                b.check()
            }

            override fun onCaptureFailed(cs: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                b.done.completeExceptionally(IOException("Frame failed: ${failure.reason}"))
            }
        }, handler)
        return b
    }

    private fun onPhoto(reader: ImageReader) {
        val image = reader.acquireNextImage() ?: return
        image.use {
            val b = burst ?: return
            try {
                b.images[it.timestamp] = copy(it)
                b.check()
            } catch (e: OutOfMemoryError) {
                b.done.completeExceptionally(IOException("Not enough memory", e))
            }
        }
    }

    private fun copy(image: Image): YuvImageData {
        val w = image.width
        val h = image.height
        return YuvImageData(w, h, plane(image.planes[0], w, h), plane(image.planes[1], w / 2, h / 2), plane(image.planes[2], w / 2, h / 2))
    }

    private fun plane(p: Image.Plane, w: Int, h: Int): ByteArray {
        val out = ByteArray(w * h)
        val buffer = p.buffer
        if (p.pixelStride == 1) {
            for (y in 0 until h) {
                buffer.position(y * p.rowStride)
                buffer.get(out, y * w, w)
            }
        } else {
            val row = ByteArray((w - 1) * p.pixelStride + 1)
            for (y in 0 until h) {
                buffer.position(y * p.rowStride)
                buffer.get(row)
                val o = y * w
                for (x in 0 until w) out[o + x] = row[x * p.pixelStride]
            }
        }
        return out
    }

    private companion object {
        const val TAG = "ToyCam"

        /** Longer than a blink, so that one blink does not spoil two photos. */
        const val TAKE_GAP_MS = 500L
    }
}
