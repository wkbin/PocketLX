package io.github.wkbin.pocketlx.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat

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
        titleZh = "硬件 Vulkan（推荐）",
        subtitleZh = "原生 Vulkan + Mesa Zink 硬件加速",
        titleEn = "Hardware Vulkan (Recommended)",
        subtitleEn = "Native Vulkan + Mesa Zink acceleration"
    ),
    ZINK_SAFE(
        id = "zink_safe",
        titleZh = "Vulkan 同步兼容",
        subtitleZh = "同步提交并禁用着色器缓存，排查花屏/卡死",
        titleEn = "Vulkan Sync Safe",
        subtitleEn = "Sync submits & disable shader cache for troubleshooting"
    ),
    SOFTWARE_LLVMPIPE(
        id = "software",
        titleZh = "软件渲染应急（CPU）",
        subtitleZh = "绕过 GPU 驱动使用 LLVMpipe，闪退时保底进入",
        titleEn = "Software Fallback (CPU)",
        subtitleEn = "Bypass GPU driver via LLVMpipe for crash recovery"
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
