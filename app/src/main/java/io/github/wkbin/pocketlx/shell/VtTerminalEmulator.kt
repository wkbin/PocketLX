package io.github.wkbin.pocketlx.shell

import java.util.ArrayDeque

/**
 * Pure-Kotlin VT100 / xterm-256color / TrueColor terminal emulator with UTF-8
 * streaming decoder, East Asian wide-character grid support, alternate screen
 * buffer, scrollback, DECSTBM scroll regions, DEC Special Graphics, OSC titles,
 * bracketed paste mode, and DSR/DA query responses.
 */
class VtTerminalEmulator(
    initialRows: Int = 24,
    initialCols: Int = 80,
    val maxScrollback: Int = 2000
) {
    companion object {
        const val STYLE_BOLD: Int = 1 shl 0
        const val STYLE_DIM: Int = 1 shl 1
        const val STYLE_ITALIC: Int = 1 shl 2
        const val STYLE_UNDERLINE: Int = 1 shl 3
        const val STYLE_INVERSE: Int = 1 shl 4
        const val STYLE_INVISIBLE: Int = 1 shl 5
        const val STYLE_STRIKE: Int = 1 shl 6
        const val STYLE_WIDE_LEAD: Int = 1 shl 7
        const val STYLE_WIDE_TRAIL: Int = 1 shl 8

        const val DEFAULT_FG: Int = 0xFFE6EDF7.toInt()
        const val DEFAULT_BG: Int = 0xFF0B0F17.toInt()

        const val MODE_NONE: Int = 0
        const val MODE_NORMAL: Int = 1000
        const val MODE_BUTTON: Int = 1002
        const val MODE_ANY: Int = 1003

        // High-contrast modern dark ANSI 16-color + xterm 256-color palette
        val ANSI_256_COLORS: IntArray = buildPalette()

        private fun buildPalette(): IntArray {
            val p = IntArray(256)
            val base16 = intArrayOf(
                0xFF1E2430.toInt(), // 0 black
                0xFFF47067.toInt(), // 1 red
                0xFF57AB5A.toInt(), // 2 green
                0xFFC69026.toInt(), // 3 yellow
                0xFF539BF5.toInt(), // 4 blue
                0xFFB083F0.toInt(), // 5 magenta
                0xFF39C5CF.toInt(), // 6 cyan
                0xFFCDD9E5.toInt(), // 7 white
                0xFF636E7B.toInt(), // 8 bright black
                0xFFFF938A.toInt(), // 9 bright red
                0xFF6BC46D.toInt(), // 10 bright green
                0xFFDAAA3F.toInt(), // 11 bright yellow
                0xFF6CB6FF.toInt(), // 12 bright blue
                0xFFDCBDFB.toInt(), // 13 bright magenta
                0xFF56D4DD.toInt(), // 14 bright cyan
                0xFFFFFFFF.toInt()  // 15 bright white
            )
            System.arraycopy(base16, 0, p, 0, 16)
            val levels = intArrayOf(0, 95, 135, 175, 215, 255)
            var idx = 16
            for (r in 0..5) {
                for (g in 0..5) {
                    for (b in 0..5) {
                        p[idx++] = (0xFF shl 24) or
                            (levels[r] shl 16) or
                            (levels[g] shl 8) or
                            levels[b]
                    }
                }
            }
            for (i in 0..23) {
                val v = 8 + i * 10
                p[idx++] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
            return p
        }

        private val DEC_SPECIAL_GRAPHICS = mapOf(
            '`' to '◆'.code,
            'a' to '▒'.code,
            'b' to '␉'.code,
            'c' to '␌'.code,
            'd' to '␍'.code,
            'e' to '␊'.code,
            'f' to '°'.code,
            'g' to '±'.code,
            'h' to '␤'.code,
            'i' to '␋'.code,
            'j' to '┘'.code,
            'k' to '┐'.code,
            'l' to '┌'.code,
            'm' to '└'.code,
            'n' to '┼'.code,
            'o' to '⎺'.code,
            'p' to '⎻'.code,
            'q' to '─'.code,
            'r' to '⎼'.code,
            's' to '⎽'.code,
            't' to '├'.code,
            'u' to '┤'.code,
            'v' to '┴'.code,
            'w' to '┬'.code,
            'x' to '│'.code,
            'y' to '≤'.code,
            'z' to '≥'.code,
            '{' to 'π'.code,
            '|' to '≠'.code,
            '}' to '£'.code,
            '~' to '·'.code
        )

        fun charWidth(cp: Int): Int {
            if (cp < 0x20 || (cp in 0x7F..0x9F)) return 0
            if (cp in 0x0300..0x036F ||
                cp in 0x1AB0..0x1AFF ||
                cp in 0x1DC0..0x1DFF ||
                cp in 0x20D0..0x20FF ||
                cp in 0xFE20..0xFE2F ||
                cp == 0x200B || cp == 0x200C || cp == 0x200D || cp == 0xFEFF ||
                cp in 0xFE00..0xFE0F
            ) {
                return 0
            }
            if (cp in 0x1100..0x115F ||
                cp == 0x2329 || cp == 0x232A ||
                cp in 0x2E80..0x303E ||
                cp in 0x3040..0xA4CF ||
                cp in 0xAC00..0xD7A3 ||
                cp in 0xF900..0xFAFF ||
                cp in 0xFE10..0xFE19 ||
                cp in 0xFE30..0xFE6F ||
                cp in 0xFF00..0xFF60 ||
                cp in 0xFFE0..0xFFE6 ||
                cp in 0x1F300..0x1FAFF ||
                cp in 0x20000..0x2FFFD ||
                cp in 0x30000..0x3FFFD
            ) {
                return 2
            }
            return 1
        }
    }

    class TermRow(cols: Int, fillFg: Int = DEFAULT_FG, fillBg: Int = DEFAULT_BG) {
        var codepoints: IntArray = IntArray(cols) { ' '.code }
        var fg: IntArray = IntArray(cols) { fillFg }
        var bg: IntArray = IntArray(cols) { fillBg }
        var style: ShortArray = ShortArray(cols)
        var wrapped: Boolean = false

        fun clear(fillFg: Int = DEFAULT_FG, fillBg: Int = DEFAULT_BG, fillStyle: Int = 0) {
            codepoints.fill(' '.code)
            fg.fill(fillFg)
            bg.fill(fillBg)
            style.fill(fillStyle.toShort())
            wrapped = false
        }

        fun clearRange(from: Int, toExclusive: Int, fillFg: Int, fillBg: Int, fillStyle: Int = 0) {
            val lo = from.coerceIn(0, codepoints.size)
            val hi = toExclusive.coerceIn(lo, codepoints.size)
            if (lo > 0 && lo < codepoints.size && (style[lo].toInt() and STYLE_WIDE_TRAIL) != 0) {
                codepoints[lo - 1] = ' '.code
                style[lo - 1] = (style[lo - 1].toInt() and STYLE_WIDE_LEAD.inv()).toShort()
            }
            if (hi > lo && hi < codepoints.size && (style[hi - 1].toInt() and STYLE_WIDE_LEAD) != 0) {
                codepoints[hi] = ' '.code
                style[hi] = (style[hi].toInt() and STYLE_WIDE_TRAIL.inv()).toShort()
            }
            for (i in lo until hi) {
                codepoints[i] = ' '.code
                fg[i] = fillFg
                bg[i] = fillBg
                style[i] = fillStyle.toShort()
            }
        }

        fun resize(newCols: Int, fillFg: Int = DEFAULT_FG, fillBg: Int = DEFAULT_BG) {
            if (newCols == codepoints.size) return
            val oldCols = codepoints.size
            val newCp = IntArray(newCols) { ' '.code }
            val newFg = IntArray(newCols) { fillFg }
            val newBg = IntArray(newCols) { fillBg }
            val newSt = ShortArray(newCols)
            val copy = minOf(oldCols, newCols)
            System.arraycopy(codepoints, 0, newCp, 0, copy)
            System.arraycopy(fg, 0, newFg, 0, copy)
            System.arraycopy(bg, 0, newBg, 0, copy)
            System.arraycopy(style, 0, newSt, 0, copy)
            // Don't leave a dangling wide lead at the right edge
            if (newCols > 0 && (newSt[newCols - 1].toInt() and STYLE_WIDE_LEAD) != 0) {
                newCp[newCols - 1] = ' '.code
                newSt[newCols - 1] = 0
            }
            codepoints = newCp
            fg = newFg
            bg = newBg
            style = newSt
        }

        fun copy(): TermRow {
            val r = TermRow(codepoints.size)
            System.arraycopy(codepoints, 0, r.codepoints, 0, codepoints.size)
            System.arraycopy(fg, 0, r.fg, 0, fg.size)
            System.arraycopy(bg, 0, r.bg, 0, bg.size)
            System.arraycopy(style, 0, r.style, 0, style.size)
            r.wrapped = wrapped
            return r
        }

        fun toSnapshotRow(): SnapshotRow = SnapshotRow(
            codepoints = codepoints.copyOf(),
            fg = fg.copyOf(),
            bg = bg.copyOf(),
            style = style.copyOf()
        )
    }

    data class SnapshotRow(
        val codepoints: IntArray,
        val fg: IntArray,
        val bg: IntArray,
        val style: ShortArray
    )

    data class RenderSnapshot(
        val rows: Int,
        val cols: Int,
        val scrollbackSize: Int,
        val scrollOffset: Int,
        val cursorRow: Int,
        val cursorCol: Int,
        val cursorVisible: Boolean,
        val isAlternateScreen: Boolean,
        val lines: Array<SnapshotRow>
    )

    private data class SavedCursor(
        val row: Int,
        val col: Int,
        val fg: Int,
        val bg: Int,
        val style: Int,
        val originMode: Boolean,
        val autoWrap: Boolean,
        val pendingWrap: Boolean,
        val g0DecGraphics: Boolean,
        val g1DecGraphics: Boolean,
        val useG1: Boolean
    )

    private enum class ParseState {
        GROUND,
        ESC,
        ESC_CHARSET,
        ESC_IGNORE_ONE,
        CSI_ENTRY,
        OSC_STRING,
        OSC_ESC,
        DCS_STRING,
        DCS_ESC
    }

    private val lock = Any()

    private var _rows: Int = initialRows.coerceIn(4, 500)
    private var _cols: Int = initialCols.coerceIn(10, 500)
    private var screen: MutableList<TermRow> = MutableList(_rows) { TermRow(_cols) }
    private val scrollback: ArrayDeque<TermRow> = ArrayDeque()

    // Alternate screen state
    private var altActive: Boolean = false
    private var savedPrimaryScreen: MutableList<TermRow>? = null
    private var savedPrimaryCursor: SavedCursor? = null

    private var cursorRow: Int = 0
    private var cursorCol: Int = 0
    private var pendingWrap: Boolean = false

    private var scrollTop: Int = 0
    private var scrollBottom: Int = _rows - 1

    private var curFg: Int = DEFAULT_FG
    private var curBg: Int = DEFAULT_BG
    private var curStyle: Int = 0

    private var savedCursor: SavedCursor? = null
    private var decCursorVisible: Boolean = true
    private var decAutoWrap: Boolean = true
    private var decOriginMode: Boolean = false
    private var decAppCursorKeys: Boolean = false
    private var decBracketedPaste: Boolean = false
    private var mouseMode: Int = MODE_NONE
    private var mouseSgrMode: Boolean = false
    private var g0DecGraphics: Boolean = false
    private var g1DecGraphics: Boolean = false
    private var useG1: Boolean = false
    private var tabStops: BooleanArray = buildDefaultTabStops(_cols)

    // Parser state
    private var state: ParseState = ParseState.GROUND
    private var csiPrefix: Char = '\u0000'
    private var csiIntermediate: Char = '\u0000'
    private val csiBuf = StringBuilder()
    private val oscBuf = StringBuilder()
    private var escCharsetSlot: Char = '('

    // Streaming UTF-8 decoder state
    private var utf8CodePoint: Int = 0
    private var utf8Expected: Int = 0
    private var utf8Seen: Int = 0

    @Volatile var onResponse: ((ByteArray) -> Unit)? = null
    @Volatile var onTitleChanged: ((String) -> Unit)? = null

    val rows: Int get() = synchronized(lock) { _rows }
    val cols: Int get() = synchronized(lock) { _cols }
    val scrollbackSize: Int get() = synchronized(lock) { scrollback.size }
    val isAlternateScreen: Boolean get() = synchronized(lock) { altActive }
    val applicationCursorKeys: Boolean get() = synchronized(lock) { decAppCursorKeys }
    val bracketedPasteMode: Boolean get() = synchronized(lock) { decBracketedPaste }
    val cursorVisible: Boolean get() = synchronized(lock) { decCursorVisible }
    val mouseReportingMode: Int get() = synchronized(lock) { mouseMode }
    val sgrMouseMode: Boolean get() = synchronized(lock) { mouseSgrMode }

    private fun buildDefaultTabStops(cols: Int): BooleanArray {
        val stops = BooleanArray(cols)
        var c = 8
        while (c < cols) {
            stops[c] = true
            c += 8
        }
        return stops
    }

    fun feed(bytes: ByteArray, length: Int = bytes.size) {
        val pendingResponses = mutableListOf<ByteArray>()
        val pendingTitles = mutableListOf<String>()
        synchronized(lock) {
            val lim = length.coerceIn(0, bytes.size)
            for (i in 0 until lim) {
                decodeUtf8Byte(bytes[i].toInt() and 0xFF, pendingResponses, pendingTitles)
            }
        }
        for (title in pendingTitles) {
            onTitleChanged?.invoke(title)
        }
        for (resp in pendingResponses) {
            onResponse?.invoke(resp)
        }
    }

    fun feed(text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        feed(bytes, bytes.size)
    }

    private fun decodeUtf8Byte(
        b: Int,
        responses: MutableList<ByteArray>,
        titles: MutableList<String>
    ) {
        if (utf8Expected > 0) {
            if ((b and 0xC0) == 0x80) {
                utf8CodePoint = (utf8CodePoint shl 6) or (b and 0x3F)
                utf8Seen++
                if (utf8Seen == utf8Expected) {
                    val cp = utf8CodePoint
                    utf8Expected = 0
                    utf8Seen = 0
                    utf8CodePoint = 0
                    processCodePoint(cp, responses, titles)
                }
                return
            } else {
                // Invalid continuation; emit replacement char and reprocess this byte
                utf8Expected = 0
                utf8Seen = 0
                utf8CodePoint = 0
                processCodePoint(0xFFFD, responses, titles)
            }
        }
        when {
            b < 0x80 -> processCodePoint(b, responses, titles)
            (b and 0xE0) == 0xC0 -> {
                utf8CodePoint = b and 0x1F
                utf8Expected = 1
                utf8Seen = 0
            }
            (b and 0xF0) == 0xE0 -> {
                utf8CodePoint = b and 0x0F
                utf8Expected = 2
                utf8Seen = 0
            }
            (b and 0xF8) == 0xF0 -> {
                utf8CodePoint = b and 0x07
                utf8Expected = 3
                utf8Seen = 0
            }
            else -> processCodePoint(0xFFFD, responses, titles)
        }
    }

    private fun processCodePoint(
        cp: Int,
        responses: MutableList<ByteArray>,
        titles: MutableList<String>
    ) {
        // C0 controls can interrupt escape/CSI sequences (except BEL terminates OSC)
        when (state) {
            ParseState.OSC_STRING -> {
                when (cp) {
                    0x07 -> {
                        dispatchOsc(titles)
                        state = ParseState.GROUND
                    }
                    0x1B -> state = ParseState.OSC_ESC
                    0x9C -> {
                        dispatchOsc(titles)
                        state = ParseState.GROUND
                    }
                    else -> if (oscBuf.length < 1024 && cp >= 0x20) oscBuf.appendCodePoint(cp)
                }
                return
            }
            ParseState.OSC_ESC -> {
                if (cp == '\\'.code) {
                    dispatchOsc(titles)
                    state = ParseState.GROUND
                } else {
                    state = ParseState.ESC
                    processEsc(cp, responses)
                }
                return
            }
            ParseState.DCS_STRING -> {
                when (cp) {
                    0x07, 0x9C -> state = ParseState.GROUND
                    0x1B -> state = ParseState.DCS_ESC
                }
                return
            }
            ParseState.DCS_ESC -> {
                state = if (cp == '\\'.code) ParseState.GROUND else ParseState.ESC
                if (state == ParseState.ESC) processEsc(cp, responses)
                return
            }
            else -> Unit
        }

        when (cp) {
            0x07 -> return // BEL
            0x08 -> { // BS
                pendingWrap = false
                if (cursorCol > 0) cursorCol--
                return
            }
            0x09 -> { // HT
                pendingWrap = false
                var next = cursorCol + 1
                while (next < _cols && !tabStops[next]) next++
                cursorCol = next.coerceAtMost(_cols - 1)
                return
            }
            0x0A, 0x0B, 0x0C -> { // LF, VT, FF
                lineFeed()
                return
            }
            0x0D -> { // CR
                pendingWrap = false
                cursorCol = 0
                return
            }
            0x0E -> { // SO (select G1)
                useG1 = true
                return
            }
            0x0F -> { // SI (select G0)
                useG1 = false
                return
            }
            0x18, 0x1A -> { // CAN, SUB
                state = ParseState.GROUND
                return
            }
            0x1B -> {
                state = ParseState.ESC
                return
            }
        }

        when (state) {
            ParseState.GROUND -> {
                if (cp >= 0x20 && cp != 0x7F) {
                    putPrintable(cp)
                }
            }
            ParseState.ESC -> processEsc(cp, responses)
            ParseState.ESC_CHARSET -> {
                val isDecGraphics = (cp == '0'.code)
                if (escCharsetSlot == '(') {
                    g0DecGraphics = isDecGraphics
                } else if (escCharsetSlot == ')') {
                    g1DecGraphics = isDecGraphics
                }
                state = ParseState.GROUND
            }
            ParseState.ESC_IGNORE_ONE -> {
                state = ParseState.GROUND
            }
            ParseState.CSI_ENTRY -> {
                when {
                    csiBuf.isEmpty() && csiPrefix == '\u0000' &&
                        (cp == '?'.code || cp == '>'.code || cp == '='.code || cp == '<'.code) -> {
                        csiPrefix = cp.toChar()
                    }
                    cp in 0x30..0x3F -> {
                        if (csiBuf.length < 128) csiBuf.append(cp.toChar())
                    }
                    cp in 0x20..0x2F -> {
                        csiIntermediate = cp.toChar()
                    }
                    cp in 0x40..0x7E -> {
                        val finalChar = cp.toChar()
                        val prefix = csiPrefix
                        val intermediate = csiIntermediate
                        val paramStr = csiBuf.toString()
                        csiPrefix = '\u0000'
                        csiIntermediate = '\u0000'
                        csiBuf.setLength(0)
                        state = ParseState.GROUND
                        dispatchCsi(prefix, intermediate, paramStr, finalChar, responses)
                    }
                    else -> {
                        state = ParseState.GROUND
                    }
                }
            }
            else -> state = ParseState.GROUND
        }
    }

    private fun processEsc(cp: Int, responses: MutableList<ByteArray>) {
        when (cp.toChar()) {
            '[' -> {
                csiPrefix = '\u0000'
                csiIntermediate = '\u0000'
                csiBuf.setLength(0)
                state = ParseState.CSI_ENTRY
            }
            ']' -> {
                oscBuf.setLength(0)
                state = ParseState.OSC_STRING
            }
            'P', '_', '^', 'X' -> { // DCS, APC, PM, SOS
                state = ParseState.DCS_STRING
            }
            '(', ')', '*', '+' -> {
                escCharsetSlot = cp.toChar()
                state = ParseState.ESC_CHARSET
            }
            '#' -> {
                state = ParseState.ESC_IGNORE_ONE
            }
            '7' -> {
                savedCursor = captureCursor()
                state = ParseState.GROUND
            }
            '8' -> {
                savedCursor?.let { restoreCursor(it) }
                state = ParseState.GROUND
            }
            'D' -> { // IND
                lineFeed()
                state = ParseState.GROUND
            }
            'E' -> { // NEL
                pendingWrap = false
                cursorCol = 0
                lineFeed()
                state = ParseState.GROUND
            }
            'H' -> { // HTS
                if (cursorCol in 0 until _cols) tabStops[cursorCol] = true
                state = ParseState.GROUND
            }
            'M' -> { // RI (reverse index)
                pendingWrap = false
                if (cursorRow == scrollTop) {
                    scrollDown(scrollTop, scrollBottom, 1)
                } else if (cursorRow > 0) {
                    cursorRow--
                }
                state = ParseState.GROUND
            }
            'c' -> { // RIS (full reset)
                resetLocked()
                state = ParseState.GROUND
            }
            'Z' -> {
                responses.add("\u001B[?1;2c".toByteArray(Charsets.US_ASCII))
                state = ParseState.GROUND
            }
            '=', '>' -> {
                state = ParseState.GROUND
            }
            else -> state = ParseState.GROUND
        }
    }

    private fun dispatchOsc(titles: MutableList<String>) {
        val raw = oscBuf.toString()
        oscBuf.setLength(0)
        val semi = raw.indexOf(';')
        if (semi <= 0) return
        val code = raw.substring(0, semi)
        val value = raw.substring(semi + 1)
        if (code == "0" || code == "2") {
            titles.add(value)
        }
    }

    private fun dispatchCsi(
        prefix: Char,
        intermediate: Char,
        paramStr: String,
        finalChar: Char,
        responses: MutableList<ByteArray>
    ) {
        if (prefix == '?' && (finalChar == 'h' || finalChar == 'l')) {
            val enable = (finalChar == 'h')
            for (mode in parseSimpleParams(paramStr)) {
                setPrivateMode(mode, enable)
            }
            return
        }
        if (prefix == '>' && finalChar == 'c') {
            responses.add("\u001B[>0;115;0c".toByteArray(Charsets.US_ASCII))
            return
        }
        if (intermediate == ' ' && finalChar == 'q') {
            return // DECSCUSR cursor shape (ignored cleanly)
        }
        if (prefix != '\u0000' && finalChar != 'm') {
            return
        }

        val params = parseSimpleParams(paramStr)
        fun p(idx: Int, defaultVal: Int = 1): Int {
            val v = params.getOrNull(idx) ?: 0
            return if (v <= 0) defaultVal else v
        }

        when (finalChar) {
            'A' -> { // CUU
                pendingWrap = false
                val minRow = if (cursorRow >= scrollTop) scrollTop else 0
                cursorRow = (cursorRow - p(0, 1)).coerceAtLeast(minRow)
            }
            'B', 'e' -> { // CUD / VPR
                pendingWrap = false
                val maxRow = if (cursorRow <= scrollBottom) scrollBottom else _rows - 1
                cursorRow = (cursorRow + p(0, 1)).coerceAtMost(maxRow)
            }
            'C', 'a' -> { // CUF / HPR
                pendingWrap = false
                cursorCol = (cursorCol + p(0, 1)).coerceAtMost(_cols - 1)
            }
            'D' -> { // CUB
                pendingWrap = false
                cursorCol = (cursorCol - p(0, 1)).coerceAtLeast(0)
            }
            'E' -> { // CNL
                pendingWrap = false
                cursorCol = 0
                cursorRow = (cursorRow + p(0, 1)).coerceAtMost(_rows - 1)
            }
            'F' -> { // CPL
                pendingWrap = false
                cursorCol = 0
                cursorRow = (cursorRow - p(0, 1)).coerceAtLeast(0)
            }
            'G', '`' -> { // CHA / HPA
                pendingWrap = false
                cursorCol = (p(0, 1) - 1).coerceIn(0, _cols - 1)
            }
            'H', 'f' -> { // CUP / HVP
                pendingWrap = false
                val rowArg = p(0, 1) - 1
                val colArg = p(1, 1) - 1
                val targetRow = if (decOriginMode) scrollTop + rowArg else rowArg
                val maxRow = if (decOriginMode) scrollBottom else _rows - 1
                val minRow = if (decOriginMode) scrollTop else 0
                cursorRow = targetRow.coerceIn(minRow, maxRow)
                cursorCol = colArg.coerceIn(0, _cols - 1)
            }
            'd' -> { // VPA
                pendingWrap = false
                val rowArg = p(0, 1) - 1
                val targetRow = if (decOriginMode) scrollTop + rowArg else rowArg
                cursorRow = targetRow.coerceIn(0, _rows - 1)
            }
            'J' -> { // ED
                val mode = params.getOrNull(0) ?: 0
                when (mode) {
                    0 -> {
                        screen[cursorRow].clearRange(cursorCol, _cols, curFg, curBg)
                        for (r in (cursorRow + 1) until _rows) screen[r].clear(curFg, curBg)
                    }
                    1 -> {
                        for (r in 0 until cursorRow) screen[r].clear(curFg, curBg)
                        screen[cursorRow].clearRange(0, cursorCol + 1, curFg, curBg)
                    }
                    2 -> {
                        for (r in 0 until _rows) screen[r].clear(curFg, curBg)
                    }
                    3 -> {
                        scrollback.clear()
                    }
                }
            }
            'K' -> { // EL
                val mode = params.getOrNull(0) ?: 0
                when (mode) {
                    0 -> screen[cursorRow].clearRange(cursorCol, _cols, curFg, curBg)
                    1 -> screen[cursorRow].clearRange(0, cursorCol + 1, curFg, curBg)
                    2 -> screen[cursorRow].clear(curFg, curBg)
                }
            }
            'X' -> { // ECH
                val count = p(0, 1)
                screen[cursorRow].clearRange(cursorCol, (cursorCol + count).coerceAtMost(_cols), curFg, curBg)
            }
            'L' -> { // IL (insert lines)
                if (cursorRow in scrollTop..scrollBottom) {
                    scrollDown(cursorRow, scrollBottom, p(0, 1))
                }
            }
            'M' -> { // DL (delete lines)
                if (cursorRow in scrollTop..scrollBottom) {
                    scrollUp(cursorRow, scrollBottom, p(0, 1), saveToScrollback = false)
                }
            }
            '@' -> { // ICH (insert blank chars)
                insertChars(p(0, 1))
            }
            'P' -> { // DCH (delete chars)
                deleteChars(p(0, 1))
            }
            'S' -> { // SU (scroll up)
                scrollUp(scrollTop, scrollBottom, p(0, 1), saveToScrollback = !altActive && scrollTop == 0)
            }
            'T' -> { // SD (scroll down)
                scrollDown(scrollTop, scrollBottom, p(0, 1))
            }
            'r' -> { // DECSTBM
                pendingWrap = false
                val top = (p(0, 1) - 1).coerceIn(0, _rows - 1)
                val bot = (p(1, _rows) - 1).coerceIn(0, _rows - 1)
                if (top < bot) {
                    scrollTop = top
                    scrollBottom = bot
                } else {
                    scrollTop = 0
                    scrollBottom = _rows - 1
                }
                cursorRow = if (decOriginMode) scrollTop else 0
                cursorCol = 0
            }
            's' -> savedCursor = captureCursor()
            'u' -> savedCursor?.let { restoreCursor(it) }
            'm' -> applySgr(paramStr)
            'n' -> { // DSR
                val code = params.getOrNull(0) ?: 0
                when (code) {
                    5 -> responses.add("\u001B[0n".toByteArray(Charsets.US_ASCII))
                    6 -> {
                        val rowOut = if (decOriginMode) (cursorRow - scrollTop + 1) else (cursorRow + 1)
                        val resp = "\u001B[${rowOut};${cursorCol + 1}R"
                        responses.add(resp.toByteArray(Charsets.US_ASCII))
                    }
                }
            }
            'c' -> { // DA1
                if ((params.getOrNull(0) ?: 0) == 0) {
                    responses.add("\u001B[?1;2c".toByteArray(Charsets.US_ASCII))
                }
            }
            'g' -> { // TBC
                when (params.getOrNull(0) ?: 0) {
                    0 -> if (cursorCol in 0 until _cols) tabStops[cursorCol] = false
                    3 -> tabStops.fill(false)
                }
            }
        }
    }

    private fun parseSimpleParams(paramStr: String): IntArray {
        if (paramStr.isEmpty()) return intArrayOf()
        val parts = paramStr.split(';')
        val out = IntArray(parts.size)
        for (i in parts.indices) {
            val firstSub = parts[i].substringBefore(':')
            out[i] = firstSub.toIntOrNull() ?: 0
        }
        return out
    }

    private fun applySgr(paramStr: String) {
        if (paramStr.isEmpty()) {
            curFg = DEFAULT_FG
            curBg = DEFAULT_BG
            curStyle = 0
            return
        }
        val tokens = paramStr.split(';')
        var i = 0
        while (i < tokens.size) {
            val raw = tokens[i]
            if (raw.contains(':')) {
                val sub = raw.split(':').map { it.toIntOrNull() ?: 0 }
                val code = sub.getOrNull(0) ?: 0
                if (code == 38 || code == 48) {
                    val isFg = (code == 38)
                    val mode = sub.getOrNull(1) ?: 0
                    val color = when {
                        mode == 5 && sub.size >= 3 -> ANSI_256_COLORS[sub[2].coerceIn(0, 255)]
                        mode == 2 && sub.size >= 6 -> rgb(sub[3], sub[4], sub[5]) // 38:2::R:G:B
                        mode == 2 && sub.size == 5 -> rgb(sub[2], sub[3], sub[4]) // 38:2:R:G:B
                        else -> null
                    }
                    if (color != null) {
                        if (isFg) curFg = color else curBg = color
                    }
                } else if (code == 4) {
                    curStyle = if ((sub.getOrNull(1) ?: 0) == 0) {
                        curStyle and STYLE_UNDERLINE.inv()
                    } else {
                        curStyle or STYLE_UNDERLINE
                    }
                }
                i++
                continue
            }

            val code = raw.toIntOrNull() ?: 0
            when (code) {
                0 -> {
                    curFg = DEFAULT_FG
                    curBg = DEFAULT_BG
                    curStyle = 0
                }
                1 -> curStyle = curStyle or STYLE_BOLD
                2 -> curStyle = curStyle or STYLE_DIM
                3 -> curStyle = curStyle or STYLE_ITALIC
                4 -> curStyle = curStyle or STYLE_UNDERLINE
                7 -> curStyle = curStyle or STYLE_INVERSE
                8 -> curStyle = curStyle or STYLE_INVISIBLE
                9 -> curStyle = curStyle or STYLE_STRIKE
                22 -> curStyle = curStyle and (STYLE_BOLD or STYLE_DIM).inv()
                23 -> curStyle = curStyle and STYLE_ITALIC.inv()
                24 -> curStyle = curStyle and STYLE_UNDERLINE.inv()
                27 -> curStyle = curStyle and STYLE_INVERSE.inv()
                28 -> curStyle = curStyle and STYLE_INVISIBLE.inv()
                29 -> curStyle = curStyle and STYLE_STRIKE.inv()
                in 30..37 -> curFg = ANSI_256_COLORS[code - 30]
                39 -> curFg = DEFAULT_FG
                in 40..47 -> curBg = ANSI_256_COLORS[code - 40]
                49 -> curBg = DEFAULT_BG
                in 90..97 -> curFg = ANSI_256_COLORS[code - 90 + 8]
                in 100..107 -> curBg = ANSI_256_COLORS[code - 100 + 8]
                38, 48 -> {
                    val isFg = (code == 38)
                    val mode = tokens.getOrNull(i + 1)?.toIntOrNull() ?: 0
                    if (mode == 5 && i + 2 < tokens.size) {
                        val idx = (tokens[i + 2].toIntOrNull() ?: 0).coerceIn(0, 255)
                        val color = ANSI_256_COLORS[idx]
                        if (isFg) curFg = color else curBg = color
                        i += 2
                    } else if (mode == 2 && i + 4 < tokens.size) {
                        val r = tokens[i + 2].toIntOrNull() ?: 0
                        val g = tokens[i + 3].toIntOrNull() ?: 0
                        val b = tokens[i + 4].toIntOrNull() ?: 0
                        val color = rgb(r, g, b)
                        if (isFg) curFg = color else curBg = color
                        i += 4
                    }
                }
            }
            i++
        }
    }

    private fun rgb(r: Int, g: Int, b: Int): Int {
        return (0xFF shl 24) or
            (r.coerceIn(0, 255) shl 16) or
            (g.coerceIn(0, 255) shl 8) or
            b.coerceIn(0, 255)
    }

    private fun setPrivateMode(mode: Int, enable: Boolean) {
        when (mode) {
            1 -> decAppCursorKeys = enable
            6 -> {
                decOriginMode = enable
                pendingWrap = false
                cursorRow = if (enable) scrollTop else 0
                cursorCol = 0
            }
            7 -> decAutoWrap = enable
            25 -> decCursorVisible = enable
            47, 1047 -> switchAltScreen(enable, saveCursor = false)
            1049 -> switchAltScreen(enable, saveCursor = true)
            1000 -> mouseMode = if (enable) MODE_NORMAL else if (mouseMode == MODE_NORMAL) MODE_NONE else mouseMode
            1002 -> mouseMode = if (enable) MODE_BUTTON else if (mouseMode == MODE_BUTTON) MODE_NONE else mouseMode
            1003 -> mouseMode = if (enable) MODE_ANY else if (mouseMode == MODE_ANY) MODE_NONE else mouseMode
            1006 -> mouseSgrMode = enable
            2004 -> decBracketedPaste = enable
        }
    }

    private fun switchAltScreen(enable: Boolean, saveCursor: Boolean) {
        if (enable == altActive) return
        pendingWrap = false
        if (enable) {
            savedPrimaryScreen = screen.map { it.copy() }.toMutableList()
            if (saveCursor) savedPrimaryCursor = captureCursor()
            screen = MutableList(_rows) { TermRow(_cols) }
            scrollTop = 0
            scrollBottom = _rows - 1
            cursorRow = 0
            cursorCol = 0
            altActive = true
        } else {
            val prev = savedPrimaryScreen
            screen = if (prev != null && prev.size == _rows) {
                prev.onEach { it.resize(_cols) }
            } else {
                MutableList(_rows) { TermRow(_cols) }
            }
            savedPrimaryScreen = null
            if (saveCursor) {
                savedPrimaryCursor?.let { restoreCursor(it) }
                savedPrimaryCursor = null
            }
            scrollTop = 0
            scrollBottom = _rows - 1
            cursorRow = cursorRow.coerceIn(0, _rows - 1)
            cursorCol = cursorCol.coerceIn(0, _cols - 1)
            altActive = false
        }
    }

    private fun captureCursor() = SavedCursor(
        row = cursorRow,
        col = cursorCol,
        fg = curFg,
        bg = curBg,
        style = curStyle,
        originMode = decOriginMode,
        autoWrap = decAutoWrap,
        pendingWrap = pendingWrap,
        g0DecGraphics = g0DecGraphics,
        g1DecGraphics = g1DecGraphics,
        useG1 = useG1
    )

    private fun restoreCursor(s: SavedCursor) {
        cursorRow = s.row.coerceIn(0, _rows - 1)
        cursorCol = s.col.coerceIn(0, _cols - 1)
        curFg = s.fg
        curBg = s.bg
        curStyle = s.style
        decOriginMode = s.originMode
        decAutoWrap = s.autoWrap
        pendingWrap = s.pendingWrap
        g0DecGraphics = s.g0DecGraphics
        g1DecGraphics = s.g1DecGraphics
        useG1 = s.useG1
    }

    private fun lineFeed() {
        pendingWrap = false
        if (cursorRow == scrollBottom) {
            scrollUp(scrollTop, scrollBottom, 1, saveToScrollback = !altActive && scrollTop == 0)
        } else if (cursorRow < _rows - 1) {
            cursorRow++
        }
    }

    private fun scrollUp(top: Int, bottom: Int, count: Int, saveToScrollback: Boolean) {
        val regionHeight = bottom - top + 1
        val n = count.coerceIn(1, regionHeight)
        repeat(n) {
            val removed = screen.removeAt(top)
            if (saveToScrollback && maxScrollback > 0) {
                scrollback.addLast(removed)
                while (scrollback.size > maxScrollback) {
                    scrollback.removeFirst()
                }
            }
            screen.add(bottom, TermRow(_cols, curFg, curBg))
        }
    }

    private fun scrollDown(top: Int, bottom: Int, count: Int) {
        val regionHeight = bottom - top + 1
        val n = count.coerceIn(1, regionHeight)
        repeat(n) {
            screen.removeAt(bottom)
            screen.add(top, TermRow(_cols, curFg, curBg))
        }
    }

    private fun insertChars(count: Int) {
        val row = screen[cursorRow]
        val n = count.coerceIn(1, _cols - cursorCol)
        clearWidePair(row, cursorCol)
        for (c in (_cols - 1) downTo (cursorCol + n)) {
            row.codepoints[c] = row.codepoints[c - n]
            row.fg[c] = row.fg[c - n]
            row.bg[c] = row.bg[c - n]
            row.style[c] = row.style[c - n]
        }
        if (_cols > 0 && (row.style[_cols - 1].toInt() and STYLE_WIDE_LEAD) != 0) {
            row.codepoints[_cols - 1] = ' '.code
            row.style[_cols - 1] = (row.style[_cols - 1].toInt() and STYLE_WIDE_LEAD.inv()).toShort()
        }
        row.clearRange(cursorCol, cursorCol + n, curFg, curBg)
    }

    private fun deleteChars(count: Int) {
        val row = screen[cursorRow]
        val n = count.coerceIn(1, _cols - cursorCol)
        clearWidePair(row, cursorCol)
        if (cursorCol + n < _cols) {
            clearWidePair(row, cursorCol + n)
        }
        for (c in cursorCol until (_cols - n)) {
            row.codepoints[c] = row.codepoints[c + n]
            row.fg[c] = row.fg[c + n]
            row.bg[c] = row.bg[c + n]
            row.style[c] = row.style[c + n]
        }
        row.clearRange(_cols - n, _cols, curFg, curBg)
    }

    private fun clearWidePair(row: TermRow, col: Int) {
        val st = row.style[col].toInt()
        if ((st and STYLE_WIDE_LEAD) != 0) {
            row.codepoints[col] = ' '.code
            row.style[col] = (st and STYLE_WIDE_LEAD.inv()).toShort()
            if (col + 1 < _cols) {
                row.codepoints[col + 1] = ' '.code
                row.style[col + 1] = (row.style[col + 1].toInt() and STYLE_WIDE_TRAIL.inv()).toShort()
            }
        } else if ((st and STYLE_WIDE_TRAIL) != 0) {
            row.codepoints[col] = ' '.code
            row.style[col] = (st and STYLE_WIDE_TRAIL.inv()).toShort()
            if (col - 1 >= 0) {
                row.codepoints[col - 1] = ' '.code
                row.style[col - 1] = (row.style[col - 1].toInt() and STYLE_WIDE_LEAD.inv()).toShort()
            }
        }
    }

    private fun clearSplitWide(row: TermRow, col: Int) {
        val st = row.style[col].toInt()
        if ((st and STYLE_WIDE_LEAD) != 0 && col + 1 < _cols) {
            row.codepoints[col + 1] = ' '.code
            row.style[col + 1] = (row.style[col + 1].toInt() and STYLE_WIDE_TRAIL.inv()).toShort()
        } else if ((st and STYLE_WIDE_TRAIL) != 0 && col - 1 >= 0) {
            row.codepoints[col - 1] = ' '.code
            row.style[col - 1] = (row.style[col - 1].toInt() and STYLE_WIDE_LEAD.inv()).toShort()
        }
    }

    private fun putPrintable(rawCp: Int) {
        val useDec = if (useG1) g1DecGraphics else g0DecGraphics
        val cp = if (useDec && rawCp in 0x60..0x7E) {
            DEC_SPECIAL_GRAPHICS[rawCp.toChar()] ?: rawCp
        } else {
            rawCp
        }

        val w = charWidth(cp)
        if (w == 0) return

        if (pendingWrap) {
            if (decAutoWrap) {
                screen[cursorRow].wrapped = true
                cursorCol = 0
                lineFeed()
            }
            pendingWrap = false
        }

        if (w == 2 && cursorCol == _cols - 1) {
            if (decAutoWrap) {
                screen[cursorRow].clearRange(cursorCol, _cols, curFg, curBg)
                screen[cursorRow].wrapped = true
                cursorCol = 0
                lineFeed()
            } else {
                return
            }
        }

        val row = screen[cursorRow]
        clearSplitWide(row, cursorCol)
        if (w == 2 && cursorCol + 1 < _cols) {
            clearSplitWide(row, cursorCol + 1)
        }

        val baseStyle = curStyle and (STYLE_WIDE_LEAD or STYLE_WIDE_TRAIL).inv()
        row.codepoints[cursorCol] = cp
        row.fg[cursorCol] = curFg
        row.bg[cursorCol] = curBg
        row.style[cursorCol] = (if (w == 2) baseStyle or STYLE_WIDE_LEAD else baseStyle).toShort()

        if (w == 2 && cursorCol + 1 < _cols) {
            row.codepoints[cursorCol + 1] = 0
            row.fg[cursorCol + 1] = curFg
            row.bg[cursorCol + 1] = curBg
            row.style[cursorCol + 1] = (baseStyle or STYLE_WIDE_TRAIL).toShort()
        }

        if (cursorCol + w >= _cols) {
            cursorCol = _cols - w
            if (decAutoWrap) {
                pendingWrap = true
            }
        } else {
            cursorCol += w
        }
    }

    fun resize(newRows: Int, newCols: Int) {
        synchronized(lock) {
            val r = newRows.coerceIn(4, 500)
            val c = newCols.coerceIn(10, 500)
            if (r == _rows && c == _cols) return

            for (row in screen) {
                row.resize(c)
            }
            savedPrimaryScreen?.forEach { it.resize(c) }
            for (row in scrollback) {
                row.resize(c)
            }

            if (r > _rows) {
                var need = r - _rows
                if (!altActive) {
                    while (need > 0 && scrollback.isNotEmpty()) {
                        screen.add(0, scrollback.removeLast())
                        cursorRow++
                        need--
                    }
                }
                repeat(need) {
                    screen.add(TermRow(c))
                }
            } else if (r < _rows) {
                var drop = _rows - r
                // Prefer dropping blank rows below cursor before pushing top rows to scrollback
                while (drop > 0 && screen.size - 1 > cursorRow) {
                    screen.removeAt(screen.size - 1)
                    drop--
                }
                while (drop > 0 && screen.size > 1) {
                    val topRow = screen.removeAt(0)
                    if (!altActive && maxScrollback > 0) {
                        scrollback.addLast(topRow)
                        while (scrollback.size > maxScrollback) {
                            scrollback.removeFirst()
                        }
                    }
                    if (cursorRow > 0) cursorRow--
                    drop--
                }
            }

            savedPrimaryScreen?.let { prim ->
                while (prim.size < r) prim.add(TermRow(c))
                while (prim.size > r) prim.removeAt(prim.size - 1)
            }

            _rows = r
            _cols = c
            scrollTop = 0
            scrollBottom = _rows - 1
            cursorRow = cursorRow.coerceIn(0, _rows - 1)
            cursorCol = cursorCol.coerceIn(0, _cols - 1)
            pendingWrap = false
            tabStops = buildDefaultTabStops(_cols)
        }
    }

    fun clearScrollbackAndScreen() {
        synchronized(lock) {
            scrollback.clear()
            for (r in screen) r.clear(DEFAULT_FG, DEFAULT_BG)
            cursorRow = 0
            cursorCol = 0
            pendingWrap = false
        }
    }

    fun reset() {
        synchronized(lock) {
            resetLocked()
        }
    }

    private fun resetLocked() {
        altActive = false
        savedPrimaryScreen = null
        savedPrimaryCursor = null
        scrollback.clear()
        screen = MutableList(_rows) { TermRow(_cols) }
        cursorRow = 0
        cursorCol = 0
        pendingWrap = false
        scrollTop = 0
        scrollBottom = _rows - 1
        curFg = DEFAULT_FG
        curBg = DEFAULT_BG
        curStyle = 0
        savedCursor = null
        decCursorVisible = true
        decAutoWrap = true
        decOriginMode = false
        decAppCursorKeys = false
        decBracketedPaste = false
        mouseMode = MODE_NONE
        mouseSgrMode = false
        g0DecGraphics = false
        g1DecGraphics = false
        useG1 = false
        tabStops = buildDefaultTabStops(_cols)
        state = ParseState.GROUND
        csiBuf.setLength(0)
        oscBuf.setLength(0)
        utf8Expected = 0
        utf8Seen = 0
        utf8CodePoint = 0
    }

    fun snapshot(scrollOffsetFromBottom: Int = 0): RenderSnapshot {
        synchronized(lock) {
            val sbCount = if (altActive) 0 else scrollback.size
            val clampedOffset = scrollOffsetFromBottom.coerceIn(0, sbCount)
            val lines = if (clampedOffset == 0) {
                Array(_rows) { idx -> screen[idx].toSnapshotRow() }
            } else {
                val sbList = scrollback.toList()
                val total = sbList.size + _rows
                val start = (total - _rows - clampedOffset).coerceAtLeast(0)
                Array(_rows) { idx ->
                    val globalIdx = start + idx
                    if (globalIdx < sbList.size) {
                        sbList[globalIdx].toSnapshotRow()
                    } else {
                        screen[(globalIdx - sbList.size).coerceIn(0, _rows - 1)].toSnapshotRow()
                    }
                }
            }
            return RenderSnapshot(
                rows = _rows,
                cols = _cols,
                scrollbackSize = sbCount,
                scrollOffset = clampedOffset,
                cursorRow = cursorRow,
                cursorCol = cursorCol,
                cursorVisible = decCursorVisible && clampedOffset == 0,
                isAlternateScreen = altActive,
                lines = lines
            )
        }
    }

    fun getVisibleText(scrollOffsetFromBottom: Int = 0): String {
        val snap = snapshot(scrollOffsetFromBottom)
        return rowsToText(snap.lines)
    }

    fun getTranscriptText(): String {
        synchronized(lock) {
            val all = ArrayList<SnapshotRow>(scrollback.size + screen.size)
            if (!altActive) {
                for (r in scrollback) all.add(r.toSnapshotRow())
            }
            for (r in screen) all.add(r.toSnapshotRow())
            return rowsToText(all.toTypedArray())
        }
    }

    private fun rowsToText(rows: Array<SnapshotRow>): String {
        val sb = StringBuilder()
        for ((idx, row) in rows.withIndex()) {
            var end = row.codepoints.size
            while (end > 0) {
                val cp = row.codepoints[end - 1]
                val st = row.style[end - 1].toInt()
                if (cp == ' '.code && (st and STYLE_WIDE_TRAIL) == 0) {
                    end--
                } else {
                    break
                }
            }
            for (c in 0 until end) {
                val st = row.style[c].toInt()
                if ((st and STYLE_WIDE_TRAIL) != 0) continue
                val cp = row.codepoints[c]
                if (cp > 0) sb.appendCodePoint(cp)
            }
            if (idx < rows.lastIndex) sb.append('\n')
        }
        return sb.toString().trimEnd('\n')
    }
}
