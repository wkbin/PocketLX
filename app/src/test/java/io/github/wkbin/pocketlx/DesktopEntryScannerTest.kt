package io.github.wkbin.pocketlx

import io.github.wkbin.pocketlx.shortcuts.DesktopEntryScanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopEntryScannerTest {

    @Test
    fun parsesValidDesktopEntryAndStripsFieldCodes() {
        val raw = """
            [Desktop Entry]
            Type=Application
            Name=Firefox Web Browser
            Name[zh_CN]=火狐浏览器
            Exec=firefox %u
            Icon=firefox
            Terminal=false
            Categories=Network;WebBrowser;

            [Desktop Action new-window]
            Name=New Window
            Exec=firefox --new-window
        """.trimIndent()

        val zh = DesktopEntryScanner.parseDesktopFile("firefox", raw, preferChinese = true)
        assertNotNull(zh)
        assertEquals("火狐浏览器", zh?.name)
        assertEquals("firefox", zh?.execCommand)
        assertEquals("firefox", zh?.iconName)

        val en = DesktopEntryScanner.parseDesktopFile("firefox", raw, preferChinese = false)
        assertEquals("Firefox Web Browser", en?.name)
    }

    @Test
    fun skipsHiddenAndNoDisplayEntries() {
        val hidden = """
            [Desktop Entry]
            Type=Application
            Name=Helper
            Exec=/usr/bin/helper %F
            NoDisplay=true
        """.trimIndent()
        assertNull(DesktopEntryScanner.parseDesktopFile("helper", hidden, preferChinese = true))
        assertEquals("code --no-sandbox", DesktopEntryScanner.cleanExecCommand("code --no-sandbox %F %U"))
        assertTrue(DesktopEntryScanner.cleanExecCommand("vim %f").equals("vim"))
    }
}
