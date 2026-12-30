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

    private fun assertVisibleWithinViewport(
        scenario: ActivityScenario<OnboardingActivity>,
        viewId: Int,
        label: String
    ) {
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        var detail = ""
        var ok = false
        scenario.onActivity { activity ->
            val v = activity.findViewById<View>(viewId)
            val scroll = activity.findViewById<ScrollView>(R.id.scrollOnboarding)
            if (v == null) {
                detail = "view not found"
            } else if (v.visibility != View.VISIBLE || !v.isShown) {
                detail = "visibility=${v.visibility}, isShown=${v.isShown}"
            } else if (scroll == null) {
                ok = true
            } else {
                val targetLoc = IntArray(2)
                val scrollLoc = IntArray(2)
                v.getLocationOnScreen(targetLoc)
                scroll.getLocationOnScreen(scrollLoc)
                val targetBottom = targetLoc[1] + v.height
                val scrollBottom = scrollLoc[1] + scroll.height
                val isHeaderView = targetLoc[1] < scrollLoc[1]
                ok = isHeaderView || (scroll.scrollY == 0 && targetBottom <= scrollBottom)
                detail = "scrollY=${scroll.scrollY}, targetTop=${targetLoc[1]}, targetBottom=$targetBottom, scrollTop=${scrollLoc[1]}, scrollBottom=$scrollBottom"
            }
        }
        assertTrue("Expected $label to fit within initial viewport without scrolling ($detail)", ok)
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
    fun threeStepChineseUbuntuOnboardingAndErrorRecoveryWork() {
        ActivityScenario.launch(OnboardingActivity::class.java).use { scenario ->
            // Step 1: Readiness Check (streamlined hero + single-row summary + collapsible details)
            assertTextViewContains(scenario, R.id.tvStepIndicator, "第 1 / 3 步")
            waitForCondition(scenario) { activity ->
                val list = activity.findViewById<LinearLayout>(R.id.llReadinessItems)
                val progress = activity.findViewById<View>(R.id.progressReadiness)
                list.childCount >= 5 && progress.visibility == View.GONE
            }
            assertVisibleWithinViewport(scenario, R.id.btnStep1Continue, "btnStep1Continue")
            // Ensure details list is expanded (it auto-collapses when all checks pass)
            scenario.onActivity { activity ->
                val list = activity.findViewById<View>(R.id.llReadinessItems)
                if (list.visibility != View.VISIBLE) {
                    activity.findViewById<View>(R.id.btnToggleReadinessDetails).performClick()
                }
            }
            assertHierarchyContainsText(scenario, R.id.llReadinessItems, "设备与芯片")
            assertHierarchyContainsText(scenario, R.id.llReadinessItems, "硬件图形加速")
            clickView(scenario, R.id.btnStep1Continue, "btnStep1Continue")

            // If Ubuntu is already installed on the device, Step 1 jumps to Step 3; navigate back to Step 2
            var jumpedToStep3 = false
            scenario.onActivity { activity ->
                val ind = activity.findViewById<TextView>(R.id.tvStepIndicator).text?.toString().orEmpty()
                jumpedToStep3 = ind.contains("第 3 / 3 步")
            }
            if (jumpedToStep3) {
                clickView(scenario, R.id.btnStep5Back, "btnStep5Back")
            }

            // Step 2: Install screen with dual desktop selector & collapsible Mirror/Offline drawer
            assertTextViewContains(scenario, R.id.tvStepIndicator, "第 2 / 3 步")
            assertVisibleWithinViewport(scenario, R.id.cardDesktopXfce, "cardDesktopXfce")
            assertVisibleWithinViewport(scenario, R.id.cardDesktopKde, "cardDesktopKde")
            assertVisibleWithinViewport(scenario, R.id.btnStartInstall, "btnStartInstall")
            assertVisibleWithinViewport(scenario, R.id.btnStep3Next, "btnStep3Next")
            clickView(scenario, R.id.cardDesktopKde, "cardDesktopKde")
            assertTextViewContains(scenario, R.id.btnStartInstall, "KDE Plasma")
            clickView(scenario, R.id.cardDesktopXfce, "cardDesktopXfce")
            assertTextViewContains(scenario, R.id.btnStartInstall, "XFCE")
            clickView(scenario, R.id.btnToggleMirrorOptions, "btnToggleMirrorOptions")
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
            clickView(scenario, R.id.btnStartInstall, "btnStartInstall")

            // Verify non-dead-end Chinese error recovery options
            waitForCondition(scenario, timeoutMs = 10_000L) { activity ->
                activity.findViewById<View>(R.id.cardInstallError).visibility == View.VISIBLE
            }
            assertViewShown(scenario, R.id.btnRetryInstall, "btnRetryInstall")
            assertViewShown(scenario, R.id.btnSwitchMirror, "btnSwitchMirror")
            assertViewShown(scenario, R.id.btnErrorImportLocal, "btnErrorImportLocal")
            assertViewShown(scenario, R.id.btnErrorExportDiag, "btnErrorExportDiag")
            assertViewShown(scenario, R.id.btnErrorUseAlpine, "btnErrorUseAlpine")

            // Navigate to Step 3 (minimal Ready to Launch) via error recovery fallback
            clickView(scenario, R.id.btnErrorUseAlpine, "btnErrorUseAlpine")
            assertTextViewContains(scenario, R.id.tvStepIndicator, "第 3 / 3 步")
            assertTextViewContains(scenario, R.id.tvStep5Summary, "桌面：")
            assertTextViewContains(scenario, R.id.tvStep5Summary, "图形：")
            assertVisibleWithinViewport(scenario, R.id.btnLaunchUbuntu, "btnLaunchUbuntu")
            assertVisibleWithinViewport(scenario, R.id.btnHeaderDiagnostics, "btnHeaderDiagnostics")
            val ubuntuInstalled = RootfsManager(ctx).isUbuntuInstalled()
            if (ubuntuInstalled) {
                var alpineHidden = false
                scenario.onActivity { activity ->
                    alpineHidden = activity.findViewById<View>(R.id.btnLaunchAlpine).visibility == View.GONE
                }
                assertTrue("Expected btnLaunchAlpine to be hidden when Ubuntu desktop is installed", alpineHidden)
            } else {
                assertVisibleWithinViewport(scenario, R.id.btnLaunchAlpine, "btnLaunchAlpine")
            }
        }
    }
}
