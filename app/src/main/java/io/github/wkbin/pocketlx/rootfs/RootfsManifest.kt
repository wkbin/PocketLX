package io.github.wkbin.pocketlx.rootfs

import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.security.MessageDigest

enum class Distro(val id: String, val displayName: String) {
    ALPINE("alpine", "Alpine Linux 3.21"),
    UBUNTU_NOBLE("ubuntu-noble", "Ubuntu 24.04 LTS (Noble)"),
    DEBIAN_BOOKWORM("debian-bookworm", "Debian 12 (Bookworm)"),
    DEEPIN_CRIMSON("deepin-crimson", "Deepin 27.0.0 (Crimson)"),
    ARCH_LINUX("arch", "Arch Linux (Rolling)");

    companion object {
        fun fromId(id: String?): Distro? = entries.firstOrNull { it.id.equals(id, ignoreCase = true) }
    }
}

data class RootfsReadySentinel(
    val distro: String,
    val version: String,
    val sha256: String,
    val extractedAt: Long,
    val desktop: String = DesktopEnvironment.XFCE.id
) {
    fun toJson(): String {
        return buildString {
            append("{\n")
            append("  \"distro\": \"").append(escapeJson(distro)).append("\",\n")
            append("  \"version\": \"").append(escapeJson(version)).append("\",\n")
            append("  \"desktop\": \"").append(escapeJson(desktop)).append("\",\n")
            append("  \"sha256\": \"").append(escapeJson(sha256)).append("\",\n")
            append("  \"extractedAt\": ").append(extractedAt).append('\n')
            append("}")
        }
    }

    companion object {
        fun fromJson(json: String): RootfsReadySentinel? {
            val trimmed = json.trim()
            if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
            val distro = extractJsonString(trimmed, "distro") ?: return null
            val version = extractJsonString(trimmed, "version") ?: return null
            val desktop = extractJsonString(trimmed, "desktop") ?: DesktopEnvironment.XFCE.id
            val sha256 = extractJsonString(trimmed, "sha256") ?: ""
            val extractedAt = extractJsonLong(trimmed, "extractedAt") ?: 0L
            return RootfsReadySentinel(
                distro = distro,
                version = version,
                sha256 = sha256,
                extractedAt = extractedAt,
                desktop = desktop
            )
        }

        private fun escapeJson(s: String): String {
            val sb = StringBuilder(s.length)
            for (c in s) {
                when (c) {
                    '\\' -> sb.append("\\\\")
                    '"' -> sb.append("\\\"")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> sb.append(c)
                }
            }
            return sb.toString()
        }

        private fun extractJsonString(json: String, key: String): String? {
            val pattern = Regex("\"${Regex.escape(key)}\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
            val match = pattern.find(json) ?: return null
            val raw = match.groupValues[1]
            val sb = StringBuilder(raw.length)
            var i = 0
            while (i < raw.length) {
                val c = raw[i]
                if (c == '\\' && i + 1 < raw.length) {
                    val next = raw[i + 1]
                    when (next) {
                        '\\' -> sb.append('\\')
                        '"' -> sb.append('"')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        else -> sb.append(next)
                    }
                    i += 2
                } else {
                    sb.append(c)
                    i++
                }
            }
            return sb.toString()
        }

        private fun extractJsonLong(json: String, key: String): Long? {
            val pattern = Regex("\"${Regex.escape(key)}\"\\s*:\\s*(-?\\d+)")
            val match = pattern.find(json) ?: return null
            return match.groupValues[1].toLongOrNull()
        }
    }
}

object RootfsManifest {
    const val READY_FILENAME = ".pocketlx_ready"
    private val HEX_64_REGEX = Regex("\\b([0-9a-fA-F]{64})\\b")

    fun readyFile(rootfsDir: File): File = File(rootfsDir, READY_FILENAME)

    fun writeReadySentinel(rootfsDir: File, sentinel: RootfsReadySentinel) {
        if (!rootfsDir.exists()) {
            rootfsDir.mkdirs()
        }
        readyFile(rootfsDir).writeText(sentinel.toJson() + "\n", Charsets.UTF_8)
    }

    fun readFrom(rootfsDir: File): RootfsReadySentinel? {
        val f = readyFile(rootfsDir)
        if (!f.exists() || !f.isFile) return null
        return try {
            RootfsReadySentinel.fromJson(f.readText(Charsets.UTF_8))
        } catch (_: Throwable) {
            null
        }
    }

    fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        FileInputStream(file).use { fis ->
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun verifySha256(file: File, expectedSha256: String): Boolean {
        val expected = expectedSha256.trim().lowercase()
        if (expected.length != 64 || !expected.all { it in '0'..'9' || it in 'a'..'f' }) {
            return false
        }
        if (!file.exists() || !file.isFile) return false
        return computeSha256(file) == expected
    }

    fun parseSha256Manifest(content: String, expectedFilename: String? = null): String? {
        val lines = content.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toList()
        if (lines.isEmpty()) return null

        if (!expectedFilename.isNullOrBlank()) {
            for (line in lines) {
                if (line.contains(expectedFilename)) {
                    val m = HEX_64_REGEX.find(line)
                    if (m != null) return m.groupValues[1].lowercase()
                }
            }
        }
        for (line in lines) {
            val m = HEX_64_REGEX.find(line)
            if (m != null) return m.groupValues[1].lowercase()
        }
        return null
    }

    private fun writeTextReplacingSymlink(file: File, text: String) {
        file.parentFile?.mkdirs()
        val path = file.toPath()
        if (Files.isSymbolicLink(path)) {
            Files.deleteIfExists(path)
        }
        file.writeText(text, Charsets.UTF_8)
    }

    private fun readOsReleaseCodename(rootfsDir: File): String? {
        val candidates = listOf(
            File(rootfsDir, "etc/os-release"),
            File(rootfsDir, "usr/lib/os-release")
        )
        val validRegex = Regex("^[a-z0-9-]+$")
        for (file in candidates) {
            if (!file.exists() || !file.isFile) continue
            val codename = runCatching {
                file.readLines(Charsets.UTF_8).firstNotNullOfOrNull { rawLine ->
                    val trimmed = rawLine.trim()
                    if (trimmed.startsWith("VERSION_CODENAME=")) {
                        trimmed.removePrefix("VERSION_CODENAME=")
                            .trim()
                            .trim('"', '\'')
                            .lowercase()
                            .takeIf { validRegex.matches(it) }
                    } else {
                        null
                    }
                }
            }.getOrNull()
            if (!codename.isNullOrBlank()) return codename
        }
        return null
    }

    fun configureUbuntuAptMirror(
        rootfsDir: File,
        aptMirror: AptMirrorPreset,
        arch: GuestArch = GuestArch.host()
    ) {
        val sourcesDir = File(rootfsDir, "etc/apt/sources.list.d")
        if (!sourcesDir.exists()) {
            sourcesDir.mkdirs()
        }
        val cleanUri = aptMirror.uriFor(arch).trim().trimEnd('/')
        val suite = readOsReleaseCodename(rootfsDir) ?: "noble"
        val deb822 = """
            Types: deb
            URIs: $cleanUri
            Suites: $suite $suite-updates $suite-backports $suite-security
            Components: main restricted universe multiverse
            Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg
        """.trimIndent() + "\n"
        writeTextReplacingSymlink(File(sourcesDir, "ubuntu.sources"), deb822)

        val legacyList = File(rootfsDir, "etc/apt/sources.list")
        if (legacyList.exists() && legacyList.isFile) {
            val lines = legacyList.readLines(Charsets.UTF_8)
            val updated = lines.map { line ->
                val trimmed = line.trim()
                if (trimmed.startsWith("deb ") &&
                    (trimmed.contains("ubuntu-ports") ||
                        trimmed.contains("archive.ubuntu.com") ||
                        trimmed.contains("security.ubuntu.com"))
                ) {
                    "# Disabled by PocketLX (managed via /etc/apt/sources.list.d/ubuntu.sources): $line"
                } else {
                    line
                }
            }
            writeTextReplacingSymlink(legacyList, updated.joinToString("\n") + "\n")
        }
    }

    fun configureDebianAptMirror(
        rootfsDir: File,
        aptMirror: AptMirrorPreset
    ) {
        val sourcesDir = File(rootfsDir, "etc/apt/sources.list.d")
        if (!sourcesDir.exists()) {
            sourcesDir.mkdirs()
        }
        val mainUri = aptMirror.debianUri().trim().trimEnd('/')
        val securityUri = aptMirror.debianSecurityUri().trim().trimEnd('/')
        val suite = readOsReleaseCodename(rootfsDir) ?: "bookworm"
        val components = if (suite == "bullseye" || suite == "buster") {
            "main contrib non-free"
        } else {
            "main contrib non-free non-free-firmware"
        }
        val deb822 = """
            Types: deb
            URIs: $mainUri
            Suites: $suite $suite-updates $suite-backports
            Components: $components
            Signed-By: /usr/share/keyrings/debian-archive-keyring.gpg

            Types: deb
            URIs: $securityUri
            Suites: $suite-security
            Components: $components
            Signed-By: /usr/share/keyrings/debian-archive-keyring.gpg
        """.trimIndent() + "\n"
        writeTextReplacingSymlink(File(sourcesDir, "debian.sources"), deb822)

        val legacyList = File(rootfsDir, "etc/apt/sources.list")
        if (legacyList.exists() && legacyList.isFile) {
            val lines = legacyList.readLines(Charsets.UTF_8)
            val updated = lines.map { line ->
                val trimmed = line.trim()
                if (trimmed.startsWith("deb ") &&
                    (trimmed.contains("deb.debian.org") ||
                        trimmed.contains("security.debian.org") ||
                        trimmed.contains("/debian"))
                ) {
                    "# Disabled by PocketLX (managed via /etc/apt/sources.list.d/debian.sources): $line"
                } else {
                    line
                }
            }
            writeTextReplacingSymlink(legacyList, updated.joinToString("\n") + "\n")
        }
    }

    fun configureDeepinAptSource(
        rootfsDir: File,
        aptMirror: AptMirrorPreset
    ) {
        val sourcesDir = File(rootfsDir, "etc/apt/sources.list.d")
        if (!sourcesDir.exists()) {
            sourcesDir.mkdirs()
        }
        val uri = aptMirror.deepinUri().trim().trimEnd('/')
        val deb822 = """
            Types: deb
            URIs: $uri
            Suites: crimson
            Components: main community commercial
            Signed-By: /usr/share/keyrings/deepin-archive-keyring.gpg
        """.trimIndent() + "\n"
        writeTextReplacingSymlink(File(sourcesDir, "deepin.sources"), deb822)

        val legacyList = File(rootfsDir, "etc/apt/sources.list")
        if (legacyList.exists() && legacyList.isFile) {
            val lines = legacyList.readLines(Charsets.UTF_8)
            val updated = lines.map { line ->
                val trimmed = line.trim()
                if (trimmed.startsWith("deb ") &&
                    (trimmed.contains("community-packages.deepin.com") ||
                        trimmed.contains("cdimage.deepin.com"))
                ) {
                    "# Disabled by PocketLX (managed via /etc/apt/sources.list.d/deepin.sources): $line"
                } else {
                    line
                }
            }
            writeTextReplacingSymlink(legacyList, updated.joinToString("\n") + "\n")
        }
    }

    fun configureArchPacman(
        rootfsDir: File,
        aptMirror: AptMirrorPreset,
        arch: GuestArch = GuestArch.host()
    ) {
        val pacmanDir = File(rootfsDir, "etc/pacman.d")
        if (!pacmanDir.exists()) {
            pacmanDir.mkdirs()
        }
        val primary = aptMirror.archMirrorUrl(arch)
        val official = MirrorConfig.APT_OFFICIAL.archMirrorUrl(arch)
        val mirrorlist = buildString {
            append("# Managed by PocketLX\n")
            append("Server = ").append(primary).append('\n')
            if (official != primary) {
                append("Server = ").append(official).append('\n')
            }
        }
        writeTextReplacingSymlink(File(pacmanDir, "mirrorlist"), mirrorlist)

        val pacmanConf = File(rootfsDir, "etc/pacman.conf")
        val requiredIgnorePkgs = listOf(
            "linux-aarch64",
            "linux-aarch64-headers",
            "linux",
            "linux-headers",
            "linux-lts",
            "linux-firmware",
            "linux-firmware-*"
        )
        val ignorePkgLine = "IgnorePkg = ${requiredIgnorePkgs.joinToString(" ")}"
        val noExtractLine = "NoExtract = etc/resolv.conf"
        if (!pacmanConf.exists() || !pacmanConf.isFile) {
            pacmanConf.parentFile?.mkdirs()
            val defaultConf = """
                [options]
                HoldPkg = pacman glibc
                Architecture = auto
                DisableSandbox
                $ignorePkgLine
                $noExtractLine
                SigLevel = Required DatabaseOptional
                LocalFileSigLevel = Optional

                [core]
                Include = /etc/pacman.d/mirrorlist

                [extra]
                Include = /etc/pacman.d/mirrorlist
            """.trimIndent() + "\n"
            writeTextReplacingSymlink(pacmanConf, defaultConf)
            return
        }

        val lines = pacmanConf.readLines(Charsets.UTF_8).toMutableList()
        var inOptions = false
        var optionsStart = -1
        var optionsEnd = lines.size
        var hasDisableSandbox = false
        var hasIgnorePkg = false
        var hasNoExtract = false

        for (i in lines.indices) {
            val trimmed = lines[i].trim()
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                if (inOptions) {
                    optionsEnd = i
                    inOptions = false
                } else if (trimmed.equals("[options]", ignoreCase = true)) {
                    inOptions = true
                    optionsStart = i
                }
                continue
            }
            if (!inOptions) continue

            when {
                trimmed == "DisableSandbox" -> {
                    hasDisableSandbox = true
                }
                trimmed.matches(Regex("""^#\s*DisableSandbox\b.*$""")) -> {
                    if (!hasDisableSandbox) {
                        lines[i] = "DisableSandbox"
                        hasDisableSandbox = true
                    }
                }
                trimmed.matches(Regex("""^DownloadUser\s*=.*$""")) -> {
                    lines[i] = "# ${lines[i]} # Disabled by PocketLX (rootless lxloader)"
                }
                trimmed.matches(Regex("""^CheckSpace\b.*$""")) -> {
                    lines[i] = "# ${lines[i]} # Disabled by PocketLX (rootless VFS)"
                }
                trimmed.matches(Regex("""^IgnorePkg\s*=.*$""")) -> {
                    val eq = lines[i].indexOf('=')
                    val existing = if (eq >= 0) {
                        lines[i].substring(eq + 1).trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }
                    } else {
                        emptyList()
                    }
                    val merged = LinkedHashSet<String>(existing)
                    merged.addAll(requiredIgnorePkgs)
                    lines[i] = "IgnorePkg = ${merged.joinToString(" ")}"
                    hasIgnorePkg = true
                }
                trimmed.matches(Regex("""^NoExtract\s*=.*$""")) -> {
                    val eq = lines[i].indexOf('=')
                    val existing = if (eq >= 0) {
                        lines[i].substring(eq + 1).trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }
                    } else {
                        emptyList()
                    }
                    if ("etc/resolv.conf" !in existing) {
                        lines[i] = "NoExtract = ${(existing + "etc/resolv.conf").joinToString(" ")}"
                    }
                    hasNoExtract = true
                }
            }
        }

        val toInsert = mutableListOf<String>()
        if (!hasDisableSandbox) toInsert.add("DisableSandbox")
        if (!hasIgnorePkg) toInsert.add(ignorePkgLine)
        if (!hasNoExtract) toInsert.add(noExtractLine)

        if (toInsert.isNotEmpty()) {
            if (optionsStart == -1) {
                lines.add(0, "[options]")
                lines.addAll(1, toInsert)
                lines.add(1 + toInsert.size, "")
            } else {
                var insertAt = optionsEnd
                while (insertAt > optionsStart + 1 && lines[insertAt - 1].isBlank()) {
                    insertAt--
                }
                lines.addAll(insertAt, toInsert)
            }
        }

        writeTextReplacingSymlink(pacmanConf, lines.joinToString("\n") + "\n")
    }
}
