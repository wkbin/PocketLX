package io.github.wkbin.pocketlx

import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.github.wkbin.pocketlx.onboarding.OnboardingPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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

    private fun assertViewShown(scenario: ActivityScenario<MainActivity>, viewId: Int, label: String) {
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        var shown = false
        scenario.onActivity { activity ->
            val view = activity.findViewById<View>(viewId)
            shown = view != null && view.visibility == View.VISIBLE && view.isShown
        }
        assertTrue("Expected $label to be visible/shown", shown)
    }

    @Test
    fun skipOnboardingExtraKeepsMainActivityActiveWithoutRedirect() {
        bringAppToForeground()
        val intent = Intent(ctx, MainActivity::class.java).apply {
            putExtra("skip_onboarding", true)
        }
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            var isDesktopFullscreen = false
            scenario.onActivity { activity ->
                val desktop = activity.findViewById<View>(R.id.panelDesktop)
                isDesktopFullscreen = desktop != null && desktop.visibility == View.VISIBLE && desktop.isShown
            }
            if (isDesktopFullscreen) {
                // Ubuntu is installed: desktop opens in pure fullscreen mode (toolbar intentionally hidden)
                assertViewShown(scenario, R.id.surfaceDesktop, "surfaceDesktop")
                assertViewShown(scenario, R.id.trackpadOverlay, "trackpadOverlay")
            } else {
                assertViewShown(scenario, R.id.btnSelfTest, "btnSelfTest")
                assertViewShown(scenario, R.id.btnTabTerminal, "btnTabTerminal")
                assertViewShown(scenario, R.id.btnTabDesktop, "btnTabDesktop")

                scenario.onActivity { activity ->
                    val tabTerminal = activity.findViewById<View>(R.id.btnTabTerminal)
                    assertTrue("btnTabTerminal must be clickable", tabTerminal.isEnabled)
                    tabTerminal.performClick()
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()

                var etCommandOk = false
                scenario.onActivity { activity ->
                    val et = activity.findViewById<EditText>(R.id.etCommand)
                    etCommandOk = et != null && et.visibility == View.VISIBLE && et.isShown
                }
                assertTrue("Expected etCommand to be visible after clicking Terminal tab", etCommandOk)
            }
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
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            assertViewShown(scenario, R.id.btnSelfTest, "btnSelfTest")
            assertViewShown(scenario, R.id.tvOutput, "tvOutput")

            var outputText = ""
            scenario.onActivity { activity ->
                outputText = activity.findViewById<TextView>(R.id.tvOutput).text?.toString().orEmpty()
            }
            assertTrue("Expected tvOutput to be populated", outputText.isNotBlank())
        }
    }
}
