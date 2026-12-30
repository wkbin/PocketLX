package io.github.wkbin.pocketlx

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.view.Display
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.wkbin.pocketlx.display.DesktopSurfaceController
import io.github.wkbin.pocketlx.display.PocketLxDisplayNative
import io.github.wkbin.pocketlx.extdisplay.DesktopPresentation
import io.github.wkbin.pocketlx.extdisplay.ExternalDisplayManager
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ExternalDisplayInstrumentedTest {

    private lateinit var testDir: File

    @Before
    fun setUp() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        testDir = File(ctx.cacheDir, "ext_display_test_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        testDir.deleteRecursively()
    }

    @Test
    fun externalDisplayFilterAndActivityContextValidationWork() {
        assertFalse(
            "Default display must be rejected",
            ExternalDisplayManager.isEligibleExternalDisplay(
                displayId = Display.DEFAULT_DISPLAY,
                flags = Display.FLAG_PRESENTATION,
                name = "Built-in",
                isPresentationCategory = true
            )
        )
        assertFalse(
            "Private display must be rejected",
            ExternalDisplayManager.isEligibleExternalDisplay(
                displayId = 3,
                flags = Display.FLAG_PRESENTATION or Display.FLAG_PRIVATE,
                name = "HDMI-1",
                isPresentationCategory = true
            )
        )
        assertFalse(
            "Mirrored/virtual display names must be rejected",
            ExternalDisplayManager.isEligibleExternalDisplay(
                displayId = 4,
                flags = Display.FLAG_PRESENTATION,
                name = "Mirrored Virtual Output",
                isPresentationCategory = true
            )
        )
        assertTrue(
            "External presentation display must be accepted",
            ExternalDisplayManager.isEligibleExternalDisplay(
                displayId = 2,
                flags = Display.FLAG_PRESENTATION,
                name = "HDMI-DP-Alt",
                isPresentationCategory = true
            )
        )

        val appContext = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        var threwForAppContext = false
        try {
            DesktopPresentation.validateActivityContext(appContext)
        } catch (_: IllegalArgumentException) {
            threwForAppContext = true
        }
        assertTrue("Application context must be rejected for Presentation", threwForAppContext)
    }

    @Test
    fun multiDisplayAttachResizeAndDetachPreservesPrimarySurface() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val controller = DesktopSurfaceController(ctx)
        val waylandSock = File(testDir, "wayland-0")
        val gpuSock = File(testDir, ".pocketlx_gpu")
        assertTrue(controller.startSession(waylandSock.absolutePath, gpuSock.absolutePath))

        val primaryTex = SurfaceTexture(0).apply { setDefaultBufferSize(1280, 720) }
        val primarySurface = Surface(primaryTex)
        val extTex = SurfaceTexture(1).apply { setDefaultBufferSize(1920, 1080) }
        val extSurface = Surface(extTex)
        val vdTex = SurfaceTexture(2).apply { setDefaultBufferSize(1920, 1080) }
        val vdSurface = Surface(vdTex)

        var virtualDisplay: VirtualDisplay? = null
        try {
            val handle = controller.getNativeHandle()
            assertTrue(
                "Primary surface attach must succeed",
                PocketLxDisplayNative.nativeAttachSurface(handle, 0, primarySurface, 1280, 720, 320, 60f)
            )

            val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            virtualDisplay = try {
                dm.createVirtualDisplay(
                    "PocketLX-HDMI-Sim",
                    1920,
                    1080,
                    240,
                    vdSurface,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
                )
            } catch (_: SecurityException) {
                null
            }

            if (virtualDisplay != null) {
                val vdDisplay = virtualDisplay.display
                val isPrivate = (vdDisplay.flags and android.view.Display.FLAG_PRIVATE) != 0
                if (isPrivate) {
                    assertFalse(
                        "FLAG_PRIVATE VirtualDisplay (Android 17 unprivileged) must be rejected by isEligibleExternalDisplay",
                        ExternalDisplayManager.isEligibleExternalDisplay(
                            vdDisplay,
                            dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
                        )
                    )
                } else {
                    assertTrue(
                        "Non-private presentation VirtualDisplay should be eligible",
                        ExternalDisplayManager.isEligibleExternalDisplay(
                            vdDisplay,
                            dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
                        )
                    )
                }
            }

            val extDisplayId = 42
            val extAttached = controller.attachExternalSurface(
                displayId = extDisplayId,
                surface = extSurface,
                width = 1920,
                height = 1080,
                dpi = 240,
                refreshHz = 60f
            )
            assertTrue("External display attach must succeed", extAttached)

            controller.resizeSurface(extDisplayId, 2560, 1440, 240, 60f)
            controller.detachSurface(extDisplayId)

            assertTrue(
                "Primary display GPU session must stay active after external detach",
                controller.getGpuInfo().isHardwareAccelerated()
            )
        } finally {
            virtualDisplay?.release()
            vdSurface.release()
            vdTex.release()
            extSurface.release()
            extTex.release()
            primarySurface.release()
            primaryTex.release()
            controller.destroy()
        }
    }
}
