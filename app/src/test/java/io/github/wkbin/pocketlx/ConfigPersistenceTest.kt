package io.github.wkbin.pocketlx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigPersistenceTest {

    @Test
    fun upsertIniKeyPreservesUserThemeAndUpdatesOnlyTargetKey() {
        val original = """
            [General]
            ColorScheme=BreezeLight
            font=Inter,11,-1,5,50,0,0,0,0,0

            [Icons]
            Theme=Papirus

            [org.kde.kdecoration2]
            theme=McMojave
        """.trimIndent() + "\n"

        val withScale = RootfsManager.upsertIniKey(original, "KScreen", "ScaleFactor", "1.5")
        assertTrue(withScale.contains("ColorScheme=BreezeLight"))
        assertTrue(withScale.contains("Theme=Papirus"))
        assertTrue(withScale.contains("theme=McMojave"))
        assertEquals("1.5", RootfsManager.readIniKey(withScale, "KScreen", "ScaleFactor"))

        val updatedScale = RootfsManager.upsertIniKey(withScale, "KScreen", "ScaleFactor", "2")
        assertEquals("2", RootfsManager.readIniKey(updatedScale, "KScreen", "ScaleFactor"))
        assertEquals("Papirus", RootfsManager.readIniKey(updatedScale, "Icons", "Theme"))
    }

    @Test
    fun readIniKeyReadsCustomCursorThemeOrReturnsNull() {
        val ini = """
            [Mouse]
            cursorSize=36
            cursorTheme=Bibata-Modern-Ice
        """.trimIndent()
        assertEquals("Bibata-Modern-Ice", RootfsManager.readIniKey(ini, "Mouse", "cursorTheme"))
        assertNull(RootfsManager.readIniKey(ini, "Mouse", "missingKey"))
    }

    @Test
    fun updateXfconfPropertyPreservesThemeAndIcons() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <channel name="xsettings" version="1.0">
              <property name="Net" type="empty">
                <property name="ThemeName" type="string" value="Nordic"/>
                <property name="IconThemeName" type="string" value="Tela"/>
                <property name="CursorThemeName" type="string" value="Bibata"/>
              </property>
              <property name="Gdk" type="empty">
                <property name="WindowScalingFactor" type="int" value="1"/>
              </property>
              <property name="Xft" type="empty">
                <property name="DPI" type="int" value="96"/>
              </property>
            </channel>
        """.trimIndent()

        var updated = RootfsManager.updateXfconfProperty(xml, "WindowScalingFactor", "int", "2")
        updated = RootfsManager.updateXfconfProperty(updated, "DPI", "int", "144")

        assertTrue(updated.contains("""<property name="ThemeName" type="string" value="Nordic"/>"""))
        assertTrue(updated.contains("""<property name="IconThemeName" type="string" value="Tela"/>"""))
        assertTrue(updated.contains("""<property name="CursorThemeName" type="string" value="Bibata"/>"""))
        assertTrue(updated.contains("""<property name="WindowScalingFactor" type="int" value="2"/>"""))
        assertTrue(updated.contains("""<property name="DPI" type="int" value="144"/>"""))
    }

    @Test
    fun desktopEnvRespectsCursorThemeOverride() {
        val session = PocketLxSession("/data/app/liblxloader.so", "/data/user/0/pkg/files/rootfs")
        val env = session.buildUbuntuDesktopEnv(
            DesktopLaunchConfig(
                desktop = io.github.wkbin.pocketlx.rootfs.DesktopEnvironment.KDE,
                cursorThemeOverride = "Bibata-Modern-Ice"
            )
        ).associate {
            val idx = it.indexOf('=')
            it.substring(0, idx) to it.substring(idx + 1)
        }
        assertEquals("Bibata-Modern-Ice", env["XCURSOR_THEME"])
    }
}
