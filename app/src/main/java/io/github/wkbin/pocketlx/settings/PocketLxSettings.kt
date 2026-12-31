package io.github.wkbin.pocketlx.settings

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import io.github.wkbin.pocketlx.extdisplay.ExternalDisplayMode

enum class AppLanguage(
    val id: String,
    val localeTag: String
) {
    SYSTEM("system", ""),
    ZH("zh", "zh"),
    EN("en", "en");

    companion object {
        fun fromId(id: String?): AppLanguage {
            val norm = id?.trim()?.lowercase()
            return entries.firstOrNull { it.id == norm } ?: SYSTEM
        }
    }
}

enum class GpuRenderMode(
    val id: String,
    val titleZh: String,
    val subtitleZh: String,
    val titleEn: String,
    val subtitleEn: String
) {
    ZINK_HARDWARE(
        id = "zink",
        titleZh = "硬件加速（推荐）",
        subtitleZh = "默认，流畅省电",
        titleEn = "Hardware Vulkan",
        subtitleEn = "Default, fastest"
    ),
    ZINK_SAFE(
        id = "zink_safe",
        titleZh = "兼容模式",
        subtitleZh = "花屏或闪烁时切换",
        titleEn = "Safe Mode",
        subtitleEn = "If flickering occurs"
    ),
    TURNIP_ADRENO(
        id = "turnip",
        titleZh = "高通 Turnip 直通（骁龙实验）",
        subtitleZh = "仅高通 Adreno；直连 KGSL 驱动，需容器内含 Turnip ICD",
        titleEn = "Snapdragon Turnip (Experimental)",
        subtitleEn = "Adreno only; direct KGSL Vulkan/Zink, requires freedreno ICD"
    ),
    SOFTWARE_LLVMPIPE(
        id = "software",
        titleZh = "软件渲染",
        subtitleZh = "无法启动时保底",
        titleEn = "Software",
        subtitleEn = "Crash fallback"
    );

    fun localizedTitle(context: Context): String =
        if (PocketLxSettings.isChineseLocale(context)) titleZh else titleEn

    fun localizedSubtitle(context: Context): String =
        if (PocketLxSettings.isChineseLocale(context)) subtitleZh else subtitleEn

    companion object {
        fun fromId(id: String?): GpuRenderMode {
            val norm = id?.trim()?.lowercase()
            return entries.firstOrNull { it.id == norm } ?: ZINK_HARDWARE
        }
    }
}

enum class UiScaleMode(
    val id: String,
    val titleZh: String,
    val titleEn: String,
    val scaleOverride: Float?
) {
    AUTO(id = "auto", titleZh = "自动适配", titleEn = "Auto", scaleOverride = null),
    SCALE_1X(id = "1x", titleZh = "1x 紧凑", titleEn = "1x Compact", scaleOverride = 1.0f),
    SCALE_1_5X(id = "1.5x", titleZh = "1.5x 均衡", titleEn = "1.5x Balanced", scaleOverride = 1.5f),
    SCALE_2X(id = "2x", titleZh = "2x 高清", titleEn = "2x HiDPI", scaleOverride = 2.0f);

    fun localizedTitle(context: Context): String =
        if (PocketLxSettings.isChineseLocale(context)) titleZh else titleEn

    companion object {
        fun fromId(id: String?): UiScaleMode {
            val norm = id?.trim()?.lowercase()
            return entries.firstOrNull { it.id == norm } ?: AUTO
        }
    }
}

enum class DisplayOrientationMode(
    val id: String,
    val titleZh: String,
    val titleEn: String,
    val activityOrientation: Int
) {
    FOLLOW_SYSTEM(
        id = "follow_system",
        titleZh = "跟随系统",
        titleEn = "Follow System",
        activityOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    ),
    LANDSCAPE(
        id = "landscape",
        titleZh = "默认横屏",
        titleEn = "Landscape",
        activityOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    ),
    PORTRAIT(
        id = "portrait",
        titleZh = "默认竖屏",
        titleEn = "Portrait",
        activityOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
    );

    fun localizedTitle(context: Context): String =
        if (PocketLxSettings.isChineseLocale(context)) titleZh else titleEn

    companion object {
        fun fromId(id: String?): DisplayOrientationMode {
            val norm = id?.trim()?.lowercase()
            return entries.firstOrNull { it.id == norm } ?: FOLLOW_SYSTEM
        }
    }
}

enum class DesktopMenuTrigger(
    val id: String,
    val labelZh: String
) {
    THREE_FINGER("three_finger", "三指"),
    BUTTON("button", "按钮"),
    BOTH("both", "两者");

    companion object {
        fun fromId(id: String?): DesktopMenuTrigger {
            val norm = id?.trim()?.lowercase()
            return entries.firstOrNull { it.id == norm } ?: BUTTON
        }
    }
}

