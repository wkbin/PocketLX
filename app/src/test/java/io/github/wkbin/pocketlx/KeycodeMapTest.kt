package io.github.wkbin.pocketlx.input

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeycodeMapTest {

    @Test
    fun mapsCoreControlModifiersLettersFunctionAndArrowKeysToEvdev() {
        assertEquals(1, KeycodeMap.toLinuxKeycode(KeyEvent.KEYCODE_ESCAPE))
        assertEquals(15, KeycodeMap.toLinuxKeycode(KeyEvent.KEYCODE_TAB))
        assertEquals(29, KeycodeMap.toLinuxKeycode(KeyEvent.KEYCODE_CTRL_LEFT))
        assertEquals(56, KeycodeMap.toLinuxKeycode(KeyEvent.KEYCODE_ALT_LEFT))
        assertEquals(125, KeycodeMap.toLinuxKeycode(KeyEvent.KEYCODE_META_LEFT))
        assertEquals(126, KeycodeMap.toLinuxKeycode(KeyEvent.KEYCODE_META_RIGHT))

        // QWERTY letters
        assertEquals(30, KeycodeMap.toLinuxKeycode(KeyEvent.KEYCODE_A))
        assertEquals(48, KeycodeMap.toLinuxKeycode(KeyEvent.KEYCODE_B))
        assertEquals(46, KeycodeMap.toLinuxKeycode(KeyEvent.KEYCODE_C))
        assertEquals(50, KeycodeMap.toLinuxKeycode(KeyEvent.KEYCODE_M))
        assertEquals(16, KeycodeMap.toLinuxKeycode(KeyEvent.KEYCODE_Q))
        assertEquals(44, KeycodeMap.toLinuxKeycode(KeyEvent.KEYCODE_Z))

        // F1..F12
        assertEquals(59, KeycodeMap.toLinuxKeycode(KeyEvent.KEYCODE_F1))
        assertEquals(68, KeycodeMap.toLinuxKeycode(KeyEvent.KEYCODE_F10))
        assertEquals(87, KeycodeMap.toLinuxKeycode(KeyEvent.KEYCODE_F11))
        assertEquals(88, KeycodeMap.toLinuxKeycode(KeyEvent.KEYCODE_F12))

        // Arrows
        assertEquals(103, KeycodeMap.toLinuxKeycode(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(108, KeycodeMap.toLinuxKeycode(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals(105, KeycodeMap.toLinuxKeycode(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(106, KeycodeMap.toLinuxKeycode(KeyEvent.KEYCODE_DPAD_RIGHT))

        assertEquals(KeycodeMap.KEY_LEFTMETA, KeycodeMap.toLinuxKeycode(KeyEvent.KEYCODE_SEARCH))
        assertEquals(KeycodeMap.KEY_RESERVED, KeycodeMap.toLinuxKeycode(KeyEvent.KEYCODE_UNKNOWN))
    }

    @Test
    fun distinguishesModifierAndNavigationKeysFromPrintableKeys() {
        assertTrue(KeycodeMap.isModifierOrNavigationKey(KeyEvent.KEYCODE_ESCAPE))
        assertTrue(KeycodeMap.isModifierOrNavigationKey(KeyEvent.KEYCODE_TAB))
        assertTrue(KeycodeMap.isModifierOrNavigationKey(KeyEvent.KEYCODE_CTRL_LEFT))
        assertTrue(KeycodeMap.isModifierOrNavigationKey(KeyEvent.KEYCODE_ALT_RIGHT))
        assertTrue(KeycodeMap.isModifierOrNavigationKey(KeyEvent.KEYCODE_META_LEFT))
        assertTrue(KeycodeMap.isModifierOrNavigationKey(KeyEvent.KEYCODE_F1))
        assertTrue(KeycodeMap.isModifierOrNavigationKey(KeyEvent.KEYCODE_F12))
        assertTrue(KeycodeMap.isModifierOrNavigationKey(KeyEvent.KEYCODE_DPAD_UP))
        assertTrue(KeycodeMap.isModifierOrNavigationKey(KeyEvent.KEYCODE_MOVE_HOME))
        assertTrue(KeycodeMap.isModifierOrNavigationKey(KeyEvent.KEYCODE_PAGE_DOWN))

        assertFalse(KeycodeMap.isModifierOrNavigationKey(KeyEvent.KEYCODE_A))
        assertFalse(KeycodeMap.isModifierOrNavigationKey(KeyEvent.KEYCODE_SPACE))
        assertFalse(KeycodeMap.isModifierOrNavigationKey(KeyEvent.KEYCODE_ENTER))
        assertFalse(KeycodeMap.isModifierOrNavigationKey(KeyEvent.KEYCODE_DEL))
    }

    @Test
    fun buildsExpectedXkbModifierBitmasks() {
        assertEquals(1, KeycodeMap.buildModifierMask(KeyEvent.META_SHIFT_ON))
        assertEquals(2, KeycodeMap.buildModifierMask(KeyEvent.META_CAPS_LOCK_ON))
        assertEquals(4, KeycodeMap.buildModifierMask(KeyEvent.META_CTRL_ON))
        assertEquals(8, KeycodeMap.buildModifierMask(KeyEvent.META_ALT_ON))
        assertEquals(64, KeycodeMap.buildModifierMask(KeyEvent.META_META_ON))
        assertEquals(16, KeycodeMap.buildModifierMask(KeyEvent.META_NUM_LOCK_ON))

        val combined = KeyEvent.META_CTRL_LEFT_ON or KeyEvent.META_ALT_LEFT_ON or KeyEvent.META_SHIFT_RIGHT_ON
        assertEquals(1 or 4 or 8, KeycodeMap.buildModifierMask(combined))
        assertEquals(0, KeycodeMap.buildModifierMask(0))
    }

    @Test
    fun excludesAndroidVolumeAndSystemKeysFromLinuxMapping() {
        val systemKeys = listOf(
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_VOLUME_MUTE,
            KeyEvent.KEYCODE_POWER,
            KeyEvent.KEYCODE_HOME,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        )
        for (key in systemKeys) {
            assertTrue("expected system key $key", KeycodeMap.isAndroidSystemKey(key))
            assertEquals("expected KEY_RESERVED for $key", KeycodeMap.KEY_RESERVED, KeycodeMap.toLinuxKeycode(key))
        }
        assertFalse(KeycodeMap.isAndroidSystemKey(KeyEvent.KEYCODE_A))
        assertFalse(KeycodeMap.isAndroidSystemKey(KeyEvent.KEYCODE_ESCAPE))
        assertFalse(KeycodeMap.isAndroidSystemKey(KeyEvent.KEYCODE_F1))
    }
}
