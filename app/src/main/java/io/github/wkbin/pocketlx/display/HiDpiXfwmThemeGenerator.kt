package io.github.wkbin.pocketlx.display

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Generates an Ubuntu Yaru-Dark HiDPI xfwm4 window decoration theme (`PocketLX-HiDPI`) with
 * a 64px titlebar and bold, anti-aliased circular minimize/maximize/close buttons sized for
 * 2× high-DPI phone/tablet displays.
 */
object HiDpiXfwmThemeGenerator {
    const val THEME_NAME = "PocketLX-HiDPI"
    const val TITLE_HEIGHT = 64
    const val TITLE_WIDTH = 8
    const val BUTTON_WIDTH = 56
    const val BUTTON_HEIGHT = 64
    const val SIDE_BORDER = 4
    const val BOTTOM_BORDER = 4

    // Ubuntu Yaru-Dark palette (ARGB packed ints)
    private const val COLOR_BAR_ACTIVE = 0xFF2C2C2E.toInt()
    private const val COLOR_BAR_INACTIVE = 0xFF222224.toInt()
    private const val COLOR_BORDER_ACTIVE = 0xFF3F3F44.toInt()
    private const val COLOR_BORDER_INACTIVE = 0xFF2E2E32.toInt()

    private const val COLOR_CLOSE_ACTIVE = 0xFFE95420.toInt()
    private const val COLOR_CLOSE_PRELIGHT = 0xFFF46B38.toInt()
    private const val COLOR_CLOSE_PRESSED = 0xFFC74316.toInt()
    private const val COLOR_BTN_ACTIVE = 0xFF3F3F46.toInt()
    private const val COLOR_BTN_PRELIGHT = 0xFF52525B.toInt()
    private const val COLOR_BTN_PRESSED = 0xFF2E2E33.toInt()
    private const val COLOR_BTN_INACTIVE = 0xFF323236.toInt()

    private const val COLOR_GLYPH_ACTIVE = 0xFFF9FAFB.toInt()
    private const val COLOR_GLYPH_INACTIVE = 0xFF9CA3AF.toInt()

    private const val THEMERC = """
active_text_color=#F3F4F6
inactive_text_color=#9CA3AF
button_offset=8
button_spacing=6
frame_border_top=0
full_width_title=true
maximized_offset=0
show_app_icon=false
title_horizontal_offset=12
title_vertical_offset_active=0
title_vertical_offset_inactive=0
title_shadow_active=false
title_shadow_inactive=false
"""

