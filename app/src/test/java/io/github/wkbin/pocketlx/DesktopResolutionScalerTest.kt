package io.github.wkbin.pocketlx

import io.github.wkbin.pocketlx.display.DesktopResolutionScaler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopResolutionScalerTest {

    @Test
    fun phonePortrait_rendersNativeOneToOneWith15xBalancedHiDpi() {
        val res = DesktopResolutionScaler.compute(1002, 2198, 480, isExternalDisplay = false)
        assertEquals(1002, res.logicalWidth)
        assertEquals(2198, res.logicalHeight)
        assertEquals(1.0f, res.scale, 0.001f)
        assertEquals(1.5f, res.uiScale, 0.001f)
        assertEquals(144, res.xftDpi)
    }

    @Test
    fun phoneLandscape_rendersNativeOneToOneWith15xBalancedHiDpi() {
        val res = DesktopResolutionScaler.compute(2198, 1002, 480, isExternalDisplay = false)
        assertEquals(2198, res.logicalWidth)
        assertEquals(1002, res.logicalHeight)
        assertEquals(1.0f, res.scale, 0.001f)
        assertEquals(1.5f, res.uiScale, 0.001f)
        assertEquals(144, res.xftDpi)
    }

    @Test
    fun tablet_rendersNativeOneToOneWith2xHiDpi() {
        val res = DesktopResolutionScaler.compute(2560, 1600, 274, isExternalDisplay = false)
        assertEquals(2560, res.logicalWidth)
        assertEquals(1600, res.logicalHeight)
        assertEquals(1.0f, res.scale, 0.001f)
        assertEquals(2.0f, res.uiScale, 0.001f)
        assertEquals(96, res.xftDpi)
    }

    @Test
    fun externalMonitor1080p_staysNativeOneToOneWith1xScale() {
        val res = DesktopResolutionScaler.compute(1920, 1080, 160, isExternalDisplay = true)
        assertEquals(1920, res.logicalWidth)
        assertEquals(1080, res.logicalHeight)
        assertEquals(1.0f, res.scale, 0.001f)
        assertEquals(1.0f, res.uiScale, 0.001f)
        assertEquals(96, res.xftDpi)
    }

    @Test
    fun externalMonitor4k_rendersNativeOneToOneWith2xHiDpi() {
        val res = DesktopResolutionScaler.compute(3840, 2160, 320, isExternalDisplay = true)
        assertEquals(3840, res.logicalWidth)
        assertEquals(2160, res.logicalHeight)
        assertEquals(1.0f, res.scale, 0.001f)
        assertEquals(2.0f, res.uiScale, 0.001f)
        assertEquals(96, res.xftDpi)
    }

    @Test
    fun small720pHighDpiPhone_uses1xUiScaleWithElevatedXftDpi() {
        val res = DesktopResolutionScaler.compute(720, 1520, 320, isExternalDisplay = false)
        assertEquals(720, res.logicalWidth)
        assertEquals(1520, res.logicalHeight)
        assertEquals(1.0f, res.scale, 0.001f)
        assertEquals(1.0f, res.uiScale, 0.001f)
        assertEquals(128, res.xftDpi)
    }

    @Test
    fun smallLowDpiScreen_staysUnscaledWith96Dpi() {
        val res = DesktopResolutionScaler.compute(800, 480, 160, isExternalDisplay = false)
        assertEquals(800, res.logicalWidth)
        assertEquals(480, res.logicalHeight)
        assertEquals(1.0f, res.scale, 0.001f)
        assertEquals(1.0f, res.uiScale, 0.001f)
        assertEquals(96, res.xftDpi)
    }

    @Test
    fun oddPhysicalDimensions_roundDownToEven() {
        val res = DesktopResolutionScaler.compute(1001, 2197, 480)
        assertEquals(1000, res.logicalWidth)
        assertEquals(2196, res.logicalHeight)
        assertEquals(0, res.logicalWidth % 2)
        assertEquals(0, res.logicalHeight % 2)
    }

    @Test
    fun invalidDimensions_doNotCrashOrReturnZero() {
        val res = DesktopResolutionScaler.compute(0, -10, 0)
        assertTrue(res.logicalWidth >= 1)
        assertTrue(res.logicalHeight >= 1)
        assertEquals(1.0f, res.scale, 0.001f)
        assertEquals(1.0f, res.uiScale, 0.001f)
        assertEquals(96, res.xftDpi)
    }

    @Test
    fun safeInsets_landscapePhone_fillsShortAxisCompletely() {
        val safe = DesktopResolutionScaler.computeSafeInsets(
            isLandscape = true,
            cutoutLeft = 107,
            cutoutTop = 0,
            cutoutRight = 0,
            cutoutBottom = 0,
            radiusTopLeft = 115,
            radiusTopRight = 115,
            radiusBottomLeft = 115,
            radiusBottomRight = 115
        )
        assertEquals(107, safe.left)
        assertEquals(82, safe.right)
        assertEquals(0, safe.top)
        assertEquals(0, safe.bottom)
    }

    @Test
    fun safeInsets_portraitPhone_fillsWidthAxisCompletely() {
        val safe = DesktopResolutionScaler.computeSafeInsets(
            isLandscape = false,
            cutoutLeft = 0,
            cutoutTop = 107,
            cutoutRight = 0,
            cutoutBottom = 0,
            radiusTopLeft = 115,
            radiusTopRight = 115,
            radiusBottomLeft = 115,
            radiusBottomRight = 115
        )
        assertEquals(0, safe.left)
        assertEquals(0, safe.right)
        assertEquals(107, safe.top)
        assertEquals(82, safe.bottom)
    }

    @Test
    fun safeInsets_rectangularTablet_hasZeroPadding() {
        val safe = DesktopResolutionScaler.computeSafeInsets(
            isLandscape = true,
            cutoutLeft = 0,
            cutoutTop = 0,
            cutoutRight = 0,
            cutoutBottom = 0,
            radiusTopLeft = 0,
            radiusTopRight = 0,
            radiusBottomLeft = 0,
            radiusBottomRight = 0
        )
        assertEquals(0, safe.left)
        assertEquals(0, safe.right)
        assertEquals(0, safe.top)
        assertEquals(0, safe.bottom)
    }
}
