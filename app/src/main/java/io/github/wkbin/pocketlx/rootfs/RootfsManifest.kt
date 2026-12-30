package io.github.wkbin.pocketlx.rootfs

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

enum class Distro(val id: String, val displayName: String) {
    ALPINE("alpine", "Alpine Linux 3.21"),
    UBUNTU_NOBLE("ubuntu-noble", "Ubuntu 24.04 LTS (Noble)");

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
        val deb822 = """
            Types: deb
            URIs: $cleanUri
            Suites: noble noble-updates noble-backports noble-security
            Components: main restricted universe multiverse
            Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg
        """.trimIndent() + "\n"
        File(sourcesDir, "ubuntu.sources").writeText(deb822, Charsets.UTF_8)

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
            legacyList.writeText(updated.joinToString("\n") + "\n", Charsets.UTF_8)
        }
    }
}
