package io.github.wkbin.pocketlx

import android.content.Context
import android.content.Intent
import android.os.Environment
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.navigationrail.NavigationRailView
import io.github.wkbin.pocketlx.apps.AppCenterActivity
import io.github.wkbin.pocketlx.container.ContainerDetailActivity
import io.github.wkbin.pocketlx.container.ContainerDistro
import io.github.wkbin.pocketlx.container.ContainerStore
import io.github.wkbin.pocketlx.container.CreateContainerActivity
import io.github.wkbin.pocketlx.container.LinuxContainer
import io.github.wkbin.pocketlx.devserver.DevServerActivity
import io.github.wkbin.pocketlx.onboarding.OnboardingActivity
import io.github.wkbin.pocketlx.rootfs.DesktopEnvironment
import io.github.wkbin.pocketlx.settings.PocketLxSettings
import io.github.wkbin.pocketlx.settings.SettingsActivity
import io.github.wkbin.pocketlx.ui.AdaptiveLayout
import io.github.wkbin.pocketlx.ui.AdaptiveScreenMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowEnvironment

@Implements(Environment::class)
class SafeEnvironmentShadow : ShadowEnvironment() {
    companion object {
        @Implementation
        @JvmStatic
        fun isExternalStorageManager(): Boolean = false
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [SafeEnvironmentShadow::class])
class AdaptiveLayoutTest {

    private lateinit var ctx: Context
    private val testContainerId = "ub-test01"

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        PocketLxSettings.setAutoCheckUpdatesEnabled(ctx, false)
        PocketLxSettings.setAutoStartLastContainerEnabled(ctx, false)
        seedTestContainer()
    }

    private fun seedTestContainer(): LinuxContainer {
        val store = ContainerStore(ctx)
        val container = LinuxContainer(
            id = testContainerId,
            name = "Ubuntu Tablet Test",
            distro = ContainerDistro.UBUNTU,
            osVersion = "24.04 LTS",
            desktop = DesktopEnvironment.KDE
        )
        store.saveContainer(container)
        store.rootfsDir(container.id).mkdirs()
        return container
    }

    @Test
    fun classifyAndGridSizingRulesMatchPhoneAndTabletBreakpoints() {
        // Phone portrait
        assertEquals(AdaptiveScreenMode.COMPACT, AdaptiveLayout.classify(411, 411))
        assertEquals(1, AdaptiveLayout.containerGridSpanCount(411, 411))
        assertEquals(1, AdaptiveLayout.appCenterGridColumns(411, 411))

        // Phone landscape: MUST remain COMPACT
        assertEquals(AdaptiveScreenMode.COMPACT, AdaptiveLayout.classify(411, 915))
        assertEquals(1, AdaptiveLayout.containerGridSpanCount(411, 915))
        assertEquals(1, AdaptiveLayout.appCenterGridColumns(411, 915))

        // Tablet split-screen narrowed below 600dp
        assertEquals(AdaptiveScreenMode.COMPACT, AdaptiveLayout.classify(800, 380))
        assertEquals(1, AdaptiveLayout.containerGridSpanCount(800, 380))
        assertEquals(1, AdaptiveLayout.appCenterGridColumns(800, 380))

        // 7" tablet portrait
        assertEquals(AdaptiveScreenMode.TABLET_MEDIUM, AdaptiveLayout.classify(600, 600))
        assertEquals(1, AdaptiveLayout.containerGridSpanCount(600, 600))
        assertEquals(2, AdaptiveLayout.appCenterGridColumns(600, 600))

        // 10" tablet portrait
        assertEquals(AdaptiveScreenMode.TABLET_MEDIUM, AdaptiveLayout.classify(800, 800))
        assertEquals(2, AdaptiveLayout.containerGridSpanCount(800, 800))
        assertEquals(2, AdaptiveLayout.appCenterGridColumns(800, 800))

        // 10" tablet landscape
        assertEquals(AdaptiveScreenMode.TABLET_EXPANDED, AdaptiveLayout.classify(600, 960))
        assertEquals(2, AdaptiveLayout.containerGridSpanCount(600, 960))
        assertEquals(2, AdaptiveLayout.appCenterGridColumns(600, 960))

        // 12" tablet landscape
        assertEquals(AdaptiveScreenMode.TABLET_EXPANDED, AdaptiveLayout.classify(800, 1280))
        assertEquals(3, AdaptiveLayout.containerGridSpanCount(800, 1280))
        assertEquals(3, AdaptiveLayout.appCenterGridColumns(800, 1280))
    }

    @Test
    @Config(qualifiers = "sw411dp-w411dp-h915dp")
    fun mainActivityKeepsPhoneLayoutInPortrait() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()

