package io.github.wkbin.pocketlx.onboarding

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.wkbin.pocketlx.rootfs.MirrorConfig
import io.github.wkbin.pocketlx.rootfs.MirrorRegion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OnboardingPrefsTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("pocketlx_onboarding_prefs", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun persistsCompletionImageMirrorAptMirrorAndCustomUrl() {
        assertFalse(OnboardingPrefs.isCompleted(ctx))
        assertEquals("", OnboardingPrefs.getCustomMirrorUrl(ctx))

        OnboardingPrefs.setCompleted(ctx, true)
        assertTrue(OnboardingPrefs.isCompleted(ctx))

        OnboardingPrefs.setSelectedImageMirrorId(ctx, MirrorConfig.PRESET_GHFAST.id)
        assertEquals(MirrorConfig.PRESET_GHFAST.id, OnboardingPrefs.getSelectedImageMirrorId(ctx))
        assertEquals(MirrorConfig.PRESET_GHFAST, OnboardingPrefs.resolveImageMirrorPreset(ctx))

        OnboardingPrefs.setSelectedAptMirrorId(ctx, MirrorConfig.APT_TUNA.id)
        assertEquals(MirrorConfig.APT_TUNA.id, OnboardingPrefs.getSelectedAptMirrorId(ctx))
        assertEquals(MirrorConfig.APT_TUNA, OnboardingPrefs.resolveAptMirrorPreset(ctx))

        OnboardingPrefs.setSelectedImageMirrorId(ctx, "custom")
        OnboardingPrefs.setCustomMirrorUrl(ctx, "  https://mirror.example.org/pocketlx/  ")
        assertEquals("https://mirror.example.org/pocketlx/", OnboardingPrefs.getCustomMirrorUrl(ctx))

        val resolvedCustom = OnboardingPrefs.resolveImageMirrorPreset(ctx)
        assertEquals(MirrorRegion.CUSTOM, resolvedCustom.region)
        assertEquals("https://mirror.example.org/pocketlx/", resolvedCustom.baseUrl)
    }

    @Test
    fun clearingCustomMirrorUrlDoesNotSilentlyFallbackToDefaultPreset() {
        OnboardingPrefs.setSelectedImageMirrorId(ctx, "custom")
        OnboardingPrefs.setCustomMirrorUrl(ctx, "https://mirror.example.org/pocketlx/")
        assertEquals("https://mirror.example.org/pocketlx/", OnboardingPrefs.getCustomMirrorUrl(ctx))

        // Clearing with empty/blank string removes stored custom URL and keeps custom preset empty
        OnboardingPrefs.setCustomMirrorUrl(ctx, "   ")
        assertEquals("", OnboardingPrefs.getCustomMirrorUrl(ctx))

        val resolved = OnboardingPrefs.resolveImageMirrorPreset(ctx)
        assertEquals("custom", resolved.id)
        assertEquals(MirrorRegion.CUSTOM, resolved.region)
        assertEquals("", resolved.baseUrl)

        assertFalse(OnboardingPrefs.isValidMirrorUrl(""))
        assertFalse(OnboardingPrefs.isValidMirrorUrl("ftp://invalid.example.com/a.tar.zst"))
        assertTrue(OnboardingPrefs.isValidMirrorUrl("https://mirror.example.org/a.tar.zst"))
    }
}
