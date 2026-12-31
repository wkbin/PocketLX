package io.github.wkbin.pocketlx.shell

/**
 * Encodes special keys, text, Ctrl/Alt modifier combinations, and bracketed paste
 * into xterm/VT100 byte sequences for the guest PTY.
 */
object TerminalKeyEncoder {

    enum class SpecialKey {
        UP, DOWN, LEFT, RIGHT,
        HOME, END, PAGE_UP, PAGE_DOWN,
        INSERT, DELETE,
        ESC, TAB, ENTER, BACKSPACE,
        F1, F2, F3, F4, F5, F6, F7, F8, F9, F10, F11, F12
    }

    fun encodeSpecialKey(
        key: SpecialKey,
        applicationCursorKeys: Boolean = false,
        ctrl: Boolean = false,
        alt: Boolean = false,
        shift: Boolean = false
    ): ByteArray {
        val mod = modifierParam(shift, alt, ctrl)
        val seq = when (key) {
            SpecialKey.ESC -> "\u001B"
            SpecialKey.TAB -> if (shift) "\u001B[Z" else "\t"
            SpecialKey.ENTER -> "\r"
            SpecialKey.BACKSPACE -> if (ctrl) "\u0008" else "\u007F"
            SpecialKey.UP -> csiCursor("A", applicationCursorKeys, mod)
            SpecialKey.DOWN -> csiCursor("B", applicationCursorKeys, mod)
            SpecialKey.RIGHT -> csiCursor("C", applicationCursorKeys, mod)
            SpecialKey.LEFT -> csiCursor("D", applicationCursorKeys, mod)
            SpecialKey.HOME -> if (mod > 1) "\u001B[1;${mod}H" else if (applicationCursorKeys) "\u001BOH" else "\u001B[H"
            SpecialKey.END -> if (mod > 1) "\u001B[1;${mod}F" else if (applicationCursorKeys) "\u001BOF" else "\u001B[F"
            SpecialKey.INSERT -> csiTilde(2, mod)
            SpecialKey.DELETE -> csiTilde(3, mod)
            SpecialKey.PAGE_UP -> csiTilde(5, mod)
            SpecialKey.PAGE_DOWN -> csiTilde(6, mod)
            SpecialKey.F1 -> ss3OrMod("P", mod)
            SpecialKey.F2 -> ss3OrMod("Q", mod)
            SpecialKey.F3 -> ss3OrMod("R", mod)
            SpecialKey.F4 -> ss3OrMod("S", mod)
            SpecialKey.F5 -> csiTilde(15, mod)
            SpecialKey.F6 -> csiTilde(17, mod)
            SpecialKey.F7 -> csiTilde(18, mod)
            SpecialKey.F8 -> csiTilde(19, mod)
            SpecialKey.F9 -> csiTilde(20, mod)
            SpecialKey.F10 -> csiTilde(21, mod)
            SpecialKey.F11 -> csiTilde(23, mod)
            SpecialKey.F12 -> csiTilde(24, mod)
        }
        val bytes = seq.toByteArray(Charsets.UTF_8)
        return if (alt && (key == SpecialKey.TAB || key == SpecialKey.ENTER || key == SpecialKey.BACKSPACE)) {
            byteArrayOf(0x1B) + bytes
        } else {
            bytes
        }
    }

    fun encodeChar(
        codePoint: Int,
        ctrl: Boolean = false,
        alt: Boolean = false
    ): ByteArray {
        val raw: ByteArray = if (ctrl) {
            when (codePoint) {
                in 'a'.code..'z'.code -> byteArrayOf((codePoint - 'a'.code + 1).toByte())
                in 'A'.code..'Z'.code -> byteArrayOf((codePoint - 'A'.code + 1).toByte())
                ' '.code, '@'.code, '2'.code -> byteArrayOf(0)
                '['.code, '3'.code -> byteArrayOf(27)
                '\\'.code, '4'.code -> byteArrayOf(28)
                ']'.code, '5'.code -> byteArrayOf(29)
                '^'.code, '6'.code -> byteArrayOf(30)
                '_'.code, '/'.code, '7'.code -> byteArrayOf(31)
                '?'.code, '8'.code -> byteArrayOf(127)
                else -> String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8)
            }
        } else {
            String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8)
        }
        return if (alt) byteArrayOf(0x1B) + raw else raw
    }

    fun encodeText(
        text: String,
        ctrl: Boolean = false,
        alt: Boolean = false
    ): ByteArray {
        if (text.isEmpty()) return ByteArray(0)
        if (!ctrl && !alt) {
            return text.replace("\r\n", "\r").replace("\n", "\r").toByteArray(Charsets.UTF_8)
        }
        val out = ArrayList<Byte>(text.length * 2)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val encoded = encodeChar(cp, ctrl = ctrl && i == 0, alt = alt && i == 0)
            for (b in encoded) out.add(b)
            i += Character.charCount(cp)
        }
        return out.toByteArray()
    }

    fun encodePaste(text: String, bracketedPaste: Boolean): ByteArray {
        val normalized = text.replace("\r\n", "\r").replace("\n", "\r")
        val payload = normalized.toByteArray(Charsets.UTF_8)
        return if (bracketedPaste) {
            "\u001B[200~".toByteArray(Charsets.US_ASCII) +
                payload +
                "\u001B[201~".toByteArray(Charsets.US_ASCII)
        } else {
            payload
        }
    }

    private fun modifierParam(shift: Boolean, alt: Boolean, ctrl: Boolean): Int {
        var mod = 1
        if (shift) mod += 1
        if (alt) mod += 2
        if (ctrl) mod += 4
        return mod
    }

    private fun csiCursor(letter: String, appMode: Boolean, mod: Int): String {
        return when {
            mod > 1 -> "\u001B[1;$mod$letter"
            appMode -> "\u001BO$letter"
            else -> "\u001B[$letter"
        }
    }

    private fun csiTilde(num: Int, mod: Int): String {
        return if (mod > 1) "\u001B[$num;$mod~" else "\u001B[$num~"
    }

    private fun ss3OrMod(letter: String, mod: Int): String {
        return if (mod > 1) "\u001B[1;$mod$letter" else "\u001BO$letter"
    }
}