        assertEquals(View.VISIBLE, activity.findViewById<BottomNavigationView>(R.id.bottomNavHub).visibility)
        assertEquals(View.GONE, activity.findViewById<NavigationRailView>(R.id.navRailHub).visibility)
        val rv = activity.findViewById<RecyclerView>(R.id.rvContainers)
        assertTrue(rv.layoutManager is LinearLayoutManager)
        assertFalse(rv.layoutManager is GridLayoutManager)
        assertEquals(
            LinearLayout.VERTICAL,
            activity.findViewById<LinearLayout>(R.id.settingsColumnsContainer).orientation
        )
        controller.pause().stop().destroy()
    }

    @Test
    @Config(qualifiers = "sw411dp-w915dp-h411dp")
    fun mainActivityKeepsPhoneLayoutInLandscape() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()

        assertEquals(View.VISIBLE, activity.findViewById<BottomNavigationView>(R.id.bottomNavHub).visibility)
        assertEquals(View.GONE, activity.findViewById<NavigationRailView>(R.id.navRailHub).visibility)
        val rv = activity.findViewById<RecyclerView>(R.id.rvContainers)
        assertTrue(rv.layoutManager is LinearLayoutManager)
        assertFalse(rv.layoutManager is GridLayoutManager)
        assertEquals(
            LinearLayout.VERTICAL,
            activity.findViewById<LinearLayout>(R.id.settingsColumnsContainer).orientation
        )
        controller.pause().stop().destroy()
    }

    @Test
    @Config(qualifiers = "sw800dp-w1280dp-h800dp")
    fun mainActivityUsesNavRailGridAndTwoColumnSettingsOnTablet() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()

        assertEquals(View.GONE, activity.findViewById<BottomNavigationView>(R.id.bottomNavHub).visibility)
        val navRail = activity.findViewById<NavigationRailView>(R.id.navRailHub)
        assertEquals(View.VISIBLE, navRail.visibility)
        val rv = activity.findViewById<RecyclerView>(R.id.rvContainers)
        assertTrue(rv.layoutManager is GridLayoutManager)
        assertEquals(3, (rv.layoutManager as GridLayoutManager).spanCount)
        assertEquals(
            LinearLayout.HORIZONTAL,
            activity.findViewById<LinearLayout>(R.id.settingsColumnsContainer).orientation
        )

        // Switching tabs via NavigationRail toggles content views
        navRail.selectedItemId = R.id.nav_settings
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.tabSettings).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.tabContainers).visibility)
        controller.pause().stop().destroy()
    }

    @Test
    @Config(qualifiers = "sw411dp-w411dp-h915dp")
    fun containerDetailUsesSinglePaneNavigationOnPhone() {
        val intent = Intent(ctx, ContainerDetailActivity::class.java)
            .putExtra(ContainerDetailActivity.EXTRA_CONTAINER_ID, testContainerId)
        val controller = Robolectric.buildActivity(ContainerDetailActivity::class.java, intent).setup()
        val activity = controller.get()

        assertEquals(
            LinearLayout.VERTICAL,
            activity.findViewById<LinearLayout>(R.id.detailPanesContainer).orientation
        )
        assertEquals(View.VISIBLE, activity.findViewById<ScrollView>(R.id.scrollViewDetail).visibility)
        assertEquals(View.GONE, activity.findViewById<ScrollView>(R.id.scrollViewSubpage).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.detailPaneDivider).visibility)

        activity.findViewById<View>(R.id.rowDetailGroupDisplay).performClick()
        assertEquals(View.GONE, activity.findViewById<ScrollView>(R.id.scrollViewDetail).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<ScrollView>(R.id.scrollViewSubpage).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.subGroupDisplay).visibility)
        controller.pause().stop().destroy()
    }

    @Test
    @Config(qualifiers = "sw800dp-w1280dp-h800dp")
    fun containerDetailUsesTwoPaneMasterDetailOnExpandedTablet() {
        val intent = Intent(ctx, ContainerDetailActivity::class.java)
            .putExtra(ContainerDetailActivity.EXTRA_CONTAINER_ID, testContainerId)
        val controller = Robolectric.buildActivity(ContainerDetailActivity::class.java, intent).setup()
        val activity = controller.get()

        assertEquals(
            LinearLayout.HORIZONTAL,
            activity.findViewById<LinearLayout>(R.id.detailPanesContainer).orientation
        )
        assertEquals(View.VISIBLE, activity.findViewById<ScrollView>(R.id.scrollViewDetail).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<ScrollView>(R.id.scrollViewSubpage).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.detailPaneDivider).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.subGroupDisplay).visibility)

        activity.findViewById<View>(R.id.rowDetailGroupSystem).performClick()
        assertEquals(View.VISIBLE, activity.findViewById<ScrollView>(R.id.scrollViewDetail).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.subGroupSystem).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.subGroupDisplay).visibility)
        controller.pause().stop().destroy()
    }

    @Test
    @Config(qualifiers = "sw411dp-w411dp-h915dp")
    fun devServerAndSettingsUseSingleColumnOnPhone() {
        val devIntent = Intent(ctx, DevServerActivity::class.java)
            .putExtra(DevServerActivity.EXTRA_CONTAINER_ID, testContainerId)
        val devCtrl = Robolectric.buildActivity(DevServerActivity::class.java, devIntent).create().start().resume()
        assertEquals(
            LinearLayout.VERTICAL,
            devCtrl.get().findViewById<LinearLayout>(R.id.devServerColumnsContainer).orientation
        )
        devCtrl.pause().stop().destroy()

        val settingsCtrl = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        assertEquals(
            LinearLayout.VERTICAL,
            settingsCtrl.get().findViewById<LinearLayout>(R.id.settingsColumnsContainer).orientation
        )
        settingsCtrl.pause().stop().destroy()
    }

    @Test
    @Config(qualifiers = "sw800dp-w1280dp-h800dp")
    fun devServerAndSettingsUseTwoColumnsOnExpandedTablet() {
        val devIntent = Intent(ctx, DevServerActivity::class.java)
            .putExtra(DevServerActivity.EXTRA_CONTAINER_ID, testContainerId)
        val devCtrl = Robolectric.buildActivity(DevServerActivity::class.java, devIntent).create().start().resume()
        assertEquals(
            LinearLayout.HORIZONTAL,
            devCtrl.get().findViewById<LinearLayout>(R.id.devServerColumnsContainer).orientation
        )
        devCtrl.pause().stop().destroy()

        val settingsCtrl = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        assertEquals(
            LinearLayout.HORIZONTAL,
            settingsCtrl.get().findViewById<LinearLayout>(R.id.settingsColumnsContainer).orientation
        )
        settingsCtrl.pause().stop().destroy()
    }

    @Test
    @Config(qualifiers = "sw411dp-w411dp-h915dp")
    fun appCenterUsesSingleColumnRowsOnPhone() {
        val intent = Intent(ctx, AppCenterActivity::class.java)
            .putExtra(AppCenterActivity.EXTRA_CONTAINER_ID, testContainerId)
        val ctrl = Robolectric.buildActivity(AppCenterActivity::class.java, intent).setup()
        val list = ctrl.get().findViewById<LinearLayout>(R.id.layoutAppCatalogList)
        assertTrue(list.childCount > 0)
        val firstRow = list.getChildAt(0) as LinearLayout
        assertEquals(LinearLayout.VERTICAL, firstRow.orientation)
        ctrl.pause().stop().destroy()
    }

    @Test
    @Config(qualifiers = "sw800dp-w1280dp-h800dp")
    fun appCenterUsesHorizontalGridRowsOnTablet() {
        val intent = Intent(ctx, AppCenterActivity::class.java)
            .putExtra(AppCenterActivity.EXTRA_CONTAINER_ID, testContainerId)
        val ctrl = Robolectric.buildActivity(AppCenterActivity::class.java, intent).setup()
        val list = ctrl.get().findViewById<LinearLayout>(R.id.layoutAppCatalogList)
        assertTrue(list.childCount > 0)
        val firstRow = list.getChildAt(0) as LinearLayout
        assertEquals(LinearLayout.HORIZONTAL, firstRow.orientation)
        assertEquals(3, firstRow.childCount)
        ctrl.pause().stop().destroy()
    }

    @Test
    @Config(qualifiers = "sw411dp-w411dp-h915dp")
    fun wizardAndOnboardingKeepPhonePaddingOnPhone() {
        val wizardIntent = Intent(ctx, CreateContainerActivity::class.java)
            .putExtra(CreateContainerActivity.EXTRA_PERMISSIONS_ONLY, true)
        val wizardCtrl = Robolectric.buildActivity(CreateContainerActivity::class.java, wizardIntent).setup()
        val wizardContent = wizardCtrl.get().findViewById<LinearLayout>(R.id.wizardScrollContent)
        assertEquals(AdaptiveLayout.dpToPx(wizardContent, 20), wizardContent.paddingLeft)
        wizardCtrl.pause().stop().destroy()

        val onbCtrl = Robolectric.buildActivity(OnboardingActivity::class.java).setup()
        val onbContent = onbCtrl.get().findViewById<View>(R.id.onboardingContentFrame)
        assertEquals(AdaptiveLayout.dpToPx(onbContent, 18), onbContent.paddingLeft)
        onbCtrl.pause().stop().destroy()
    }

    @Test
    @Config(qualifiers = "sw800dp-w1280dp-h800dp")
    fun wizardAndOnboardingCenterContentOnTablet() {
        val wizardIntent = Intent(ctx, CreateContainerActivity::class.java)
            .putExtra(CreateContainerActivity.EXTRA_PERMISSIONS_ONLY, true)
        val wizardCtrl = Robolectric.buildActivity(CreateContainerActivity::class.java, wizardIntent).setup()
        val wizardContent = wizardCtrl.get().findViewById<LinearLayout>(R.id.wizardScrollContent)
        assertTrue(
            "Expected centered tablet padding > phone 20dp, got ${wizardContent.paddingLeft}",
            wizardContent.paddingLeft > AdaptiveLayout.dpToPx(wizardContent, 20)
        )
        wizardCtrl.pause().stop().destroy()

        val onbCtrl = Robolectric.buildActivity(OnboardingActivity::class.java).setup()
        val onbContent = onbCtrl.get().findViewById<View>(R.id.onboardingContentFrame)
        assertTrue(
            "Expected centered tablet padding > phone 18dp, got ${onbContent.paddingLeft}",
            onbContent.paddingLeft > AdaptiveLayout.dpToPx(onbContent, 18)
        )
        onbCtrl.pause().stop().destroy()
    }
}
