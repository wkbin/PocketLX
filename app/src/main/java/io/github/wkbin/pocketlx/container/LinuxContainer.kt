package io.github.wkbin.pocketlx.container

import android.content.Context
import io.github.wkbin.pocketlx.rootfs.DesktopEnvironment
import io.github.wkbin.pocketlx.rootfs.MirrorConfig
import io.github.wkbin.pocketlx.settings.GpuRenderMode
import io.github.wkbin.pocketlx.settings.UiScaleMode
import org.json.JSONObject

data class LinuxContainer(
    val id: String,
    val name: String,
    val distro: ContainerDistro,
    val osVersion: String,
    val desktop: DesktopEnvironment,
    val gpuMode: GpuRenderMode = GpuRenderMode.ZINK_HARDWARE,
    val uiScaleMode: UiScaleMode = UiScaleMode.AUTO,
    val aptMirrorId: String = MirrorConfig.DEFAULT_APT_MIRROR.id,
    val audioEnabled: Boolean = true,
    val microphoneEnabled: Boolean = false,
    val sharedStorageEnabled: Boolean = true,
    val createdAtEpochMs: Long = System.currentTimeMillis(),
    val lastLaunchedAtEpochMs: Long = 0L
) {
    fun hasDesktop(): Boolean = desktop != DesktopEnvironment.NONE

    fun subtitleText(): String {
        val osLabel = buildString {
            append(distro.displayName)
            if (osVersion.isNotBlank() && !distro.displayName.contains(osVersion, ignoreCase = true)) {
                append(" ").append(osVersion)
            }
        }
        return "$osLabel · ${desktop.shortName}"
    }

    fun localizedSubtitle(context: Context): String {
        val dName = distro.localizedDisplayName(context)
        val osLabel = buildString {
            append(dName)
            if (osVersion.isNotBlank() && !dName.contains(osVersion, ignoreCase = true)) {
                append(" ").append(osVersion)
            }
        }
        return "$osLabel · ${desktop.localizedShortName(context)}"
    }

    fun desktopBadgeText(): String = when (desktop) {
        DesktopEnvironment.KDE -> "KDE"
        DesktopEnvironment.XFCE -> "XFCE"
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
        obj.put("aptMirrorId", aptMirrorId)
        obj.put("audioEnabled", audioEnabled)
        obj.put("microphoneEnabled", microphoneEnabled)
        obj.put("sharedStorageEnabled", sharedStorageEnabled)
        obj.put("createdAtEpochMs", createdAtEpochMs)
        obj.put("lastLaunchedAtEpochMs", lastLaunchedAtEpochMs)
        return obj.toString(2)
    }

    companion object {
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
                val aptMirrorId = obj.optString("aptMirrorId").trim()
                    .ifEmpty { MirrorConfig.DEFAULT_APT_MIRROR.id }
                val audioEnabled = obj.optBoolean("audioEnabled", true)
                val microphoneEnabled = obj.optBoolean("microphoneEnabled", false)
                val sharedStorageEnabled = obj.optBoolean("sharedStorageEnabled", true)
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
                    aptMirrorId = aptMirrorId,
                    audioEnabled = audioEnabled,
                    microphoneEnabled = microphoneEnabled,
                    sharedStorageEnabled = sharedStorageEnabled,
                    createdAtEpochMs = createdAt,
                    lastLaunchedAtEpochMs = lastLaunchedAt
                )
            } catch (_: Throwable) {
                null
            }
        }
    }
}
