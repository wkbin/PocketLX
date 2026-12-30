package io.github.wkbin.pocketlx

import io.github.wkbin.pocketlx.display.HiDpiXfwmThemeGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.nio.file.Files

class HiDpiXfwmThemeGeneratorTest {

    private fun readPngDimensions(file: File): Pair<Int, Int> {
        val bytes = file.readBytes()
        assertTrue("File too small for PNG: ${file.name}", bytes.size > 24)
        assertEquals(0x89.toByte(), bytes[0])
        assertEquals('P'.code.toByte(), bytes[1])
        assertEquals('N'.code.toByte(), bytes[2])
        assertEquals('G'.code.toByte(), bytes[3])
        DataInputStream(ByteArrayInputStream(bytes, 16, 8)).use { dis ->
            return dis.readInt() to dis.readInt()
        }
    }

    @Test
    fun installTheme_writesValidThemercAndSizedPngAssets() {
        val tempDir = Files.createTempDirectory("pocketlx_xfwm_theme").toFile()
        try {
            HiDpiXfwmThemeGenerator.installTheme(tempDir)

            val themerc = File(tempDir, "themerc")
            assertTrue(themerc.exists())
            val rcText = themerc.readText()
            assertTrue(rcText.contains("frame_border_top=0"))
            assertTrue(rcText.contains("active_text_color=#F3F4F6"))

            val titleFile = File(tempDir, "title-1-active.png")
            assertTrue(titleFile.exists())
            assertEquals(8 to 64, readPngDimensions(titleFile))

            for (btn in listOf("close", "maximize", "maximize-toggled", "hide", "menu")) {
                for (state in listOf("active", "inactive", "prelight", "pressed")) {
                    val f = File(tempDir, "$btn-$state.png")
                    assertTrue("Missing ${f.name}", f.exists())
                    assertEquals("Bad size for ${f.name}", 56 to 64, readPngDimensions(f))
                }
            }

            assertTrue(File(tempDir, "top-left-active.png").exists())
            assertTrue(File(tempDir, "top-right-active.png").exists())
            assertTrue(File(tempDir, "left-active.png").exists())
            assertTrue(File(tempDir, "right-active.png").exists())
            assertTrue(File(tempDir, "bottom-active.png").exists())
            assertTrue(File(tempDir, "bottom-left-active.png").exists())
            assertTrue(File(tempDir, "bottom-right-active.png").exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
