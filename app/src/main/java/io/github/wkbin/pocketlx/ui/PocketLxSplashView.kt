package io.github.wkbin.pocketlx.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Full-screen distro-neutral Linux startup splash view derived 1:1 from the
 * PocketLX Linux penguin (Tux) squircle logo geometry.
 *
 * Three phases:
 * 1. Intro (0..850 ms): squircle bevel stroke-draw -> obsidian penguin body/wings rise
 *    -> frosted M-arch belly reveals -> faceted golden-amber diamond beak ignites.
 * 2. Boot loop: dual-segment arctic-cyan luminescent arc orbits the squircle contour,
 *    synced with a diagonal glass sheen across the belly, breathing polar aura, and
 *    bottom shimmer progress bar.
 * 3. Ready exit: smooth scale-up + fade-out revealing the live Linux desktop underneath.
 */
class PocketLxSplashView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var statusText: String = "正在初始化显示引擎…"
        private set

    private var introProgress = 1f
    private var orbitProgress = 0f
    private var breathProgress = 0f
    private var sheenProgress = 0f
    private var exiting = false

    private var introAnimator: ValueAnimator? = null
    private var loopAnimator: ValueAnimator? = null
    private var sheenAnimator: ValueAnimator? = null
    private var exitAnimator: ValueAnimator? = null

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(128, 0, 0, 0)
    }
    private val platePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bellyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val wordmarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val statusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = Color.parseColor("#94A3B8")
        typeface = Typeface.MONOSPACE
    }
    private val barTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(28, 255, 255, 255)
    }
    private val barFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // Normalized 0..120 SVG logo paths
    private val squircleRect = RectF(10f, 10f, 110f, 110f)
    private val squirclePath = Path().apply {
        addRoundRect(squircleRect, 21f, 21f, Path.Direction.CW)
    }
    private val orbitPath = Path().apply {
        addRoundRect(RectF(6f, 6f, 114f, 114f), 24.5f, 24.5f, Path.Direction.CW)
    }
    private val bodyPath = Path().apply {
        moveTo(60f, 10f)
        cubicTo(75.5f, 10f, 86.2f, 18.2f, 87.4f, 31.5f)
        cubicTo(88.1f, 38.5f, 88f, 43.5f, 91.5f, 51.5f)
        cubicTo(97.5f, 64f, 106.5f, 72.5f, 110.5f, 81.8f)
        lineTo(110.5f, 92.5f)
        cubicTo(102.5f, 92.5f, 94.5f, 90.5f, 88.5f, 87.2f)
        cubicTo(87.2f, 95.8f, 85f, 103.8f, 81.5f, 110.5f)
        lineTo(38.5f, 110.5f)
        cubicTo(35f, 103.8f, 32.8f, 95.8f, 31.5f, 87.2f)
        cubicTo(25.5f, 90.5f, 17.5f, 92.5f, 9.5f, 92.5f)
        lineTo(9.5f, 81.8f)
        cubicTo(13.5f, 72.5f, 22.5f, 64f, 28.5f, 51.5f)
        cubicTo(32f, 43.5f, 31.9f, 38.5f, 32.6f, 31.5f)
        cubicTo(33.8f, 18.2f, 44.5f, 10f, 60f, 10f)
        close()
    }
    private val bellyPath = Path().apply {
        moveTo(60f, 36.7f)
        cubicTo(55.2f, 28.8f, 49f, 26.6f, 43.2f, 28.2f)
        cubicTo(37.5f, 29.8f, 36.6f, 38.4f, 39.2f, 49f)
        cubicTo(35.2f, 59.5f, 31.6f, 71.8f, 32f, 84.2f)
        cubicTo(32.3f, 94.8f, 36.8f, 103.5f, 42f, 110f)
        lineTo(78f, 110f)
        cubicTo(83.2f, 103.5f, 87.7f, 94.8f, 88f, 84.2f)
        cubicTo(88.4f, 71.8f, 84.8f, 59.5f, 80.8f, 49f)
        cubicTo(83.4f, 38.4f, 82.5f, 29.8f, 76.8f, 28.2f)
        cubicTo(71f, 26.6f, 64.8f, 28.8f, 60f, 36.7f)
        close()
    }
    private val leftWingCrease = Path().apply {
        moveTo(27.5f, 74.5f)
        cubicTo(21.5f, 79.5f, 15.5f, 82.8f, 10f, 85.2f)
    }
    private val rightWingCrease = Path().apply {
        moveTo(92.5f, 74.5f)
        cubicTo(98.5f, 79.5f, 104.5f, 82.8f, 110f, 85.2f)
    }
    private val headRimPath = Path().apply {
        moveTo(60f, 10.8f)
        cubicTo(74.8f, 10.8f, 85f, 18.6f, 86.4f, 31f)
    }
    private val rightShoulderRim = Path().apply {
        moveTo(88.2f, 45.5f)
        cubicTo(93.8f, 57.5f, 101f, 66.5f, 109.2f, 78.2f)
    }
    private val leftShoulderRim = Path().apply {
        moveTo(31.8f, 45.5f)
        cubicTo(26.2f, 57.5f, 19f, 66.5f, 10.8f, 78.2f)
    }
    private val beakBack = triangle(60f, 36.4f, 68.4f, 43.2f, 60f, 50.2f, 51.6f, 43.2f)
    private val beakTopRight = tri3(60f, 37.2f, 67.2f, 43.2f, 60f, 43.2f)
    private val beakTopLeft = tri3(60f, 37.2f, 52.8f, 43.2f, 60f, 43.2f)
    private val beakBotRight = tri3(60f, 43.2f, 67.2f, 43.2f, 60f, 49.4f)
    private val beakBotLeft = tri3(60f, 43.2f, 52.8f, 43.2f, 60f, 49.4f)

    private val squircleMeasure = PathMeasure(squirclePath, false)
    private val orbitMeasure = PathMeasure(orbitPath, false)
    private val tempSegment = Path()
    private val barRect = RectF()
    private val barFillRect = RectF()
    private val wordmarkPrefix = "Pocket"
    private val wordmarkSuffix = "LX"
    private val prefixColor = Color.parseColor("#F1F5F9")
    private val suffixColor = Color.parseColor("#38BDF8")

    init {
        isClickable = true
        isFocusable = true
        platePaint.shader = LinearGradient(
            10f, 10f, 110f, 110f,
            intArrayOf(Color.parseColor("#4D5055"), Color.parseColor("#2C3138"), Color.parseColor("#1B1F24")),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP
        )
        bodyPaint.shader = LinearGradient(
            30f, 10f, 96f, 110f,
            intArrayOf(Color.parseColor("#52555A"), Color.parseColor("#25292F"), Color.parseColor("#171A1F")),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        bellyPaint.shader = LinearGradient(
            42f, 28f, 78f, 110f,
            intArrayOf(Color.parseColor("#F9F9FB"), Color.parseColor("#D1D4DB"), Color.parseColor("#96B2C6")),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        wordmarkPaint.textSize = sp(20f)
        statusPaint.textSize = sp(12f)
    }

    fun showBooting(initialStatus: String = "正在初始化显示引擎…") {
        statusText = initialStatus
        exiting = false
        cancelAnimators()
        alpha = 1f
        scaleX = 1f
        scaleY = 1f
        visibility = VISIBLE
        introProgress = 0f
        orbitProgress = 0f
        breathProgress = 0f
        sheenProgress = 0f
        startAnimations()
        invalidate()
    }

    fun updateStatus(text: String) {
        if (statusText != text) {
            statusText = text
            invalidate()
        }
    }

    fun dismissAnimated(onDismissed: (() -> Unit)? = null) {
        if (visibility != VISIBLE || exiting) {
            onDismissed?.invoke()
            return
        }
        exiting = true
        exitAnimator?.cancel()
        exitAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 420L
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                alpha = 1f - t
                val s = 1f + 0.10f * t
                scaleX = s
                scaleY = s
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (exiting) {
                        hideImmediate()
                        onDismissed?.invoke()
                    }
                }
            })
            start()
        }
    }

    fun hideImmediate() {
        exiting = false
        cancelAnimators()
        alpha = 1f
        scaleX = 1f
        scaleY = 1f
        visibility = GONE
    }

    private fun startAnimations() {
        introAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 850L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                introProgress = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
        loopAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2100L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                val v = anim.animatedValue as Float
                orbitProgress = v
                breathProgress = (0.5f + 0.5f * sin(v * Math.PI * 2.0)).toFloat()
                invalidate()
            }
            start()
        }
        sheenAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2800L
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                sheenProgress = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun cancelAnimators() {
        introAnimator?.cancel()
        introAnimator = null
        loopAnimator?.cancel()
        loopAnimator = null
        sheenAnimator?.cancel()
        sheenAnimator = null
        exitAnimator?.cancel()
        exitAnimator = null
    }

    override fun onDetachedFromWindow() {
        cancelAnimators()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val cx = w * 0.5f
        val cy = h * 0.44f
        bgPaint.shader = RadialGradient(
            cx, cy, min(w, h) * 0.9f,
            intArrayOf(
                Color.parseColor("#162635"),
                Color.parseColor("#0D1218"),
                Color.parseColor("#080C14")
            ),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )
        val auraRadius = dp(104f)
        auraPaint.shader = RadialGradient(
            cx, cy, auraRadius,
            intArrayOf(
                Color.argb(95, 56, 189, 248),
                Color.argb(24, 141, 162, 190),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Backdrop
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val cx = w * 0.5f
        val cy = h * 0.44f
        val emblemSize = min(dp(128f), min(w, h) * 0.42f)
        val scale = emblemSize / 120f

        // Breathing polar aura behind emblem
        val auraAlpha = ((0.38f + 0.36f * breathProgress) * introProgress).coerceIn(0f, 1f)
        auraPaint.alpha = (auraAlpha * 255).toInt()
        canvas.save()
        val auraScale = 0.95f + 0.11f * breathProgress
        canvas.scale(auraScale, auraScale, cx, cy)
        canvas.drawCircle(cx, cy, dp(104f), auraPaint)
        canvas.restore()

        // Draw 1:1 Linux penguin squircle emblem
        canvas.save()
        canvas.translate(cx - emblemSize * 0.5f, cy - emblemSize * 0.5f)
        canvas.scale(scale, scale)

        // Drop shadow
        canvas.save()
        canvas.translate(0f, 3f)
        shadowPaint.alpha = (128f * clamp01(introProgress * 1.4f)).toInt()
        canvas.drawRoundRect(squircleRect, 21f, 21f, shadowPaint)
        canvas.restore()

        // Clipped squircle contents
        canvas.save()
        canvas.clipPath(squirclePath)

        // Plate fill
        platePaint.alpha = (255f * clamp01(introProgress * 1.5f)).toInt()
        canvas.drawRoundRect(squircleRect, 21f, 21f, platePaint)

        // Phase 1b: Obsidian penguin body & wings rise
        val bodyT = clamp01((introProgress - 0.14f) / 0.52f)
        if (bodyT > 0f) {
            val ease = decel(bodyT)
            canvas.save()
            val bodyScale = 0.92f + 0.08f * ease
            canvas.translate(0f, (1f - ease) * 8f)
            canvas.scale(bodyScale, bodyScale, 60f, 60f)
            bodyPaint.alpha = (255f * ease).toInt()
            canvas.drawPath(bodyPath, bodyPaint)

            strokePaint.strokeWidth = 1.2f
            strokePaint.color = Color.argb((140f * ease).toInt(), 91, 137, 168)
            canvas.drawPath(leftWingCrease, strokePaint)
            canvas.drawPath(rightWingCrease, strokePaint)

            val rimPulse = (0.48f + 0.45f * breathProgress) * ease
            strokePaint.strokeWidth = 1.35f
            strokePaint.color = Color.argb((rimPulse * 210f).toInt(), 56, 189, 248)
            canvas.drawPath(headRimPath, strokePaint)
            strokePaint.strokeWidth = 1.1f
            strokePaint.color = Color.argb((rimPulse * 150f).toInt(), 56, 189, 248)
            canvas.drawPath(rightShoulderRim, strokePaint)
            strokePaint.strokeWidth = 1.0f
            strokePaint.color = Color.argb((110f * ease).toInt(), 159, 166, 173)
            canvas.drawPath(leftShoulderRim, strokePaint)
            canvas.restore()
        }

        // Phase 1c: Frosted silver-white M-arch belly + diagonal sheen sweep
        val bellyT = clamp01((introProgress - 0.30f) / 0.46f)
        if (bellyT > 0f) {
            val ease = decel(bellyT)
            canvas.save()
            val bScale = 0.86f + 0.14f * ease
            canvas.scale(bScale, bScale, 60f, 68f)
            bellyPaint.alpha = (255f * ease).toInt()
            canvas.drawPath(bellyPath, bellyPaint)

            if (introProgress >= 0.99f) {
                val sheenPhase = clamp01(sheenProgress / 0.52f)
                if (sheenPhase > 0f && sheenPhase < 1f) {
                    val sx = -60f + 185f * sheenPhase
                    canvas.save()
                    canvas.clipPath(bellyPath)
                    canvas.skew(-0.34f, 0f)
                    sheenPaint.shader = LinearGradient(
                        sx, 20f, sx + 34f, 20f,
                        intArrayOf(
                            Color.TRANSPARENT,
                            Color.argb(120, 238, 248, 255),
                            Color.TRANSPARENT
                        ),
                        null,
                        Shader.TileMode.CLAMP
                    )
                    canvas.drawRect(sx, 20f, sx + 34f, 114f, sheenPaint)
                    canvas.restore()
                }
            }
            canvas.restore()
        }

        // Phase 1d: Golden-amber 4-facet diamond beak ignites with overshoot spring
        val beakT = clamp01((introProgress - 0.52f) / 0.45f)
        if (beakT > 0f) {
            val overshoot = overshoot(beakT)
            canvas.save()
            val bkScale = 0.35f + 0.65f * overshoot
            canvas.scale(bkScale, bkScale, 60f, 43.2f)
            fillPaint.alpha = (255f * clamp01(beakT * 1.4f)).toInt()

            fillPaint.color = Color.parseColor("#171B21")
            canvas.drawPath(beakBack, fillPaint)
            fillPaint.color = Color.parseColor("#F8CE68")
            canvas.drawPath(beakTopRight, fillPaint)
            fillPaint.color = Color.parseColor("#F4DC8A")
            canvas.drawPath(beakTopLeft, fillPaint)
            fillPaint.color = Color.parseColor("#BD731E")
            canvas.drawPath(beakBotRight, fillPaint)
            fillPaint.color = Color.parseColor("#E7BC56")
            canvas.drawPath(beakBotLeft, fillPaint)
            canvas.restore()
        }

        canvas.restore() // end squircle clip

        // Outer metallic bevel outline (progressive draw during intro)
        strokePaint.shader = LinearGradient(
            10f, 10f, 110f, 110f,
            intArrayOf(Color.parseColor("#C3CBD4"), Color.parseColor("#4E6173"), Color.parseColor("#38BDF8")),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        strokePaint.strokeWidth = 2f
        val sqLen = squircleMeasure.length
        if (introProgress < 0.99f) {
            val drawLen = sqLen * decel(clamp01(introProgress / 0.68f))
            tempSegment.reset()
            squircleMeasure.getSegment(0f, drawLen, tempSegment, true)
            strokePaint.alpha = 235
            canvas.drawPath(tempSegment, strokePaint)
        } else {
            strokePaint.alpha = 115
            canvas.drawPath(squirclePath, strokePaint)
        }
        strokePaint.shader = null

        // Phase 2: dual-segment arctic-cyan luminescent orbit trace
        if (introProgress >= 0.65f) {
            val orbitAlpha = clamp01((introProgress - 0.65f) / 0.35f)
            val oLen = orbitMeasure.length
            val segLen = oLen * 0.21f
            strokePaint.strokeWidth = 2.3f
            strokePaint.shader = LinearGradient(
                6f, 6f, 114f, 114f,
                intArrayOf(
                    Color.parseColor("#EEF4FF"),
                    Color.parseColor("#38BDF8"),
                    Color.parseColor("#F8CE68")
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            strokePaint.alpha = (230f * orbitAlpha).toInt()
            for (offset in floatArrayOf(0f, 0.5f)) {
                val start = ((orbitProgress + offset) % 1f) * oLen
                val end = start + segLen
                tempSegment.reset()
                if (end <= oLen) {
                    orbitMeasure.getSegment(start, end, tempSegment, true)
                } else {
                    orbitMeasure.getSegment(start, oLen, tempSegment, true)
                    orbitMeasure.getSegment(0f, end - oLen, tempSegment, true)
                }
                canvas.drawPath(tempSegment, strokePaint)
            }
            strokePaint.shader = null
        }

        canvas.restore() // end emblem transform

        // Wordmark "PocketLX"
        val wordY = cy + emblemSize * 0.5f + dp(34f)
        val pWidth = wordmarkPaint.measureText(wordmarkPrefix)
        val sWidth = wordmarkPaint.measureText(wordmarkSuffix)
        val startX = cx - (pWidth + sWidth) * 0.5f
        wordmarkPaint.textAlign = Paint.Align.LEFT
        wordmarkPaint.color = prefixColor
        wordmarkPaint.alpha = (255f * clamp01(introProgress * 1.4f)).toInt()
        canvas.drawText(wordmarkPrefix, startX, wordY, wordmarkPaint)
        wordmarkPaint.color = suffixColor
        wordmarkPaint.alpha = (255f * clamp01(introProgress * 1.4f)).toInt()
        canvas.drawText(wordmarkSuffix, startX + pWidth, wordY, wordmarkPaint)

        // Subtle shimmer progress bar
        val barW = dp(164f)
        val barH = dp(3.5f)
        val barTop = wordY + dp(16f)
        barRect.set(cx - barW * 0.5f, barTop, cx + barW * 0.5f, barTop + barH)
        canvas.drawRoundRect(barRect, barH * 0.5f, barH * 0.5f, barTrackPaint)

        val segW = barW * 0.42f
        val barOffset = -segW + (barW + segW) * ((orbitProgress * 1.25f) % 1f)
        val fx0 = (barRect.left + barOffset).coerceAtLeast(barRect.left)
        val fx1 = (barRect.left + barOffset + segW).coerceAtMost(barRect.right)
        if (fx1 > fx0) {
            barFillRect.set(fx0, barTop, fx1, barTop + barH)
            barFillPaint.shader = LinearGradient(
                barRect.left + barOffset, barTop,
                barRect.left + barOffset + segW, barTop,
                intArrayOf(
                    Color.TRANSPARENT,
                    Color.parseColor("#38BDF8"),
                    Color.parseColor("#F8CE68")
                ),
                floatArrayOf(0f, 0.6f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(barFillRect, barH * 0.5f, barH * 0.5f, barFillPaint)
        }

        // Status label
        statusPaint.alpha = (220f * clamp01(introProgress * 1.4f)).toInt()
        canvas.drawText(statusText, cx, barTop + dp(24f), statusPaint)
    }

    private fun clamp01(v: Float): Float = v.coerceIn(0f, 1f)
    private fun decel(t: Float): Float = 1f - (1f - t) * (1f - t) * (1f - t)
    private fun overshoot(t: Float): Float {
        val c1 = 1.70158f
        val c3 = c1 + 1f
        val x = t - 1f
        return 1f + c3 * x * x * x + c1 * x * x
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    private fun sp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    private fun triangle(
        x1: Float, y1: Float, x2: Float, y2: Float,
        x3: Float, y3: Float, x4: Float, y4: Float
    ): Path = Path().apply {
        moveTo(x1, y1); lineTo(x2, y2); lineTo(x3, y3); lineTo(x4, y4); close()
    }

    private fun tri3(
        x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float
    ): Path = Path().apply {
        moveTo(x1, y1); lineTo(x2, y2); lineTo(x3, y3); close()
    }
}
