package io.github.wkbin.pocketlx.shortcuts

import java.io.File
import java.util.Locale

data class DesktopAppEntry(
    val id: String,
    val name: String,
    val execCommand: String,
    val iconName: String,
    val iconFile: File? = null,
    val terminal: Boolean = false,
    val categories: String = ""
)

object DesktopEntryScanner {

    private val FIELD_CODE_REGEX = Regex("""\s+%[fFuUdDnNickvm]""")
    private val SEARCH_DIRS = listOf(
        "root/.local/share/applications",
        "usr/share/applications",
        "usr/local/share/applications"
    )

    fun scan(rootfsDir: File, preferChinese: Boolean): List<DesktopAppEntry> {
        val seenIds = mutableSetOf<String>()
        val results = mutableListOf<DesktopAppEntry>()
        for (rel in SEARCH_DIRS) {
            val dir = File(rootfsDir, rel)
            if (!dir.exists() || !dir.isDirectory) continue
            val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".desktop") } ?: continue
            for (f in files) {
                val entry = runCatching {
                    parseDesktopFile(f.nameWithoutExtension, f.readText(Charsets.UTF_8), preferChinese)
                }.getOrNull() ?: continue
                if (!seenIds.add(entry.id)) continue
                val iconFile = resolveIcon(rootfsDir, entry.iconName)
                results.add(entry.copy(iconFile = iconFile))
            }
        }
        return results.sortedBy { it.name.lowercase(Locale.US) }
    }

    fun parseDesktopFile(id: String, content: String, preferChinese: Boolean): DesktopAppEntry? {
        var inDesktopEntry = false
        val map = mutableMapOf<String, String>()
        for (rawLine in content.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith('#')) continue
            if (line.startsWith('[') && line.endsWith(']')) {
                inDesktopEntry = (line == "[Desktop Entry]")
                continue
            }
            if (!inDesktopEntry) continue
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val key = line.substring(0, eq).trim()
            val value = line.substring(eq + 1).trim()
            map.putIfAbsent(key, value)
        }

        val type = map["Type"] ?: "Application"
        if (!type.equals("Application", ignoreCase = true)) return null
        if (map["NoDisplay"].equals("true", ignoreCase = true)) return null
        if (map["Hidden"].equals("true", ignoreCase = true)) return null

        val rawExec = map["Exec"].orEmpty().trim()
        val cleanedExec = cleanExecCommand(rawExec)
        if (cleanedExec.isEmpty()) return null

        val name = if (preferChinese) {
            map["Name[zh_CN]"]?.takeIf { it.isNotBlank() }
                ?: map["Name[zh]"]?.takeIf { it.isNotBlank() }
                ?: map["Name"]
        } else {
            map["Name"]
        }?.trim().orEmpty().ifEmpty { id }

        val icon = map["Icon"].orEmpty().trim()
        val terminal = map["Terminal"].equals("true", ignoreCase = true)
        val categories = map["Categories"].orEmpty()

        return DesktopAppEntry(
            id = id,
            name = name,
            execCommand = cleanedExec,
            iconName = icon,
            iconFile = null,
            terminal = terminal,
            categories = categories
        )
    }

    fun cleanExecCommand(rawExec: String): String {
        val stripped = FIELD_CODE_REGEX.replace(rawExec, "")
            .replace(Regex("""\s+"""), " ")
            .trim()
        return stripped
    }

    fun resolveIcon(rootfsDir: File, iconName: String): File? {
        if (iconName.isBlank()) return null
        if (iconName.startsWith('/')) {
            val direct = File(rootfsDir, iconName.trimStart('/'))
            if (direct.exists() && direct.isFile && isRasterIcon(direct.name)) return direct
            return null
        }

        val candidatePaths = listOf(
            "usr/share/icons/hicolor/256x256/apps/$iconName.png",
            "usr/share/icons/hicolor/128x128/apps/$iconName.png",
            "usr/share/icons/hicolor/64x64/apps/$iconName.png",
            "usr/share/icons/hicolor/48x48/apps/$iconName.png",
            "usr/share/pixmaps/$iconName.png",
            "usr/share/pixmaps/$iconName.xpm",
            "usr/share/icons/breeze/apps/48/$iconName.png",
            "usr/share/icons/Papirus/64x64/apps/$iconName.png"
        )
        for (rel in candidatePaths) {
            val f = File(rootfsDir, rel)
            if (f.exists() && f.isFile && isRasterIcon(f.name)) return f
        }
        return null
    }

    private fun isRasterIcon(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        return lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".webp")
    }
}
