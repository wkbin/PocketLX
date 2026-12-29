package io.github.wkbin.pocketlx.input

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import io.github.wkbin.pocketlx.display.DesktopSurfaceController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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

    private fun findChipByText(root: View, label: String): TextView? {
        if (root is TextView && root.text?.toString() == label) {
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
}
