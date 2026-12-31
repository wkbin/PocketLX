package io.github.wkbin.pocketlx.shell

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.InputType
import android.util.AttributeSet
import android.util.TypedValue
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.abs
import kotlin.math.floor

/**
 * Hardware-accelerated Canvas terminal view backed by [VtTerminalEmulator].
 * Supports UTF-8 CJK wide glyphs, 256/TrueColor SGR, blinking cursor, scrollback,
 * alternate-screen touch scrolling, pinch-to-zoom font sizing, sticky Ctrl/Alt
 * modifiers, soft IME (including Chinese), and hardware keyboards.
 */
class TerminalEmulatorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    companion object {
        private const val MIN_FONT_SP = 9f
        private const val MAX_FONT_SP = 24f
        private const val DEFAULT_FONT_SP = 12.5f
        private const val CURSOR_BLINK_MS = 550L
        private const val CURSOR_COLOR = 0xFF38BDF8.toInt()
        private const val SCROLLBAR_COLOR = 0x6694A3B8
    }

    var emulator: VtTerminalEmulator = VtTerminalEmulator(24, 80)
        set(value) {
            field = value
            scrollOffset = 0
            recalculateGridAndResize(notify = true)
            invalidate()
        }

    var onSendBytes: ((ByteArray) -> Unit)? = null
    var onTerminalSizeChanged: ((rows: Int, cols: Int) -> Unit)? = null
    var onModifiersChanged: ((ctrl: Boolean, alt: Boolean) -> Unit)? = null
    var onLongPressMenu: (() -> Unit)? = null

    var ctrlArmed: Boolean = false
        private set
    var altArmed: Boolean = false
        private set

    var fontSizeSp: Float = DEFAULT_FONT_SP
        private set

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        color = VtTerminalEmulator.DEFAULT_FG
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = CURSOR_COLOR
    }
    private val scrollThumbRect = RectF()
    private val scrollThumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = SCROLLBAR_COLOR
    }

    private val padHPx = dp(6f)
    private val padVPx = dp(4f)
    private val normalTypeface = Typeface.MONOSPACE
    private val boldTypeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    private val italicTypeface = Typeface.create(Typeface.MONOSPACE, Typeface.ITALIC)
    private val boldItalicTypeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD_ITALIC)

    private var cellWidth = 10f
    private var cellHeight = 20f
    private var baselineOffset = 15f
    private var lastRows = 0
    private var lastCols = 0

    private var scrollOffset = 0
    private var scrollAccumPx = 0f
    private var isScaling = false

    private var cursorBlinkVisible = true
    private val blinkRunnable = object : Runnable {
        override fun run() {
            if (isAttachedToWindow && hasFocus()) {
                cursorBlinkVisible = !cursorBlinkVisible
                invalidate()
                postDelayed(this, CURSOR_BLINK_MS)
            } else {
                cursorBlinkVisible = true
            }
        }
    }

    private val charBuf = CharArray(4)

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                isScaling = true
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor
                if (factor.isFinite() && abs(factor - 1f) > 0.01f) {
                    setFontSizeSp((fontSizeSp * factor).coerceIn(MIN_FONT_SP, MAX_FONT_SP))
                }
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                isScaling = false
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                requestFocus()
                showSoftKeyboard()
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (!isScaling) {
                    onLongPressMenu?.invoke()
                }
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                if (isScaling) return false
                scrollAccumPx += distanceY
                val step = cellHeight.coerceAtLeast(12f)
                val lines = (scrollAccumPx / step).toInt()
                if (lines != 0) {
                    scrollAccumPx -= lines * step
                    if (emulator.isAlternateScreen) {
                        val key = if (lines > 0) {
                            TerminalKeyEncoder.SpecialKey.DOWN
                        } else {
                            TerminalKeyEncoder.SpecialKey.UP
                        }
                        val appMode = emulator.applicationCursorKeys
                        repeat(abs(lines).coerceAtMost(5)) {
                            sendRaw(TerminalKeyEncoder.encodeSpecialKey(key, applicationCursorKeys = appMode))
                        }
                    } else {
                        val maxScroll = emulator.scrollbackSize
                        val next = (scrollOffset - lines).coerceIn(0, maxScroll)
                        if (next != scrollOffset) {
                            scrollOffset = next
                            invalidate()
                        }
                    }
                }
                return true
            }
        }
    )

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        setBackgroundColor(VtTerminalEmulator.DEFAULT_BG)
        updateFontMetrics()
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    fun setFontSizeSp(sp: Float) {
        val clamped = sp.coerceIn(MIN_FONT_SP, MAX_FONT_SP)
        if (abs(clamped - fontSizeSp) < 0.1f) return
        fontSizeSp = clamped
        updateFontMetrics()
        recalculateGridAndResize(notify = true)
        invalidate()
    }

    fun adjustFontSize(deltaSp: Float) = setFontSizeSp(fontSizeSp + deltaSp)

    fun resetFontSize() = setFontSizeSp(DEFAULT_FONT_SP)

    private fun updateFontMetrics() {
        val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, fontSizeSp, resources.displayMetrics)
        textPaint.textSize = px
        textPaint.typeface = normalTypeface
        cellWidth = textPaint.measureText("M").coerceAtLeast(6f)
        val fm = textPaint.fontMetrics
        cellHeight = (fm.descent - fm.ascent + fm.leading).coerceAtLeast(12f)
        baselineOffset = -fm.ascent
    }

    fun currentRows(): Int = lastRows.coerceAtLeast(emulator.rows)
    fun currentCols(): Int = lastCols.coerceAtLeast(emulator.cols)

    fun scrollToBottom() {
        if (scrollOffset != 0) {
            scrollOffset = 0
            invalidate()
        }
    }

    fun toggleCtrl() {
        ctrlArmed = !ctrlArmed
        onModifiersChanged?.invoke(ctrlArmed, altArmed)
    }

    fun toggleAlt() {
        altArmed = !altArmed
        onModifiersChanged?.invoke(ctrlArmed, altArmed)
    }

    fun clearModifiers() {
        if (ctrlArmed || altArmed) {
            ctrlArmed = false
            altArmed = false
            onModifiersChanged?.invoke(false, false)
        }
    }

    private fun consumeModifiers(): Pair<Boolean, Boolean> {
        val c = ctrlArmed
        val a = altArmed
        if (c || a) {
            ctrlArmed = false
            altArmed = false
            onModifiersChanged?.invoke(false, false)
        }
        return c to a
    }

    fun sendSpecialKey(key: TerminalKeyEncoder.SpecialKey, shift: Boolean = false) {
        val (ctrl, alt) = consumeModifiers()
        scrollToBottom()
        resetBlink()
        val bytes = TerminalKeyEncoder.encodeSpecialKey(
            key = key,
            applicationCursorKeys = emulator.applicationCursorKeys,
            ctrl = ctrl,
            alt = alt,
            shift = shift
        )
        sendRaw(bytes)
    }

    fun sendTextWithModifiers(text: String) {
        val (ctrl, alt) = consumeModifiers()
        scrollToBottom()
        resetBlink()
        val bytes = TerminalKeyEncoder.encodeText(text, ctrl = ctrl, alt = alt)
        sendRaw(bytes)
    }

    fun sendDirectBytes(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        clearModifiers()
        scrollToBottom()
        resetBlink()
        sendRaw(bytes)
    }

    fun sendRaw(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        onSendBytes?.invoke(bytes)
    }

    fun notifyOutputUpdated() {
        val maxScroll = emulator.scrollbackSize
        if (scrollOffset > maxScroll) {
            scrollOffset = maxScroll
        }
        postInvalidateOnAnimation()
    }

    fun getVisibleText(): String = emulator.getVisibleText(scrollOffset)

    fun showSoftKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
    }

    fun toggleSoftKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        val imeVisible = ViewCompat.getRootWindowInsets(this)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        if (imeVisible) {
            imm.hideSoftInputFromWindow(windowToken, 0)
        } else {
            requestFocus()
            imm.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun resetBlink() {
        cursorBlinkVisible = true
        removeCallbacks(blinkRunnable)
        if (isAttachedToWindow && hasFocus()) {
            postDelayed(blinkRunnable, CURSOR_BLINK_MS)
        }
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (hasFocus()) {
            removeCallbacks(blinkRunnable)
            postDelayed(blinkRunnable, CURSOR_BLINK_MS)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(blinkRunnable)
        super.onDetachedFromWindow()
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        removeCallbacks(blinkRunnable)
        cursorBlinkVisible = true
        if (gainFocus && isAttachedToWindow) {
            postDelayed(blinkRunnable, CURSOR_BLINK_MS)
        }
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        recalculateGridAndResize(notify = true)
    }

    private fun recalculateGridAndResize(notify: Boolean) {
        val availW = width - padHPx * 2f
        val availH = height - padVPx * 2f
        if (availW <= 0f || availH <= 0f || cellWidth <= 0f || cellHeight <= 0f) return

        val cols = floor(availW / cellWidth).toInt().coerceIn(20, 500)
        val rows = floor(availH / cellHeight).toInt().coerceIn(6, 500)
        val changed = (rows != lastRows || cols != lastCols)
        lastRows = rows
        lastCols = cols
        emulator.resize(rows, cols)
        if (scrollOffset > emulator.scrollbackSize) {
            scrollOffset = emulator.scrollbackSize
        }
        if (notify && changed) {
            onTerminalSizeChanged?.invoke(rows, cols)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val snap = emulator.snapshot(scrollOffset)
        val rows = snap.rows
        val cols = snap.cols
        val focused = hasFocus()

        for (r in 0 until rows) {
            val row = snap.lines[r]
            val topY = padVPx + r * cellHeight
            val botY = topY + cellHeight
            val baseY = topY + baselineOffset

            // 1. Background pass (merge contiguous non-default bg runs)
            var c = 0
            while (c < cols) {
                val st = row.style[c].toInt()
                val inv = (st and VtTerminalEmulator.STYLE_INVERSE) != 0
                val effBg = if (inv) row.fg[c] else row.bg[c]
                if (effBg == VtTerminalEmulator.DEFAULT_BG) {
                    c++
                    continue
                }
                var end = c + 1
                while (end < cols) {
                    val est = row.style[end].toInt()
                    val einv = (est and VtTerminalEmulator.STYLE_INVERSE) != 0
                    val ebg = if (einv) row.fg[end] else row.bg[end]
                    if (ebg == effBg) end++ else break
                }
                bgPaint.color = effBg
                canvas.drawRect(
                    padHPx + c * cellWidth,
                    topY,
                    padHPx + end * cellWidth,
                    botY,
                    bgPaint
                )
                c = end
            }

            // 2. Cursor drawn beneath glyph when solid
            val drawCursorHere = snap.cursorVisible && r == snap.cursorRow && snap.cursorCol in 0 until cols
            if (drawCursorHere && (!focused || cursorBlinkVisible)) {
                val cx = padHPx + snap.cursorCol * cellWidth
                val cw = if ((row.style[snap.cursorCol].toInt() and VtTerminalEmulator.STYLE_WIDE_LEAD) != 0) {
                    cellWidth * 2f
                } else {
                    cellWidth
                }
                if (focused) {
                    cursorPaint.style = Paint.Style.FILL
                    cursorPaint.alpha = 215
                    canvas.drawRect(cx, topY, cx + cw, botY, cursorPaint)
                } else {
                    cursorPaint.style = Paint.Style.STROKE
                    cursorPaint.strokeWidth = dp(1.2f)
                    cursorPaint.alpha = 200
                    canvas.drawRect(cx + 0.5f, topY + 0.5f, cx + cw - 0.5f, botY - 0.5f, cursorPaint)
                }
            }

            // 3. Glyph + decoration pass
            c = 0
            while (c < cols) {
                val st = row.style[c].toInt()
                if ((st and VtTerminalEmulator.STYLE_WIDE_TRAIL) != 0) {
                    c++
                    continue
                }
                val isWide = (st and VtTerminalEmulator.STYLE_WIDE_LEAD) != 0
                val cp = row.codepoints[c]
                val inv = (st and VtTerminalEmulator.STYLE_INVERSE) != 0
                val isCursorCell = drawCursorHere && focused && cursorBlinkVisible && c == snap.cursorCol
                var fg = if (inv) row.bg[c] else row.fg[c]
                if (isCursorCell) {
                    fg = VtTerminalEmulator.DEFAULT_BG
                }
                val x = padHPx + c * cellWidth
                val w = if (isWide) cellWidth * 2f else cellWidth

                if (cp > 0 && cp != ' '.code && (st and VtTerminalEmulator.STYLE_INVISIBLE) == 0) {
                    val bold = (st and VtTerminalEmulator.STYLE_BOLD) != 0
                    val italic = (st and VtTerminalEmulator.STYLE_ITALIC) != 0
                    textPaint.typeface = when {
                        bold && italic -> boldItalicTypeface
                        bold -> boldTypeface
                        italic -> italicTypeface
                        else -> normalTypeface
                    }
                    textPaint.color = fg
                    textPaint.alpha = if ((st and VtTerminalEmulator.STYLE_DIM) != 0) 155 else 255
                    val charCount = Character.toChars(cp, charBuf, 0)
                    canvas.drawText(charBuf, 0, charCount, x, baseY, textPaint)
                }

                if ((st and VtTerminalEmulator.STYLE_UNDERLINE) != 0) {
                    linePaint.color = fg
                    linePaint.strokeWidth = dp(1f)
                    val uy = botY - dp(1.5f)
                    canvas.drawLine(x, uy, x + w, uy, linePaint)
                }
                if ((st and VtTerminalEmulator.STYLE_STRIKE) != 0) {
                    linePaint.color = fg
                    linePaint.strokeWidth = dp(1f)
                    val sy = topY + cellHeight * 0.52f
                    canvas.drawLine(x, sy, x + w, sy, linePaint)
                }

                c += if (isWide) 2 else 1
            }
        }

        // 4. Subtle scrollbar thumb when scrolled up
        if (snap.scrollbackSize > 0 && snap.scrollOffset > 0) {
            val totalLines = (snap.scrollbackSize + rows).toFloat()
            val trackH = height.toFloat() - padVPx * 2f
            val thumbH = (trackH * (rows / totalLines)).coerceAtLeast(dp(24f))
            val fraction = 1f - (snap.scrollOffset.toFloat() / snap.scrollbackSize.toFloat())
            val thumbTop = padVPx + fraction * (trackH - thumbH)
            val thumbW = dp(3.5f)
            scrollThumbRect.set(
                width - thumbW - dp(2f),
                thumbTop,
                width - dp(2f),
                thumbTop + thumbH
            )
            canvas.drawRoundRect(scrollThumbRect, thumbW, thumbW, scrollThumbPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (!scaleDetector.isInProgress) {
            gestureDetector.onTouchEvent(event)
        }
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            scrollAccumPx = 0f
            isScaling = false
        }
        return true
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_NULL
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (!text.isNullOrEmpty()) {
                    sendTextWithModifiers(text.toString())
                }
                return true
            }

            override fun finishComposingText(): Boolean = true

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (beforeLength > 0) {
                    scrollToBottom()
                    resetBlink()
                    repeat(beforeLength) {
                        sendRaw(byteArrayOf(0x7F))
                    }
                    return true
                }
                return super.deleteSurroundingText(beforeLength, afterLength)
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (handleKeyEvent(event)) return true
                } else if (event.action == KeyEvent.ACTION_MULTIPLE && event.characters != null) {
                    sendTextWithModifiers(event.characters)
                    return true
                }
                return super.sendKeyEvent(event)
            }

            override fun performEditorAction(editorAction: Int): Boolean {
                sendSpecialKey(TerminalKeyEncoder.SpecialKey.ENTER)
                return true
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (handleKeyEvent(event)) return true
        return super.onKeyDown(keyCode, event)
    }

    private fun handleKeyEvent(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        val hwCtrl = event.isCtrlPressed
        val hwAlt = event.isAltPressed
        val shift = event.isShiftPressed
        val appMode = emulator.applicationCursorKeys

        val special = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> TerminalKeyEncoder.SpecialKey.UP
            KeyEvent.KEYCODE_DPAD_DOWN -> TerminalKeyEncoder.SpecialKey.DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> TerminalKeyEncoder.SpecialKey.LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> TerminalKeyEncoder.SpecialKey.RIGHT
            KeyEvent.KEYCODE_MOVE_HOME -> TerminalKeyEncoder.SpecialKey.HOME
            KeyEvent.KEYCODE_MOVE_END -> TerminalKeyEncoder.SpecialKey.END
            KeyEvent.KEYCODE_PAGE_UP -> TerminalKeyEncoder.SpecialKey.PAGE_UP
            KeyEvent.KEYCODE_PAGE_DOWN -> TerminalKeyEncoder.SpecialKey.PAGE_DOWN
            KeyEvent.KEYCODE_INSERT -> TerminalKeyEncoder.SpecialKey.INSERT
            KeyEvent.KEYCODE_FORWARD_DEL -> TerminalKeyEncoder.SpecialKey.DELETE
            KeyEvent.KEYCODE_ESCAPE -> TerminalKeyEncoder.SpecialKey.ESC
            KeyEvent.KEYCODE_TAB -> TerminalKeyEncoder.SpecialKey.TAB
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> TerminalKeyEncoder.SpecialKey.ENTER
            KeyEvent.KEYCODE_DEL -> TerminalKeyEncoder.SpecialKey.BACKSPACE
            KeyEvent.KEYCODE_F1 -> TerminalKeyEncoder.SpecialKey.F1
            KeyEvent.KEYCODE_F2 -> TerminalKeyEncoder.SpecialKey.F2
            KeyEvent.KEYCODE_F3 -> TerminalKeyEncoder.SpecialKey.F3
            KeyEvent.KEYCODE_F4 -> TerminalKeyEncoder.SpecialKey.F4
            KeyEvent.KEYCODE_F5 -> TerminalKeyEncoder.SpecialKey.F5
            KeyEvent.KEYCODE_F6 -> TerminalKeyEncoder.SpecialKey.F6
            KeyEvent.KEYCODE_F7 -> TerminalKeyEncoder.SpecialKey.F7
            KeyEvent.KEYCODE_F8 -> TerminalKeyEncoder.SpecialKey.F8
            KeyEvent.KEYCODE_F9 -> TerminalKeyEncoder.SpecialKey.F9
            KeyEvent.KEYCODE_F10 -> TerminalKeyEncoder.SpecialKey.F10
            KeyEvent.KEYCODE_F11 -> TerminalKeyEncoder.SpecialKey.F11
            KeyEvent.KEYCODE_F12 -> TerminalKeyEncoder.SpecialKey.F12
            else -> null
        }

        if (special != null) {
            val (sCtrl, sAlt) = consumeModifiers()
            scrollToBottom()
            resetBlink()
            sendRaw(
                TerminalKeyEncoder.encodeSpecialKey(
                    key = special,
                    applicationCursorKeys = appMode,
                    ctrl = hwCtrl || sCtrl,
                    alt = hwAlt || sAlt,
                    shift = shift
                )
            )
            return true
        }

        val unicode = event.getUnicodeChar(event.metaState and (KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK).inv())
        if (unicode > 0) {
            val (sCtrl, sAlt) = consumeModifiers()
            scrollToBottom()
            resetBlink()
            sendRaw(
                TerminalKeyEncoder.encodeChar(
                    codePoint = unicode,
                    ctrl = hwCtrl || sCtrl,
                    alt = hwAlt || sAlt
                )
            )
            return true
        }

        if (hwCtrl || ctrlArmed) {
            val letter = when (keyCode) {
                in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> 'a'.code + (keyCode - KeyEvent.KEYCODE_A)
                else -> 0
            }
            if (letter > 0) {
                val (_, sAlt) = consumeModifiers()
                scrollToBottom()
                resetBlink()
                sendRaw(TerminalKeyEncoder.encodeChar(letter, ctrl = true, alt = hwAlt || sAlt))
                return true
            }
        }
        return false
    }
}
