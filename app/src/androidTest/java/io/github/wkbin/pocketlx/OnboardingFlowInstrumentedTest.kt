package io.github.wkbin.pocketlx

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.github.wkbin.pocketlx.onboarding.OnboardingActivity
import org.hamcrest.Matchers.containsString
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OnboardingFlowInstrumentedTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = InstrumentationRegistry.getInstrumentation().targetContext
        ctx.getSharedPreferences("pocketlx_onboarding_prefs", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        bringAppToForeground()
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

    @After
    fun tearDown() {
        ctx.getSharedPreferences("pocketlx_onboarding_prefs", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    private fun waitForCondition(
        scenario: ActivityScenario<OnboardingActivity>,
        timeoutMs: Long = 8_000L,
        predicate: (OnboardingActivity) -> Boolean
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var satisfied = false
        while (System.currentTimeMillis() < deadline) {
            scenario.onActivity { activity ->
                satisfied = predicate(activity)
            }
            if (satisfied) return
            Thread.sleep(100)
        }
        assertTrue("Timed out waiting for onboarding UI condition", satisfied)
    }

    @Test
    fun fiveStepOnboardingAndErrorRecoveryAreReachableWithoutDeadEnds() {
        ActivityScenario.launch(OnboardingActivity::class.java).use { scenario ->
            // Step 1: Readiness Check renders all 5 checks and advances to Step 2
            onView(withId(R.id.tvStepIndicator)).check(matches(withText(containsString("Step 1 of 5"))))
            waitForCondition(scenario) { activity ->
                val list = activity.findViewById<LinearLayout>(R.id.llReadinessItems)
                val progress = activity.findViewById<View>(R.id.progressReadiness)
                list.childCount >= 5 && progress.visibility == View.GONE
            }
            onView(withText(containsString("Device & SoC"))).check(matches(isDisplayed()))
            onView(withText(containsString("Hardware GPU"))).check(matches(isDisplayed()))
            onView(withId(R.id.btnStep1Continue)).perform(scrollTo(), click())

            // Step 2: Mirror & APT selection renders and allows custom URL
            onView(withId(R.id.tvStepIndicator)).check(matches(withText(containsString("Step 2 of 5"))))
            onView(withId(R.id.rbMirrorGhProxy)).perform(scrollTo()).check(matches(isDisplayed()))
            onView(withId(R.id.rbMirrorGithub)).perform(scrollTo()).check(matches(isDisplayed()))
            onView(withId(R.id.btnCopyDownloadLink)).perform(scrollTo()).check(matches(isDisplayed()))
            onView(withId(R.id.btnImportLocalStep2)).perform(scrollTo()).check(matches(isDisplayed()))
            onView(withId(R.id.rbAptTuna)).perform(scrollTo(), click())

            onView(withId(R.id.rbMirrorCustom)).perform(scrollTo(), click())
            onView(withId(R.id.etCustomMirrorUrl))
                .perform(scrollTo(), replaceText("http://127.0.0.1:1/bad.tar.zst"), closeSoftKeyboard())
            onView(withId(R.id.btnStep2Next)).perform(scrollTo(), click())

            // Step 3: Trigger unreachable URL -> verify non-dead-end error recovery actions
            onView(withId(R.id.tvStepIndicator)).check(matches(withText(containsString("Step 3 of 5"))))
            onView(withId(R.id.tvInstallSourceInfo))
                .check(matches(withText(containsString("http://127.0.0.1:1/bad.tar.zst"))))
            onView(withId(R.id.btnStartInstall)).perform(scrollTo(), click())

            waitForCondition(scenario, timeoutMs = 10_000L) { activity ->
                activity.findViewById<View>(R.id.cardInstallError).visibility == View.VISIBLE
            }
            onView(withId(R.id.btnRetryInstall)).perform(scrollTo()).check(matches(isDisplayed()))
            onView(withId(R.id.btnSwitchMirror)).perform(scrollTo()).check(matches(isDisplayed()))
            onView(withId(R.id.btnErrorImportLocal)).perform(scrollTo()).check(matches(isDisplayed()))
            onView(withId(R.id.btnErrorExportDiag)).perform(scrollTo()).check(matches(isDisplayed()))
            onView(withId(R.id.btnErrorUseAlpine)).perform(scrollTo()).check(matches(isDisplayed()))

            // Skip to Step 4 (Controls Quick-Start Guide)
            onView(withId(R.id.btnSkipToAlpine)).perform(scrollTo(), click())

            // Step 4: Controls guide renders PointerCapture, Trackpad, DP Alt Mode, Chinese IME
            onView(withId(R.id.tvStepIndicator)).check(matches(withText(containsString("Step 4 of 5"))))
            onView(withText(containsString("PointerCapture"))).perform(scrollTo()).check(matches(isDisplayed()))
            onView(withText(containsString("Virtual Trackpad"))).perform(scrollTo()).check(matches(isDisplayed()))
            onView(withText(containsString("DP Alt Mode External Display"))).perform(scrollTo()).check(matches(isDisplayed()))
            onView(withText(containsString("Chinese IME"))).perform(scrollTo()).check(matches(isDisplayed()))
            onView(withId(R.id.btnStep4Next)).perform(scrollTo(), click())

            // Step 5: Ready to Launch (Ubuntu Desktop + Alpine CLI + Export Diagnostics)
            onView(withId(R.id.tvStepIndicator)).check(matches(withText(containsString("Step 5 of 5"))))
            onView(withId(R.id.btnLaunchUbuntu)).perform(scrollTo()).check(matches(isDisplayed()))
            onView(withId(R.id.btnLaunchAlpine)).perform(scrollTo()).check(matches(isDisplayed()))
            onView(withId(R.id.btnStep5Diagnostics)).perform(scrollTo()).check(matches(isDisplayed()))
        }
    }
}
