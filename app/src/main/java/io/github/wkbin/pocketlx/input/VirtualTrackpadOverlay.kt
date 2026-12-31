package io.github.wkbin.pocketlx.input

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.github.wkbin.pocketlx.R
import io.github.wkbin.pocketlx.display.DesktopSurfaceController
import io.github.wkbin.pocketlx.settings.DesktopMenuTrigger
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Touch interaction mode for [VirtualTrackpadOverlay], persisted in [SharedPreferences].
 */
enum class InputTouchMode {
    DIRECT_TOUCH,
    TRACKPAD
}

/**
 * Pure JVM-testable virtual trackpad and multi-touch viewport gesture state machine.
 *
 * Supported gestures in [InputTouchMode.TRACKPAD]:
 * - 1-finger move: relative `(dx, dy)` pointer motion with velocity acceleration curve
 * - 1-finger tap: left click press + release
 * - Long press + move: left-button drag (press on hold, move with button held, release on up)
 * - 2-finger tap: right click press + release
 * - 2-finger drag: smooth vertical & horizontal scroll (`vscroll` / `hscroll`)
 * - 2-finger pinch: desktop viewport zoom (`scale`, `panX`, `panY`)
 * - 3-finger pan: viewport pan while zoomed
 */
class TrackpadGestureProcessor(
    private val listener: TrackpadActionListener,
    private val config: Config = Config()
) {
    data class Config(
        val touchSlopPx: Float = 14f,
        val tapTimeoutMs: Long = 220L,
        val longPressTimeoutMs: Long = 380L,
        val twoFingerTapTimeoutMs: Long = 280L,
        val baseSensitivity: Float = 1.25f,
        val accelKneePxPerSec: Float = 420f,
        val accelExponent: Float = 1.15f,
        val maxAccelBoost: Float = 2.4f,
        val scrollScale: Float = 1.1f,
        val pinchSlopPx: Float = 42f,
        val minViewportScale: Float = 1.0f,
        val maxViewportScale: Float = 4.0f
    )

    data class PointerSample(
        val id: Int,
        val x: Float,
        val y: Float
    )

    enum class GestureAction {
        DOWN,
        POINTER_DOWN,
        MOVE,
        POINTER_UP,
        UP,
        CANCEL
    }

    interface TrackpadActionListener {
        fun onPointerMove(dx: Float, dy: Float, buttonsMask: Int)
        fun onPointerAbsolute(x: Float, y: Float, buttonsMask: Int)
        fun onPointerButtons(buttonsMask: Int)
        fun onScroll(vscroll: Float, hscroll: Float)
        fun onViewportTransform(scale: Float, panX: Float, panY: Float)
        fun onThreeFingerTap() {}
    }

    private enum class MultiMode {
        NONE,
        TWO_FINGER_UNDECIDED,
        TWO_FINGER_SCROLL,
        TWO_FINGER_PINCH,
        THREE_FINGER_PAN
    }

    var touchMode: InputTouchMode = InputTouchMode.TRACKPAD
        set(value) {
            if (field != value) {
                resetGestureState()
                field = value
            }
        }

    var externalButtonsMask: Int = 0
    var surfaceWidth: Float = 1920f
    var surfaceHeight: Float = 1080f
    var viewWidth: Float = 1080f
    var viewHeight: Float = 1920f

    var viewportScale: Float = 1.0f
        private set
    var viewportPanX: Float = 0f
        private set
    var viewportPanY: Float = 0f
        private set

    private var activePointerCount = 0
    private var maxPointersInGesture = 0
    private var gestureStartTimeMs = 0L
    private var lastEventTimeMs = 0L

    // Single-finger tracking
    private var primaryId = -1
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var totalTravel = 0f
    private var singlePointerMoved = false
    private var longPressDragActive = false
    private var directTouchLeftDown = false

    // Multi-finger tracking
    private var multiMode = MultiMode.NONE
    private var twoFingerStartTimeMs = 0L
    private var twoFingerStartPositions = mutableMapOf<Int, Pair<Float, Float>>()
    private var prevPointers = mutableMapOf<Int, Pair<Float, Float>>()
    private var initialTwoFingerDist = 0f
    private var prevTwoFingerDist = 0f
    private var initialCentroidX = 0f
    private var initialCentroidY = 0f
    private var prevCentroidX = 0f
    private var prevCentroidY = 0f
    private var twoFingerTravel = 0f
    private var threeFingerStartTimeMs = 0L
    private var threeFingerTravel = 0f
    private var threeFingerStartPositions = mutableMapOf<Int, Pair<Float, Float>>()

    fun resetViewportTransform() {
        viewportScale = 1.0f
        viewportPanX = 0f
        viewportPanY = 0f
        listener.onViewportTransform(viewportScale, viewportPanX, viewportPanY)
    }

    /**
     * Checks if an idle single-finger press has crossed [Config.longPressTimeoutMs] and should
     * promote into a left-button drag immediately (can be driven by a UI handler timer).
     */
    fun checkLongPress(nowMs: Long): Boolean {
        if (touchMode != InputTouchMode.TRACKPAD) return false
        if (activePointerCount == 1 &&
            maxPointersInGesture == 1 &&
            !singlePointerMoved &&
            !longPressDragActive &&
            (nowMs - gestureStartTimeMs) >= config.longPressTimeoutMs
        ) {
            longPressDragActive = true
            listener.onPointerButtons(effectiveButtonsMask())
            return true
        }
        return false
    }

    fun onTouch(action: GestureAction, pointers: List<PointerSample>, timestampMs: Long) {
        if (touchMode == InputTouchMode.DIRECT_TOUCH) {
            handleDirectTouch(action, pointers, timestampMs)
            return
        }
        handleTrackpadTouch(action, pointers, timestampMs)
    }

    private fun handleDirectTouch(
        action: GestureAction,
        pointers: List<PointerSample>,
        timestampMs: Long
    ) {
        when (action) {
            GestureAction.DOWN -> {
                resetGestureState()
                val p = pointers.firstOrNull() ?: return
                activePointerCount = 1
                maxPointersInGesture = 1
                gestureStartTimeMs = timestampMs
                lastEventTimeMs = timestampMs
                primaryId = p.id
                downX = p.x
                downY = p.y
                lastX = p.x
                lastY = p.y
                directTouchLeftDown = true
                val (sx, sy) = mapToSurface(p.x, p.y)
                listener.onPointerAbsolute(sx, sy, externalButtonsMask or InputBridge.BUTTON_PRIMARY)
                snapshotPointers(pointers)
            }
            GestureAction.POINTER_DOWN -> {
                if (directTouchLeftDown) {
                    directTouchLeftDown = false
                    val (sx, sy) = mapToSurface(lastX, lastY)
                    listener.onPointerAbsolute(sx, sy, externalButtonsMask)
                }
                activePointerCount = pointers.size
                maxPointersInGesture = max(maxPointersInGesture, pointers.size)
                if (pointers.size == 2) {
                    val (cx, cy) = centroid(pointers)
                    val (sx, sy) = mapToSurface(cx, cy)
                    listener.onPointerAbsolute(sx, sy, externalButtonsMask)
                }
                initMultiFinger(pointers, timestampMs)
            }
            GestureAction.MOVE -> {
                if (pointers.size == 1 && maxPointersInGesture == 1 && directTouchLeftDown) {
                    val p = pointers[0]
                    lastX = p.x
                    lastY = p.y
                    val (sx, sy) = mapToSurface(p.x, p.y)
                    listener.onPointerAbsolute(sx, sy, externalButtonsMask or InputBridge.BUTTON_PRIMARY)
                    lastEventTimeMs = timestampMs
                } else if (pointers.size >= 2) {
                    processMultiFingerMove(pointers, timestampMs)
                }
            }
            GestureAction.POINTER_UP -> {
                activePointerCount = if (pointers.size >= 2) pointers.size - 1 else pointers.size
                if (activePointerCount <= 1) {
                    multiMode = MultiMode.NONE
                }
            }
            GestureAction.UP, GestureAction.CANCEL -> {
                if (directTouchLeftDown) {
                    directTouchLeftDown = false
                    val p = pointers.firstOrNull()
                    val x = p?.x ?: lastX
                    val y = p?.y ?: lastY
                    val (sx, sy) = mapToSurface(x, y)
                    listener.onPointerAbsolute(sx, sy, externalButtonsMask)
                }
                resetGestureState()
            }
        }
    }

    private fun handleTrackpadTouch(
        action: GestureAction,
        pointers: List<PointerSample>,
        timestampMs: Long
    ) {
        when (action) {
            GestureAction.DOWN -> {
                resetGestureState()
                val p = pointers.firstOrNull() ?: return
                activePointerCount = 1
                maxPointersInGesture = 1
                gestureStartTimeMs = timestampMs
                lastEventTimeMs = timestampMs
                primaryId = p.id
                downX = p.x
                downY = p.y
                lastX = p.x
                lastY = p.y
                snapshotPointers(pointers)
            }
            GestureAction.POINTER_DOWN -> {
                // Cancel single-finger drag if second/third finger joins before drag started
                activePointerCount = pointers.size
                maxPointersInGesture = max(maxPointersInGesture, pointers.size)
                initMultiFinger(pointers, timestampMs)
            }
            GestureAction.MOVE -> {
                if (pointers.isEmpty()) return
                if (pointers.size == 1 && maxPointersInGesture == 1) {
                    val p = pointers.firstOrNull { it.id == primaryId } ?: pointers[0]
                    val dx = p.x - lastX
                    val dy = p.y - lastY
                    val distFromDown = hypot(p.x - downX, p.y - downY)

                    if (!singlePointerMoved && !longPressDragActive) {
                        // Check if user held long enough before moving -> left-button drag
                        if ((timestampMs - gestureStartTimeMs) >= config.longPressTimeoutMs &&
                            distFromDown <= config.touchSlopPx
                        ) {
                            longPressDragActive = true
                            listener.onPointerButtons(effectiveButtonsMask())
                        } else if (distFromDown > config.touchSlopPx) {
                            if ((timestampMs - gestureStartTimeMs) >= config.longPressTimeoutMs) {
                                longPressDragActive = true
                                listener.onPointerButtons(effectiveButtonsMask())
                            }
                            singlePointerMoved = true
                        }
                    }

                    if (singlePointerMoved || longPressDragActive) {
                        val dtMs = max(1L, timestampMs - lastEventTimeMs)
                        val (scaledDx, scaledDy) = applyAcceleration(dx, dy, dtMs)
                        if (scaledDx != 0f || scaledDy != 0f) {
                            listener.onPointerMove(scaledDx, scaledDy, effectiveButtonsMask())
                        }
                    }

                    totalTravel += hypot(dx, dy)
                    lastX = p.x
                    lastY = p.y
                    lastEventTimeMs = timestampMs
                    snapshotPointers(pointers)
                } else if (pointers.size >= 2) {
                    processMultiFingerMove(pointers, timestampMs)
                }
            }
            GestureAction.POINTER_UP -> {
                val remaining = if (pointers.size >= 2) pointers.size - 1 else pointers.size
                activePointerCount = remaining
                if (maxPointersInGesture == 2 &&
                    remaining == 1 &&
                    multiMode == MultiMode.TWO_FINGER_UNDECIDED &&
                    (timestampMs - twoFingerStartTimeMs) <= config.twoFingerTapTimeoutMs &&
                    twoFingerTravel <= config.touchSlopPx * 1.8f
                ) {
                    // Wait for final UP to fire 2-finger tap (or keep candidate active)
                }
                if (remaining < 2) {
                    multiMode = MultiMode.NONE
                } else if (remaining == 2) {
                    // Dropped from 3 to 2 fingers
                    val remainingList = if (pointers.size > 2) pointers.dropLast(1) else pointers
                    initMultiFinger(remainingList, timestampMs)
                }
            }
            GestureAction.UP -> {
                if (longPressDragActive) {
                    longPressDragActive = false
                    listener.onPointerButtons(externalButtonsMask)
                } else if (maxPointersInGesture == 1 &&
                    !singlePointerMoved &&
                    totalTravel <= config.touchSlopPx &&
                    (timestampMs - gestureStartTimeMs) <= config.tapTimeoutMs
                ) {
                    // 1-finger tap -> left click press + release
                    listener.onPointerButtons(externalButtonsMask or InputBridge.BUTTON_PRIMARY)
                    listener.onPointerButtons(externalButtonsMask)
                } else if (maxPointersInGesture == 2 &&
                    (multiMode == MultiMode.TWO_FINGER_UNDECIDED || multiMode == MultiMode.NONE) &&
                    twoFingerTravel <= config.touchSlopPx * 2.0f &&
                    (timestampMs - twoFingerStartTimeMs) <= config.twoFingerTapTimeoutMs
                ) {
                    // 2-finger tap -> right click press + release
                    listener.onPointerButtons(externalButtonsMask or InputBridge.BUTTON_SECONDARY)
                    listener.onPointerButtons(externalButtonsMask)
                } else if (maxPointersInGesture == 3 &&
                    threeFingerTravel <= config.touchSlopPx * 2.4f &&
                    (timestampMs - threeFingerStartTimeMs) <= 340L
                ) {
                    listener.onThreeFingerTap()
                }
                resetGestureState()
            }
            GestureAction.CANCEL -> {
                if (longPressDragActive) {
                    longPressDragActive = false
                    listener.onPointerButtons(externalButtonsMask)
                }
                resetGestureState()
            }
        }
    }

    private fun initMultiFinger(pointers: List<PointerSample>, timestampMs: Long) {
        snapshotPointers(pointers)
        val (cx, cy) = centroid(pointers)
        initialCentroidX = cx
        initialCentroidY = cy
        prevCentroidX = cx
        prevCentroidY = cy
        lastEventTimeMs = timestampMs

        if (pointers.size == 2) {
            multiMode = MultiMode.TWO_FINGER_UNDECIDED
            twoFingerStartTimeMs = timestampMs
            twoFingerTravel = 0f
            twoFingerStartPositions.clear()
            for (p in pointers) {
                twoFingerStartPositions[p.id] = p.x to p.y
            }
            val dist = hypot(pointers[1].x - pointers[0].x, pointers[1].y - pointers[0].y)
            initialTwoFingerDist = dist
            prevTwoFingerDist = dist
        } else if (pointers.size >= 3) {
            multiMode = MultiMode.THREE_FINGER_PAN
            if (pointers.size == 3 && threeFingerStartTimeMs == 0L) {
                threeFingerStartTimeMs = timestampMs
                threeFingerTravel = 0f
                threeFingerStartPositions.clear()
                for (p in pointers) {
                    threeFingerStartPositions[p.id] = p.x to p.y
                }
            }
        }
    }

    private fun processMultiFingerMove(pointers: List<PointerSample>, timestampMs: Long) {
        val (cx, cy) = centroid(pointers)
        val cdx = cx - prevCentroidX
        val cdy = cy - prevCentroidY

        if (pointers.size >= 3) {
            multiMode = MultiMode.THREE_FINGER_PAN
            if (pointers.size == 3) {
                for (p in pointers) {
                    val start = threeFingerStartPositions[p.id]
                    if (start != null) {
                        threeFingerTravel = max(
                            threeFingerTravel,
                            hypot(p.x - start.first, p.y - start.second)
                        )
                    }
                }
            }
            if (viewportScale > 1.001f && (abs(cdx) > 0.25f || abs(cdy) > 0.25f)) {
                viewportPanX = clampPanX(viewportPanX + cdx, viewportScale)
                viewportPanY = clampPanY(viewportPanY + cdy, viewportScale)
                listener.onViewportTransform(viewportScale, viewportPanX, viewportPanY)
            }
        } else if (pointers.size == 2) {
            val p0 = pointers[0]
            val p1 = pointers[1]
            val dist = hypot(p1.x - p0.x, p1.y - p0.y)
            val distChangeFromStart = abs(dist - initialTwoFingerDist)
            val distDelta = dist - prevTwoFingerDist

            // Track maximum individual finger movement for 2-finger tap detection
            for (p in pointers) {
                val start = twoFingerStartPositions[p.id]
                if (start != null) {
                    twoFingerTravel = max(twoFingerTravel, hypot(p.x - start.first, p.y - start.second))
                }
            }

            if (multiMode == MultiMode.TWO_FINGER_UNDECIDED) {
                val totalCentroidTravel = hypot(cx - initialCentroidX, cy - initialCentroidY)
                val canPinch = viewportScale > 1.001f || dist > initialTwoFingerDist + config.pinchSlopPx
                if (canPinch && distChangeFromStart > config.pinchSlopPx && distChangeFromStart > totalCentroidTravel * 1.5f) {
                    multiMode = MultiMode.TWO_FINGER_PINCH
                } else if (totalCentroidTravel > config.touchSlopPx || twoFingerTravel > config.touchSlopPx) {
                    multiMode = MultiMode.TWO_FINGER_SCROLL
                }
            }

            when (multiMode) {
                MultiMode.TWO_FINGER_PINCH -> {
                    if (prevTwoFingerDist > 1f && abs(distDelta) > 0.2f) {
                        val ratio = dist / prevTwoFingerDist
                        val nextScale = (viewportScale * ratio)
                            .coerceIn(config.minViewportScale, config.maxViewportScale)
                        if (abs(nextScale - viewportScale) > 0.0005f) {
                            viewportScale = nextScale
                            if (viewportScale <= 1.001f) {
                                viewportScale = 1.0f
                                viewportPanX = 0f
                                viewportPanY = 0f
                            } else {
                                viewportPanX = clampPanX(viewportPanX + cdx, viewportScale)
                                viewportPanY = clampPanY(viewportPanY + cdy, viewportScale)
                            }
                            listener.onViewportTransform(viewportScale, viewportPanX, viewportPanY)
                        }
                    }
                }
                MultiMode.TWO_FINGER_SCROLL -> {
                    // Wayland wl_pointer.axis: positive vertical = scroll down, positive horizontal = scroll right
                    var vscroll = -cdy * config.scrollScale
                    var hscroll = -cdx * config.scrollScale
                    if (abs(cdy) >= abs(cdx) * 1.5f) {
                        hscroll = 0f
                    } else if (abs(cdx) >= abs(cdy) * 1.5f) {
                        vscroll = 0f
                    }
                    if (abs(vscroll) > 0.01f || abs(hscroll) > 0.01f) {
                        listener.onScroll(vscroll, hscroll)
                    }
                }
                else -> Unit
            }
            prevTwoFingerDist = dist
        }

        prevCentroidX = cx
        prevCentroidY = cy
        lastEventTimeMs = timestampMs
        snapshotPointers(pointers)
    }

    private fun applyAcceleration(dx: Float, dy: Float, dtMs: Long): Pair<Float, Float> {
        val dist = hypot(dx, dy)
        if (dist <= 0.0001f) return 0f to 0f
        val dtSec = max(0.001f, dtMs / 1000f)
        val speed = dist / dtSec
        val boost = min(
            config.maxAccelBoost,
            (speed / config.accelKneePxPerSec).pow(config.accelExponent)
        )
        val gain = config.baseSensitivity * (1f + boost)
        return (dx * gain) to (dy * gain)
    }

    private fun effectiveButtonsMask(): Int =
        if (longPressDragActive) (externalButtonsMask or InputBridge.BUTTON_PRIMARY) else externalButtonsMask

    private fun mapToSurface(vx: Float, vy: Float): Pair<Float, Float> {
        val vw = max(1f, viewWidth)
        val vh = max(1f, viewHeight)
        val sx = (vx / vw) * surfaceWidth
        val sy = (vy / vh) * surfaceHeight
        return sx.coerceIn(0f, max(1f, surfaceWidth - 1f)) to
            sy.coerceIn(0f, max(1f, surfaceHeight - 1f))
    }

    private fun clampPanX(panX: Float, scale: Float): Float {
        val maxPan = max(0f, (viewWidth * (scale - 1f)) * 0.5f)
        return panX.coerceIn(-maxPan, maxPan)
    }

    private fun clampPanY(panY: Float, scale: Float): Float {
        val maxPan = max(0f, (viewHeight * (scale - 1f)) * 0.5f)
        return panY.coerceIn(-maxPan, maxPan)
    }

    private fun centroid(pointers: List<PointerSample>): Pair<Float, Float> {
        var sx = 0f
        var sy = 0f
        for (p in pointers) {
            sx += p.x
            sy += p.y
        }
        val n = max(1, pointers.size).toFloat()
        return (sx / n) to (sy / n)
    }

    private fun snapshotPointers(pointers: List<PointerSample>) {
        prevPointers.clear()
        for (p in pointers) {
            prevPointers[p.id] = p.x to p.y
        }
    }

    private fun resetGestureState() {
        activePointerCount = 0
        maxPointersInGesture = 0
        gestureStartTimeMs = 0L
        lastEventTimeMs = 0L
        primaryId = -1
        downX = 0f
        downY = 0f
        lastX = 0f
        lastY = 0f
        totalTravel = 0f
        singlePointerMoved = false
        longPressDragActive = false
        directTouchLeftDown = false
        multiMode = MultiMode.NONE
        twoFingerStartTimeMs = 0L
        twoFingerStartPositions.clear()
        prevPointers.clear()
        initialTwoFingerDist = 0f
        prevTwoFingerDist = 0f
        initialCentroidX = 0f
        initialCentroidY = 0f
        prevCentroidX = 0f
        prevCentroidY = 0f
        twoFingerTravel = 0f
        threeFingerStartTimeMs = 0L
        threeFingerTravel = 0f
        threeFingerStartPositions.clear()
    }
}

