package io.github.wkbin.pocketlx.input

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import io.github.wkbin.pocketlx.display.DesktopSurfaceController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VirtualTrackpadOverlayStickyTest {

    private class NoOpSink : InputBridge.InputSink {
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

        override fun injectKey(linuxKeycode: Int, pressed: Boolean, modifiers: Int) = Unit
    }

    private fun findChipByText(root: View, label: String): View? {
        if ((root is TextView && root.text?.toString() == label) ||
            root.contentDescription?.toString() == label
        ) {
            return root
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val found = findChipByText(root.getChildAt(i), label)
                if (found != null) return found
            }
        }
        return null
    }

    @Test
    fun clearStickyModifiersClearsMultipleActiveModifiersWithoutStaleBits() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val overlay = VirtualTrackpadOverlay(ctx)
        val controller = DesktopSurfaceController(ctx)
        val bridge = InputBridge.withSink(NoOpSink())
        overlay.bind(controller, bridge)

        val btnCtrl = findChipByText(overlay, "Ctrl")
        val btnAlt = findChipByText(overlay, "Alt")
        val btnSuper = findChipByText(overlay, "Super")
        assertNotNull(btnCtrl)
        assertNotNull(btnAlt)
        assertNotNull(btnSuper)
        assertTrue("Super keycap should render as icon ImageView", btnSuper is ImageView)

        btnCtrl!!.performClick()
        btnAlt!!.performClick()
        btnSuper!!.performClick()
        assertEquals(
            KeycodeMap.MOD_CTRL or KeycodeMap.MOD_ALT or KeycodeMap.MOD_META,
            bridge.stickyModifierMask
        )

        overlay.clearStickyModifiers()
        assertEquals(0, bridge.stickyModifierMask)

        // Re-engaging Ctrl alone must not carry stale Alt/Super bits
        btnCtrl.performClick()
        assertEquals(KeycodeMap.MOD_CTRL, bridge.stickyModifierMask)
    }

    @Test
    fun copyPasteAndArrowButtonsEmitExpectedLinuxKeyEvents() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.getSharedPreferences(VirtualTrackpadOverlay.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()

        val overlay = VirtualTrackpadOverlay(ctx)
        val controller = DesktopSurfaceController(ctx)
        val bridge = InputBridge.withSink(NoOpSink())
        val injectedKeys = mutableListOf<Triple<Int, Boolean, Int>>()
        var beforePasteCalls = 0
        overlay.keyEventListenerForTest = { code, pressed, mods ->
            injectedKeys.add(Triple(code, pressed, mods))
        }
        overlay.onBeforePasteRequested = { beforePasteCalls++ }
        overlay.bind(controller, bridge)
        overlay.expandDock()

        // Copy -> Ctrl+C
        val btnCopy = findChipByText(overlay, "Copy")
        assertNotNull(btnCopy)
        btnCopy!!.performClick()
        assertEquals(
            listOf(
                Triple(KeycodeMap.KEY_LEFTCTRL, true, KeycodeMap.MOD_CTRL),
                Triple(KeycodeMap.KEY_C, true, KeycodeMap.MOD_CTRL),
                Triple(KeycodeMap.KEY_C, false, KeycodeMap.MOD_CTRL),
                Triple(KeycodeMap.KEY_LEFTCTRL, false, 0)
            ),
            injectedKeys
        )

        // Paste -> onBeforePasteRequested + Ctrl+V
        injectedKeys.clear()
        overlay.expandDock()
        val btnPaste = findChipByText(overlay, "Paste")
        assertNotNull(btnPaste)
        btnPaste!!.performClick()
        assertEquals(1, beforePasteCalls)
        assertEquals(
            listOf(
                Triple(KeycodeMap.KEY_LEFTCTRL, true, KeycodeMap.MOD_CTRL),
                Triple(KeycodeMap.KEY_V, true, KeycodeMap.MOD_CTRL),
                Triple(KeycodeMap.KEY_V, false, KeycodeMap.MOD_CTRL),
                Triple(KeycodeMap.KEY_LEFTCTRL, false, 0)
            ),
            injectedKeys
        )

        // Arrow keys, Backspace, Enter
        val expectedTaps = listOf(
            "↑" to KeycodeMap.KEY_UP,
            "↓" to KeycodeMap.KEY_DOWN,
            "←" to KeycodeMap.KEY_LEFT,
            "→" to KeycodeMap.KEY_RIGHT,
            "⌫" to KeycodeMap.KEY_BACKSPACE,
            "↵" to KeycodeMap.KEY_ENTER
        )
        for ((label, code) in expectedTaps) {
            injectedKeys.clear()
            val btn = findChipByText(overlay, label)
            assertNotNull("missing button $label", btn)
            btn!!.performClick()
            assertEquals(
                "unexpected events for $label",
                listOf(Triple(code, true, 0), Triple(code, false, 0)),
                injectedKeys
            )
        }
    }

    @Test
    fun pinButtonPreventsAutoCollapseOnActionClicksWhileHideStillCollapses() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.getSharedPreferences(VirtualTrackpadOverlay.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()

        val overlay = VirtualTrackpadOverlay(ctx)
        val controller = DesktopSurfaceController(ctx)
        val bridge = InputBridge.withSink(NoOpSink())
        overlay.bind(controller, bridge)

        // Default unpinned: action clicks auto-collapse the dock
        assertFalse(overlay.isDockPinned())
        for (label in listOf("IME", "Copy", "Paste", "Monitor")) {
            overlay.expandDock()
            assertTrue("expected dock expanded before clicking $label", overlay.isDockExpanded())
            val btn = findChipByText(overlay, label)
            assertNotNull("missing button $label", btn)
            btn!!.performClick()
            assertFalse("expected dock collapsed after clicking $label while unpinned", overlay.isDockExpanded())
        }

        // Click Pin: becomes pinned & persisted across instances
        overlay.expandDock()
        val btnPin = findChipByText(overlay, "Pin")
        assertNotNull(btnPin)
        btnPin!!.performClick()
        assertTrue(overlay.isDockPinned())
        assertTrue(overlay.isDockExpanded())

        val reloaded = VirtualTrackpadOverlay(ctx)
        assertTrue(reloaded.isDockPinned())

        // While pinned: action buttons keep the dock open
        for (label in listOf("IME", "Copy", "Paste", "Monitor", "Logs", "1:1", "↑")) {
            val btn = findChipByText(overlay, label)
            assertNotNull("missing button $label", btn)
            btn!!.performClick()
            assertTrue("expected dock to stay open after clicking $label while pinned", overlay.isDockExpanded())
        }

        // Hide still collapses without unpinning
        val btnHide = findChipByText(overlay, "Hide")
        assertNotNull(btnHide)
        btnHide!!.performClick()
        assertFalse(overlay.isDockExpanded())
        assertTrue(overlay.isDockPinned())
    }
}
