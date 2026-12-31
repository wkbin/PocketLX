package io.github.wkbin.pocketlx.input

import android.view.KeyEvent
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
        val keys = mutableListOf<KeyCall>()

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
        ) = Unit

        override fun injectKey(linuxKeycode: Int, pressed: Boolean, modifiers: Int) {
            keys.add(KeyCall(linuxKeycode, pressed, modifiers))
        }
    }

    private fun keyEvent(action: Int, keyCode: Int, metaState: Int = 0): KeyEvent {
        return KeyEvent(0L, 0L, action, keyCode, 0, metaState)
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
}