    fun installTheme(xfwm4Dir: File) {
        if (!xfwm4Dir.exists()) xfwm4Dir.mkdirs()
        File(xfwm4Dir, "themerc").writeText(THEMERC.trimStart(), Charsets.UTF_8)

        // Titlebar segments & top corners (active + inactive)
        val titleActivePng = renderTitleBar(TITLE_WIDTH, TITLE_HEIGHT, COLOR_BAR_ACTIVE, COLOR_BORDER_ACTIVE, 0, 0)
        val titleInactivePng = renderTitleBar(TITLE_WIDTH, TITLE_HEIGHT, COLOR_BAR_INACTIVE, COLOR_BORDER_INACTIVE, 0, 0)
        for (i in 1..5) {
            File(xfwm4Dir, "title-$i-active.png").writeBytes(titleActivePng)
            File(xfwm4Dir, "title-$i-inactive.png").writeBytes(titleInactivePng)
        }
        File(xfwm4Dir, "top-left-active.png").writeBytes(
            renderTitleBar(TITLE_WIDTH, TITLE_HEIGHT, COLOR_BAR_ACTIVE, COLOR_BORDER_ACTIVE, 1, 0)
        )
        File(xfwm4Dir, "top-left-inactive.png").writeBytes(
            renderTitleBar(TITLE_WIDTH, TITLE_HEIGHT, COLOR_BAR_INACTIVE, COLOR_BORDER_INACTIVE, 1, 0)
        )
        File(xfwm4Dir, "top-right-active.png").writeBytes(
            renderTitleBar(TITLE_WIDTH, TITLE_HEIGHT, COLOR_BAR_ACTIVE, COLOR_BORDER_ACTIVE, 0, 1)
        )
        File(xfwm4Dir, "top-right-inactive.png").writeBytes(
            renderTitleBar(TITLE_WIDTH, TITLE_HEIGHT, COLOR_BAR_INACTIVE, COLOR_BORDER_INACTIVE, 0, 1)
        )

        // Side & bottom borders
        val leftActive = renderSolid(SIDE_BORDER, 16, COLOR_BORDER_ACTIVE)
        val leftInactive = renderSolid(SIDE_BORDER, 16, COLOR_BORDER_INACTIVE)
        val bottomActive = renderSolid(16, BOTTOM_BORDER, COLOR_BORDER_ACTIVE)
        val bottomInactive = renderSolid(16, BOTTOM_BORDER, COLOR_BORDER_INACTIVE)
        val cornerActive = renderSolid(TITLE_WIDTH, BOTTOM_BORDER, COLOR_BORDER_ACTIVE)
        val cornerInactive = renderSolid(TITLE_WIDTH, BOTTOM_BORDER, COLOR_BORDER_INACTIVE)

        File(xfwm4Dir, "left-active.png").writeBytes(leftActive)
        File(xfwm4Dir, "left-inactive.png").writeBytes(leftInactive)
        File(xfwm4Dir, "right-active.png").writeBytes(leftActive)
        File(xfwm4Dir, "right-inactive.png").writeBytes(leftInactive)
        File(xfwm4Dir, "bottom-active.png").writeBytes(bottomActive)
        File(xfwm4Dir, "bottom-inactive.png").writeBytes(bottomInactive)
        File(xfwm4Dir, "bottom-left-active.png").writeBytes(cornerActive)
        File(xfwm4Dir, "bottom-left-inactive.png").writeBytes(cornerInactive)
        File(xfwm4Dir, "bottom-right-active.png").writeBytes(cornerActive)
        File(xfwm4Dir, "bottom-right-inactive.png").writeBytes(cornerInactive)

        // Window buttons (active, inactive, prelight, pressed)
        writeButtonVariants(xfwm4Dir, "close", Glyph.CLOSE, COLOR_CLOSE_ACTIVE, COLOR_CLOSE_PRELIGHT, COLOR_CLOSE_PRESSED)
        writeButtonVariants(xfwm4Dir, "maximize", Glyph.MAXIMIZE, COLOR_BTN_ACTIVE, COLOR_BTN_PRELIGHT, COLOR_BTN_PRESSED)
        writeButtonVariants(xfwm4Dir, "maximize-toggled", Glyph.UNMAXIMIZE, COLOR_BTN_ACTIVE, COLOR_BTN_PRELIGHT, COLOR_BTN_PRESSED)
        writeButtonVariants(xfwm4Dir, "hide", Glyph.MINIMIZE, COLOR_BTN_ACTIVE, COLOR_BTN_PRELIGHT, COLOR_BTN_PRESSED)
        writeButtonVariants(xfwm4Dir, "menu", Glyph.MENU, 0, COLOR_BTN_PRELIGHT, COLOR_BTN_PRESSED)
    }

    private enum class Glyph { CLOSE, MAXIMIZE, UNMAXIMIZE, MINIMIZE, MENU }

    private fun writeButtonVariants(
        dir: File,
        name: String,
        glyph: Glyph,
        activeCircle: Int,
        prelightCircle: Int,
        pressedCircle: Int
    ) {
        val inactiveCircle = if (activeCircle == 0) 0 else COLOR_BTN_INACTIVE
        File(dir, "$name-active.png").writeBytes(
            renderButton(glyph, COLOR_BAR_ACTIVE, COLOR_BORDER_ACTIVE, activeCircle, COLOR_GLYPH_ACTIVE)
        )
        File(dir, "$name-inactive.png").writeBytes(
            renderButton(glyph, COLOR_BAR_INACTIVE, COLOR_BORDER_INACTIVE, inactiveCircle, COLOR_GLYPH_INACTIVE)
        )
        File(dir, "$name-prelight.png").writeBytes(
            renderButton(glyph, COLOR_BAR_ACTIVE, COLOR_BORDER_ACTIVE, prelightCircle, COLOR_GLYPH_ACTIVE)
        )
        File(dir, "$name-pressed.png").writeBytes(
            renderButton(glyph, COLOR_BAR_ACTIVE, COLOR_BORDER_ACTIVE, pressedCircle, COLOR_GLYPH_ACTIVE)
        )
    }

    private fun renderSolid(w: Int, h: Int, color: Int): ByteArray {
        val canvas = RgbaCanvas(w, h)
        canvas.fill(color)
        return encodePng(canvas)
    }

