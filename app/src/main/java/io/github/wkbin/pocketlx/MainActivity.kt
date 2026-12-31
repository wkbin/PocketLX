package io.github.wkbin.pocketlx

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.navigationrail.NavigationRailView
import io.github.wkbin.pocketlx.ui.AdaptiveLayout
import io.github.wkbin.pocketlx.ui.WavyLinearProgressView
import io.github.wkbin.pocketlx.container.ContainerAdapter
import io.github.wkbin.pocketlx.container.ContainerDetailActivity
import io.github.wkbin.pocketlx.container.ContainerRuntimeManager
import io.github.wkbin.pocketlx.container.ContainerStore
import io.github.wkbin.pocketlx.container.CreateContainerActivity
import io.github.wkbin.pocketlx.container.LinuxContainer
import io.github.wkbin.pocketlx.desktop.DesktopActivity
import io.github.wkbin.pocketlx.onboarding.DiagnosticsExporter
import io.github.wkbin.pocketlx.onboarding.OnboardingPrefs
import io.github.wkbin.pocketlx.onboarding.ReadinessChecker
import io.github.wkbin.pocketlx.root.RootEngineManager
import io.github.wkbin.pocketlx.rootfs.GuestArch
import io.github.wkbin.pocketlx.rootfs.MirrorConfig
import io.github.wkbin.pocketlx.extdisplay.ExternalDisplayMode
import io.github.wkbin.pocketlx.settings.AppLanguage
import io.github.wkbin.pocketlx.settings.CapsLockRemap
import io.github.wkbin.pocketlx.settings.ContainerEngine
import io.github.wkbin.pocketlx.settings.DesktopMenuTrigger
import io.github.wkbin.pocketlx.settings.PocketLxSettings
import io.github.wkbin.pocketlx.shell.ContainerShellActivity
import io.github.wkbin.pocketlx.update.AppUpdateChecker
import io.github.wkbin.pocketlx.update.AppUpdater
import io.github.wkbin.pocketlx.update.ReleaseInfo
import io.github.wkbin.pocketlx.update.UpdateCheckResult
import java.io.File
import java.io.InterruptedIOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "PocketLX"
        const val EXTRA_SKIP_AUTO_START = "extra_skip_auto_start"
        const val EXTRA_OPEN_TAB = "extra_open_tab"
        const val TAB_CONTAINERS = "containers"
        const val TAB_SETTINGS = "settings"
        const val QQ_GROUP_NUMBER = "338110558"
        const val ACTION_LAUNCH_SHORTCUT = "io.github.wkbin.pocketlx.ACTION_LAUNCH_SHORTCUT"
        const val EXTRA_CONTAINER_ID = "extra_container_id"
        const val EXTRA_AUTO_LAUNCH_EXEC = "extra_auto_launch_exec"
        const val EXTRA_AUTO_LAUNCH_LABEL = "extra_auto_launch_label"
        const val EXTRA_TERMINAL_APP = "extra_terminal_app"

        @Volatile
        private var hasAutoStartedInProcess = false

        @Volatile
        private var hasCheckedUpdateInProcess = false
    }

    private lateinit var containerStore: ContainerStore
    private lateinit var adapter: ContainerAdapter
    private val executor = Executors.newSingleThreadExecutor()

    private lateinit var hubRoot: LinearLayout
    private lateinit var tabContainers: FrameLayout
    private lateinit var containersHeader: LinearLayout
    private lateinit var tvContainersSubtitle: TextView
    private lateinit var rvContainers: RecyclerView
    private lateinit var layoutContainersEmpty: LinearLayout
    private lateinit var btnEmptyCreate: MaterialButton
    private lateinit var fabCreateContainer: ExtendedFloatingActionButton

    private lateinit var tabSettings: LinearLayout
    private lateinit var settingsHeader: LinearLayout
    private lateinit var settingsTabContent: LinearLayout
    private lateinit var settingsColumnsContainer: LinearLayout
    private lateinit var settingsColPrimary: LinearLayout
    private lateinit var settingsColSecondary: LinearLayout
    private lateinit var tvSettingsSectionGlobal: TextView
    private lateinit var tvHubBrandVersion: TextView
    private lateinit var rowCheckUpdate: LinearLayout
    private lateinit var tvUpdateStatus: TextView
    private lateinit var switchAutoCheckUpdate: MaterialSwitch
    private lateinit var switchAutoStartLast: MaterialSwitch
    private lateinit var toggleMenuTrigger: MaterialButtonToggleGroup
    private lateinit var btnTriggerThreeFinger: MaterialButton
    private lateinit var btnTriggerButton: MaterialButton
    private lateinit var btnTriggerBoth: MaterialButton
    private lateinit var rowAppLanguage: LinearLayout
    private lateinit var tvAppLanguageValue: TextView
    private lateinit var rowDefaultMirror: LinearLayout
    private lateinit var tvDefaultMirrorValue: TextView
    private lateinit var rowEnvCheck: LinearLayout
    private lateinit var rowPermissions: LinearLayout
    private lateinit var rowRootAccess: LinearLayout
    private lateinit var tvRootAccessValue: TextView
    private lateinit var switchGlobalVerboseLog: MaterialSwitch
    private lateinit var rowGlobalDiagnostics: LinearLayout
    private lateinit var tvGlobalCrashSummary: TextView
    private lateinit var rowExtDisplayMode: LinearLayout
    private lateinit var tvExtDisplayModeValue: TextView
    private lateinit var switchAutoPointerCapture: MaterialSwitch
    private lateinit var rowMouseSettings: LinearLayout
    private lateinit var tvMouseSettingsValue: TextView
    private lateinit var rowKeyboardMapping: LinearLayout
    private lateinit var tvKeyboardMappingValue: TextView
    private lateinit var rowQqGroup: LinearLayout
    private lateinit var bottomNavHub: BottomNavigationView
    private lateinit var navRailHub: NavigationRailView
    private lateinit var navRailDivider: View

    private var selectedHubTabId: Int = R.id.nav_containers
    private var syncingNavSelection = false
    private var currentGridDecoration: RecyclerView.ItemDecoration? = null
    private var currentContainerSpanCount = 1

    private var suppressSettingsListeners = false
    private var checkingUpdate = false
    private var pendingInstallApkFile: File? = null
    private var activeDownloadDialog: AlertDialog? = null

    private val runtimeListener: () -> Unit = {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) refreshContainers()
        }
    }

    private val createContainerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        refreshContainers()
        val launchId = result.data?.getStringExtra(CreateContainerActivity.EXTRA_LAUNCH_CONTAINER_ID)
        if (!launchId.isNullOrBlank()) {
            containerStore.getContainer(launchId)?.let { launchContainer(it) }
        }
    }

    private val unknownSourcesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val pending = pendingInstallApkFile ?: return@registerForActivityResult
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()) {
            pendingInstallApkFile = null
            launchApkInstaller(pending)
        } else {
            Toast.makeText(this, "未授予“安装未知应用”权限，请授权后重试", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        containerStore = ContainerStore(this)
        try {
            containerStore.migrateLegacyIfNeeded()
        } catch (t: Throwable) {
            Log.e(TAG, "Legacy container migration error: ${t.message}", t)
        }

        // Preserve existing adb smoke-test intent extras
        if (handleAutomationIntents()) {
            finish()
            return
        }

        setContentView(R.layout.activity_main)
        bindViews()
        applyEdgeToEdgeInsets()
        setupContainersTab()
        setupSettingsTab()
        setupNavigation()
        applyAdaptiveLayout()

        val initialTab = if (intent.getStringExtra(EXTRA_OPEN_TAB) == TAB_SETTINGS) {
            R.id.nav_settings
        } else {
            R.id.nav_containers
        }
        selectHubTab(initialTab)

        ContainerRuntimeManager.addListener(runtimeListener)
        refreshContainers()
        refreshGlobalSettingsUi()

        // Silent one-shot GitHub Release update check on cold launch
        if (savedInstanceState == null &&
            !hasCheckedUpdateInProcess &&
            PocketLxSettings.isAutoCheckUpdatesEnabled(this)
        ) {
            hasCheckedUpdateInProcess = true
            checkUpdates(manual = false)
        }

        // Optional auto-start of last container: keep MainActivity in back stack so pressing Back
        // ALWAYS returns to the Container Hub where auto-start can be turned off.
        if (savedInstanceState == null &&
            !hasAutoStartedInProcess &&
            !intent.getBooleanExtra(EXTRA_SKIP_AUTO_START, false) &&
            PocketLxSettings.isAutoStartLastContainerEnabled(this)
        ) {
            val lastId = PocketLxSettings.getLastContainerId(this)
            val target = lastId?.let { containerStore.getContainer(it) }
                ?: containerStore.listContainers().firstOrNull()
            if (target != null) {
                hasAutoStartedInProcess = true
                launchContainer(target)
            }
        }
    }

    private fun handleAutomationIntents(): Boolean {
        if (intent.action == ACTION_LAUNCH_SHORTCUT) {
            val cid = intent.getStringExtra(EXTRA_CONTAINER_ID).orEmpty()
            val execCmd = intent.getStringExtra(EXTRA_AUTO_LAUNCH_EXEC).orEmpty()
            val label = intent.getStringExtra(EXTRA_AUTO_LAUNCH_LABEL).orEmpty()
            val termApp = intent.getBooleanExtra(EXTRA_TERMINAL_APP, false)
            val target = containerStore.getContainer(cid)
            if (target != null) {
                containerStore.markLaunched(target.id)
                if (target.hasDesktop() && !termApp) {
                    startActivity(
                        Intent(this, DesktopActivity::class.java).apply {
                            putExtra(DesktopActivity.EXTRA_CONTAINER_ID, target.id)
                            putExtra(EXTRA_AUTO_LAUNCH_EXEC, execCmd)
                            putExtra(EXTRA_AUTO_LAUNCH_LABEL, label)
                        }
                    )
                } else {
                    startActivity(
                        Intent(this, ContainerShellActivity::class.java).apply {
                            putExtra(ContainerShellActivity.EXTRA_CONTAINER_ID, target.id)
                            putExtra(EXTRA_AUTO_LAUNCH_EXEC, execCmd)
                        }
                    )
                }
                return true
            }
        }
        val autoSmoke = intent.getBooleanExtra("auto_desktop_smoke", false)
        val autoBootstrap = intent.getBooleanExtra("auto_bootstrap", false)
        val runSelfTest = intent.getBooleanExtra("run_selftest", false)
        if (autoSmoke) {
            val target = containerStore.listContainers().firstOrNull { it.hasDesktop() }
            if (target != null) {
                val i = Intent(this, DesktopActivity::class.java).apply {
                    putExtra(DesktopActivity.EXTRA_CONTAINER_ID, target.id)
                    putExtra("auto_desktop_smoke", true)
                }
                startActivity(i)
                return true
            }
        } else if (autoBootstrap || runSelfTest) {
            val alpine = containerStore.listContainers().firstOrNull { !it.hasDesktop() }
            val i = Intent(this, ContainerShellActivity::class.java).apply {
                if (alpine != null) putExtra(ContainerShellActivity.EXTRA_CONTAINER_ID, alpine.id)
                putExtra("auto_bootstrap", autoBootstrap)
                putExtra("run_selftest", runSelfTest)
                putExtra("debug_loader", intent.getBooleanExtra("debug_loader", false))
            }
            startActivity(i)
            return true
        }
        return false
    }

    private fun bindViews() {
        hubRoot = findViewById(R.id.hubRoot)
        tabContainers = findViewById(R.id.tabContainers)
        containersHeader = findViewById(R.id.containersHeader)
        tvContainersSubtitle = findViewById(R.id.tvContainersSubtitle)
        rvContainers = findViewById(R.id.rvContainers)
        layoutContainersEmpty = findViewById(R.id.layoutContainersEmpty)
        btnEmptyCreate = findViewById(R.id.btnEmptyCreate)
        fabCreateContainer = findViewById(R.id.fabCreateContainer)

        tabSettings = findViewById(R.id.tabSettings)
        settingsHeader = findViewById(R.id.settingsHeader)
        settingsTabContent = findViewById(R.id.settingsTabContent)
        settingsColumnsContainer = findViewById(R.id.settingsColumnsContainer)
        settingsColPrimary = findViewById(R.id.settingsColPrimary)
        settingsColSecondary = findViewById(R.id.settingsColSecondary)
        tvSettingsSectionGlobal = findViewById(R.id.tvSettingsSectionGlobal)
        tvHubBrandVersion = findViewById(R.id.tvHubBrandVersion)
        rowCheckUpdate = findViewById(R.id.rowCheckUpdate)
        tvUpdateStatus = findViewById(R.id.tvUpdateStatus)
        switchAutoCheckUpdate = findViewById(R.id.switchAutoCheckUpdate)
        switchAutoStartLast = findViewById(R.id.switchAutoStartLast)
        toggleMenuTrigger = findViewById(R.id.toggleMenuTrigger)
        btnTriggerThreeFinger = findViewById(R.id.btnTriggerThreeFinger)
        btnTriggerButton = findViewById(R.id.btnTriggerButton)
        btnTriggerBoth = findViewById(R.id.btnTriggerBoth)
        rowAppLanguage = findViewById(R.id.rowAppLanguage)
        tvAppLanguageValue = findViewById(R.id.tvAppLanguageValue)
        rowDefaultMirror = findViewById(R.id.rowDefaultMirror)
        tvDefaultMirrorValue = findViewById(R.id.tvDefaultMirrorValue)
        rowEnvCheck = findViewById(R.id.rowEnvCheck)
        rowPermissions = findViewById(R.id.rowPermissions)
        rowRootAccess = findViewById(R.id.rowRootAccess)
        tvRootAccessValue = findViewById(R.id.tvRootAccessValue)
        switchGlobalVerboseLog = findViewById(R.id.switchGlobalVerboseLog)
        rowGlobalDiagnostics = findViewById(R.id.rowGlobalDiagnostics)
        tvGlobalCrashSummary = findViewById(R.id.tvGlobalCrashSummary)
        rowExtDisplayMode = findViewById(R.id.rowExtDisplayMode)
        tvExtDisplayModeValue = findViewById(R.id.tvExtDisplayModeValue)
        switchAutoPointerCapture = findViewById(R.id.switchAutoPointerCapture)
        rowMouseSettings = findViewById(R.id.rowMouseSettings)
        tvMouseSettingsValue = findViewById(R.id.tvMouseSettingsValue)
        rowKeyboardMapping = findViewById(R.id.rowKeyboardMapping)
        tvKeyboardMappingValue = findViewById(R.id.tvKeyboardMappingValue)
        rowQqGroup = findViewById(R.id.rowQqGroup)
        bottomNavHub = findViewById(R.id.bottomNavHub)
        navRailHub = findViewById(R.id.navRailHub)
        navRailDivider = findViewById(R.id.navRailDivider)
    }

    private fun applyEdgeToEdgeInsets() {
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, hubRoot).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }
        val baseNavBottom = bottomNavHub.paddingBottom
        val baseRailBottom = navRailHub.paddingBottom
        val baseRvBottom = rvContainers.paddingBottom
        val baseSettingsBottom = settingsTabContent.paddingBottom
        val baseFabBottomMargin =
            (fabCreateContainer.layoutParams as? FrameLayout.LayoutParams)?.bottomMargin ?: 0

        ViewCompat.setOnApplyWindowInsetsListener(hubRoot) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val isTablet = AdaptiveLayout.classify(this).isTablet
            // Keep top/side system bar insets on hubRoot so pinned headers & scrollable content clip cleanly
            v.setPadding(bars.left, bars.top, bars.right, 0)
            if (isTablet) {
                bottomNavHub.setPadding(0, bottomNavHub.paddingTop, 0, baseNavBottom)
                navRailHub.setPadding(
                    navRailHub.paddingLeft,
                    navRailHub.paddingTop,
                    navRailHub.paddingRight,
                    baseRailBottom + bars.bottom
                )
                rvContainers.setPadding(
                    rvContainers.paddingLeft,
                    rvContainers.paddingTop,
                    rvContainers.paddingRight,
                    baseRvBottom + bars.bottom
                )
                settingsTabContent.setPadding(
                    settingsTabContent.paddingLeft,
                    settingsTabContent.paddingTop,
                    settingsTabContent.paddingRight,
                    baseSettingsBottom + bars.bottom
                )
                (fabCreateContainer.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                    lp.bottomMargin = baseFabBottomMargin + bars.bottom
                    fabCreateContainer.layoutParams = lp
                }
            } else {
                bottomNavHub.setPadding(
                    0,
                    bottomNavHub.paddingTop,
                    0,
                    baseNavBottom + bars.bottom
                )
                navRailHub.setPadding(
                    navRailHub.paddingLeft,
                    navRailHub.paddingTop,
                    navRailHub.paddingRight,
                    baseRailBottom
                )
                rvContainers.setPadding(
                    rvContainers.paddingLeft,
                    rvContainers.paddingTop,
                    rvContainers.paddingRight,
                    baseRvBottom
                )
                settingsTabContent.setPadding(
                    settingsTabContent.paddingLeft,
                    settingsTabContent.paddingTop,
                    settingsTabContent.paddingRight,
                    baseSettingsBottom
                )
                (fabCreateContainer.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                    lp.bottomMargin = baseFabBottomMargin
                    fabCreateContainer.layoutParams = lp
                }
            }
            insets
        }
        ViewCompat.requestApplyInsets(hubRoot)
    }

    private fun applyAdaptiveLayout(config: Configuration = resources.configuration) {
        val mode = AdaptiveLayout.classify(config)
        val isTablet = mode.isTablet
        bottomNavHub.visibility = if (isTablet) View.GONE else View.VISIBLE
        navRailHub.visibility = if (isTablet) View.VISIBLE else View.GONE
        navRailDivider.visibility = if (isTablet) View.VISIBLE else View.GONE

        val railWidthDp = if (isTablet) AdaptiveLayout.NAV_RAIL_WIDTH_DP else 0

        // Containers tab: adaptive grid + centered header/content
        val span = AdaptiveLayout.containerGridSpanCount(
            config.smallestScreenWidthDp,
            config.screenWidthDp
        )
        val lm = rvContainers.layoutManager
        val needsLmSwitch = span != currentContainerSpanCount ||
            (span > 1 && lm !is GridLayoutManager) ||
            (span == 1 && lm is GridLayoutManager)
        if (needsLmSwitch) {
            currentGridDecoration?.let {
                rvContainers.removeItemDecoration(it)
                currentGridDecoration = null
            }
            rvContainers.layoutManager = if (span > 1) {
                GridLayoutManager(this, span)
            } else {
                LinearLayoutManager(this)
            }
            if (span > 1) {
                val deco = AdaptiveLayout.GridHorizontalSpacingItemDecoration(
                    spanCount = span,
                    spacingPx = AdaptiveLayout.dpToPx(rvContainers, 16)
                )
                rvContainers.addItemDecoration(deco)
                currentGridDecoration = deco
            }
            currentContainerSpanCount = span
            adapter.isGridMode = span > 1
        }
        AdaptiveLayout.applyCenteredHorizontalPadding(
            view = containersHeader,
            config = config,
            mode = mode,
            phonePaddingDp = 24,
            tabletMaxWidthDp = 1160,
            tabletMinPaddingDp = 32,
            reservedWidthDp = railWidthDp
        )
        AdaptiveLayout.applyCenteredHorizontalPadding(
            view = rvContainers,
            config = config,
            mode = mode,
            phonePaddingDp = 20,
            tabletMaxWidthDp = 1160,
            tabletMinPaddingDp = 28,
            reservedWidthDp = railWidthDp
        )
        AdaptiveLayout.applyCenteredHorizontalPadding(
            view = layoutContainersEmpty,
            config = config,
            mode = mode,
            phonePaddingDp = 36,
            tabletMaxWidthDp = 480,
            tabletMinPaddingDp = 36,
            reservedWidthDp = railWidthDp
        )

        // Settings tab: 2-column layout on expanded tablets, centered single-column on medium tablets
        val twoCol = mode.isExpanded
        AdaptiveLayout.applyTwoColumnLayout(
            container = settingsColumnsContainer,
            leftCol = settingsColPrimary,
            rightCol = settingsColSecondary,
            isTwoColumn = twoCol,
            leftWeight = 1f,
            rightWeight = 1.05f,
            columnGapDp = 24
        )
        (tvSettingsSectionGlobal.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.topMargin = AdaptiveLayout.dpToPx(tvSettingsSectionGlobal, if (twoCol) 4 else 24)
            tvSettingsSectionGlobal.layoutParams = lp
        }
        val settingsMaxWidthDp = if (twoCol) 1120 else 680
        AdaptiveLayout.applyCenteredHorizontalPadding(
            view = settingsHeader,
            config = config,
            mode = mode,
            phonePaddingDp = 24,
            tabletMaxWidthDp = settingsMaxWidthDp,
            tabletMinPaddingDp = 32,
            reservedWidthDp = railWidthDp
        )
        AdaptiveLayout.applyCenteredHorizontalPadding(
            view = settingsTabContent,
            config = config,
            mode = mode,
            phonePaddingDp = 20,
            tabletMaxWidthDp = settingsMaxWidthDp,
            tabletMinPaddingDp = 28,
            reservedWidthDp = railWidthDp
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyAdaptiveLayout(newConfig)
        ViewCompat.requestApplyInsets(hubRoot)
    }

    private fun setupContainersTab() {
        adapter = ContainerAdapter(
            onCardClick = { container ->
                val intent = Intent(this, ContainerDetailActivity::class.java).apply {
                    putExtra(ContainerDetailActivity.EXTRA_CONTAINER_ID, container.id)
                }
                startActivity(intent)
            },
            onActionClick = { container ->
                launchContainer(container)
            }
        )
        rvContainers.layoutManager = LinearLayoutManager(this)
        rvContainers.adapter = adapter

        val openCreate = {
            val intent = Intent(this, CreateContainerActivity::class.java)
            createContainerLauncher.launch(intent)
        }
        fabCreateContainer.setOnClickListener { openCreate() }
        btnEmptyCreate.setOnClickListener { openCreate() }
    }

    private fun setupSettingsTab() {
        val versionName = runCatching {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: "0.1.0"
        tvHubBrandVersion.text = getString(R.string.hub_brand_version, versionName, GuestArch.host().debianArch)

        rowCheckUpdate.setOnClickListener { checkUpdates(manual = true) }

        switchAutoCheckUpdate.setOnCheckedChangeListener { _, checked ->
            if (suppressSettingsListeners) return@setOnCheckedChangeListener
            PocketLxSettings.setAutoCheckUpdatesEnabled(this, checked)
        }

        switchAutoStartLast.setOnCheckedChangeListener { _, checked ->
            if (suppressSettingsListeners) return@setOnCheckedChangeListener
            PocketLxSettings.setAutoStartLastContainerEnabled(this, checked)
        }

        toggleMenuTrigger.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (suppressSettingsListeners || !isChecked) return@addOnButtonCheckedListener
            val trigger = when (checkedId) {
                R.id.btnTriggerThreeFinger -> DesktopMenuTrigger.THREE_FINGER
                R.id.btnTriggerBoth -> DesktopMenuTrigger.BOTH
                else -> DesktopMenuTrigger.BUTTON
            }
            PocketLxSettings.setDesktopMenuTrigger(this, trigger)
            styleMenuTriggerButtons(trigger)
            if (trigger == DesktopMenuTrigger.THREE_FINGER) {
                Toast.makeText(
                    this,
                    getString(R.string.settings_trigger_three_finger_toast),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        rowAppLanguage.setOnClickListener { showLanguagePickerDialog() }
        rowDefaultMirror.setOnClickListener { showMirrorPickerDialog() }
        rowEnvCheck.setOnClickListener {
            startActivity(
                Intent(this, CreateContainerActivity::class.java).apply {
                    putExtra(CreateContainerActivity.EXTRA_CHECK_ONLY, true)
                }
            )
        }
        rowPermissions.setOnClickListener {
            startActivity(
                Intent(this, CreateContainerActivity::class.java).apply {
                    putExtra(CreateContainerActivity.EXTRA_PERMISSIONS_ONLY, true)
                }
            )
        }
        rowRootAccess.setOnClickListener { showRootAccessDialog() }

        switchGlobalVerboseLog.setOnCheckedChangeListener { _, checked ->
            if (suppressSettingsListeners) return@setOnCheckedChangeListener
            PocketLxSettings.setVerboseSessionLogEnabled(this, checked)
        }

        rowGlobalDiagnostics.setOnClickListener { showGlobalDiagnosticsDialog() }
        rowExtDisplayMode.setOnClickListener { showExternalDisplayModeDialog() }
        switchAutoPointerCapture.setOnCheckedChangeListener { _, checked ->
            if (suppressSettingsListeners) return@setOnCheckedChangeListener
            PocketLxSettings.setAutoPointerCaptureEnabled(this, checked)
        }
        rowMouseSettings.setOnClickListener { showMouseSettingsDialog() }
        rowKeyboardMapping.setOnClickListener { showKeyboardMappingDialog() }
        rowQqGroup.setOnClickListener { openQqGroup() }
    }

    private fun styleMenuTriggerButtons(active: DesktopMenuTrigger) {
        val activeBg = ContextCompat.getColor(this, R.color.m3_primary_pill)
        val activeFg = ContextCompat.getColor(this, R.color.m3_on_primary_pill)
        val idleBg = ContextCompat.getColor(this, R.color.bg_elevated)
        val idleFg = ContextCompat.getColor(this, R.color.text_secondary)
        val strokeColor = ContextCompat.getColor(this, R.color.border_subtle)
        val pairs = listOf(
            btnTriggerThreeFinger to (active == DesktopMenuTrigger.THREE_FINGER),
            btnTriggerButton to (active == DesktopMenuTrigger.BUTTON),
            btnTriggerBoth to (active == DesktopMenuTrigger.BOTH)
        )
        for ((btn, selected) in pairs) {
            btn.backgroundTintList = ColorStateList.valueOf(if (selected) activeBg else idleBg)
            btn.setTextColor(if (selected) activeFg else idleFg)
            btn.strokeColor = ColorStateList.valueOf(if (selected) activeBg else strokeColor)
            btn.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
    }

    private fun setupNavigation() {
        val listener = { itemId: Int ->
            if (!syncingNavSelection) {
                selectHubTab(itemId)
            }
            true
        }
        bottomNavHub.setOnItemSelectedListener { listener(it.itemId) }
        navRailHub.setOnItemSelectedListener { listener(it.itemId) }
    }

    private fun selectHubTab(itemId: Int) {
        selectedHubTabId = itemId
        val showContainers = itemId == R.id.nav_containers
        tabContainers.visibility = if (showContainers) View.VISIBLE else View.GONE
        tabSettings.visibility = if (showContainers) View.GONE else View.VISIBLE
        if (!syncingNavSelection) {
            syncingNavSelection = true
            try {
                if (bottomNavHub.selectedItemId != itemId) {
                    bottomNavHub.selectedItemId = itemId
                }
                if (navRailHub.selectedItemId != itemId) {
                    navRailHub.selectedItemId = itemId
                }
            } finally {
                syncingNavSelection = false
            }
        }
        if (showContainers) {
            refreshContainers()
        } else {
            refreshGlobalSettingsUi()
        }
    }

    private fun refreshContainers() {
        val list = containerStore.listContainers()
        adapter.submitList(list)

        val runningCount = ContainerRuntimeManager.countRunning(list.map { it.id })
        tvContainersSubtitle.text = when {
            list.isEmpty() -> getString(R.string.hub_count_empty)
            runningCount == 0 -> getString(R.string.hub_count_all_stopped, list.size)
            else -> getString(R.string.hub_count_running, list.size, runningCount)
        }

        val isEmpty = list.isEmpty()
        rvContainers.visibility = if (isEmpty) View.GONE else View.VISIBLE
        layoutContainersEmpty.visibility = if (isEmpty) View.VISIBLE else View.GONE
    }

    private fun refreshGlobalSettingsUi() {
        suppressSettingsListeners = true
        switchAutoCheckUpdate.isChecked = PocketLxSettings.isAutoCheckUpdatesEnabled(this)
        switchAutoStartLast.isChecked = PocketLxSettings.isAutoStartLastContainerEnabled(this)
        val trigger = PocketLxSettings.getDesktopMenuTrigger(this)
        when (trigger) {
            DesktopMenuTrigger.THREE_FINGER -> toggleMenuTrigger.check(R.id.btnTriggerThreeFinger)
            DesktopMenuTrigger.BUTTON -> toggleMenuTrigger.check(R.id.btnTriggerButton)
            DesktopMenuTrigger.BOTH -> toggleMenuTrigger.check(R.id.btnTriggerBoth)
        }
        styleMenuTriggerButtons(trigger)
        switchGlobalVerboseLog.isChecked = PocketLxSettings.isVerboseSessionLogEnabled(this)
        switchAutoPointerCapture.isChecked = PocketLxSettings.isAutoPointerCaptureEnabled(this)
        suppressSettingsListeners = false

        tvExtDisplayModeValue.text = when (PocketLxSettings.getExternalDisplayMode(this)) {
            ExternalDisplayMode.TOUCHPAD_CONTROLLER -> getString(R.string.settings_ext_display_mode_touchpad)
            ExternalDisplayMode.MIRROR_OR_INDEPENDENT -> getString(R.string.settings_ext_display_mode_mirror)
        }
        val mouseSpeed = PocketLxSettings.getMousePointerSpeed(this)
        val scrollLabel = getString(
            if (PocketLxSettings.isNaturalScrollEnabled(this)) {
                R.string.settings_mouse_scroll_natural
            } else {
                R.string.settings_mouse_scroll_standard
            }
        )
        tvMouseSettingsValue.text = getString(R.string.settings_mouse_summary, mouseSpeed, scrollLabel)
        val backTarget = if (PocketLxSettings.isPhysicalBackAsEscEnabled(this)) "Esc" else "Back"
        val capsLabel = PocketLxSettings.getCapsLockRemap(this).localizedTitle(this)
        tvKeyboardMappingValue.text = getString(R.string.settings_keyboard_mapping_summary, backTarget, capsLabel)

        val mirrorId = OnboardingPrefs.getSelectedImageMirrorId(this)
        val preset = MirrorConfig.DEFAULT_DOWNLOAD_MIRRORS.firstOrNull { it.id == mirrorId }
            ?: MirrorConfig.DEFAULT_DOWNLOAD_MIRRORS.first()
        tvDefaultMirrorValue.text = preset.localizedName(this)

        tvAppLanguageValue.text = when (PocketLxSettings.getAppLanguage(this)) {
            AppLanguage.SYSTEM -> getString(R.string.settings_language_system)
            AppLanguage.ZH -> getString(R.string.settings_language_zh)
            AppLanguage.EN -> getString(R.string.settings_language_en)
        }

        val exitSummary = DiagnosticsExporter.getRecentExitSummary(this)
        tvGlobalCrashSummary.text = if (PocketLxSettings.isChineseLocale(this)) {
            exitSummary.badgeText
        } else {
            if (exitSummary.hasCrash) "Recent abnormal exit detected" else "Healthy · no recent crashes"
        }

        val rootGranted = PocketLxSettings.isRootAccessGranted(this)
        tvRootAccessValue.text = if (rootGranted) {
            val defaultEng = PocketLxSettings.getDefaultContainerEngine(this).localizedTitle(this)
            getString(R.string.settings_root_status_granted, defaultEng)
        } else {
            getString(R.string.settings_root_status_denied)
        }
    }

    private fun showRootAccessDialog() {
        val granted = PocketLxSettings.isRootAccessGranted(this)
        if (!granted) {
            val msg = buildString {
                append(getString(R.string.settings_root_dialog_msg))
                if (RootEngineManager.isHost16KbPageSize()) {
                    append(getString(R.string.settings_root_dialog_16k_warn))
                }
            }
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.settings_root_dialog_title)
                .setMessage(msg)
                .setPositiveButton(R.string.settings_root_btn_request) { _, _ ->
                    requestRootFromSettings()
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
            return
        }

        val defaultEng = PocketLxSettings.getDefaultContainerEngine(this).localizedTitle(this)
        val msg = buildString {
            append(getString(R.string.settings_root_dialog_granted_msg, defaultEng))
            if (RootEngineManager.isHost16KbPageSize()) {
                append(getString(R.string.settings_root_dialog_16k_warn))
            }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_root_dialog_title)
            .setMessage(msg)
            .setPositiveButton(R.string.settings_root_btn_default_engine) { _, _ ->
                showDefaultEnginePickerDialog()
            }
            .setNeutralButton(R.string.settings_root_btn_recheck) { _, _ ->
                requestRootFromSettings()
            }
            .setNegativeButton(R.string.settings_root_btn_revoke) { _, _ ->
                RootEngineManager.revokeRootInApp(this)
                refreshGlobalSettingsUi()
                Toast.makeText(this, R.string.settings_root_revoked_toast, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun requestRootFromSettings() {
        Toast.makeText(this, R.string.settings_root_checking, Toast.LENGTH_SHORT).show()
        executor.execute {
            val probe = RootEngineManager.requestRootAccess(applicationContext)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                refreshGlobalSettingsUi()
                Toast.makeText(
                    this,
                    if (probe.granted) R.string.settings_root_granted_toast else R.string.settings_root_denied_toast,
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun showDefaultEnginePickerDialog() {
        val engines = ContainerEngine.entries
        val labels = engines.map { it.localizedTitle(this) }.toTypedArray()
        val currentIdx = engines.indexOf(PocketLxSettings.getDefaultContainerEngine(this)).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_root_default_engine_title)
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                PocketLxSettings.setDefaultContainerEngine(this, engines[which])
                refreshGlobalSettingsUi()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showLanguagePickerDialog() {
        val langs = AppLanguage.entries
        val labels = arrayOf(
            getString(R.string.settings_language_system),
            getString(R.string.settings_language_zh),
            getString(R.string.settings_language_en)
        )
        val currentIdx = langs.indexOf(PocketLxSettings.getAppLanguage(this)).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_language_title)
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                PocketLxSettings.setAppLanguage(this, langs[which])
                dialog.dismiss()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showExternalDisplayModeDialog() {
        val modes = listOf(
            ExternalDisplayMode.TOUCHPAD_CONTROLLER,
            ExternalDisplayMode.MIRROR_OR_INDEPENDENT
        )
        val labels = arrayOf(
            getString(R.string.settings_ext_display_mode_touchpad),
            getString(R.string.settings_ext_display_mode_mirror)
        )
        val currentIdx = modes.indexOf(PocketLxSettings.getExternalDisplayMode(this)).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_ext_display_mode_title)
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                PocketLxSettings.setExternalDisplayMode(this, modes[which])
                refreshGlobalSettingsUi()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showMouseSettingsDialog() {
        val speeds = listOf(0.75f, 1.0f, 1.5f, 2.0f)
        val currentSpeed = PocketLxSettings.getMousePointerSpeed(this)
        var selectedSpeedIdx = speeds.indices.minByOrNull { kotlin.math.abs(speeds[it] - currentSpeed) } ?: 1
        var naturalScroll = PocketLxSettings.isNaturalScrollEnabled(this)

        val dp16 = (16f * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp16, dp16, dp16, 0)
        }
        val speedTitle = TextView(this).apply {
            text = getString(R.string.settings_mouse_speed_label)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
            textSize = 13f
        }
        val toggle = MaterialButtonToggleGroup(this).apply {
            isSingleSelection = true
            isSelectionRequired = true
        }
        val btnIds = speeds.map { View.generateViewId() }
        speeds.forEachIndexed { idx, spd ->
            val btn = MaterialButton(
                this,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                id = btnIds[idx]
                text = if (spd == 1.0f) "1.0x" else if (spd == 2.0f) "2.0x" else "${spd}x"
                isAllCaps = false
                textSize = 12.5f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            toggle.addView(btn)
        }
        toggle.check(btnIds[selectedSpeedIdx])
        toggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                val idx = btnIds.indexOf(checkedId)
                if (idx >= 0) selectedSpeedIdx = idx
            }
        }
        val naturalRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp16, 0, dp16 / 2)
        }
        val naturalLabel = TextView(this).apply {
            text = getString(R.string.settings_mouse_natural_toggle)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val naturalSwitch = MaterialSwitch(this).apply {
            isChecked = naturalScroll
            setOnCheckedChangeListener { _, checked -> naturalScroll = checked }
        }
        naturalRow.addView(naturalLabel)
        naturalRow.addView(naturalSwitch)

        container.addView(speedTitle)
        container.addView(
            toggle,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp16 / 2 }
        )
        container.addView(naturalRow)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_mouse_title)
            .setView(container)
            .setPositiveButton(R.string.action_save) { _, _ ->
                PocketLxSettings.setMousePointerSpeed(this, speeds[selectedSpeedIdx])
                PocketLxSettings.setNaturalScrollEnabled(this, naturalScroll)
                refreshGlobalSettingsUi()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showKeyboardMappingDialog() {
        var backAsEsc = PocketLxSettings.isPhysicalBackAsEscEnabled(this)
        val remaps = CapsLockRemap.entries
        var selectedRemapIdx = remaps.indexOf(PocketLxSettings.getCapsLockRemap(this)).coerceAtLeast(0)

        val dp16 = (16f * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp16, dp16 / 2, dp16, 0)
        }
        val backRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp16 / 2, 0, dp16)
        }
        val backLabel = TextView(this).apply {
            text = getString(R.string.settings_keyboard_back_as_esc)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val backSwitch = MaterialSwitch(this).apply {
            isChecked = backAsEsc
            setOnCheckedChangeListener { _, checked -> backAsEsc = checked }
        }
        backRow.addView(backLabel)
        backRow.addView(backSwitch)

        val capsHeader = TextView(this).apply {
            text = getString(R.string.settings_keyboard_capslock_label)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
            textSize = 13f
        }
        val radioGroup = android.widget.RadioGroup(this).apply {
            orientation = android.widget.RadioGroup.VERTICAL
        }
        val radioIds = remaps.map { View.generateViewId() }
        remaps.forEachIndexed { idx, remap ->
            val rb = android.widget.RadioButton(this).apply {
                id = radioIds[idx]
                text = remap.localizedTitle(this@MainActivity)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                textSize = 14f
            }
            radioGroup.addView(rb)
        }
        radioGroup.check(radioIds[selectedRemapIdx])
        radioGroup.setOnCheckedChangeListener { _, checkedId ->
            val idx = radioIds.indexOf(checkedId)
            if (idx >= 0) selectedRemapIdx = idx
        }

        container.addView(backRow)
        container.addView(capsHeader)
        container.addView(radioGroup)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_keyboard_mapping_title)
            .setView(container)
            .setPositiveButton(R.string.action_save) { _, _ ->
                PocketLxSettings.setPhysicalBackAsEscEnabled(this, backAsEsc)
                PocketLxSettings.setCapsLockRemap(this, remaps[selectedRemapIdx])
                refreshGlobalSettingsUi()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showMirrorPickerDialog() {
        val mirrors = MirrorConfig.DEFAULT_DOWNLOAD_MIRRORS
        val labels = mirrors.map { it.localizedName(this) }.toTypedArray()
        val currentId = OnboardingPrefs.getSelectedImageMirrorId(this)
        val currentIdx = mirrors.indexOfFirst { it.id == currentId }.coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_default_mirror)
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                OnboardingPrefs.setSelectedImageMirrorId(this, mirrors[which].id)
                refreshGlobalSettingsUi()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun resolvePrimaryRootfsForDiagnostics(): File {
        val lastId = PocketLxSettings.getLastContainerId(this)
        val target = lastId?.let { containerStore.getContainer(it) }
            ?: containerStore.listContainers().firstOrNull()
        return if (target != null) containerStore.rootfsDir(target.id) else File(filesDir, "containers")
    }

    private fun showGlobalDiagnosticsDialog() {
        val actions = arrayOf(
            getString(R.string.settings_diag_view_copy),
            getString(R.string.settings_diag_share),
            getString(R.string.settings_diag_clear),
            getString(R.string.settings_diag_issue)
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_diagnostics_entry)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> exportAndHandleDiagnostics(preview = true)
                    1 -> exportAndHandleDiagnostics(preview = false)
                    2 -> clearOldDiagnostics()
                    3 -> DiagnosticsExporter.openGitHubIssue(this)
                }
            }
            .setNegativeButton(R.string.action_close, null)
            .show()
    }

    private fun exportAndHandleDiagnostics(preview: Boolean) {
        val rootfsDir = resolvePrimaryRootfsForDiagnostics()
        rowGlobalDiagnostics.isEnabled = false
        executor.execute {
            val result = DiagnosticsExporter.exportBundle(applicationContext, rootfsDir, "")
            val previewText = if (preview) {
                result.getOrNull()?.let { runCatching { it.readText(Charsets.UTF_8) }.getOrNull() }
            } else null
            runOnUiThread {
                rowGlobalDiagnostics.isEnabled = true
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { file ->
                    if (!preview) {
                        DiagnosticsExporter.shareBundle(this, file)
                        return@onSuccess
                    }
                    val dp16 = (16f * resources.displayMetrics.density).toInt()
                    val text = previewText.orEmpty().ifBlank { "日志为空" }
                    val tv = TextView(this).apply {
                        this.text = text.take(40_000)
                        textSize = 11f
                        typeface = Typeface.MONOSPACE
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                        setTextIsSelectable(true)
                        setPadding(dp16, dp16, dp16, dp16)
                    }
                    MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.settings_diag_preview_title)
                        .setView(ScrollView(this).apply { addView(tv) })
                        .setPositiveButton(R.string.action_share) { _, _ -> DiagnosticsExporter.shareBundle(this, file) }
                        .setNeutralButton(R.string.action_copy) { _, _ ->
                            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("PocketLX Diagnostics", text))
                            Toast.makeText(this, R.string.settings_diag_copied, Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton(R.string.action_close, null)
                        .show()
                }.onFailure { err ->
                    Toast.makeText(this, "生成诊断日志失败：${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun clearOldDiagnostics() {
        val rootfsDir = resolvePrimaryRootfsForDiagnostics()
        executor.execute {
            val cleared = DiagnosticsExporter.clearDiagnosticsAndTempLogs(applicationContext, rootfsDir)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                Toast.makeText(
                    this,
                    if (cleared > 0) getString(R.string.settings_diag_cleared, cleared) else getString(R.string.settings_diag_clear_empty),
                    Toast.LENGTH_SHORT
                ).show()
                refreshGlobalSettingsUi()
            }
        }
    }

    private fun launchContainer(container: LinuxContainer) {
        containerStore.markLaunched(container.id)
        if (container.hasDesktop()) {
            val intent = Intent(this, DesktopActivity::class.java).apply {
                putExtra(DesktopActivity.EXTRA_CONTAINER_ID, container.id)
            }
            startActivity(intent)
        } else {
            val intent = Intent(this, ContainerShellActivity::class.java).apply {
                putExtra(ContainerShellActivity.EXTRA_CONTAINER_ID, container.id)
            }
            startActivity(intent)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshContainers()
        refreshGlobalSettingsUi()
    }

    private fun openQqGroup() {
        val qqUri =
            "mqqapi://card/show_pslcard?src_type=internal&version=1&uin=$QQ_GROUP_NUMBER&card_type=group&source=qrcode".toUri()
        try {
            val intent = Intent(Intent.ACTION_VIEW, qqUri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (_: Throwable) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("PocketLX QQ Group", QQ_GROUP_NUMBER))
            Toast.makeText(this, getString(R.string.settings_qq_not_found, QQ_GROUP_NUMBER), Toast.LENGTH_LONG).show()
        }
    }

    private fun currentAppVersionName(): String {
        return runCatching {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "0.1.0-m1"
    }

    private fun checkUpdates(manual: Boolean) {
        if (checkingUpdate) {
            if (manual) Toast.makeText(this, "正在检查更新…", Toast.LENGTH_SHORT).show()
            return
        }
        checkingUpdate = true
        val currentVersion = currentAppVersionName()
        if (manual) {
            tvUpdateStatus.text = getString(R.string.settings_check_update_checking)
        }
        executor.execute {
            val result = AppUpdateChecker.checkForUpdate(currentVersion)
            runOnUiThread {
                checkingUpdate = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (result) {
                    is UpdateCheckResult.UpdateAvailable -> {
                        tvUpdateStatus.text = getString(R.string.settings_check_update_found, result.release.versionName)
                        showUpdateAvailableDialog(result.release, currentVersion)
                    }
                    is UpdateCheckResult.UpToDate -> {
                        tvUpdateStatus.text = getString(R.string.settings_check_update_latest, currentVersion)
                        if (manual) {
                            Toast.makeText(this, getString(R.string.settings_check_update_latest_toast, currentVersion), Toast.LENGTH_SHORT).show()
                        }
                    }
                    is UpdateCheckResult.Error -> {
                        tvUpdateStatus.text = getString(R.string.settings_check_update_failed, result.message)
                        if (manual) {
                            Toast.makeText(this, getString(R.string.settings_check_update_failed, result.message), Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }
    }

    private fun showUpdateAvailableDialog(release: ReleaseInfo, currentVersion: String) {
        val sizeText = if (release.apkSizeBytes > 0L) {
            ReadinessChecker.formatBytes(release.apkSizeBytes)
        } else "—"
        val notes = release.changelog.ifBlank { "" }.take(800)
        val msg = "v$currentVersion → ${release.tagName} ($sizeText)\n\n$notes".trim()
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.settings_update_dialog_title, release.tagName))
            .setMessage(msg)
            .setPositiveButton(R.string.settings_update_dialog_now) { _, _ -> startInAppUpdateDownload(release) }
            .setNeutralButton(R.string.settings_update_dialog_page) { _, _ ->
                if (release.htmlUrl.isNotBlank()) {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, release.htmlUrl.toUri())) }
                }
            }
            .setNegativeButton(R.string.settings_update_dialog_later, null)
            .show()
    }

    private fun startInAppUpdateDownload(release: ReleaseInfo) {
        val cancelFlag = AtomicBoolean(false)
        val d = resources.displayMetrics.density
        val padH = (22f * d).toInt()
        val padV = (14f * d).toInt()

        val progressBar = WavyLinearProgressView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (24f * d).toInt()
            )
            max = 100
            strokeWidthPx = 5.5f * d
            amplitudePx = 3.5f * d
            isIndeterminate = true
        }
        val tvStats = TextView(this).apply {
            text = getString(R.string.settings_update_connecting)
            textSize = 13f
            gravity = Gravity.START
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
            setPadding(0, (12f * d).toInt(), 0, 0)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, padV)
            addView(progressBar)
            addView(tvStats)
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.settings_update_downloading, release.tagName))
            .setView(container)
            .setCancelable(false)
            .setNegativeButton(R.string.action_cancel) { dlg, _ ->
                cancelFlag.set(true)
                dlg.dismiss()
            }
            .create()
        activeDownloadDialog?.dismiss()
        activeDownloadDialog = dialog
        dialog.show()

        val preferredMirror = OnboardingPrefs.getSelectedImageMirrorId(this)
        executor.execute {
            val result = runCatching {
                AppUpdater.downloadReleaseApk(
                    context = applicationContext,
                    release = release,
                    preferredMirrorId = preferredMirror,
                    isCancelled = { cancelFlag.get() },
                    onProgress = { downloaded, total, bps ->
                        runOnUiThread {
                            if (isFinishing || isDestroyed || !dialog.isShowing) return@runOnUiThread
                            if (total > 0L) {
                                val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                                progressBar.isIndeterminate = false
                                progressBar.progress = pct
                                val speed = if (bps > 0L) " · ${ReadinessChecker.formatBytes(bps)}/s" else ""
                                tvStats.text = "${ReadinessChecker.formatBytes(downloaded)} / ${ReadinessChecker.formatBytes(total)} ($pct%)$speed"
                            } else {
                                progressBar.isIndeterminate = true
                                tvStats.text = "已下载 ${ReadinessChecker.formatBytes(downloaded)}"
                            }
                        }
                    }
                )
            }
            runOnUiThread {
                if (activeDownloadDialog === dialog) activeDownloadDialog = null
                if (dialog.isShowing) dialog.dismiss()
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { apkFile ->
                    requestInstallOrLaunch(apkFile)
                }.onFailure { err ->
                    if (err !is InterruptedIOException) {
                        Toast.makeText(this, err.message ?: "下载更新失败", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun requestInstallOrLaunch(apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            pendingInstallApkFile = apkFile
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.settings_update_install_perm_title)
                .setMessage(R.string.settings_update_install_perm_msg)
                .setPositiveButton(R.string.settings_update_install_perm_go) { _, _ ->
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        "package:$packageName".toUri()
                    )
                    unknownSourcesLauncher.launch(intent)
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
            return
        }
        launchApkInstaller(apkFile)
    }

    private fun launchApkInstaller(apkFile: File) {
        runCatching {
            startActivity(AppUpdater.createInstallIntent(this, apkFile))
        }.onFailure { err ->
            Toast.makeText(this, "无法调起安装器：${err.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onDestroy() {
        activeDownloadDialog?.dismiss()
        activeDownloadDialog = null
        ContainerRuntimeManager.removeListener(runtimeListener)
        executor.shutdownNow()
        super.onDestroy()
    }
}
