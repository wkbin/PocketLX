package io.github.wkbin.pocketlx

import android.content.Context
import android.content.Intent
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.github.wkbin.pocketlx.onboarding.OnboardingPrefs
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainActivityM1GuardInstrumentedTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = InstrumentationRegistry.getInstrumentation().targetContext
        OnboardingPrefs.setCompleted(ctx, false)
    }

    private fun bringAppToForeground() {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        device.wakeUp()
        device.executeShellCommand("wm dismiss-keyguard")
        device.executeShellCommand(
            "am start -W -n io.github.wkbin.pocketlx/.MainActivity --ez skip_onboarding true"
        )
        device.waitForIdle(2_000L)
    }

    @Test
    fun skipOnboardingExtraKeepsMainActivityActiveWithoutRedirect() {
        bringAppToForeground()
        val intent = Intent(ctx, MainActivity::class.java).apply {
            putExtra("skip_onboarding", true)
        }
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            onView(withId(R.id.btnSelfTest)).check(matches(isDisplayed()))
            onView(withId(R.id.btnTabTerminal)).check(matches(isDisplayed()))
            onView(withId(R.id.btnTabDesktop)).check(matches(isDisplayed()))
            onView(withId(R.id.btnTabTerminal)).perform(click())
            onView(withId(R.id.etCommand)).check(matches(isDisplayed()))
        }
    }

    @Test
    fun m1AutoBootstrapAndSelfTestExtrasBypassOnboardingRedirect() {
        bringAppToForeground()
        val intent = Intent(ctx, MainActivity::class.java).apply {
            putExtra("auto_bootstrap", true)
            putExtra("run_selftest", true)
        }
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            onView(withId(R.id.btnSelfTest)).check(matches(isDisplayed()))
            onView(withId(R.id.tvOutput)).check(matches(isDisplayed()))
        }
    }
}
