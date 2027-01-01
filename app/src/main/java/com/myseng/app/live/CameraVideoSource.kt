package com.myseng.app.live

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import kotlin.math.abs

/**
 * Nguồn camera (Camera2) phát trực tiếp vào SurfaceTexture của GL compositor (zero-copy).
 * Không tắt livestream khi camera lỗi/ngắt kết nối — chỉ báo Mất nguồn và tự mở lại.
 */
class CameraVideoSource(
    private val context: Context,
    val layerId: String,
    @Volatile var lensFacing: Int,
    private val outputSurface: Surface,
    private val preferredW: Int,
    private val preferredH: Int,
    private val onSize: (Int, Int) -> Unit,
    private val onStatus: (SourceStatus) -> Unit
) {
    private val thread = HandlerThread("live-cam-$layerId").apply { start() }
    private val handler = Handler(thread.looper)
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    @Volatile
    var status: SourceStatus = SourceStatus.IDLE
        private set

    @Volatile
    private var released = false
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var openedId: String? = null
    private var retryCount = 0
    private var availabilityCallback: CameraManager.AvailabilityCallback? = null

    private val retryRunnable = Runnable {
        if (!released) openInternal()
    }

    fun start() {
        val cb = object : CameraManager.AvailabilityCallback() {
            override fun onCameraAvailable(cameraId: String) {
                if (!released && cameraId == openedId && device == null) {
                    handler.postDelayed(retryRunnable, 500)
                }
            }
        }
        availabilityCallback = cb
        runCatching { manager.registerAvailabilityCallback(cb, handler) }
        handler.post { openInternal() }
    }

    fun updateLensFacing(newFacing: Int) {
        if (lensFacing == newFacing) return
        lensFacing = newFacing
        handler.post {
            retryCount = 0
            openInternal()
        }
    }

    fun reconnectNow() {
        handler.post {
            handler.removeCallbacks(retryRunnable)
            retryCount = 0
            openInternal()
        }
    }

    private fun pickCameraId(facing: Int): String? {
        return runCatching {
            val ids = manager.cameraIdList
            for (id in ids) {
                val ch = manager.getCameraCharacteristics(id)
                val f = ch.get(CameraCharacteristics.LENS_FACING)
                if (facing == 1 && f == CameraCharacteristics.LENS_FACING_FRONT) return id
                if (facing != 1 && f == CameraCharacteristics.LENS_FACING_BACK) return id
            }
            ids.firstOrNull()
        }.getOrNull()
    }

    private fun openInternal() {
        if (released) return
        closeInternal()
        val id = pickCameraId(lensFacing)
        if (id == null) {
            setStatus(SourceStatus.ERROR)
            scheduleRetry()
            return
        }
        openedId = id
        setStatus(SourceStatus.CONNECTING)
        try {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (released) {
                        runCatching { camera.close() }
                        return
                    }
                    device = camera
                    createSession(camera, id)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    runCatching { camera.close() }
                    if (device === camera) device = null
                    if (!released) {
                        setStatus(SourceStatus.OFFLINE)
                        scheduleRetry()
                    }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    runCatching { camera.close() }
                    if (device === camera) device = null
                    if (!released) {
                        setStatus(SourceStatus.ERROR)
                        scheduleRetry()
                    }
                }
            }, handler)
        } catch (e: Exception) {
            setStatus(SourceStatus.ERROR)
            scheduleRetry()
        }
    }

    private fun chooseSize(id: String): Size? {
        val ch = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: return null
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val sizes = map.getOutputSizes(SurfaceTexture::class.java) ?: return null
        if (sizes.isEmpty()) return null
        val targetRatio = preferredW.toFloat() / preferredH.coerceAtLeast(1)
        val targetArea = preferredW.toLong() * preferredH
        return sizes.minByOrNull { s ->
            val ratioPenalty = abs(s.width.toFloat() / s.height.coerceAtLeast(1) - targetRatio) * 100000f
            val areaPenalty = abs(s.width.toLong() * s.height - targetArea).toFloat() / 1000f
            ratioPenalty + areaPenalty
        }
    }

    private fun createSession(camera: CameraDevice, id: String) {
        try {
            val size = chooseSize(id)
            if (size != null) {
                onSize(size.width, size.height)
            }
            val cb = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (released || device !== camera) {
                        runCatching { s.close() }
                        return
                    }
                    session = s
                    try {
                        val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                        req.addTarget(outputSurface)
                        val ch = manager.getCameraCharacteristics(id)
                        val afModes = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                        if (afModes != null && afModes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)) {
                            req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        }
                        req.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        req.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        s.setRepeatingRequest(req.build(), null, handler)
                        retryCount = 0
                        setStatus(SourceStatus.ONLINE)
                    } catch (e: Exception) {
                        setStatus(SourceStatus.ERROR)
                        scheduleRetry()
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (!released) {
                        setStatus(SourceStatus.ERROR)
                        scheduleRetry()
                    }
                }
            }
            @Suppress("DEPRECATION")
            camera.createCaptureSession(listOf(outputSurface), cb, handler)
        } catch (e: Exception) {
            setStatus(SourceStatus.ERROR)
            scheduleRetry()
        }
    }

    private fun scheduleRetry() {
        if (released) return
        handler.removeCallbacks(retryRunnable)
        val delay = (1200L shl retryCount.coerceAtMost(3)).coerceAtMost(8000L)
        retryCount++
        handler.postDelayed(retryRunnable, delay)
    }

    private fun closeInternal() {
        val s = session
        session = null
        if (s != null) runCatching { s.close() }
        val d = device
        device = null
        if (d != null) runCatching { d.close() }
    }

    private fun setStatus(s: SourceStatus) {
        if (status != s) {
            status = s
            onStatus(s)
        }
    }

    fun release() {
        released = true
        availabilityCallback?.let { runCatching { manager.unregisterAvailabilityCallback(it) } }
        handler.post {
            handler.removeCallbacks(retryRunnable)
            closeInternal()
            setStatus(SourceStatus.OFFLINE)
            thread.quitSafely()
        }
    }
}
