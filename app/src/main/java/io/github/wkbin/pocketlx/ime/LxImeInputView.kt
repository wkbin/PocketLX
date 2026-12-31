package io.github.wkbin.pocketlx.ime

import android.content.Context
import android.text.InputType
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import io.github.wkbin.pocketlx.display.DesktopSurfaceController
import io.github.wkbin.pocketlx.input.KeycodeMap

/**
 * Focusable text-editor bridge View enabling full Android IME composition
 * (Chinese Pinyin / Wubi / Stroke / Voice) for the Linux desktop surface.
 *
 * Intentionally uses TYPE_CLASS_TEXT without TYPE_TEXT_FLAG_NO_SUGGESTIONS so
 * Chinese IMEs keep candidate/composing bars enabled.
 */
class LxImeInputView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var surfaceController: DesktopSurfaceController? = null
    private var customSink: LxInputConnection.ImeSink? = null
    private var activeInputConnection: LxInputConnection? = null

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    fun setSurfaceController(controller: DesktopSurfaceController?) {
        surfaceController = controller
    }

    fun setImeSink(sink: LxInputConnection.ImeSink?) {
        customSink = sink
    }

    fun isComposing(): Boolean = activeInputConnection?.isComposing() == true

    fun showIme(): Boolean {
        requestFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            ?: return false
        imm.restartInput(this)
        return imm.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
    }

    fun hideIme(): Boolean {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            ?: return false
        return imm.hideSoftInputFromWindow(windowToken, 0)
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        // Full text class without TYPE_TEXT_FLAG_NO_SUGGESTIONS to keep Chinese
        // candidate prediction and composing bars active.
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_ACTION_NONE
        outAttrs.initialSelStart = 0
        outAttrs.initialSelEnd = 0

        val sink = customSink ?: LxInputConnection.DesktopSurfaceImeSink { surfaceController }
        return LxInputConnection(this, sink).also {
            activeInputConnection = it
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (KeycodeMap.isAndroidSystemKey(keyCode)) {
            return super.onKeyDown(keyCode, event)
        }
        val conn = activeInputConnection
        if (conn != null && conn.sendKeyEvent(event)) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (KeycodeMap.isAndroidSystemKey(keyCode)) {
            return super.onKeyUp(keyCode, event)
        }
        val conn = activeInputConnection
        if (conn != null && conn.sendKeyEvent(event)) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onDetachedFromWindow() {
        activeInputConnection?.closeConnection()
        activeInputConnection = null
        super.onDetachedFromWindow()
    }
}
