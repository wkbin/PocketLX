package io.github.wkbin.pocketlx

import android.content.Context
import android.content.Intent
import android.view.View
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.navigationrail.NavigationRailView
import io.github.wkbin.pocketlx.onboarding.OnboardingPrefs
import io.github.wkbin.pocketlx.ui.AdaptiveLayout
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
            "am start -W -n io.github.wkbin.pocketlx/.MainActivity --ez ${MainActivity.EXTRA_SKIP_AUTO_START} true"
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
    fun hubStaysActiveAndSwitchesTabsWithoutOnboardingRedirect() {
        bringAppToForeground()
        val intent = Intent(ctx, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_SKIP_AUTO_START, true)
        }
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            assertViewShown(scenario, R.id.tabContainers, "tabContainers")
            assertViewShown(scenario, R.id.fabCreateContainer, "fabCreateContainer")

            scenario.onActivity { activity ->
                val isTablet = AdaptiveLayout.classify(activity).isTablet
                val bottomNav = activity.findViewById<BottomNavigationView>(R.id.bottomNavHub)
                val navRail = activity.findViewById<NavigationRailView>(R.id.navRailHub)
                if (isTablet) {
                    assertEquals(View.VISIBLE, navRail.visibility)
                    assertEquals(View.GONE, bottomNav.visibility)
                    navRail.selectedItemId = R.id.nav_settings
                } else {
                    assertEquals(View.VISIBLE, bottomNav.visibility)
                    assertEquals(View.GONE, navRail.visibility)
                    bottomNav.selectedItemId = R.id.nav_settings
                }
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()

            assertViewShown(scenario, R.id.tabSettings, "tabSettings")
            scenario.onActivity { activity ->
                assertEquals(View.GONE, activity.findViewById<View>(R.id.tabContainers).visibility)
            }
        }
    }

    @Test
    fun openSettingsTabExtraNavigatesDirectlyToGlobalSettings() {
        bringAppToForeground()
        val intent = Intent(ctx, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_SKIP_AUTO_START, true)
            putExtra(MainActivity.EXTRA_OPEN_TAB, MainActivity.TAB_SETTINGS)
        }
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            assertViewShown(scenario, R.id.tabSettings, "tabSettings")
            assertViewShown(scenario, R.id.rowGlobalDiagnostics, "rowGlobalDiagnostics")
            scenario.onActivity { activity ->
                assertEquals(View.GONE, activity.findViewById<View>(R.id.tabContainers).visibility)
            }
        }
    }
}
