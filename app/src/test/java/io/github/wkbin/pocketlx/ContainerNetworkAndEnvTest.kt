package io.github.wkbin.pocketlx

import io.github.wkbin.pocketlx.container.ContainerDistro
import io.github.wkbin.pocketlx.container.DnsMode
import io.github.wkbin.pocketlx.container.LinuxContainer
import io.github.wkbin.pocketlx.network.ContainerNetworkConfigHelper
import io.github.wkbin.pocketlx.rootfs.DesktopEnvironment
import io.github.wkbin.pocketlx.settings.DisplayOrientationMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContainerNetworkAndEnvTest {

    private fun toEnvMap(envArray: Array<String>): Map<String, String> {
        return envArray.associate { entry ->
            val idx = entry.indexOf('=')
            require(idx > 0) { "Malformed env entry: $entry" }
            entry.substring(0, idx) to entry.substring(idx + 1)
        }
    }

    @Test
    fun linuxContainerJsonRoundTripsNewFieldsAndHandlesLegacyDefaults() {
        val orig = LinuxContainer(
            id = "c-1",
            name = "Ubuntu Dev",
            distro = ContainerDistro.UBUNTU,
            osVersion = "24.04 LTS",
            desktop = DesktopEnvironment.KDE,
            hostname = "ubuntu-dev",
            dnsMode = DnsMode.CUSTOM,
            customDnsServers = listOf("223.5.5.5", "1.1.1.1"),
            customEnv = linkedMapOf("FOO" to "bar", "HTTP_PROXY" to "http://127.0.0.1:7890")
        )
        val parsed = LinuxContainer.fromJson(orig.toJson())
        assertNotNull(parsed)
        assertEquals("ubuntu-dev", parsed!!.hostname)
        assertEquals(DnsMode.CUSTOM, parsed.dnsMode)
        assertEquals(listOf("223.5.5.5", "1.1.1.1"), parsed.customDnsServers)
        assertEquals("bar", parsed.customEnv["FOO"])
        assertEquals("http://127.0.0.1:7890", parsed.customEnv["HTTP_PROXY"])
        assertTrue(parsed.hasProxyConfigured())

        val legacyJson = """
            {
              "id": "legacy-1",
              "name": "Old Ubuntu",
              "distro": "ubuntu",
              "desktop": "xfce"
            }
        """.trimIndent()
        val legacy = LinuxContainer.fromJson(legacyJson)
        assertNotNull(legacy)
        assertEquals(LinuxContainer.DEFAULT_HOSTNAME, legacy!!.hostname)
        assertEquals(DnsMode.AUTO_SYNC, legacy.dnsMode)
        assertTrue(legacy.customDnsServers.isEmpty())
        assertTrue(legacy.customEnv.isEmpty())
        assertFalse(legacy.hasProxyConfigured())
    }

    @Test
    fun hostnameValidationSanitizationAndSuggestion() {
        assertTrue(LinuxContainer.isValidHostname("ubuntu-dev"))
        assertTrue(LinuxContainer.isValidHostname("a"))
        assertTrue(LinuxContainer.isValidHostname("node01"))
        assertFalse(LinuxContainer.isValidHostname(""))
        assertFalse(LinuxContainer.isValidHostname("-bad"))
        assertFalse(LinuxContainer.isValidHostname("bad-"))
        assertFalse(LinuxContainer.isValidHostname("bad.host"))
        assertFalse(LinuxContainer.isValidHostname("bad host"))
        assertFalse(LinuxContainer.isValidHostname("a".repeat(64)))

        assertEquals("my-dev-box", LinuxContainer.sanitizeHostname("  My Dev_Box!  "))
        assertEquals(LinuxContainer.DEFAULT_HOSTNAME, LinuxContainer.sanitizeHostname("中文容器"))
        assertEquals("ubuntu-dev", LinuxContainer.suggestHostname("Ubuntu Dev", ContainerDistro.UBUNTU))
        assertEquals("debian", LinuxContainer.suggestHostname("我的工作站", ContainerDistro.DEBIAN))
        assertEquals("arch", LinuxContainer.suggestHostname("12345", ContainerDistro.ARCH))
    }

    @Test
    fun dnsValidationAndListParsing() {
        assertTrue(LinuxContainer.isValidDnsServer("223.5.5.5"))
        assertTrue(LinuxContainer.isValidDnsServer("1.1.1.1"))
        assertTrue(LinuxContainer.isValidDnsServer("2400:3200::1"))
        assertFalse(LinuxContainer.isValidDnsServer("999.1.1.1"))
        assertFalse(LinuxContainer.isValidDnsServer("01.2.3.4"))
        assertFalse(LinuxContainer.isValidDnsServer("fe80::1"))
        assertFalse(LinuxContainer.isValidDnsServer("8.8.8.8\nrm -rf /"))
        assertFalse(LinuxContainer.isValidDnsServer("dns.google"))

        val parsed = LinuxContainer.parseDnsServerList(
            "223.5.5.5, bad, 1.1.1.1;\n223.5.5.5 2400:3200::1 fe80::1 8.8.8.8 8.8.4.4 9.9.9.9 114.114.114.114"
        )
        assertEquals(
            listOf("223.5.5.5", "1.1.1.1", "2400:3200::1", "8.8.8.8", "8.8.4.4", "9.9.9.9"),
            parsed
        )
    }

    @Test
    fun envKeyValidationAndValueSanitization() {
        assertTrue(LinuxContainer.isValidEnvKey("HTTP_PROXY"))
        assertTrue(LinuxContainer.isValidEnvKey("_PRIVATE_1"))
        assertFalse(LinuxContainer.isValidEnvKey("__POCKETLX_ROOTFS"))
        assertFalse(LinuxContainer.isValidEnvKey("__POCKETLX_HOSTNAME"))
        assertFalse(LinuxContainer.isValidEnvKey("1INVALID"))
        assertFalse(LinuxContainer.isValidEnvKey("BAD=KEY"))
        assertFalse(LinuxContainer.isValidEnvKey("BAD KEY"))

        assertEquals("abc", LinuxContainer.sanitizeEnvValue("a\rb\nc\u0000"))

        val cleaned = LinuxContainer.sanitizeCustomEnv(
            mapOf(
                "__POCKETLX_ROOTFS" to "/evil",
                "GOOD" to "ok\nline",
                "BAD-KEY" to "nope"
            )
        )
        assertEquals(mapOf("GOOD" to "okline"), cleaned)
    }

    @Test
    fun resolveEffectiveDnsPrefersCustomThenHostWithoutLeakThenFallback() {
        // Custom mode uses custom servers verbatim
        assertEquals(
            listOf("10.0.0.53"),
            ContainerNetworkConfigHelper.resolveEffectiveDnsServers(
                dnsMode = DnsMode.CUSTOM,
                customServers = listOf("10.0.0.53"),
                hostServers = listOf("192.168.1.1"),
                isZh = true
            )
        )
        // Auto mode with active VPN/host DNS must NOT append public DNS
        assertEquals(
            listOf("10.8.0.1"),
            ContainerNetworkConfigHelper.resolveEffectiveDnsServers(
                dnsMode = DnsMode.AUTO_SYNC,
                customServers = listOf("1.1.1.1"),
                hostServers = listOf("10.8.0.1"),
                isZh = true
            )
        )
        // Offline fallback depends on locale
        assertEquals(
            ContainerNetworkConfigHelper.FALLBACK_DNS_ZH,
            ContainerNetworkConfigHelper.resolveEffectiveDnsServers(
                dnsMode = DnsMode.AUTO_SYNC,
                customServers = emptyList(),
                hostServers = emptyList(),
                isZh = true
            )
        )
        assertEquals(
            ContainerNetworkConfigHelper.FALLBACK_DNS_GLOBAL,
            ContainerNetworkConfigHelper.resolveEffectiveDnsServers(
                dnsMode = DnsMode.AUTO_SYNC,
                customServers = emptyList(),
                hostServers = emptyList(),
                isZh = false
            )
        )
    }

    @Test
    fun buildHostsContentUpdatesLoopbackAndPreservesCustomMappings() {
        val existing = """
            127.0.0.1 localhost pocketlx
            127.0.0.1 api.local
            ::1 localhost ip6-localhost ip6-loopback
            192.168.1.10 nas.local
        """.trimIndent()
        val updated = ContainerNetworkConfigHelper.buildHostsContent(existing, "Ubuntu-Lab")
        assertTrue(updated.contains("127.0.0.1 localhost ubuntu-lab\n"))
        assertTrue(updated.contains("127.0.0.1 api.local\n"))
        assertTrue(updated.contains("::1 localhost ip6-localhost ip6-loopback\n"))
        assertTrue(updated.contains("192.168.1.10 nas.local\n"))
        assertFalse(updated.contains("pocketlx"))
    }

    @Test
    fun proxyPresetNormalizationApplyAndClear() {
        assertEquals("http://127.0.0.1:7890", ContainerNetworkConfigHelper.normalizeProxyEndpoint("127.0.0.1:7890"))
        assertEquals("socks5://127.0.0.1:10808", ContainerNetworkConfigHelper.normalizeProxyEndpoint("socks5://127.0.0.1:10808/"))
        assertNull(ContainerNetworkConfigHelper.normalizeProxyEndpoint(""))
        assertNull(ContainerNetworkConfigHelper.normalizeProxyEndpoint("ftp://127.0.0.1:21"))

        val withProxy = ContainerNetworkConfigHelper.applyProxyPreset(
            existingEnv = mapOf("LANG" to "en_US.UTF-8"),
            httpProxyUrl = "http://127.0.0.1:7890",
            socksProxyUrl = "socks5://127.0.0.1:7890"
        )
        assertEquals("en_US.UTF-8", withProxy["LANG"])
        assertEquals("http://127.0.0.1:7890", withProxy["HTTP_PROXY"])
        assertEquals("http://127.0.0.1:7890", withProxy["https_proxy"])
        assertEquals("socks5://127.0.0.1:7890", withProxy["ALL_PROXY"])
        assertTrue(withProxy.containsKey("NO_PROXY"))

        val cleared = ContainerNetworkConfigHelper.clearProxyEnv(withProxy)
        assertEquals(mapOf("LANG" to "en_US.UTF-8"), cleared)
    }

    @Test
    fun sessionEnvInjectsHostnameAndCustomEnvWhileProtectingInternalKeys() {
        val session = PocketLxSession("/data/app/liblxloader.so", "/data/user/0/pkg/files/rootfs")
        val desktopEnv = toEnvMap(
            session.buildUbuntuDesktopEnv(
                DesktopLaunchConfig(
                    sharedHostDir = "/storage/emulated/0",
                    hostname = "My-Ubuntu",
                    extraEnv = mapOf(
                        "HTTP_PROXY" to "http://127.0.0.1:7890",
                        "__POCKETLX_ROOTFS" to "/evil",
                        "__POCKETLX_HOSTNAME" to "evil-host",
                        "BAD\nKEY" to "nope"
                    )
                )
            )
        )
        assertEquals("my-ubuntu", desktopEnv["HOSTNAME"])
        assertEquals("my-ubuntu", desktopEnv["__POCKETLX_HOSTNAME"])
        assertEquals("/storage/emulated/0", desktopEnv["__POCKETLX_SHARED_HOST"])
        assertEquals("http://127.0.0.1:7890", desktopEnv["HTTP_PROXY"])
        assertFalse(desktopEnv.containsKey("__POCKETLX_ROOTFS"))

        val shellEnv = toEnvMap(
            PocketLxSession.buildShellEnv(
                hostname = "dev-box",
                sharedHostDir = "/storage/emulated/0",
                customMountsEnv = "/mnt/work=/storage/emulated/0/Work",
                extraEnv = mapOf(
                    "CUSTOM_FLAG" to "1\r\n",
                    "__POCKETLX_MOUNTS" to "hijack"
                )
            )
        )
        assertEquals("dev-box", shellEnv["HOSTNAME"])
        assertEquals("dev-box", shellEnv["__POCKETLX_HOSTNAME"])
        assertEquals("/bin/bash", shellEnv["SHELL"])
        assertEquals("/mnt/work=/storage/emulated/0/Work", shellEnv["__POCKETLX_MOUNTS"])
        assertEquals("1", shellEnv["CUSTOM_FLAG"])
    }

    @Test
    fun orientationModeParsingAndJsonRoundTrip() {
        assertEquals(DisplayOrientationMode.FOLLOW_SYSTEM, DisplayOrientationMode.fromId(null))
        assertEquals(DisplayOrientationMode.FOLLOW_SYSTEM, DisplayOrientationMode.fromId("unknown"))
        assertEquals(DisplayOrientationMode.LANDSCAPE, DisplayOrientationMode.fromId("landscape"))
        assertEquals(DisplayOrientationMode.PORTRAIT, DisplayOrientationMode.fromId("PORTRAIT"))

        val c = LinuxContainer(
            id = "orient-1",
            name = "Orient",
            distro = ContainerDistro.UBUNTU,
            osVersion = "24.04",
            desktop = DesktopEnvironment.KDE,
            orientationMode = DisplayOrientationMode.LANDSCAPE
        )
        val parsed = LinuxContainer.fromJson(c.toJson())
        assertNotNull(parsed)
        assertEquals(DisplayOrientationMode.LANDSCAPE, parsed!!.orientationMode)

        val legacy = LinuxContainer.fromJson("""{"id":"old","name":"Old","distro":"ubuntu","desktop":"xfce"}""")
        assertNotNull(legacy)
        assertEquals(DisplayOrientationMode.FOLLOW_SYSTEM, legacy!!.orientationMode)
    }
}
