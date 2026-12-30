package io.github.wkbin.pocketlx

import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.RoundedCorner
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import io.github.wkbin.pocketlx.clipboard.ClipboardSyncManager
import io.github.wkbin.pocketlx.display.DesktopResolutionScaler
import io.github.wkbin.pocketlx.display.DesktopSurfaceController
import io.github.wkbin.pocketlx.display.GpuInfo
import io.github.wkbin.pocketlx.display.PocketLxDisplayNative
import io.github.wkbin.pocketlx.extdisplay.DesktopPresentation
import io.github.wkbin.pocketlx.extdisplay.ExternalDisplayManager
import io.github.wkbin.pocketlx.extdisplay.ExternalDisplayMode
import io.github.wkbin.pocketlx.ime.LxImeInputView
import io.github.wkbin.pocketlx.input.InputBridge
import io.github.wkbin.pocketlx.input.InputTouchMode
import io.github.wkbin.pocketlx.input.KeyRoutingMode
import io.github.wkbin.pocketlx.input.KeycodeMap
import io.github.wkbin.pocketlx.input.VirtualTrackpadOverlay
import io.github.wkbin.pocketlx.onboarding.DiagnosticsExporter
import io.github.wkbin.pocketlx.onboarding.OnboardingActivity
import io.github.wkbin.pocketlx.onboarding.OnboardingPrefs
import io.github.wkbin.pocketlx.rootfs.GuestArch
import io.github.wkbin.pocketlx.rootfs.MirrorConfig
import io.github.wkbin.pocketlx.rootfs.RootfsManifest
import io.github.wkbin.pocketlx.settings.PocketLxSettings
import io.github.wkbin.pocketlx.settings.SettingsActivity
import java.io.File
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "PocketLX"
        private const val MAX_OUTPUT_CHARS = 60_000
        private val ANSI_REGEX = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]|\u001B\\][^\u0007]*\u0007")
    }

    private enum class Tab {
        DESKTOP,
        TERMINAL
    }

    private lateinit var rootfsManager: RootfsManager
    private lateinit var alpineSession: PocketLxSession
    private lateinit var ubuntuSession: PocketLxSession
    private val executor = Executors.newSingleThreadExecutor()

    private lateinit var desktopController: DesktopSurfaceController
    private lateinit var inputBridge: InputBridge
    private lateinit var clipboardSyncManager: ClipboardSyncManager
    private lateinit var externalDisplayManager: ExternalDisplayManager

    private lateinit var rootContainer: LinearLayout
    private lateinit var toolbarHeader: LinearLayout
    private lateinit var toolbarDivider: View
    private lateinit var tvStatus: TextView
    private lateinit var tvGpuBadge: TextView
    private lateinit var tvExtDisplayPill: TextView
    private lateinit var tvOutput: TextView
    private lateinit var scrollTerminal: ScrollView
    private lateinit var progressBar: ProgressBar
    private lateinit var etCommand: EditText
    private lateinit var btnSetup: MaterialButton
    private lateinit var btnSelfTest: MaterialButton
    private lateinit var btnDiagnostics: MaterialButton
    private lateinit var btnTabTerminal: MaterialButton
    private lateinit var btnTabDesktop: MaterialButton
    private lateinit var scrollDesktopControls: HorizontalScrollView
    private lateinit var btnToggleTouchMode: MaterialButton
    private lateinit var btnToggleIme: MaterialButton
    private lateinit var btnToggleKeyMode: MaterialButton
    private lateinit var btnResetZoom: MaterialButton

    private lateinit var panelTerminal: LinearLayout
    private lateinit var panelDesktop: FrameLayout
    private lateinit var surfaceDesktop: SurfaceView
    private lateinit var lxImeView: LxImeInputView
    private lateinit var trackpadOverlay: VirtualTrackpadOverlay
    private lateinit var cardDesktopBanner: MaterialCardView
    private lateinit var tvDesktopBannerTitle: TextView
    private lateinit var tvDesktopInfo: TextView
    private lateinit var btnLaunchGuidedSetup: MaterialButton
    private lateinit var btnRetryGpu: MaterialButton
    private lateinit var btnBannerDiagnostics: MaterialButton
    private lateinit var btnDismissBanner: MaterialButton

    private val outputBuffer = StringBuilder()

    private var currentTab: Tab = Tab.TERMINAL
    private var desktopSurfaceBound: Boolean = false
    private var ubuntuSessionStarting: Boolean = false
    private var svgLoaderRepairAttempted: Boolean = false
    private var bannerDismissedByUser: Boolean = false
    private var lastGpuInfo: GpuInfo? = null
    private var lastGpuError: GpuInfo? = null
    private var lastGpuJson: String = ""
    private var autoDesktopSmoke: Boolean = false
    private var smokeLogged: Boolean = false
    private var externalTouchpadControllerActive: Boolean = false
    private var preOnboardingUbuntuExtractedAt: Long = -1L
    private var ubuntuSessionGeneration: Int = 0

    private val onboardingLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        handleOnboardingResult(result.resultCode, result.data)
    }

    private val settingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val data = result.data
            val onboardingStep = data?.getIntExtra(SettingsActivity.EXTRA_OPEN_ONBOARDING_STEP, 0) ?: 0
            val restartDesktop = data?.getBooleanExtra(SettingsActivity.EXTRA_RESTART_DESKTOP, false) ?: false
            when {
                onboardingStep > 0 -> launchOnboarding(startStep = onboardingStep)
                restartDesktop -> {
                    teardownDesktopSession()
                    bannerDismissedByUser = false
                    selectTab(Tab.DESKTOP)
                    ensureDesktopSessionStarted()
                }
            }
        }
        updateRootfsStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        rootfsManager = RootfsManager(this)
        alpineSession = PocketLxSession(
            loaderPath = rootfsManager.loaderFile.absolutePath,
            rootfsPath = rootfsManager.rootfsDir.absolutePath
        )
        ubuntuSession = PocketLxSession(
            loaderPath = rootfsManager.loaderFile.absolutePath,
            rootfsPath = rootfsManager.ubuntuRootfsDir.absolutePath
        )

        bindViews()
        applyEdgeToEdgeInsets()
        initSubsystems()
        setupListeners()

        appendLine("=== PocketLX Workstation (Alpine CLI + Ubuntu 24.04 GPU Desktop) ===")
        appendLine("Device: ${Build.MODEL} (${Build.HARDWARE}) | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        appendLine("Loader: ${rootfsManager.loaderFile.absolutePath} (exists=${rootfsManager.loaderFile.exists()}, exec=${rootfsManager.loaderFile.canExecute()})")
        appendLine("Alpine rootfs: ${rootfsManager.rootfsDir.absolutePath}")
        appendLine("Ubuntu rootfs: ${rootfsManager.ubuntuRootfsDir.absolutePath}")
        appendLine("")

        Log.i(
            TAG,
            "Started on ${Build.MODEL} SDK=${Build.VERSION.SDK_INT} loader=${rootfsManager.loaderFile.absolutePath} exists=${rootfsManager.loaderFile.exists()} canExec=${rootfsManager.loaderFile.canExecute()}"
        )

        // CRITICAL M1 Intent-Extra Guard: check automation flags BEFORE any Onboarding redirect.
        val autoBootstrap = intent.getBooleanExtra("auto_bootstrap", false)
        val runSelfTest = intent.getBooleanExtra("run_selftest", false)
        autoDesktopSmoke = intent.getBooleanExtra("auto_desktop_smoke", false)
        val skipOnboarding = intent.getBooleanExtra("skip_onboarding", false)
        val debugLoader = intent.getBooleanExtra("debug_loader", false)
        val requestedLaunchMode = intent.getStringExtra(OnboardingActivity.EXTRA_LAUNCH_MODE)

        updateRootfsStatus()
        updateTouchModeButton(trackpadOverlay.getTouchMode())
        updateKeyModeButton()
        updateExternalDisplayPill(connected = false)

        if (autoDesktopSmoke) {
            selectTab(Tab.DESKTOP)
            ensureDesktopSessionStarted()
        } else if (autoBootstrap || runSelfTest) {
            selectTab(Tab.TERMINAL)
            if (rootfsManager.isInstalled()) {
                if (runSelfTest) {
                    executeSelfTestSuite(debugLoader)
                } else {
                    startInteractiveShell(debugLoader)
                }
            } else {
                bootstrapAlpine(runSelfTestAfter = runSelfTest, debugLoader = debugLoader)
            }
        } else if (requestedLaunchMode == OnboardingActivity.MODE_ALPINE) {
            selectTab(Tab.TERMINAL)
            if (rootfsManager.isInstalled()) {
                startInteractiveShell(debugLoader)
            } else {
                bootstrapAlpine(runSelfTestAfter = false, debugLoader = debugLoader)
            }
        } else {
            if (!skipOnboarding &&
                !rootfsManager.isUbuntuInstalled() &&
                !OnboardingPrefs.isCompleted(this)
            ) {
                selectTab(Tab.TERMINAL)
                launchOnboarding()
            } else if (rootfsManager.isUbuntuInstalled()) {
                selectTab(Tab.DESKTOP)
                ensureDesktopSessionStarted()
            } else {
                selectTab(Tab.TERMINAL)
                if (rootfsManager.isInstalled()) {
                    startInteractiveShell(debugLoader)
                } else {
                    appendLine("[Info] Alpine rootfs not installed yet. Tap 'Setup' for guided onboarding or 'Self-Test' to bootstrap Alpine ${RootfsManager.ALPINE_VERSION}.")
                }
            }
        }
    }

    private fun bindViews() {
        rootContainer = findViewById(R.id.rootContainer)
        toolbarHeader = findViewById(R.id.toolbarHeader)
        toolbarDivider = findViewById(R.id.toolbarDivider)
        tvStatus = findViewById(R.id.tvStatus)
        tvGpuBadge = findViewById(R.id.tvGpuBadge)
        tvExtDisplayPill = findViewById(R.id.tvExtDisplayPill)
        tvOutput = findViewById(R.id.tvOutput)
        scrollTerminal = findViewById(R.id.scrollTerminal)
        progressBar = findViewById(R.id.progressBar)
        etCommand = findViewById(R.id.etCommand)
        btnSetup = findViewById(R.id.btnSetup)
        btnSelfTest = findViewById(R.id.btnSelfTest)
        btnDiagnostics = findViewById(R.id.btnDiagnostics)
        btnTabTerminal = findViewById(R.id.btnTabTerminal)
        btnTabDesktop = findViewById(R.id.btnTabDesktop)
        scrollDesktopControls = findViewById(R.id.scrollDesktopControls)
        btnToggleTouchMode = findViewById(R.id.btnToggleTouchMode)
        btnToggleIme = findViewById(R.id.btnToggleIme)
        btnToggleKeyMode = findViewById(R.id.btnToggleKeyMode)
        btnResetZoom = findViewById(R.id.btnResetZoom)

        panelTerminal = findViewById(R.id.panelTerminal)
        panelDesktop = findViewById(R.id.panelDesktop)
        surfaceDesktop = findViewById(R.id.surfaceDesktop)
        lxImeView = findViewById(R.id.lxImeView)
        trackpadOverlay = findViewById(R.id.trackpadOverlay)
        cardDesktopBanner = findViewById(R.id.cardDesktopBanner)
        tvDesktopBannerTitle = findViewById(R.id.tvDesktopBannerTitle)
        tvDesktopInfo = findViewById(R.id.tvDesktopInfo)
        btnLaunchGuidedSetup = findViewById(R.id.btnLaunchGuidedSetup)
        btnRetryGpu = findViewById(R.id.btnRetryGpu)
        btnBannerDiagnostics = findViewById(R.id.btnBannerDiagnostics)
        btnDismissBanner = findViewById(R.id.btnDismissBanner)
    }

    private fun applyEdgeToEdgeInsets() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        WindowInsetsControllerCompat(window, rootContainer).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        val baseRootLeft = rootContainer.paddingLeft
        val baseRootRight = rootContainer.paddingRight
        val baseRootBottom = rootContainer.paddingBottom
        val baseToolbarTop = toolbarHeader.paddingTop
        val baseTerminalBottom = panelTerminal.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { v, insets ->
            if (currentTab == Tab.DESKTOP) {
                // Keep OLED bezel pure black and pad desktop canvas strictly inside cutout/rounded corners
                v.setPadding(0, 0, 0, 0)
                val safe = computeDesktopSafeInsets(insets)
                panelDesktop.setPadding(safe[0], safe[1], safe[2], safe[3])
                return@setOnApplyWindowInsetsListener insets
            }

            panelDesktop.setPadding(0, 0, 0, 0)
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())

            v.setPadding(
                baseRootLeft + bars.left,
                0,
                baseRootRight + bars.right,
                baseRootBottom + bars.bottom
            )
            toolbarHeader.setPadding(
                toolbarHeader.paddingLeft,
                baseToolbarTop + bars.top,
                toolbarHeader.paddingRight,
                toolbarHeader.paddingBottom
            )
            val extraImeBottom = (ime.bottom - bars.bottom).coerceAtLeast(0)
            panelTerminal.setPadding(
                panelTerminal.paddingLeft,
                panelTerminal.paddingTop,
                panelTerminal.paddingRight,
                baseTerminalBottom + extraImeBottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(rootContainer)
    }

    private fun computeDesktopSafeInsets(insets: WindowInsetsCompat): IntArray {
        val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val hasApi = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        var rTL = 0
        var rTR = 0
        var rBL = 0
        var rBR = 0
        if (hasApi) {
            val platformInsets = insets.toWindowInsets()
            rTL = platformInsets?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius ?: 0
            rTR = platformInsets?.getRoundedCorner(RoundedCorner.POSITION_TOP_RIGHT)?.radius ?: 0
            rBL = platformInsets?.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT)?.radius ?: 0
            rBR = platformInsets?.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_RIGHT)?.radius ?: 0
        }
        val safe = DesktopResolutionScaler.computeSafeInsets(
            isLandscape = isLandscape,
            cutoutLeft = cutout.left,
            cutoutTop = cutout.top,
            cutoutRight = cutout.right,
            cutoutBottom = cutout.bottom,
            radiusTopLeft = rTL,
            radiusTopRight = rTR,
            radiusBottomLeft = rBL,
            radiusBottomRight = rBR,
            isCompactPhone = resources.configuration.smallestScreenWidthDp < 600,
            density = resources.displayMetrics.density,
            hasRoundedCornerApi = hasApi
        )
        return intArrayOf(safe.left, safe.top, safe.right, safe.bottom)
    }

    private fun applySystemBarsForCurrentTab() {
        val controller = WindowInsetsControllerCompat(window, rootContainer)
        if (currentTab == Tab.DESKTOP) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
            rootContainer.setPadding(0, 0, 0, 0)
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        ViewCompat.requestApplyInsets(rootContainer)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun initSubsystems() {
        desktopController = DesktopSurfaceController(
            context = this,
            onGpuReady = { gpuInfo ->
                runOnUiThread { onDesktopGpuReady(gpuInfo) }
            },
            onGpuError = { gpuInfo ->
                runOnUiThread { onDesktopGpuError(gpuInfo) }
            }
        ).apply {
            onLogicalResolutionChanged = { displayId, logicalW, logicalH ->
                runOnUiThread {
                    if (displayId == inputBridge.getDisplayId()) {
                        trackpadOverlay.setSurfaceSize(logicalW, logicalH)
                        inputBridge.setLogicalSize(logicalW, logicalH)
                        if (displayId == DesktopSurfaceController.PRIMARY_DISPLAY_ID) {
                            trackpadOverlay.resetZoom()
                        }
                    }
                }
            }
        }

        inputBridge = InputBridge(desktopController).apply {
            isComposingProvider = { lxImeView.isComposing() }
        }
        inputBridge.attachToSurfaceView(surfaceDesktop)
        surfaceDesktop.setOnTouchListener { _, event ->
            inputBridge.maybeCaptureOnHardwareMouseClick(surfaceDesktop, event)
        }
        surfaceDesktop.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            val w = right - left
            val h = bottom - top
            if (w > 0 && h > 0) {
                val activeDisplayId = inputBridge.getDisplayId()
                val logical = desktopController.getLogicalSize(activeDisplayId)
                if (logical != null) {
                    trackpadOverlay.setSurfaceSize(logical.first, logical.second)
                    inputBridge.setLogicalSize(logical.first, logical.second)
                } else if (activeDisplayId == DesktopSurfaceController.PRIMARY_DISPLAY_ID) {
                    trackpadOverlay.setSurfaceSize(w, h)
                }
            }
        }

        lxImeView.setSurfaceController(desktopController)
        trackpadOverlay.bind(desktopController, inputBridge, DesktopSurfaceController.PRIMARY_DISPLAY_ID)
        trackpadOverlay.onTouchModeChanged = { mode ->
            updateTouchModeButton(mode)
        }
        trackpadOverlay.onImeToggleRequested = {
            openDesktopIme()
        }
        trackpadOverlay.onKeyModeToggleRequested = {
            inputBridge.keyRoutingMode = if (inputBridge.keyRoutingMode == KeyRoutingMode.IME_MODE) {
                KeyRoutingMode.RAW_DIRECT_MODE
            } else {
                KeyRoutingMode.IME_MODE
            }
            updateKeyModeButton()
        }
        trackpadOverlay.onResetZoomRequested = {
            trackpadOverlay.resetZoom()
        }
        trackpadOverlay.onExternalDisplayClickRequested = {
            if (externalDisplayManager.hasExternalDisplay()) {
                externalDisplayManager.toggleExternalDisplayMode()
            } else {
                Toast.makeText(this, "连接 USB-C / DP 外接显示器后可自动扩展桌面", Toast.LENGTH_SHORT).show()
            }
        }
        trackpadOverlay.onSwitchToTerminalRequested = {
            selectTab(Tab.TERMINAL)
            if (rootfsManager.isInstalled() && !alpineSession.isRunning()) {
                startInteractiveShell(debugLoader = false)
            }
        }
        trackpadOverlay.onOpenSetupRequested = {
            openSettings()
        }
        trackpadOverlay.onExportDiagnosticsRequested = {
            exportAndShowDiagnostics()
        }

        clipboardSyncManager = ClipboardSyncManager(this, desktopController)

        externalDisplayManager = ExternalDisplayManager(
            activity = this,
            displayController = desktopController,
            primarySurfaceViewProvider = { surfaceDesktop },
            listener = object : ExternalDisplayManager.Listener {
                override fun onExternalDisplayConnected(display: Display, presentation: DesktopPresentation) {
                    runOnUiThread {
                        val extId = display.displayId
                        inputBridge.setDisplayId(extId)
                        trackpadOverlay.bind(desktopController, inputBridge, extId)
                        desktopController.getLogicalSize(extId)?.let { (lw, lh) ->
                            trackpadOverlay.setSurfaceSize(lw, lh)
                            inputBridge.setLogicalSize(lw, lh)
                        }
                        updateExternalDisplayPill(connected = true, displayName = display.name)
                        updateDesktopBanner()
                    }
                }

                override fun onExternalDisplayDisconnected(displayId: Int) {
                    runOnUiThread {
                        val primaryId = DesktopSurfaceController.PRIMARY_DISPLAY_ID
                        inputBridge.setDisplayId(primaryId)
                        trackpadOverlay.bind(desktopController, inputBridge, primaryId)
                        desktopController.getLogicalSize(primaryId)?.let { (lw, lh) ->
                            trackpadOverlay.setSurfaceSize(lw, lh)
                            inputBridge.setLogicalSize(lw, lh)
                        }
                        externalTouchpadControllerActive = false
                        updateExternalDisplayPill(connected = false)
                        updateDesktopBanner()
                    }
                }

                override fun onPrimaryControllerModeChanged(
                    touchpadControllerActive: Boolean,
                    mode: ExternalDisplayMode
                ) {
                    runOnUiThread {
                        externalTouchpadControllerActive = touchpadControllerActive
                        if (touchpadControllerActive) {
                            trackpadOverlay.setTouchMode(InputTouchMode.TRACKPAD)
                        }
                        updateExternalDisplayPill(
                            connected = externalDisplayManager.hasExternalDisplay(),
                            mode = mode
                        )
                        updateDesktopBanner()
                    }
                }

                override fun onExternalDisplayError(displayId: Int, reason: String) {
                    runOnUiThread {
                        Toast.makeText(
                            this@MainActivity,
                            "External display error ($displayId): $reason",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        )
    }

    private fun setupListeners() {
        btnSetup.setOnClickListener {
            openSettings()
        }

        btnSelfTest.setOnClickListener {
            selectTab(Tab.TERMINAL)
            if (!rootfsManager.isInstalled()) {
                bootstrapAlpine(runSelfTestAfter = true, debugLoader = false)
            } else {
                executeSelfTestSuite(debugLoader = false)
            }
        }

        btnDiagnostics.setOnClickListener {
            exportAndShowDiagnostics()
        }

        btnTabTerminal.setOnClickListener {
            selectTab(Tab.TERMINAL)
            if (rootfsManager.isInstalled() && !alpineSession.isRunning()) {
                startInteractiveShell(debugLoader = false)
            }
        }

        btnTabDesktop.setOnClickListener {
            bannerDismissedByUser = false
            selectTab(Tab.DESKTOP)
            ensureDesktopSessionStarted()
        }

        btnToggleTouchMode.setOnClickListener {
            val next = trackpadOverlay.toggleTouchMode()
            updateTouchModeButton(next)
        }

        btnToggleIme.setOnClickListener {
            openDesktopIme()
        }

        btnToggleKeyMode.setOnClickListener {
            inputBridge.keyRoutingMode = if (inputBridge.keyRoutingMode == KeyRoutingMode.IME_MODE) {
                KeyRoutingMode.RAW_DIRECT_MODE
            } else {
                KeyRoutingMode.IME_MODE
            }
            updateKeyModeButton()
        }

        btnResetZoom.setOnClickListener {
            trackpadOverlay.resetZoom()
        }

        tvExtDisplayPill.setOnClickListener {
            if (externalDisplayManager.hasExternalDisplay()) {
                externalDisplayManager.toggleExternalDisplayMode()
            } else {
                Toast.makeText(this, "Connect a USB-C DP Alt Mode monitor to use external display", Toast.LENGTH_SHORT).show()
            }
        }

        btnLaunchGuidedSetup.setOnClickListener {
            launchOnboarding()
        }

        btnRetryGpu.setOnClickListener {
            retryDesktopSession()
        }

        btnBannerDiagnostics.setOnClickListener {
            exportAndShowDiagnostics()
        }

        btnDismissBanner.setOnClickListener {
            bannerDismissedByUser = true
            cardDesktopBanner.visibility = View.GONE
        }

        findViewById<Button>(R.id.btnSend).setOnClickListener { sendInputCommand() }
        etCommand.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                sendInputCommand()
                true
            } else {
                false
            }
        }

        findViewById<Button>(R.id.btnQuickId).setOnClickListener { runOrSend("id") }
        findViewById<Button>(R.id.btnQuickUname).setOnClickListener { runOrSend("uname -a") }
        findViewById<Button>(R.id.btnQuickOs).setOnClickListener { runOrSend("cat /etc/os-release") }
        findViewById<Button>(R.id.btnQuickApk).setOnClickListener { runOrSend("apk update") }
        findViewById<Button>(R.id.btnQuickBench).setOnClickListener { runOrSendBenchmark() }
        findViewById<Button>(R.id.btnQuickClear).setOnClickListener {
            outputBuffer.clear()
            tvOutput.text = ""
        }
    }

    private fun selectTab(tab: Tab) {
        currentTab = tab
        val isDesktop = (tab == Tab.DESKTOP)
        toolbarHeader.visibility = if (isDesktop) View.GONE else View.VISIBLE
        toolbarDivider.visibility = if (isDesktop) View.GONE else View.VISIBLE
        panelDesktop.visibility = if (isDesktop) View.VISIBLE else View.GONE
        panelTerminal.visibility = if (isDesktop) View.GONE else View.VISIBLE
        scrollDesktopControls.visibility = if (isDesktop) View.VISIBLE else View.GONE

        if (isDesktop) {
            rootContainer.setBackgroundColor(Color.BLACK)
            panelDesktop.setBackgroundColor(Color.BLACK)
        } else {
            rootContainer.setBackgroundColor(ContextCompat.getColor(this, R.color.bg_root))
            panelDesktop.setPadding(0, 0, 0, 0)
        }

        styleTabButton(btnTabDesktop, active = isDesktop)
        styleTabButton(btnTabTerminal, active = !isDesktop)
        applySystemBarsForCurrentTab()

        if (!isDesktop) {
            inputBridge.releaseAllPressedKeys()
            inputBridge.releasePointerCapture(surfaceDesktop)
        } else {
            updateDesktopBanner()
        }
        updateRootfsStatus()
    }

    private fun styleTabButton(button: MaterialButton, active: Boolean) {
        val accent = ContextCompat.getColor(this, R.color.accent_cyan)
        val onAccent = ContextCompat.getColor(this, R.color.text_on_accent)
        val textIdle = ContextCompat.getColor(this, R.color.text_secondary)
        val bgIdle = ContextCompat.getColor(this, R.color.bg_elevated)
        val strokeIdle = ContextCompat.getColor(this, R.color.border_subtle)

        if (active) {
            button.setBackgroundColor(accent)
            button.setTextColor(onAccent)
            button.strokeWidth = 0
        } else {
            button.setBackgroundColor(bgIdle)
            button.setTextColor(textIdle)
            button.strokeWidth = resources.displayMetrics.density.toInt().coerceAtLeast(1)
            button.setStrokeColor(android.content.res.ColorStateList.valueOf(strokeIdle))
        }
    }

    private fun openSettings() {
        val gpuJson = if (desktopController.isSessionActive()) {
            PocketLxDisplayNative.nativeGetGpuInfoJson(desktopController.getNativeHandle())
        } else {
            lastGpuJson
        }
        val intent = Intent(this, SettingsActivity::class.java).apply {
            putExtra(SettingsActivity.EXTRA_FROM_MAIN, true)
            putExtra(SettingsActivity.EXTRA_LAST_GPU_JSON, gpuJson)
        }
        settingsLauncher.launch(intent)
    }

    private fun launchOnboarding(startStep: Int = 0) {
        preOnboardingUbuntuExtractedAt =
            RootfsManifest.readFrom(rootfsManager.ubuntuRootfsDir)?.extractedAt ?: -1L
        val intent = Intent(this, OnboardingActivity::class.java).apply {
            if (startStep > 0) {
                putExtra(OnboardingActivity.EXTRA_START_STEP, startStep)
            }
        }
        onboardingLauncher.launch(intent)
    }

    private fun teardownDesktopSession() {
        ubuntuSessionGeneration++
        ubuntuSessionStarting = false
        inputBridge.releaseAllPressedKeys()
        ubuntuSession.stop()
        clipboardSyncManager.stop()
        externalDisplayManager.stop()
        desktopController.destroy()
        desktopSurfaceBound = false
        lastGpuInfo = null
        lastGpuError = null
        lastGpuJson = ""
    }

    private fun handleOnboardingResult(resultCode: Int, data: Intent?) {
        updateRootfsStatus()
        val currentExtractedAt =
            RootfsManifest.readFrom(rootfsManager.ubuntuRootfsDir)?.extractedAt ?: -1L
        val rootfsWasSwapped =
            currentExtractedAt != -1L && currentExtractedAt != preOnboardingUbuntuExtractedAt
        val socketsMissing = desktopController.isSessionActive() && (
            !File(
                rootfsManager.ubuntuRootfsDir,
                DesktopSurfaceController.DEFAULT_WAYLAND_SOCKET_REL
            ).exists() ||
                !File(
                    rootfsManager.ubuntuRootfsDir,
                    DesktopSurfaceController.DEFAULT_GPU_SOCKET_REL
                ).exists()
            )

        if (resultCode == RESULT_OK) {
            val mode = data?.getStringExtra(OnboardingActivity.EXTRA_LAUNCH_MODE)
                ?: OnboardingActivity.MODE_UBUNTU
            if (mode == OnboardingActivity.MODE_ALPINE) {
                if ((rootfsWasSwapped || socketsMissing) &&
                    (desktopController.isSessionActive() || ubuntuSession.isRunning())
                ) {
                    teardownDesktopSession()
                }
                selectTab(Tab.TERMINAL)
                if (!rootfsManager.isInstalled()) {
                    bootstrapAlpine(runSelfTestAfter = false, debugLoader = false)
                } else if (!alpineSession.isRunning()) {
                    startInteractiveShell(debugLoader = false)
                }
            } else {
                if (desktopController.isSessionActive() ||
                    ubuntuSession.isRunning() ||
                    rootfsWasSwapped ||
                    socketsMissing
                ) {
                    teardownDesktopSession()
                }
                bannerDismissedByUser = false
                selectTab(Tab.DESKTOP)
                ensureDesktopSessionStarted()
            }
        } else {
            if ((rootfsWasSwapped || socketsMissing) &&
                (desktopController.isSessionActive() || ubuntuSession.isRunning())
            ) {
                teardownDesktopSession()
                if (currentTab == Tab.DESKTOP) {
                    ensureDesktopSessionStarted()
                }
            }
            updateDesktopBanner()
        }
    }

    private fun ensureDesktopSessionStarted() {
        if (desktopController.isSessionActive()) {
            val waylandOk = File(
                rootfsManager.ubuntuRootfsDir,
                DesktopSurfaceController.DEFAULT_WAYLAND_SOCKET_REL
            ).exists()
            val gpuOk = File(
                rootfsManager.ubuntuRootfsDir,
                DesktopSurfaceController.DEFAULT_GPU_SOCKET_REL
            ).exists()
            if (!waylandOk || !gpuOk) {
                Log.w(TAG, "Desktop sockets missing in ubuntuRootfsDir; recreating desktop session")
                teardownDesktopSession()
            }
        }
        val sessionReady = desktopController.startSessionForRootfs(rootfsManager.ubuntuRootfsDir)
        if (!sessionReady) {
            return
        }
        clipboardSyncManager.start()
        externalDisplayManager.start()

        if (!desktopSurfaceBound) {
            desktopSurfaceBound = true
            desktopController.bindSurfaceView(surfaceDesktop)
        }
        updateDesktopBanner()
    }

    private fun retryDesktopSession() {
        lastGpuError = null
        bannerDismissedByUser = false
        desktopSurfaceBound = false
        desktopController.unbindSurfaceView(DesktopSurfaceController.PRIMARY_DISPLAY_ID)
        ensureDesktopSessionStarted()
    }

    private fun onDesktopGpuReady(gpuInfo: GpuInfo) {
        lastGpuInfo = gpuInfo
        lastGpuError = null
        if (desktopController.isSessionActive()) {
            lastGpuJson = PocketLxDisplayNative.nativeGetGpuInfoJson(desktopController.getNativeHandle())
        }

        val gpuLabel = when (gpuInfo.backend.lowercase()) {
            "vulkan" -> "Vulkan"
            "gles32" -> "GLES3.2"
            else -> gpuInfo.backend
        }
        applyBadgeStyle(
            tvGpuBadge,
            text = gpuLabel,
            textColorRes = R.color.accent_green,
            bgColorRes = R.color.badge_ok_bg
        )

        val activeDisplayId = inputBridge.getDisplayId()
        val logical = desktopController.getLogicalSize(activeDisplayId)
        if (logical != null) {
            trackpadOverlay.setSurfaceSize(logical.first, logical.second)
            inputBridge.setLogicalSize(logical.first, logical.second)
        } else if (surfaceDesktop.width > 0 && surfaceDesktop.height > 0) {
            trackpadOverlay.setSurfaceSize(surfaceDesktop.width, surfaceDesktop.height)
        }

        if (autoDesktopSmoke && !smokeLogged) {
            smokeLogged = true
            Log.i(
                TAG,
                "DESKTOP_SMOKE gpu=${gpuInfo.backend} hw=${gpuInfo.isHardwareAccelerated()} vendor=${gpuInfo.vendor}"
            )
        }

        updateRootfsStatus()
        updateDesktopBanner()

        if (rootfsManager.isUbuntuInstalled() && !ubuntuSession.isRunning() && !ubuntuSessionStarting) {
            startUbuntuDesktop()
        }
    }

    private fun onDesktopGpuError(gpuInfo: GpuInfo) {
        lastGpuError = gpuInfo
        lastGpuInfo = null
        lastGpuJson = """{"backend":"${gpuInfo.backend}","active":false,"error":"${gpuInfo.error.replace("\"", "'")}"}"""
        bannerDismissedByUser = false

        applyBadgeStyle(
            tvGpuBadge,
            text = "GPU Error",
            textColorRes = R.color.accent_red,
            bgColorRes = R.color.badge_err_bg
        )

        Log.e(TAG, "Hardware GPU presenter error (CPU fallback forbidden): ${gpuInfo.error}")
        updateRootfsStatus()
        updateDesktopBanner()
    }

    private fun startUbuntuDesktop() {
        ubuntuSessionStarting = true
        val sessionGen = ++ubuntuSessionGeneration
        val selectedAptId = OnboardingPrefs.getSelectedAptMirrorId(this)
        val aptMirror = MirrorConfig.DEFAULT_APT_MIRRORS.firstOrNull { it.id == selectedAptId }
            ?: MirrorConfig.DEFAULT_APT_MIRROR
        val uiScaleMode = PocketLxSettings.getUiScaleMode(this)
        val gpuMode = PocketLxSettings.getGpuRenderMode(this)
        val verboseLog = PocketLxSettings.isVerboseSessionLogEnabled(this)
        val scaled = desktopController.getScaledResolution(DesktopSurfaceController.PRIMARY_DISPLAY_ID)
            ?: DesktopResolutionScaler.compute(
                physicalWidth = surfaceDesktop.width.coerceAtLeast(1080),
                physicalHeight = surfaceDesktop.height.coerceAtLeast(1920),
                dpi = resources.displayMetrics.densityDpi,
                uiScaleOverride = uiScaleMode.scaleOverride
            )

        executor.execute {
            try {
                rootfsManager.ensureUbuntuConfig(
                    aptMirror = aptMirror,
                    uiScale = scaled.uiScale,
                    xftDpi = scaled.xftDpi
                )
            } catch (t: Throwable) {
                Log.w(TAG, "ensureUbuntuConfig warning: ${t.message}")
            }

            if (!svgLoaderRepairAttempted && !rootfsManager.hasSvgPixbufLoader()) {
                svgLoaderRepairAttempted = true
                Log.i(TAG, "SVG pixbuf loader missing in Ubuntu rootfs; installing librsvg2-common...")
                try {
                    val repairCmd =
                        "DEBIAN_FRONTEND=noninteractive apt-get update -qq -o APT::Sandbox::User=root -o Acquire::http::Timeout=8 -o Acquire::Retries=1 && " +
                            "DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends -o APT::Sandbox::User=root -o Acquire::http::Timeout=10 -o Acquire::Retries=1 librsvg2-common && " +
                            "(for ql in /usr/lib/*/gdk-pixbuf-2.0/gdk-pixbuf-query-loaders; do [ -x \"\$ql\" ] && \"\$ql\" --update-cache; done)"
                    val (rc, out) = ubuntuSession.runCommandBlocking(repairCmd, timeoutMs = 35_000L)
                    Log.i(
                        TAG,
                        "librsvg2-common repair finished rc=$rc hasSvgLoader=${rootfsManager.hasSvgPixbufLoader()} out=${out.takeLast(240)}"
                    )
                } catch (t: Throwable) {
                    Log.w(TAG, "librsvg2-common repair failed: ${t.message}")
                }
            }

            runOnUiThread {
                if (sessionGen != ubuntuSessionGeneration) return@runOnUiThread
                val installedDesktop = rootfsManager.getInstalledUbuntuDesktop()
                val ok = ubuntuSession.startUbuntuDesktopSession(
                    ubuntuRootfsPath = rootfsManager.ubuntuRootfsDir.absolutePath,
                    config = DesktopLaunchConfig(
                        uiScale = scaled.uiScale,
                        desktop = installedDesktop,
                        gpuMode = gpuMode
                    ),
                    onOutput = { chunk ->
                        val trimmed = chunk.trim()
                        if (trimmed.isNotEmpty()) {
                            Log.d(TAG, "[UbuntuDesktop] $trimmed")
                        }
                    },
                    onExit = { code ->
                        runOnUiThread {
                            if (sessionGen != ubuntuSessionGeneration) return@runOnUiThread
                            ubuntuSessionStarting = false
                            Log.w(TAG, "Ubuntu desktop session exited with code $code")
                            updateRootfsStatus()
                            if (currentTab == Tab.DESKTOP) {
                                Toast.makeText(
                                    this,
                                    "Ubuntu desktop exited ($code)",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    },
                    debugLog = verboseLog
                )
                ubuntuSessionStarting = false
                if (!ok) {
                    Log.e(TAG, "Failed to launch Ubuntu desktop session")
                    Toast.makeText(this, "Failed to start Ubuntu desktop session", Toast.LENGTH_LONG).show()
                } else {
                    Log.i(TAG, "Ubuntu 24.04 ${installedDesktop.shortName} GPU desktop session started")
                }
                updateRootfsStatus()
            }
        }
    }

    private fun updateDesktopBanner() {
        if (currentTab != Tab.DESKTOP) {
            cardDesktopBanner.visibility = View.GONE
            return
        }

        val gpuErr = lastGpuError
        if (gpuErr != null) {
            cardDesktopBanner.visibility = View.VISIBLE
            tvDesktopBannerTitle.text = getString(R.string.ws_banner_gpu_error_title)
            tvDesktopBannerTitle.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
            tvDesktopInfo.text = "${gpuErr.error}\nCPU software fallback is disabled by design."
            btnLaunchGuidedSetup.visibility = View.GONE
            btnRetryGpu.visibility = View.VISIBLE
            btnBannerDiagnostics.visibility = View.VISIBLE
            btnDismissBanner.visibility = View.VISIBLE
            return
        }

        if (!rootfsManager.isUbuntuInstalled()) {
            if (bannerDismissedByUser) {
                cardDesktopBanner.visibility = View.GONE
                return
            }
            cardDesktopBanner.visibility = View.VISIBLE
            tvDesktopBannerTitle.text = getString(R.string.ws_banner_ubuntu_missing_title)
            tvDesktopBannerTitle.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(dm)
            val gpuLine = lastGpuInfo?.let { "GPU Ready: ${it.backend.uppercase()} (${it.device})" }
                ?: "Wayland + GPU presenter ready"
            tvDesktopInfo.text = "$gpuLine\nDisplay: ${dm.widthPixels}x${dm.heightPixels} @ ${dm.densityDpi}dpi"
            btnLaunchGuidedSetup.visibility = View.VISIBLE
            btnRetryGpu.visibility = View.GONE
            btnBannerDiagnostics.visibility = View.GONE
            btnDismissBanner.visibility = View.VISIBLE
            return
        }

        if (externalDisplayManager.hasExternalDisplay() && externalTouchpadControllerActive && !bannerDismissedByUser) {
            cardDesktopBanner.visibility = View.VISIBLE
            tvDesktopBannerTitle.text = "External Display Active · Touchpad Controller"
            tvDesktopBannerTitle.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
            tvDesktopInfo.text = "XFCE4 desktop is presented on external monitor (displayId=${externalDisplayManager.getActiveExternalDisplayId()}).\nUse this screen as a multi-touch trackpad or tap DP pill to mirror."
            btnLaunchGuidedSetup.visibility = View.GONE
            btnRetryGpu.visibility = View.GONE
            btnBannerDiagnostics.visibility = View.GONE
            btnDismissBanner.visibility = View.VISIBLE
            return
        }

        cardDesktopBanner.visibility = View.GONE
    }

    private fun updateRootfsStatus() {
        val alpineOk = rootfsManager.isInstalled()
        val ubuntuOk = rootfsManager.isUbuntuInstalled()
        val gpu = lastGpuInfo

        if (currentTab == Tab.DESKTOP) {
            val desktopName = rootfsManager.getInstalledUbuntuDesktop().shortName
            tvStatus.text = when {
                lastGpuError != null -> "GPU 初始化失败 · 请导出诊断"
                ubuntuOk && ubuntuSession.isRunning() && gpu != null ->
                    "Ubuntu 24.04 $desktopName · ${gpu.backend.uppercase()} (${gpu.vendor.ifBlank { gpu.device }})"
                ubuntuOk && gpu != null ->
                    "Ubuntu 24.04 $desktopName 就绪 · ${gpu.backend.uppercase()}"
                ubuntuOk ->
                    "Ubuntu 24.04 $desktopName 已安装 · 正在连接桌面"
                else ->
                    "尚未安装 Ubuntu 桌面 · 点击设置开始安装"
            }
        } else {
            val desktopName = rootfsManager.getInstalledUbuntuDesktop().shortName
            tvStatus.text = when {
                alpineOk && ubuntuOk -> "Alpine ${RootfsManager.ALPINE_VERSION} · Ubuntu 24.04 $desktopName 已就绪"
                alpineOk -> "Alpine ${RootfsManager.ALPINE_VERSION} 已就绪"
                ubuntuOk -> "Ubuntu 24.04 $desktopName 已就绪 · 点击自检安装 Alpine"
                else -> "尚未安装系统 · 点击设置开始"
            }
        }

        if (lastGpuError == null && gpu == null) {
            val label = if (ubuntuOk) "GPU Ready" else getString(R.string.ws_gpu_alpine)
            applyBadgeStyle(
                tvGpuBadge,
                text = label,
                textColorRes = R.color.accent_cyan,
                bgColorRes = R.color.badge_neutral_bg
            )
        }
    }

    private fun updateTouchModeButton(mode: InputTouchMode) {
        val isTrackpad = (mode == InputTouchMode.TRACKPAD)
        btnToggleTouchMode.text = getString(
            if (isTrackpad) R.string.ws_ctrl_trackpad else R.string.ws_ctrl_touch
        )
        btnToggleTouchMode.setTextColor(
            ContextCompat.getColor(this, if (isTrackpad) R.color.accent_cyan else R.color.accent_amber)
        )
    }

    private fun updateKeyModeButton() {
        val isIme = (inputBridge.keyRoutingMode == KeyRoutingMode.IME_MODE)
        btnToggleKeyMode.text = getString(
            if (isIme) R.string.ws_ctrl_key_ime else R.string.ws_ctrl_key_raw
        )
        btnToggleKeyMode.setTextColor(
            ContextCompat.getColor(this, if (isIme) R.color.text_primary else R.color.accent_amber)
        )
        trackpadOverlay.updateHudKeyMode(raw = !isIme)
    }

    private fun updateExternalDisplayPill(
        connected: Boolean,
        displayName: String? = null,
        mode: ExternalDisplayMode = externalDisplayManager.externalDisplayMode
    ) {
        if (!connected) {
            val label = getString(R.string.ws_ext_display_off)
            applyBadgeStyle(
                tvExtDisplayPill,
                text = label,
                textColorRes = R.color.text_secondary,
                bgColorRes = R.color.badge_neutral_bg
            )
            trackpadOverlay.updateHudExternalDisplay(label, connected = false)
        } else {
            val shortMode = if (mode == ExternalDisplayMode.TOUCHPAD_CONTROLLER) "触控板" else "镜像"
            val label = "外接:$shortMode"
            applyBadgeStyle(
                tvExtDisplayPill,
                text = label,
                textColorRes = R.color.accent_green,
                bgColorRes = R.color.badge_ok_bg
            )
            trackpadOverlay.updateHudExternalDisplay(label, connected = true)
        }
    }

    private fun applyBadgeStyle(
        view: TextView,
        text: String,
        textColorRes: Int,
        bgColorRes: Int
    ) {
        view.text = text
        view.setTextColor(ContextCompat.getColor(this, textColorRes))
        val radiusPx = resources.displayMetrics.density * 6f
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(ContextCompat.getColor(this@MainActivity, bgColorRes))
        }
    }

    private fun openDesktopIme() {
        inputBridge.releasePointerCapture(surfaceDesktop)
        lxImeView.showIme()
    }

    private fun exportAndShowDiagnostics() {
        btnDiagnostics.isEnabled = false
        val rootfsForLogs = if (rootfsManager.ubuntuRootfsDir.exists()) {
            rootfsManager.ubuntuRootfsDir
        } else {
            rootfsManager.rootfsDir
        }
        val gpuJson = if (desktopController.isSessionActive()) {
            PocketLxDisplayNative.nativeGetGpuInfoJson(desktopController.getNativeHandle())
        } else {
            lastGpuJson
        }

        executor.execute {
            val result = DiagnosticsExporter.exportBundle(applicationContext, rootfsForLogs, gpuJson)
            runOnUiThread {
                btnDiagnostics.isEnabled = true
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { file ->
                    val location = DiagnosticsExporter.getDisplayLocation(file)
                    AlertDialog.Builder(this)
                        .setTitle("Diagnostics Exported")
                        .setMessage("Saved diagnostics bundle to:\n$location\n\nIncludes PocketLX* logcat, GPU probe JSON, rootfs/socket status, and session logs.")
                        .setPositiveButton("Share") { _, _ ->
                            DiagnosticsExporter.shareBundle(this, file)
                        }
                        .setNeutralButton("Copy") { _, _ ->
                            val copied = DiagnosticsExporter.copyReportToClipboard(this, file)
                            Toast.makeText(
                                this,
                                if (copied) "Copied diagnostics to clipboard" else "Copy failed",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        .setNegativeButton("GitHub Issue") { _, _ ->
                            DiagnosticsExporter.openGitHubIssue(this)
                        }
                        .show()
                }.onFailure { err ->
                    Toast.makeText(
                        this,
                        "Failed to export diagnostics: ${err.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun sendInputCommand() {
        val cmd = etCommand.text.toString().trim()
        if (cmd.isEmpty()) return
        etCommand.text.clear()
        runOrSend(cmd)
    }

    private fun runOrSend(cmd: String) {
        if (!rootfsManager.isInstalled()) {
            appendLine("[Warn] Please tap 'Self-Test' or 'Setup' first to install Alpine rootfs.")
            return
        }
        if (alpineSession.isRunning()) {
            alpineSession.sendLine(cmd)
        } else {
            appendLine("$ $cmd")
            executor.execute {
                val (code, out) = alpineSession.runCommandBlocking(cmd)
                runOnUiThread {
                    if (out.isNotEmpty()) appendRaw(out)
                    if (!out.endsWith("\n")) appendLine("")
                    appendLine("[exit=$code]")
                }
            }
        }
    }

    private fun runOrSendBenchmark() {
        if (!rootfsManager.isInstalled()) {
            appendLine("[Warn] Install Alpine rootfs first.")
            return
        }
        appendLine("=== Running Syscall Benchmark (5,000 iterations) ===")
        executor.execute {
            val benchCmd = """
                i=0
                while [ ${'$'}i -lt 5000 ]; do
                    test -e /etc/os-release
                    i=${'$'}((i + 1))
                done
                echo DONE_5000
            """.trimIndent()
            val t0 = System.currentTimeMillis()
            val (code, out) = alpineSession.runCommandBlocking(benchCmd)
            val dt = System.currentTimeMillis() - t0
            Log.i(TAG, "BENCH exit=$code wall_ms=$dt out=${out.trim()}")
            runOnUiThread {
                appendRaw(out)
                appendLine("[benchmark exit=$code, wall=${dt}ms for 5000 stat iterations]")
            }
        }
    }

    private fun bootstrapAlpine(runSelfTestAfter: Boolean, debugLoader: Boolean) {
        btnSetup.isEnabled = false
        btnSelfTest.isEnabled = false
        progressBar.visibility = View.VISIBLE
        progressBar.progress = 0
        appendLine("[Setup] Installing Alpine ${RootfsManager.ALPINE_VERSION} (${GuestArch.host().alpineArch})...")
        Log.i(TAG, "Starting Alpine bootstrap")

        executor.execute {
            try {
                rootfsManager.installAlpine { stage, pct ->
                    runOnUiThread {
                        tvStatus.text = stage
                        progressBar.progress = pct
                    }
                }
                runOnUiThread {
                    progressBar.visibility = View.GONE
                    btnSetup.isEnabled = true
                    btnSelfTest.isEnabled = true
                    updateRootfsStatus()
                    appendLine("[Setup] Alpine ${RootfsManager.ALPINE_VERSION} installed successfully!")
                    if (runSelfTestAfter) {
                        executeSelfTestSuite(debugLoader)
                    } else {
                        startInteractiveShell(debugLoader)
                    }
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Alpine bootstrap failed", e)
                runOnUiThread {
                    progressBar.visibility = View.GONE
                    btnSetup.isEnabled = true
                    btnSelfTest.isEnabled = true
                    tvStatus.text = "Setup failed"
                    appendLine("[ERROR] Setup failed: ${e.message}")
                }
            }
        }
    }

    private fun startInteractiveShell(debugLoader: Boolean) {
        appendLine("[Shell] Launching /bin/sh inside Alpine rootfs...")
        val ok = alpineSession.startShell(
            onOutput = { chunk ->
                runOnUiThread { appendRaw(chunk) }
            },
            onExit = { code ->
                runOnUiThread {
                    appendLine("\n[Shell exited with code $code]")
                }
            },
            debugLog = debugLoader
        )
        if (!ok) {
            appendLine("[ERROR] Failed to spawn /bin/sh via liblxloader.so")
            Log.e(TAG, "startShell failed")
        }
    }

    private fun executeSelfTestSuite(debugLoader: Boolean) {
        btnSelfTest.isEnabled = false
        appendLine("")
        appendLine("========== PocketLX M1 Self-Test Suite ==========")
        Log.i(TAG, "SELFTEST_BEGIN")

        executor.execute {
            alpineSession.stop()
            val tests = listOf(
                Triple("T1_ID", "id", "uid=0(root) gid=0(root)"),
                Triple("T2_OS_RELEASE", "cat /etc/os-release", "3.21"),
                Triple("T3_PWD_LS", "pwd && ls /", "bin"),
                Triple("T4_PIPE_FORK", "/bin/sh -c 'ls /bin | wc -l'", ""),
                Triple(
                    "T5_SHEBANG",
                    "printf '#!/bin/sh\\necho POCKETLX_OK\\n' > /tmp/test.sh && chmod +x /tmp/test.sh && /tmp/test.sh",
                    "POCKETLX_OK"
                ),
                Triple(
                    "T6_SYMLINK_PROC",
                    "readlink /etc/os-release && ls -d /proc/self /dev/null /dev/shm",
                    "os-release"
                ),
                Triple(
                    "T7_BENCH_5000",
                    "i=0; while [ \$i -lt 5000 ]; do test -e /etc/os-release; i=\$((i+1)); done; echo DONE_5000",
                    "DONE_5000"
                )
            )

            var passed = 0
            for ((name, cmd, expect) in tests) {
                val t0 = System.currentTimeMillis()
                val (code, rawOut) = alpineSession.runCommandBlocking(cmd, debugLog = debugLoader)
                val dt = System.currentTimeMillis() - t0
                val clean = rawOut.trim()
                val ok = (code == 0) && (expect.isEmpty() || clean.contains(expect)) &&
                    !(name == "T4_PIPE_FORK" && (clean.toIntOrNull() ?: 0) <= 0)
                if (ok) passed++

                val tag = if (ok) "PASS" else "FAIL"
                val summary = "[$tag] $name (exit=$code, ${dt}ms): ${clean.replace("\n", " | ")}"
                Log.i(TAG, "SELFTEST $summary")
                runOnUiThread { appendLine(summary) }
            }

            val finalMsg = "SELFTEST_DONE passed=$passed/${tests.size}"
            Log.i(TAG, finalMsg)
            runOnUiThread {
                appendLine("========== $finalMsg ==========")
                appendLine("")
                btnSelfTest.isEnabled = true
                startInteractiveShell(debugLoader = false)
            }
        }
    }

    private fun appendLine(line: String) {
        appendRaw(line + "\n")
    }

    private fun appendRaw(text: String) {
        val cleaned = ANSI_REGEX.replace(text, "").replace("\r", "")
        outputBuffer.append(cleaned)
        if (outputBuffer.length > MAX_OUTPUT_CHARS) {
            outputBuffer.delete(0, outputBuffer.length - MAX_OUTPUT_CHARS)
        }
        tvOutput.text = outputBuffer.toString()
        scrollTerminal.post {
            scrollTerminal.fullScroll(View.FOCUS_DOWN)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        ViewCompat.requestApplyInsets(rootContainer)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            inputBridge.releaseAllPressedKeys()
        } else {
            applySystemBarsForCurrentTab()
        }
        clipboardSyncManager.onHostWindowFocusChanged(hasFocus)
    }

    override fun onPause() {
        inputBridge.releaseAllPressedKeys()
        super.onPause()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (currentTab == Tab.DESKTOP && desktopController.isSessionActive()) {
            if (inputBridge.handleKeyEvent(event)) {
                return true
            }
            val handled = super.dispatchKeyEvent(event)
            if (!handled && !lxImeView.hasFocus() &&
                (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP)
            ) {
                val linuxCode = KeycodeMap.toLinuxKeycode(event.keyCode)
                if (linuxCode != KeycodeMap.KEY_RESERVED) {
                    val mods = KeycodeMap.buildModifierMask(event) or inputBridge.stickyModifierMask
                    desktopController.injectKey(linuxCode, event.action == KeyEvent.ACTION_DOWN, mods)
                    return true
                }
            }
            return handled
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        inputBridge.releaseAllPressedKeys()
        alpineSession.stop()
        ubuntuSession.stop()
        clipboardSyncManager.stop()
        externalDisplayManager.stop()
        desktopController.destroy()
        executor.shutdownNow()
        super.onDestroy()
    }
}
