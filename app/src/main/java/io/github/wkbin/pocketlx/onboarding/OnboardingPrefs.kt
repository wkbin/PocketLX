package io.github.wkbin.pocketlx.onboarding

import android.content.Context
import android.content.SharedPreferences
import io.github.wkbin.pocketlx.rootfs.AptMirrorPreset
import io.github.wkbin.pocketlx.rootfs.MirrorConfig
import io.github.wkbin.pocketlx.rootfs.MirrorPreset
import java.util.Locale

object OnboardingPrefs {
    private const val PREFS_NAME = "pocketlx_onboarding_prefs"
    private const val KEY_COMPLETED = "onboarding_completed"
    private const val KEY_IMAGE_MIRROR_ID = "selected_image_mirror_id"
    private const val KEY_APT_MIRROR_ID = "selected_apt_mirror_id"
    private const val KEY_CUSTOM_MIRROR_URL = "custom_mirror_url"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isCompleted(context: Context): Boolean =
        prefs(context).getBoolean(KEY_COMPLETED, false)

    fun setCompleted(context: Context, completed: Boolean) {
        prefs(context).edit().putBoolean(KEY_COMPLETED, completed).apply()
    }

    fun getSelectedImageMirrorId(context: Context): String {
        val saved = prefs(context).getString(KEY_IMAGE_MIRROR_ID, null)?.trim()
        if (!saved.isNullOrEmpty()) return saved
        return defaultImageMirrorId()
    }

    fun setSelectedImageMirrorId(context: Context, id: String) {
        prefs(context).edit().putString(KEY_IMAGE_MIRROR_ID, id.trim()).apply()
    }

    fun getSelectedAptMirrorId(context: Context): String {
        val saved = prefs(context).getString(KEY_APT_MIRROR_ID, null)?.trim()
        if (!saved.isNullOrEmpty()) return saved
        return defaultAptMirrorId()
    }

    fun setSelectedAptMirrorId(context: Context, id: String) {
        prefs(context).edit().putString(KEY_APT_MIRROR_ID, id.trim()).apply()
    }

    fun getCustomMirrorUrl(context: Context): String =
        prefs(context).getString(KEY_CUSTOM_MIRROR_URL, "")?.trim().orEmpty()

    fun setCustomMirrorUrl(context: Context, url: String) {
        prefs(context).edit().putString(KEY_CUSTOM_MIRROR_URL, url.trim()).apply()
    }

    fun resolveImageMirrorPreset(context: Context): MirrorPreset {
        val id = getSelectedImageMirrorId(context)
        if (id == "custom") {
            val customUrl = getCustomMirrorUrl(context)
            if (customUrl.isNotEmpty()) {
                return MirrorConfig.customMirror(customUrl)
            }
        }
        return MirrorConfig.DEFAULT_DOWNLOAD_MIRRORS.firstOrNull { it.id == id }
            ?: MirrorConfig.DEFAULT_DOWNLOAD_MIRRORS.firstOrNull { it.id == defaultImageMirrorId() }
            ?: MirrorConfig.PRESET_GITHUB_DIRECT
    }

    fun resolveAptMirrorPreset(context: Context): AptMirrorPreset {
        val id = getSelectedAptMirrorId(context)
        return MirrorConfig.DEFAULT_APT_MIRRORS.firstOrNull { it.id == id }
            ?: MirrorConfig.DEFAULT_APT_MIRRORS.firstOrNull { it.id == defaultAptMirrorId() }
            ?: MirrorConfig.DEFAULT_APT_MIRROR
    }

    internal fun defaultImageMirrorId(locale: Locale = Locale.getDefault()): String {
        return if (isChinaLocale(locale)) {
            MirrorConfig.PRESET_GH_PROXY.id
        } else {
            MirrorConfig.PRESET_GITHUB_DIRECT.id
        }
    }

    internal fun defaultAptMirrorId(locale: Locale = Locale.getDefault()): String {
        return if (isChinaLocale(locale)) {
            MirrorConfig.APT_TUNA.id
        } else {
            MirrorConfig.APT_OFFICIAL.id
        }
    }

    private fun isChinaLocale(locale: Locale): Boolean {
        val country = locale.country.uppercase(Locale.US)
        val lang = locale.language.lowercase(Locale.US)
        return country == "CN" || (lang == "zh" && country.isEmpty())
    }
}
