package io.github.wkbin.pocketlx.extdisplay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.github.wkbin.pocketlx.R
import io.github.wkbin.pocketlx.display.DesktopSurfaceController
import io.github.wkbin.pocketlx.input.InputBridge
import io.github.wkbin.pocketlx.input.InputTouchMode
import io.github.wkbin.pocketlx.input.KeycodeMap
import io.github.wkbin.pocketlx.input.TrackpadGestureProcessor
import io.github.wkbin.pocketlx.settings.PocketLxSettings
import kotlin.math.abs

/**
 * Dedicated full-screen OLED-friendly Touchpad + Mouse Buttons + Shortcut Keyboard deck
 * displayed on the primary screen while an external DP Alt Mode monitor runs the Linux desktop.
 */
class ExternalTouchpadDeckView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    companion object {
        private const val COLOR_BG_ROOT = 0xFF0A0D12.toInt()
        private const val COLOR_BG_DIM = 0xFF000000.toInt()
        private const val COLOR_SURFACE = 0xFF111620.toInt()
        private const val COLOR_SURFACE_BORDER = 0xFF222C3E.toInt()
        private const val COLOR_EDGE_RAIL = 0x3338BDF8.toInt()
        private const val COLOR_BTN_IDLE = 0xFF1A2232.toInt()
        private const val COLOR_BTN_PRESSED = 0xFF2A3952.toInt()
        private const val COLOR_BTN_BORDER = 0xFF2B374E.toInt()
        private const val COLOR_BTN_ACTIVE = 0xFF0284C7.toInt()
        private const val COLOR_CTA_BG = 0xFF1D4ED8.toInt()
        private const val COLOR_CTA_BORDER = 0xFF3B82F6.toInt()
        private const val COLOR_TEXT_PRIMARY = 0xFFECF2FA.toInt()
        private const val COLOR_TEXT_SECONDARY = 0xFF94A3B8.toInt()
        private const val COLOR_TEXT_DIM = 0xFF475569.toInt()
        private const val COLOR_STATUS_GREEN = 0xFF3FB950.toInt()

        private const val EDGE_SCROLL_WIDTH_DP = 28
        private const val EDGE_SCROLL_SCALE = 1.6f
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var displayController: DesktopSurfaceController? = null
    private var inputBridge: InputBridge? = null
    private var displayId: Int = DesktopSurfaceController.PRIMARY_DISPLAY_ID

    internal var keyEventListenerForTest: ((linuxKeycode: Int, pressed: Boolean, modifiers: Int) -> Unit)? = null

    var onImeToggleRequested: (() -> Unit)? = null
    var onBeforePasteRequested: (() -> Unit)? = null
    var onSwitchToMirrorRequested: (() -> Unit)? = null
    var onOpenMenuRequested: (() -> Unit)? = null
    var onDimModeChanged: ((Boolean) -> Unit)? = null

    private var stickyCtrl = false
    private var stickyAlt = false
    private var stickySuper = false
    private var dimmed = false
    private var heldPhysicalButtons = 0

    // Right-edge scroll state
    private var edgeScrollActive = false
    private var edgeScrollPointerId = -1
    private var edgeScrollLastY = 0f

    private lateinit var contentRoot: LinearLayout
    private lateinit var topBar: LinearLayout
    private lateinit var statusDot: View
    private lateinit var tvDisplayInfo: TextView
    private lateinit var btnMirror: TextView
    private lateinit var btnDim: TextView
    private lateinit var btnMenu: TextView
    private lateinit var touchpadSurface: FrameLayout
    private lateinit var edgeScrollRail: View
    private lateinit var tvTouchpadHint: TextView
    private lateinit var mouseButtonsRow: LinearLayout
    private lateinit var shortcutBarScroll: HorizontalScrollView
    private lateinit var btnCtrl: TextView
    private lateinit var btnAlt: TextView
    private lateinit var btnSuper: ImageView
    private lateinit var wakeDimPill: TextView

    private val isZh: Boolean
        get() = PocketLxSettings.isChineseLocale(context)

