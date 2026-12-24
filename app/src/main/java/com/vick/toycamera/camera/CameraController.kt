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
import android.util.Log
import android.util.Size
import android.view.Surface
import com.vick.toycamera.fusion.YuvImageData
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.Executor

class CapturedFrame(val image: YuvImageData, val exposure: Exposure, val ev: Double)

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
    private var previewSurface: Surface? = null
    @Volatile private var info: Info? = null
    @Volatile private var lastResult: TotalCaptureResult? = null
    @Volatile private var histogram: IntArray? = null
    private var meterTick = 0
    private var regions: Array<MeteringRectangle>? = null
    private var zoom = 1f
    @Volatile private var burst: Burst? = null
    @Volatile private var focusWait: CompletableDeferred<Unit>? = null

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
        val zoomRange = if (Build.VERSION.SDK_INT >= 30) c[CC.CONTROL_ZOOM_RATIO_RANGE] else null
        val yuvSizes: List<Size> = c[CC.SCALER_STREAM_CONFIGURATION_MAP]!!
            .getOutputSizes(ImageFormat.YUV_420_888).filter { it.width * 3 == it.height * 4 }
        val photoSize: Size? = yuvSizes.filter { it.width.toLong() * it.height <= 13_000_000 }.maxByOrNull { it.width }
        val meterSize: Size? = yuvSizes.filter { it.width >= 320 }.minByOrNull { it.width }
        val previewSize: Size? = c[CC.SCALER_STREAM_CONFIGURATION_MAP]!!.getOutputSizes(SurfaceTexture::class.java)
            .filter { it.width * 3 == it.height * 4 && it.height <= 1080 }.maxByOrNull { it.width }
    }

    private class Burst(val evs: List<Double>, val base: Exposure) {
        val images = HashMap<Long, YuvImageData>()
        val results = HashMap<Long, Pair<Int, Exposure>>()
        val done = CompletableDeferred<List<CapturedFrame>>()

        fun check() {
            if (results.size < evs.size || !images.keys.containsAll(results.keys)) return
            done.complete(results.entries.sortedBy { it.value.first }.map { (time, r) ->
                CapturedFrame(images.getValue(time), r.second, r.second.evFrom(base))
            })
        }
    }

    val hasTwoSides: Boolean by lazy { idFor(true) != null && idFor(false) != null }

    val zoomRange: ClosedFloatingPointRange<Float>
        get() = info?.zoomRange?.let { it.lower..it.upper } ?: 1f..1f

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
                texture.setDefaultBufferSize(preview.width, preview.height)
                previewSurface = Surface(texture)
                photoReader = ImageReader.newInstance(i.photoSize.width, i.photoSize.height, ImageFormat.YUV_420_888, 6)
                    .apply { setOnImageAvailableListener(::onPhoto, handler) }
                meterReader = ImageReader.newInstance(i.meterSize.width, i.meterSize.height, ImageFormat.YUV_420_888, 2)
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
        session = null
        device?.close()
        device = null
        photoReader?.close()
        photoReader = null
        meterReader?.close()
        meterReader = null
        previewSurface?.release()
        previewSurface = null
        lastResult = null
        histogram = null
        regions = null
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
        if (touch != null && i.touchAf) {
            b[CaptureRequest.CONTROL_AF_MODE] = CaptureRequest.CONTROL_AF_MODE_AUTO
            b[CaptureRequest.CONTROL_AF_REGIONS] = touch
        } else if (i.continuousAf) {
            b[CaptureRequest.CONTROL_AF_MODE] = CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        }
        if (touch != null && i.touchAe) b[CaptureRequest.CONTROL_AE_REGIONS] = touch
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
        }
    }

    private fun onMeter(reader: ImageReader) {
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
            // Undo the front preview's mirroring, then rotate from upright view to sensor coordinates.
            val vx = if (i.facingFront) 1 - x else x
            val (sx, sy) = when (i.orientation) {
                90 -> y to 1 - vx
                270 -> 1 - y to vx
                180 -> 1 - vx to 1 - y
                else -> vx to y
            }
            val size = i.active.width() / 8
            val left = (sx * i.active.width() - size / 2).toInt().coerceIn(0, i.active.width() - size)
            val top = (sy * i.active.height() - size / 2).toInt().coerceIn(0, i.active.height() - size)
            regions = arrayOf(MeteringRectangle(left, top, size, size, MeteringRectangle.METERING_WEIGHT_MAX - 1))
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

    // --- Burst ---

    fun suggestedRange(): EvRange = histogram?.let(ExposurePlanner::autoRange) ?: EvRange(2, 2)

    /** Takes one frame per EV step, back to back. The first step must be 0. */
    suspend fun capture(evs: List<Double>): List<CapturedFrame> {
        lockFocus()
        val b = CompletableDeferred<Burst>()
        handler.post {
            try {
                b.complete(startBurst(evs))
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
            handler.post {
                if (burst === running) burst = null
                unlockFocus()
            }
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

    private fun unlockFocus() {
        val s = session ?: return
        guard {
            if (regions == null && info?.continuousAf == true) {
                s.capture(previewRequest().apply {
                    this[CaptureRequest.CONTROL_AF_TRIGGER] = CaptureRequest.CONTROL_AF_TRIGGER_CANCEL
                }.build(), previewCallback, handler)
            }
            startPreview()
        }
    }

    private fun startBurst(evs: List<Double>): Burst {
        val i = checkNotNull(info)
        val s = checkNotNull(session)
        val metered = checkNotNull(lastResult) { "No metering yet" }
        val limits = i.limits!!
        // Some phones brighten after the sensor; count that as ISO.
        val boost = metered[CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST] ?: 100
        val base = Exposure(metered[CaptureResult.SENSOR_EXPOSURE_TIME]!!, metered[CaptureResult.SENSOR_SENSITIVITY]!! * boost / 100)
        val b = Burst(evs, ExposurePlanner.expose(base, 0.0, limits))
        val hasBoost = CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST in i.c.availableCaptureRequestKeys
        val requests = evs.mapIndexed { n, ev ->
            val e = ExposurePlanner.expose(base, ev, limits)
            device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(photoReader!!.surface)
                applyCommon(this)
                this[CaptureRequest.CONTROL_AE_MODE] = CaptureRequest.CONTROL_AE_MODE_OFF
                this[CaptureRequest.SENSOR_EXPOSURE_TIME] = e.timeNs
                this[CaptureRequest.SENSOR_SENSITIVITY] = e.iso
                this[CaptureRequest.SENSOR_FRAME_DURATION] = 0L
                if (hasBoost) this[CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST] = 100
                this[CaptureRequest.CONTROL_AWB_LOCK] = true
                setTag(n)
            }.build()
        }
        burst = b
        Log.i(TAG, "burst metered=$base boost=$boost evs=$evs")
        s.captureBurst(requests, object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(cs: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                val got = Exposure(result[CaptureResult.SENSOR_EXPOSURE_TIME]!!, result[CaptureResult.SENSOR_SENSITIVITY]!!)
                val n = request.tag as Int
                val time = result[CaptureResult.SENSOR_TIMESTAMP]!!
                Log.i(TAG, "frame $n wanted ev=%.2f asked=%d/%d got=%d/%d actual ev=%.2f t=%dms".format(
                    evs[n], request[CaptureRequest.SENSOR_EXPOSURE_TIME], request[CaptureRequest.SENSOR_SENSITIVITY],
                    got.timeNs, got.iso, got.evFrom(b.base), time / 1_000_000))
                b.results[time] = n to got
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
    }
}