enum class ContainerEngine(
    val id: String,
    val titleZh: String,
    val subtitleZh: String,
    val titleEn: String,
    val subtitleEn: String
) {
    LXKERNEL(
        id = "lxkernel",
        titleZh = "免 Root 引擎（默认）",
        subtitleZh = "进程内 seccomp-bpf，兼容 4K/16K 页与普通手机",
        titleEn = "Rootless Engine (Default)",
        subtitleEn = "In-process seccomp-bpf, 4K/16K page safe"
    ),
    ROOT_CHROOT(
        id = "root_chroot",
        titleZh = "Root 原生引擎（chroot）",
        subtitleZh = "需授权 Root；真内核 root、零系统调用拦截、支持挂载",
        titleEn = "Root Native Engine (chroot)",
        subtitleEn = "Requires Root; real uid=0, zero syscall trap, real mounts"
    ),
    ROOT_PID1(
        id = "root_pid1",
        titleZh = "Root 真内核容器（PID 1）",
        subtitleZh = "真 PID/MNT/UTS/IPC 命名空间 + setns 复用，支持常驻与 systemd",
        titleEn = "Root Kernel Container (PID 1)",
        subtitleEn = "Real PID/MNT/UTS/IPC namespaces + setns attach; systemd/reaper PID 1"
    );

    fun isRootBased(): Boolean = this == ROOT_CHROOT || this == ROOT_PID1

    fun localizedTitle(context: Context): String =
        if (PocketLxSettings.isChineseLocale(context)) titleZh else titleEn

    fun localizedSubtitle(context: Context): String =
        if (PocketLxSettings.isChineseLocale(context)) subtitleZh else subtitleEn

    companion object {
        fun fromId(id: String?): ContainerEngine {
            val norm = id?.trim()?.lowercase()
            return entries.firstOrNull { it.id == norm } ?: LXKERNEL
        }
    }
}

enum class CapsLockRemap(
    val id: String,
    val titleZh: String,
    val titleEn: String
) {
    NONE("none", "保持 CapsLock", "Keep CapsLock"),
    SUPER("super", "映射为 Super (Win/Meta)", "Map to Super (Meta)"),
    CTRL("ctrl", "映射为 Ctrl", "Map to Ctrl"),
    ESC("esc", "映射为 Esc", "Map to Esc");

    fun localizedTitle(context: Context): String =
        if (PocketLxSettings.isChineseLocale(context)) titleZh else titleEn

    companion object {
        fun fromId(id: String?): CapsLockRemap {
            val norm = id?.trim()?.lowercase()
            return entries.firstOrNull { it.id == norm } ?: NONE
        }
    }
}

object PocketLxSettings {
    const val PREFS_NAME = "pocketlx_settings_prefs"
    private const val KEY_GPU_MODE = "gpu_render_mode"
    private const val KEY_UI_SCALE_MODE = "ui_scale_mode"
    private const val KEY_VERBOSE_SESSION_LOG = "verbose_session_log"
    private const val KEY_AUTO_START_LAST_CONTAINER = "auto_start_last_container"
    private const val KEY_DESKTOP_MENU_TRIGGER = "desktop_menu_trigger"
    private const val KEY_LAST_CONTAINER_ID = "last_container_id"
    private const val KEY_AUTO_CHECK_UPDATES = "auto_check_updates"
    private const val KEY_APP_LANGUAGE = "app_language"
    private const val KEY_ROOT_ACCESS_GRANTED = "root_access_granted"
    private const val KEY_DEFAULT_CONTAINER_ENGINE = "default_container_engine"
    private const val KEY_EXTERNAL_DISPLAY_MODE = "external_display_mode"
    private const val KEY_AUTO_POINTER_CAPTURE = "auto_pointer_capture"
    private const val KEY_MOUSE_POINTER_SPEED = "mouse_pointer_speed"
    private const val KEY_NATURAL_SCROLL = "natural_scroll"
    private const val KEY_PHYSICAL_BACK_AS_ESC = "physical_back_as_esc"
    private const val KEY_CAPSLOCK_REMAP = "capslock_remap"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getGpuRenderMode(context: Context): GpuRenderMode =
        GpuRenderMode.fromId(prefs(context).getString(KEY_GPU_MODE, null))

    fun setGpuRenderMode(context: Context, mode: GpuRenderMode) {
        prefs(context).edit().putString(KEY_GPU_MODE, mode.id).apply()
    }

    fun getUiScaleMode(context: Context): UiScaleMode =
        UiScaleMode.fromId(prefs(context).getString(KEY_UI_SCALE_MODE, null))

    fun setUiScaleMode(context: Context, mode: UiScaleMode) {
        prefs(context).edit().putString(KEY_UI_SCALE_MODE, mode.id).apply()
    }

