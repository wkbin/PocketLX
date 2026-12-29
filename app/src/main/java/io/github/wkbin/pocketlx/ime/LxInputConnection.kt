package io.github.wkbin.pocketlx.ime

import android.text.Editable
import android.text.Selection
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import io.github.wkbin.pocketlx.display.DesktopSurfaceController

/**
 * InputConnection bridging Android IME composing/commit events (Chinese Pinyin,
 * Wubi, Stroke, Voice, and physical-keyboard IMEs) to PocketLX's Wayland
 * text-input-v3 and X11 XIM (/tmp/.pocketlx_ime) pipeline.
 */
class LxInputConnection(
    targetView: View,
    private val sink: ImeSink
) : BaseInputConnection(targetView, true) {

    interface ImeSink {
        fun onPreedit(text: String, cursorBegin: Int, cursorEnd: Int)
        fun onCommit(text: String)
        fun onKey(linuxKeycode: Int, pressed: Boolean, modifiers: Int)
    }

    class DesktopSurfaceImeSink(
        private val controllerProvider: () -> DesktopSurfaceController?
    ) : ImeSink {
        override fun onPreedit(text: String, cursorBegin: Int, cursorEnd: Int) {
            controllerProvider()?.injectTextPreedit(text, cursorBegin, cursorEnd)
        }

        override fun onCommit(text: String) {
            controllerProvider()?.injectTextCommit(text)
        }

        override fun onKey(linuxKeycode: Int, pressed: Boolean, modifiers: Int) {
            controllerProvider()?.injectKey(linuxKeycode, pressed, modifiers)
        }
    }

    companion object {
        const val LINUX_KEY_ESC = 1
        const val LINUX_KEY_BACKSPACE = 14
        const val LINUX_KEY_TAB = 15
        const val LINUX_KEY_ENTER = 28
        const val LINUX_KEY_UP = 103
        const val LINUX_KEY_LEFT = 105
        const val LINUX_KEY_RIGHT = 106
        const val LINUX_KEY_DOWN = 108
        const val LINUX_KEY_DELETE = 111

        const val MOD_SHIFT = 1 shl 0
        const val MOD_CAPS = 1 shl 1
        const val MOD_CTRL = 1 shl 2
        const val MOD_ALT = 1 shl 3
        const val MOD_SUPER = 1 shl 6

        private const val MAX_EDITABLE_LENGTH = 512
        private const val MAX_DELETE_BATCH = 64

        fun extractModifiers(event: KeyEvent): Int {
            var mods = 0
            if (event.isShiftPressed) mods = mods or MOD_SHIFT
            if (event.isCapsLockOn) mods = mods or MOD_CAPS
            if (event.isCtrlPressed) mods = mods or MOD_CTRL
            if (event.isAltPressed) mods = mods or MOD_ALT
            if (event.isMetaPressed) mods = mods or MOD_SUPER
            return mods
        }
    }

    @Volatile
    private var composingActive = false
    private var delConsumedWhileComposing = false

    fun isComposing(): Boolean = composingActive

    override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
        val ok = super.setComposingText(text, newCursorPosition)
        syncComposingFromEditable()
        return ok
    }

    override fun setComposingRegion(start: Int, end: Int): Boolean {
        val ok = super.setComposingRegion(start, end)
        syncComposingFromEditable()
        return ok
    }

    override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
        val wasComposing = composingActive
        composingActive = false
        val ok = super.commitText(text, newCursorPosition)
        if (wasComposing) {
            sink.onPreedit("", 0, 0)
        }
        val committed = text?.toString().orEmpty()
        if (committed.isNotEmpty()) {
            sink.onCommit(committed)
        }
        trimEditableIfNeeded()
        return ok
    }

    override fun finishComposingText(): Boolean {
        val remaining = readComposingText()
        val wasComposing = composingActive
        composingActive = false
        val ok = super.finishComposingText()
        if (wasComposing) {
            sink.onPreedit("", 0, 0)
            if (remaining.isNotEmpty()) {
                sink.onCommit(remaining)
            }
        }
        trimEditableIfNeeded()
        return ok
    }

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
        val ok = super.deleteSurroundingText(beforeLength, afterLength)
        emitDeletes(beforeLength, afterLength)
        return ok
    }

    override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
        val ok = super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
        emitDeletes(beforeLength, afterLength)
        return ok
    }

    @Suppress("DEPRECATION")
    private fun extractMultipleCharacters(event: KeyEvent): String? {
        if (event.action == KeyEvent.ACTION_MULTIPLE && event.keyCode == KeyEvent.KEYCODE_UNKNOWN) {
            return event.characters
        }
        return null
    }

    override fun sendKeyEvent(event: KeyEvent): Boolean {
        val multiChars = extractMultipleCharacters(event)
        if (!multiChars.isNullOrEmpty()) {
            if (composingActive) {
                composingActive = false
                sink.onPreedit("", 0, 0)
            }
            sink.onCommit(multiChars)
            return true
        }

        val pressed = when (event.action) {
            KeyEvent.ACTION_DOWN -> true
            KeyEvent.ACTION_UP -> false
            else -> return super.sendKeyEvent(event)
        }
        val mods = extractModifiers(event)

        when (event.keyCode) {
            KeyEvent.KEYCODE_DEL -> {
                val content = editable
                val compStart = if (content != null) getComposingSpanStart(content) else -1
                val compEnd = if (content != null) getComposingSpanEnd(content) else -1
                if (composingActive || compStart >= 0) {
                    if (pressed) {
                        delConsumedWhileComposing = true
                        if (content != null && compStart >= 0 && compEnd > compStart) {
                            val selStart = Selection.getSelectionStart(content)
                            val selEnd = Selection.getSelectionEnd(content)
                            if (selStart >= 0 && selEnd > selStart) {
                                val delStart = selStart.coerceIn(compStart, compEnd)
                                val delEnd = selEnd.coerceIn(delStart, compEnd)
                                if (delEnd > delStart) {
                                    content.delete(delStart, delEnd)
                                }
                            } else {
                                val cursor = if (selStart >= 0) selStart.coerceIn(compStart, compEnd) else compEnd
                                if (cursor > compStart) {
                                    val cp = Character.codePointBefore(content, cursor)
                                    val delStart = (cursor - Character.charCount(cp)).coerceAtLeast(compStart)
                                    content.delete(delStart, cursor)
                                }
                            }
                            val newStart = getComposingSpanStart(content)
                            val newEnd = getComposingSpanEnd(content)
                            if (newStart < 0 || newEnd <= newStart) {
                                composingActive = false
                                removeComposingSpans(content)
                                sink.onPreedit("", 0, 0)
                            } else {
                                syncComposingFromEditable()
                            }
                        } else {
                            composingActive = false
                            if (content != null) {
                                removeComposingSpans(content)
                            }
                            sink.onPreedit("", 0, 0)
                        }
                    } else {
                        delConsumedWhileComposing = false
                    }
                    return true
                }
                if (!pressed && delConsumedWhileComposing) {
                    delConsumedWhileComposing = false
                    return true
                }
                sink.onKey(LINUX_KEY_BACKSPACE, pressed, mods)
                return true
            }

            KeyEvent.KEYCODE_FORWARD_DEL -> {
                if (!composingActive) {
                    sink.onKey(LINUX_KEY_DELETE, pressed, mods)
                    return true
                }
            }

            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (composingActive) {
                    if (pressed) {
                        finishComposingText()
                    }
                    return true
                }
                sink.onKey(LINUX_KEY_ENTER, pressed, mods)
                return true
            }

            KeyEvent.KEYCODE_TAB -> {
                if (!composingActive) {
                    sink.onKey(LINUX_KEY_TAB, pressed, mods)
                    return true
                }
            }

            KeyEvent.KEYCODE_ESCAPE -> {
                if (composingActive && pressed) {
                    composingActive = false
                    editable?.let { removeComposingSpans(it) }
                    sink.onPreedit("", 0, 0)
                    return true
                }
                sink.onKey(LINUX_KEY_ESC, pressed, mods)
                return true
            }

            KeyEvent.KEYCODE_DPAD_UP -> {
                if (!composingActive) {
                    sink.onKey(LINUX_KEY_UP, pressed, mods)
                    return true
                }
            }

            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (!composingActive) {
                    sink.onKey(LINUX_KEY_DOWN, pressed, mods)
                    return true
                }
            }

            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (!composingActive) {
                    sink.onKey(LINUX_KEY_LEFT, pressed, mods)
                    return true
                }
            }

            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (!composingActive) {
                    sink.onKey(LINUX_KEY_RIGHT, pressed, mods)
                    return true
                }
            }
        }

        // Software IMEs (or keyboards sending digits/punctuation via KeyEvent)
        if (pressed && !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed) {
            val ch = event.unicodeChar
            if (ch >= 0x20 && ch != 0x7F && !composingActive) {
                sink.onCommit(String(Character.toChars(ch)))
                return true
            }
        }

        return super.sendKeyEvent(event)
    }

    override fun performEditorAction(editorAction: Int): Boolean {
        if (composingActive) {
            finishComposingText()
        }
        sink.onKey(LINUX_KEY_ENTER, true, 0)
        sink.onKey(LINUX_KEY_ENTER, false, 0)
        return true
    }

    override fun closeConnection() {
        delConsumedWhileComposing = false
        if (composingActive) {
            composingActive = false
            sink.onPreedit("", 0, 0)
        }
        super.closeConnection()
    }

    private fun syncComposingFromEditable() {
        val content: Editable = editable ?: run {
            if (composingActive) {
                composingActive = false
                sink.onPreedit("", 0, 0)
            }
            return
        }
        val start = getComposingSpanStart(content)
        val end = getComposingSpanEnd(content)
        if (start < 0 || end <= start) {
            if (composingActive) {
                composingActive = false
                sink.onPreedit("", 0, 0)
            }
            return
        }
        val composing = content.subSequence(start, end).toString()
        val selStart = Selection.getSelectionStart(content)
        val selEnd = Selection.getSelectionEnd(content)
        val charBegin = if (selStart >= 0) (selStart - start).coerceIn(0, composing.length) else composing.length
        val charEnd = if (selEnd >= 0) (selEnd - start).coerceIn(charBegin, composing.length) else charBegin

        val byteBegin = composing.substring(0, charBegin).toByteArray(Charsets.UTF_8).size
        val byteEnd = if (charEnd == charBegin) {
            byteBegin
        } else {
            composing.substring(0, charEnd).toByteArray(Charsets.UTF_8).size
        }

        composingActive = composing.isNotEmpty()
        sink.onPreedit(composing, byteBegin, byteEnd)
    }

    private fun readComposingText(): String {
        val content = editable ?: return ""
        val start = getComposingSpanStart(content)
        val end = getComposingSpanEnd(content)
        if (start < 0 || end <= start) return ""
        return content.subSequence(start, end).toString()
    }

    private fun emitDeletes(beforeLength: Int, afterLength: Int) {
        val before = beforeLength.coerceIn(0, MAX_DELETE_BATCH)
        val after = afterLength.coerceIn(0, MAX_DELETE_BATCH)
        for (i in 0 until before) {
            sink.onKey(LINUX_KEY_BACKSPACE, true, 0)
            sink.onKey(LINUX_KEY_BACKSPACE, false, 0)
        }
        for (i in 0 until after) {
            sink.onKey(LINUX_KEY_DELETE, true, 0)
            sink.onKey(LINUX_KEY_DELETE, false, 0)
        }
    }

    private fun trimEditableIfNeeded() {
        val content = editable ?: return
        if (content.length <= MAX_EDITABLE_LENGTH) return
        val compStart = getComposingSpanStart(content)
        val deleteEnd = if (compStart >= 0) {
            compStart.coerceAtMost(content.length - 64)
        } else {
            content.length - 64
        }
        if (deleteEnd > 0) {
            content.delete(0, deleteEnd)
        }
    }
}
