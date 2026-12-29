package io.github.wkbin.pocketlx.ime

import android.content.Context
import android.text.Selection
import android.view.KeyEvent
import android.view.View
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImePreeditUtf8Test {

    private class RecordingImeSink : LxInputConnection.ImeSink {
        data class PreeditEvent(val text: String, val cursorBegin: Int, val cursorEnd: Int)
        data class KeyEventCall(val keycode: Int, val pressed: Boolean, val modifiers: Int)

        val preedits = mutableListOf<PreeditEvent>()
        val commits = mutableListOf<String>()
        val keys = mutableListOf<KeyEventCall>()

        override fun onPreedit(text: String, cursorBegin: Int, cursorEnd: Int) {
            preedits.add(PreeditEvent(text, cursorBegin, cursorEnd))
        }

        override fun onCommit(text: String) {
            commits.add(text)
        }

        override fun onKey(linuxKeycode: Int, pressed: Boolean, modifiers: Int) {
            keys.add(KeyEventCall(linuxKeycode, pressed, modifiers))
        }
    }

    @Test
    fun preeditEmitsUtf8ByteOffsetsAndComposingDelDeletesPrecedingChar() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val view = View(ctx)
        val sink = RecordingImeSink()
        val ic = LxInputConnection(view, sink)

        // "你好a" = 3 + 3 + 1 = 7 UTF-8 bytes
        assertTrue(ic.setComposingText("你好a", 1))
        assertTrue(ic.isComposing())
        assertEquals(RecordingImeSink.PreeditEvent("你好a", 7, 7), sink.preedits.last())

        // Move selection to UTF-16 index 2 (after "你好") and refresh composing region -> UTF-8 byte offset 6, 6
        val editable = ic.editable!!
        Selection.setSelection(editable, 2, 2)
        assertTrue(ic.setComposingRegion(0, 3))
        assertEquals(RecordingImeSink.PreeditEvent("你好a", 6, 6), sink.preedits.last())

        // Pressing DEL while composing deletes '好' (preceding char at cursor 2) and updates preedit to "你a" (cursor at 3)
        assertTrue(ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL)))
        assertTrue(ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL)))
        assertEquals("你a", editable.toString())
        assertTrue(ic.isComposing())
        assertEquals(RecordingImeSink.PreeditEvent("你a", 3, 3), sink.preedits.last())
        assertTrue("Composing DEL must not emit raw Linux Backspace", sink.keys.isEmpty())

        // Commit clears composing
        assertTrue(ic.commitText("你好a", 1))
        assertFalse(ic.isComposing())
        assertEquals(RecordingImeSink.PreeditEvent("", 0, 0), sink.preedits.last())
        assertEquals(listOf("你好a"), sink.commits)
    }
}
