package io.github.wkbin.pocketlx.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Rect
import android.view.View
import android.widget.LinearLayout
import androidx.recyclerview.widget.RecyclerView

enum class AdaptiveScreenMode {
    COMPACT,
    TABLET_MEDIUM,
    TABLET_EXPANDED;

    val isTablet: Boolean
        get() = this != COMPACT

    val isExpanded: Boolean
        get() = this == TABLET_EXPANDED
}

object AdaptiveLayout {
    const val TABLET_BREAKPOINT_DP = 600
    const val EXPANDED_BREAKPOINT_DP = 840
    const val NAV_RAIL_WIDTH_DP = 80

    fun classify(smallestScreenWidthDp: Int, screenWidthDp: Int): AdaptiveScreenMode {
        if (smallestScreenWidthDp < TABLET_BREAKPOINT_DP || screenWidthDp < TABLET_BREAKPOINT_DP) {
            return AdaptiveScreenMode.COMPACT
        }
        return if (screenWidthDp >= EXPANDED_BREAKPOINT_DP) {
            AdaptiveScreenMode.TABLET_EXPANDED
        } else {
            AdaptiveScreenMode.TABLET_MEDIUM
        }
    }

    fun classify(config: Configuration): AdaptiveScreenMode =
        classify(config.smallestScreenWidthDp, config.screenWidthDp)

    fun classify(context: Context): AdaptiveScreenMode =
        classify(context.resources.configuration)

    fun containerGridSpanCount(smallestScreenWidthDp: Int, screenWidthDp: Int): Int {
        val mode = classify(smallestScreenWidthDp, screenWidthDp)
        return when {
            !mode.isTablet -> 1
            screenWidthDp < 720 -> 1
            screenWidthDp < 1120 -> 2
            else -> 3
        }
    }

    fun appCenterGridColumns(smallestScreenWidthDp: Int, screenWidthDp: Int): Int {
        val mode = classify(smallestScreenWidthDp, screenWidthDp)
        return when {
            !mode.isTablet -> 1
            screenWidthDp < 1040 -> 2
            else -> 3
        }
    }

    fun computeHorizontalPaddingDp(
        screenWidthDp: Int,
        reservedWidthDp: Int,
        maxContentWidthDp: Int,
        minPaddingDp: Int
    ): Int {
        val available = (screenWidthDp - reservedWidthDp).coerceAtLeast(0)
        return ((available - maxContentWidthDp) / 2).coerceAtLeast(minPaddingDp)
    }

    fun dpToPx(view: View, dp: Int): Int =
        (dp * view.resources.displayMetrics.density).toInt()

    fun applyCenteredHorizontalPadding(
        view: View,
        config: Configuration,
        mode: AdaptiveScreenMode,
        phonePaddingDp: Int,
        tabletMaxWidthDp: Int,
        tabletMinPaddingDp: Int = 28,
        reservedWidthDp: Int = 0
    ) {
        val padDp = if (mode.isTablet) {
            computeHorizontalPaddingDp(
                screenWidthDp = config.screenWidthDp,
                reservedWidthDp = reservedWidthDp,
                maxContentWidthDp = tabletMaxWidthDp,
                minPaddingDp = tabletMinPaddingDp
            )
        } else {
            phonePaddingDp
        }
        val padPx = dpToPx(view, padDp)
        view.setPadding(padPx, view.paddingTop, padPx, view.paddingBottom)
    }

    fun applyTwoColumnLayout(
        container: LinearLayout,
        leftCol: View,
        rightCol: View,
        isTwoColumn: Boolean,
        leftWeight: Float = 1f,
        rightWeight: Float = 1f,
        columnGapDp: Int = 20
    ) {
        if (isTwoColumn) {
            container.orientation = LinearLayout.HORIZONTAL
            container.isBaselineAligned = false
            leftCol.layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                leftWeight
            ).apply {
                marginEnd = dpToPx(container, columnGapDp)
            }
            rightCol.layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                rightWeight
            ).apply {
                marginEnd = 0
            }
        } else {
            container.orientation = LinearLayout.VERTICAL
            leftCol.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = 0
            }
            rightCol.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = 0
            }
        }
    }

    class GridHorizontalSpacingItemDecoration(
        private val spanCount: Int,
        private val spacingPx: Int
    ) : RecyclerView.ItemDecoration() {
        override fun getItemOffsets(
            outRect: Rect,
            view: View,
            parent: RecyclerView,
            state: RecyclerView.State
        ) {
            if (spanCount <= 1) return
            val position = parent.getChildAdapterPosition(view)
            if (position == RecyclerView.NO_POSITION) return
            val column = position % spanCount
            outRect.left = column * spacingPx / spanCount
            outRect.right = spacingPx - (column + 1) * spacingPx / spanCount
        }
    }
}
