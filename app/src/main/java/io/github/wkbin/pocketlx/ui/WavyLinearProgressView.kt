package io.github.wkbin.pocketlx.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import io.github.wkbin.pocketlx.R
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

class WavyLinearProgressView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = context.resources.displayMetrics.density
    private val wavePath = Path()

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = ContextCompat.getColor(context, R.color.progress_track)
    }

    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = ContextCompat.getColor(context, R.color.m3_primary_pill)
    }

    private val stopDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.m3_primary_pill)
    }

    var strokeWidthPx: Float = 4.5f * density
        set(value) {
            field = max(1f, value)
            trackPaint.strokeWidth = field
            activePaint.strokeWidth = field
            invalidate()
        }

    var wavelengthPx: Float = 32f * density
        set(value) {
            field = max(8f * density, value)
            invalidate()
        }

    var amplitudePx: Float = 3.2f * density
        set(value) {
            field = max(0f, value)
            invalidate()
        }

    var gapPx: Float = 6f * density
        set(value) {
            field = max(0f, value)
            invalidate()
        }

    var indicatorColor: Int
        get() = activePaint.color
        set(value) {
            activePaint.color = value
            stopDotPaint.color = value
            invalidate()
        }

    var trackColor: Int
        get() = trackPaint.color
        set(value) {
            trackPaint.color = value
            invalidate()
        }

    var showStopIndicator: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    var waveEnabled: Boolean = true
        set(value) {
            field = value
            updateWaveAnimator()
            invalidate()
        }

    var max: Int = 100
        set(value) {
            field = max(1, value)
            progress = progress.coerceIn(0, field)
            displayedFraction = (progress.toFloat() / field.toFloat()).coerceIn(0f, 1f)
            updateWaveAnimator()
            invalidate()
        }

    var progress: Int = 0
        set(value) {
            val clamped = value.coerceIn(0, max)
            field = clamped
            animateToFraction(clamped.toFloat() / max.toFloat())
        }

    var isIndeterminate: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (value) {
                progressAnimator?.cancel()
            }
            updateWaveAnimator()
            invalidate()
        }

    private var displayedFraction: Float = 0f
    private var wavePhase: Float = 0f
    private var indeterminateOffset: Float = 0f

    private var progressAnimator: ValueAnimator? = null
    private var waveAnimator: ValueAnimator? = null
    private var indeterminateAnimator: ValueAnimator? = null

    init {
        trackPaint.strokeWidth = strokeWidthPx
        activePaint.strokeWidth = strokeWidthPx
    }

    fun setProgressCompat(value: Int, animate: Boolean = true) {
        val clamped = value.coerceIn(0, max)
        val target = clamped.toFloat() / max.toFloat()
        if (!animate) {
            progressAnimator?.cancel()
            // Set backing state without triggering animation
            val oldField = progress
            if (oldField != clamped) {
                progress = clamped
                progressAnimator?.cancel()
            }
            displayedFraction = target
            updateWaveAnimator()
            invalidate()
        } else {
            progress = clamped
        }
    }

    private fun animateToFraction(target: Float) {
        progressAnimator?.cancel()
        if (!isAttachedToWindow || visibility != VISIBLE) {
            displayedFraction = target
            updateWaveAnimator()
            invalidate()
            return
        }
        val start = displayedFraction
        if (kotlin.math.abs(target - start) < 0.001f) {
            displayedFraction = target
            updateWaveAnimator()
            invalidate()
            return
        }
        progressAnimator = ValueAnimator.ofFloat(start, target).apply {
            duration = 220L
            interpolator = FastOutSlowInInterpolator()
            addUpdateListener { anim ->
                displayedFraction = anim.animatedValue as Float
                updateWaveAnimator()
                invalidate()
            }
            start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val minHeight = max(
            (strokeWidthPx + amplitudePx * 2f + 4f * density).toInt(),
            (18f * density).toInt()
        )
        val desiredW = max(suggestedMinimumWidth, (120f * density).toInt())
        val desiredH = max(suggestedMinimumHeight, minHeight + paddingTop + paddingBottom)
        setMeasuredDimension(
            resolveSize(desiredW, widthMeasureSpec),
            resolveSize(desiredH, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val padL = paddingLeft + strokeWidthPx / 2f
        val padR = paddingRight + strokeWidthPx / 2f
        val startX = padL
        val endX = width - padR
        if (endX <= startX) return
        val centerY = paddingTop + (height - paddingTop - paddingBottom) / 2f
        val trackLen = endX - startX

        if (isIndeterminate) {
            val segLen = trackLen * 0.42f
            val travel = trackLen + segLen
            val rawStart = startX - segLen + indeterminateOffset * travel
            val segStart = max(startX, rawStart)
            val segEnd = min(endX, rawStart + segLen)

            // Draw faint track behind/around moving wavy segment
            if (segStart - gapPx > startX) {
                canvas.drawLine(startX, centerY, segStart - gapPx, centerY, trackPaint)
            }
            if (segEnd + gapPx < endX) {
                canvas.drawLine(segEnd + gapPx, centerY, endX, centerY, trackPaint)
            }
            if (segEnd > segStart) {
                val amp = if (waveEnabled) amplitudePx else 0f
                drawWaveSegment(canvas, segStart, segEnd, centerY, amp)
            }
            return
        }

        val fraction = displayedFraction.coerceIn(0f, 1f)
        val activeEnd = startX + trackLen * fraction

        // Inactive track
        val trackStart = if (fraction > 0f) min(endX, activeEnd + gapPx) else startX
        if (trackStart < endX) {
            canvas.drawLine(trackStart, centerY, endX, centerY, trackPaint)
        }

        // Active wavy segment
        if (fraction > 0f) {
            val edgeScale = min(1f, min(fraction / 0.04f, (1f - fraction) / 0.04f))
            val amp = if (waveEnabled) amplitudePx * edgeScale else 0f
            drawWaveSegment(canvas, startX, activeEnd, centerY, amp)
        }

        // Material 3 Expressive stop indicator dot
        if (showStopIndicator && fraction < 0.995f) {
            canvas.drawCircle(endX, centerY, strokeWidthPx * 0.42f, stopDotPaint)
        }
    }

    private fun drawWaveSegment(
        canvas: Canvas,
        fromX: Float,
        toX: Float,
        centerY: Float,
        amp: Float
    ) {
        if (toX <= fromX) return
        if (amp <= 0.1f) {
            canvas.drawLine(fromX, centerY, toX, centerY, activePaint)
            return
        }
        val step = max(2f, 2f * density)
        val twoPi = (2.0 * PI).toFloat()
        wavePath.reset()
        var x = fromX
        var first = true
        while (x < toX) {
            val y = centerY + sin(((x / wavelengthPx) + wavePhase) * twoPi) * amp
            if (first) {
                wavePath.moveTo(x, y)
                first = false
            } else {
                wavePath.lineTo(x, y)
            }
            x += step
        }
        val endY = centerY + sin(((toX / wavelengthPx) + wavePhase) * twoPi) * amp
        if (first) {
            wavePath.moveTo(fromX, centerY)
        }
        wavePath.lineTo(toX, endY)
        canvas.drawPath(wavePath, activePaint)
    }

    private fun updateWaveAnimator() {
        val shouldRunWave = isAttachedToWindow &&
            windowVisibility == VISIBLE &&
            visibility == VISIBLE &&
            (isIndeterminate || (waveEnabled && displayedFraction in 0.005f..0.995f))

        if (shouldRunWave) {
            if (waveAnimator == null) {
                waveAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 950L // ~1.05 cycles/sec
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    addUpdateListener { anim ->
                        wavePhase = anim.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            }
        } else {
            waveAnimator?.cancel()
            waveAnimator = null
        }

        val shouldRunIndet = isAttachedToWindow &&
            windowVisibility == VISIBLE &&
            visibility == VISIBLE &&
            isIndeterminate

        if (shouldRunIndet) {
            if (indeterminateAnimator == null) {
                indeterminateAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 1450L
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = FastOutSlowInInterpolator()
                    addUpdateListener { anim ->
                        indeterminateOffset = anim.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            }
        } else {
            indeterminateAnimator?.cancel()
            indeterminateAnimator = null
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateWaveAnimator()
    }

    override fun onDetachedFromWindow() {
        progressAnimator?.cancel()
        progressAnimator = null
        waveAnimator?.cancel()
        waveAnimator = null
        indeterminateAnimator?.cancel()
        indeterminateAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        updateWaveAnimator()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        updateWaveAnimator()
    }
}
