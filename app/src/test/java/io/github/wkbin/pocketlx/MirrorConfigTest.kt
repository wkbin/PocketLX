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
            "https://gh-proxy.com/https://github.com/wkbin/PocketLX/releases/download/golden-latest/ubuntu-24.04-xfce-arm64.manifest.json"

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
            "https://ghfast.top/https://github.com/wkbin/PocketLX/releases/download/golden-latest/ubuntu-24.04-xfce-arm64.manifest.json",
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
            "https://github.com/wkbin/PocketLX/releases/download/golden-latest/ubuntu-24.04-xfce-arm64.manifest.json",
            MirrorConfig.buildManifestUrl(MirrorConfig.PRESET_GITHUB_DIRECT.baseUrl)
        )
    }

    @Test
    fun amd64MirrorsConstructExpectedUrls() {
        val expectedGhProxyArchive =
            "https://gh-proxy.com/https://github.com/wkbin/PocketLX/releases/download/golden-latest/ubuntu-24.04-xfce-amd64.tar.zst"
        assertEquals(
            expectedGhProxyArchive,
            MirrorConfig.buildArchiveUrl(MirrorConfig.PRESET_GH_PROXY, GuestArch.AMD64)
        )
        assertEquals(
            "$expectedGhProxyArchive.sha256",
            MirrorConfig.buildSha256Url(MirrorConfig.PRESET_GH_PROXY, GuestArch.AMD64)
        )
        assertEquals(
            "https://gh-proxy.com/https://github.com/wkbin/PocketLX/releases/download/golden-latest/ubuntu-24.04-xfce-amd64.manifest.json",
            MirrorConfig.buildManifestUrl(MirrorConfig.PRESET_GH_PROXY, GuestArch.AMD64)
        )

        val expectedDirectArchive =
            "https://github.com/wkbin/PocketLX/releases/download/golden-latest/ubuntu-24.04-xfce-amd64.tar.zst"
        assertEquals(
            expectedDirectArchive,
            MirrorConfig.buildArchiveUrl(MirrorConfig.PRESET_GITHUB_DIRECT, GuestArch.AMD64)
        )
        assertEquals(
            "$expectedDirectArchive.sha256",
            MirrorConfig.buildSha256Url(MirrorConfig.PRESET_GITHUB_DIRECT, GuestArch.AMD64)
        )
        assertEquals(
            "https://github.com/wkbin/PocketLX/releases/download/golden-latest/ubuntu-24.04-xfce-amd64.manifest.json",
            MirrorConfig.buildManifestUrl(MirrorConfig.PRESET_GITHUB_DIRECT, GuestArch.AMD64)
        )
    }

    @Test
    fun guestArchDetectionAndMetadataAreConsistent() {
        assertEquals(GuestArch.ARM64, GuestArch.fromHostAbis(arrayOf("arm64-v8a", "armeabi-v7a")))
        assertEquals(GuestArch.AMD64, GuestArch.fromHostAbis(arrayOf("x86_64", "x86")))
        assertEquals(GuestArch.AMD64, GuestArch.fromHostAbis(arrayOf("x86_64", "arm64-v8a")))
        assertEquals(GuestArch.ARM64, GuestArch.fromHostAbis(emptyArray()))
        assertEquals(GuestArch.ARM64, GuestArch.fromHostAbis(null))
        assertEquals(GuestArch.ARM64, GuestArch.fromHostAbis(arrayOf("armeabi-v7a")))

        assertEquals("arm64", GuestArch.ARM64.debianArch)
        assertEquals("aarch64", GuestArch.ARM64.alpineArch)
        assertEquals("lib/ld-linux-aarch64.so.1", GuestArch.ARM64.ldLinuxPath)
        assertEquals("lib/ld-musl-aarch64.so.1", GuestArch.ARM64.ldMuslPath)
        assertEquals("pocketlx_icd.aarch64.json", GuestArch.ARM64.vkIcdFilename)

        assertEquals("amd64", GuestArch.AMD64.debianArch)
        assertEquals("x86_64", GuestArch.AMD64.alpineArch)
        assertEquals("lib64/ld-linux-x86-64.so.2", GuestArch.AMD64.ldLinuxPath)
        assertEquals("lib/ld-musl-x86_64.so.1", GuestArch.AMD64.ldMuslPath)
        assertEquals("pocketlx_icd.x86_64.json", GuestArch.AMD64.vkIcdFilename)

        assertEquals("ubuntu-24.04-xfce-arm64.tar.zst", MirrorConfig.archiveFilename(GuestArch.ARM64))
        assertEquals("ubuntu-24.04-xfce-arm64.tar.zst.sha256", MirrorConfig.sha256Filename(GuestArch.ARM64))
        assertEquals("ubuntu-24.04-xfce-arm64.manifest.json", MirrorConfig.manifestFilename(GuestArch.ARM64))

        assertEquals("ubuntu-24.04-xfce-amd64.tar.zst", MirrorConfig.archiveFilename(GuestArch.AMD64))
        assertEquals("ubuntu-24.04-xfce-amd64.tar.zst.sha256", MirrorConfig.sha256Filename(GuestArch.AMD64))
        assertEquals("ubuntu-24.04-xfce-amd64.manifest.json", MirrorConfig.manifestFilename(GuestArch.AMD64))
    }

    @Test
    fun customMirrorNormalizesTrailingSlashesAndFullUrls() {
        val basePreset = MirrorConfig.customMirror("  https://cdn.example.com/pocketlx///  ")
        assertEquals(MirrorRegion.CUSTOM, basePreset.region)
        assertEquals(
            "https://cdn.example.com/pocketlx/ubuntu-24.04-xfce-arm64.tar.zst",
            MirrorConfig.buildArchiveUrl(basePreset, GuestArch.ARM64)
        )
        assertEquals(
            "https://cdn.example.com/pocketlx/ubuntu-24.04-xfce-amd64.tar.zst",
            MirrorConfig.buildArchiveUrl(basePreset, GuestArch.AMD64)
        )
        assertEquals(
            "https://cdn.example.com/pocketlx/ubuntu-24.04-xfce-arm64.tar.zst.sha256",
            MirrorConfig.buildSha256Url(basePreset, GuestArch.ARM64)
        )
        assertEquals(
            "https://cdn.example.com/pocketlx/ubuntu-24.04-xfce-amd64.tar.zst.sha256",
            MirrorConfig.buildSha256Url(basePreset, GuestArch.AMD64)
        )
        assertEquals(
            "https://cdn.example.com/pocketlx/ubuntu-24.04-xfce-arm64.manifest.json",
            MirrorConfig.buildManifestUrl(basePreset.baseUrl, GuestArch.ARM64)
        )
        assertEquals(
            "https://cdn.example.com/pocketlx/ubuntu-24.04-xfce-amd64.manifest.json",
            MirrorConfig.buildManifestUrl(basePreset.baseUrl, GuestArch.AMD64)
        )

        val fullArchiveUrl = "https://mirror.example.org/releases/custom-ubuntu.tar.zst"
        assertEquals(fullArchiveUrl, MirrorConfig.buildArchiveUrl(fullArchiveUrl))
        assertEquals("$fullArchiveUrl.sha256", MirrorConfig.buildSha256Url(fullArchiveUrl))
        assertEquals(
            "https://mirror.example.org/releases/ubuntu-24.04-xfce-arm64.manifest.json",
            MirrorConfig.buildManifestUrl(fullArchiveUrl, GuestArch.ARM64)
        )
        assertEquals(
            "https://mirror.example.org/releases/ubuntu-24.04-xfce-amd64.manifest.json",
            MirrorConfig.buildManifestUrl(fullArchiveUrl, GuestArch.AMD64)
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

        val arm64Presets = listOf(
            MirrorConfig.APT_TUNA to "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports",
            MirrorConfig.APT_USTC to "https://mirrors.ustc.edu.cn/ubuntu-ports",
            MirrorConfig.APT_ALIYUN to "https://mirrors.aliyun.com/ubuntu-ports",
            MirrorConfig.APT_OFFICIAL to "http://ports.ubuntu.com/ubuntu-ports"
        )

        val ubuntuSources = File(rootfs, "etc/apt/sources.list.d/ubuntu.sources")
        for ((preset, expectedUri) in arm64Presets) {
            RootfsManifest.configureUbuntuAptMirror(rootfs, preset, GuestArch.ARM64)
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
    fun configureUbuntuAptMirrorUsesStandardUbuntuPathsForAmd64() {
        val rootfs = tempFolder.newFolder("ubuntu_rootfs_amd64")
        val aptDir = File(rootfs, "etc/apt").apply { mkdirs() }
        val legacyFile = File(aptDir, "sources.list")
        legacyFile.writeText(
            """
            deb http://archive.ubuntu.com/ubuntu noble main universe
            deb http://security.ubuntu.com/ubuntu noble-security main
            deb http://example.org/thirdparty noble main
            """.trimIndent() + "\n"
        )

        val amd64Presets = listOf(
            MirrorConfig.APT_TUNA to "https://mirrors.tuna.tsinghua.edu.cn/ubuntu",
            MirrorConfig.APT_USTC to "https://mirrors.ustc.edu.cn/ubuntu",
            MirrorConfig.APT_ALIYUN to "https://mirrors.aliyun.com/ubuntu",
            MirrorConfig.APT_OFFICIAL to "http://archive.ubuntu.com/ubuntu"
        )

        val ubuntuSources = File(rootfs, "etc/apt/sources.list.d/ubuntu.sources")
        for ((preset, expectedUri) in amd64Presets) {
            assertEquals(expectedUri, preset.uriFor(GuestArch.AMD64))
            RootfsManifest.configureUbuntuAptMirror(rootfs, preset, GuestArch.AMD64)
            val content = ubuntuSources.readText(Charsets.UTF_8)
            assertTrue("Expected AMD64 URI $expectedUri in:\n$content", content.contains("URIs: $expectedUri"))
            assertFalse("AMD64 URI must not use ubuntu-ports:\n$content", content.contains("ubuntu-ports"))
        }

        val updatedLegacy = legacyFile.readLines(Charsets.UTF_8)
        assertTrue(updatedLegacy[0].startsWith("# Disabled by PocketLX"))
        assertTrue(updatedLegacy[1].startsWith("# Disabled by PocketLX"))
        assertFalse(updatedLegacy[2].startsWith("#"))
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

    @Test
    fun kdeDesktopEnvironmentUrlsAndLookupWork() {
        assertEquals(DesktopEnvironment.XFCE, DesktopEnvironment.fromId(null))
        assertEquals(DesktopEnvironment.XFCE, DesktopEnvironment.fromId("xfce4"))
        assertEquals(DesktopEnvironment.KDE, DesktopEnvironment.fromId("kde"))
        assertEquals(DesktopEnvironment.KDE, DesktopEnvironment.fromId("PLASMA"))
        assertEquals(DesktopEnvironment.XFCE, DesktopEnvironment.fromId("unknown"))

        assertEquals(
            "ubuntu-24.04-kde-arm64.tar.zst",
            MirrorConfig.archiveFilename(GuestArch.ARM64, DesktopEnvironment.KDE)
        )
        assertEquals(
            "ubuntu-24.04-kde-amd64.tar.zst",
            MirrorConfig.archiveFilename(GuestArch.AMD64, DesktopEnvironment.KDE)
        )
        assertEquals(
            "https://github.com/wkbin/PocketLX/releases/download/golden-latest/ubuntu-24.04-kde-arm64.tar.zst",
            MirrorConfig.buildArchiveUrl(MirrorConfig.PRESET_GITHUB_DIRECT, GuestArch.ARM64, DesktopEnvironment.KDE)
        )
        assertEquals(
            "https://github.com/wkbin/PocketLX/releases/download/golden-latest/ubuntu-24.04-kde-amd64.tar.zst.sha256",
            MirrorConfig.buildSha256Url(MirrorConfig.PRESET_GITHUB_DIRECT, GuestArch.AMD64, DesktopEnvironment.KDE)
        )
        assertEquals(
            "https://gh-proxy.com/https://github.com/wkbin/PocketLX/releases/download/golden-latest/ubuntu-24.04-kde-arm64.manifest.json",
            MirrorConfig.buildManifestUrl(MirrorConfig.PRESET_GH_PROXY, GuestArch.ARM64, DesktopEnvironment.KDE)
        )
    }
}
