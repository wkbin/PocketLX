package io.github.wkbin.pocketlx.extdisplay

import android.app.Activity
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.WindowManager
import io.github.wkbin.pocketlx.display.DesktopSurfaceController
import io.github.wkbin.pocketlx.input.InputBridge

/**
 * Primary screen behavior when an external DP Alt Mode monitor is attached.
 */
enum class ExternalDisplayMode {
    /**
     * External monitor displays the XFCE4 desktop while the phone/tablet primary screen switches
     * into a dedicated Touchpad + Extra Keys Controller mode.
     */
    TOUCHPAD_CONTROLLER,

    /**
     * External monitor displays XFCE4 while the primary screen remains an active mirror/desktop view.
     */
    MIRROR_OR_INDEPENDENT
}

/**
 * Watches Android [DisplayManager] for DP Alt Mode / external presentation displays, opens a
 * [DesktopPresentation] using the foreground [Activity] context, switches primary screen mode,
 * and cleanly restores desktop output back to the primary [SurfaceView] (`displayId = 0`) on
 * disconnect without terminating the running XFCE4 session.
 */
class ExternalDisplayManager(
    private val activity: Activity,
    private val displayController: DesktopSurfaceController,
    private val primarySurfaceViewProvider: (() -> SurfaceView?)? = null,
    private val inputBridge: InputBridge? = null,
    initialMode: ExternalDisplayMode = ExternalDisplayMode.TOUCHPAD_CONTROLLER,
    private val onPresentationKeyEvent: ((KeyEvent) -> Boolean)? = null,
    private val onPresentationPointerCaptureChanged: ((Boolean) -> Unit)? = null,
    private val listener: Listener? = null
) {
    interface Listener {
        fun onExternalDisplayConnected(display: Display, presentation: DesktopPresentation) {}
        fun onExternalSurfaceReady(display: Display, logicalWidth: Int, logicalHeight: Int, refreshHz: Float) {}
        fun onExternalDisplayDisconnected(displayId: Int) {}
        fun onPrimaryControllerModeChanged(touchpadControllerActive: Boolean, mode: ExternalDisplayMode) {}
        fun onExternalDisplayError(displayId: Int, reason: String) {}
    }

    companion object {
        private const val TAG = "PocketLX_ExtDisplayMgr"

        /**
         * Pure filter matching external presentation-capable displays while rejecting the
         * default display (`displayId == 0`) and private/virtual mirror displays.
         */
        fun isEligibleExternalDisplay(
            displayId: Int,
            flags: Int,
            name: String?,
            isPresentationCategory: Boolean
        ): Boolean {
            if (displayId == Display.DEFAULT_DISPLAY) return false
            if ((flags and Display.FLAG_PRIVATE) != 0) return false
            val lowerName = name?.lowercase().orEmpty()
            if (lowerName.contains("mirrored") ||
                lowerName.contains("virtual") ||
                lowerName.contains("screenrecord") ||
                lowerName.contains("overlay")
            ) {
                return false
            }
            return isPresentationCategory || (flags and Display.FLAG_PRESENTATION) != 0
        }

        fun isEligibleExternalDisplay(
            display: Display,
            presentationDisplays: Array<Display>
        ): Boolean {
            val inPresentationCat = presentationDisplays.any { it.displayId == display.displayId }
            return isEligibleExternalDisplay(
                displayId = display.displayId,
                flags = display.flags,
                name = display.name,
                isPresentationCategory = inPresentationCat
            )
        }
    }

    private val displayManager =
        activity.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var started = false
    private var activePresentation: DesktopPresentation? = null
    private var activeDisplayId: Int = -1

    var externalDisplayMode: ExternalDisplayMode = initialMode
        private set

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            mainHandler.post { handleDisplayAdded(displayId) }
        }

        override fun onDisplayChanged(displayId: Int) {
            mainHandler.post { handleDisplayChanged(displayId) }
        }

        override fun onDisplayRemoved(displayId: Int) {
            mainHandler.post { handleDisplayRemoved(displayId) }
        }
    }

    fun start() {
        if (started) return
        started = true
        displayManager.registerDisplayListener(displayListener, mainHandler)
        scanExistingExternalDisplays()
    }

    fun stop() {
        if (!started) return
        started = false
        displayManager.unregisterDisplayListener(displayListener)
        dismissActivePresentation(restorePrimary = false)
    }

    fun hasExternalDisplay(): Boolean = activePresentation != null && activeDisplayId > 0

    fun getActiveExternalDisplayId(): Int = activeDisplayId

    fun getActivePresentation(): DesktopPresentation? = activePresentation

    fun refreshDisplayScan(): Boolean {
        if (!hasExternalDisplay()) {
            scanExistingExternalDisplays()
        }
        return hasExternalDisplay()
    }

    fun setExternalDisplayMode(mode: ExternalDisplayMode) {
        if (externalDisplayMode == mode) return
        externalDisplayMode = mode
        if (hasExternalDisplay()) {
            applyPrimarySurfaceMode(connected = true)
            listener?.onPrimaryControllerModeChanged(
                touchpadControllerActive = (mode == ExternalDisplayMode.TOUCHPAD_CONTROLLER),
                mode = mode
            )
        }
    }

    fun toggleExternalDisplayMode(): ExternalDisplayMode {
        val next = if (externalDisplayMode == ExternalDisplayMode.TOUCHPAD_CONTROLLER) {
            ExternalDisplayMode.MIRROR_OR_INDEPENDENT
        } else {
            ExternalDisplayMode.TOUCHPAD_CONTROLLER
        }
        setExternalDisplayMode(next)
        return next
    }

    private fun scanExistingExternalDisplays() {
        val presDisplays = displayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
        for (disp in presDisplays) {
            if (isEligibleExternalDisplay(disp, presDisplays)) {
                openPresentationForDisplay(disp)
                break
            }
        }
    }

    private fun handleDisplayAdded(displayId: Int) {
        if (!started || displayId == Display.DEFAULT_DISPLAY) return
        val display = displayManager.getDisplay(displayId) ?: return
        val presDisplays = displayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
        if (!isEligibleExternalDisplay(display, presDisplays)) {
            Log.d(TAG, "Ignoring non-presentation/private displayId=$displayId (${display.name})")
            return
        }
        openPresentationForDisplay(display)
    }

    private fun handleDisplayChanged(displayId: Int) {
        if (!started || displayId != activeDisplayId) return
        val pres = activePresentation ?: return
        if (displayManager.getDisplay(displayId) == null) {
            handleDisplayRemoved(displayId)
            return
        }
        pres.notifyDisplayMetricsChanged()
    }

    private fun handleDisplayRemoved(displayId: Int) {
        if (displayId != activeDisplayId) return
        Log.i(TAG, "External display removed displayId=$displayId; restoring primary SurfaceView output")
        dismissActivePresentation(restorePrimary = true)
        listener?.onExternalDisplayDisconnected(displayId)
        listener?.onPrimaryControllerModeChanged(
            touchpadControllerActive = false,
            mode = externalDisplayMode
        )
    }

    private fun openPresentationForDisplay(display: Display) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (activeDisplayId == display.displayId && activePresentation?.isShowing == true) {
            return
        }

        dismissActivePresentation(restorePrimary = false)

        val presentation = DesktopPresentation(
            activityContext = activity,
            display = display,
            displayController = displayController,
            inputBridge = inputBridge,
            onKeyEvent = onPresentationKeyEvent,
            onPointerCaptureChanged = onPresentationPointerCaptureChanged,
            onSurfaceReady = { disp, _, lw, lh ->
                val hz = disp.mode.refreshRate.let { if (it > 1f) it else 60f }
                Log.i(TAG, "External DesktopPresentation surface ready id=${disp.displayId} logical=${lw}x${lh} @ ${hz}Hz")
                listener?.onExternalSurfaceReady(disp, lw, lh, hz)
            },
            onSurfaceResized = { disp, lw, lh, hz ->
                Log.i(TAG, "External DesktopPresentation surface resized id=${disp.displayId} logical=${lw}x${lh} @ ${hz}Hz")
                listener?.onExternalSurfaceReady(disp, lw, lh, hz)
            },
            onSurfaceDetached = { disp ->
                Log.i(TAG, "External DesktopPresentation surface detached id=${disp.displayId}")
            }
        )

        try {
            presentation.show()
            activePresentation = presentation
            activeDisplayId = display.displayId
            applyPrimarySurfaceMode(connected = true)
            listener?.onExternalDisplayConnected(display, presentation)
            listener?.onPrimaryControllerModeChanged(
                touchpadControllerActive = (externalDisplayMode == ExternalDisplayMode.TOUCHPAD_CONTROLLER),
                mode = externalDisplayMode
            )
            Log.i(TAG, "Opened DesktopPresentation on displayId=${display.displayId} (${display.name})")
        } catch (e: WindowManager.InvalidDisplayException) {
            Log.e(TAG, "Failed to show DesktopPresentation on displayId=${display.displayId}", e)
            listener?.onExternalDisplayError(
                display.displayId,
                e.message ?: "InvalidDisplayException"
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Unexpected error opening DesktopPresentation on displayId=${display.displayId}", t)
            listener?.onExternalDisplayError(
                display.displayId,
                t.message ?: "Presentation error"
            )
        }
    }

    private fun dismissActivePresentation(restorePrimary: Boolean) {
        val oldId = activeDisplayId
        val oldPres = activePresentation
        activePresentation = null
        activeDisplayId = -1

        if (oldId > 0) {
            displayController.detachSurface(oldId)
        }
        if (oldPres != null) {
            try {
                if (oldPres.isShowing) {
                    oldPres.dismiss()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Error dismissing DesktopPresentation for displayId=$oldId", t)
            }
        }
        if (restorePrimary) {
            applyPrimarySurfaceMode(connected = false)
        }
    }

    private fun applyPrimarySurfaceMode(connected: Boolean) {
        if (connected && externalDisplayMode == ExternalDisplayMode.TOUCHPAD_CONTROLLER) {
            displayController.pauseSurfaceOutput(DesktopSurfaceController.PRIMARY_DISPLAY_ID)
            return
        }
        displayController.resumeSurfaceOutput(DesktopSurfaceController.PRIMARY_DISPLAY_ID)
        val primarySv = primarySurfaceViewProvider?.invoke() ?: return
        if (primarySv.holder.surface != null &&
            primarySv.holder.surface.isValid &&
            primarySv.width > 0 &&
            primarySv.height > 0 &&
            displayController.getLogicalSize(DesktopSurfaceController.PRIMARY_DISPLAY_ID) == null
        ) {
            displayController.bindSurfaceView(
                surfaceView = primarySv,
                displayId = DesktopSurfaceController.PRIMARY_DISPLAY_ID
            )
        }
    }
}
