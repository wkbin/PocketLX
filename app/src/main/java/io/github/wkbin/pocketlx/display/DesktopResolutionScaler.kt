package io.github.wkbin.pocketlx.display

/**
 * Native 1:1 desktop resolution paired with integer HiDPI UI scaling and Xft DPI.
 *
 * Rendering Xwayland at the physical safe-area pixel dimensions avoids GPU bilinear upscaling
 * blur on high-DPI phones/tablets, while [uiScale] and [xftDpi] keep Linux UI elements crisp
 * and comfortably sized.
 */
data class ScaledResolution(
    val logicalWidth: Int,
    val logicalHeight: Int,
    val scale: Float,
    val logicalDpi: Int,
    val uiScale: Int = 1,
    val xftDpi: Int = 96
)

object DesktopResolutionScaler {
    private const val DEFAULT_DPI = 160
    private const val MIN_LOGICAL_DPI = 96
    private const val MAX_LOGICAL_DPI = 240
    private const val HIDPI_MIN_DPI = 240
    private const val HIDPI_MIN_SHORT_EDGE = 900

    fun compute(
        physicalWidth: Int,
        physicalHeight: Int,
        dpi: Int,
        isExternalDisplay: Boolean = false
    ): ScaledResolution {
        if (physicalWidth <= 0 || physicalHeight <= 0) {
            return ScaledResolution(
                logicalWidth = physicalWidth.coerceAtLeast(1),
                logicalHeight = physicalHeight.coerceAtLeast(1),
                scale = 1.0f,
                logicalDpi = dpi.coerceAtLeast(MIN_LOGICAL_DPI),
                uiScale = 1,
                xftDpi = 96
            )
        }

        val evenW = if (physicalWidth >= 2) (physicalWidth and 1.inv()) else physicalWidth
        val evenH = if (physicalHeight >= 2) (physicalHeight and 1.inv()) else physicalHeight
        val safeDpi = if (dpi > 0) dpi else DEFAULT_DPI
        val shortEdge = minOf(evenW, evenH)

        // Integer HiDPI scaling keeps SVG icons and text razor-sharp at native 1:1 framebuffer resolution.
        val uiScale = if (safeDpi >= HIDPI_MIN_DPI && shortEdge >= HIDPI_MIN_SHORT_EDGE) 2 else 1
        val xftDpi = when {
            uiScale >= 2 -> 96
            safeDpi >= 240 -> 128
            safeDpi >= 200 -> 112
            else -> 96
        }
        val logicalDpi = (safeDpi / uiScale).coerceIn(MIN_LOGICAL_DPI, MAX_LOGICAL_DPI)

        return ScaledResolution(
            logicalWidth = evenW,
            logicalHeight = evenH,
            scale = 1.0f,
            logicalDpi = logicalDpi,
            uiScale = uiScale,
            xftDpi = xftDpi
        )
    }
}
