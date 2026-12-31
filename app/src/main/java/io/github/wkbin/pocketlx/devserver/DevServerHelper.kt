package io.github.wkbin.pocketlx.devserver

import io.github.wkbin.pocketlx.container.ContainerDistro
import io.github.wkbin.pocketlx.container.ContainerProcessInfo
import java.io.File
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.Future

data class NetworkAddressInfo(
    val primaryLanIp: String?,
    val allLanIps: List<String>,
    val interfaceSummary: String
)

data class ListeningPortInfo(
    val port: Int,
    val label: String,
    val isHttp: Boolean,
    val processName: String? = null
)

object DevServerHelper {

    const val DEFAULT_SSH_PORT = 2222
    const val DEFAULT_CODE_SERVER_PORT = 8080
    const val DEFAULT_SSH_PASSWORD = "pocketlx"
    const val CODE_SERVER_FALLBACK_VERSION = "4.151.0"

    const val SSH_MARKER = "# pocketlx-managed:ssh"
    const val CODE_SERVER_MARKER = "# pocketlx-managed:code-server"

    val WELL_KNOWN_DEV_PORTS: List<Int> = listOf(
        2222, 8080, 8000, 3000, 5173, 4173, 8888, 5000, 4000, 9000, 8081, 3306, 5432, 6379
    )

    private val NON_HTTP_PORTS = setOf(22, 2222, 3306, 5432, 6379, 27017)

    private val PORT_PATTERNS = listOf(
        Regex("""(?:^|\s)-p\s+(\d{1,5})(?:\s|$)"""),
        Regex("""--port[=\s]+(\d{1,5})(?:\s|$)"""),
        Regex("""--bind-addr[=\s]+[^\s:]+:(\d{1,5})(?:\s|$)"""),
        Regex("""http\.server\s+(\d{1,5})(?:\s|$)"""),
        Regex("""(?:127\.0\.0\.1|localhost|0\.0\.0\.0|\[::\]):(\d{1,5})""")
    )

    private val MANAGED_SSH_PORT_PATTERN = Regex("""(?:^|\s)-p\s+(\d{1,5})(?:\s|$)""")
    private val MANAGED_BIND_PORT_PATTERN = Regex("""--bind-addr[=\s]+[^\s:]+:(\d{1,5})(?:\s|$)""")

    fun shellSingleQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    fun sanitizePort(port: Int, fallback: Int): Int =
        if (port in 1024..65535) port else fallback

