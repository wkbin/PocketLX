package io.github.wkbin.pocketlx.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.util.Range
import android.view.Surface
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * On-demand Android Camera2 -> Linux V4L2 (`/dev/video0` front, `/dev/video1` back)
 * passthrough bridge. The physical camera is only opened while a Linux program is
 * actively streaming via `VIDIOC_STREAMON`.
 */
class HostCameraBridge(
    private val context: Context,
    private val rootfsDir: File
) {
    companion object {
        private const val TAG = "PocketLX_Camera"
        const val CAMERA_SOCKET_REL = "run/pocketlx/camera"

        fun computeFrameRotation(
            isFront: Boolean,
            sensorOrientation: Int,
            displayRotationDeg: Int
        ): Int {
            val raw = if (isFront) {
                sensorOrientation + displayRotationDeg
            } else {
                sensorOrientation - displayRotationDeg + 360
            }
            return ((raw % 360) + 360) % 360
        }

        fun pickBestOutputSize(
            sizes: List<Pair<Int, Int>>,
            reqW: Int,
            reqH: Int
        ): Pair<Int, Int>? {
            if (sizes.isEmpty()) return null
            var best: Pair<Int, Int>? = null
            var bestArea = Int.MAX_VALUE
            var fallback: Pair<Int, Int>? = null
            var fallbackArea = -1
            for (s in sizes) {
                val (w, h) = s
                if (w <= 0 || h <= 0) continue
                val area = w * h
                if (w >= reqW && h >= reqH && area < bestArea) {
                    best = s
                    bestArea = area
                }
                if (w <= 1920 && area > fallbackArea) {
                    fallback = s
                    fallbackArea = area
                }
            }
            return if (best != null && best.first <= 2560) best else (fallback ?: sizes.first())
        }

        fun pickBestFpsRange(ranges: List<Pair<Int, Int>>): Pair<Int, Int>? {
            if (ranges.isEmpty()) return null
            return ranges
                .filter { it.second in 20..35 }
                .minByOrNull { kotlin.math.abs(it.second - 30) * 100 + kotlin.math.abs(it.first - 15) }
                ?: ranges.maxByOrNull { it.second }
        }
    }

    private val running = AtomicBoolean(false)

    @Volatile
    private var serverHandle: Long = 0L
    private var acceptThread: Thread? = null

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true
        val hasPerm = ContextCompat.checkSelfPermission(
            context, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) {
            running.set(false)
            return false
        }
        val sockPath = File(rootfsDir, CAMERA_SOCKET_REL).absolutePath
        val handle = PocketLxCameraNative.nativeCreateServer(sockPath)
        if (handle == 0L) {
            running.set(false)
            return false
        }
        serverHandle = handle
        acceptThread = Thread({
            try {
                while (running.get()) {
                    val session = PocketLxCameraNative.nativeAcceptSession(handle)
                    if (session == 0L) break
                    try {
                        streamSession(session)
                    } catch (t: Throwable) {
                        Log.w(TAG, "Camera session error: ${t.message}")
                        runCatching { Thread.sleep(250L) }
                    } finally {
                        PocketLxCameraNative.nativeEndSession(session)
                    }
                }
            } finally {
                PocketLxCameraNative.nativeCloseServer(handle)
            }
        }, "PocketLX-Camera").apply {
            isDaemon = true
            start()
        }
        return true
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        val h = serverHandle
        serverHandle = 0L
        val t = acceptThread
        acceptThread = null
        if (h != 0L) {
            PocketLxCameraNative.nativeSignalStop(h)
        }
        t?.interrupt()
        if (t != null && Thread.currentThread() !== t) {
            runCatching { t.join(1500L) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun streamSession(session: Long) {
        val manager = context.getSystemService(CameraManager::class.java) ?: return
        val camIdx = PocketLxCameraNative.nativeSessionInfo(session, 0)
        val reqW = PocketLxCameraNative.nativeSessionInfo(session, 1)
        val reqH = PocketLxCameraNative.nativeSessionInfo(session, 2)
        val isFront = camIdx == 0
        val targetFacing = if (isFront) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        val camId = manager.cameraIdList.firstOrNull { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == targetFacing
        } ?: manager.cameraIdList.firstOrNull() ?: return

        val chars = manager.getCameraCharacteristics(camId)
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val displayRot = when (
            @Suppress("DEPRECATION")
            context.getSystemService(DisplayManager::class.java)?.getDisplay(0)?.rotation
        ) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val rotationDeg = computeFrameRotation(isFront, sensorOrientation, displayRot)
        val sizeList = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.YUV_420_888)
            ?.map { it.width to it.height }
            .orEmpty()
        val chosen = if (rotationDeg % 180 == 0) {
            pickBestOutputSize(sizeList, reqW, reqH)
        } else {
            pickBestOutputSize(sizeList, reqH, reqW)
        } ?: (reqW to reqH)

        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.map { it.lower to it.upper }
            .orEmpty()
        val fpsRange = pickBestFpsRange(fpsRanges)

        val handlerThread = HandlerThread("PocketLX-Cam2", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        val handler = Handler(handlerThread.looper)
        val ended = CountDownLatch(1)
        val closed = CountDownLatch(1)
        var cameraDevice: CameraDevice? = null
        val reader = ImageReader.newInstance(chosen.first, chosen.second, ImageFormat.YUV_420_888, 3)

        reader.setOnImageAvailableListener({ r ->
            if (!running.get() || ended.count == 0L) return@setOnImageAvailableListener
            r.acquireLatestImage()?.use { img ->
                val planes = img.planes
                if (planes.size >= 3) {
                    val ok = PocketLxCameraNative.nativeSubmitFrame(
                        sessionHandle = session,
                        yBuffer = planes[0].buffer,
                        uBuffer = planes[1].buffer,
                        vBuffer = planes[2].buffer,
                        yRowStride = planes[0].rowStride,
                        uvRowStride = planes[1].rowStride,
                        uvPixelStride = planes[1].pixelStride,
                        vRowStride = planes[2].rowStride,
                        vPixelStride = planes[2].pixelStride,
                        srcWidth = img.width,
                        srcHeight = img.height,
                        rotationDeg = rotationDeg
                    )
                    if (!ok) {
                        ended.countDown()
                    }
                }
            }
        }, handler)

        try {
            manager.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    cameraDevice = device
                    try {
                        val req = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            addTarget(reader.surface)
                            if (fpsRange != null) {
                                set(
                                    CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                                    Range(fpsRange.first, fpsRange.second)
                                )
                            }
                        }
                        val cfg = SessionConfiguration(
                            SessionConfiguration.SESSION_REGULAR,
                            listOf(OutputConfiguration(reader.surface)),
                            { cmd -> handler.post(cmd) },
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(cs: CameraCaptureSession) {
                                    try {
                                        cs.setRepeatingRequest(req.build(), null, handler)
                                    } catch (_: Throwable) {
                                        ended.countDown()
                                    }
                                }

                                override fun onConfigureFailed(cs: CameraCaptureSession) {
                                    ended.countDown()
                                }
                            }
                        )
                        device.createCaptureSession(cfg)
                    } catch (_: Throwable) {
                        ended.countDown()
                    }
                }

                override fun onDisconnected(device: CameraDevice) {
                    cameraDevice = device
                    ended.countDown()
                }

                override fun onError(device: CameraDevice, error: Int) {
                    cameraDevice = device
                    ended.countDown()
                }

                override fun onClosed(device: CameraDevice) {
                    closed.countDown()
                }
            }, handler)

            while (running.get() && !ended.await(200L, TimeUnit.MILLISECONDS)) {
                if (!PocketLxCameraNative.nativeSessionLive(session)) break
            }
        } finally {
            val done = CountDownLatch(1)
            ended.countDown()
            handler.post {
                reader.setOnImageAvailableListener(null, null)
                val dev = cameraDevice
                if (dev != null) {
                    runCatching { dev.close() }
                } else {
                    closed.countDown()
                }
                done.countDown()
            }
            runCatching { done.await(2L, TimeUnit.SECONDS) }
            runCatching { closed.await(2L, TimeUnit.SECONDS) }
            handlerThread.quitSafely()
            runCatching { handlerThread.join(1000L) }
            runCatching { reader.close() }
            Log.i(TAG, "Camera session closed (cam=$camIdx)")
        }
    }
}
