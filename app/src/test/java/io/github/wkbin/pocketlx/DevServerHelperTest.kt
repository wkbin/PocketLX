package io.github.wkbin.pocketlx

import io.github.wkbin.pocketlx.container.ContainerDistro
import io.github.wkbin.pocketlx.devserver.DevServerHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket

class DevServerHelperTest {

    @Test
    fun sshInstallCommand_supportsUbuntuAlpineArch() {
        val ubuntu = DevServerHelper.buildSshInstallCommand(ContainerDistro.UBUNTU, "p'wd")
        assertTrue(ubuntu.contains("dropbear-bin"))
        assertTrue(ubuntu.contains("openssh-sftp-server"))
        assertTrue(ubuntu.contains("/etc/shells"))
        assertTrue(ubuntu.contains("'p'\\''wd'"))

        val alpine = DevServerHelper.buildSshInstallCommand(ContainerDistro.ALPINE)
        assertTrue(alpine.contains("apk add --no-cache dropbear dropbear-scp openssh-sftp-server"))
        assertTrue(alpine.contains("dropbear_ed25519_host_key"))

        val arch = DevServerHelper.buildSshInstallCommand(ContainerDistro.ARCH)
        assertTrue(arch.contains("pacman -Sy --noconfirm --needed dropbear openssh"))
    }

    @Test
    fun sshStartCommand_isSingleLineAndUsesExecDropbearWithFallback() {
        val cmd = DevServerHelper.buildSshStartCommand(2223)
        assertFalse(cmd.contains("\n"))
        assertTrue(cmd.contains("exec \"\$DB\" -F -E -p 2223 -R"))
        assertTrue(cmd.contains("exec /usr/sbin/sshd -D -e -p 2223"))
        assertTrue(cmd.endsWith(DevServerHelper.SSH_MARKER))
    }

    @Test
    fun codeServerInstallCommand_usesDebOnUbuntuAndTarOnArch() {
        val ubuntu = DevServerHelper.buildCodeServerInstallCommand(ContainerDistro.UBUNTU)
        assertTrue(ubuntu.contains("gh-proxy.com"))
        assertTrue(ubuntu.contains(".deb"))
        assertTrue(ubuntu.contains("https://github.com/coder/code-server/releases/download"))

        val arch = DevServerHelper.buildCodeServerInstallCommand(ContainerDistro.ARCH)
        assertTrue(arch.contains(".tar.gz"))
        assertTrue(arch.contains("/usr/local/bin/code-server"))
        assertTrue(arch.contains("gh-proxy.com"))
    }

    @Test
    fun codeServerStartCommand_handlesPasswordAndNoAuth() {
        val withPwd = DevServerHelper.buildCodeServerStartCommand(8085, "a'b")
        assertFalse(withPwd.contains("\n"))
        assertTrue(withPwd.contains("PASSWORD='a'\\''b'"))
        assertTrue(withPwd.contains("--bind-addr 0.0.0.0:8085"))
        assertTrue(withPwd.contains("--auth password"))
        assertTrue(withPwd.endsWith(DevServerHelper.CODE_SERVER_MARKER))

        val noAuth = DevServerHelper.buildCodeServerStartCommand(8080, "   ")
        assertFalse(noAuth.contains("\n"))
        assertTrue(noAuth.contains("--auth none"))
        assertFalse(noAuth.contains("PASSWORD="))
        assertTrue(noAuth.endsWith(DevServerHelper.CODE_SERVER_MARKER))
    }

    @Test
    fun passwordAndAuthorizedKeyCommands_escapeSingleQuotes() {
        val pwdCmd = DevServerHelper.buildSetPasswordCommand("sec'ret")
        assertTrue(pwdCmd.contains("'sec'\\''ret'"))
        assertTrue(pwdCmd.contains("chpasswd"))

        val keyCmd = DevServerHelper.buildAppendAuthorizedKeyCommand("ssh-ed25519 AAAA user's-laptop\nignored-line")
        assertTrue(keyCmd.contains("authorized_keys"))
        assertTrue(keyCmd.contains("user'\\''s-laptop"))
        assertFalse(keyCmd.contains("ignored-line"))
    }

    @Test
    fun upsertManagedServiceCommand_isIdempotentAndPreservesUserCommands() {
        val userCmd = "python3 -m http.server 8000"
        val ssh1 = DevServerHelper.buildSshStartCommand(2222)
        val ssh2 = DevServerHelper.buildSshStartCommand(2299)
        val cs = DevServerHelper.buildCodeServerStartCommand(8090, null)

        var list = listOf(userCmd)
        list = DevServerHelper.upsertManagedServiceCommand(list, DevServerHelper.SSH_MARKER, ssh1)
        list = DevServerHelper.upsertManagedServiceCommand(list, DevServerHelper.CODE_SERVER_MARKER, cs)
        assertEquals(3, list.size)
        assertTrue(DevServerHelper.hasManagedService(list, DevServerHelper.SSH_MARKER))
        assertTrue(DevServerHelper.hasManagedService(list, DevServerHelper.CODE_SERVER_MARKER))
        assertEquals(2222, DevServerHelper.extractManagedPort(list, DevServerHelper.SSH_MARKER, 2222))
        assertEquals(8090, DevServerHelper.extractManagedPort(list, DevServerHelper.CODE_SERVER_MARKER, 8080))

        // Replace SSH port in place without duplicating or touching user/code-server
        list = DevServerHelper.upsertManagedServiceCommand(list, DevServerHelper.SSH_MARKER, ssh2)
        assertEquals(3, list.size)
        assertEquals(userCmd, list[0])
        assertEquals(2299, DevServerHelper.extractManagedPort(list, DevServerHelper.SSH_MARKER, 2222))

        // Remove SSH only
        list = DevServerHelper.upsertManagedServiceCommand(list, DevServerHelper.SSH_MARKER, null)
        assertEquals(2, list.size)
        assertFalse(DevServerHelper.hasManagedService(list, DevServerHelper.SSH_MARKER))
        assertTrue(DevServerHelper.hasManagedService(list, DevServerHelper.CODE_SERVER_MARKER))
    }

    @Test
    fun extractPortsFromCommands_parsesCommonFormats() {
        val ports = DevServerHelper.extractPortsFromCommands(
            listOf(
                "dropbear -F -p 2222",
                "code-server --bind-addr 0.0.0.0:8080 --auth none",
                "python3 -m http.server 8000",
                "vite --port=5173"
            )
        )
        assertTrue(ports.containsAll(listOf(2222, 8080, 8000, 5173)))
    }

    @Test
    fun probeListeningPorts_detectsLiveEphemeralServerSocket() {
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { socket ->
            val port = socket.localPort
            val results = DevServerHelper.probeListeningPorts(
                extraPorts = setOf(port),
                sshPort = 2222,
                codeServerPort = 8080
            )
            assertTrue("Expected live port $port to be detected", results.any { it.port == port })
        }
    }
}
