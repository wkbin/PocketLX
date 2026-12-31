package io.github.wkbin.pocketlx.input

import android.content.Context
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.test.core.app.ApplicationProvider
import io.github.wkbin.pocketlx.settings.CapsLockRemap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InputBridgeRoutingTest {

    private class RecordingSink : InputBridge.InputSink {
        data class KeyCall(val keycode: Int, val pressed: Boolean, val modifiers: Int)
        data class PointerCall(
            val displayId: Int,
            val x: Float,
            val y: Float,
            val dx: Float,
            val dy: Float,
            val buttons: Int,
            val vscroll: Float,
            val hscroll: Float,
            val isRelative: Boolean
        )
        val keys = mutableListOf<KeyCall>()
        val pointers = mutableListOf<PointerCall>()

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
            pointers.add(PointerCall(displayId, x, y, dx, dy, buttons, vscroll, hscroll, isRelative))
        }

        override fun injectKey(linuxKeycode: Int, pressed: Boolean, modifiers: Int) {
            keys.add(KeyCall(linuxKeycode, pressed, modifiers))
        }
    }

    private fun keyEvent(
        action: Int,
        keyCode: Int,
        metaState: Int = 0,
        deviceId: Int = 0,
        source: Int = InputDevice.SOURCE_KEYBOARD
    ): KeyEvent {
        return KeyEvent(0L, 0L, action, keyCode, 0, metaState, deviceId, 0, 0, source)
    }

    @Test
    fun imeModeInterceptsCombosAndControlKeysButLetsPrintableAndComposingDelEnterPass() {
        val sink = RecordingSink()
        val bridge = InputBridge.withSink(sink)
        bridge.keyRoutingMode = KeyRoutingMode.IME_MODE
        var composing = false
        bridge.isComposingProvider = { composing }

        // Printable 'A' passes to IME when no Ctrl/Alt/Meta is held
        assertFalse(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        assertFalse(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)))
        assertTrue(sink.keys.isEmpty())

        // Ctrl+C shortcut combo is intercepted as evdev
        assertTrue(
            bridge.handleKeyEvent(
                keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON)
            )
        )
        assertTrue(
            bridge.handleKeyEvent(
                keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON)
            )
        )
        assertEquals(
            listOf(
                RecordingSink.KeyCall(KeycodeMap.KEY_C, true, KeycodeMap.MOD_CTRL),
                RecordingSink.KeyCall(KeycodeMap.KEY_C, false, KeycodeMap.MOD_CTRL)
            ),
            sink.keys
        )

        // Esc, Tab, F1 are intercepted as evdev
        sink.keys.clear()
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE)))
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB)))
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_F1)))
        assertEquals(
            listOf(KeycodeMap.KEY_ESC, KeycodeMap.KEY_TAB, KeycodeMap.KEY_F1),
            sink.keys.map { it.keycode }
        )

        // DEL / ENTER forwarded as evdev only when isComposing == false
        sink.keys.clear()
        composing = true
        assertFalse(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL)))
        assertFalse(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
        assertTrue(sink.keys.isEmpty())

        composing = false
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL)))
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL)))
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)))
        assertEquals(
            listOf(
                KeycodeMap.KEY_BACKSPACE,
                KeycodeMap.KEY_BACKSPACE,
                KeycodeMap.KEY_ENTER,
                KeycodeMap.KEY_ENTER
            ),
            sink.keys.map { it.keycode }
        )
    }

    @Test
    fun rawDirectModeForwardsAllMappedKeysIncludingPrintableAndComposing() {
        val sink = RecordingSink()
        val bridge = InputBridge.withSink(sink)
        bridge.keyRoutingMode = KeyRoutingMode.RAW_DIRECT_MODE
        bridge.isComposingProvider = { true }

        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)))
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL)))
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))

        assertEquals(
            listOf(
                RecordingSink.KeyCall(KeycodeMap.KEY_A, true, 0),
                RecordingSink.KeyCall(KeycodeMap.KEY_A, false, 0),
                RecordingSink.KeyCall(KeycodeMap.KEY_BACKSPACE, true, 0),
                RecordingSink.KeyCall(KeycodeMap.KEY_ENTER, true, 0)
            ),
            sink.keys
        )
    }

    @Test
    fun switchingModeMidKeypressAndReleaseAllPressedKeysReleasesHeldKeys() {
        val sink = RecordingSink()
        val bridge = InputBridge.withSink(sink)
        bridge.keyRoutingMode = KeyRoutingMode.RAW_DIRECT_MODE

        // Hold Ctrl + Shift + A in RAW_DIRECT_MODE
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CTRL_LEFT)))
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT)))
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        sink.keys.clear()

        // Switching RAW_DIRECT_MODE -> IME_MODE mid-keypress must release all held keys
        bridge.keyRoutingMode = KeyRoutingMode.IME_MODE
        val releases = sink.keys.filter { !it.pressed }
        assertEquals(3, releases.size)
        assertEquals(
            setOf(KeycodeMap.KEY_A, KeycodeMap.KEY_LEFTSHIFT, KeycodeMap.KEY_LEFTCTRL),
            releases.map { it.keycode }.toSet()
        )
        // Non-modifier KEY_A must be released before modifier keys
        assertEquals(KeycodeMap.KEY_A, releases.first().keycode)
        assertTrue(sink.keys.none { it.pressed })

        // Hold Tab + Alt in IME_MODE, then call releaseAllPressedKeys()
        sink.keys.clear()
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ALT_LEFT)))
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB)))
        sink.keys.clear()

        bridge.releaseAllPressedKeys()
        assertEquals(
            listOf(
                RecordingSink.KeyCall(KeycodeMap.KEY_TAB, false, KeycodeMap.MOD_ALT),
                RecordingSink.KeyCall(KeycodeMap.KEY_LEFTALT, false, 0)
            ),
            sink.keys
        )

        // Calling releaseAllPressedKeys() again is a no-op
        sink.keys.clear()
        bridge.releaseAllPressedKeys()
        assertTrue(sink.keys.isEmpty())
    }

    @Test
    fun neverInterceptsAndroidVolumeOrSystemKeysInAnyMode() {
        val sink = RecordingSink()
        val bridge = InputBridge.withSink(sink)
        val systemKeys = listOf(
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_VOLUME_MUTE,
            KeyEvent.KEYCODE_POWER
        )

        // IME_MODE
        bridge.keyRoutingMode = KeyRoutingMode.IME_MODE
        for (key in systemKeys) {
            assertFalse(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, key)))
            assertFalse(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_UP, key)))
        }
        // IME_MODE with Ctrl meta and sticky Ctrl
        bridge.stickyModifierMask = KeycodeMap.MOD_CTRL
        for (key in systemKeys) {
            assertFalse(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, key, KeyEvent.META_CTRL_ON)))
            assertFalse(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_UP, key, KeyEvent.META_CTRL_ON)))
        }
        // RAW_DIRECT_MODE
        bridge.stickyModifierMask = 0
        bridge.keyRoutingMode = KeyRoutingMode.RAW_DIRECT_MODE
        for (key in systemKeys) {
            assertFalse(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, key)))
            assertFalse(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_UP, key)))
        }
        assertTrue(sink.keys.isEmpty())
    }

    @Test
    fun swallowsMouseBackAndMapsPhysicalKeyboardBackToEsc() {
        val sink = RecordingSink()
        val bridge = InputBridge.withSink(sink)

        // Mouse-synthesized BACK is swallowed silently
        assertTrue(
            bridge.handleKeyEvent(
                keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, deviceId = 5, source = InputDevice.SOURCE_MOUSE)
            )
        )
        assertTrue(sink.keys.isEmpty())

        // Virtual BACK (deviceId <= 0) passes through
        assertFalse(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, deviceId = 0)))
        assertTrue(sink.keys.isEmpty())

        // Physical keyboard BACK maps to Esc when enabled
        bridge.physicalBackAsEsc = true
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, deviceId = 7)))
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, deviceId = 7)))
        assertEquals(
            listOf(
                RecordingSink.KeyCall(KeycodeMap.KEY_ESC, true, 0),
                RecordingSink.KeyCall(KeycodeMap.KEY_ESC, false, 0)
            ),
            sink.keys
        )

        // Disabled -> passes through
        sink.keys.clear()
        bridge.physicalBackAsEsc = false
        assertFalse(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, deviceId = 7)))
        assertTrue(sink.keys.isEmpty())
    }

    @Test
    fun capsLockRemapAndSearchMetaAndTrackedPhysicalModWork() {
        val sink = RecordingSink()
        val bridge = InputBridge.withSink(sink)

        // CapsLock -> Super + D without Android metaState
        bridge.capsLockRemap = CapsLockRemap.SUPER
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CAPS_LOCK, deviceId = 4)))
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_D, metaState = 0, deviceId = 4)))
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_D, metaState = 0, deviceId = 4)))
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_CAPS_LOCK, deviceId = 4)))
        assertEquals(
            listOf(
                RecordingSink.KeyCall(KeycodeMap.KEY_LEFTMETA, true, KeycodeMap.MOD_META),
                RecordingSink.KeyCall(KeycodeMap.KEY_D, true, KeycodeMap.MOD_META),
                RecordingSink.KeyCall(KeycodeMap.KEY_D, false, KeycodeMap.MOD_META),
                RecordingSink.KeyCall(KeycodeMap.KEY_LEFTMETA, false, 0)
            ),
            sink.keys
        )

        // CapsLock -> CTRL & ESC
        sink.keys.clear()
        bridge.capsLockRemap = CapsLockRemap.CTRL
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CAPS_LOCK, deviceId = 4)))
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_CAPS_LOCK, deviceId = 4)))
        assertEquals(KeycodeMap.KEY_LEFTCTRL, sink.keys.first().keycode)
        assertEquals(KeycodeMap.MOD_CTRL, sink.keys.first().modifiers)

        sink.keys.clear()
        bridge.capsLockRemap = CapsLockRemap.ESC
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CAPS_LOCK, deviceId = 4)))
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_CAPS_LOCK, deviceId = 4)))
        assertEquals(KeycodeMap.KEY_ESC, sink.keys.first().keycode)
        assertEquals(0, sink.keys.first().modifiers)

        // KEYCODE_SEARCH acts as Meta modifier
        sink.keys.clear()
        bridge.capsLockRemap = CapsLockRemap.NONE
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SEARCH, deviceId = 4)))
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_L, metaState = 0, deviceId = 4)))
        assertEquals(KeycodeMap.KEY_LEFTMETA, sink.keys[0].keycode)
        assertEquals(KeycodeMap.MOD_META, sink.keys[1].modifiers)
        bridge.releaseAllPressedKeys()
    }

    @Test
    fun ctrlAltGReleasesPointerCaptureOnlyWhenCaptured() {
        val sink = RecordingSink()
        val bridge = InputBridge.withSink(sink)
        var captured = false
        var releaseCount = 0
        bridge.isPointerCapturedProvider = { captured }
        bridge.onReleasePointerCaptureRequested = { releaseCount++ }

        val comboMeta = KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_G, comboMeta)))
        assertEquals(0, releaseCount)
        assertEquals(KeycodeMap.KEY_G, sink.keys.last().keycode)

        sink.keys.clear()
        captured = true
        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_G, comboMeta)))
        assertEquals(1, releaseCount)
        assertTrue(sink.keys.none { it.pressed })
    }

    @Test
    fun capturedMouseBatchesHistoricalDeltasAppliesSpeedNaturalScrollAndReleasesButtons() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val view = View(ctx)
        val sink = RecordingSink()
        val bridge = InputBridge.withSink(sink)
        bridge.pointerSpeed = 1.5f
        bridge.naturalScroll = false

        val move = MotionEvent.obtain(0L, 10L, MotionEvent.ACTION_MOVE, 6f, 4f, 0)
        move.source = InputDevice.SOURCE_MOUSE_RELATIVE
        move.addBatch(20L, 4f, 6f, 1f, 1f, 0)
        assertTrue(bridge.handleCapturedPointerEvent(view, move))
        move.recycle()
        assertEquals(1, sink.pointers.size)
        assertEquals(15f, sink.pointers[0].dx, 0.01f)
        assertEquals(15f, sink.pointers[0].dy, 0.01f)
        assertTrue(sink.pointers[0].isRelative)

        // ACTION_SCROLL must not leak event x/y into dx/dy
        sink.pointers.clear()
        val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            x = 99f
            y = 77f
            setAxisValue(MotionEvent.AXIS_VSCROLL, 1f)
            setAxisValue(MotionEvent.AXIS_HSCROLL, 0.5f)
        })
        val scroll = MotionEvent.obtain(0L, 30L, MotionEvent.ACTION_SCROLL, 1, props, coords, 0, 0, 1f, 1f, 1, 0, InputDevice.SOURCE_MOUSE_RELATIVE, 0)
        assertTrue(bridge.handleCapturedPointerEvent(view, scroll))
        assertEquals(0f, sink.pointers[0].dx, 0.001f)
        assertEquals(0f, sink.pointers[0].dy, 0.001f)
        assertEquals(-InputBridge.WHEEL_SCROLL_SCALE, sink.pointers[0].vscroll, 0.01f)
        assertEquals(InputBridge.WHEEL_SCROLL_SCALE * 0.5f, sink.pointers[0].hscroll, 0.01f)

        // Natural scroll reverses scroll signs
        sink.pointers.clear()
        bridge.naturalScroll = true
        assertTrue(bridge.handleCapturedPointerEvent(view, scroll))
        scroll.recycle()
        assertEquals(InputBridge.WHEEL_SCROLL_SCALE, sink.pointers[0].vscroll, 0.01f)
        assertEquals(-InputBridge.WHEEL_SCROLL_SCALE * 0.5f, sink.pointers[0].hscroll, 0.01f)

        // Hold button and drop capture -> button release injected
        sink.pointers.clear()
        val down = MotionEvent.obtain(0L, 40L, MotionEvent.ACTION_BUTTON_PRESS, 1, props, arrayOf(MotionEvent.PointerCoords()), 0, MotionEvent.BUTTON_PRIMARY, 1f, 1f, 1, 0, InputDevice.SOURCE_MOUSE_RELATIVE, 0)
        bridge.handleCapturedPointerEvent(view, down)
        down.recycle()
        sink.pointers.clear()
        bridge.onHostPointerCaptureChanged(false)
        assertEquals(1, sink.pointers.size)
        assertEquals(0, sink.pointers[0].buttons)
    }

    @Test
    fun unfocusedImeTracksPrintablePhysicalKeysAndReleasesOnFocusLoss() {
        val sink = RecordingSink()
        val bridge = InputBridge.withSink(sink)
        bridge.isImeFocusedProvider = { false }

        assertTrue(bridge.handleKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, deviceId = 3)))
        assertEquals(listOf(RecordingSink.KeyCall(KeycodeMap.KEY_A, true, 0)), sink.keys)

        sink.keys.clear()
        bridge.releaseAllPressedKeys()
        assertEquals(listOf(RecordingSink.KeyCall(KeycodeMap.KEY_A, false, 0)), sink.keys)
    }

    @Test
    fun ignoresRepeatedModifierDownAndButtonClickResidualCoords() {
        val sink = RecordingSink()
        val bridge = InputBridge.withSink(sink)

        // Repeated ACTION_DOWN on Alt, Meta, and remapped CapsLock must be swallowed without re-injecting
        assertTrue(bridge.handleKeyEvent(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ALT_LEFT, 0, 0, 4, 0, 0, InputDevice.SOURCE_KEYBOARD)))
        assertTrue(bridge.handleKeyEvent(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ALT_LEFT, 1, KeyEvent.META_ALT_ON, 4, 0, 0, InputDevice.SOURCE_KEYBOARD)))
        assertTrue(bridge.handleKeyEvent(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_META_LEFT, 0, 0, 4, 0, 0, InputDevice.SOURCE_KEYBOARD)))
        assertTrue(bridge.handleKeyEvent(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_META_LEFT, 2, KeyEvent.META_META_ON, 4, 0, 0, InputDevice.SOURCE_KEYBOARD)))
        bridge.capsLockRemap = CapsLockRemap.SUPER
        assertTrue(bridge.handleKeyEvent(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CAPS_LOCK, 0, 0, 4, 0, 0, InputDevice.SOURCE_KEYBOARD)))
        assertTrue(bridge.handleKeyEvent(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CAPS_LOCK, 3, 0, 4, 0, 0, InputDevice.SOURCE_KEYBOARD)))
        assertEquals(3, sink.keys.size)
        bridge.releaseAllPressedKeys()

        // SOURCE_MOUSE_RELATIVE ACTION_BUTTON_PRESS with non-zero (x, y) must inject dx=0, dy=0
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val view = View(ctx)
        val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE })
        val coords = arrayOf(MotionEvent.PointerCoords().apply { x = 42f; y = 31f })
        val press = MotionEvent.obtain(0L, 50L, MotionEvent.ACTION_BUTTON_PRESS, 1, props, coords, 0, MotionEvent.BUTTON_PRIMARY, 1f, 1f, 1, 0, InputDevice.SOURCE_MOUSE_RELATIVE, 0)
        assertTrue(bridge.handleCapturedPointerEvent(view, press))
        press.recycle()
        assertEquals(1, sink.pointers.size)
        assertEquals(0f, sink.pointers[0].dx, 0.001f)
        assertEquals(0f, sink.pointers[0].dy, 0.001f)
        assertEquals(InputBridge.BUTTON_PRIMARY, sink.pointers[0].buttons)
    }
}
