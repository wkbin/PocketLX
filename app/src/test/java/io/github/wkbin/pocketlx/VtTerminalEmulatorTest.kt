package io.github.wkbin.pocketlx

import io.github.wkbin.pocketlx.shell.TerminalKeyEncoder
import io.github.wkbin.pocketlx.shell.VtTerminalEmulator
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VtTerminalEmulatorTest {

    @Test
    fun decodesSplitUtf8AndHandlesWideCjkCellsAndOverwrite() {
        val term = VtTerminalEmulator(initialRows = 4, initialCols = 10)
        val utf8 = "你好世界!".toByteArray(Charsets.UTF_8)
        // Feed 1 byte at a time to verify streaming multi-byte UTF-8 decoding
        for (b in utf8) {
            term.feed(byteArrayOf(b), 1)
        }
        val snap = term.snapshot()
        assertEquals('你'.code, snap.lines[0].codepoints[0])
        assertTrue((snap.lines[0].style[0].toInt() and VtTerminalEmulator.STYLE_WIDE_LEAD) != 0)
        assertTrue((snap.lines[0].style[1].toInt() and VtTerminalEmulator.STYLE_WIDE_TRAIL) != 0)
        assertEquals('!'.code, snap.lines[0].codepoints[8])

        // Overwriting the trailing half of '你' with 'X' must clear its lead half
        term.feed("\u001B[1;2HX")
        val after = term.snapshot()
        assertEquals(' '.code, after.lines[0].codepoints[0])
        assertEquals('X'.code, after.lines[0].codepoints[1])

        // Wide char at rightmost column wraps cleanly to the next row
        term.reset()
        term.feed("\u001B[1;10H中")
        val wrapped = term.snapshot()
        assertEquals(' '.code, wrapped.lines[0].codepoints[9])
        assertEquals('中'.code, wrapped.lines[1].codepoints[0])
    }

    @Test
    fun handlesCursorMovementDelayedWrapAndScrollMargins() {
        val term = VtTerminalEmulator(initialRows = 5, initialCols = 10)
        term.feed("1234567890")
        // Delayed wrap: cursor stays at col 9 without advancing to row 1 yet
        val beforeNext = term.snapshot()
        assertEquals(0, beforeNext.cursorRow)
        assertEquals(9, beforeNext.cursorCol)
        term.feed("A")
        val afterNext = term.snapshot()
        assertEquals(1, afterNext.cursorRow)
        assertEquals('A'.code, afterNext.lines[1].codepoints[0])

        // DECSTBM scroll region rows 2..4
        term.reset()
        term.feed("HDR\r\nL1\r\nL2\r\nL3\r\nFTR")
        term.feed("\u001B[2;4r")
        term.feed("\u001B[4;1H\r\nL4")
        val region = term.snapshot()
        assertEquals("HDR", term.getVisibleText().lines()[0])
        assertEquals("L2", term.getVisibleText().lines()[1])
        assertEquals("L3", term.getVisibleText().lines()[2])
        assertEquals("L4", term.getVisibleText().lines()[3])
        assertEquals("FTR", term.getVisibleText().lines()[4])
        assertEquals(3, region.cursorRow)

        // Reverse index at top margin scrolls region down
        term.feed("\u001B[2;1H\u001BMNEW")
        assertEquals("HDR", term.getVisibleText().lines()[0])
        assertEquals("NEW", term.getVisibleText().lines()[1])
        assertEquals("FTR", term.getVisibleText().lines()[4])
    }

    @Test
    fun alternateScreenRestoresPrimaryContentAndCursor() {
        val term = VtTerminalEmulator(initialRows = 6, initialCols = 20)
        term.feed("primary-line\r\nsecond-line")
        term.feed("\u001B[?1049h")
        assertTrue(term.isAlternateScreen)
        term.feed("\u001B[1;1Hvim-buffer")
        assertTrue(term.getVisibleText().startsWith("vim-buffer"))

        term.feed("\u001B[?1049l")
        assertFalse(term.isAlternateScreen)
        val restored = term.getVisibleText()
        assertTrue(restored.contains("primary-line"))
        assertTrue(restored.contains("second-line"))
        assertFalse(restored.contains("vim-buffer"))
        val snap = term.snapshot()
        assertEquals(1, snap.cursorRow)
        assertEquals(11, snap.cursorCol)
    }

    @Test
    fun parsesAnsi16Ansi256AndTrueColorSgrIncludingColonForms() {
        val term = VtTerminalEmulator(initialRows = 2, initialCols = 20)
        // Bold + bright red fg (91) + 256-color bg (21)
        term.feed("\u001B[1;91;48;5;21mA")
        // TrueColor semicolon form
        term.feed("\u001B[0;38;2;10;20;30;48;2;40;50;60mB")
        // TrueColor colon form (38:2::R:G:B)
        term.feed("\u001B[0;38:2::200:100:50;4mC")

        val row = term.snapshot().lines[0]
        assertEquals('A'.code, row.codepoints[0])
        assertTrue((row.style[0].toInt() and VtTerminalEmulator.STYLE_BOLD) != 0)
        assertEquals(VtTerminalEmulator.ANSI_256_COLORS[9], row.fg[0])
        assertEquals(VtTerminalEmulator.ANSI_256_COLORS[21], row.bg[0])

        assertEquals('B'.code, row.codepoints[1])
        assertEquals(0xFF0A141E.toInt(), row.fg[1])
        assertEquals(0xFF28323C.toInt(), row.bg[1])

        assertEquals('C'.code, row.codepoints[2])
        assertEquals(0xFFC86432.toInt(), row.fg[2])
        assertTrue((row.style[2].toInt() and VtTerminalEmulator.STYLE_UNDERLINE) != 0)
    }

    @Test
    fun handlesEraseEditDecGraphicsOscTitleDsrAndBracketedPaste() {
        val term = VtTerminalEmulator(initialRows = 4, initialCols = 20)
        var title = ""
        val responses = mutableListOf<String>()
        term.onTitleChanged = { title = it }
        term.onResponse = { responses.add(String(it, Charsets.US_ASCII)) }

        term.feed("\u001B]0;root@arch:~\u0007")
        assertEquals("root@arch:~", title)

        term.feed("\u001B[2;5H")
        term.feed("\u001B[6n")
        assertEquals(listOf("\u001B[2;5R"), responses)

        term.feed("\u001B[?2004h")
        assertTrue(term.bracketedPasteMode)

        // DEC Special Graphics box drawing
        term.reset()
        term.feed("\u001B(0lqqk\u001B(B")
        assertEquals("┌──┐", term.getVisibleText())

        // Insert / delete chars
        term.reset()
        term.feed("ABCDE")
        term.feed("\u001B[1;3H\u001B[1@X")
        assertEquals("ABXCDE", term.getVisibleText())
        term.feed("\u001B[1;2H\u001B[2P")
        assertEquals("ACDE", term.getVisibleText())

        // Wide CJK erase/edit must never leave orphaned lead/trail flags
        fun assertNoOrphanWide(row: VtTerminalEmulator.TermRow? = null) {
            val snapRow = term.snapshot().lines[0]
            for (c in snapRow.style.indices) {
                val st = snapRow.style[c].toInt()
                if ((st and VtTerminalEmulator.STYLE_WIDE_LEAD) != 0) {
                    assertTrue(c + 1 < snapRow.style.size)
                    assertTrue((snapRow.style[c + 1].toInt() and VtTerminalEmulator.STYLE_WIDE_TRAIL) != 0)
                }
                if ((st and VtTerminalEmulator.STYLE_WIDE_TRAIL) != 0) {
                    assertTrue(c > 0)
                    assertTrue((snapRow.style[c - 1].toInt() and VtTerminalEmulator.STYLE_WIDE_LEAD) != 0)
                }
            }
        }
        // EL starting at trailing half of wide char clears its lead half
        term.reset()
        term.feed("你好世界")
        term.feed("\u001B[1;2H\u001B[0K")
        assertNoOrphanWide()
        assertEquals(' '.code, term.snapshot().lines[0].codepoints[0])

        // ECH ending on lead half of wide char clears its trailing half
        term.reset()
        term.feed("你好世界")
        term.feed("\u001B[1;3H\u001B[1X")
        assertNoOrphanWide()
        assertEquals(' '.code, term.snapshot().lines[0].codepoints[3])

        // ICH at trailing half and pushing wide lead past right margin
        term.reset()
        term.feed("你好世界")
        term.feed("\u001B[1;2H\u001B[1@")
        assertNoOrphanWide()

        // DCH starting at trailing half
        term.reset()
        term.feed("你好世界")
        term.feed("\u001B[1;2H\u001B[2P")
        assertNoOrphanWide()
    }

    @Test
    fun encodesSpecialKeysModifiersAndBracketedPaste() {
        assertArrayEquals("\u001B[A".toByteArray(), TerminalKeyEncoder.encodeSpecialKey(TerminalKeyEncoder.SpecialKey.UP, applicationCursorKeys = false))
        assertArrayEquals("\u001BOA".toByteArray(), TerminalKeyEncoder.encodeSpecialKey(TerminalKeyEncoder.SpecialKey.UP, applicationCursorKeys = true))
        assertArrayEquals("\u001B[1;5C".toByteArray(), TerminalKeyEncoder.encodeSpecialKey(TerminalKeyEncoder.SpecialKey.RIGHT, ctrl = true))
        assertArrayEquals("\u001B[5~".toByteArray(), TerminalKeyEncoder.encodeSpecialKey(TerminalKeyEncoder.SpecialKey.PAGE_UP))
        assertArrayEquals("\u001B[6~".toByteArray(), TerminalKeyEncoder.encodeSpecialKey(TerminalKeyEncoder.SpecialKey.PAGE_DOWN))
        assertArrayEquals("\u001BOP".toByteArray(), TerminalKeyEncoder.encodeSpecialKey(TerminalKeyEncoder.SpecialKey.F1))
        assertArrayEquals("\u001B[24~".toByteArray(), TerminalKeyEncoder.encodeSpecialKey(TerminalKeyEncoder.SpecialKey.F12))
        assertArrayEquals(byteArrayOf(0x03), TerminalKeyEncoder.encodeChar('c'.code, ctrl = true))
        assertArrayEquals(byteArrayOf(0x1B, 'x'.code.toByte()), TerminalKeyEncoder.encodeChar('x'.code, alt = true))
        assertArrayEquals(
            "\u001B[200~hello\rworld\u001B[201~".toByteArray(),
            TerminalKeyEncoder.encodePaste("hello\nworld", bracketedPaste = true)
        )
        assertArrayEquals(
            "hello\rworld".toByteArray(),
            TerminalKeyEncoder.encodePaste("hello\r\nworld", bracketedPaste = false)
        )
    }
}