    fun detectLanAddresses(): NetworkAddressInfo {
        data class Candidate(val rank: Int, val iface: String, val ip: String)
        val candidates = mutableListOf<Candidate>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            for (ni in Collections.list(interfaces)) {
                val isUp = runCatching { ni.isUp }.getOrDefault(false)
                val isLoopback = runCatching { ni.isLoopback }.getOrDefault(true)
                if (!isUp || isLoopback) continue
                val name = ni.name.orEmpty().lowercase()
                for (addr in Collections.list(ni.inetAddresses)) {
                    if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                    val ip = addr.hostAddress ?: continue
                    val rank = when {
                        name.startsWith("wlan") -> 0
                        name.startsWith("ap") ||
                            name.startsWith("swlan") ||
                            name.startsWith("rndis") ||
                            name.startsWith("usb") -> 1
                        name.startsWith("eth") -> 2
                        addr.isSiteLocalAddress -> 3
                        else -> 4
                    }
                    candidates.add(Candidate(rank, ni.name.orEmpty(), ip))
                }
            }
        }
        val sorted = candidates
            .sortedWith(compareBy<Candidate>({ it.rank }, { it.iface }, { it.ip }))
            .distinctBy { it.ip }
        val primary = sorted.firstOrNull()
        val summary = if (primary != null) {
            if (primary.iface.isNotBlank()) "${primary.iface} · ${primary.ip}" else primary.ip
        } else {
            "lo · 127.0.0.1"
        }
        return NetworkAddressInfo(
            primaryLanIp = primary?.ip,
            allLanIps = sorted.map { it.ip },
            interfaceSummary = summary
        )
    }

    fun isSshInstalled(rootfsDir: File): Boolean = listOf(
        "usr/sbin/dropbear",
        "usr/bin/dropbear",
        "usr/sbin/sshd",
        "usr/bin/sshd"
    ).any { File(rootfsDir, it).exists() }

    fun isCodeServerInstalled(rootfsDir: File): Boolean = listOf(
        "usr/bin/code-server",
        "usr/local/bin/code-server",
        "opt/code-server/bin/code-server"
    ).any { File(rootfsDir, it).exists() }

    fun supportsCodeServer(distro: ContainerDistro): Boolean =
        distro != ContainerDistro.ALPINE

    fun buildSshConnectCommand(ip: String?, port: Int, user: String = "root"): String {
        val targetIp = ip?.takeIf { it.isNotBlank() } ?: "127.0.0.1"
        return "ssh -p $port $user@$targetIp"
    }

    fun buildHttpUrl(ip: String?, port: Int): String {
        val targetIp = ip?.takeIf { it.isNotBlank() } ?: "127.0.0.1"
        return "http://$targetIp:$port"
    }

    fun buildSshInstallCommand(
        distro: ContainerDistro,
        defaultPassword: String = DEFAULT_SSH_PASSWORD
    ): String {
        val installStep = when (distro) {
            ContainerDistro.ALPINE ->
                "apk update && apk add --no-cache dropbear dropbear-scp openssh-sftp-server"
            ContainerDistro.ARCH ->
                "(/usr/local/bin/pocketlx-arch-init || true) && pacman -Sy --noconfirm --needed dropbear openssh"
            else ->
                "DEBIAN_FRONTEND=noninteractive apt-get update -o APT::Sandbox::User=root && " +
                    "DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends -o APT::Sandbox::User=root dropbear-bin openssh-sftp-server"
        }
        val quotedPwd = shellSingleQuote(defaultPassword)
        return buildString {
            append("set -e; ")
            append(installStep).append("; ")
            append("mkdir -p /etc/dropbear /root/.ssh; ")
            append("chmod 700 /root/.ssh; ")
            append("touch /etc/shells; ")
            append("for s in /bin/sh /bin/bash; do grep -qxF \"\$s\" /etc/shells 2>/dev/null || echo \"\$s\" >> /etc/shells; done; ")
            append("if command -v dropbearkey >/dev/null 2>&1 && [ ! -f /etc/dropbear/dropbear_ed25519_host_key ]; then ")
            append("dropbearkey -t ed25519 -f /etc/dropbear/dropbear_ed25519_host_key; fi; ")
            append("if [ -f /etc/shadow ] && grep -qE '^root:(!|\\*|:)' /etc/shadow; then ")
            append("printf 'root:%s\\n' ").append(quotedPwd).append(" | chpasswd; ")
            append("echo 'Default root password initialized.'; fi; ")
            append("echo 'SSH server installed successfully.'")
        }
    }

    fun buildSshStartCommand(port: Int): String {
        val safePort = sanitizePort(port, DEFAULT_SSH_PORT)
        return "mkdir -p /etc/dropbear /run/sshd /root/.ssh && chmod 700 /root/.ssh && " +
            "touch /etc/shells && (grep -qxF /bin/sh /etc/shells 2>/dev/null || echo /bin/sh >> /etc/shells) && " +
            "(if [ -x /bin/bash ]; then grep -qxF /bin/bash /etc/shells 2>/dev/null || echo /bin/bash >> /etc/shells; fi) && " +
            "DB=\$(command -v dropbear || echo /usr/sbin/dropbear); " +
            "if [ -x \"\$DB\" ]; then exec \"\$DB\" -F -E -p $safePort -R; " +
            "elif [ -x /usr/sbin/sshd ]; then ([ -f /etc/ssh/ssh_host_ed25519_key ] || ssh-keygen -A) && " +
            "exec /usr/sbin/sshd -D -e -p $safePort -o PermitRootLogin=yes -o PasswordAuthentication=yes -o UsePAM=no -o StrictModes=no -o PidFile=/tmp/pocketlx_sshd.pid; " +
            "else echo 'No SSH server binary (dropbear/sshd) found' >&2; exit 127; fi $SSH_MARKER"
    }

    fun buildSetPasswordCommand(password: String): String {
        return "printf 'root:%s\\n' ${shellSingleQuote(password)} | chpasswd && echo 'Password updated.'"
    }

    fun buildAppendAuthorizedKeyCommand(pubKey: String): String {
        val clean = pubKey.trim().lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
            ?: throw IllegalArgumentException("SSH public key must not be empty")
        val quoted = shellSingleQuote(clean)
        return "mkdir -p /root/.ssh && chmod 700 /root/.ssh && touch /root/.ssh/authorized_keys && " +
            "chmod 600 /root/.ssh/authorized_keys && " +
            "(grep -qxF $quoted /root/.ssh/authorized_keys 2>/dev/null || printf '%s\\n' $quoted >> /root/.ssh/authorized_keys) && " +
            "echo 'SSH public key added.'"
    }

    fun buildCodeServerInstallCommand(distro: ContainerDistro): String {
        val isArch = distro == ContainerDistro.ARCH
        val prereq = if (isArch) {
            "(/usr/local/bin/pocketlx-arch-init || true) && pacman -Sy --noconfirm --needed curl ca-certificates tar"
        } else {
            "DEBIAN_FRONTEND=noninteractive apt-get update -o APT::Sandbox::User=root && " +
                "DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends -o APT::Sandbox::User=root curl ca-certificates tar"
        }
        val installLogic = if (isArch) {
            """
                PKG="code-server-${'$'}{VER}-linux-${'$'}{ARCH}.tar.gz"
                RAW_URL="https://github.com/coder/code-server/releases/download/v${'$'}{VER}/${'$'}{PKG}"
                PROXY_URL="https://gh-proxy.com/${'$'}{RAW_URL}"
                rm -f /tmp/pocketlx_code_server.tar.gz
                echo "Downloading code-server v${'$'}{VER} (${'$'}{ARCH})..."
                curl -fL --retry 2 --connect-timeout 15 -o /tmp/pocketlx_code_server.tar.gz "${'$'}PROXY_URL" || \
                    curl -fL --retry 3 --connect-timeout 20 -o /tmp/pocketlx_code_server.tar.gz "${'$'}RAW_URL"
                rm -rf /opt/code-server
                mkdir -p /opt/code-server
                tar -xzf /tmp/pocketlx_code_server.tar.gz -C /opt/code-server --strip-components=1
                ln -sf /opt/code-server/bin/code-server /usr/local/bin/code-server
                rm -f /tmp/pocketlx_code_server.tar.gz
            """.trimIndent()
        } else {
            """
                DEB="code-server_${'$'}{VER}_${'$'}{ARCH}.deb"
                RAW_URL="https://github.com/coder/code-server/releases/download/v${'$'}{VER}/${'$'}{DEB}"
                PROXY_URL="https://gh-proxy.com/${'$'}{RAW_URL}"
                rm -f /tmp/pocketlx_code_server.deb
                echo "Downloading code-server v${'$'}{VER} (${'$'}{ARCH})..."
                curl -fL --retry 2 --connect-timeout 15 -o /tmp/pocketlx_code_server.deb "${'$'}PROXY_URL" || \
                    curl -fL --retry 3 --connect-timeout 20 -o /tmp/pocketlx_code_server.deb "${'$'}RAW_URL"
                DEBIAN_FRONTEND=noninteractive apt-get install -y -o APT::Sandbox::User=root /tmp/pocketlx_code_server.deb
                rm -f /tmp/pocketlx_code_server.deb
            """.trimIndent()
        }
        return """
            set -e
            $prereq
            MACH="${'$'}(uname -m)"
            case "${'$'}MACH" in
                aarch64|arm64) ARCH="arm64" ;;
                x86_64|amd64) ARCH="amd64" ;;
                *) echo "Unsupported arch: ${'$'}MACH" >&2; exit 1 ;;
            esac
            VER="${'$'}(curl -fsSL --connect-timeout 10 https://api.github.com/repos/coder/code-server/releases/latest 2>/dev/null | grep -oE '"tag_name"\s*:\s*"v[^"]+"' | head -n 1 | sed 's/.*"v//; s/"$//' || true)"
            VER="${'$'}{VER:-$CODE_SERVER_FALLBACK_VERSION}"
            $installLogic
            echo "code-server v${'$'}{VER} installed successfully."
        """.trimIndent()
    }

    fun buildCodeServerStartCommand(port: Int, password: String?): String {
        val safePort = sanitizePort(port, DEFAULT_CODE_SERVER_PORT)
        val trimmedPwd = password?.takeIf { it.isNotBlank() }
        val authPart = if (trimmedPwd != null) {
            "PASSWORD=${shellSingleQuote(trimmedPwd)} exec \"\$CS_BIN\" --bind-addr 0.0.0.0:$safePort --auth password --disable-telemetry --disable-update-check /root"
        } else {
            "exec \"\$CS_BIN\" --bind-addr 0.0.0.0:$safePort --auth none --disable-telemetry --disable-update-check /root"
        }
        return "mkdir -p /root/.config/code-server /root/.local/share/code-server && " +
            "CS_BIN=\$(command -v code-server || echo /usr/local/bin/code-server); " +
            "if [ -x \"\$CS_BIN\" ]; then $authPart; " +
            "else echo 'code-server binary not found' >&2; exit 127; fi $CODE_SERVER_MARKER"
    }

    fun upsertManagedServiceCommand(
        existing: List<String>,
        marker: String,
        command: String?
    ): List<String> {
        val filtered = existing.filterNot { it.contains(marker) }.toMutableList()
        if (!command.isNullOrBlank()) {
            filtered.add(command.trim())
        }
        return filtered
    }

    fun hasManagedService(commands: List<String>, marker: String): Boolean =
        commands.any { it.contains(marker) }

    fun extractManagedPort(
        commands: List<String>,
        marker: String,
        defaultPort: Int
    ): Int {
        val cmd = commands.firstOrNull { it.contains(marker) } ?: return defaultPort
        val match = when (marker) {
            SSH_MARKER -> MANAGED_SSH_PORT_PATTERN.find(cmd)
            CODE_SERVER_MARKER -> MANAGED_BIND_PORT_PATTERN.find(cmd)
            else -> MANAGED_SSH_PORT_PATTERN.find(cmd) ?: MANAGED_BIND_PORT_PATTERN.find(cmd)
        }
        val parsed = match?.groupValues?.getOrNull(1)?.toIntOrNull()
        return if (parsed != null && parsed in 1..65535) parsed else defaultPort
    }

    fun extractPortsFromCommands(commands: List<String>): Set<Int> {
        val out = linkedSetOf<Int>()
        for (cmd in commands) {
            for (pattern in PORT_PATTERNS) {
                for (m in pattern.findAll(cmd)) {
                    val p = m.groupValues.getOrNull(1)?.toIntOrNull() ?: continue
                    if (p in 1..65535) out.add(p)
                }
            }
        }
        return out
    }

    fun isPortOpenLocally(port: Int, timeoutMs: Int = 80): Boolean {
        if (port !in 1..65535) return false
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun probeListeningPorts(
        extraPorts: Set<Int> = emptySet(),
        processes: List<ContainerProcessInfo> = emptyList(),
        sshPort: Int = DEFAULT_SSH_PORT,
        codeServerPort: Int = DEFAULT_CODE_SERVER_PORT
    ): List<ListeningPortInfo> {
        val processPorts = extractPortsFromCommands(processes.map { it.command })
        val candidates = linkedSetOf<Int>().apply {
            if (sshPort in 1..65535) add(sshPort)
            if (codeServerPort in 1..65535) add(codeServerPort)
            extraPorts.filterTo(this) { it in 1..65535 }
            processPorts.filterTo(this) { it in 1..65535 }
            addAll(WELL_KNOWN_DEV_PORTS)
        }.toList()

        if (candidates.isEmpty()) return emptyList()

        val pool = Executors.newFixedThreadPool(candidates.size.coerceAtMost(8))
        val openPorts = try {
            val futures: List<Pair<Int, Future<Boolean>>> = candidates.map { port ->
                port to pool.submit<Boolean> { isPortOpenLocally(port, timeoutMs = 80) }
            }
            futures.mapNotNull { (port, future) ->
                if (runCatching { future.get() }.getOrDefault(false)) port else null
            }
        } finally {
            pool.shutdownNow()
        }

        return openPorts.sorted().map { port ->
            val matchedProc = processes.firstOrNull { proc ->
                port in extractPortsFromCommands(listOf(proc.command))
            }?.name?.takeIf { it.isNotBlank() }
            val (label, isHttp) = classifyPort(port, matchedProc, sshPort, codeServerPort)
            ListeningPortInfo(
                port = port,
                label = label,
                isHttp = isHttp,
                processName = matchedProc
            )
        }
    }

    private fun classifyPort(
        port: Int,
        processName: String?,
        sshPort: Int,
        codeServerPort: Int
    ): Pair<String, Boolean> {
        val procLower = processName.orEmpty().lowercase()
        return when {
            port == sshPort || port == 22 || procLower.contains("dropbear") || procLower == "sshd" ->
                "SSH" to false
            port == codeServerPort || procLower.contains("code-server") ->
                "code-server" to true
            port == 3306 || procLower.contains("mysql") || procLower.contains("mariadbd") ->
                "MySQL" to false
            port == 5432 || procLower.contains("postgres") ->
                "PostgreSQL" to false
            port == 6379 || procLower.contains("redis") ->
                "Redis" to false
            port == 27017 || procLower.contains("mongod") ->
                "MongoDB" to false
            port == 5173 || port == 4173 ->
                "Vite" to true
            port == 8888 || procLower.contains("jupyter") ->
                "Jupyter" to true
            port == 3000 ->
                "Web / Node" to true
            port == 8000 ->
                "HTTP / Python" to true
            port == 5000 ->
                "Flask / HTTP" to true
            port == 8080 || port == 8081 || port == 4000 || port == 9000 ->
                "HTTP / Dev" to true
            port in NON_HTTP_PORTS ->
                "TCP" to false
            else ->
                "TCP / HTTP" to (port >= 1024)
        }
    }
}
