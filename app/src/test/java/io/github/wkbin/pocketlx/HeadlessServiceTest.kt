package io.github.wkbin.pocketlx

import io.github.wkbin.pocketlx.container.ContainerDistro
import io.github.wkbin.pocketlx.container.ContainerRuntimeManager
import io.github.wkbin.pocketlx.container.HeadlessServiceManager
import io.github.wkbin.pocketlx.container.LinuxContainer
import io.github.wkbin.pocketlx.rootfs.DesktopEnvironment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadlessServiceTest {

    @Test
    fun linuxContainerJsonRoundTripsStartupFieldsAndDefaultsLegacy() {
        val orig = LinuxContainer(
            id = "svc-1",
            name = "Dev Server",
            distro = ContainerDistro.DEBIAN,
            osVersion = "12",
            desktop = DesktopEnvironment.NONE,
            startupCommands = listOf(
                "sshd -D -p 2222",
                "code-server --bind-addr 0.0.0.0:8080"
            ),
            runStartupOnDesktop = false
        )
        val parsed = LinuxContainer.fromJson(orig.toJson())
        assertNotNull(parsed)
        assertEquals(listOf("sshd -D -p 2222", "code-server --bind-addr 0.0.0.0:8080"), parsed!!.startupCommands)
        assertFalse(parsed.runStartupOnDesktop)

        val legacy = LinuxContainer.fromJson("""{"id":"old","name":"Old","distro":"ubuntu","desktop":"xfce"}""")
        assertNotNull(legacy)
        assertTrue(legacy!!.startupCommands.isEmpty())
        assertTrue(legacy.runStartupOnDesktop)
    }

    @Test
    fun sanitizeStartupCommandsDeduplicatesCollapsesNewlinesAndCaps() {
        assertEquals("echo hi world", LinuxContainer.sanitizeStartupCommand("  echo hi\r\nworld\u0000  "))
        val raw = mutableListOf("", "  ", "cmd1", "cmd1", "cmd2\nflag")
        for (i in 1..20) raw.add("extra-$i")
        val cleaned = LinuxContainer.sanitizeStartupCommands(raw)
        assertEquals(LinuxContainer.MAX_STARTUP_COMMANDS, cleaned.size)
        assertEquals("cmd1", cleaned[0])
        assertEquals("cmd2 flag", cleaned[1])
        assertEquals("extra-1", cleaned[2])
    }

    @Test
    fun buildHeadlessRunnerScriptEscapesSingleQuotesAndIncludesTrap() {
        val script = HeadlessServiceManager.buildHeadlessRunnerScript(
            listOf("echo 'hello world'", "python3 -m http.server 8000")
        )
        assertTrue(script.contains("trap cleanup INT TERM EXIT"))
        assertTrue(script.contains("'echo '\\''hello world'\\'''"))
        assertTrue(script.contains("python3 -m http.server 8000"))
        assertTrue(script.contains("/tmp/pocketlx_services.log"))

        val standby = HeadlessServiceManager.buildHeadlessRunnerScript(emptyList())
        assertTrue(standby.contains("Headless standby started"))
        assertTrue(standby.contains("while true; do"))
    }

    @Test
    fun buildDesktopStartupScriptHandlesEmptyAndNonEmpty() {
        assertEquals("", HeadlessServiceManager.buildDesktopStartupScript(emptyList()))
        assertEquals("", HeadlessServiceManager.buildDesktopStartupScript(listOf("   ", "")))

        val script = HeadlessServiceManager.buildDesktopStartupScript(listOf("sh /root/a.sh"))
        assertTrue(script.contains("nohup sh -c 'sh /root/a.sh'"))
        assertTrue(script.contains("/tmp/pocketlx_services.log"))
    }

    @Test
    fun containerRuntimeManagerTracksHeadlessAndStopsAll() {
        var stopped1 = false
        var stopped2 = false
        val id1 = "headless-test-1"
        val id2 = "headless-test-2"
        try {
            ContainerRuntimeManager.setHeadlessActive(id1, true, "One") { stopped1 = true }
            ContainerRuntimeManager.setHeadlessActive(id2, true, "Two") { stopped2 = true }
            assertTrue(ContainerRuntimeManager.isHeadlessRunning(id1))
            assertTrue(ContainerRuntimeManager.isRunning(id1))
            assertEquals(2, ContainerRuntimeManager.countRunning(listOf(id1, id2, "missing")))
            assertTrue(ContainerRuntimeManager.hasAnyActiveSession())

            ContainerRuntimeManager.requestStopHeadless(id1)
            assertTrue(stopped1)
            assertFalse(stopped2)

            ContainerRuntimeManager.requestStopAll()
            assertTrue(stopped2)
        } finally {
            ContainerRuntimeManager.setHeadlessActive(id1, false)
            ContainerRuntimeManager.setHeadlessActive(id2, false)
        }
        assertFalse(ContainerRuntimeManager.isRunning(id1))
        assertFalse(ContainerRuntimeManager.isHeadlessRunning(id2))
    }
}
