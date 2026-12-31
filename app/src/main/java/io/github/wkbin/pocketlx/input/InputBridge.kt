package io.github.wkbin.pocketlx.input

import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import io.github.wkbin.pocketlx.display.DesktopSurfaceController
import io.github.wkbin.pocketlx.settings.CapsLockRemap

/**
 * Explicit keyboard routing modes for physical keyboards attached to Android.
 */
enum class KeyRoutingMode {
    /**
     * Default mode: intercepts Ctrl/Alt/Meta shortcut combos and non-printable control/navigation
     * keys as raw Linux evdev scancodes while letting printable keys (and Backspace/Enter during
     * active IME composition) pass through Android IME (`LxImeInputView` / `InputConnection`).
     */
    IME_MODE,

    /**
     * Direct mode (terminal/gaming): forwards every mapped physical key down/up event directly as
     * raw Linux evdev scancodes without IME interception.
     */
    RAW_DIRECT_MODE
}

/**
 * Bridges physical keyboard, hardware mouse (`PointerCapture` + uncaptured generic motion/hover),
 * and stylus events to the native Wayland compositor via [DesktopSurfaceController].
 */
class InputBridge private constructor(
    private val sink: InputSink,
    @Volatile private var targetDisplayId: Int = DesktopSurfaceController.PRIMARY_DISPLAY_ID
) {
    interface InputSink {
        fun injectPointer(
            displayId: Int,
            x: Float,
            y: Float,
            dx: Float,
            dy: Float,
            buttons: Int,
            vscroll: Float,
            hscroll: Float,
            isRelative: Boolean
        )

        fun injectKey(linuxKeycode: Int, pressed: Boolean, modifiers: Int)
    }

    private class DesktopControllerSink(
        private val controller: DesktopSurfaceController
    ) : InputSink {
        override fun injectPointer(
            displayId: Int,
            x: Float,
            y: Float,
            dx: Float,
            dy: Float,
            buttons: Int,
            vscroll: Float,
            hscroll: Float,
            isRelative: Boolean
        ) {
            controller.injectPointer(displayId, x, y, dx, dy, buttons, vscroll, hscroll, isRelative)
        }

        override fun injectKey(linuxKeycode: Int, pressed: Boolean, modifiers: Int) {
            controller.injectKey(linuxKeycode, pressed, modifiers)
        }
    }

    constructor(
        displayController: DesktopSurfaceController,
        displayId: Int = DesktopSurfaceController.PRIMARY_DISPLAY_ID
    ) : this(DesktopControllerSink(displayController), displayId)

    companion object {
        private const val TAG = "PocketLX_Input"

        // Linux pointer button bitmask expected by WaylandCompositor::injectPointer
        const val BUTTON_PRIMARY = 1 shl 0
        const val BUTTON_SECONDARY = 1 shl 1
        const val BUTTON_TERTIARY = 1 shl 2
        const val BUTTON_BACK = 1 shl 3
        const val BUTTON_FORWARD = 1 shl 4

        const val WHEEL_SCROLL_SCALE = 15f

        /**
         * Maps an Android [MotionEvent.getButtonState] bitmask to PocketLX's Linux button bitmask.
         */
        fun mapButtonState(androidButtonState: Int): Int {
            var mask = 0
            if ((androidButtonState and MotionEvent.BUTTON_PRIMARY) != 0) mask = mask or BUTTON_PRIMARY
            if ((androidButtonState and MotionEvent.BUTTON_SECONDARY) != 0) mask = mask or BUTTON_SECONDARY
            if ((androidButtonState and MotionEvent.BUTTON_TERTIARY) != 0) mask = mask or BUTTON_TERTIARY
            if ((androidButtonState and MotionEvent.BUTTON_BACK) != 0) mask = mask or BUTTON_BACK
            if ((androidButtonState and MotionEvent.BUTTON_FORWARD) != 0) mask = mask or BUTTON_FORWARD
            return mask
        }

        /**
         * Creates an [InputBridge] backed by a custom [InputSink] (primarily for JVM unit tests).
         */
        fun withSink(
            sink: InputSink,
            displayId: Int = DesktopSurfaceController.PRIMARY_DISPLAY_ID
        ): InputBridge = InputBridge(sink, displayId)

        data class PeripheralStatus(
            val hasPhysicalKeyboard: Boolean,
            val hasPhysicalMouse: Boolean
        )

        /**
         * Scans currently connected non-virtual hardware input devices.
         */
        fun detectPeripherals(): PeripheralStatus {
            var hasKeyboard = false
            var hasMouse = false
            for (id in InputDevice.getDeviceIds()) {
                if (id <= 0) continue
                val dev = InputDevice.getDevice(id) ?: continue
                if (dev.isVirtual) continue
                val sources = dev.sources
                if ((sources and InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD &&
                    dev.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC
                ) {
                    hasKeyboard = true
                }
                if ((sources and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
                    (sources and InputDevice.SOURCE_MOUSE_RELATIVE) == InputDevice.SOURCE_MOUSE_RELATIVE
                ) {
                    hasMouse = true
                }
            }
            return PeripheralStatus(hasPhysicalKeyboard = hasKeyboard, hasPhysicalMouse = hasMouse)
        }
    }

    @Volatile
    var keyRoutingMode: KeyRoutingMode = KeyRoutingMode.IME_MODE
        set(value) {
            if (field != value) {
                releaseAllPressedKeys()
                field = value
            }
        }

    @Volatile
    var autoPointerCapture: Boolean = true

    @Volatile
    var pointerSpeed: Float = 1.0f

    @Volatile
    var naturalScroll: Boolean = false

    @Volatile
    var physicalBackAsEsc: Boolean = true

    @Volatile
    var capsLockRemap: CapsLockRemap = CapsLockRemap.NONE

    /**
     * Callback returning `true` when the active `InputConnection` has a composing region
     * (e.g. Pinyin candidates in progress), so `DEL`/`ENTER` go to the IME instead of evdev.
     */
    @Volatile
    var isComposingProvider: () -> Boolean = { false }

    /**
     * Callback returning `true` when `LxImeInputView` currently owns focus.
     * Defaults to `true` to preserve existing IME-mode routing contracts in tests.
     */
    @Volatile
    var isImeFocusedProvider: () -> Boolean = { true }

    /**
     * Callback returning `true` when any desktop SurfaceView currently holds PointerCapture.
     */
    @Volatile
    var isPointerCapturedProvider: () -> Boolean = { false }

    /**
     * Invoked when host PointerCapture state changes.
     */
    @Volatile
    var onPointerCaptureChanged: ((Boolean) -> Unit)? = null

    /**
     * Invoked when the user presses the release chord (`Ctrl+Alt+G`) while captured.
     */
    @Volatile
    var onReleasePointerCaptureRequested: (() -> Unit)? = null

    /**
     * Additional modifier bitmask from virtual sticky keys (`Ctrl`/`Alt`/`Super`).
     */
    @Volatile
    var stickyModifierMask: Int = 0

    /**
     * Optional callback invoked after a non-modifier key consumes sticky modifiers.
     */
    @Volatile
    var onConsumeStickyModifiers: (() -> Unit)? = null

    private val keyStateLock = Any()
    private val interceptedDownKeys = mutableSetOf<Int>()
    private val pressedEvdevKeys = linkedMapOf<Int, Int>()
    private var heldPhysicalModMask: Int = 0
    private var lastMouseButtons: Int = 0
    private var lastTouchpadAbsX: Float? = null
    private var lastTouchpadAbsY: Float? = null

    @Volatile
    private var logicalWidth: Int = 0

    @Volatile
    private var logicalHeight: Int = 0

    fun setDisplayId(displayId: Int) {
        targetDisplayId = displayId
    }

    fun setLogicalSize(width: Int, height: Int) {
        logicalWidth = if (width > 0) width else 0
        logicalHeight = if (height > 0) height else 0
    }

    fun getDisplayId(): Int = targetDisplayId

    /**
     * Configures [surfaceView] for physical mouse `PointerCapture` and attaches
     * [View.OnCapturedPointerListener] + uncaptured generic motion / hover listeners.
     */
    fun attachToSurfaceView(surfaceView: SurfaceView) {
        surfaceView.isFocusable = true
        surfaceView.isFocusableInTouchMode = true

        surfaceView.setOnCapturedPointerListener { view, event ->
            handleCapturedPointerEvent(view, event)
        }

        surfaceView.setOnGenericMotionListener { view, event ->
            onGenericMotionEvent(view, event)
        }

        surfaceView.setOnHoverListener { view, event ->
            onHoverEvent(view, event)
        }
    }

    /**
     * Detaches listeners and releases pointer capture if held by [surfaceView].
     */
    fun detachFromSurfaceView(surfaceView: SurfaceView) {
        releaseAllPressedKeys()
        if (surfaceView.hasPointerCapture()) {
            surfaceView.releasePointerCapture()
        }
        surfaceView.setOnCapturedPointerListener(null)
        surfaceView.setOnGenericMotionListener(null)
        surfaceView.setOnHoverListener(null)
    }

    /**
     * Releases every currently held Linux evdev key (`pressed = false`) tracked across both
     * [KeyRoutingMode.IME_MODE] and [KeyRoutingMode.RAW_DIRECT_MODE]. Should be called on
     * focus loss, activity pause, tab switch, or routing mode switches so keys never stick.
     */
    fun releaseAllPressedKeys() {
        val keysToRelease: List<Int>
        synchronized(keyStateLock) {
            interceptedDownKeys.clear()
            heldPhysicalModMask = 0
            if (pressedEvdevKeys.isEmpty()) return
            val nonMod = ArrayList<Int>(pressedEvdevKeys.size)
            val mods = ArrayList<Int>(4)
            for (linuxCode in pressedEvdevKeys.keys) {
                if (linuxModifierBit(linuxCode) != 0 || isLinuxLockKey(linuxCode)) {
                    mods.add(linuxCode)
                } else {
                    nonMod.add(linuxCode)
                }
            }
            keysToRelease = nonMod + mods
            pressedEvdevKeys.clear()
        }

        val remaining = keysToRelease.toMutableSet()
        val sticky = stickyModifierMask
        for (linuxCode in keysToRelease) {
            remaining.remove(linuxCode)
            var modMask = sticky
            for (other in remaining) {
                modMask = modMask or linuxModifierBit(other)
            }
            sink.injectKey(linuxCode, false, modMask)
        }
    }

    /**
     * Ensures [surfaceView] is focusable, focuses it, and requests `PointerCapture` (API 26+).
     */
    fun requestPointerCapture(surfaceView: SurfaceView): Boolean {
        surfaceView.isFocusable = true
        surfaceView.isFocusableInTouchMode = true
        if (!surfaceView.hasFocus()) {
            surfaceView.requestFocus()
        }
        surfaceView.requestPointerCapture()
        Log.d(TAG, "Requested PointerCapture on SurfaceView (hasFocus=${surfaceView.hasFocus()})")
        return surfaceView.hasFocus()
    }

    fun releasePointerCapture(surfaceView: SurfaceView) {
        if (surfaceView.hasPointerCapture()) {
            surfaceView.releasePointerCapture()
        }
    }

    /**
     * Handles host PointerCapture changes and guarantees held mouse buttons are released on exit.
     */
    fun onHostPointerCaptureChanged(hasCapture: Boolean) {
        if (!hasCapture && lastMouseButtons != 0) {
            lastMouseButtons = 0
            sink.injectPointer(
                displayId = targetDisplayId,
                x = 0f,
                y = 0f,
                dx = 0f,
                dy = 0f,
                buttons = 0,
                vscroll = 0f,
                hscroll = 0f,
                isRelative = true
            )
        }
        onPointerCaptureChanged?.invoke(hasCapture)
    }

    /**
     * Call on primary pointer click on the desktop [surfaceView] to engage `PointerCapture`
     * automatically when the click originates from a hardware mouse.
     */
    fun maybeCaptureOnHardwareMouseClick(surfaceView: SurfaceView, event: MotionEvent): Boolean {
        if (autoPointerCapture && isHardwareMouseEvent(event) && !surfaceView.hasPointerCapture()) {
            if (event.actionMasked == MotionEvent.ACTION_DOWN ||
                event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS
            ) {
                requestPointerCapture(surfaceView)
                return true
            }
        }
        return false
    }

    /**
     * Handles touch-channel events originating from a hardware mouse, stylus, or touchpad.
     * Optionally engages `PointerCapture` and always forwards the absolute event immediately
     * so the initial click or drag is never dropped.
     */
    fun handleMouseTouchEvent(view: View, event: MotionEvent): Boolean {
        if (!isMouseOrStylusEvent(event)) return false
        val action = event.actionMasked
        if (autoPointerCapture &&
            view is SurfaceView &&
            isHardwareMouseEvent(event) &&
            !view.hasPointerCapture() &&
            (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_BUTTON_PRESS)
        ) {
            requestPointerCapture(view)
        }
        val (absX, absY) = mapViewCoordsToSurface(view, event.x, event.y)
        val buttons = when (action) {
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> 0
            MotionEvent.ACTION_DOWN -> {
                val mapped = mapButtonState(event.buttonState)
                if (mapped != 0) mapped else BUTTON_PRIMARY
            }
            else -> mapButtonState(event.buttonState)
        }
        lastMouseButtons = buttons
        sink.injectPointer(
            displayId = targetDisplayId,
            x = absX,
            y = absY,
            dx = 0f,
            dy = 0f,
            buttons = buttons,
            vscroll = 0f,
            hscroll = 0f,
            isRelative = false
        )
        return true
    }

    /**
     * Handles `View.OnCapturedPointerListener` events (`SOURCE_MOUSE_RELATIVE` & captured touchpad).
     */
    fun handleCapturedPointerEvent(view: View, event: MotionEvent): Boolean {
        val action = event.actionMasked
        val buttons = mapButtonState(event.buttonState)
        val speed = pointerSpeed.coerceIn(0.5f, 2.5f)
        val vSign = if (naturalScroll) 1f else -1f

        var dx = 0f
        var dy = 0f
        var vscroll = 0f
        var hscroll = 0f

        when {
            event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE) -> {
                if (action == MotionEvent.ACTION_SCROLL) {
                    vscroll = vSign * event.getAxisValue(MotionEvent.AXIS_VSCROLL) * WHEEL_SCROLL_SCALE
                    hscroll = -vSign * event.getAxisValue(MotionEvent.AXIS_HSCROLL) * WHEEL_SCROLL_SCALE
                } else if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_HOVER_MOVE) {
                    var sumX = 0f
                    var sumY = 0f
                    val hist = event.historySize
                    for (h in 0 until hist) {
                        sumX += event.getHistoricalX(h)
                        sumY += event.getHistoricalY(h)
                    }
                    sumX += event.x
                    sumY += event.y
                    dx = sumX * speed
                    dy = sumY * speed
                }
            }
            event.isFromSource(InputDevice.SOURCE_TOUCHPAD) -> {
                if (action == MotionEvent.ACTION_DOWN) {
                    lastTouchpadAbsX = event.x
                    lastTouchpadAbsY = event.y
                } else if (action == MotionEvent.ACTION_MOVE) {
                    val prevX = lastTouchpadAbsX ?: event.x
                    val prevY = lastTouchpadAbsY ?: event.y
                    dx = (event.x - prevX) * speed
                    dy = (event.y - prevY) * speed
                    lastTouchpadAbsX = event.x
                    lastTouchpadAbsY = event.y
                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    lastTouchpadAbsX = null
                    lastTouchpadAbsY = null
                }
                if (action == MotionEvent.ACTION_SCROLL) {
                    vscroll = vSign * event.getAxisValue(MotionEvent.AXIS_VSCROLL) * WHEEL_SCROLL_SCALE
                    hscroll = -vSign * event.getAxisValue(MotionEvent.AXIS_HSCROLL) * WHEEL_SCROLL_SCALE
                }
            }
            else -> {
                if (action == MotionEvent.ACTION_SCROLL) {
                    vscroll = vSign * event.getAxisValue(MotionEvent.AXIS_VSCROLL) * WHEEL_SCROLL_SCALE
                    hscroll = -vSign * event.getAxisValue(MotionEvent.AXIS_HSCROLL) * WHEEL_SCROLL_SCALE
                } else {
                    dx = event.x * speed
                    dy = event.y * speed
                }
            }
        }

        // Pressing Esc or losing capture isn't done here; forward relative pointer & wheel state.
        if (dx != 0f || dy != 0f || vscroll != 0f || hscroll != 0f ||
            action == MotionEvent.ACTION_BUTTON_PRESS ||
            action == MotionEvent.ACTION_BUTTON_RELEASE ||
            action == MotionEvent.ACTION_DOWN ||
            action == MotionEvent.ACTION_UP
        ) {
            lastMouseButtons = buttons
            sink.injectPointer(
                displayId = targetDisplayId,
                x = 0f,
                y = 0f,
                dx = dx,
                dy = dy,
                buttons = buttons,
                vscroll = vscroll,
                hscroll = hscroll,
                isRelative = true
            )
            return true
        }
        return view.hasPointerCapture()
    }

    /**
     * Handles uncaptured mouse/stylus generic motion (`ACTION_SCROLL`, `ACTION_HOVER_MOVE`,
     * `ACTION_BUTTON_PRESS`, `ACTION_BUTTON_RELEASE`) using absolute coordinates.
     */
    fun onGenericMotionEvent(view: View, event: MotionEvent): Boolean {
        val isMouseOrStylus = isMouseOrStylusEvent(event)
        if (!isMouseOrStylus) return false

        val action = event.actionMasked
        if (action == MotionEvent.ACTION_SCROLL ||
            action == MotionEvent.ACTION_HOVER_MOVE ||
            action == MotionEvent.ACTION_BUTTON_PRESS ||
            action == MotionEvent.ACTION_BUTTON_RELEASE ||
            action == MotionEvent.ACTION_MOVE
        ) {
            val (absX, absY) = mapViewCoordsToSurface(view, event.x, event.y)
            val buttons = mapButtonState(event.buttonState)
            val vSign = if (naturalScroll) 1f else -1f
            val vscroll = if (action == MotionEvent.ACTION_SCROLL) {
                vSign * event.getAxisValue(MotionEvent.AXIS_VSCROLL) * WHEEL_SCROLL_SCALE
            } else {
                0f
            }
            val hscroll = if (action == MotionEvent.ACTION_SCROLL) {
                -vSign * event.getAxisValue(MotionEvent.AXIS_HSCROLL) * WHEEL_SCROLL_SCALE
            } else {
                0f
            }
            lastMouseButtons = buttons
            sink.injectPointer(
                displayId = targetDisplayId,
                x = absX,
                y = absY,
                dx = 0f,
                dy = 0f,
                buttons = buttons,
                vscroll = vscroll,
                hscroll = hscroll,
                isRelative = false
            )
            return true
        }
        return false
    }

    /**
     * Handles uncaptured stylus/mouse hover (`ACTION_HOVER_ENTER`, `ACTION_HOVER_MOVE`,
     * `ACTION_HOVER_EXIT`) with absolute coordinates.
     */
    fun onHoverEvent(view: View, event: MotionEvent): Boolean {
        if (!isMouseOrStylusEvent(event)) return false
        return when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER,
            MotionEvent.ACTION_HOVER_MOVE,
            MotionEvent.ACTION_HOVER_EXIT -> {
                val (absX, absY) = mapViewCoordsToSurface(view, event.x, event.y)
                val buttons = mapButtonState(event.buttonState)
                sink.injectPointer(
                    displayId = targetDisplayId,
                    x = absX,
                    y = absY,
                    dx = 0f,
                    dy = 0f,
                    buttons = buttons,
                    vscroll = 0f,
                    hscroll = 0f,
                    isRelative = false
                )
                true
            }
            else -> false
        }
    }

    /**
     * Routes a physical or virtual [KeyEvent] according to [keyRoutingMode].
     * Returns `true` if consumed and injected as Linux evdev; `false` if the caller should pass
     * it to Android IME (`super.dispatchKeyEvent`).
     */
    fun handleKeyEvent(event: KeyEvent): Boolean {
        if (KeycodeMap.isAndroidSystemKey(event.keyCode)) {
            return false
        }
        val action = event.action
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) {
            return false
        }
        val pressed = (action == KeyEvent.ACTION_DOWN)
        val keyCode = event.keyCode

        // Swallow mouse-synthesized BACK (e.g. right-click / side button) so Android never pops Back dialog.
        if (keyCode == KeyEvent.KEYCODE_BACK && event.isFromSource(InputDevice.SOURCE_MOUSE)) {
            return true
        }

        // Physical keyboard BACK key optionally maps to Esc.
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (!physicalBackAsEsc || !isPhysicalKeyboardEvent(event)) {
                return false
            }
            val mods = currentEffectiveModifiers(event, KeycodeMap.KEY_ESC, pressed)
            if (pressed) {
                synchronized(keyStateLock) { interceptedDownKeys.add(keyCode) }
            } else {
                synchronized(keyStateLock) { interceptedDownKeys.remove(keyCode) }
            }
            injectTrackedKey(KeycodeMap.KEY_ESC, pressed, mods)
            if (!pressed) consumeStickyIfNeeded()
            return true
        }

        // Resolve CapsLock remap before modifier mask calculation.
        var linuxCode = KeycodeMap.toLinuxKeycode(keyCode)
        var remappedCaps = false
        if (keyCode == KeyEvent.KEYCODE_CAPS_LOCK && capsLockRemap != CapsLockRemap.NONE) {
            remappedCaps = true
            linuxCode = when (capsLockRemap) {
                CapsLockRemap.SUPER -> KeycodeMap.KEY_LEFTMETA
                CapsLockRemap.CTRL -> KeycodeMap.KEY_LEFTCTRL
                CapsLockRemap.ESC -> KeycodeMap.KEY_ESC
                CapsLockRemap.NONE -> KeycodeMap.KEY_CAPSLOCK
            }
        }

        // Ignore repeated ACTION_DOWN events for modifier and lock keys so holding Alt/Super/Ctrl
        // does not spam key presses into Wayland/KDE.
        if (pressed && event.repeatCount > 0 && (linuxModifierBit(linuxCode) != 0 || isLinuxLockKey(linuxCode))) {
            return true
        }

        val effectiveModifiers = currentEffectiveModifiers(event, linuxCode, pressed)

        // Release chord for PointerCapture: Ctrl+Alt+G
        if (pressed &&
            keyCode == KeyEvent.KEYCODE_G &&
            (effectiveModifiers and (KeycodeMap.MOD_CTRL or KeycodeMap.MOD_ALT)) ==
            (KeycodeMap.MOD_CTRL or KeycodeMap.MOD_ALT) &&
            isPointerCapturedProvider()
        ) {
            releaseAllPressedKeys()
            onReleasePointerCaptureRequested?.invoke()
            return true
        }

        if (keyRoutingMode == KeyRoutingMode.RAW_DIRECT_MODE) {
            if (linuxCode == KeycodeMap.KEY_RESERVED) return false
            injectTrackedKey(linuxCode, pressed, effectiveModifiers)
            if (!pressed && linuxModifierBit(linuxCode) == 0 && !isLinuxLockKey(linuxCode)) {
                consumeStickyIfNeeded()
            }
            return true
        }

        // IME_MODE:
        // If matching DOWN was intercepted, intercept UP as well so Wayland never gets stuck keys.
        val wasInterceptedDown = if (!pressed) {
            synchronized(keyStateLock) { interceptedDownKeys.remove(keyCode) }
        } else {
            false
        }
        if (wasInterceptedDown) {
            if (linuxCode != KeycodeMap.KEY_RESERVED) {
                injectTrackedKey(linuxCode, false, effectiveModifiers)
                if (linuxModifierBit(linuxCode) == 0 && !isLinuxLockKey(linuxCode)) {
                    consumeStickyIfNeeded()
                }
            }
            return true
        }

        if (remappedCaps) {
            if (pressed) {
                synchronized(keyStateLock) { interceptedDownKeys.add(keyCode) }
            }
            injectTrackedKey(linuxCode, pressed, effectiveModifiers)
            return true
        }

        // Shift key: sync Shift state to Linux for Shift+Click / Shift+Navigation, while letting
        // Android IME also observe Shift (e.g. Shift CN/EN toggle or uppercase letters).
        if (keyCode == KeyEvent.KEYCODE_SHIFT_LEFT || keyCode == KeyEvent.KEYCODE_SHIFT_RIGHT) {
            val hasComboMod = (effectiveModifiers and
                (KeycodeMap.MOD_CTRL or KeycodeMap.MOD_ALT or KeycodeMap.MOD_META)) != 0
            if (linuxCode != KeycodeMap.KEY_RESERVED) {
                injectTrackedKey(linuxCode, pressed, effectiveModifiers)
            }
            return hasComboMod
        }

        // Always intercept Ctrl / Alt / Meta / Search keys themselves & any combo with Ctrl / Alt / Meta.
        val hasShortcutModifier = (effectiveModifiers and
            (KeycodeMap.MOD_CTRL or KeycodeMap.MOD_ALT or KeycodeMap.MOD_META)) != 0
        val isCtrlAltMetaKey = keyCode == KeyEvent.KEYCODE_CTRL_LEFT ||
            keyCode == KeyEvent.KEYCODE_CTRL_RIGHT ||
            keyCode == KeyEvent.KEYCODE_ALT_LEFT ||
            keyCode == KeyEvent.KEYCODE_ALT_RIGHT ||
            keyCode == KeyEvent.KEYCODE_META_LEFT ||
            keyCode == KeyEvent.KEYCODE_META_RIGHT ||
            keyCode == KeyEvent.KEYCODE_SEARCH

        if (hasShortcutModifier || isCtrlAltMetaKey) {
            if (linuxCode == KeycodeMap.KEY_RESERVED) return false
            if (pressed) {
                synchronized(keyStateLock) { interceptedDownKeys.add(keyCode) }
            }
            injectTrackedKey(linuxCode, pressed, effectiveModifiers)
            return true
        }

        // Non-printable control / navigation / function keys always go as raw evdev.
        if (KeycodeMap.isModifierOrNavigationKey(keyCode)) {
            if (linuxCode == KeycodeMap.KEY_RESERVED) return false
            if (pressed) {
                synchronized(keyStateLock) { interceptedDownKeys.add(keyCode) }
            }
            injectTrackedKey(linuxCode, pressed, effectiveModifiers)
            return true
        }

        // Backspace & Enter: pass to IME while composing, otherwise send raw evdev.
        if (keyCode == KeyEvent.KEYCODE_DEL ||
            keyCode == KeyEvent.KEYCODE_ENTER ||
            keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
        ) {
            if (isComposingProvider()) {
                return false
            }
            if (linuxCode == KeycodeMap.KEY_RESERVED) return false
            if (pressed) {
                synchronized(keyStateLock) { interceptedDownKeys.add(keyCode) }
            }
            injectTrackedKey(linuxCode, pressed, effectiveModifiers)
            return true
        }

        // When the hidden IME view is not focused, handle printable physical keys directly here
        // so pressedEvdevKeys tracks them and prevents stuck keys on focus loss.
        if (!isImeFocusedProvider() && linuxCode != KeycodeMap.KEY_RESERVED) {
            if (pressed) {
                synchronized(keyStateLock) { interceptedDownKeys.add(keyCode) }
            }
            injectTrackedKey(linuxCode, pressed, effectiveModifiers)
            if (!pressed && linuxModifierBit(linuxCode) == 0 && !isLinuxLockKey(linuxCode)) {
                consumeStickyIfNeeded()
            }
            return true
        }

        // Printable keys in IME_MODE pass through to LxImeInputView / InputConnection.
        return false
    }

    private fun currentEffectiveModifiers(event: KeyEvent, linuxCode: Int, pressed: Boolean): Int {
        val modBit = linuxModifierBit(linuxCode)
        val trackedPhysical: Int
        synchronized(keyStateLock) {
            if (modBit != 0 && modBit != KeycodeMap.MOD_CAPS) {
                if (pressed) {
                    heldPhysicalModMask = heldPhysicalModMask or modBit
                } else {
                    val otherHeldSameBit = pressedEvdevKeys.keys.any { k ->
                        k != linuxCode && linuxModifierBit(k) == modBit
                    }
                    if (!otherHeldSameBit) {
                        heldPhysicalModMask = heldPhysicalModMask and modBit.inv()
                    }
                }
            }
            trackedPhysical = heldPhysicalModMask
        }
        val rawMeta = KeycodeMap.buildModifierMask(event)
        val cleared = if (!pressed && modBit != 0 && modBit != KeycodeMap.MOD_CAPS) {
            val otherHeldSameBit = synchronized(keyStateLock) {
                pressedEvdevKeys.keys.any { k -> k != linuxCode && linuxModifierBit(k) == modBit }
            }
            if (!otherHeldSameBit) modBit else 0
        } else {
            0
        }
        return ((rawMeta or trackedPhysical) and cleared.inv()) or stickyModifierMask
    }

    private fun isPhysicalKeyboardEvent(event: KeyEvent): Boolean =
        event.deviceId > 0 && event.isFromSource(InputDevice.SOURCE_KEYBOARD)

    private fun injectTrackedKey(linuxCode: Int, pressed: Boolean, modifiers: Int) {
        synchronized(keyStateLock) {
            if (pressed) {
                pressedEvdevKeys[linuxCode] = modifiers
            } else {
                pressedEvdevKeys.remove(linuxCode)
            }
        }
        sink.injectKey(linuxCode, pressed, modifiers)
    }

    private fun linuxModifierBit(linuxCode: Int): Int = when (linuxCode) {
        KeycodeMap.KEY_LEFTSHIFT, KeycodeMap.KEY_RIGHTSHIFT -> KeycodeMap.MOD_SHIFT
        KeycodeMap.KEY_LEFTCTRL, KeycodeMap.KEY_RIGHTCTRL -> KeycodeMap.MOD_CTRL
        KeycodeMap.KEY_LEFTALT, KeycodeMap.KEY_RIGHTALT -> KeycodeMap.MOD_ALT
        KeycodeMap.KEY_LEFTMETA, KeycodeMap.KEY_RIGHTMETA -> KeycodeMap.MOD_META
        KeycodeMap.KEY_CAPSLOCK -> KeycodeMap.MOD_CAPS
        else -> 0
    }

    private fun isLinuxLockKey(linuxCode: Int): Boolean =
        linuxCode == KeycodeMap.KEY_CAPSLOCK ||
            linuxCode == KeycodeMap.KEY_NUMLOCK ||
            linuxCode == KeycodeMap.KEY_SCROLLLOCK

    private fun consumeStickyIfNeeded() {
        if (stickyModifierMask != 0) {
            onConsumeStickyModifiers?.invoke()
        }
    }

    private fun isHardwareMouseEvent(event: MotionEvent): Boolean {
        if (event.isFromSource(InputDevice.SOURCE_MOUSE) ||
            event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)
        ) {
            return true
        }
        return event.pointerCount > 0 && event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE
    }

    private fun isMouseOrStylusEvent(event: MotionEvent): Boolean {
        if (isHardwareMouseEvent(event) ||
            event.isFromSource(InputDevice.SOURCE_STYLUS) ||
            event.isFromSource(InputDevice.SOURCE_TOUCHPAD)
        ) {
            return true
        }
        if (event.pointerCount > 0) {
            val tool = event.getToolType(0)
            return tool == MotionEvent.TOOL_TYPE_MOUSE ||
                tool == MotionEvent.TOOL_TYPE_STYLUS ||
                tool == MotionEvent.TOOL_TYPE_ERASER
        }
        return false
    }

    private fun mapViewCoordsToSurface(view: View, x: Float, y: Float): Pair<Float, Float> {
        val vw = view.width
        val vh = view.height
        val lw = logicalWidth
        val lh = logicalHeight
        if (vw > 0 && vh > 0) {
            if (lw > 0 && lh > 0) {
                return (x * lw.toFloat() / vw.toFloat()) to (y * lh.toFloat() / vh.toFloat())
            }
            if (view is SurfaceView) {
                val frame = view.holder.surfaceFrame
                if (frame != null && frame.width() > 0 && frame.height() > 0) {
                    val sx = x * frame.width().toFloat() / vw.toFloat()
                    val sy = y * frame.height().toFloat() / vh.toFloat()
                    return sx to sy
                }
            }
        }
        return x to y
    }
}
