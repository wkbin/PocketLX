package io.github.wkbin.pocketlx

import io.github.wkbin.pocketlx.update.AppUpdateChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateCheckerTest {

    @Test
    fun compareVersionsHandlesSemVerAndPrerelease() {
        assertTrue(AppUpdateChecker.compareVersions("0.2.0", "0.1.0-m1") > 0)
        assertTrue(AppUpdateChecker.compareVersions("0.1.0", "0.1.0-m1") > 0)
        assertTrue(AppUpdateChecker.compareVersions("0.1.0-m2", "0.1.0-m1") > 0)
        assertTrue(AppUpdateChecker.compareVersions("0.1.0-m10", "0.1.0-m2") > 0)
        assertEquals(0, AppUpdateChecker.compareVersions("v0.1.0-m1", "0.1.0-m1"))
        assertTrue(AppUpdateChecker.compareVersions("1.0.0", "0.9.9") > 0)
        assertTrue(AppUpdateChecker.compareVersions("0.1.0-m1", "0.2.0") < 0)
    }

    @Test
    fun parseLatestAppReleaseSkipsGoldenRootfsAndDraftsAndSelectsHighestApk() {
        val sampleJson = """
            [
              {
                "tag_name": "golden-latest",
                "name": "Ubuntu Golden Rootfs",
                "draft": false,
                "prerelease": true,
                "body": "rootfs",
                "published_at": "2026-12-30T00:00:00Z",
                "html_url": "https://github.com/wkbin/PocketLX/releases/tag/golden-latest",
                "assets": [
                  { "name": "ubuntu-24.04-kde-arm64.tar.zst", "browser_download_url": "https://example.com/u.tar.zst", "size": 1000 }
                ]
              },
              {
                "tag_name": "v0.3.0",
                "name": "Draft Release",
                "draft": true,
                "prerelease": false,
                "body": "wip",
                "published_at": "2026-12-31T00:00:00Z",
                "html_url": "https://github.com/wkbin/PocketLX/releases/tag/v0.3.0",
                "assets": [
                  { "name": "PocketLX-0.3.0-release.apk", "browser_download_url": "https://github.com/wkbin/PocketLX/releases/download/v0.3.0/PocketLX-0.3.0-release.apk", "size": 1234 }
                ]
              },
              {
                "tag_name": "v0.1.5",
                "name": "PocketLX v0.1.5",
                "draft": false,
                "prerelease": false,
                "body": "older",
                "published_at": "2026-12-20T00:00:00Z",
                "html_url": "https://github.com/wkbin/PocketLX/releases/tag/v0.1.5",
                "assets": [
                  { "name": "PocketLX-0.1.5-release.apk", "browser_download_url": "https://github.com/wkbin/PocketLX/releases/download/v0.1.5/PocketLX-0.1.5-release.apk", "size": 10000 }
                ]
              },
              {
                "tag_name": "v0.2.0",
                "name": "PocketLX v0.2.0",
                "draft": false,
                "prerelease": false,
                "body": "Multi-container Hub",
                "published_at": "2026-12-31T02:00:00Z",
                "html_url": "https://github.com/wkbin/PocketLX/releases/tag/v0.2.0",
                "assets": [
                  { "name": "PocketLX-0.2.0-release.apk", "browser_download_url": "https://github.com/wkbin/PocketLX/releases/download/v0.2.0/PocketLX-0.2.0-release.apk", "size": 13800000 },
                  { "name": "PocketLX-0.2.0-release.apk.sha256", "browser_download_url": "https://github.com/wkbin/PocketLX/releases/download/v0.2.0/PocketLX-0.2.0-release.apk.sha256", "size": 90 }
                ]
              }
            ]
        """.trimIndent()

        val release = AppUpdateChecker.parseLatestAppRelease(sampleJson)
        assertNotNull(release)
        assertEquals("v0.2.0", release!!.tagName)
        assertEquals("0.2.0", release.versionName)
        assertEquals("PocketLX-0.2.0-release.apk", release.apkName)
        assertEquals(
            "https://github.com/wkbin/PocketLX/releases/download/v0.2.0/PocketLX-0.2.0-release.apk.sha256",
            release.sha256Url
        )
        assertEquals(13800000L, release.apkSizeBytes)
    }

    @Test
    fun parseLatestAppReleaseReturnsNullWhenOnlyRootfsExists() {
        val sampleJson = """
            [
              {
                "tag_name": "golden-latest",
                "draft": false,
                "assets": [
                  { "name": "ubuntu-24.04-kde-arm64.tar.zst", "browser_download_url": "https://example.com/u.tar.zst", "size": 1000 }
                ]
              }
            ]
        """.trimIndent()
        assertNull(AppUpdateChecker.parseLatestAppRelease(sampleJson))
    }

    @Test
    fun buildDownloadCandidatesPrefersConfiguredMirrorWithDirectFallback() {
        val direct = "https://github.com/wkbin/PocketLX/releases/download/v0.2.0/PocketLX-0.2.0-release.apk"
        val ghProxyOrder = AppUpdateChecker.buildDownloadCandidates(direct, "gh-proxy")
        assertEquals("https://gh-proxy.com/$direct", ghProxyOrder[0])
        assertEquals("https://ghfast.top/$direct", ghProxyOrder[1])
        assertEquals(direct, ghProxyOrder[2])

        val directOrder = AppUpdateChecker.buildDownloadCandidates(direct, "github-direct")
        assertEquals(direct, directOrder[0])
    }
}
