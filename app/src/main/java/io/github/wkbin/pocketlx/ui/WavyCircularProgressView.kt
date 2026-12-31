package io.github.wkbin.pocketlx.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import io.github.wkbin.pocketlx.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

class WavyCircularProgressView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private enum class State {
        INDETERMINATE,
        DETERMINATE,
        COMPLETED,
        FAILED
    }

    private val density = context.resources.displayMetrics.density
    private val scaledDensity = context.resources.displayMetrics.scaledDensity
    private val arcPath = Path()

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 5.5f * density
        color = ContextCompat.getColor(context, R.color.progress_track)
    }

    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 5.5f * density
        color = ContextCompat.getColor(context, R.color.m3_primary_pill)
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        color = ContextCompat.getColor(context, R.color.text_primary)
    }

    var indicatorColor: Int = ContextCompat.getColor(context, R.color.m3_primary_pill)
        set(value) {
            field = value
            invalidate()
        }

    var trackColor: Int
        get() = trackPaint.color
        set(value) {
            trackPaint.color = value
            invalidate()
        }

    var successColor: Int = ContextCompat.getColor(context, R.color.accent_green)
        set(value) {
            field = value
            invalidate()
        }

    var errorColor: Int = ContextCompat.getColor(context, R.color.accent_red)
        set(value) {
            field = value
            invalidate()
        }

    var max: Int = 100
        set(value) {
            field = max(1, value)
            progress = progress.coerceIn(0, field)
            displayedFraction = (progress.toFloat() / field.toFloat()).coerceIn(0f, 1f)
            invalidate()
        }

    var progress: Int = 0
        set(value) {
            val clamped = value.coerceIn(0, max)
            field = clamped
            if (state == State.DETERMINATE) {
                animateToFraction(clamped.toFloat() / max.toFloat())
            } else {
                displayedFraction = clamped.toFloat() / max.toFloat()
            }
            invalidate()
        }

    var isIndeterminate: Boolean
        get() = state == State.INDETERMINATE
        set(value) {
            if (value) {
                state = State.INDETERMINATE
            } else if (state == State.INDETERMINATE) {
                state = State.DETERMINATE
            }
            updateAnimators()
            invalidate()
        }

    private var state: State = State.INDETERMINATE
    private var displayedFraction: Float = 0f
    private var wavePhase: Float = 0f
    private var spinDeg: Float = 0f

    private var progressAnimator: ValueAnimator? = null
    private var waveAnimator: ValueAnimator? = null
    private var spinAnimator: ValueAnimator? = null

    fun resetIndeterminate() {
        state = State.INDETERMINATE
        progress = 0
        displayedFraction = 0f
        updateAnimators()
        invalidate()
    }

    fun setCompleted() {
        state = State.COMPLETED
        progressAnimator?.cancel()
        displayedFraction = 1f
        updateAnimators()
        invalidate()
    }

    fun setFailed() {
        state = State.FAILED
        progressAnimator?.cancel()
        updateAnimators()
        invalidate()
    }

    private fun animateToFraction(target: Float) {
        progressAnimator?.cancel()
        if (!isAttachedToWindow || visibility != VISIBLE) {
            displayedFraction = target
            return
        }
        val start = displayedFraction
        if (kotlin.math.abs(target - start) < 0.001f) {
            displayedFraction = target
            return
        }
        progressAnimator = ValueAnimator.ofFloat(start, target).apply {
            duration = 220L
            interpolator = FastOutSlowInInterpolator()
            addUpdateListener { anim ->
                displayedFraction = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desired = (88f * density).toInt()
        setMeasuredDimension(
            resolveSize(desired, widthMeasureSpec),
            resolveSize(desired, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val availW = (width - paddingLeft - paddingRight).toFloat()
        val availH = (height - paddingTop - paddingBottom).toFloat()
        val minDim = min(availW, availH)
        if (minDim <= 0f) return

        val cx = paddingLeft + availW / 2f
        val cy = paddingTop + availH / 2f
        val stroke = 5.5f * density
        val amp = 2.6f * density
        val radius = max(1f, minDim / 2f - stroke / 2f - amp - 1f * density)

        trackPaint.strokeWidth = stroke
        activePaint.strokeWidth = stroke

        // Background track ring
        canvas.drawCircle(cx, cy, radius, trackPaint)

        when (state) {
            State.INDETERMINATE -> {
                activePaint.color = indicatorColor
                drawWavyArc(canvas, cx, cy, radius, spinDeg - 90f, 115f, amp, wavePhase)
            }
            State.DETERMINATE -> {
                activePaint.color = indicatorColor
                val frac = displayedFraction.coerceIn(0f, 1f)
                val sweep = frac * 360f
                val edgeScale = min(1f, min(frac / 0.05f, (1f - frac) / 0.05f))
                if (sweep > 0.5f) {
                    drawWavyArc(canvas, cx, cy, radius, -90f, sweep, amp * edgeScale, wavePhase)
                }
                val pct = (frac * 100f).toInt().coerceIn(0, 100)
                drawCenteredLabel(canvas, cx, cy, "$pct%", 18f * scaledDensity, ContextCompat.getColor(context, R.color.text_primary))
            }
            State.COMPLETED -> {
                activePaint.color = successColor
                canvas.drawCircle(cx, cy, radius, activePaint)
                drawCenteredLabel(canvas, cx, cy, "✓", 28f * scaledDensity, successColor)
            }
            State.FAILED -> {
                activePaint.color = errorColor
                canvas.drawCircle(cx, cy, radius, activePaint)
                drawCenteredLabel(canvas, cx, cy, "×", 28f * scaledDensity, errorColor)
            }
        }
    }

    private fun drawWavyArc(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        baseRadius: Float,
        startAngleDeg: Float,
        sweepAngleDeg: Float,
        amp: Float,
        phase: Float
    ) {
        if (sweepAngleDeg <= 0f) return
        val lobes = 10f
        val stepDeg = 2f
        val twoPi = (2.0 * PI).toFloat()
        val steps = max(1, (sweepAngleDeg / stepDeg).toInt())

        arcPath.reset()
        for (i in 0..steps) {
            val t = i.toFloat() / steps.toFloat()
            val angleDeg = startAngleDeg + sweepAngleDeg * t
            val rad = Math.toRadians(angleDeg.toDouble()).toFloat()
            val wave = if (amp > 0.05f) sin((angleDeg / 360f * lobes + phase) * twoPi) * amp else 0f
            val r = baseRadius + wave
            val x = cx + cos(rad) * r
            val y = cy + sin(rad) * r
            if (i == 0) arcPath.moveTo(x, y) else arcPath.lineTo(x, y)
        }
        canvas.drawPath(arcPath, activePaint)
    }

    private fun drawCenteredLabel(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        text: String,
        textSizePx: Float,
        color: Int
    ) {
        labelPaint.textSize = textSizePx
        labelPaint.color = color
        val fm = labelPaint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) / 2f
        canvas.drawText(text, cx, baseline, labelPaint)
    }

    private fun updateAnimators() {
        val active = isAttachedToWindow &&
            windowVisibility == VISIBLE &&
            visibility == VISIBLE &&
            (state == State.INDETERMINATE || state == State.DETERMINATE)

        if (active) {
            if (waveAnimator == null) {
                waveAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 1100L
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

        val spinning = isAttachedToWindow &&
            windowVisibility == VISIBLE &&
            visibility == VISIBLE &&
            state == State.INDETERMINATE

        if (spinning) {
            if (spinAnimator == null) {
                spinAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
                    duration = 1800L
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    addUpdateListener { anim ->
                        spinDeg = anim.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            }
        } else {
            spinAnimator?.cancel()
            spinAnimator = null
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateAnimators()
    }

    override fun onDetachedFromWindow() {
        progressAnimator?.cancel()
        progressAnimator = null
        waveAnimator?.cancel()
        waveAnimator = null
        spinAnimator?.cancel()
        spinAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        updateAnimators()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        updateAnimators()
    }
}