    private fun renderTitleBar(
        w: Int,
        h: Int,
        bgColor: Int,
        borderColor: Int,
        leftBorderPx: Int,
        rightBorderPx: Int
    ): ByteArray {
        val canvas = RgbaCanvas(w, h)
        canvas.fill(bgColor)
        for (x in 0 until w) {
            canvas.setPixel(x, h - 1, borderColor)
        }
        for (y in 0 until h) {
            for (lx in 0 until leftBorderPx) canvas.setPixel(lx, y, borderColor)
            for (rx in 0 until rightBorderPx) canvas.setPixel(w - 1 - rx, y, borderColor)
        }
        return encodePng(canvas)
    }

    private fun renderButton(
        glyph: Glyph,
        bgColor: Int,
        borderColor: Int,
        circleColor: Int,
        glyphColor: Int
    ): ByteArray {
        val canvas = RgbaCanvas(BUTTON_WIDTH, BUTTON_HEIGHT)
        canvas.fill(bgColor)
        for (x in 0 until BUTTON_WIDTH) {
            canvas.setPixel(x, BUTTON_HEIGHT - 1, borderColor)
        }

        val cx = BUTTON_WIDTH / 2.0
        val cy = (BUTTON_HEIGHT - 1) / 2.0
        if (circleColor != 0) {
            canvas.drawFilledCircle(cx, cy, 19.0, circleColor)
        }

        val halfStroke = 1.75
        when (glyph) {
            Glyph.CLOSE -> {
                val d = 7.5
                canvas.drawLine(cx - d, cy - d, cx + d, cy + d, halfStroke, glyphColor)
                canvas.drawLine(cx - d, cy + d, cx + d, cy - d, halfStroke, glyphColor)
            }
            Glyph.MAXIMIZE -> {
                val s = 7.5
                canvas.drawLine(cx - s, cy - s, cx + s, cy - s, halfStroke, glyphColor)
                canvas.drawLine(cx - s, cy + s, cx + s, cy + s, halfStroke, glyphColor)
                canvas.drawLine(cx - s, cy - s, cx - s, cy + s, halfStroke, glyphColor)
                canvas.drawLine(cx + s, cy - s, cx + s, cy + s, halfStroke, glyphColor)
            }
            Glyph.UNMAXIMIZE -> {
                val stroke = 1.5
                // Back square (top-right)
                canvas.drawLine(cx - 3.5, cy - 8.5, cx + 8.0, cy - 8.5, stroke, glyphColor)
                canvas.drawLine(cx + 8.0, cy - 8.5, cx + 8.0, cy + 3.0, stroke, glyphColor)
                canvas.drawLine(cx + 4.0, cy + 3.0, cx + 8.0, cy + 3.0, stroke, glyphColor)
                canvas.drawLine(cx - 3.5, cy - 8.5, cx - 3.5, cy - 4.0, stroke, glyphColor)
                // Front square (bottom-left)
                canvas.drawLine(cx - 8.0, cy - 4.0, cx + 4.0, cy - 4.0, stroke, glyphColor)
                canvas.drawLine(cx - 8.0, cy + 8.0, cx + 4.0, cy + 8.0, stroke, glyphColor)
                canvas.drawLine(cx - 8.0, cy - 4.0, cx - 8.0, cy + 8.0, stroke, glyphColor)
                canvas.drawLine(cx + 4.0, cy - 4.0, cx + 4.0, cy + 8.0, stroke, glyphColor)
            }
            Glyph.MINIMIZE -> {
                val d = 8.0
                canvas.drawLine(cx - d, cy + 2.0, cx + d, cy + 2.0, halfStroke, glyphColor)
            }
            Glyph.MENU -> {
                val d = 8.0
                val stroke = 1.5
                canvas.drawLine(cx - d, cy - 6.0, cx + d, cy - 6.0, stroke, glyphColor)
                canvas.drawLine(cx - d, cy, cx + d, cy, stroke, glyphColor)
                canvas.drawLine(cx - d, cy + 6.0, cx + d, cy + 6.0, stroke, glyphColor)
            }
        }

        return encodePng(canvas)
    }

    private class RgbaCanvas(val width: Int, val height: Int) {
        val pixels = IntArray(width * height)

        fun fill(argb: Int) {
            pixels.fill(argb)
        }

        fun setPixel(x: Int, y: Int, argb: Int) {
            if (x in 0 until width && y in 0 until height) {
                pixels[y * width + x] = argb
            }
        }