/**
 * Interactive touch overlay providing [InputTouchMode.TRACKPAD] and [InputTouchMode.DIRECT_TOUCH]
 * (persisted in [SharedPreferences]) plus a collapsible quick-dock with mouse buttons,
 * Esc/Tab, sticky modifiers (`Ctrl`/`Alt`/`Super`), and IME toggle.
 */
class VirtualTrackpadOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    companion object {
        const val PREFS_NAME = "pocketlx_input_prefs"
        const val KEY_TOUCH_MODE = "input_touch_mode"
        const val KEY_DOCK_EXPANDED = "quick_dock_expanded"
        const val KEY_DOCK_PINNED = "quick_dock_pinned"
        const val KEY_SHORTCUT_BAR_VISIBLE = "quick_shortcut_bar_visible"

        private const val REPEAT_INITIAL_DELAY_MS = 360L
        private const val REPEAT_INTERVAL_MS = 75L

        private const val COLOR_DOCK_BG = 0xEE141923.toInt()
        private const val COLOR_PILL_BG = 0x7A1E1E24.toInt()
        private const val COLOR_BTN_IDLE = 0xFF202736.toInt()
        private const val COLOR_BTN_ACTIVE = 0xFF0284C7.toInt()
        private const val COLOR_BTN_PRESSED = 0xFF334155.toInt()
        private const val COLOR_TEXT_IDLE = 0xFFECF2FA.toInt()
        private const val COLOR_TEXT_ACTIVE = 0xFFFFFFFF.toInt()
        private const val COLOR_BORDER = 0xFF2A3346.toInt()
        private const val COLOR_DIVIDER = 0xFF263044.toInt()
        private const val COLOR_PILL_BORDER = 0x55B9D6F8.toInt()

