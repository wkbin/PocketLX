package io.github.wkbin.pocketlx.rootfs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MirrorConfigTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun chinaAcceleratedMirrorsConstructExpectedUrls() {
        val expectedGhProxyArchive =
            "https://gh-proxy.com/https://github.com/wkbin/PocketLX/releases/download/golden-latest/ubuntu-24.04-xfce-arm64.tar.zst"
        val expectedGhProxySha = "$expectedGhProxyArchive.sha256"
        val expectedGhProxyManifest =
            "https://gh-proxy.com/https://github.com/wkbin/PocketLX/releases/download/golden-latest/manifest.json"

        assertEquals(MirrorRegion.CHINA, MirrorConfig.PRESET_GH_PROXY.region)
        assertEquals(expectedGhProxyArchive, MirrorConfig.buildArchiveUrl(MirrorConfig.PRESET_GH_PROXY))
        assertEquals(expectedGhProxySha, MirrorConfig.buildSha256Url(MirrorConfig.PRESET_GH_PROXY))
        assertEquals(expectedGhProxyManifest, MirrorConfig.buildManifestUrl(MirrorConfig.PRESET_GH_PROXY.baseUrl))

        val expectedGhFastArchive =
            "https://ghfast.top/https://github.com/wkbin/PocketLX/releases/download/golden-latest/ubuntu-24.04-xfce-arm64.tar.zst"
        assertEquals(MirrorRegion.CHINA, MirrorConfig.PRESET_GHFAST.region)
        assertEquals(expectedGhFastArchive, MirrorConfig.buildArchiveUrl(MirrorConfig.PRESET_GHFAST))
        assertEquals("$expectedGhFastArchive.sha256", MirrorConfig.buildSha256Url(MirrorConfig.PRESET_GHFAST))
        assertEquals(
            "https://ghfast.top/https://github.com/wkbin/PocketLX/releases/download/golden-latest/manifest.json",
            MirrorConfig.buildManifestUrl(MirrorConfig.PRESET_GHFAST.baseUrl)
        )
    }

    @Test
    fun globalDirectMirrorConstructsExpectedUrls() {
        val expectedArchive =
            "https://github.com/wkbin/PocketLX/releases/download/golden-latest/ubuntu-24.04-xfce-arm64.tar.zst"
        assertEquals(MirrorRegion.GLOBAL, MirrorConfig.PRESET_GITHUB_DIRECT.region)
        assertEquals(expectedArchive, MirrorConfig.buildArchiveUrl(MirrorConfig.PRESET_GITHUB_DIRECT))
        assertEquals("$expectedArchive.sha256", MirrorConfig.buildSha256Url(MirrorConfig.PRESET_GITHUB_DIRECT))
        assertEquals(
            "https://github.com/wkbin/PocketLX/releases/download/golden-latest/manifest.json",
            MirrorConfig.buildManifestUrl(MirrorConfig.PRESET_GITHUB_DIRECT.baseUrl)
        )
    }

    @Test
    fun customMirrorNormalizesTrailingSlashesAndFullUrls() {
        val basePreset = MirrorConfig.customMirror("  https://cdn.example.com/pocketlx///  ")
        assertEquals(MirrorRegion.CUSTOM, basePreset.region)
        assertEquals(
            "https://cdn.example.com/pocketlx/ubuntu-24.04-xfce-arm64.tar.zst",
            MirrorConfig.buildArchiveUrl(basePreset)
        )
        assertEquals(
            "https://cdn.example.com/pocketlx/ubuntu-24.04-xfce-arm64.tar.zst.sha256",
            MirrorConfig.buildSha256Url(basePreset)
        )
        assertEquals(
            "https://cdn.example.com/pocketlx/manifest.json",
            MirrorConfig.buildManifestUrl(basePreset.baseUrl)
        )

        val fullArchiveUrl = "https://mirror.example.org/releases/custom-ubuntu.tar.zst"
        assertEquals(fullArchiveUrl, MirrorConfig.buildArchiveUrl(fullArchiveUrl))
        assertEquals("$fullArchiveUrl.sha256", MirrorConfig.buildSha256Url(fullArchiveUrl))
        assertEquals(
            "https://mirror.example.org/releases/manifest.json",
            MirrorConfig.buildManifestUrl(fullArchiveUrl)
        )

        val fullShaUrl = "https://mirror.example.org/releases/custom-ubuntu.tar.zst.sha256"
        assertEquals(fullShaUrl, MirrorConfig.buildSha256Url(fullShaUrl))

        assertEquals("", MirrorConfig.buildArchiveUrl("   "))
        assertEquals("", MirrorConfig.buildSha256Url(""))
        assertEquals("", MirrorConfig.buildManifestUrl("///"))
    }

    @Test
    fun configureUbuntuAptMirrorReplacesDeb822UriAndCommentsLegacySources() {
        val rootfs = tempFolder.newFolder("ubuntu_rootfs")
        val aptDir = File(rootfs, "etc/apt").apply { mkdirs() }
        val legacyFile = File(aptDir, "sources.list")
        legacyFile.writeText(
            """
            deb http://ports.ubuntu.com/ubuntu-ports noble main universe
            deb http://example.org/thirdparty noble main
            """.trimIndent() + "\n"
        )

        val presets = listOf(
            MirrorConfig.APT_TUNA to "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports",
            MirrorConfig.APT_USTC to "https://mirrors.ustc.edu.cn/ubuntu-ports",
            MirrorConfig.APT_OFFICIAL to "http://ports.ubuntu.com/ubuntu-ports"
        )

        val ubuntuSources = File(rootfs, "etc/apt/sources.list.d/ubuntu.sources")
        for ((preset, expectedUri) in presets) {
            RootfsManifest.configureUbuntuAptMirror(rootfs, preset)
            assertTrue("ubuntu.sources should exist", ubuntuSources.exists())
            val content = ubuntuSources.readText(Charsets.UTF_8)
            assertTrue(content.contains("Types: deb"))
            assertTrue("Expected URI $expectedUri in:\n$content", content.contains("URIs: $expectedUri"))
            assertTrue(content.contains("Suites: noble noble-updates noble-backports noble-security"))
            assertTrue(content.contains("Components: main restricted universe multiverse"))
            assertTrue(content.contains("Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg"))
        }

        val updatedLegacy = legacyFile.readLines(Charsets.UTF_8)
        assertTrue(updatedLegacy[0].startsWith("# Disabled by PocketLX"))
        assertFalse(updatedLegacy[1].startsWith("#"))
    }

    @Test
    fun probeMirrorsReturnsGracefullyWhenCallingThreadIsInterrupted() {
        val caller = Thread.currentThread()
        try {
            caller.interrupt()
            val results = MirrorConfig.probeMirrors(
                presets = listOf(MirrorConfig.PRESET_GITHUB_DIRECT),
                timeoutMs = 1_000,
                probeTarget = { "http://127.0.0.1:1/unreachable.sha256" }
            )
            assertTrue("Expected empty list when interrupted", results.isEmpty())
            assertTrue("Expected interrupt flag to be preserved", Thread.currentThread().isInterrupted)
        } finally {
            // Clear interrupt status so JUnit runner thread is clean
            Thread.interrupted()
        }
    }
}