        fun blendPixel(x: Int, y: Int, argb: Int, coverage: Double) {
            if (x !in 0 until width || y !in 0 until height) return
            val srcA = ((argb ushr 24) and 0xFF) / 255.0 * coverage.coerceIn(0.0, 1.0)
            if (srcA <= 0.0) return
            val idx = y * width + x
            val dst = pixels[idx]
            val dstR = (dst ushr 16) and 0xFF
            val dstG = (dst ushr 8) and 0xFF
            val dstB = dst and 0xFF
            val srcR = (argb ushr 16) and 0xFF
            val srcG = (argb ushr 8) and 0xFF
            val srcB = argb and 0xFF
            val outR = (srcR * srcA + dstR * (1.0 - srcA) + 0.5).toInt().coerceIn(0, 255)
            val outG = (srcG * srcA + dstG * (1.0 - srcA) + 0.5).toInt().coerceIn(0, 255)
            val outB = (srcB * srcA + dstB * (1.0 - srcA) + 0.5).toInt().coerceIn(0, 255)
            pixels[idx] = (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB
        }

        fun drawFilledCircle(cx: Double, cy: Double, radius: Double, argb: Int) {
            val x0 = max(0, (cx - radius - 2).toInt())
            val x1 = min(width - 1, (cx + radius + 2).toInt())
            val y0 = max(0, (cy - radius - 2).toInt())
            val y1 = min(height - 1, (cy + radius + 2).toInt())
            for (y in y0..y1) {
                for (x in x0..x1) {
                    val dist = sqrt((x + 0.5 - cx) * (x + 0.5 - cx) + (y + 0.5 - cy) * (y + 0.5 - cy))
                    val cov = (radius + 0.5 - dist).coerceIn(0.0, 1.0)
                    if (cov > 0.0) blendPixel(x, y, argb, cov)
                }
            }
        }

        fun drawLine(x1: Double, y1: Double, x2: Double, y2: Double, halfThickness: Double, argb: Int) {
            val minX = max(0, (min(x1, x2) - halfThickness - 2).toInt())
            val maxX = min(width - 1, (max(x1, x2) + halfThickness + 2).toInt())
            val minY = max(0, (min(y1, y2) - halfThickness - 2).toInt())
            val maxY = min(height - 1, (max(y1, y2) + halfThickness + 2).toInt())
            val dx = x2 - x1
            val dy = y2 - y1
            val lenSq = dx * dx + dy * dy
            for (y in minY..maxY) {
                for (x in minX..maxX) {
                    val px = x + 0.5
                    val py = y + 0.5
                    val t = if (lenSq > 0.0) {
                        (((px - x1) * dx + (py - y1) * dy) / lenSq).coerceIn(0.0, 1.0)
                    } else {
                        0.0
                    }
                    val nx = x1 + t * dx
                    val ny = y1 + t * dy
                    val dist = sqrt((px - nx) * (px - nx) + (py - ny) * (py - ny))
                    val cov = (halfThickness + 0.5 - dist).coerceIn(0.0, 1.0)
                    if (cov > 0.0) blendPixel(x, y, argb, cov)
                }
            }
        }
    }

    private fun encodePng(canvas: RgbaCanvas): ByteArray {
        val raw = ByteArray(canvas.height * (1 + canvas.width * 4))
        var pos = 0
        for (y in 0 until canvas.height) {
            raw[pos++] = 0 // filter type: None
            val rowOff = y * canvas.width
            for (x in 0 until canvas.width) {
                val p = canvas.pixels[rowOff + x]
                raw[pos++] = ((p ushr 16) and 0xFF).toByte()
                raw[pos++] = ((p ushr 8) and 0xFF).toByte()
                raw[pos++] = (p and 0xFF).toByte()
                raw[pos++] = ((p ushr 24) and 0xFF).toByte()
            }
        }

        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
        deflater.setInput(raw)
        deflater.finish()
        val idatOut = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            idatOut.write(buf, 0, n)
        }
        deflater.end()

        val out = ByteArrayOutputStream()
        val dos = DataOutputStream(out)
        dos.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))

        val ihdr = ByteArrayOutputStream()
        DataOutputStream(ihdr).use { h ->
            h.writeInt(canvas.width)
            h.writeInt(canvas.height)
            h.writeByte(8) // bit depth
            h.writeByte(6) // color type: RGBA
            h.writeByte(0) // compression
            h.writeByte(0) // filter
            h.writeByte(0) // interlace
        }
        writeChunk(dos, "IHDR", ihdr.toByteArray())
        writeChunk(dos, "IDAT", idatOut.toByteArray())
        writeChunk(dos, "IEND", ByteArray(0))
        dos.flush()
        return out.toByteArray()
    }

    private fun writeChunk(dos: DataOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        dos.writeInt(data.size)
        dos.write(typeBytes)
        dos.write(data)
        val crc = CRC32()
        crc.update(typeBytes)
        crc.update(data)
        dos.writeInt(crc.value.toInt())
    }
}
