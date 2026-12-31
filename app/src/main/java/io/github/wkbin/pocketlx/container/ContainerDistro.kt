package io.github.wkbin.pocketlx.container

import android.content.Context
import io.github.wkbin.pocketlx.rootfs.DesktopEnvironment
import io.github.wkbin.pocketlx.settings.PocketLxSettings

enum class ContainerDistro(
    val id: String,
    val displayName: String,
    val defaultVersion: String,
    val accentColorHex: Long,
    val supportsOnlineDownload: Boolean,
    val defaultDesktop: DesktopEnvironment
) {
    UBUNTU(
        id = "ubuntu",
        displayName = "Ubuntu",
        defaultVersion = "24.04 LTS",
        accentColorHex = 0xFF38BDF8,
        supportsOnlineDownload = true,
        defaultDesktop = DesktopEnvironment.KDE
    ),
    DEBIAN(
        id = "debian",
        displayName = "Debian",
        defaultVersion = "12 Bookworm",
        accentColorHex = 0xFFF43F5E,
        supportsOnlineDownload = true,
        defaultDesktop = DesktopEnvironment.XFCE
    ),
    DEEPIN(
        id = "deepin",
        displayName = "Deepin",
        defaultVersion = "27.0.0",
        accentColorHex = 0xFF0EA5E9,
        supportsOnlineDownload = true,
        defaultDesktop = DesktopEnvironment.DDE
    ),
    ALPINE(
        id = "alpine",
        displayName = "Alpine Linux",
        defaultVersion = "3.21.3",
        accentColorHex = 0xFF22D3EE,
        supportsOnlineDownload = true,
        defaultDesktop = DesktopEnvironment.NONE
    ),
    ARCH(
        id = "arch",
        displayName = "Arch Linux",
        defaultVersion = "Rolling",
        accentColorHex = 0xFF1793D1,
        supportsOnlineDownload = true,
        defaultDesktop = DesktopEnvironment.NONE
    ),
    CUSTOM(
        id = "custom",
        displayName = "自定义 Linux",
        defaultVersion = "Linux",
        accentColorHex = 0xFFA78BFA,
        supportsOnlineDownload = false,
        defaultDesktop = DesktopEnvironment.NONE
    );

    fun localizedDisplayName(context: Context): String = when (this) {
        CUSTOM -> if (PocketLxSettings.isChineseLocale(context)) "自定义 Linux" else "Custom Linux"
        else -> displayName
    }

    companion object {
        fun fromId(id: String?): ContainerDistro {
            val norm = id?.trim()?.lowercase()
            return entries.firstOrNull { it.id == norm } ?: CUSTOM
        }
    }
}
