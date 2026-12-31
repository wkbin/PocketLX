package io.github.wkbin.pocketlx.container

import android.content.Context
import io.github.wkbin.pocketlx.rootfs.DesktopEnvironment
import io.github.wkbin.pocketlx.rootfs.MirrorConfig
import io.github.wkbin.pocketlx.settings.ContainerEngine
import io.github.wkbin.pocketlx.settings.DisplayOrientationMode
import io.github.wkbin.pocketlx.settings.GpuRenderMode
import io.github.wkbin.pocketlx.settings.UiScaleMode
import org.json.JSONArray
import org.json.JSONObject

enum class DnsMode(val id: String) {
    AUTO_SYNC("auto"),
    CUSTOM("custom");

    companion object {
        fun fromId(id: String?): DnsMode {
            val norm = id?.trim()?.lowercase()
            return entries.firstOrNull { it.id == norm } ?: AUTO_SYNC
        }
    }
}

data class CustomMountSpec(
    val hostPath: String,
    val guestPath: String
)

data class LinuxContainer(
    val id: String,
    val name: String,
    val distro: ContainerDistro,
    val osVersion: String,
    val desktop: DesktopEnvironment,
    val gpuMode: GpuRenderMode = GpuRenderMode.ZINK_HARDWARE,
    val uiScaleMode: UiScaleMode = UiScaleMode.AUTO,
    val orientationMode: DisplayOrientationMode = DisplayOrientationMode.FOLLOW_SYSTEM,
    val aptMirrorId: String = MirrorConfig.DEFAULT_APT_MIRROR.id,
    val audioEnabled: Boolean = true,
    val microphoneEnabled: Boolean = false,
    val cameraEnabled: Boolean = false,
    val sharedStorageEnabled: Boolean = true,
    val customMounts: List<CustomMountSpec> = emptyList(),
    val hostname: String = DEFAULT_HOSTNAME,
    val dnsMode: DnsMode = DnsMode.AUTO_SYNC,
    val customDnsServers: List<String> = emptyList(),
    val customEnv: Map<String, String> = emptyMap(),
    val startupCommands: List<String> = emptyList(),
    val runStartupOnDesktop: Boolean = true,
    val engine: ContainerEngine = ContainerEngine.LXKERNEL,
    val pid1UseSystemd: Boolean = false,
    val createdAtEpochMs: Long = System.currentTimeMillis(),
    val lastLaunchedAtEpochMs: Long = 0L
) {
    fun effectiveHostname(): String = sanitizeHostname(hostname)

    fun hasProxyConfigured(): Boolean {
        return customEnv.entries.any { (k, v) ->
            val upper = k.uppercase()
            (upper == "HTTP_PROXY" || upper == "HTTPS_PROXY" || upper == "ALL_PROXY") && v.isNotBlank()
        }
    }

    fun buildCustomMountsEnvValue(): String {
        if (customMounts.isEmpty()) return ""
        val lines = LinkedHashMap<String, String>()
        for (m in customMounts) {
            val guest = normalizeGuestMountPath(m.guestPath)
            val host = m.hostPath.trim().trimEnd('/')
            if (host.isEmpty() || !host.startsWith("/")) continue
            if (!isValidCustomGuestPath(guest)) continue
            if (lines.size >= MAX_CUSTOM_MOUNTS) break
            lines.putIfAbsent(guest, host)
        }
        return lines.entries.joinToString("\n") { "${it.key}=${it.value}" }
    }
    fun hasDesktop(): Boolean = desktop != DesktopEnvironment.NONE

    fun subtitleText(): String {
        val osLabel = buildString {
            append(distro.displayName)
            if (osVersion.isNotBlank() && !distro.displayName.contains(osVersion, ignoreCase = true)) {
                append(" ").append(osVersion)
            }
        }
        val engineSuffix = when (engine) {
            ContainerEngine.ROOT_PID1 -> " · PID 1"
            ContainerEngine.ROOT_CHROOT -> " · Root"
            ContainerEngine.LXKERNEL -> ""
        }
        return "$osLabel · ${desktop.shortName}$engineSuffix"
    }

    fun localizedSubtitle(context: Context): String {
        val dName = distro.localizedDisplayName(context)
        val osLabel = buildString {
            append(dName)
            if (osVersion.isNotBlank() && !dName.contains(osVersion, ignoreCase = true)) {
                append(" ").append(osVersion)
            }
        }
        val engineSuffix = when (engine) {
            ContainerEngine.ROOT_PID1 -> " · PID 1"
            ContainerEngine.ROOT_CHROOT -> " · Root"
            ContainerEngine.LXKERNEL -> ""
        }
        return "$osLabel · ${desktop.localizedShortName(context)}$engineSuffix"
    }

    fun desktopBadgeText(): String = when (desktop) {
        DesktopEnvironment.KDE -> "KDE"
        DesktopEnvironment.XFCE -> "XFCE"
        DesktopEnvironment.DDE -> "DDE"
        DesktopEnvironment.NONE -> "CLI"
    }

    fun toJson(): String {
        val obj = JSONObject()
        obj.put("id", id)
        obj.put("name", name)
        obj.put("distro", distro.id)
        obj.put("osVersion", osVersion)
        obj.put("desktop", desktop.id)
        obj.put("gpuMode", gpuMode.id)
        obj.put("uiScaleMode", uiScaleMode.id)
        obj.put("orientationMode", orientationMode.id)
        obj.put("aptMirrorId", aptMirrorId)
        obj.put("audioEnabled", audioEnabled)
        obj.put("microphoneEnabled", microphoneEnabled)
        obj.put("cameraEnabled", cameraEnabled)
        obj.put("sharedStorageEnabled", sharedStorageEnabled)
        if (customMounts.isNotEmpty()) {
            val arr = JSONArray()
            for (m in customMounts) {
                arr.put(
                    JSONObject()
                        .put("hostPath", m.hostPath)
                        .put("guestPath", m.guestPath)
                )
            }
            obj.put("customMounts", arr)
        }
        obj.put("hostname", effectiveHostname())
        obj.put("dnsMode", dnsMode.id)
        val cleanDns = customDnsServers
            .map { it.trim() }
            .filter { isValidDnsServer(it) }
            .distinct()
            .take(MAX_CUSTOM_DNS)
        if (cleanDns.isNotEmpty()) {
            val dnsArr = JSONArray()
            for (ip in cleanDns) dnsArr.put(ip)
            obj.put("customDnsServers", dnsArr)
        }
        val cleanEnv = sanitizeCustomEnv(customEnv)
        if (cleanEnv.isNotEmpty()) {
            val envObj = JSONObject()
            for ((k, v) in cleanEnv) envObj.put(k, v)
            obj.put("customEnv", envObj)
        }
        val cleanStartup = sanitizeStartupCommands(startupCommands)
        if (cleanStartup.isNotEmpty()) {
            val startupArr = JSONArray()
            for (cmd in cleanStartup) startupArr.put(cmd)
            obj.put("startupCommands", startupArr)
        }
        obj.put("runStartupOnDesktop", runStartupOnDesktop)
        obj.put("engine", engine.id)
        obj.put("pid1UseSystemd", pid1UseSystemd)
        obj.put("createdAtEpochMs", createdAtEpochMs)
        obj.put("lastLaunchedAtEpochMs", lastLaunchedAtEpochMs)
        return obj.toString(2)
    }

    companion object {
        const val MAX_CUSTOM_MOUNTS = 16
        const val DEFAULT_HOSTNAME = "pocketlx"
        const val MAX_HOSTNAME_LEN = 63
        const val MAX_CUSTOM_ENV = 64
        const val MAX_CUSTOM_DNS = 6
        const val MAX_STARTUP_COMMANDS = 16
        const val MAX_STARTUP_CMD_LEN = 512

        private val HOSTNAME_REGEX = Regex("""^[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$""")
        private val ENV_KEY_REGEX = Regex("""^[A-Za-z_][A-Za-z0-9_]{0,63}$""")
        private val IPV4_REGEX = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")

        private val PROTECTED_GUEST_PREFIXES = listOf(
            "/proc", "/sys", "/dev", "/etc", "/usr", "/lib", "/lib64", "/bin", "/sbin", "/mnt/sdcard"
        )

        fun isValidHostname(raw: String): Boolean {
            val trimmed = raw.trim()
            return trimmed.length in 1..MAX_HOSTNAME_LEN && HOSTNAME_REGEX.matches(trimmed)
        }

        fun sanitizeHostname(raw: String): String {
            val slug = raw.trim().lowercase()
                .replace(Regex("""[^a-z0-9-]+"""), "-")
                .replace(Regex("""-{2,}"""), "-")
                .trim('-')
            val clipped = if (slug.length > MAX_HOSTNAME_LEN) {
                slug.substring(0, MAX_HOSTNAME_LEN).trim('-')
            } else {
                slug
            }
            return if (clipped.isEmpty() || !isValidHostname(clipped)) DEFAULT_HOSTNAME else clipped
        }

        fun suggestHostname(containerName: String, distro: ContainerDistro): String {
            val rawSlug = containerName.trim().lowercase()
                .replace(Regex("""[^a-z0-9-]+"""), "-")
                .replace(Regex("""-{2,}"""), "-")
                .trim('-')
            return if (rawSlug.isNotEmpty() && rawSlug.any { it in 'a'..'z' }) {
                sanitizeHostname(rawSlug)
            } else {
                sanitizeHostname(distro.id)
            }
        }

        fun isValidDnsServer(raw: String): Boolean {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > 45) return false
            if (trimmed.any { it <= ' ' || it == '\u007f' }) return false
            val ipv4Match = IPV4_REGEX.matchEntire(trimmed)
            if (ipv4Match != null) {
                return ipv4Match.groupValues.drop(1).all { part ->
                    val n = part.toIntOrNull() ?: return@all false
                    n in 0..255 && (part == "0" || !part.startsWith("0"))
                }
            }
            if (trimmed.count { it == ':' } < 2) return false
            if (trimmed.lowercase().startsWith("fe80:")) return false
            return trimmed.all { c ->
                c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' || c == ':' || c == '.'
            }
        }

        fun parseDnsServerList(rawText: String): List<String> {
            return rawText
                .split(Regex("""[,;\s]+"""))
                .map { it.trim() }
                .filter { isValidDnsServer(it) }
                .distinct()
                .take(MAX_CUSTOM_DNS)
        }

        fun isValidEnvKey(raw: String): Boolean {
            val key = raw.trim()
            if (key.startsWith("__POCKETLX_")) return false
            return ENV_KEY_REGEX.matches(key)
        }

        fun sanitizeEnvValue(raw: String): String {
            return raw
                .replace("\u0000", "")
                .replace("\r", "")
                .replace("\n", "")
        }

        fun sanitizeCustomEnv(raw: Map<String, String>): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for ((kRaw, vRaw) in raw) {
                val key = kRaw.trim()
                if (!isValidEnvKey(key)) continue
                if (out.size >= MAX_CUSTOM_ENV && !out.containsKey(key)) break
                out[key] = sanitizeEnvValue(vRaw)
            }
            return out
        }

        fun sanitizeStartupCommand(raw: String): String {
            return raw
                .replace("\u0000", "")
                .replace(Regex("""[\r\n]+"""), " ")
                .trim()
                .take(MAX_STARTUP_CMD_LEN)
                .trim()
        }

        fun sanitizeStartupCommands(raw: List<String>): List<String> {
            val out = LinkedListCompat()
            for (item in raw) {
                val clean = sanitizeStartupCommand(item)
                if (clean.isEmpty() || clean in out) continue
                out.add(clean)
                if (out.size >= MAX_STARTUP_COMMANDS) break
            }
            return out
        }

        private fun LinkedListCompat(): MutableList<String> = ArrayList(MAX_STARTUP_COMMANDS)

        fun normalizeGuestMountPath(raw: String): String {
            val parts = raw.trim().replace('\\', '/').split('/')
            val stack = ArrayDeque<String>()
            for (seg in parts) {
                when {
                    seg.isEmpty() || seg == "." -> Unit
                    seg == ".." -> if (stack.isNotEmpty()) stack.removeLast()
                    else -> stack.addLast(seg)
                }
            }
            return if (stack.isEmpty()) "/" else "/" + stack.joinToString("/")
        }

        fun isValidCustomGuestPath(raw: String): Boolean {
            val norm = normalizeGuestMountPath(raw)
            if (norm == "/" || norm.length > 240) return false
            if (norm.contains('\n') || norm.contains('\r') || norm.contains('=')) return false
            return PROTECTED_GUEST_PREFIXES.none { p ->
                norm == p || norm.startsWith("$p/")
            }
        }

        fun fromJson(json: String): LinuxContainer? {
            return try {
                val obj = JSONObject(json)
                val id = obj.optString("id").trim()
                if (id.isEmpty()) return null
                val distro = ContainerDistro.fromId(obj.optString("distro"))
                val name = obj.optString("name").trim().ifEmpty { distro.displayName }
                val osVersion = obj.optString("osVersion").trim().ifEmpty { distro.defaultVersion }
                val desktop = DesktopEnvironment.fromId(obj.optString("desktop", distro.defaultDesktop.id))
                val gpuMode = GpuRenderMode.fromId(obj.optString("gpuMode"))
                val uiScaleMode = UiScaleMode.fromId(obj.optString("uiScaleMode"))
                val orientationMode = DisplayOrientationMode.fromId(obj.optString("orientationMode"))
                val aptMirrorId = obj.optString("aptMirrorId").trim()
                    .ifEmpty { MirrorConfig.DEFAULT_APT_MIRROR.id }
                val audioEnabled = obj.optBoolean("audioEnabled", true)
                val microphoneEnabled = obj.optBoolean("microphoneEnabled", false)
                val cameraEnabled = obj.optBoolean("cameraEnabled", false)
                val sharedStorageEnabled = obj.optBoolean("sharedStorageEnabled", true)
                val mounts = mutableListOf<CustomMountSpec>()
                val mountsArr = obj.optJSONArray("customMounts")
                if (mountsArr != null) {
                    for (i in 0 until mountsArr.length()) {
                        val item = mountsArr.optJSONObject(i) ?: continue
                        val h = item.optString("hostPath").trim()
                        val g = item.optString("guestPath").trim()
                        if (h.isNotEmpty() && isValidCustomGuestPath(g)) {
                            mounts.add(CustomMountSpec(h, normalizeGuestMountPath(g)))
                        }
                    }
                }
                val hostnameRaw = obj.optString("hostname", DEFAULT_HOSTNAME)
                val hostname = if (hostnameRaw.isBlank()) DEFAULT_HOSTNAME else sanitizeHostname(hostnameRaw)
                val dnsMode = DnsMode.fromId(obj.optString("dnsMode"))
                val customDns = mutableListOf<String>()
                val dnsArr = obj.optJSONArray("customDnsServers")
                if (dnsArr != null) {
                    for (i in 0 until dnsArr.length()) {
                        val ip = dnsArr.optString(i).trim()
                        if (isValidDnsServer(ip) && ip !in customDns && customDns.size < MAX_CUSTOM_DNS) {
                            customDns.add(ip)
                        }
                    }
                }
                val envMap = LinkedHashMap<String, String>()
                val envObj = obj.optJSONObject("customEnv")
                if (envObj != null) {
                    val keys = envObj.keys()
                    while (keys.hasNext() && envMap.size < MAX_CUSTOM_ENV) {
                        val k = keys.next().trim()
                        if (!isValidEnvKey(k)) continue
                        envMap[k] = sanitizeEnvValue(envObj.optString(k, ""))
                    }
                }
                val rawStartup = mutableListOf<String>()
                val startupArr = obj.optJSONArray("startupCommands")
                if (startupArr != null) {
                    for (i in 0 until startupArr.length()) {
                        rawStartup.add(startupArr.optString(i, ""))
                    }
                }
                val startupCommands = sanitizeStartupCommands(rawStartup)
                val runStartupOnDesktop = obj.optBoolean("runStartupOnDesktop", true)
                val engine = ContainerEngine.fromId(obj.optString("engine"))
                val pid1UseSystemd = obj.optBoolean("pid1UseSystemd", false)
                val createdAt = obj.optLong("createdAtEpochMs", 0L)
                val lastLaunchedAt = obj.optLong("lastLaunchedAtEpochMs", 0L)
                LinuxContainer(
                    id = id,
                    name = name,
                    distro = distro,
                    osVersion = osVersion,
                    desktop = desktop,
                    gpuMode = gpuMode,
                    uiScaleMode = uiScaleMode,
                    orientationMode = orientationMode,
                    aptMirrorId = aptMirrorId,
                    audioEnabled = audioEnabled,
                    microphoneEnabled = microphoneEnabled,
                    cameraEnabled = cameraEnabled,
                    sharedStorageEnabled = sharedStorageEnabled,
                    customMounts = mounts,
                    hostname = hostname,
                    dnsMode = dnsMode,
                    customDnsServers = customDns,
                    customEnv = envMap,
                    startupCommands = startupCommands,
                    runStartupOnDesktop = runStartupOnDesktop,
                    engine = engine,
                    pid1UseSystemd = pid1UseSystemd,
                    createdAtEpochMs = createdAt,
                    lastLaunchedAtEpochMs = lastLaunchedAt
                )
            } catch (_: Throwable) {
                null
            }
        }
    }
}
