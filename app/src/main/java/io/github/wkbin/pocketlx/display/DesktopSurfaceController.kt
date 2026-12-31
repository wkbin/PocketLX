package io.github.wkbin.pocketlx.display

import android.content.Context
import android.os.Build
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import io.github.wkbin.pocketlx.settings.PocketLxSettings
import java.io.File

class DesktopSurfaceController(
    private val context: Context,
    private val onGpuReady: ((GpuInfo) -> Unit)? = null,
    private val onGpuError: ((GpuInfo) -> Unit)? = null,
    private val uiScaleOverrideProvider: (() -> Float?)? = null
) {
    companion object {
        private const val TAG = "PocketLX_Display"
        const val PRIMARY_DISPLAY_ID = 0
        const val DEFAULT_WAYLAND_SOCKET_REL = "tmp/wayland-0"
        const val DEFAULT_GPU_SOCKET_REL = "tmp/.pocketlx_gpu"
        const val DEFAULT_PULSE_SOCKET_REL = "tmp/.pocketlx_pulse"
    }

    private data class BoundSurface(
        val displayId: Int,
        val surfaceView: SurfaceView,
        val callback: SurfaceHolder.Callback
    )

    private val lock = Any()

    @Volatile
    private var nativeHandle: Long = 0L

    private val boundSurfaces = mutableMapOf<Int, BoundSurface>()
    private val attachedDisplays = mutableSetOf<Int>()
    private val pausedDisplays = mutableSetOf<Int>()
    private val logicalSizes = mutableMapOf<Int, Pair<Int, Int>>()
    private val scaledResolutions = mutableMapOf<Int, ScaledResolution>()
    private var clipboardListener: PocketLxDisplayNative.ClipboardListener? = null
    private var clipboardImageListener: PocketLxDisplayNative.ClipboardImageListener? = null

    @Volatile
    var onLogicalResolutionChanged: ((displayId: Int, logicalWidth: Int, logicalHeight: Int) -> Unit)? = null

    fun getLogicalSize(displayId: Int = PRIMARY_DISPLAY_ID): Pair<Int, Int>? =
        synchronized(lock) { logicalSizes[displayId] }

    fun getScaledResolution(displayId: Int = PRIMARY_DISPLAY_ID): ScaledResolution? =
        synchronized(lock) { scaledResolutions[displayId] }

    fun isSessionActive(): Boolean = nativeHandle != 0L

    fun getNativeHandle(): Long = nativeHandle

    fun startSessionForRootfs(ubuntuRootfsDir: File): Boolean {
        val tmpDir = File(ubuntuRootfsDir, "tmp")
        if (!tmpDir.exists()) {
            tmpDir.mkdirs()
        }
        val waylandSocket = File(ubuntuRootfsDir, DEFAULT_WAYLAND_SOCKET_REL).absolutePath
        val gpuSocket = File(ubuntuRootfsDir, DEFAULT_GPU_SOCKET_REL).absolutePath
        return startSession(waylandSocket, gpuSocket)
    }

    fun startSession(waylandSocketPath: String, gpuSocketPath: String): Boolean {
        synchronized(lock) {
            if (nativeHandle != 0L) {
                return true
            }
            PocketLxDisplayNative.ensureLoaded()
            val handle = PocketLxDisplayNative.nativeCreate(waylandSocketPath, gpuSocketPath)
            if (handle == 0L) {
                val err = GpuInfo(
                    backend = "none",
                    vendor = "",
                    device = "",
                    driver = "",
                    active = false,
                    error = "nativeCreate failed for wayland=$waylandSocketPath gpu=$gpuSocketPath"
                )
                Log.e(TAG, err.error)
                onGpuError?.invoke(err)
                return false
            }
            nativeHandle = handle
            clipboardListener?.let { listener ->
                PocketLxDisplayNative.nativeSetClipboardCallback(handle, listener)
            }
            clipboardImageListener?.let { listener ->
                PocketLxDisplayNative.nativeSetClipboardImageCallback(handle, listener)
            }
            Log.i(TAG, "Display native session created (handle=$handle)")
            return true
        }
    }

    fun bindSurfaceView(
        surfaceView: SurfaceView,
        displayId: Int = PRIMARY_DISPLAY_ID,
        dpiOverride: Int? = null,
        refreshHzOverride: Float? = null
    ) {
        // Prepare SurfaceView focusability for M4 PointerCapture.
        surfaceView.isFocusable = true
        surfaceView.isFocusableInTouchMode = true

        synchronized(lock) {
            unbindSurfaceViewLocked(displayId)

            val callback = object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    val frame = holder.surfaceFrame
                    val w = if (frame.width() > 0) frame.width() else surfaceView.width
                    val h = if (frame.height() > 0) frame.height() else surfaceView.height
                    if (w > 0 && h > 0) {
                        attachOrResizeSurface(
                            displayId = displayId,
                            surface = holder.surface,
                            surfaceView = surfaceView,
                            width = w,
                            height = h,
                            dpiOverride = dpiOverride,
                            refreshHzOverride = refreshHzOverride
                        )
                    }
                }

                override fun surfaceChanged(
                    holder: SurfaceHolder,
                    format: Int,
                    width: Int,
                    height: Int
                ) {
                    if (width <= 0 || height <= 0) return
                    attachOrResizeSurface(
                        displayId = displayId,
                        surface = holder.surface,
                        surfaceView = surfaceView,
                        width = width,
                        height = height,
                        dpiOverride = dpiOverride,
                        refreshHzOverride = refreshHzOverride
                    )
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    detachSurface(displayId)
                }
            }

            surfaceView.holder.addCallback(callback)
            boundSurfaces[displayId] = BoundSurface(displayId, surfaceView, callback)

            // If surface is already valid when bound (e.g. tab switch), attach immediately.
            val holder = surfaceView.holder
            val surface = holder.surface
            if (surface != null && surface.isValid && surfaceView.width > 0 && surfaceView.height > 0) {
                attachOrResizeSurface(
                    displayId = displayId,
                    surface = surface,
                    surfaceView = surfaceView,
                    width = surfaceView.width,
                    height = surfaceView.height,
                    dpiOverride = dpiOverride,
                    refreshHzOverride = refreshHzOverride
                )
            }
        }
    }

    fun unbindSurfaceView(displayId: Int = PRIMARY_DISPLAY_ID) {
        synchronized(lock) {
            unbindSurfaceViewLocked(displayId)
        }
    }

    private fun unbindSurfaceViewLocked(displayId: Int) {
        pausedDisplays.remove(displayId)
        val existing = boundSurfaces.remove(displayId)
        if (existing != null) {
            existing.surfaceView.holder.removeCallback(existing.callback)
        }
        detachSurfaceLocked(displayId)
    }

    fun pauseSurfaceOutput(displayId: Int) {
        synchronized(lock) {
            pausedDisplays.add(displayId)
            detachSurfaceLocked(displayId)
        }
    }

    fun resumeSurfaceOutput(displayId: Int) {
        val target: BoundSurface? = synchronized(lock) {
            pausedDisplays.remove(displayId)
            boundSurfaces[displayId]
        }
        if (target != null) {
            val sv = target.surfaceView
            val holder = sv.holder
            val surface = holder.surface
            val frame = holder.surfaceFrame
            val w = if (frame != null && frame.width() > 0) frame.width() else sv.width
            val h = if (frame != null && frame.height() > 0) frame.height() else sv.height
            if (surface != null && surface.isValid && w > 0 && h > 0) {
                attachOrResizeSurface(
                    displayId = displayId,
                    surface = surface,
                    surfaceView = sv,
                    width = w,
                    height = h,
                    dpiOverride = null,
                    refreshHzOverride = null
                )
            }
        }
    }

    fun isSurfacePaused(displayId: Int): Boolean =
        synchronized(lock) { pausedDisplays.contains(displayId) }

    private fun attachOrResizeSurface(
        displayId: Int,
        surface: Surface,
        surfaceView: SurfaceView,
        width: Int,
        height: Int,
        dpiOverride: Int?,
        refreshHzOverride: Float?
    ) {
        if (synchronized(lock) { pausedDisplays.contains(displayId) }) {
            return
        }
        val dpi = dpiOverride ?: resolveDisplayDpi(surfaceView)
        val refreshHz = refreshHzOverride ?: resolveRefreshRate(surfaceView)
        val scaled = DesktopResolutionScaler.compute(
            physicalWidth = width,
            physicalHeight = height,
            dpi = dpi,
            isExternalDisplay = displayId > PRIMARY_DISPLAY_ID,
            uiScaleOverride = if (displayId == PRIMARY_DISPLAY_ID) {
                uiScaleOverrideProvider?.invoke() ?: PocketLxSettings.getUiScaleMode(context).scaleOverride
            } else {
                null
            }
        )

        var readyInfo: GpuInfo? = null
        var errorInfo: GpuInfo? = null
        var logicalChanged: Pair<Int, Int>? = null

        synchronized(lock) {
            val handle = nativeHandle
            if (handle == 0L) {
                Log.w(TAG, "Ignoring surface event for displayId=$displayId: native session not started")
                return
            }
            if (!surface.isValid) {
                Log.w(TAG, "Ignoring invalid surface for displayId=$displayId")
                return
            }

            if (attachedDisplays.contains(displayId)) {
                PocketLxDisplayNative.nativeResizeSurfaceScaled(
                    handle = handle,
                    displayId = displayId,
                    width = width,
                    height = height,
                    logicalWidth = scaled.logicalWidth,
                    logicalHeight = scaled.logicalHeight,
                    dpi = scaled.logicalDpi,
                    refreshHz = refreshHz
                )
                logicalSizes[displayId] = scaled.logicalWidth to scaled.logicalHeight
                scaledResolutions[displayId] = scaled
                logicalChanged = scaled.logicalWidth to scaled.logicalHeight
                Log.i(
                    TAG,
                    "Resized displayId=$displayId phys=${width}x${height} -> logical=${scaled.logicalWidth}x${scaled.logicalHeight} scale=${"%.2f".format(scaled.scale)} uiScale=${scaled.uiScale}x xftDpi=${scaled.xftDpi} @ ${scaled.logicalDpi}dpi ${refreshHz}Hz"
                )
            } else {
                val ok = PocketLxDisplayNative.nativeAttachSurfaceScaled(
                    handle = handle,
                    displayId = displayId,
                    surface = surface,
                    width = width,
                    height = height,
                    logicalWidth = scaled.logicalWidth,
                    logicalHeight = scaled.logicalHeight,
                    dpi = scaled.logicalDpi,
                    refreshHz = refreshHz
                )
                val gpuInfo = queryGpuInfoLocked(handle)
                if (!ok || !gpuInfo.isHardwareAccelerated()) {
                    val failure = if (gpuInfo.error.isNotBlank()) {
                        gpuInfo
                    } else {
                        gpuInfo.copy(
                            active = false,
                            error = if (!ok) {
                                "nativeAttachSurfaceScaled failed for displayId=$displayId (${width}x${height})"
                            } else {
                                "Hardware GPU verification failed: ${gpuInfo.toSummary()}"
                            }
                        )
                    }
                    Log.e(TAG, "GPU initialization error on displayId=$displayId: ${failure.error}")
                    if (ok) {
                        PocketLxDisplayNative.nativeDetachSurface(handle, displayId)
                    }
                    errorInfo = failure
                } else {
                    attachedDisplays.add(displayId)
                    logicalSizes[displayId] = scaled.logicalWidth to scaled.logicalHeight
                    scaledResolutions[displayId] = scaled
                    logicalChanged = scaled.logicalWidth to scaled.logicalHeight
                    Log.i(
                        TAG,
                        "Attached displayId=$displayId phys=${width}x${height} -> logical=${scaled.logicalWidth}x${scaled.logicalHeight} scale=${"%.2f".format(scaled.scale)} uiScale=${scaled.uiScale}x xftDpi=${scaled.xftDpi} @ ${scaled.logicalDpi}dpi ${refreshHz}Hz (${gpuInfo.toSummary()})"
                    )
                    readyInfo = gpuInfo
                }
            }
        }

        logicalChanged?.let { (lw, lh) -> onLogicalResolutionChanged?.invoke(displayId, lw, lh) }
        readyInfo?.let { onGpuReady?.invoke(it) }
        errorInfo?.let { onGpuError?.invoke(it) }
    }

    fun attachExternalSurface(
        displayId: Int,
        surface: Surface,
        width: Int,
        height: Int,
        dpi: Int,
        refreshHz: Float
    ): Boolean {
        require(displayId > PRIMARY_DISPLAY_ID) { "External displayId must be > 0 (got $displayId)" }
        val scaled = DesktopResolutionScaler.compute(
            physicalWidth = width,
            physicalHeight = height,
            dpi = dpi,
            isExternalDisplay = true
        )
        var readyInfo: GpuInfo? = null
        var errorInfo: GpuInfo? = null
        var logicalChanged: Pair<Int, Int>? = null
        val success: Boolean

        synchronized(lock) {
            val handle = nativeHandle
            if (handle == 0L || !surface.isValid || width <= 0 || height <= 0) {
                return false
            }
            val ok = PocketLxDisplayNative.nativeAttachSurfaceScaled(
                handle = handle,
                displayId = displayId,
                surface = surface,
                width = width,
                height = height,
                logicalWidth = scaled.logicalWidth,
                logicalHeight = scaled.logicalHeight,
                dpi = scaled.logicalDpi,
                refreshHz = refreshHz
            )
            val gpuInfo = queryGpuInfoLocked(handle)
            if (!ok || !gpuInfo.isHardwareAccelerated()) {
                if (ok) {
                    PocketLxDisplayNative.nativeDetachSurface(handle, displayId)
                }
                errorInfo = if (gpuInfo.error.isNotBlank()) {
                    gpuInfo
                } else {
                    gpuInfo.copy(
                        active = false,
                        error = "External display GPU attach failed (${gpuInfo.toSummary()})"
                    )
                }
                success = false
            } else {
                attachedDisplays.add(displayId)
                logicalSizes[displayId] = scaled.logicalWidth to scaled.logicalHeight
                scaledResolutions[displayId] = scaled
                logicalChanged = scaled.logicalWidth to scaled.logicalHeight
                readyInfo = gpuInfo
                success = true
            }
        }

        logicalChanged?.let { (lw, lh) -> onLogicalResolutionChanged?.invoke(displayId, lw, lh) }
        readyInfo?.let { onGpuReady?.invoke(it) }
        errorInfo?.let { onGpuError?.invoke(it) }
        return success
    }

    fun resizeSurface(
        displayId: Int,
        width: Int,
        height: Int,
        dpi: Int,
        refreshHz: Float
    ) {
        if (width <= 0 || height <= 0) return
        val scaled = DesktopResolutionScaler.compute(
            physicalWidth = width,
            physicalHeight = height,
            dpi = dpi,
            isExternalDisplay = displayId > PRIMARY_DISPLAY_ID,
            uiScaleOverride = if (displayId == PRIMARY_DISPLAY_ID) {
                uiScaleOverrideProvider?.invoke() ?: PocketLxSettings.getUiScaleMode(context).scaleOverride
            } else {
                null
            }
        )
        var logicalChanged: Pair<Int, Int>? = null
        synchronized(lock) {
            val handle = nativeHandle
            if (handle != 0L && attachedDisplays.contains(displayId)) {
                PocketLxDisplayNative.nativeResizeSurfaceScaled(
                    handle = handle,
                    displayId = displayId,
                    width = width,
                    height = height,
                    logicalWidth = scaled.logicalWidth,
                    logicalHeight = scaled.logicalHeight,
                    dpi = scaled.logicalDpi,
                    refreshHz = refreshHz
                )
                logicalSizes[displayId] = scaled.logicalWidth to scaled.logicalHeight
                scaledResolutions[displayId] = scaled
                logicalChanged = scaled.logicalWidth to scaled.logicalHeight
            }
        }
        logicalChanged?.let { (lw, lh) -> onLogicalResolutionChanged?.invoke(displayId, lw, lh) }
    }

    fun detachSurface(displayId: Int = PRIMARY_DISPLAY_ID) {
        synchronized(lock) {
            detachSurfaceLocked(displayId)
        }
    }

    private fun detachSurfaceLocked(displayId: Int) {
        val handle = nativeHandle
        logicalSizes.remove(displayId)
        scaledResolutions.remove(displayId)
        if (handle != 0L && attachedDisplays.remove(displayId)) {
            PocketLxDisplayNative.nativeDetachSurface(handle, displayId)
            Log.i(TAG, "Detached displayId=$displayId")
        }
    }

    fun getGpuInfo(): GpuInfo {
        synchronized(lock) {
            val handle = nativeHandle
            if (handle == 0L) {
                return GpuInfo(
                    backend = "none",
                    vendor = "",
                    device = "",
                    driver = "",
                    active = false,
                    error = "Display session not initialized"
                )
            }
            return queryGpuInfoLocked(handle)
        }
    }

    private fun queryGpuInfoLocked(handle: Long): GpuInfo {
        val json = PocketLxDisplayNative.nativeGetGpuInfoJson(handle)
        return GpuDiagnostics.parse(json)
    }

    fun setViewportTransform(
        displayId: Int = PRIMARY_DISPLAY_ID,
        scale: Float,
        panX: Float,
        panY: Float
    ) {
        val handle = nativeHandle
        if (handle != 0L) {
            PocketLxDisplayNative.nativeSetViewportTransform(handle, displayId, scale, panX, panY)
        }
    }

    fun injectPointer(
        displayId: Int = PRIMARY_DISPLAY_ID,
        x: Float,
        y: Float,
        dx: Float,
        dy: Float,
        buttons: Int,
        vscroll: Float,
        hscroll: Float,
        isRelative: Boolean
    ) {
        val handle = nativeHandle
        if (handle != 0L) {
            PocketLxDisplayNative.nativeInjectPointer(
                handle, displayId, x, y, dx, dy, buttons, vscroll, hscroll, isRelative
            )
        }
    }

    fun injectKey(linuxKeycode: Int, pressed: Boolean, modifiers: Int) {
        val handle = nativeHandle
        if (handle != 0L) {
            PocketLxDisplayNative.nativeInjectKey(handle, linuxKeycode, pressed, modifiers)
        }
    }

    fun injectTextPreedit(text: String, cursorBegin: Int, cursorEnd: Int) {
        val handle = nativeHandle
        if (handle != 0L) {
            PocketLxDisplayNative.nativeInjectTextPreedit(handle, text, cursorBegin, cursorEnd)
        }
    }

    fun injectTextCommit(text: String) {
        val handle = nativeHandle
        if (handle != 0L) {
            PocketLxDisplayNative.nativeInjectTextCommit(handle, text)
        }
    }

    fun setHostClipboard(text: String) {
        val handle = nativeHandle
        if (handle != 0L) {
            PocketLxDisplayNative.nativeSetHostClipboard(handle, text)
        }
    }

    fun setHostClipboardImage(data: ByteArray, mimeId: Int) {
        val handle = nativeHandle
        if (handle != 0L && data.isNotEmpty() && mimeId > 0) {
            PocketLxDisplayNative.nativeSetHostClipboardImage(handle, data, mimeId)
        }
    }

    fun setClipboardCallback(callback: PocketLxDisplayNative.ClipboardListener) {
        synchronized(lock) {
            clipboardListener = callback
            val handle = nativeHandle
            if (handle != 0L) {
                PocketLxDisplayNative.nativeSetClipboardCallback(handle, callback)
            }
        }
    }

    fun setClipboardImageCallback(callback: PocketLxDisplayNative.ClipboardImageListener) {
        synchronized(lock) {
            clipboardImageListener = callback
            val handle = nativeHandle
            if (handle != 0L) {
                PocketLxDisplayNative.nativeSetClipboardImageCallback(handle, callback)
            }
        }
    }

    fun startAudioForRootfs(
        rootfsDir: File,
        playbackEnabled: Boolean,
        micEnabled: Boolean
    ): Boolean {
        synchronized(lock) {
            val handle = nativeHandle
            if (handle == 0L) return false
            val tmpDir = File(rootfsDir, "tmp")
            if (!tmpDir.exists()) tmpDir.mkdirs()
            val pulseSocket = File(rootfsDir, DEFAULT_PULSE_SOCKET_REL).absolutePath
            return PocketLxDisplayNative.nativeStartAudioServer(
                handle, pulseSocket, playbackEnabled, micEnabled
            )
        }
    }

    fun updateAudioConfig(playbackEnabled: Boolean, micEnabled: Boolean) {
        val handle = nativeHandle
        if (handle != 0L) {
            PocketLxDisplayNative.nativeSetAudioConfig(handle, playbackEnabled, micEnabled)
        }
    }

    fun destroy() {
        synchronized(lock) {
            pausedDisplays.clear()
            val ids = boundSurfaces.keys.toList()
            for (id in ids) {
                unbindSurfaceViewLocked(id)
            }
            val remaining = attachedDisplays.toList()
            for (id in remaining) {
                detachSurfaceLocked(id)
            }
            val handle = nativeHandle
            if (handle != 0L) {
                nativeHandle = 0L
                PocketLxDisplayNative.nativeStopAudioServer(handle)
                PocketLxDisplayNative.nativeDestroy(handle)
                Log.i(TAG, "Display native session destroyed (handle=$handle)")
            }
        }
    }

    private fun resolveDisplayDpi(surfaceView: SurfaceView): Int {
        val densityDpi = surfaceView.resources.displayMetrics.densityDpi
        if (densityDpi > 0) return densityDpi
        val display = resolveDisplay(surfaceView)
        if (display != null) {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(dm)
            if (dm.densityDpi > 0) return dm.densityDpi
        }
        return DisplayMetrics.DENSITY_DEFAULT
    }

    private fun resolveRefreshRate(surfaceView: SurfaceView): Float {
        val rate = resolveDisplay(surfaceView)?.refreshRate ?: 60f
        return if (rate > 1f) rate else 60f
    }

    private fun resolveDisplay(surfaceView: SurfaceView): Display? {
        surfaceView.display?.let { return it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                context.display?.let { return it }
            } catch (_: UnsupportedOperationException) {
            }
        }
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        @Suppress("DEPRECATION")
        return wm?.defaultDisplay
    }
}