    private val gestureListener = object : TrackpadGestureProcessor.TrackpadActionListener {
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
                buttons = heldPhysicalButtons,
                vscroll = vscroll,
                hscroll = hscroll,
                isRelative = true
            )
        }

        override fun onViewportTransform(scale: Float, panX: Float, panY: Float) = Unit
    }

    val gestureProcessor = TrackpadGestureProcessor(gestureListener).apply {
        touchMode = InputTouchMode.TRACKPAD
    }

    private val longPressChecker = Runnable {
        gestureProcessor.checkLongPress(SystemClock.uptimeMillis())
    }

    init {
        setBackgroundColor(COLOR_BG_ROOT)
        isClickable = false
        isFocusable = false
        buildUi()
        applyInsetHandling()
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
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
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            performClick()
        }
        return true
    }

    fun bind(
        controller: DesktopSurfaceController,
        bridge: InputBridge?,
        targetDisplayId: Int
    ) {
        displayController = controller
        inputBridge = bridge
        displayId = targetDisplayId
        syncStickyMaskToBridge()
    }

    fun setSurfaceSize(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            gestureProcessor.surfaceWidth = width.toFloat()
            gestureProcessor.surfaceHeight = height.toFloat()
        }
    }

    fun updateDisplayInfo(summary: String) {
        if (::tvDisplayInfo.isInitialized) {
            tvDisplayInfo.text = summary
        }
    }

    fun isDimmed(): Boolean = dimmed

    fun setDimmed(dim: Boolean) {
        if (dimmed == dim) return
        dimmed = dim
        applyDimUi()
        onDimModeChanged?.invoke(dimmed)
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

    fun releaseHeldButtons() {
        if (heldPhysicalButtons != 0) {
            heldPhysicalButtons = 0
            gestureProcessor.externalButtonsMask = 0
            displayController?.injectPointer(displayId, 0f, 0f, 0f, 0f, 0, 0f, 0f, isRelative = true)
        }
    }

    override fun onDetachedFromWindow() {
        mainHandler.removeCallbacks(longPressChecker)
        releaseHeldButtons()
        super.onDetachedFromWindow()
    }

    private fun applyInsetHandling() {
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val padH = dp(12)
            val padTop = dp(10) + bars.top
            val padBottom = dp(10) + maxOf(bars.bottom, ime.bottom)
            contentRoot.setPadding(padH + bars.left, padTop, padH + bars.right, padBottom)
            insets
        }
    }

    private fun buildUi() {
        contentRoot = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

        // 1. Top status & quick mode bar
        topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(COLOR_SURFACE, dp(14).toFloat(), COLOR_SURFACE_BORDER)
            setPadding(dp(12), dp(8), dp(10), dp(8))
        }

        statusDot = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(COLOR_STATUS_GREEN)
            }
        }
        tvDisplayInfo = TextView(context).apply {
            text = if (isZh) "外接显示器 · 触控板模式" else "External Display · Touchpad"
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }

        btnMirror = createActionChip(if (isZh) "镜像" else "Mirror") {
            onSwitchToMirrorRequested?.invoke()
        }
        btnDim = createActionChip(if (isZh) "暗屏省电" else "Dim") {
            setDimmed(!dimmed)
        }
        btnMenu = createActionChip(if (isZh) "控制" else "Menu") {
            onOpenMenuRequested?.invoke()
        }
        setChipIcon(btnMenu, R.drawable.ic_menu_bars, 12)

        topBar.addView(statusDot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) })
        topBar.addView(tvDisplayInfo, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        })
        topBar.addView(btnMirror, marginEndLp(dp(6)))
        topBar.addView(btnDim, marginEndLp(dp(6)))
        topBar.addView(btnMenu)

        // 2. Center precision touchpad surface + right-edge scroll zone
        touchpadSurface = object : FrameLayout(context) {
            override fun performClick(): Boolean {
                super.performClick()
                return true
            }

            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                super.onSizeChanged(w, h, oldw, oldh)
                if (w > 0 && h > 0) {
                    gestureProcessor.viewWidth = w.toFloat()
                    gestureProcessor.viewHeight = h.toFloat()
                }
            }

            override fun onTouchEvent(event: MotionEvent): Boolean {
                return handleTouchpadTouch(this, event)
            }
        }.apply {
            background = roundedBg(COLOR_SURFACE, dp(22).toFloat(), COLOR_SURFACE_BORDER)
            isClickable = true
            isFocusable = false
        }

        tvTouchpadHint = TextView(context).apply {
            text = if (isZh) {
                "单指移动 / 点击 · 双指右键 / 滚动\n长按拖拽 · 右侧边缘上下滑动滚轮"
            } else {
                "1-finger move / click · 2-finger right-click / scroll\nHold to drag · Slide right edge to scroll"
            }
            setTextColor(COLOR_TEXT_DIM)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            gravity = Gravity.CENTER
            setLineSpacing(dp(4).toFloat(), 1f)
            isClickable = false
            isFocusable = false
        }

        edgeScrollRail = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(6).toFloat()
                setColor(COLOR_EDGE_RAIL)
            }
            isClickable = false
            isFocusable = false
        }

        touchpadSurface.addView(
            tvTouchpadHint,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )
        touchpadSurface.addView(
            edgeScrollRail,
            LayoutParams(dp(4), LayoutParams.MATCH_PARENT, Gravity.END or Gravity.CENTER_VERTICAL).apply {
                marginEnd = dp(10)
                topMargin = dp(28)
                bottomMargin = dp(28)
            }
        )

        // 3. Ergonomic hardware-style mouse buttons row (press-and-hold drag supported)
        mouseButtonsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val btnLeft = createHoldMouseButton(
            label = if (isZh) "左键" else "Left",
            buttonBit = InputBridge.BUTTON_PRIMARY
        )
        val btnMiddle = createHoldMouseButton(
            label = if (isZh) "中键" else "Mid",
            buttonBit = InputBridge.BUTTON_TERTIARY
        )
        val btnRight = createHoldMouseButton(
            label = if (isZh) "右键" else "Right",
            buttonBit = InputBridge.BUTTON_SECONDARY
        )

        mouseButtonsRow.addView(
            btnLeft,
            LinearLayout.LayoutParams(0, dp(52), 1.3f).apply { marginEnd = dp(8) }
        )
        mouseButtonsRow.addView(
            btnMiddle,
            LinearLayout.LayoutParams(0, dp(52), 0.7f).apply { marginEnd = dp(8) }
        )
        mouseButtonsRow.addView(
            btnRight,
            LinearLayout.LayoutParams(0, dp(52), 1.3f)
        )

        // 4. Bottom keyboard & shortcut bar
        shortcutBarScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            background = roundedBg(COLOR_SURFACE, dp(16).toFloat(), COLOR_SURFACE_BORDER)
            setPadding(dp(8), dp(7), dp(8), dp(7))
        }
        val barRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val btnKeyboard = createShortcutChip(if (isZh) "键盘" else "Keyboard", primary = true) {
            onImeToggleRequested?.invoke()
        }
        setChipIcon(btnKeyboard, R.drawable.ic_keyboard, 14)

        btnCtrl = createShortcutChip("Ctrl") { toggleStickyCtrl() }
        btnAlt = createShortcutChip("Alt") { toggleStickyAlt() }
        btnSuper = ImageView(context).apply {
            setImageResource(R.drawable.ic_key_super)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Super"
            val p = dp(7)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(36))
            isClickable = true
            isFocusable = false
            setOnClickListener { toggleStickySuper() }
        }

        barRow.addView(btnKeyboard, marginEndLp(dp(6)))
        barRow.addView(btnCtrl, marginEndLp(dp(5)))
        barRow.addView(btnAlt, marginEndLp(dp(5)))
        barRow.addView(btnSuper, marginEndLp(dp(6)))
        barRow.addView(createShortcutChip("Esc") { sendTapKey(KeycodeMap.KEY_ESC) }, marginEndLp(dp(5)))
        barRow.addView(createShortcutChip("Tab") { sendTapKey(KeycodeMap.KEY_TAB) }, marginEndLp(dp(5)))
        barRow.addView(createShortcutChip("Alt+Tab") {
            sendComboKey(KeycodeMap.KEY_LEFTALT, KeycodeMap.MOD_ALT, KeycodeMap.KEY_TAB)
        }, marginEndLp(dp(5)))
        barRow.addView(createShortcutChip("Super+D") {
            sendComboKey(KeycodeMap.KEY_LEFTMETA, KeycodeMap.MOD_META, KeycodeMap.KEY_D)
        }, marginEndLp(dp(5)))
        barRow.addView(createShortcutChip("^C") {
            sendComboKey(KeycodeMap.KEY_LEFTCTRL, KeycodeMap.MOD_CTRL, KeycodeMap.KEY_C)
        }, marginEndLp(dp(5)))
        barRow.addView(createShortcutChip("^V") {
            onBeforePasteRequested?.invoke()
            sendComboKey(KeycodeMap.KEY_LEFTCTRL, KeycodeMap.MOD_CTRL, KeycodeMap.KEY_V)
        }, marginEndLp(dp(5)))
        barRow.addView(createShortcutChip("^Z") {
            sendComboKey(KeycodeMap.KEY_LEFTCTRL, KeycodeMap.MOD_CTRL, KeycodeMap.KEY_Z)
        }, marginEndLp(dp(5)))
        barRow.addView(createShortcutChip("←") { sendTapKey(KeycodeMap.KEY_LEFT) }, marginEndLp(dp(5)))
        barRow.addView(createShortcutChip("↓") { sendTapKey(KeycodeMap.KEY_DOWN) }, marginEndLp(dp(5)))
        barRow.addView(createShortcutChip("↑") { sendTapKey(KeycodeMap.KEY_UP) }, marginEndLp(dp(5)))
        barRow.addView(createShortcutChip("→") { sendTapKey(KeycodeMap.KEY_RIGHT) }, marginEndLp(dp(5)))
        barRow.addView(createShortcutChip("Enter") { sendTapKey(KeycodeMap.KEY_ENTER) }, marginEndLp(dp(5)))
        barRow.addView(createShortcutChip("Del") { sendTapKey(KeycodeMap.KEY_DELETE) })
        shortcutBarScroll.addView(barRow)

        contentRoot.addView(
            topBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        contentRoot.addView(
            touchpadSurface,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply {
                topMargin = dp(10)
                bottomMargin = dp(10)
            }
        )
        contentRoot.addView(
            mouseButtonsRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        )
        contentRoot.addView(
            shortcutBarScroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        addView(
            contentRoot,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )

        // Subtle wake pill displayed when OLED dim mode hides deck chrome
        wakeDimPill = TextView(context).apply {
            text = if (isZh) "轻触退出暗屏模式" else "Tap to exit Dim Mode"
            setTextColor(0x8894A3B8.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            background = roundedBg(0xFF0A0D12.toInt(), dp(18).toFloat(), 0x44334155)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            visibility = View.GONE
            isClickable = true
            isFocusable = false
            setOnClickListener { setDimmed(false) }
        }
        addView(
            wakeDimPill,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dp(28)
            }
        )

        updateModifierButtonsUi()
    }

    private fun handleTouchpadTouch(view: FrameLayout, event: MotionEvent): Boolean {
        // Never swallow hardware mouse / stylus / physical touchpad events.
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

        val actionMasked = event.actionMasked
        val edgeWidthPx = dp(EDGE_SCROLL_WIDTH_DP).toFloat()

        // Right-edge 1-finger vertical scroll zone
        if (actionMasked == MotionEvent.ACTION_DOWN &&
            event.pointerCount == 1 &&
            view.width > edgeWidthPx * 2 &&
            event.x >= view.width - edgeWidthPx
        ) {
            edgeScrollActive = true
            edgeScrollPointerId = event.getPointerId(0)
            edgeScrollLastY = event.y
            mainHandler.removeCallbacks(longPressChecker)
            return true
        }
        if (edgeScrollActive) {
            when (actionMasked) {
                MotionEvent.ACTION_POINTER_DOWN -> {
                    // Promote to normal multi-finger gesture if second finger arrives
                    edgeScrollActive = false
                    edgeScrollPointerId = -1
                }
                MotionEvent.ACTION_MOVE -> {
                    val idx = event.findPointerIndex(edgeScrollPointerId)
                    if (idx >= 0) {
                        val y = event.getY(idx)
                        val dy = y - edgeScrollLastY
                        edgeScrollLastY = y
                        if (abs(dy) > 0.25f) {
                            val sign = if (inputBridge?.naturalScroll == true) -1f else 1f
                            displayController?.injectPointer(
                                displayId = displayId,
                                x = 0f,
                                y = 0f,
                                dx = 0f,
                                dy = 0f,
                                buttons = heldPhysicalButtons,
                                vscroll = sign * dy * EDGE_SCROLL_SCALE,
                                hscroll = 0f,
                                isRelative = true
                            )
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    edgeScrollActive = false
                    edgeScrollPointerId = -1
                    if (actionMasked == MotionEvent.ACTION_UP) {
                        view.performClick()
                    }
                    return true
                }
            }
        }

        val action = when (actionMasked) {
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
        if (action == TrackpadGestureProcessor.GestureAction.DOWN) {
            mainHandler.postDelayed(longPressChecker, 390L)
        } else if (action == TrackpadGestureProcessor.GestureAction.UP) {
            view.performClick()
        }
        return true
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createHoldMouseButton(label: String, buttonBit: Int): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = roundedBg(COLOR_BTN_IDLE, dp(14).toFloat(), COLOR_BTN_BORDER)
            isClickable = true
            isFocusable = false
            setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        heldPhysicalButtons = heldPhysicalButtons or buttonBit
                        gestureProcessor.externalButtonsMask = heldPhysicalButtons
                        v.background = roundedBg(COLOR_BTN_PRESSED, dp(14).toFloat(), COLOR_CTA_BORDER)
                        displayController?.injectPointer(
                            displayId, 0f, 0f, 0f, 0f, heldPhysicalButtons, 0f, 0f, isRelative = true
                        )
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        heldPhysicalButtons = heldPhysicalButtons and buttonBit.inv()
                        gestureProcessor.externalButtonsMask = heldPhysicalButtons
                        v.background = roundedBg(COLOR_BTN_IDLE, dp(14).toFloat(), COLOR_BTN_BORDER)
                        displayController?.injectPointer(
                            displayId, 0f, 0f, 0f, 0f, heldPhysicalButtons, 0f, 0f, isRelative = true
                        )
                        if (event.actionMasked == MotionEvent.ACTION_UP) {
                            v.performClick()
                        }
                        true
                    }
                    else -> false
                }
            }
        }
    }

    private fun applyDimUi() {
        setBackgroundColor(if (dimmed) COLOR_BG_DIM else COLOR_BG_ROOT)
        topBar.visibility = if (dimmed) View.INVISIBLE else View.VISIBLE
        mouseButtonsRow.visibility = if (dimmed) View.INVISIBLE else View.VISIBLE
        shortcutBarScroll.visibility = if (dimmed) View.INVISIBLE else View.VISIBLE
        touchpadSurface.background = if (dimmed) {
            roundedBg(COLOR_BG_DIM, dp(22).toFloat(), 0x1A1E293B)
        } else {
            roundedBg(COLOR_SURFACE, dp(22).toFloat(), COLOR_SURFACE_BORDER)
        }
        tvTouchpadHint.alpha = if (dimmed) 0.12f else 1.0f
        edgeScrollRail.alpha = if (dimmed) 0.1f else 1.0f
        wakeDimPill.visibility = if (dimmed) View.VISIBLE else View.GONE
        btnDim.text = if (isZh) {
            if (dimmed) "退出暗屏" else "暗屏省电"
        } else {
            if (dimmed) "Wake" else "Dim"
        }
    }

    private fun createActionChip(label: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            gravity = Gravity.CENTER
            background = roundedBg(COLOR_BTN_IDLE, dp(10).toFloat(), COLOR_BTN_BORDER)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            isClickable = true
            isFocusable = false
            setOnClickListener { onClick() }
        }
    }

    private fun createShortcutChip(
        label: String,
        primary: Boolean = false,
        onClick: () -> Unit
    ): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(if (primary) 0xFFFFFFFF.toInt() else COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = if (primary) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            gravity = Gravity.CENTER
            background = roundedBg(
                if (primary) COLOR_CTA_BG else COLOR_BTN_IDLE,
                dp(10).toFloat(),
                if (primary) COLOR_CTA_BORDER else COLOR_BTN_BORDER
            )
            setPadding(dp(12), dp(7), dp(12), dp(7))
            minHeight = dp(36)
            isClickable = true
            isFocusable = false
            setOnClickListener { onClick() }
        }
    }

    private fun setChipIcon(view: TextView, @DrawableRes resId: Int, sizeDp: Int) {
        val raw: Drawable = ContextCompat.getDrawable(context, resId) ?: return
        val wrapped = DrawableCompat.wrap(raw.mutate())
        DrawableCompat.setTint(wrapped, view.currentTextColor)
        val px = dp(sizeDp)
        wrapped.setBounds(0, 0, px, px)
        view.compoundDrawablePadding = dp(4)
        view.setCompoundDrawables(wrapped, null, null, null)
    }

    private fun emitKey(linuxKeycode: Int, pressed: Boolean, modifiers: Int) {
        displayController?.injectKey(linuxKeycode, pressed, modifiers)
        keyEventListenerForTest?.invoke(linuxKeycode, pressed, modifiers)
    }

    private fun sendTapKey(linuxKeycode: Int) {
        val mods = currentStickyMask()
        emitKey(linuxKeycode, true, mods)
        emitKey(linuxKeycode, false, mods)
        if (mods != 0) {
            clearStickyModifiers()
        }
    }

    private fun sendComboKey(modLinuxKey: Int, modMask: Int, keyLinuxCode: Int) {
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
        emitKey(KeycodeMap.KEY_LEFTCTRL, stickyCtrl, mods)
        syncStickyMaskToBridge()
        updateModifierButtonsUi()
    }

    private fun toggleStickyAlt() {
        stickyAlt = !stickyAlt
        val mods = currentStickyMask()
        emitKey(KeycodeMap.KEY_LEFTALT, stickyAlt, mods)
        syncStickyMaskToBridge()
        updateModifierButtonsUi()
    }

    private fun toggleStickySuper() {
        stickySuper = !stickySuper
        val mods = currentStickyMask()
        emitKey(KeycodeMap.KEY_LEFTMETA, stickySuper, mods)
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

    private fun updateModifierButtonsUi() {
        styleModChip(btnCtrl, stickyCtrl)
        styleModChip(btnAlt, stickyAlt)
        btnSuper.setColorFilter(if (stickySuper) 0xFFFFFFFF.toInt() else COLOR_TEXT_PRIMARY)
        btnSuper.background = roundedBg(
            if (stickySuper) COLOR_BTN_ACTIVE else COLOR_BTN_IDLE,
            dp(10).toFloat(),
            if (stickySuper) COLOR_BTN_ACTIVE else COLOR_BTN_BORDER
        )
    }

    private fun styleModChip(view: TextView, active: Boolean) {
        view.setTextColor(if (active) 0xFFFFFFFF.toInt() else COLOR_TEXT_PRIMARY)
        view.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        view.background = roundedBg(
            if (active) COLOR_BTN_ACTIVE else COLOR_BTN_IDLE,
            dp(10).toFloat(),
            if (active) COLOR_BTN_ACTIVE else COLOR_BTN_BORDER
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
        ).apply { marginEnd = endPx }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
}
