package io.github.wkbin.pocketlx.extdisplay

import android.app.Activity
import android.app.Application
import android.app.Presentation
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import io.github.wkbin.pocketlx.display.DesktopSurfaceController
import io.github.wkbin.pocketlx.input.InputBridge

/**
 * Presentation window rendered onto an external DP Alt Mode display.
 *
 * IMPORTANT: Must always be constructed with a foreground [Activity] context
 * (never `applicationContext`, which throws on Android 12–17 when attaching Presentation windows).
 */
class DesktopPresentation(
    activityContext: Context,
    display: Display,
    private val displayController: DesktopSurfaceController,
    private val inputBridge: InputBridge? = null,
    private val onKeyEvent: ((KeyEvent) -> Boolean)? = null,
    private val onPointerCaptureChanged: ((Boolean) -> Unit)? = null,
    private val onSurfaceReady: ((Display, SurfaceView, Int, Int) -> Unit)? = null,
    private val onSurfaceResized: ((Display, Int, Int, Float) -> Unit)? = null,
    private val onSurfaceDetached: ((Display) -> Unit)? = null
) : Presentation(validateActivityContext(activityContext), display) {

    companion object {
        private const val TAG = "PocketLX_ExtDisplay"

        internal fun validateActivityContext(context: Context): Context {
            require(context !is Application) {
                "DesktopPresentation requires a foreground Activity context, never applicationContext"
            }
            var cur: Context? = context
            while (cur is ContextWrapper) {
                if (cur is Activity) return context
                cur = cur.baseContext
            }
            throw IllegalArgumentException(
                "DesktopPresentation must be constructed with an Activity context (got ${context::class.java.name})"
            )
        }
    }

    private var surfaceView: SurfaceView? = null
    private var surfaceAttached: Boolean = false
    private var currentWidth: Int = 0
    private var currentHeight: Int = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val sv = SurfaceView(context).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                defaultFocusHighlightEnabled = false
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        }
        inputBridge?.let { bridge ->
            bridge.attachToSurfaceView(sv)
            sv.setOnTouchListener { view, event ->
                bridge.handleMouseTouchEvent(view, event)
            }
        }

        sv.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                val frame = holder.surfaceFrame
                val w = if (frame != null && frame.width() > 0) frame.width() else sv.width
                val h = if (frame != null && frame.height() > 0) frame.height() else sv.height
                if (w > 0 && h > 0) {
                    attachOrResize(holder, sv, w, h)
                }
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                if (width <= 0 || height <= 0) return
                attachOrResize(holder, sv, width, height)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                detachSurfaceIfNeeded()
            }
        })

        root.addView(sv)
        setContentView(root)
        window?.let { win ->
            val decor = win.decorView
            val controller = WindowInsetsControllerCompat(win, decor)
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
        surfaceView = sv
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (onKeyEvent?.invoke(event) == true) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchKeyShortcutEvent(event: KeyEvent): Boolean {
        if (onKeyEvent?.invoke(event) == true) {
            return true
        }
        return super.dispatchKeyShortcutEvent(event)
    }

    override fun onPointerCaptureChanged(hasCapture: Boolean) {
        super.onPointerCaptureChanged(hasCapture)
        val cb = onPointerCaptureChanged
        if (cb != null) {
            cb.invoke(hasCapture)
        } else {
            inputBridge?.onHostPointerCaptureChanged(hasCapture)
        }
    }

    fun getSurfaceView(): SurfaceView? = surfaceView

    fun isSurfaceAttached(): Boolean = surfaceAttached

    fun getDisplaySummary(): String {
        val label = display.name?.takeIf { it.isNotBlank() } ?: "External"
        val mode = display.mode
        val w = if (currentWidth > 0) currentWidth else mode.physicalWidth
        val h = if (currentHeight > 0) currentHeight else mode.physicalHeight
        val hz = resolveRefreshHz().toInt()
        return "$label · ${w}×${h} ${hz}Hz"
    }

    fun notifyDisplayMetricsChanged() {
        val sv = surfaceView ?: return
        if (!surfaceAttached || currentWidth <= 0 || currentHeight <= 0) return
        val dpi = resolveExternalDpi()
        val hz = resolveRefreshHz()
        displayController.resizeSurface(display.displayId, currentWidth, currentHeight, dpi, hz)
        val (lw, lh) = displayController.getLogicalSize(display.displayId) ?: (currentWidth to currentHeight)
        onSurfaceResized?.invoke(display, lw, lh, hz)
    }

    override fun onStop() {
        surfaceView?.let { sv ->
            sv.setOnTouchListener(null)
            inputBridge?.detachFromSurfaceView(sv)
        }
        detachSurfaceIfNeeded()
        super.onStop()
    }

    private fun attachOrResize(
        holder: SurfaceHolder,
        sv: SurfaceView,
        width: Int,
        height: Int
    ) {
        val surface = holder.surface ?: return
        if (!surface.isValid) return

        val dpi = resolveExternalDpi()
        val refreshHz = resolveRefreshHz()
        val dispId = display.displayId

        if (!surfaceAttached) {
            val ok = displayController.attachExternalSurface(
                displayId = dispId,
                surface = surface,
                width = width,
                height = height,
                dpi = dpi,
                refreshHz = refreshHz
            )
            if (ok) {
                surfaceAttached = true
                currentWidth = width
                currentHeight = height
                val (lw, lh) = displayController.getLogicalSize(dispId) ?: (width to height)
                Log.i(TAG, "External DesktopPresentation attached displayId=$dispId ${width}x${height} -> logical=${lw}x${lh} @ ${dpi}dpi ${refreshHz}Hz")
                onSurfaceReady?.invoke(display, sv, lw, lh)
            } else {
                Log.e(TAG, "Failed to attach external DesktopPresentation displayId=$dispId (${width}x${height})")
            }
        } else {
            currentWidth = width
            currentHeight = height
            displayController.resizeSurface(
                displayId = dispId,
                width = width,
                height = height,
                dpi = dpi,
                refreshHz = refreshHz
            )
            val (lw, lh) = displayController.getLogicalSize(dispId) ?: (width to height)
            Log.i(TAG, "External DesktopPresentation resized displayId=$dispId ${width}x${height} -> logical=${lw}x${lh} @ ${dpi}dpi ${refreshHz}Hz")
            onSurfaceResized?.invoke(display, lw, lh, refreshHz)
        }
    }

    private fun detachSurfaceIfNeeded() {
        if (surfaceAttached) {
            surfaceAttached = false
            val dispId = display.displayId
            displayController.detachSurface(dispId)
            Log.i(TAG, "External DesktopPresentation detached displayId=$dispId")
            onSurfaceDetached?.invoke(display)
        }
    }

    private fun resolveExternalDpi(): Int {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(dm)
        if (dm.densityDpi > 0) return dm.densityDpi
        return DisplayMetrics.DENSITY_MEDIUM
    }

    private fun resolveRefreshHz(): Float {
        val modeHz = display.mode.refreshRate
        return if (modeHz > 1f) modeHz else 60f
    }
}