        // Tiered control styling
        private const val COLOR_CTA_BG = 0xFF1D4ED8.toInt()
        private const val COLOR_CTA_BORDER = 0xFF3B82F6.toInt()
        private const val COLOR_MOUSE_BG = 0xFF263147.toInt()
        private const val COLOR_MOUSE_BORDER = 0xFF3E4F70.toInt()
        private const val COLOR_EDIT_BG = 0xFF1B3648.toInt()
        private const val COLOR_EDIT_BORDER = 0xFF2D6384.toInt()
        private const val COLOR_EDIT_TEXT = 0xFFBAE6FD.toInt()
        private const val COLOR_DPAD_BG = 0xFF242E42.toInt()
        private const val COLOR_DPAD_BORDER = 0xFF3A4A68.toInt()
        private const val COLOR_PIN_ACTIVE_BG = 0xFFB45309.toInt()
        private const val COLOR_PIN_ACTIVE_BORDER = 0xFFF59E0B.toInt()
        private const val COLOR_SECONDARY_BG = 0xFF171C27.toInt()
        private const val COLOR_SECONDARY_BORDER = 0xFF262F42.toInt()
        private const val COLOR_SECONDARY_TEXT = 0xFF9FB0C8.toInt()
        private const val COLOR_DANGER_BG = 0xFF3A1B22.toInt()
        private const val COLOR_DANGER_BORDER = 0xFF883042.toInt()
        private const val COLOR_DANGER_TEXT = 0xFFFCA5A5.toInt()
    }

    private enum class ButtonTier {
        PRIMARY_CTA,
        PRIMARY_MOUSE,
        PRIMARY_EDIT,
        PRIMARY_DPAD,
        KEY_COMPACT,
        HEADER_UTILITY,
        SECONDARY_TOOL,
        DANGER
    }

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var displayController: DesktopSurfaceController? = null
    internal var keyEventListenerForTest: ((linuxKeycode: Int, pressed: Boolean, modifiers: Int) -> Unit)? = null
    private var inputBridge: InputBridge? = null
    private var displayId: Int = DesktopSurfaceController.PRIMARY_DISPLAY_ID

    var onTouchModeChanged: ((InputTouchMode) -> Unit)? = null
    var onImeToggleRequested: (() -> Unit)? = null
    var onBeforePasteRequested: (() -> Unit)? = null
    var onKeyModeToggleRequested: (() -> Unit)? = null
    var onResetZoomRequested: (() -> Unit)? = null
    var onPointerCaptureToggleRequested: (() -> Unit)? = null
    var onExternalDisplayClickRequested: (() -> Unit)? = null
    var onSwitchToTerminalRequested: (() -> Unit)? = null
    var onOpenSetupRequested: (() -> Unit)? = null
    var onExportDiagnosticsRequested: (() -> Unit)? = null
    var onOpenMonitorRequested: (() -> Unit)? = null
    var onReturnToHubRequested: (() -> Unit)? = null
    var onStopContainerRequested: (() -> Unit)? = null
    var menuTriggerMode: DesktopMenuTrigger = DesktopMenuTrigger.BUTTON
        private set

    private var stickyCtrl = false
    private var stickyAlt = false
    private var stickySuper = false

    // Default collapsed so fullscreen Linux desktop opens 100% unobstructed (PocketNT-style)
    private var dockExpanded: Boolean = prefs.getBoolean(KEY_DOCK_EXPANDED, false)
    private var dockPinned: Boolean = prefs.getBoolean(KEY_DOCK_PINNED, false)
    private var shortcutBarVisible: Boolean = prefs.getBoolean(KEY_SHORTCUT_BAR_VISIBLE, false)
    @Volatile
    private var externalTouchpadDeckActive: Boolean = false
    private val activeRepeatRunnables = mutableSetOf<Runnable>()
    private val buttonIconRes = mutableMapOf<TextView, Pair<Int, Int>>()
    private lateinit var hudPanel: LinearLayout
    private lateinit var shortcutBar: LinearLayout
    private lateinit var shortcutBarToggleBtn: TextView
    private lateinit var pinDockBtn: TextView
    private lateinit var toggleDockBtn: TextView
    private lateinit var modeToggleBtn: TextView
    private lateinit var barModeToggleBtn: TextView
    private lateinit var keyModeBtn: TextView
    private lateinit var pointerCaptureBtn: TextView
    private lateinit var extDisplayBtn: TextView
    private lateinit var btnCtrl: TextView
    private lateinit var btnAlt: TextView
    private lateinit var btnSuper: ImageView
    private lateinit var barBtnCtrl: TextView
    private lateinit var barBtnAlt: TextView
    private lateinit var barBtnSuper: ImageView

    private val actionListener = object : TrackpadGestureProcessor.TrackpadActionListener {
        override fun onPointerMove(dx: Float, dy: Float, buttonsMask: Int) {
            displayController?.injectPointer(
                displayId = displayId,
                x = 0f,
                y = 0f,
                dx = dx,
                dy = dy,
                buttons = buttonsMask,
                vscroll = 0f,
                hscroll = 0f,
                isRelative = true
            )
        }

        override fun onPointerAbsolute(x: Float, y: Float, buttonsMask: Int) {
            displayController?.injectPointer(
                displayId = displayId,
                x = x,
                y = y,
                dx = 0f,
                dy = 0f,
                buttons = buttonsMask,
                vscroll = 0f,
                hscroll = 0f,
                isRelative = false
            )
        }

        override fun onPointerButtons(buttonsMask: Int) {
            displayController?.injectPointer(
                displayId = displayId,
                x = 0f,
                y = 0f,
                dx = 0f,
                dy = 0f,
                buttons = buttonsMask,
                vscroll = 0f,
                hscroll = 0f,
                isRelative = true
            )
        }

        override fun onScroll(vscroll: Float, hscroll: Float) {
            displayController?.injectPointer(
                displayId = displayId,
                x = 0f,
                y = 0f,
                dx = 0f,
                dy = 0f,
                buttons = 0,
                vscroll = vscroll,
                hscroll = hscroll,
                isRelative = true
            )
        }

        override fun onViewportTransform(scale: Float, panX: Float, panY: Float) {
            displayController?.setViewportTransform(displayId, scale, panX, panY)
        }

        override fun onThreeFingerTap() {
            if (menuTriggerMode == DesktopMenuTrigger.THREE_FINGER ||
                menuTriggerMode == DesktopMenuTrigger.BOTH
            ) {
                post { setDockExpanded(!dockExpanded) }
            }
        }
    }

    val gestureProcessor = TrackpadGestureProcessor(actionListener)

    private val longPressChecker = Runnable {
        gestureProcessor.checkLongPress(android.os.SystemClock.uptimeMillis())
    }

    init {
        gestureProcessor.touchMode = loadPersistedTouchMode()
        buildQuickDockUi()
    }

    fun bind(
        controller: DesktopSurfaceController,
        bridge: InputBridge? = null,
        targetDisplayId: Int = DesktopSurfaceController.PRIMARY_DISPLAY_ID
    ) {
        displayController = controller
        inputBridge = bridge
        displayId = targetDisplayId
        bridge?.onConsumeStickyModifiers = {
            post { clearStickyModifiers() }
        }
        syncStickyMaskToBridge()
    }

    fun setSurfaceSize(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            gestureProcessor.surfaceWidth = width.toFloat()
            gestureProcessor.surfaceHeight = height.toFloat()
        }
    }

    fun getTouchMode(): InputTouchMode = gestureProcessor.touchMode

    fun setTouchMode(mode: InputTouchMode) {
        gestureProcessor.touchMode = mode
        prefs.edit { putString(KEY_TOUCH_MODE, mode.name) }
        updateModeToggleUi()
        onTouchModeChanged?.invoke(mode)
    }

    fun toggleTouchMode(): InputTouchMode {
        val next = if (gestureProcessor.touchMode == InputTouchMode.TRACKPAD) {
            InputTouchMode.DIRECT_TOUCH
        } else {
            InputTouchMode.TRACKPAD
        }
        setTouchMode(next)
        return next
    }

    fun resetZoom() {
        gestureProcessor.resetViewportTransform()
    }

    fun clearStickyModifiers() {
        val ctrl = displayController
        var runningMask = currentStickyMask()
        if (stickyCtrl) {
            stickyCtrl = false
            runningMask = runningMask and KeycodeMap.MOD_CTRL.inv()
            ctrl?.injectKey(KeycodeMap.KEY_LEFTCTRL, false, runningMask)
            keyEventListenerForTest?.invoke(KeycodeMap.KEY_LEFTCTRL, false, runningMask)
        }
        if (stickyAlt) {
            stickyAlt = false
            runningMask = runningMask and KeycodeMap.MOD_ALT.inv()
            ctrl?.injectKey(KeycodeMap.KEY_LEFTALT, false, runningMask)
            keyEventListenerForTest?.invoke(KeycodeMap.KEY_LEFTALT, false, runningMask)
        }
        if (stickySuper) {
            stickySuper = false
            runningMask = runningMask and KeycodeMap.MOD_META.inv()
            ctrl?.injectKey(KeycodeMap.KEY_LEFTMETA, false, runningMask)
            keyEventListenerForTest?.invoke(KeycodeMap.KEY_LEFTMETA, false, runningMask)
        }
        syncStickyMaskToBridge()
        updateModifierButtonsUi()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            gestureProcessor.viewWidth = w.toFloat()
            gestureProcessor.viewHeight = h.toFloat()
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // Let ExternalTouchpadDeckView handle touch gestures when active on primary display.
        if (externalTouchpadDeckActive) {
            return false
        }
        // Never swallow hardware mouse / stylus / physical touchpad events so InputBridge handles them.
        if (event.isFromSource(InputDevice.SOURCE_MOUSE) ||
            event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE) ||
            event.isFromSource(InputDevice.SOURCE_TOUCHPAD) ||
            (event.pointerCount > 0 && (
                event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE ||
                    event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS
                ))
        ) {
            return false
        }

        val action = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> TrackpadGestureProcessor.GestureAction.DOWN
            MotionEvent.ACTION_POINTER_DOWN -> TrackpadGestureProcessor.GestureAction.POINTER_DOWN
            MotionEvent.ACTION_MOVE -> TrackpadGestureProcessor.GestureAction.MOVE
            MotionEvent.ACTION_POINTER_UP -> TrackpadGestureProcessor.GestureAction.POINTER_UP
            MotionEvent.ACTION_UP -> TrackpadGestureProcessor.GestureAction.UP
            MotionEvent.ACTION_CANCEL -> TrackpadGestureProcessor.GestureAction.CANCEL
            else -> return false
        }

        val samples = ArrayList<TrackpadGestureProcessor.PointerSample>(event.pointerCount)
        val skipIdx = if (action == TrackpadGestureProcessor.GestureAction.POINTER_UP) event.actionIndex else -1
        for (i in 0 until event.pointerCount) {
            if (i == skipIdx) continue
            samples.add(
                TrackpadGestureProcessor.PointerSample(
                    id = event.getPointerId(i),
                    x = event.getX(i),
                    y = event.getY(i)
                )
            )
        }

        mainHandler.removeCallbacks(longPressChecker)
        gestureProcessor.onTouch(action, samples, event.eventTime)
        if (action == TrackpadGestureProcessor.GestureAction.DOWN &&
            gestureProcessor.touchMode == InputTouchMode.TRACKPAD
        ) {
            mainHandler.postDelayed(longPressChecker, 390L)
        } else if (action == TrackpadGestureProcessor.GestureAction.UP) {
            performClick()
        }
        return true
    }

    override fun onDetachedFromWindow() {
        mainHandler.removeCallbacks(longPressChecker)
        for (r in activeRepeatRunnables.toList()) {
            mainHandler.removeCallbacks(r)
        }
        activeRepeatRunnables.clear()
        super.onDetachedFromWindow()
    }

    private fun loadPersistedTouchMode(): InputTouchMode {
        val raw = prefs.getString(KEY_TOUCH_MODE, InputTouchMode.TRACKPAD.name)
        return try {
            InputTouchMode.valueOf(raw ?: InputTouchMode.TRACKPAD.name)
        } catch (_: IllegalArgumentException) {
            InputTouchMode.TRACKPAD
        }
    }

    private val isZh: Boolean
        get() = io.github.wkbin.pocketlx.settings.PocketLxSettings.isChineseLocale(context)

    fun updateHudKeyMode(raw: Boolean) {
        if (!::keyModeBtn.isInitialized) return
        keyModeBtn.text = if (isZh) {
            if (raw) "按键:直通" else "按键:输入法"
        } else {
            if (raw) "Keys: Raw" else "Keys: IME"
        }
        styleChipForTier(keyModeBtn, ButtonTier.SECONDARY_TOOL, active = raw)
    }

    fun updateHudPointerCapture(captured: Boolean) {
        if (!::pointerCaptureBtn.isInitialized) return
        pointerCaptureBtn.text = if (isZh) {
            if (captured) "鼠标:已捕获" else "捕获鼠标"
        } else {
            if (captured) "Mouse: Locked" else "Capture Mouse"
        }
        styleChipForTier(pointerCaptureBtn, ButtonTier.SECONDARY_TOOL, active = captured)
    }

    fun setExternalTouchpadDeckActive(active: Boolean) {
        externalTouchpadDeckActive = active
        updateDockVisibility()
    }

    fun updateHudExternalDisplay(label: String, connected: Boolean) {
        if (!::extDisplayBtn.isInitialized) return
        extDisplayBtn.text = label
        if (connected) {
            extDisplayBtn.setTextColor(0xFF3FB950.toInt())
            extDisplayBtn.background = roundedBg(
                0xFF183422.toInt(),
                dp(8).toFloat(),
                0xFF3FB950.toInt()
            )
            refreshButtonIconTint(extDisplayBtn)
        } else {
            styleChipForTier(extDisplayBtn, ButtonTier.SECONDARY_TOOL, active = false)
        }
    }

    fun expandDock() {
        setDockExpanded(true)
    }

    fun isDockExpanded(): Boolean = dockExpanded

    fun isDockPinned(): Boolean = dockPinned

    fun setDockPinned(pinned: Boolean) {
        dockPinned = pinned
        prefs.edit { putBoolean(KEY_DOCK_PINNED, dockPinned) }
        updatePinButtonUi()
    }

    private fun updatePinButtonUi() {
        if (!::pinDockBtn.isInitialized) return
        pinDockBtn.text = if (isZh) {
            if (dockPinned) "已钉住" else "钉住"
        } else {
            if (dockPinned) "Pinned" else "Pin"
        }
        if (dockPinned) {
            pinDockBtn.setTextColor(COLOR_TEXT_ACTIVE)
            pinDockBtn.setTypeface(null, Typeface.BOLD)
            pinDockBtn.background = roundedBg(COLOR_PIN_ACTIVE_BG, dp(8).toFloat(), COLOR_PIN_ACTIVE_BORDER)
            refreshButtonIconTint(pinDockBtn)
        } else {
            styleChipForTier(pinDockBtn, ButtonTier.HEADER_UTILITY, active = false)
        }
    }

    private fun collapseIfNotPinned() {
        if (!dockPinned) {
            setDockExpanded(false)
        }
    }

    fun isShortcutBarVisible(): Boolean = shortcutBarVisible

    fun setShortcutBarVisible(visible: Boolean) {
        shortcutBarVisible = visible
        prefs.edit { putBoolean(KEY_SHORTCUT_BAR_VISIBLE, shortcutBarVisible) }
        if (::shortcutBar.isInitialized) {
            shortcutBar.visibility = if (shortcutBarVisible) View.VISIBLE else View.GONE
        }
        if (::shortcutBarToggleBtn.isInitialized) {
            styleChipForTier(shortcutBarToggleBtn, ButtonTier.HEADER_UTILITY, active = shortcutBarVisible)
        }
    }

    fun applyMenuTriggerMode(mode: DesktopMenuTrigger) {
        menuTriggerMode = mode
        updateDockVisibility()
    }

    private fun updateDockVisibility() {
        if (!::hudPanel.isInitialized || !::toggleDockBtn.isInitialized) return
        val showPill = !dockExpanded &&
            !externalTouchpadDeckActive &&
            (menuTriggerMode == DesktopMenuTrigger.BUTTON || menuTriggerMode == DesktopMenuTrigger.BOTH)
        hudPanel.visibility = if (dockExpanded) View.VISIBLE else View.GONE
        toggleDockBtn.visibility = if (showPill) View.VISIBLE else View.GONE
    }

    private fun setDockExpanded(expanded: Boolean) {
        dockExpanded = expanded
        prefs.edit { putBoolean(KEY_DOCK_EXPANDED, dockExpanded) }
        updateDockVisibility()
    }

    private fun buildQuickDockUi() {
        val dockWrapper = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }

        // Unobtrusive top-right floating pill handle (never blocks bottom XFCE panel)
        toggleDockBtn = TextView(context).apply {
            text = if (isZh) "控制" else "Menu"
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            background = roundedBg(COLOR_PILL_BG, dp(20).toFloat(), COLOR_PILL_BORDER)
            setPadding(dp(11), dp(6), dp(12), dp(6))
            isClickable = true
            isFocusable = false
            visibility = if (dockExpanded) View.GONE else View.VISIBLE
            setOnClickListener { setDockExpanded(true) }
        }
        setButtonIcon(toggleDockBtn, R.drawable.ic_menu_bars, 13, paddingDp = 4)

        hudPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(COLOR_DOCK_BG, dp(16).toFloat(), COLOR_BORDER)
            setPadding(dp(10), dp(9), dp(10), dp(9))
            isClickable = true
            isFocusable = false
            visibility = if (dockExpanded) View.VISIBLE else View.GONE
        }

        // Tier 0: Top utility header (left: mode/keybar, right: Pin & Hide near thumb anchor)
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        modeToggleBtn = createTierButton("", ButtonTier.HEADER_UTILITY) { toggleTouchMode() }
        shortcutBarToggleBtn = createTierButton(
            if (isZh) "快捷栏" else "Keybar",
            ButtonTier.HEADER_UTILITY
        ) {
            setShortcutBarVisible(!shortcutBarVisible)
        }
        setButtonIcon(shortcutBarToggleBtn, R.drawable.ic_menu_bars, 12, paddingDp = 3)
        styleChipForTier(shortcutBarToggleBtn, ButtonTier.HEADER_UTILITY, active = shortcutBarVisible)
        pinDockBtn = createTierButton("", ButtonTier.HEADER_UTILITY) {
            setDockPinned(!dockPinned)
        }
        setButtonIcon(pinDockBtn, R.drawable.ic_pin, 12, paddingDp = 3)
        updatePinButtonUi()
        val btnCollapse = createIconOnlyButton(
            iconRes = R.drawable.ic_close,
            contentDesc = if (isZh) "收起" else "Hide",
            tier = ButtonTier.HEADER_UTILITY,
            widthDp = 28,
            heightDp = 28,
            paddingDp = 6
        ) {
            setDockExpanded(false)
        }

        headerRow.addView(modeToggleBtn, marginEndLp(dp(5)))
        headerRow.addView(shortcutBarToggleBtn, marginEndLp(dp(8)))
        headerRow.addView(
            View(context),
            LinearLayout.LayoutParams(0, 1, 1f)
        )
        headerRow.addView(pinDockBtn, marginEndLp(dp(5)))
        headerRow.addView(btnCollapse)

        // Tier 1A: Primary high-frequency input, mouse & edit bar
        val primaryBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnIme = createTierButton(if (isZh) "输入法" else "IME", ButtonTier.PRIMARY_CTA) {
            collapseIfNotPinned()
            onImeToggleRequested?.invoke()
        }
        setButtonIcon(btnIme, R.drawable.ic_keyboard, 14, paddingDp = 4)
        val btnLmb = createTierButton(if (isZh) "左键" else "LMB", ButtonTier.PRIMARY_MOUSE) {
            sendMouseClick(InputBridge.BUTTON_PRIMARY)
        }
        val btnRmb = createTierButton(if (isZh) "右键" else "RMB", ButtonTier.PRIMARY_MOUSE) {
            sendMouseClick(InputBridge.BUTTON_SECONDARY)
        }
        val btnCopy = createTierButton(if (isZh) "复制" else "Copy", ButtonTier.PRIMARY_EDIT) {
            sendComboKey(KeycodeMap.KEY_LEFTCTRL, KeycodeMap.MOD_CTRL, KeycodeMap.KEY_C)
            collapseIfNotPinned()
        }
        setButtonIcon(btnCopy, R.drawable.ic_clone_copy, 13, paddingDp = 4)
        val btnPaste = createTierButton(if (isZh) "粘贴" else "Paste", ButtonTier.PRIMARY_EDIT) {
            onBeforePasteRequested?.invoke()
            sendComboKey(KeycodeMap.KEY_LEFTCTRL, KeycodeMap.MOD_CTRL, KeycodeMap.KEY_V)
            collapseIfNotPinned()
        }
        setButtonIcon(btnPaste, R.drawable.ic_paste, 13, paddingDp = 4)
        primaryBar.addView(btnIme, marginEndLp(dp(6)))
        primaryBar.addView(btnLmb, marginEndLp(dp(5)))
        primaryBar.addView(btnRmb, marginEndLp(dp(6)))
        primaryBar.addView(btnCopy, marginEndLp(dp(5)))
        primaryBar.addView(btnPaste)

        val primaryBarScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(primaryBar)
        }

        // Tier 1B: Split keyboard column (left) + Inverted-T D-Pad (right thumb zone)
        val splitRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val leftKeysCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
        }
        val navKeysSubRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        navKeysSubRow.addView(
            createTierButton("Esc", ButtonTier.KEY_COMPACT) { sendTapKey(KeycodeMap.KEY_ESC) },
            marginEndLp(dp(5))
        )
        navKeysSubRow.addView(
            createTierButton("Tab", ButtonTier.KEY_COMPACT) { sendTapKey(KeycodeMap.KEY_TAB) },
            marginEndLp(dp(5))
        )
        navKeysSubRow.addView(
            createRepeatableKeyButton("⌫", ButtonTier.KEY_COMPACT, widthDp = 38, heightDp = 32) {
                sendTapKey(KeycodeMap.KEY_BACKSPACE)
            },
            marginEndLp(dp(5))
        )
        navKeysSubRow.addView(
            createTierButton("↵", ButtonTier.KEY_COMPACT) { sendTapKey(KeycodeMap.KEY_ENTER) }
        )

        val modKeysSubRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        // Keep ASCII Ctrl/Alt labels and Super contentDescription for existing unit tests
        btnCtrl = createTierButton("Ctrl", ButtonTier.KEY_COMPACT) { toggleStickyCtrl() }
        btnAlt = createTierButton("Alt", ButtonTier.KEY_COMPACT) { toggleStickyAlt() }
        btnSuper = createIconOnlyButton(
            iconRes = R.drawable.ic_key_super,
            contentDesc = "Super",
            tier = ButtonTier.KEY_COMPACT,
            widthDp = 38,
            heightDp = 32,
            paddingDp = 7
        ) { toggleStickySuper() }
        modKeysSubRow.addView(btnCtrl, marginEndLp(dp(5)))
        modKeysSubRow.addView(btnAlt, marginEndLp(dp(5)))
        modKeysSubRow.addView(btnSuper, marginEndLp(dp(5)))
        modKeysSubRow.addView(
            createTierButton(if (isZh) "中键" else "MMB", ButtonTier.KEY_COMPACT) {
                sendMouseClick(InputBridge.BUTTON_TERTIARY)
            }
        )

        leftKeysCol.addView(navKeysSubRow)
        leftKeysCol.addView(
            modKeysSubRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(5) }
        )

        // Inverted-T Arrow Key Cluster
        val dpadCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val dpadTopRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        dpadTopRow.addView(
            createRepeatableKeyButton("↑", ButtonTier.PRIMARY_DPAD, widthDp = 38, heightDp = 32) {
                sendTapKey(KeycodeMap.KEY_UP)
            }
        )
        val dpadBottomRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        dpadBottomRow.addView(
            createRepeatableKeyButton("←", ButtonTier.PRIMARY_DPAD, widthDp = 38, heightDp = 32) {
                sendTapKey(KeycodeMap.KEY_LEFT)
            },
            marginEndLp(dp(4))
        )
        dpadBottomRow.addView(
            createRepeatableKeyButton("↓", ButtonTier.PRIMARY_DPAD, widthDp = 38, heightDp = 32) {
                sendTapKey(KeycodeMap.KEY_DOWN)
            },
            marginEndLp(dp(4))
        )
        dpadBottomRow.addView(
            createRepeatableKeyButton("→", ButtonTier.PRIMARY_DPAD, widthDp = 38, heightDp = 32) {
                sendTapKey(KeycodeMap.KEY_RIGHT)
            }
        )
        dpadCol.addView(dpadTopRow)
        dpadCol.addView(
            dpadBottomRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        )

        splitRow.addView(leftKeysCol)
        splitRow.addView(createVerticalDivider())
        splitRow.addView(dpadCol)

        val splitRowScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(splitRow)
        }

        // Tier 2: Secondary input & display controls
        val secondaryRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        keyModeBtn = createTierButton(
            if (isZh) "按键:输入法" else "Keys: IME",
            ButtonTier.SECONDARY_TOOL
        ) { onKeyModeToggleRequested?.invoke() }
        pointerCaptureBtn = createTierButton(
            if (isZh) "捕获鼠标" else "Capture Mouse",
            ButtonTier.SECONDARY_TOOL
        ) {
            collapseIfNotPinned()
            onPointerCaptureToggleRequested?.invoke()
        }
        setButtonIcon(pointerCaptureBtn, R.drawable.ic_mouse, 12, paddingDp = 3)
        extDisplayBtn = createTierButton(
            if (isZh) "外接屏" else "Ext Display",
            ButtonTier.SECONDARY_TOOL
        ) {
            collapseIfNotPinned()
            onExternalDisplayClickRequested?.invoke()
        }
        setButtonIcon(extDisplayBtn, R.drawable.ic_display_scale, 12, paddingDp = 3)
        secondaryRow.addView(keyModeBtn, marginEndLp(dp(5)))
        secondaryRow.addView(pointerCaptureBtn, marginEndLp(dp(5)))
        secondaryRow.addView(
            createTierButton("1:1", ButtonTier.SECONDARY_TOOL) {
                collapseIfNotPinned()
                onResetZoomRequested?.invoke()
            },
            marginEndLp(dp(5))
        )
        secondaryRow.addView(extDisplayBtn)

        val secondaryRowScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(secondaryRow)
        }

        // Tier 3: Container utility & isolated destructive footer
        val footerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnShell = createTierButton(if (isZh) "终端" else "Shell", ButtonTier.SECONDARY_TOOL) {
            collapseIfNotPinned()
            onSwitchToTerminalRequested?.invoke()
        }
        setButtonIcon(btnShell, R.drawable.ic_terminal, 12, paddingDp = 3)
        val btnMonitor = createTierButton(if (isZh) "监控" else "Monitor", ButtonTier.SECONDARY_TOOL) {
            collapseIfNotPinned()
            onOpenMonitorRequested?.invoke()
        }
        setButtonIcon(btnMonitor, R.drawable.ic_monitor, 12, paddingDp = 3)
        val btnLogs = createTierButton(if (isZh) "诊断" else "Logs", ButtonTier.SECONDARY_TOOL) {
            collapseIfNotPinned()
            onExportDiagnosticsRequested?.invoke()
        }
        setButtonIcon(btnLogs, R.drawable.ic_logs, 12, paddingDp = 3)
        val btnHub = createTierButton(if (isZh) "容器" else "Hub", ButtonTier.SECONDARY_TOOL) {
            setDockExpanded(false)
            val hubCb = onReturnToHubRequested
            if (hubCb != null) {
                hubCb()
            } else {
                onOpenSetupRequested?.invoke()
            }
        }
        setButtonIcon(btnHub, R.drawable.ic_nav_containers, 12, paddingDp = 3)
        val btnStop = createTierButton(if (isZh) "停止" else "Stop", ButtonTier.DANGER) {
            setDockExpanded(false)
            onStopContainerRequested?.invoke()
        }
        setButtonIcon(btnStop, R.drawable.ic_stop_square, 11, paddingDp = 3)

        footerRow.addView(btnShell, marginEndLp(dp(4)))
        footerRow.addView(btnMonitor, marginEndLp(dp(4)))
        footerRow.addView(btnLogs, marginEndLp(dp(6)))
        footerRow.addView(
            View(context),
            LinearLayout.LayoutParams(0, 1, 1f)
        )
        footerRow.addView(btnHub, marginEndLp(dp(4)))
        footerRow.addView(btnStop)

        hudPanel.addView(
            headerRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        hudPanel.addView(
            primaryBarScroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        )
        hudPanel.addView(
            splitRowScroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(7) }
        )
        hudPanel.addView(createHorizontalDivider())
        hudPanel.addView(secondaryRowScroll)
        hudPanel.addView(
            footerRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        )

        dockWrapper.addView(toggleDockBtn)
        dockWrapper.addView(hudPanel)

        val overlayLp = LayoutParams(
            LayoutParams.WRAP_CONTENT,
            LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        )
        addView(dockWrapper, overlayLp)

        // Bottom collapsible quick shortcut bar for touch-only / tablet usage
        shortcutBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(COLOR_DOCK_BG, dp(16).toFloat(), COLOR_BORDER)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            isClickable = true
            isFocusable = false
            visibility = if (shortcutBarVisible) View.VISIBLE else View.GONE
        }
        val barRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        barModeToggleBtn = createChipButton("") { toggleTouchMode() }
        barBtnCtrl = createChipButton("Ctrl") { toggleStickyCtrl() }
        barBtnAlt = createChipButton("Alt") { toggleStickyAlt() }
        barBtnSuper = createIconOnlyButton(
            iconRes = R.drawable.ic_key_super,
            contentDesc = "Super",
            tier = ButtonTier.KEY_COMPACT,
            widthDp = 34,
            heightDp = 30,
            paddingDp = 6
        ) { toggleStickySuper() }

        barRow.addView(barModeToggleBtn, marginEndLp(dp(5)))
        barRow.addView(createChipButton(if (isZh) "右键" else "RMB") { sendMouseClick(InputBridge.BUTTON_SECONDARY) }, marginEndLp(dp(5)))
        barRow.addView(barBtnCtrl, marginEndLp(dp(5)))
        barRow.addView(barBtnAlt, marginEndLp(dp(5)))
        barRow.addView(barBtnSuper, marginEndLp(dp(5)))
        barRow.addView(createChipButton("Esc") { sendTapKey(KeycodeMap.KEY_ESC) }, marginEndLp(dp(5)))
        barRow.addView(createChipButton("Tab") { sendTapKey(KeycodeMap.KEY_TAB) }, marginEndLp(dp(5)))
        barRow.addView(createChipButton("^C") { sendComboKey(KeycodeMap.KEY_LEFTCTRL, KeycodeMap.MOD_CTRL, KeycodeMap.KEY_C) }, marginEndLp(dp(5)))
        barRow.addView(createChipButton("^V") {
            onBeforePasteRequested?.invoke()
            sendComboKey(KeycodeMap.KEY_LEFTCTRL, KeycodeMap.MOD_CTRL, KeycodeMap.KEY_V)
        }, marginEndLp(dp(5)))
        barRow.addView(createChipButton("^Z") { sendComboKey(KeycodeMap.KEY_LEFTCTRL, KeycodeMap.MOD_CTRL, KeycodeMap.KEY_Z) }, marginEndLp(dp(5)))
        barRow.addView(createChipButton("^W") { sendComboKey(KeycodeMap.KEY_LEFTCTRL, KeycodeMap.MOD_CTRL, KeycodeMap.KEY_W) }, marginEndLp(dp(5)))
        barRow.addView(createChipButton("Alt+Tab") { sendComboKey(KeycodeMap.KEY_LEFTALT, KeycodeMap.MOD_ALT, KeycodeMap.KEY_TAB) }, marginEndLp(dp(5)))
        barRow.addView(createChipButton("←") { sendTapKey(KeycodeMap.KEY_LEFT) }, marginEndLp(dp(5)))
        barRow.addView(createChipButton("↓") { sendTapKey(KeycodeMap.KEY_DOWN) }, marginEndLp(dp(5)))
        barRow.addView(createChipButton("↑") { sendTapKey(KeycodeMap.KEY_UP) }, marginEndLp(dp(5)))
        barRow.addView(createChipButton("→") { sendTapKey(KeycodeMap.KEY_RIGHT) }, marginEndLp(dp(5)))
        barRow.addView(createChipButton("Enter") { sendTapKey(KeycodeMap.KEY_ENTER) }, marginEndLp(dp(5)))
        barRow.addView(createChipButton("Del") { sendTapKey(KeycodeMap.KEY_DELETE) }, marginEndLp(dp(5)))
        barRow.addView(createChipButton("F11") { sendTapKey(KeycodeMap.KEY_F11) }, marginEndLp(dp(5)))
        barRow.addView(createChipButton(if (isZh) "键盘" else "IME") { onImeToggleRequested?.invoke() }, marginEndLp(dp(5)))
        barRow.addView(createChipButton("×") { setShortcutBarVisible(false) })

        val barScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(barRow)
        }
        shortcutBar.addView(barScroll)

        val baseBarBottomMargin = dp(10)
        val barLp = LayoutParams(
            LayoutParams.WRAP_CONTENT,
            LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply {
            bottomMargin = baseBarBottomMargin
            marginStart = dp(10)
            marginEnd = dp(10)
        }
        addView(shortcutBar, barLp)
        ViewCompat.setOnApplyWindowInsetsListener(shortcutBar) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val lp = view.layoutParams as? LayoutParams
            val desiredBottom = baseBarBottomMargin + maxOf(bars.bottom, ime.bottom)
            if (lp != null && lp.bottomMargin != desiredBottom) {
                lp.bottomMargin = desiredBottom
                view.layoutParams = lp
            }
            insets
        }
        updateModeToggleUi()
        updateModifierButtonsUi()
    }

    private fun createHorizontalDivider(): View {
        return View(context).apply {
            setBackgroundColor(COLOR_DIVIDER)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1).coerceAtLeast(1)
            ).apply {
                topMargin = dp(7)
                bottomMargin = dp(7)
            }
        }
    }

    private fun createVerticalDivider(): View {
        return View(context).apply {
            setBackgroundColor(COLOR_DIVIDER)
            layoutParams = LinearLayout.LayoutParams(
                dp(1).coerceAtLeast(1),
                LinearLayout.LayoutParams.MATCH_PARENT
            ).apply {
                marginStart = dp(7)
                marginEnd = dp(7)
                topMargin = dp(2)
                bottomMargin = dp(2)
            }
        }
    }

    private fun createTierButton(label: String, tier: ButtonTier, onClick: () -> Unit): TextView {
        val view = TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = false
            when (tier) {
                ButtonTier.PRIMARY_CTA,
                ButtonTier.PRIMARY_MOUSE,
                ButtonTier.PRIMARY_EDIT -> {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    minHeight = dp(34)
                }
                ButtonTier.PRIMARY_DPAD -> {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setPadding(0, 0, 0, 0)
                }
                ButtonTier.KEY_COMPACT -> {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(dp(9), dp(6), dp(9), dp(6))
                    minHeight = dp(32)
                }
                ButtonTier.HEADER_UTILITY -> {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setPadding(dp(9), dp(5), dp(9), dp(5))
                    minHeight = dp(28)
                }
                ButtonTier.SECONDARY_TOOL,
                ButtonTier.DANGER -> {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setPadding(dp(7), dp(5), dp(7), dp(5))
                    minHeight = dp(28)
                }
            }
            setOnClickListener { onClick() }
        }
        styleChipForTier(view, tier, active = false)
        return view
    }

    private fun createRepeatableKeyButton(
        label: String,
        tier: ButtonTier,
        widthDp: Int? = null,
        heightDp: Int? = null,
        onTap: () -> Unit
    ): TextView {
        var touchConsumed = false
        val btn = createTierButton(label, tier) {
            if (touchConsumed) {
                touchConsumed = false
            } else {
                onTap()
            }
        }
        if (widthDp != null && heightDp != null) {
            btn.layoutParams = LinearLayout.LayoutParams(dp(widthDp), dp(heightDp))
            btn.minimumWidth = dp(widthDp)
            btn.minimumHeight = dp(heightDp)
        }
        val repeatRunnable = object : Runnable {
            override fun run() {
                if (!btn.isAttachedToWindow || !btn.isPressed) {
                    activeRepeatRunnables.remove(this)
                    return
                }
                onTap()
                mainHandler.postDelayed(this, REPEAT_INTERVAL_MS)
            }
        }
        btn.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchConsumed = true
                    v.isPressed = true
                    v.background = roundedBg(
                        COLOR_BTN_PRESSED,
                        dp(8).toFloat(),
                        if (tier == ButtonTier.PRIMARY_DPAD) COLOR_DPAD_BORDER else COLOR_BORDER
                    )
                    onTap()
                    activeRepeatRunnables.add(repeatRunnable)
                    mainHandler.removeCallbacks(repeatRunnable)
                    mainHandler.postDelayed(repeatRunnable, REPEAT_INITIAL_DELAY_MS)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.isPressed = false
                    mainHandler.removeCallbacks(repeatRunnable)
                    activeRepeatRunnables.remove(repeatRunnable)
                    styleChipForTier(btn, tier, active = false)
                    v.performClick()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    touchConsumed = false
                    v.isPressed = false
                    mainHandler.removeCallbacks(repeatRunnable)
                    activeRepeatRunnables.remove(repeatRunnable)
                    styleChipForTier(btn, tier, active = false)
                    true
                }
                else -> false
            }
        }
        return btn
    }

    private fun tintedIcon(@DrawableRes resId: Int, sizeDp: Int, color: Int): Drawable? {
        val raw = ContextCompat.getDrawable(context, resId) ?: return null
        val wrapped = DrawableCompat.wrap(raw.mutate())
        DrawableCompat.setTint(wrapped, color)
        val px = dp(sizeDp)
        wrapped.setBounds(0, 0, px, px)
        return wrapped
    }

    private fun setButtonIcon(
        view: TextView,
        @DrawableRes resId: Int,
        sizeDp: Int,
        paddingDp: Int = 4
    ) {
        buttonIconRes[view] = resId to sizeDp
        view.compoundDrawablePadding = dp(paddingDp)
        view.setCompoundDrawables(tintedIcon(resId, sizeDp, view.currentTextColor), null, null, null)
    }

    private fun refreshButtonIconTint(view: TextView) {
        val (resId, sizeDp) = buttonIconRes[view] ?: return
        view.setCompoundDrawables(tintedIcon(resId, sizeDp, view.currentTextColor), null, null, null)
    }

    private fun createIconOnlyButton(
        @DrawableRes iconRes: Int,
        contentDesc: String,
        tier: ButtonTier,
        widthDp: Int,
        heightDp: Int,
        paddingDp: Int,
        onClick: () -> Unit
    ): ImageView {
        return ImageView(context).apply {
            setImageResource(iconRes)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = contentDesc
            val pad = dp(paddingDp)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(dp(widthDp), dp(heightDp))
            isClickable = true
            isFocusable = false
            setOnClickListener { onClick() }
        }.also {
            styleIconButton(it, tier, active = false)
        }
    }

    private fun styleIconButton(view: ImageView, tier: ButtonTier, active: Boolean) {
        if (active) {
            view.setColorFilter(COLOR_TEXT_ACTIVE)
            view.background = roundedBg(COLOR_BTN_ACTIVE, dp(8).toFloat(), COLOR_BTN_ACTIVE)
            return
        }
        when (tier) {
            ButtonTier.HEADER_UTILITY -> {
                view.setColorFilter(COLOR_SECONDARY_TEXT)
                view.background = roundedBg(COLOR_SECONDARY_BG, dp(8).toFloat(), COLOR_SECONDARY_BORDER)
            }
            ButtonTier.KEY_COMPACT -> {
                view.setColorFilter(COLOR_TEXT_IDLE)
                view.background = roundedBg(COLOR_BTN_IDLE, dp(8).toFloat(), COLOR_BORDER)
            }
            else -> {
                view.setColorFilter(COLOR_TEXT_IDLE)
                view.background = roundedBg(COLOR_BTN_IDLE, dp(8).toFloat(), COLOR_BORDER)
            }
        }
    }

    private fun styleChipForTier(view: TextView, tier: ButtonTier, active: Boolean) {
        if (active) {
            view.setTextColor(COLOR_TEXT_ACTIVE)
            view.setTypeface(null, Typeface.BOLD)
            view.background = roundedBg(COLOR_BTN_ACTIVE, dp(8).toFloat(), COLOR_BTN_ACTIVE)
            refreshButtonIconTint(view)
            return
        }
        when (tier) {
            ButtonTier.PRIMARY_CTA -> {
                view.setTextColor(COLOR_TEXT_ACTIVE)
                view.setTypeface(null, Typeface.BOLD)
                view.background = roundedBg(COLOR_CTA_BG, dp(9).toFloat(), COLOR_CTA_BORDER)
            }
            ButtonTier.PRIMARY_MOUSE -> {
                view.setTextColor(COLOR_TEXT_IDLE)
                view.setTypeface(null, Typeface.BOLD)
                view.background = roundedBg(COLOR_MOUSE_BG, dp(9).toFloat(), COLOR_MOUSE_BORDER)
            }
            ButtonTier.PRIMARY_EDIT -> {
                view.setTextColor(COLOR_EDIT_TEXT)
                view.setTypeface(null, Typeface.BOLD)
                view.background = roundedBg(COLOR_EDIT_BG, dp(9).toFloat(), COLOR_EDIT_BORDER)
            }
            ButtonTier.PRIMARY_DPAD -> {
                view.setTextColor(COLOR_TEXT_IDLE)
                view.setTypeface(null, Typeface.BOLD)
                view.background = roundedBg(COLOR_DPAD_BG, dp(8).toFloat(), COLOR_DPAD_BORDER)
            }
            ButtonTier.KEY_COMPACT -> {
                view.setTextColor(COLOR_TEXT_IDLE)
                view.setTypeface(null, Typeface.NORMAL)
                view.background = roundedBg(COLOR_BTN_IDLE, dp(8).toFloat(), COLOR_BORDER)
            }
            ButtonTier.HEADER_UTILITY -> {
                view.setTextColor(COLOR_SECONDARY_TEXT)
                view.setTypeface(null, Typeface.NORMAL)
                view.background = roundedBg(COLOR_SECONDARY_BG, dp(8).toFloat(), COLOR_SECONDARY_BORDER)
            }
            ButtonTier.SECONDARY_TOOL -> {
                view.setTextColor(COLOR_SECONDARY_TEXT)
                view.setTypeface(null, Typeface.NORMAL)
                view.background = roundedBg(COLOR_SECONDARY_BG, dp(7).toFloat(), COLOR_SECONDARY_BORDER)
            }
            ButtonTier.DANGER -> {
                view.setTextColor(COLOR_DANGER_TEXT)
                view.setTypeface(null, Typeface.BOLD)
                view.background = roundedBg(COLOR_DANGER_BG, dp(7).toFloat(), COLOR_DANGER_BORDER)
            }
        }
        refreshButtonIconTint(view)
    }

    private fun createChipButton(label: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(COLOR_TEXT_IDLE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            background = roundedBg(COLOR_BTN_IDLE, dp(8).toFloat(), COLOR_BORDER)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            isClickable = true
            isFocusable = false
            setOnClickListener { onClick() }
        }
    }

    private fun sendMouseClick(buttonMask: Int) {
        val ctrl = displayController ?: return
        ctrl.injectPointer(displayId, 0f, 0f, 0f, 0f, buttonMask, 0f, 0f, isRelative = true)
        ctrl.injectPointer(displayId, 0f, 0f, 0f, 0f, 0, 0f, 0f, isRelative = true)
    }

    private fun emitKey(linuxKeycode: Int, pressed: Boolean, modifiers: Int) {
        displayController?.injectKey(linuxKeycode, pressed, modifiers)
        keyEventListenerForTest?.invoke(linuxKeycode, pressed, modifiers)
    }

    private fun sendTapKey(linuxKeycode: Int) {
        if (displayController == null) return
        val mods = currentStickyMask()
        emitKey(linuxKeycode, true, mods)
        emitKey(linuxKeycode, false, mods)
        if (mods != 0) {
            clearStickyModifiers()
        }
    }

    private fun sendComboKey(modLinuxKey: Int, modMask: Int, keyLinuxCode: Int) {
        if (displayController == null) return
        if (currentStickyMask() != 0) {
            clearStickyModifiers()
        }
        emitKey(modLinuxKey, true, modMask)
        emitKey(keyLinuxCode, true, modMask)
        emitKey(keyLinuxCode, false, modMask)
        emitKey(modLinuxKey, false, 0)
    }

    private fun toggleStickyCtrl() {
        stickyCtrl = !stickyCtrl
        val mods = currentStickyMask()
        displayController?.injectKey(KeycodeMap.KEY_LEFTCTRL, stickyCtrl, mods)
        syncStickyMaskToBridge()
        updateModifierButtonsUi()
    }

    private fun toggleStickyAlt() {
        stickyAlt = !stickyAlt
        val mods = currentStickyMask()
        displayController?.injectKey(KeycodeMap.KEY_LEFTALT, stickyAlt, mods)
        syncStickyMaskToBridge()
        updateModifierButtonsUi()
    }

    private fun toggleStickySuper() {
        stickySuper = !stickySuper
        val mods = currentStickyMask()
        displayController?.injectKey(KeycodeMap.KEY_LEFTMETA, stickySuper, mods)
        syncStickyMaskToBridge()
        updateModifierButtonsUi()
    }

    private fun currentStickyMask(): Int {
        var mask = 0
        if (stickyCtrl) mask = mask or KeycodeMap.MOD_CTRL
        if (stickyAlt) mask = mask or KeycodeMap.MOD_ALT
        if (stickySuper) mask = mask or KeycodeMap.MOD_META
        return mask
    }

    private fun syncStickyMaskToBridge() {
        inputBridge?.stickyModifierMask = currentStickyMask()
    }

    private fun updateModeToggleUi() {
        val isTrackpad = gestureProcessor.touchMode == InputTouchMode.TRACKPAD
        val label = if (isZh) {
            if (isTrackpad) "触控板" else "直触"
        } else {
            if (isTrackpad) "Trackpad" else "Touch"
        }
        modeToggleBtn.text = label
        setButtonIcon(
            modeToggleBtn,
            if (isTrackpad) R.drawable.ic_mouse else R.drawable.ic_touch_app,
            12,
            paddingDp = 3
        )
        styleChipForTier(modeToggleBtn, ButtonTier.HEADER_UTILITY, active = isTrackpad)
        if (::barModeToggleBtn.isInitialized) {
            barModeToggleBtn.text = label
            styleChip(barModeToggleBtn, isTrackpad)
        }
    }

    private fun updateModifierButtonsUi() {
        styleChipForTier(btnCtrl, ButtonTier.KEY_COMPACT, active = stickyCtrl)
        styleChipForTier(btnAlt, ButtonTier.KEY_COMPACT, active = stickyAlt)
        styleIconButton(btnSuper, ButtonTier.KEY_COMPACT, active = stickySuper)
        if (::barBtnCtrl.isInitialized) styleChip(barBtnCtrl, stickyCtrl)
        if (::barBtnAlt.isInitialized) styleChip(barBtnAlt, stickyAlt)
        if (::barBtnSuper.isInitialized) styleIconButton(barBtnSuper, ButtonTier.KEY_COMPACT, active = stickySuper)
    }

    private fun styleChip(view: TextView, active: Boolean) {
        view.setTextColor(if (active) COLOR_TEXT_ACTIVE else COLOR_TEXT_IDLE)
        view.background = roundedBg(
            if (active) COLOR_BTN_ACTIVE else COLOR_BTN_IDLE,
            dp(8).toFloat(),
            if (active) COLOR_BTN_ACTIVE else COLOR_BORDER
        )
    }

    private fun roundedBg(fillColor: Int, radiusPx: Float, strokeColor: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
        }
    }

    private fun marginEndLp(endPx: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginEnd = endPx
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
}
