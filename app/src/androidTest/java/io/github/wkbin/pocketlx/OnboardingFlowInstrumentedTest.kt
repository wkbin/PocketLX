package io.github.wkbin.pocketlx

import android.content.Context
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.github.wkbin.pocketlx.onboarding.OnboardingActivity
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

    private fun scrollViewIntoBounds(activity: OnboardingActivity, target: View) {
        val scroll = activity.findViewById<ScrollView>(R.id.scrollOnboarding) ?: return
        val rect = Rect(0, 0, target.width.coerceAtLeast(1), target.height.coerceAtLeast(1))
        scroll.requestChildRectangleOnScreen(target, rect, true)
    }

    private fun assertViewShown(
        scenario: ActivityScenario<OnboardingActivity>,
        viewId: Int,
        label: String
    ) {
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        var ok = false
        scenario.onActivity { activity ->
            val v = activity.findViewById<View>(viewId)
            if (v != null) {
                scrollViewIntoBounds(activity, v)
                ok = v.visibility == View.VISIBLE && v.isShown
            }
        }
        assertTrue("Expected $label to be displayed", ok)
    }

    private fun clickView(
        scenario: ActivityScenario<OnboardingActivity>,
        viewId: Int,
        label: String
    ) {
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        var clicked = false
        scenario.onActivity { activity ->
            val v = activity.findViewById<View>(viewId)
            if (v != null && v.visibility == View.VISIBLE && v.isShown && v.isEnabled) {
                scrollViewIntoBounds(activity, v)
                v.performClick()
                clicked = true
            }
        }
        assertTrue("Expected $label to be clickable", clicked)
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    }

    private fun assertTextViewContains(
        scenario: ActivityScenario<OnboardingActivity>,
        viewId: Int,
        expectedSubstring: String
    ) {
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        var actual = ""
        scenario.onActivity { activity ->
            val tv = activity.findViewById<TextView>(viewId)
            if (tv != null && tv.isShown) {
                actual = tv.text?.toString().orEmpty()
            }
        }
        assertTrue(
            "Expected view $viewId text to contain '$expectedSubstring', actual='$actual'",
            actual.contains(expectedSubstring)
        )
    }

    private fun findShownTextInHierarchy(view: View, expectedSubstring: String): Boolean {
        if (view.visibility != View.VISIBLE || !view.isShown) return false
        if (view is TextView && view.text?.toString()?.contains(expectedSubstring) == true) {
            return true
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (findShownTextInHierarchy(view.getChildAt(i), expectedSubstring)) {
                    return true
                }
            }
        }
        return false
    }

    private fun assertHierarchyContainsText(
        scenario: ActivityScenario<OnboardingActivity>,
        containerId: Int,
        expectedSubstring: String
    ) {
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        var found = false
        scenario.onActivity { activity ->
            val container = activity.findViewById<View>(containerId)
            if (container != null) {
                scrollViewIntoBounds(activity, container)
                found = findShownTextInHierarchy(container, expectedSubstring)
            }
        }
        assertTrue("Expected container $containerId to display '$expectedSubstring'", found)
    }

    @Test
    fun fiveStepOnboardingAndErrorRecoveryAreReachableWithoutDeadEnds() {
        ActivityScenario.launch(OnboardingActivity::class.java).use { scenario ->
            // Step 1: Readiness Check renders all 5 checks and advances to Step 2
            assertTextViewContains(scenario, R.id.tvStepIndicator, "Step 1 of 5")
            waitForCondition(scenario) { activity ->
                val list = activity.findViewById<LinearLayout>(R.id.llReadinessItems)
                val progress = activity.findViewById<View>(R.id.progressReadiness)
                list.childCount >= 5 && progress.visibility == View.GONE
            }
            assertHierarchyContainsText(scenario, R.id.llReadinessItems, "Device & SoC")
            assertHierarchyContainsText(scenario, R.id.llReadinessItems, "Hardware GPU")
            clickView(scenario, R.id.btnStep1Continue, "btnStep1Continue")

            // Step 2: Mirror & APT selection renders and allows custom URL
            assertTextViewContains(scenario, R.id.tvStepIndicator, "Step 2 of 5")
            assertViewShown(scenario, R.id.rbMirrorGhProxy, "rbMirrorGhProxy")
            assertViewShown(scenario, R.id.rbMirrorGithub, "rbMirrorGithub")
            assertViewShown(scenario, R.id.btnCopyDownloadLink, "btnCopyDownloadLink")
            assertViewShown(scenario, R.id.btnImportLocalStep2, "btnImportLocalStep2")
            clickView(scenario, R.id.rbAptTuna, "rbAptTuna")

            clickView(scenario, R.id.rbMirrorCustom, "rbMirrorCustom")
            var customUrlSet = false
            scenario.onActivity { activity ->
                val et = activity.findViewById<EditText>(R.id.etCustomMirrorUrl)
                if (et != null && et.visibility == View.VISIBLE && et.isShown) {
                    scrollViewIntoBounds(activity, et)
                    et.setText("http://127.0.0.1:1/bad.tar.zst")
                    customUrlSet = et.text?.toString() == "http://127.0.0.1:1/bad.tar.zst"
                }
            }
            assertTrue("Expected etCustomMirrorUrl to be visible and editable", customUrlSet)
            clickView(scenario, R.id.btnStep2Next, "btnStep2Next")

            // Step 3: Trigger unreachable URL -> verify non-dead-end error recovery actions
            assertTextViewContains(scenario, R.id.tvStepIndicator, "Step 3 of 5")
            assertTextViewContains(scenario, R.id.tvInstallSourceInfo, "http://127.0.0.1:1/bad.tar.zst")
            clickView(scenario, R.id.btnStartInstall, "btnStartInstall")

            waitForCondition(scenario, timeoutMs = 10_000L) { activity ->
                activity.findViewById<View>(R.id.cardInstallError).visibility == View.VISIBLE
            }
            assertViewShown(scenario, R.id.btnRetryInstall, "btnRetryInstall")
            assertViewShown(scenario, R.id.btnSwitchMirror, "btnSwitchMirror")
            assertViewShown(scenario, R.id.btnErrorImportLocal, "btnErrorImportLocal")
            assertViewShown(scenario, R.id.btnErrorExportDiag, "btnErrorExportDiag")
            assertViewShown(scenario, R.id.btnErrorUseAlpine, "btnErrorUseAlpine")

            // Skip to Step 4 (Controls Quick-Start Guide)
            clickView(scenario, R.id.btnSkipToAlpine, "btnSkipToAlpine")

            // Step 4: Controls guide renders PointerCapture, Trackpad, DP Alt Mode, Chinese IME
            assertTextViewContains(scenario, R.id.tvStepIndicator, "Step 4 of 5")
            assertHierarchyContainsText(scenario, R.id.step4Container, "PointerCapture")
            assertHierarchyContainsText(scenario, R.id.step4Container, "Virtual Trackpad")
            assertHierarchyContainsText(scenario, R.id.step4Container, "DP Alt Mode External Display")
            assertHierarchyContainsText(scenario, R.id.step4Container, "Chinese IME")
            clickView(scenario, R.id.btnStep4Next, "btnStep4Next")

            // Step 5: Ready to Launch (Ubuntu Desktop + Alpine CLI + Export Diagnostics)
            assertTextViewContains(scenario, R.id.tvStepIndicator, "Step 5 of 5")
            assertViewShown(scenario, R.id.btnLaunchUbuntu, "btnLaunchUbuntu")
            assertViewShown(scenario, R.id.btnLaunchAlpine, "btnLaunchAlpine")
            assertViewShown(scenario, R.id.btnStep5Diagnostics, "btnStep5Diagnostics")
        }
    }
}
