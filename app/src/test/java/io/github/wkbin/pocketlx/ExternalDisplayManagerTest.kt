package io.github.wkbin.pocketlx

import android.app.Application
import android.content.Context
import android.view.Display
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import io.github.wkbin.pocketlx.display.DesktopSurfaceController
import io.github.wkbin.pocketlx.extdisplay.DesktopPresentation
import io.github.wkbin.pocketlx.extdisplay.ExternalDisplayManager
import io.github.wkbin.pocketlx.extdisplay.ExternalTouchpadDeckView
import io.github.wkbin.pocketlx.input.InputBridge
import io.github.wkbin.pocketlx.input.KeycodeMap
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
class ExternalDisplayManagerTest {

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

    private fun findByTextOrDesc(root: View, target: String): View? {
        if ((root is TextView && root.text?.toString() == target) ||
            root.contentDescription?.toString() == target
        ) {
            return root
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findByTextOrDesc(root.getChildAt(i), target)?.let { return it }
            }
        }
        return null
    }

    @Test
    fun eligibleExternalDisplayFiltersCorrectly() {
        assertTrue(
            ExternalDisplayManager.isEligibleExternalDisplay(
                displayId = 2,
                flags = Display.FLAG_PRESENTATION,
                name = "HDMI External",
                isPresentationCategory = true
            )
        )
        assertTrue(
            ExternalDisplayManager.isEligibleExternalDisplay(
                displayId = 3,
                flags = 0,
                name = "DP Alt Mode 2560x1600",
                isPresentationCategory = true
            )
        )
        assertFalse(
            ExternalDisplayManager.isEligibleExternalDisplay(
                displayId = Display.DEFAULT_DISPLAY,
                flags = Display.FLAG_PRESENTATION,
                name = "Built-in Screen",
                isPresentationCategory = true
            )
        )
        assertFalse(
            ExternalDisplayManager.isEligibleExternalDisplay(
                displayId = 4,
                flags = Display.FLAG_PRESENTATION or Display.FLAG_PRIVATE,
                name = "Private Output",
                isPresentationCategory = true
            )
        )
        assertFalse(
            ExternalDisplayManager.isEligibleExternalDisplay(
                displayId = 5,
                flags = Display.FLAG_PRESENTATION,
                name = "VirtualDisplay",
                isPresentationCategory = true
            )
        )
        assertFalse(
            ExternalDisplayManager.isEligibleExternalDisplay(
                displayId = 6,
                flags = Display.FLAG_PRESENTATION,
                name = "Mirrored Screen",
                isPresentationCategory = true
            )
        )
        assertFalse(
            ExternalDisplayManager.isEligibleExternalDisplay(
                displayId = 7,
                flags = Display.FLAG_PRESENTATION,
                name = "ScreenRecord Output",
                isPresentationCategory = true
            )
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun desktopPresentationRejectsApplicationContext() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        DesktopPresentation.validateActivityContext(app)
    }

    @Test
    fun touchpadDeckHandlesDisplayInfoDimToggleStickyModsAndShortcuts() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val deck = ExternalTouchpadDeckView(ctx)
        val controller = DesktopSurfaceController(ctx)
        val bridge = InputBridge.withSink(NoOpSink(), displayId = 2)
        val keys = mutableListOf<Triple<Int, Boolean, Int>>()
        var dimChanges = 0
        var beforePaste = 0

        deck.keyEventListenerForTest = { code, pressed, mods ->
            keys.add(Triple(code, pressed, mods))
        }
        deck.onDimModeChanged = { dimChanges++ }
        deck.onBeforePasteRequested = { beforePaste++ }
        deck.bind(controller, bridge, targetDisplayId = 2)

        deck.updateDisplayInfo("DP Monitor · 2560×1440 60Hz")
        assertNotNull(findByTextOrDesc(deck, "DP Monitor · 2560×1440 60Hz"))

        assertFalse(deck.isDimmed())
        deck.setDimmed(true)
        assertTrue(deck.isDimmed())
        assertEquals(1, dimChanges)
        deck.setDimmed(false)
        assertFalse(deck.isDimmed())
        assertEquals(2, dimChanges)

        val btnCtrl = findByTextOrDesc(deck, "Ctrl")
        val btnAlt = findByTextOrDesc(deck, "Alt")
        val btnSuper = findByTextOrDesc(deck, "Super")
        assertNotNull(btnCtrl)
        assertNotNull(btnAlt)
        assertTrue(btnSuper is ImageView)

        btnCtrl!!.performClick()
        btnAlt!!.performClick()
        btnSuper!!.performClick()
        assertEquals(
            KeycodeMap.MOD_CTRL or KeycodeMap.MOD_ALT or KeycodeMap.MOD_META,
            bridge.stickyModifierMask
        )
        deck.clearStickyModifiers()
        assertEquals(0, bridge.stickyModifierMask)

        keys.clear()
        findByTextOrDesc(deck, "Super+D")!!.performClick()
        assertEquals(
            listOf(
                Triple(KeycodeMap.KEY_LEFTMETA, true, KeycodeMap.MOD_META),
                Triple(KeycodeMap.KEY_D, true, KeycodeMap.MOD_META),
                Triple(KeycodeMap.KEY_D, false, KeycodeMap.MOD_META),
                Triple(KeycodeMap.KEY_LEFTMETA, false, 0)
            ),
            keys
        )

        keys.clear()
        findByTextOrDesc(deck, "^V")!!.performClick()
        assertEquals(1, beforePaste)
        assertEquals(KeycodeMap.KEY_LEFTCTRL, keys.first().first)

        // Root deck must pass through hardware mouse events and consume finger touches
        val mouseEv = MotionEvent.obtain(0L, 10L, MotionEvent.ACTION_DOWN, 10f, 10f, 0)
        mouseEv.source = InputDevice.SOURCE_MOUSE
        assertFalse(deck.onTouchEvent(mouseEv))
        mouseEv.recycle()

        val touchEv = MotionEvent.obtain(0L, 20L, MotionEvent.ACTION_DOWN, 10f, 10f, 0)
        touchEv.source = InputDevice.SOURCE_TOUCHSCREEN
        assertTrue(deck.onTouchEvent(touchEv))
        touchEv.recycle()

        deck.releaseHeldButtons()
        assertEquals(0, deck.gestureProcessor.externalButtonsMask)
    }
}