    fun isVerboseSessionLogEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_VERBOSE_SESSION_LOG, false)

    fun setVerboseSessionLogEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_VERBOSE_SESSION_LOG, enabled).apply()
    }

    fun isAutoStartLastContainerEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_START_LAST_CONTAINER, false)

    fun setAutoStartLastContainerEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_START_LAST_CONTAINER, enabled).apply()
    }

    fun getDesktopMenuTrigger(context: Context): DesktopMenuTrigger =
        DesktopMenuTrigger.fromId(prefs(context).getString(KEY_DESKTOP_MENU_TRIGGER, null))

    fun setDesktopMenuTrigger(context: Context, trigger: DesktopMenuTrigger) {
        prefs(context).edit().putString(KEY_DESKTOP_MENU_TRIGGER, trigger.id).apply()
    }

    fun getLastContainerId(context: Context): String? =
        prefs(context).getString(KEY_LAST_CONTAINER_ID, null)?.takeIf { it.isNotBlank() }

    fun setLastContainerId(context: Context, containerId: String?) {
        val editor = prefs(context).edit()
        if (containerId.isNullOrBlank()) {
            editor.remove(KEY_LAST_CONTAINER_ID)
        } else {
            editor.putString(KEY_LAST_CONTAINER_ID, containerId)
        }
        editor.apply()
    }

    fun isAutoCheckUpdatesEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_CHECK_UPDATES, true)

    fun setAutoCheckUpdatesEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_CHECK_UPDATES, enabled).apply()
    }

    fun getAppLanguage(context: Context): AppLanguage =
        AppLanguage.fromId(prefs(context).getString(KEY_APP_LANGUAGE, null))

    fun setAppLanguage(context: Context, language: AppLanguage) {
        prefs(context).edit().putString(KEY_APP_LANGUAGE, language.id).apply()
        applyAppLanguage(context)
    }

    fun isRootAccessGranted(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ROOT_ACCESS_GRANTED, false)

    fun setRootAccessGranted(context: Context, granted: Boolean) {
        prefs(context).edit().putBoolean(KEY_ROOT_ACCESS_GRANTED, granted).apply()
    }

    fun getDefaultContainerEngine(context: Context): ContainerEngine =
        ContainerEngine.fromId(prefs(context).getString(KEY_DEFAULT_CONTAINER_ENGINE, null))

    fun setDefaultContainerEngine(context: Context, engine: ContainerEngine) {
        prefs(context).edit().putString(KEY_DEFAULT_CONTAINER_ENGINE, engine.id).apply()
    }

    fun getExternalDisplayMode(context: Context): ExternalDisplayMode {
        val raw = prefs(context).getString(KEY_EXTERNAL_DISPLAY_MODE, null)?.trim()?.lowercase()
        return if (raw == "mirror") {
            ExternalDisplayMode.MIRROR_OR_INDEPENDENT
        } else {
            ExternalDisplayMode.TOUCHPAD_CONTROLLER
        }
    }

    fun setExternalDisplayMode(context: Context, mode: ExternalDisplayMode) {
        val id = if (mode == ExternalDisplayMode.MIRROR_OR_INDEPENDENT) "mirror" else "touchpad"
        prefs(context).edit().putString(KEY_EXTERNAL_DISPLAY_MODE, id).apply()
    }

    fun isAutoPointerCaptureEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_POINTER_CAPTURE, true)

    fun setAutoPointerCaptureEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_POINTER_CAPTURE, enabled).apply()
    }

    fun getMousePointerSpeed(context: Context): Float =
        prefs(context).getFloat(KEY_MOUSE_POINTER_SPEED, 1.0f).coerceIn(0.5f, 2.5f)

    fun setMousePointerSpeed(context: Context, speed: Float) {
        prefs(context).edit().putFloat(KEY_MOUSE_POINTER_SPEED, speed.coerceIn(0.5f, 2.5f)).apply()
    }

    fun isNaturalScrollEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_NATURAL_SCROLL, false)

    fun setNaturalScrollEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_NATURAL_SCROLL, enabled).apply()
    }

    fun isPhysicalBackAsEscEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PHYSICAL_BACK_AS_ESC, true)

    fun setPhysicalBackAsEscEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_PHYSICAL_BACK_AS_ESC, enabled).apply()
    }

    fun getCapsLockRemap(context: Context): CapsLockRemap =
        CapsLockRemap.fromId(prefs(context).getString(KEY_CAPSLOCK_REMAP, null))

    fun setCapsLockRemap(context: Context, remap: CapsLockRemap) {
        prefs(context).edit().putString(KEY_CAPSLOCK_REMAP, remap.id).apply()
    }

    fun applyAppLanguage(context: Context) {
        val lang = getAppLanguage(context)
        val locales = if (lang == AppLanguage.SYSTEM) {
            LocaleListCompat.getEmptyLocaleList()
        } else {
            LocaleListCompat.forLanguageTags(lang.localeTag)
        }
        AppCompatDelegate.setApplicationLocales(locales)
    }

    fun isChineseLocale(context: Context): Boolean {
        val cfg = context.resources.configuration
        val locale = if (cfg.locales.size() > 0) cfg.locales[0] else java.util.Locale.getDefault()
        return locale.language.equals("zh", ignoreCase = true)
    }
}
