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
    val uiScale: Float = 1.0f,
    val xftDpi: Int = 96
)

data class DesktopSafeInsets(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
)

object DesktopResolutionScaler {
    private const val DEFAULT_DPI = 160
    private const val MIN_LOGICAL_DPI = 96
    private const val MAX_LOGICAL_DPI = 240
    private const val HIDPI_MIN_DPI = 240
    private const val HIDPI_MIN_SHORT_EDGE = 900
    private const val HIDPI_2X_MIN_SHORT_EDGE = 1400
    private const val ROUNDED_CORNER_LONG_AXIS_FACTOR = 0.72f

    fun formatUiScale(scale: Float): String = when {
        scale >= 1.95f -> "2"
        scale >= 1.35f -> "1.5"
        else -> "1"
    }

    fun computeSafeInsets(
        isLandscape: Boolean,
        cutoutLeft: Int,
        cutoutTop: Int,
        cutoutRight: Int,
        cutoutBottom: Int,
        radiusTopLeft: Int,
        radiusTopRight: Int,
        radiusBottomLeft: Int,
        radiusBottomRight: Int,
        isCompactPhone: Boolean = false,
        density: Float = 1f,
        hasRoundedCornerApi: Boolean = true
    ): DesktopSafeInsets {
        if (hasRoundedCornerApi) {
            return if (isLandscape) {
                val leftCorner = (maxOf(radiusTopLeft, radiusBottomLeft) * ROUNDED_CORNER_LONG_AXIS_FACTOR).toInt()
                val rightCorner = (maxOf(radiusTopRight, radiusBottomRight) * ROUNDED_CORNER_LONG_AXIS_FACTOR).toInt()
                DesktopSafeInsets(
                    left = maxOf(cutoutLeft, leftCorner),
                    top = cutoutTop,
                    right = maxOf(cutoutRight, rightCorner),
                    bottom = cutoutBottom
                )
            } else {
                val topCorner = (maxOf(radiusTopLeft, radiusTopRight) * ROUNDED_CORNER_LONG_AXIS_FACTOR).toInt()
                val bottomCorner = (maxOf(radiusBottomLeft, radiusBottomRight) * ROUNDED_CORNER_LONG_AXIS_FACTOR).toInt()
                DesktopSafeInsets(
                    left = cutoutLeft,
                    top = maxOf(cutoutTop, topCorner),
                    right = cutoutRight,
                    bottom = maxOf(cutoutBottom, bottomCorner)
                )
            }
        }

        if (isCompactPhone) {
            val padLong = (12f * density).toInt()
            return if (isLandscape) {
                DesktopSafeInsets(
                    left = maxOf(cutoutLeft, padLong),
                    top = cutoutTop,
                    right = maxOf(cutoutRight, padLong),
                    bottom = cutoutBottom
                )
            } else {
                DesktopSafeInsets(
                    left = cutoutLeft,
                    top = maxOf(cutoutTop, padLong),
                    right = cutoutRight,
                    bottom = maxOf(cutoutBottom, padLong)
                )
            }
        }

        return DesktopSafeInsets(
            left = cutoutLeft,
            top = cutoutTop,
            right = cutoutRight,
            bottom = cutoutBottom
        )
    }

    fun compute(
        physicalWidth: Int,
        physicalHeight: Int,
        dpi: Int,
        isExternalDisplay: Boolean = false,
        uiScaleOverride: Float? = null
    ): ScaledResolution {
        if (physicalWidth <= 0 || physicalHeight <= 0) {
            val forcedScale = uiScaleOverride?.coerceIn(1.0f, 2.0f) ?: 1.0f
            return ScaledResolution(
                logicalWidth = physicalWidth.coerceAtLeast(1),
                logicalHeight = physicalHeight.coerceAtLeast(1),
                scale = 1.0f,
                logicalDpi = dpi.coerceAtLeast(MIN_LOGICAL_DPI),
                uiScale = forcedScale,
                xftDpi = 96
            )
        }

        val evenW = if (physicalWidth >= 2) (physicalWidth and 1.inv()) else physicalWidth
        val evenH = if (physicalHeight >= 2) (physicalHeight and 1.inv()) else physicalHeight
        val safeDpi = if (dpi > 0) dpi else DEFAULT_DPI
        val shortEdge = minOf(evenW, evenH)

        // Balanced 1.5x scaling on 1080p phones keeps windows unclipped while 2x serves high-DPI tablets/4K displays.
        val uiScale = if (uiScaleOverride != null) {
            uiScaleOverride.coerceIn(1.0f, 2.0f)
        } else if (safeDpi >= HIDPI_MIN_DPI && shortEdge >= HIDPI_2X_MIN_SHORT_EDGE) {
            2.0f
        } else if (safeDpi >= HIDPI_MIN_DPI && shortEdge >= HIDPI_MIN_SHORT_EDGE) {
            1.5f
        } else {
            1.0f
        }
        val xftDpi = when {
            uiScale >= 1.95f -> 96
            uiScale >= 1.35f -> 144
            uiScaleOverride != null -> 96
            safeDpi >= 240 -> 128
            safeDpi >= 200 -> 112
            else -> 96
        }
        val logicalDpi = (safeDpi / uiScale).toInt().coerceIn(MIN_LOGICAL_DPI, MAX_LOGICAL_DPI)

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
