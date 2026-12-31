package io.github.wkbin.pocketlx.desktop

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.hardware.input.InputManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.RoundedCorner
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import io.github.wkbin.pocketlx.DesktopLaunchConfig
import io.github.wkbin.pocketlx.MainActivity
import io.github.wkbin.pocketlx.PocketLxSession
import io.github.wkbin.pocketlx.R
import io.github.wkbin.pocketlx.RootfsManager
import io.github.wkbin.pocketlx.camera.HostCameraBridge
import io.github.wkbin.pocketlx.clipboard.ClipboardSyncManager
import io.github.wkbin.pocketlx.container.ContainerKeepAliveService
import io.github.wkbin.pocketlx.container.ContainerMonitorDialog
import io.github.wkbin.pocketlx.container.ContainerRuntimeManager
import io.github.wkbin.pocketlx.container.ContainerStore
import io.github.wkbin.pocketlx.container.HeadlessServiceManager
import io.github.wkbin.pocketlx.container.LinuxContainer
import io.github.wkbin.pocketlx.network.ContainerNetworkConfigHelper
import io.github.wkbin.pocketlx.display.DesktopResolutionScaler
import io.github.wkbin.pocketlx.display.DesktopSurfaceController
import io.github.wkbin.pocketlx.display.GpuDiagnostics
import io.github.wkbin.pocketlx.display.GpuInfo
import io.github.wkbin.pocketlx.display.PocketLxDisplayNative
import io.github.wkbin.pocketlx.extdisplay.DesktopPresentation
import io.github.wkbin.pocketlx.extdisplay.ExternalDisplayManager
import io.github.wkbin.pocketlx.extdisplay.ExternalDisplayMode
import io.github.wkbin.pocketlx.extdisplay.ExternalTouchpadDeckView
import io.github.wkbin.pocketlx.ime.LxImeInputView
import io.github.wkbin.pocketlx.input.InputBridge
import io.github.wkbin.pocketlx.input.InputTouchMode
import io.github.wkbin.pocketlx.input.KeyRoutingMode
import io.github.wkbin.pocketlx.input.KeycodeMap
import io.github.wkbin.pocketlx.input.VirtualTrackpadOverlay
import io.github.wkbin.pocketlx.onboarding.DiagnosticsExporter
import io.github.wkbin.pocketlx.root.RootEngineManager
import io.github.wkbin.pocketlx.rootfs.DesktopEnvironment
import io.github.wkbin.pocketlx.rootfs.MirrorConfig
import io.github.wkbin.pocketlx.settings.ContainerEngine
import io.github.wkbin.pocketlx.settings.GpuRenderMode
import io.github.wkbin.pocketlx.settings.PocketLxSettings
import io.github.wkbin.pocketlx.shell.ContainerShellActivity
import io.github.wkbin.pocketlx.storage.SharedStorageHelper
import io.github.wkbin.pocketlx.telemetry.HostBatteryBridge
import io.github.wkbin.pocketlx.ui.PocketLxSplashView
import java.io.File
import java.util.concurrent.Executors

class DesktopActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "PocketLX_Desktop"
        const val EXTRA_CONTAINER_ID = "extra_container_id"
        private const val BACK_DIALOG_DEBOUNCE_MS = 400L
    }

    private lateinit var containerStore: ContainerStore
    private lateinit var rootfsManager: RootfsManager
    private lateinit var container: LinuxContainer
    private lateinit var containerRootfsDir: File
    private lateinit var guestSession: PocketLxSession
    private val executor = Executors.newSingleThreadExecutor()

    private lateinit var desktopController: DesktopSurfaceController
    private lateinit var inputBridge: InputBridge
    private lateinit var clipboardSyncManager: ClipboardSyncManager
    private lateinit var externalDisplayManager: ExternalDisplayManager
    private var hostBatteryBridge: HostBatteryBridge? = null
    private var hostCameraBridge: HostCameraBridge? = null

    private lateinit var desktopRoot: FrameLayout
    private lateinit var surfaceDesktop: SurfaceView
    private lateinit var lxImeView: LxImeInputView
    private lateinit var externalTouchpadDeck: ExternalTouchpadDeckView
    private lateinit var trackpadOverlay: VirtualTrackpadOverlay
    private lateinit var splashOverlay: PocketLxSplashView
    private lateinit var cardDesktopBanner: MaterialCardView
    private lateinit var tvDesktopBannerTitle: TextView
    private lateinit var tvDesktopInfo: TextView
    private lateinit var btnRetryGpu: MaterialButton
    private lateinit var btnBannerDiagnostics: MaterialButton
    private lateinit var btnDismissBanner: MaterialButton

    private var desktopSurfaceBound = false
    private var sessionStarting = false
    private var svgLoaderRepairAttempted = false
    private var bannerDismissedByUser = false
    private var lastGpuInfo: GpuInfo? = null
    private var lastGpuError: GpuInfo? = null
    private var lastGpuJson: String = ""
    private var autoDesktopSmoke = false
    private var smokeLogged = false
    private var sessionGeneration = 0
    private var pendingAutoLaunchExec: String? = null
    private var desktopShellStarted = false
    private var desktopStartupLaunched = false

    private val splashHandler = Handler(Looper.getMainLooper())
    private var splashDismissRunnable: Runnable? = null
    private var splashTimeoutRunnable: Runnable? = null
    private var desktopBackDialog: AlertDialog? = null
    private var diagnosticsDialog: AlertDialog? = null
    private var lastBackDialogEventMs: Long = 0L
    private var savedScreenBrightness: Float = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    private var inputManager: InputManager? = null
    private var pointerCaptureHintShown = false

    private val inputDeviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) {
            Log.i(TAG, "Input device added: id=$deviceId")
        }

        override fun onInputDeviceRemoved(deviceId: Int) {
            Log.i(TAG, "Input device removed: id=$deviceId")
            runOnUiThread { inputBridge.releaseAllPressedKeys() }
        }

        override fun onInputDeviceChanged(deviceId: Int) = Unit
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_MUSIC

        containerStore = ContainerStore(this)
        containerStore.migrateLegacyIfNeeded()
        rootfsManager = RootfsManager(this)

        val resolved = resolveTargetContainer(intent)
        if (resolved == null) {
            Toast.makeText(this, R.string.desktop_no_container, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        container = resolved
        requestedOrientation = container.orientationMode.activityOrientation
        containerRootfsDir = containerStore.rootfsDir(container.id)
        guestSession = createGuestSession(container, containerRootfsDir, notifyFallback = true)
        autoDesktopSmoke = intent.getBooleanExtra("auto_desktop_smoke", false)
        pendingAutoLaunchExec = intent.getStringExtra(MainActivity.EXTRA_AUTO_LAUNCH_EXEC)
            ?.takeIf { it.isNotBlank() }

        setContentView(R.layout.activity_desktop)
        bindViews()
        applyEdgeToEdgeInsets()
        initSubsystems()
        setupBannerListeners()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                showDesktopBackDialog()
            }
        })

        ContainerRuntimeManager.setActiveDesktop(container.id) {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    teardownDesktopSession()
                    finish()
                }
            }
        }
        ensureDesktopSessionStarted()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val autoExec = intent.getStringExtra(MainActivity.EXTRA_AUTO_LAUNCH_EXEC)
            ?.takeIf { it.isNotBlank() }
        val nextId = intent.getStringExtra(EXTRA_CONTAINER_ID)
        if (!nextId.isNullOrBlank() && nextId != container.id) {
            val next = containerStore.getContainer(nextId) ?: return
            teardownDesktopSession()
            container = next
            requestedOrientation = next.orientationMode.activityOrientation
            containerRootfsDir = containerStore.rootfsDir(next.id)
            guestSession = createGuestSession(next, containerRootfsDir, notifyFallback = true)
            pendingAutoLaunchExec = autoExec
            ContainerRuntimeManager.setActiveDesktop(container.id) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        teardownDesktopSession()
                        finish()
                    }
                }
            }
            ensureDesktopSessionStarted()
        } else if (autoExec != null) {
            if (desktopShellStarted && guestSession.isRunning()) {
                launchShortcutCommand(autoExec)
            } else {
                pendingAutoLaunchExec = autoExec
            }
        }
    }

    private fun createGuestSession(
        c: LinuxContainer,
        rootfs: File,
        notifyFallback: Boolean = false
    ): PocketLxSession {
        val effectiveEngine = RootEngineManager.resolveEffectiveEngine(this, c.engine)
        if (notifyFallback && c.engine.isRootBased() && effectiveEngine == ContainerEngine.LXKERNEL) {
            Toast.makeText(this, R.string.detail_engine_fallback_toast, Toast.LENGTH_LONG).show()
        }
        return PocketLxSession(
            loaderPath = rootfsManager.loaderFile.absolutePath,
            rootfsPath = rootfs.absolutePath,
            engine = effectiveEngine,
            rootHelperPath = rootfsManager.rootHelperFile.absolutePath,
            suPath = RootEngineManager.findSuBinary(),
            pid1UseSystemd = c.pid1UseSystemd
        )
    }

    private fun resolveTargetContainer(src: Intent): LinuxContainer? {
        val reqId = src.getStringExtra(EXTRA_CONTAINER_ID)
        if (!reqId.isNullOrBlank()) {
            containerStore.getContainer(reqId)?.let { return it }
        }
        val lastId = PocketLxSettings.getLastContainerId(this)
        if (!lastId.isNullOrBlank()) {
            containerStore.getContainer(lastId)?.takeIf { it.hasDesktop() }?.let { return it }
        }
        return containerStore.listContainers().firstOrNull { it.hasDesktop() }
    }

    private fun bindViews() {
        desktopRoot = findViewById(R.id.desktopRoot)
        surfaceDesktop = findViewById(R.id.surfaceDesktop)
        lxImeView = findViewById(R.id.lxImeView)
        externalTouchpadDeck = findViewById(R.id.externalTouchpadDeck)
        trackpadOverlay = findViewById(R.id.trackpadOverlay)
        splashOverlay = findViewById(R.id.splashOverlay)
        cardDesktopBanner = findViewById(R.id.cardDesktopBanner)
        tvDesktopBannerTitle = findViewById(R.id.tvDesktopBannerTitle)
        tvDesktopInfo = findViewById(R.id.tvDesktopInfo)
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
        hideSystemBars()
        ViewCompat.setOnApplyWindowInsetsListener(desktopRoot) { v, insets ->
            val safe = computeDesktopSafeInsets(insets)
            v.setPadding(safe[0], safe[1], safe[2], safe[3])
            insets
        }
        ViewCompat.requestApplyInsets(desktopRoot)
    }

    private fun hideSystemBars() {
        val controller = WindowInsetsControllerCompat(window, desktopRoot)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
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

    @SuppressLint("ClickableViewAccessibility")
    private fun initSubsystems() {
        desktopController = DesktopSurfaceController(
            context = this,
            onGpuReady = { gpuInfo -> runOnUiThread { onDesktopGpuReady(gpuInfo) } },
            onGpuError = { gpuInfo -> runOnUiThread { onDesktopGpuError(gpuInfo) } },
            uiScaleOverrideProvider = { container.uiScaleMode.scaleOverride }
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
            isImeFocusedProvider = { lxImeView.hasFocus() }
            isPointerCapturedProvider = {
                surfaceDesktop.hasPointerCapture() ||
                    (externalDisplayManager.getActivePresentation()?.getSurfaceView()?.hasPointerCapture() == true)
            }
            onPointerCaptureChanged = { captured ->
                runOnUiThread {
                    trackpadOverlay.updateHudPointerCapture(captured)
                }
            }
            onReleasePointerCaptureRequested = {
                runOnUiThread {
                    releaseAllPointerCapture()
                    Toast.makeText(this@DesktopActivity, R.string.desktop_pointer_released, Toast.LENGTH_SHORT).show()
                }
            }
        }
        applyPeripheralSettings()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            surfaceDesktop.defaultFocusHighlightEnabled = false
        }
        inputBridge.attachToSurfaceView(surfaceDesktop)
        surfaceDesktop.setOnTouchListener { view, event ->
            inputBridge.handleMouseTouchEvent(view, event)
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
        installSharedStickyModifierConsumer()
        trackpadOverlay.applyMenuTriggerMode(PocketLxSettings.getDesktopMenuTrigger(this))
        trackpadOverlay.onImeToggleRequested = {
            releaseAllPointerCapture()
            lxImeView.showIme()
        }
        trackpadOverlay.onBeforePasteRequested = {
            if (::clipboardSyncManager.isInitialized) {
                clipboardSyncManager.syncHostClipboardToGuest()
            }
        }
        trackpadOverlay.onKeyModeToggleRequested = {
            inputBridge.keyRoutingMode = if (inputBridge.keyRoutingMode == KeyRoutingMode.IME_MODE) {
                KeyRoutingMode.RAW_DIRECT_MODE
            } else {
                KeyRoutingMode.IME_MODE
            }
            trackpadOverlay.updateHudKeyMode(inputBridge.keyRoutingMode == KeyRoutingMode.RAW_DIRECT_MODE)
        }
        trackpadOverlay.onResetZoomRequested = { trackpadOverlay.resetZoom() }
        trackpadOverlay.onPointerCaptureToggleRequested = {
            togglePointerCaptureOnActiveSurface()
        }
        trackpadOverlay.onExternalDisplayClickRequested = {
            if (externalDisplayManager.hasExternalDisplay() || externalDisplayManager.refreshDisplayScan()) {
                val nextMode = externalDisplayManager.toggleExternalDisplayMode()
                PocketLxSettings.setExternalDisplayMode(this, nextMode)
            } else {
                Toast.makeText(this, R.string.desktop_dp_hint, Toast.LENGTH_SHORT).show()
            }
        }
        trackpadOverlay.onSwitchToTerminalRequested = {
            val intent = Intent(this, ContainerShellActivity::class.java).apply {
                putExtra(ContainerShellActivity.EXTRA_CONTAINER_ID, container.id)
            }
            startActivity(intent)
        }
        trackpadOverlay.onOpenMonitorRequested = {
            val gpuSummary = lastGpuInfo?.let { info ->
                "${info.backend}${if (info.isHardwareAccelerated()) " (HW)" else " (SW)"}"
            } ?: lastGpuError?.let { err ->
                "${err.backend} (Error)"
            } ?: container.gpuMode.localizedTitle(this)
            ContainerMonitorDialog.show(
                context = this,
                containerName = container.name,
                rootfsDir = containerRootfsDir,
                gpuSummary = gpuSummary,
                useRoot = RootEngineManager.resolveEffectiveEngine(this, container.engine).isRootBased()
            )
        }
        trackpadOverlay.onReturnToHubRequested = {
            val intent = Intent(this, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_SKIP_AUTO_START, true)
                addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            }
            startActivity(intent)
        }
        trackpadOverlay.onStopContainerRequested = {
            teardownDesktopSession()
            val intent = Intent(this, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_SKIP_AUTO_START, true)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(intent)
            finish()
        }
        trackpadOverlay.onExportDiagnosticsRequested = { exportAndShowDiagnostics() }

        externalTouchpadDeck.onImeToggleRequested = {
            releaseAllPointerCapture()
            lxImeView.showIme()
        }
        externalTouchpadDeck.onBeforePasteRequested = {
            if (::clipboardSyncManager.isInitialized) {
                clipboardSyncManager.syncHostClipboardToGuest()
            }
        }
        externalTouchpadDeck.onSwitchToMirrorRequested = {
            if (externalDisplayManager.hasExternalDisplay()) {
                externalDisplayManager.setExternalDisplayMode(ExternalDisplayMode.MIRROR_OR_INDEPENDENT)
                PocketLxSettings.setExternalDisplayMode(this, ExternalDisplayMode.MIRROR_OR_INDEPENDENT)
            }
        }
        externalTouchpadDeck.onOpenMenuRequested = {
            trackpadOverlay.expandDock()
        }
        externalTouchpadDeck.onDimModeChanged = { dimmed ->
            applyDeckDimBrightness(dimmed)
        }

        clipboardSyncManager = ClipboardSyncManager(this, desktopController)
        val initialExtMode = PocketLxSettings.getExternalDisplayMode(this)
        externalDisplayManager = ExternalDisplayManager(
            activity = this,
            displayController = desktopController,
            primarySurfaceViewProvider = { surfaceDesktop },
            inputBridge = inputBridge,
            initialMode = initialExtMode,
            onPresentationKeyEvent = { ev -> dispatchKeyEvent(ev) },
            onPresentationPointerCaptureChanged = { captured -> handleHostPointerCaptureChanged(captured) },
            listener = object : ExternalDisplayManager.Listener {
                override fun onExternalDisplayConnected(display: Display, presentation: DesktopPresentation) {
                    runOnUiThread {
                        val extId = display.displayId
                        inputBridge.setDisplayId(extId)
                        trackpadOverlay.bind(desktopController, inputBridge, extId)
                        externalTouchpadDeck.bind(desktopController, inputBridge, extId)
                        installSharedStickyModifierConsumer()
                        externalTouchpadDeck.updateDisplayInfo(presentation.getDisplaySummary())
                        desktopController.getLogicalSize(extId)?.let { (lw, lh) ->
                            trackpadOverlay.setSurfaceSize(lw, lh)
                            externalTouchpadDeck.setSurfaceSize(lw, lh)
                            inputBridge.setLogicalSize(lw, lh)
                        }
                        val touchpadMode = externalDisplayManager.externalDisplayMode == ExternalDisplayMode.TOUCHPAD_CONTROLLER
                        updateExternalDeckVisibility(touchpadMode)
                        val label = if (touchpadMode) {
                            getString(R.string.desktop_ext_status_touchpad)
                        } else {
                            getString(R.string.desktop_ext_status_mirror)
                        }
                        trackpadOverlay.updateHudExternalDisplay(label, connected = true)
                    }
                }

                override fun onExternalSurfaceReady(
                    display: Display,
                    logicalWidth: Int,
                    logicalHeight: Int,
                    refreshHz: Float
                ) {
                    runOnUiThread {
                        trackpadOverlay.setSurfaceSize(logicalWidth, logicalHeight)
                        externalTouchpadDeck.setSurfaceSize(logicalWidth, logicalHeight)
                        inputBridge.setLogicalSize(logicalWidth, logicalHeight)
                        val label = display.name?.takeIf { it.isNotBlank() } ?: getString(R.string.desktop_ext_default_name)
                        externalTouchpadDeck.updateDisplayInfo(
                            "$label · ${logicalWidth}×${logicalHeight} ${refreshHz.toInt()}Hz"
                        )
                    }
                }

                override fun onExternalDisplayDisconnected(displayId: Int) {
                    runOnUiThread {
                        val primaryId = DesktopSurfaceController.PRIMARY_DISPLAY_ID
                        updateExternalDeckVisibility(false)
                        inputBridge.setDisplayId(primaryId)
                        trackpadOverlay.bind(desktopController, inputBridge, primaryId)
                        installSharedStickyModifierConsumer()
                        desktopController.getLogicalSize(primaryId)?.let { (lw, lh) ->
                            trackpadOverlay.setSurfaceSize(lw, lh)
                            inputBridge.setLogicalSize(lw, lh)
                        }
                        trackpadOverlay.updateHudExternalDisplay(
                            getString(R.string.ws_ext_display_off),
                            connected = false
                        )
                    }
                }

                override fun onPrimaryControllerModeChanged(
                    touchpadControllerActive: Boolean,
                    mode: ExternalDisplayMode
                ) {
                    runOnUiThread {
                        val connected = externalDisplayManager.hasExternalDisplay()
                        updateExternalDeckVisibility(connected && touchpadControllerActive)
                        if (touchpadControllerActive) {
                            trackpadOverlay.setTouchMode(InputTouchMode.TRACKPAD)
                        }
                        val label = if (!connected) {
                            getString(R.string.ws_ext_display_off)
                        } else if (mode == ExternalDisplayMode.TOUCHPAD_CONTROLLER) {
                            getString(R.string.desktop_ext_status_touchpad)
                        } else {
                            getString(R.string.desktop_ext_status_mirror)
                        }
                        trackpadOverlay.updateHudExternalDisplay(label, connected = connected)
                    }
                }

                override fun onExternalDisplayError(displayId: Int, reason: String) {
                    runOnUiThread {
                        Toast.makeText(
                            this@DesktopActivity,
                            getString(R.string.desktop_ext_error, displayId, reason),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        )
        inputManager = getSystemService(INPUT_SERVICE) as? InputManager
        savedScreenBrightness = window.attributes.screenBrightness
    }

    private fun applyPeripheralSettings() {
        inputBridge.autoPointerCapture = PocketLxSettings.isAutoPointerCaptureEnabled(this)
        inputBridge.pointerSpeed = PocketLxSettings.getMousePointerSpeed(this)
        inputBridge.naturalScroll = PocketLxSettings.isNaturalScrollEnabled(this)
        inputBridge.physicalBackAsEsc = PocketLxSettings.isPhysicalBackAsEscEnabled(this)
        inputBridge.capsLockRemap = PocketLxSettings.getCapsLockRemap(this)
    }

    private fun installSharedStickyModifierConsumer() {
        inputBridge.onConsumeStickyModifiers = {
            runOnUiThread {
                trackpadOverlay.clearStickyModifiers()
                externalTouchpadDeck.clearStickyModifiers()
            }
        }
    }

    private fun handleHostPointerCaptureChanged(hasCapture: Boolean) {
        inputBridge.onHostPointerCaptureChanged(hasCapture)
        if (hasCapture && !pointerCaptureHintShown) {
            pointerCaptureHintShown = true
            Toast.makeText(this, R.string.desktop_pointer_captured_hint, Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateExternalDeckVisibility(active: Boolean) {
        externalTouchpadDeck.visibility = if (active) View.VISIBLE else View.GONE
        trackpadOverlay.setExternalTouchpadDeckActive(active)
        if (!active) {
            externalTouchpadDeck.clearStickyModifiers()
            externalTouchpadDeck.releaseHeldButtons()
            externalTouchpadDeck.setDimmed(false)
            applyDeckDimBrightness(false)
        }
    }

    private fun applyDeckDimBrightness(dimmed: Boolean) {
        val attrs = window.attributes
        if (dimmed) {
            if (attrs.screenBrightness != 0.02f) {
                savedScreenBrightness = attrs.screenBrightness
            }
            attrs.screenBrightness = 0.02f
        } else {
            attrs.screenBrightness = savedScreenBrightness
        }
        window.attributes = attrs
    }

    private fun activeDesktopSurfaceView(): SurfaceView {
        val presSv = externalDisplayManager.getActivePresentation()?.getSurfaceView()
        return if (externalDisplayManager.hasExternalDisplay() &&
            externalDisplayManager.externalDisplayMode == ExternalDisplayMode.TOUCHPAD_CONTROLLER &&
            presSv != null
        ) {
            presSv
        } else {
            surfaceDesktop
        }
    }

    private fun togglePointerCaptureOnActiveSurface() {
        val sv = activeDesktopSurfaceView()
        if (sv.hasPointerCapture() ||
            surfaceDesktop.hasPointerCapture() ||
            (externalDisplayManager.getActivePresentation()?.getSurfaceView()?.hasPointerCapture() == true)
        ) {
            releaseAllPointerCapture()
            Toast.makeText(this, R.string.desktop_pointer_released, Toast.LENGTH_SHORT).show()
        } else {
            inputBridge.requestPointerCapture(sv)
        }
    }

    private fun releaseAllPointerCapture() {
        inputBridge.releasePointerCapture(surfaceDesktop)
        externalDisplayManager.getActivePresentation()?.getSurfaceView()?.let { presSv ->
            inputBridge.releasePointerCapture(presSv)
        }
    }

    private fun showDesktopBackDialog() {
        if (isFinishing || isDestroyed) return
        if (desktopBackDialog?.isShowing == true) return
        val now = SystemClock.uptimeMillis()
        if (now - lastBackDialogEventMs < BACK_DIALOG_DEBOUNCE_MS) return
        lastBackDialogEventMs = now
        if (::inputBridge.isInitialized && ::surfaceDesktop.isInitialized) {
            inputBridge.releasePointerCapture(surfaceDesktop)
        }
        val actions = arrayOf(
            getString(R.string.desktop_back_return),
            getString(R.string.desktop_back_menu),
            getString(R.string.desktop_back_stop)
        )
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(container.name)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> {
                        val intent = Intent(this, MainActivity::class.java).apply {
                            putExtra(MainActivity.EXTRA_SKIP_AUTO_START, true)
                            addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                        }
                        startActivity(intent)
                    }
                    1 -> trackpadOverlay.expandDock()
                    2 -> {
                        teardownDesktopSession()
                        val intent = Intent(this, MainActivity::class.java).apply {
                            putExtra(MainActivity.EXTRA_SKIP_AUTO_START, true)
                            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        }
                        startActivity(intent)
                        finish()
                    }
                }
            }
            .setNegativeButton(R.string.desktop_back_continue, null)
            .create()
        desktopBackDialog = dialog
        dialog.setOnDismissListener {
            if (desktopBackDialog === dialog) {
                desktopBackDialog = null
                lastBackDialogEventMs = SystemClock.uptimeMillis()
            }
        }
        try {
            dialog.show()
        } catch (t: Throwable) {
            desktopBackDialog = null
            Log.w(TAG, "showDesktopBackDialog failed: ${t.message}")
        }
    }

    private fun setupBannerListeners() {
        btnRetryGpu.setOnClickListener {
            lastGpuError = null
            bannerDismissedByUser = false
            desktopSurfaceBound = false
            desktopController.unbindSurfaceView(DesktopSurfaceController.PRIMARY_DISPLAY_ID)
            ensureDesktopSessionStarted()
        }
        btnBannerDiagnostics.setOnClickListener { exportAndShowDiagnostics() }
        btnDismissBanner.setOnClickListener {
            bannerDismissedByUser = true
            cardDesktopBanner.visibility = View.GONE
        }
    }

    private fun ensureDesktopSessionStarted() {
        if (!guestSession.isRunning() && !sessionStarting) {
            showBootSplash(getString(R.string.desktop_splash_starting, container.name))
        }
        if (desktopController.isSessionActive()) {
            val waylandOk = File(containerRootfsDir, DesktopSurfaceController.DEFAULT_WAYLAND_SOCKET_REL).exists()
            val gpuOk = File(containerRootfsDir, DesktopSurfaceController.DEFAULT_GPU_SOCKET_REL).exists()
            if (!waylandOk || !gpuOk) {
                teardownDesktopSession()
            }
        }
        val sessionReady = desktopController.startSessionForRootfs(containerRootfsDir)
        if (!sessionReady) return
        ContainerKeepAliveService.start(this, container.id, container.name)
        if (container.audioEnabled || container.microphoneEnabled) {
            val micGranted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            desktopController.startAudioForRootfs(
                rootfsDir = containerRootfsDir,
                playbackEnabled = container.audioEnabled,
                micEnabled = container.microphoneEnabled && micGranted
            )
        }
        clipboardSyncManager.start()
        hostBatteryBridge?.stop()
        hostBatteryBridge = HostBatteryBridge(this, containerRootfsDir).also { it.start() }
        hostCameraBridge?.stop()
        hostCameraBridge = null
        if (container.cameraEnabled &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        ) {
            hostCameraBridge = HostCameraBridge(this, containerRootfsDir).also { it.start() }
        }
        if (!desktopSurfaceBound) {
            desktopSurfaceBound = true
            desktopController.bindSurfaceView(surfaceDesktop)
        }
        externalDisplayManager.start()
        updateDesktopBanner()
    }

    private fun onDesktopGpuReady(gpuInfo: GpuInfo) {
        lastGpuInfo = gpuInfo
        lastGpuError = null
        if (desktopController.isSessionActive()) {
            lastGpuJson = PocketLxDisplayNative.nativeGetGpuInfoJson(desktopController.getNativeHandle())
        }
        val activeDisplayId = inputBridge.getDisplayId()
        val logical = desktopController.getLogicalSize(activeDisplayId)
        if (logical != null) {
            trackpadOverlay.setSurfaceSize(logical.first, logical.second)
            inputBridge.setLogicalSize(logical.first, logical.second)
        }
        if (autoDesktopSmoke && !smokeLogged) {
            smokeLogged = true
            Log.i(TAG, "DESKTOP_SMOKE container=${container.id} gpu=${gpuInfo.backend} hw=${gpuInfo.isHardwareAccelerated()}")
        }
        updateDesktopBanner()
        if (splashOverlay.visibility == View.VISIBLE) {
            splashOverlay.updateStatus(getString(R.string.desktop_splash_wayland))
        }
        if (!guestSession.isRunning() && !sessionStarting) {
            startGuestDesktop()
        }
    }

    private fun onDesktopGpuError(gpuInfo: GpuInfo) {
        lastGpuError = gpuInfo
        lastGpuInfo = null
        lastGpuJson = """{"backend":"${gpuInfo.backend}","active":false,"error":"${gpuInfo.error.replace("\"", "'")}"}"""
        bannerDismissedByUser = false
        cancelSplashAndHide()
        updateDesktopBanner()
    }

    private fun startGuestDesktop() {
        sessionStarting = true
        val gen = ++sessionGeneration
        val aptMirror = MirrorConfig.DEFAULT_APT_MIRRORS.firstOrNull { it.id == container.aptMirrorId }
            ?: MirrorConfig.DEFAULT_APT_MIRROR
        val verboseLog = PocketLxSettings.isVerboseSessionLogEnabled(this)
        val scaled = desktopController.getScaledResolution(inputBridge.getDisplayId())
            ?: desktopController.getScaledResolution(DesktopSurfaceController.PRIMARY_DISPLAY_ID)
            ?: DesktopResolutionScaler.compute(
                physicalWidth = surfaceDesktop.width.coerceAtLeast(1080),
                physicalHeight = surfaceDesktop.height.coerceAtLeast(1920),
                dpi = resources.displayMetrics.densityDpi,
                uiScaleOverride = container.uiScaleMode.scaleOverride
            )

        executor.execute {
            try {
                val (syncedHost, syncedDns) = ContainerNetworkConfigHelper.syncNetworkConfig(
                    applicationContext, containerRootfsDir, container
                )
                rootfsManager.ensureContainerConfig(
                    targetDir = containerRootfsDir,
                    distro = container.distro,
                    aptMirror = aptMirror,
                    uiScale = scaled.uiScale,
                    xftDpi = scaled.xftDpi,
                    hostname = syncedHost,
                    resolvConfContent = ContainerNetworkConfigHelper.buildResolvConfContent(
                        syncedDns,
                        if (container.dnsMode == io.github.wkbin.pocketlx.container.DnsMode.CUSTOM &&
                            container.customDnsServers.isNotEmpty()
                        ) "custom" else "host-sync"
                    )
                )
            } catch (t: Throwable) {
                Log.w(TAG, "ensureContainerConfig warning: ${t.message}")
            }

            if (!svgLoaderRepairAttempted && !rootfsManager.hasSvgPixbufLoader(containerRootfsDir)) {
                svgLoaderRepairAttempted = true
                runCatching {
                    val repairCmd =
                        "DEBIAN_FRONTEND=noninteractive apt-get update -qq -o APT::Sandbox::User=root -o Acquire::http::Timeout=8 -o Acquire::Retries=1 && " +
                            "DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends -o APT::Sandbox::User=root -o Acquire::http::Timeout=10 -o Acquire::Retries=1 librsvg2-common && " +
                            "(for ql in /usr/lib/*/gdk-pixbuf-2.0/gdk-pixbuf-query-loaders; do [ -x \"\$ql\" ] && \"\$ql\" --update-cache; done)"
                    guestSession.runCommandBlocking(repairCmd, timeoutMs = 35_000L)
                }
            }

            val sharedDirBg = SharedStorageHelper.resolveHostSharedDir(this, container.sharedStorageEnabled)
            val customMountsEnvBg = container.buildCustomMountsEnvValue().ifBlank { null }
            val syncedHostBg = container.effectiveHostname()
            val effectiveEngineBg = RootEngineManager.resolveEffectiveEngine(this, container.engine)
            var prebootedPid: Int? = null
            if (effectiveEngineBg == ContainerEngine.ROOT_PID1) {
                val bootRes = RootEngineManager.bootPid1Container(
                    rootfsDir = containerRootfsDir,
                    rootHelperPath = rootfsManager.rootHelperFile.absolutePath,
                    sharedHostDir = sharedDirBg?.absolutePath,
                    customMountsEnv = customMountsEnvBg,
                    hostname = syncedHostBg,
                    useSystemd = container.pid1UseSystemd
                )
                if (bootRes.ok && bootRes.hostPid > 1) {
                    prebootedPid = bootRes.hostPid
                }
            }

            runOnUiThread {
                if (gen != sessionGeneration) return@runOnUiThread
                val desktop = rootfsManager.detectDesktopInDir(containerRootfsDir, container.desktop)
                val effectiveDesktop = if (desktop == DesktopEnvironment.NONE) DesktopEnvironment.XFCE else desktop
                val userCursorTheme = rootfsManager.readUserCursorTheme(containerRootfsDir, effectiveDesktop)
                val sharedDir = sharedDirBg
                SharedStorageHelper.ensureCustomMountPoints(containerRootfsDir, container.customMounts)
                val customMountsEnv = customMountsEnvBg
                val turnipIcd = if (container.gpuMode == GpuRenderMode.TURNIP_ADRENO) {
                    GpuDiagnostics.findTurnipIcdInRootfs(containerRootfsDir)
                } else {
                    null
                }
                val hasKgsl = if (container.gpuMode == GpuRenderMode.TURNIP_ADRENO) {
                    GpuDiagnostics.hasKgslDevice()
                } else {
                    false
                }
                val effectiveGpuMode = if (container.gpuMode == GpuRenderMode.TURNIP_ADRENO &&
                    (!hasKgsl || turnipIcd == null)
                ) {
                    Toast.makeText(this, R.string.detail_gpu_turnip_fallback_toast, Toast.LENGTH_LONG).show()
                    GpuRenderMode.ZINK_HARDWARE
                } else {
                    container.gpuMode
                }
                val ok = guestSession.startUbuntuDesktopSession(
                    ubuntuRootfsPath = containerRootfsDir.absolutePath,
                    config = DesktopLaunchConfig(
                        uiScale = scaled.uiScale,
                        desktop = effectiveDesktop,
                        gpuMode = effectiveGpuMode,
                        audioEnabled = container.audioEnabled || container.microphoneEnabled,
                        sharedHostDir = sharedDir?.absolutePath,
                        customMountsEnv = customMountsEnv,
                        cursorThemeOverride = userCursorTheme,
                        turnipIcdPath = turnipIcd,
                        hostname = syncedHostBg,
                        prebootedEnterPid = prebootedPid,
                        extraEnv = container.customEnv
                    ),
                    onOutput = { chunk ->
                        val trimmed = chunk.trim()
                        if (trimmed.isNotEmpty()) {
                            Log.d(TAG, "[${container.id}] $trimmed")
                            if (trimmed.contains("Xwayland ready")) {
                                runOnUiThread {
                                    if (gen == sessionGeneration && splashOverlay.visibility == View.VISIBLE) {
                                        splashOverlay.updateStatus(getString(R.string.desktop_splash_loading))
                                    }
                                }
                            } else if (trimmed.contains("Launching startplasma-x11")) {
                                runOnUiThread {
                                    if (gen == sessionGeneration) {
                                        desktopShellStarted = true
                                        if (splashOverlay.visibility == View.VISIBLE) {
                                            splashOverlay.updateStatus(getString(R.string.desktop_splash_kde))
                                            scheduleSplashDismiss(2_400L)
                                        }
                                        flushPendingShortcutLaunch(2_200L)
                                        triggerDesktopStartupCommandsIfNeeded()
                                    }
                                }
                            } else if (trimmed.contains("Launching startxfce4")) {
                                runOnUiThread {
                                    if (gen == sessionGeneration) {
                                        desktopShellStarted = true
                                        if (splashOverlay.visibility == View.VISIBLE) {
                                            splashOverlay.updateStatus(getString(R.string.desktop_splash_xfce))
                                            scheduleSplashDismiss(1_500L)
                                        }
                                        flushPendingShortcutLaunch(1_600L)
                                        triggerDesktopStartupCommandsIfNeeded()
                                    }
                                }
                            }
                        }
                    },
                    onExit = { code ->
                        runOnUiThread {
                            if (gen != sessionGeneration) return@runOnUiThread
                            sessionStarting = false
                            desktopShellStarted = false
                            desktopStartupLaunched = false
                            ContainerKeepAliveService.stopOrFallbackToHeadless(this)
                            cancelSplashAndHide()
                            Toast.makeText(this, getString(R.string.desktop_exited, container.name, code), Toast.LENGTH_SHORT).show()
                        }
                    },
                    debugLog = verboseLog
                )
                sessionStarting = false
                if (!ok) {
                    Toast.makeText(this, getString(R.string.desktop_start_failed, container.name), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun updateDesktopBanner() {
        val gpuErr = lastGpuError
        if (gpuErr != null && !bannerDismissedByUser) {
            cardDesktopBanner.visibility = View.VISIBLE
            tvDesktopBannerTitle.setText(R.string.ws_banner_gpu_error_title)
            tvDesktopBannerTitle.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
            tvDesktopInfo.text = gpuErr.error
        } else {
            cardDesktopBanner.visibility = View.GONE
        }
    }

    private fun showBootSplash(status: String) {
        cancelSplashRunnables()
        splashOverlay.showBooting(status)
        val timeout = Runnable {
            splashDismissRunnable = null
            splashTimeoutRunnable = null
            splashOverlay.dismissAnimated()
        }
        splashTimeoutRunnable = timeout
        splashHandler.postDelayed(timeout, 9_500L)
    }

    private fun scheduleSplashDismiss(delayMs: Long) {
        splashDismissRunnable?.let { splashHandler.removeCallbacks(it) }
        val r = Runnable {
            splashDismissRunnable = null
            splashTimeoutRunnable?.let { splashHandler.removeCallbacks(it) }
            splashTimeoutRunnable = null
            splashOverlay.dismissAnimated()
        }
        splashDismissRunnable = r
        splashHandler.postDelayed(r, delayMs)
    }

    private fun cancelSplashRunnables() {
        splashDismissRunnable?.let { splashHandler.removeCallbacks(it) }
        splashDismissRunnable = null
        splashTimeoutRunnable?.let { splashHandler.removeCallbacks(it) }
        splashTimeoutRunnable = null
    }

    private fun cancelSplashAndHide() {
        cancelSplashRunnables()
        splashOverlay.hideImmediate()
    }

    private fun flushPendingShortcutLaunch(delayMs: Long) {
        val cmd = pendingAutoLaunchExec ?: return
        pendingAutoLaunchExec = null
        val gen = sessionGeneration
        splashHandler.postDelayed({
            if (!isFinishing && !isDestroyed && gen == sessionGeneration && guestSession.isRunning()) {
                launchShortcutCommand(cmd)
            }
        }, delayMs)
    }

    private fun launchShortcutCommand(execCmd: String) {
        val sharedDir = SharedStorageHelper.resolveHostSharedDir(this, container.sharedStorageEnabled)
        val baseEnv = linkedMapOf(
            "HOME" to "/root",
            "USER" to "root",
            "SHELL" to "/bin/bash",
            "DISPLAY" to ":0",
            "WAYLAND_DISPLAY" to "wayland-0",
            "XDG_RUNTIME_DIR" to "/tmp",
            "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
        )
        if (container.audioEnabled || container.microphoneEnabled) {
            baseEnv["PULSE_SERVER"] = "unix:/tmp/.pocketlx_pulse"
            baseEnv["PULSE_COOKIE"] = "/tmp/.pocketlx_pulse_cookie"
        }
        val env = PocketLxSession.buildCommandEnv(
            baseEnv = baseEnv,
            hostname = container.effectiveHostname(),
            sharedHostDir = sharedDir?.absolutePath,
            customMountsEnv = container.buildCustomMountsEnvValue().ifBlank { null },
            extraEnv = container.customEnv
        )
        executor.execute {
            val launcher = createGuestSession(container, containerRootfsDir)
            launcher.startCommand(
                guestCmd = "/bin/sh",
                args = arrayOf("-c", "nohup $execCmd >/tmp/pocketlx_shortcut.log 2>&1 &"),
                env = env,
                onOutput = {},
                onExit = {},
                targetRootfsPath = containerRootfsDir.absolutePath
            )
        }
    }

    private fun triggerDesktopStartupCommandsIfNeeded() {
        if (desktopStartupLaunched || !container.runStartupOnDesktop) return
        if (container.startupCommands.isEmpty() || HeadlessServiceManager.isRunning(container.id)) return
        val script = HeadlessServiceManager.buildDesktopStartupScript(container.startupCommands)
        if (script.isEmpty()) return
        desktopStartupLaunched = true
        val sharedDir = SharedStorageHelper.resolveHostSharedDir(this, container.sharedStorageEnabled)
        val env = PocketLxSession.buildShellEnv(
            hostname = container.effectiveHostname(),
            sharedHostDir = sharedDir?.absolutePath,
            customMountsEnv = container.buildCustomMountsEnvValue().ifBlank { null },
            extraEnv = container.customEnv
        )
        executor.execute {
            val launcher = createGuestSession(container, containerRootfsDir)
            launcher.startCommand(
                guestCmd = "/bin/sh",
                args = arrayOf("-c", script),
                env = env,
                onOutput = {},
                onExit = {},
                targetRootfsPath = containerRootfsDir.absolutePath
            )
        }
    }

    private fun teardownDesktopSession() {
        runCatching { desktopBackDialog?.dismiss() }
        desktopBackDialog = null
        runCatching { diagnosticsDialog?.dismiss() }
        diagnosticsDialog = null
        ContainerKeepAliveService.stopOrFallbackToHeadless(this)
        cancelSplashAndHide()
        sessionGeneration++
        sessionStarting = false
        desktopShellStarted = false
        desktopStartupLaunched = false
        inputBridge.releaseAllPressedKeys()
        updateExternalDeckVisibility(false)
        guestSession.stop()
        hostBatteryBridge?.stop()
        hostBatteryBridge = null
        hostCameraBridge?.stop()
        hostCameraBridge = null
        clipboardSyncManager.stop()
        externalDisplayManager.stop()
        desktopController.destroy()
        desktopSurfaceBound = false
        lastGpuInfo = null
        lastGpuError = null
        lastGpuJson = ""
    }

    private fun exportAndShowDiagnostics() {
        val gpuJson = if (desktopController.isSessionActive()) {
            PocketLxDisplayNative.nativeGetGpuInfoJson(desktopController.getNativeHandle())
        } else lastGpuJson
        executor.execute {
            val result = DiagnosticsExporter.exportBundle(applicationContext, containerRootfsDir, gpuJson)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { file ->
                    runCatching { diagnosticsDialog?.dismiss() }
                    val dialog = AlertDialog.Builder(this)
                        .setTitle("${container.name} 诊断日志已导出")
                        .setMessage("保存位置：\n${DiagnosticsExporter.getDisplayLocation(file)}")
                        .setPositiveButton("分享") { _, _ -> DiagnosticsExporter.shareBundle(this, file) }
                        .setNeutralButton("复制") { _, _ ->
                            DiagnosticsExporter.copyReportToClipboard(this, file)
                            Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("关闭", null)
                        .create()
                    diagnosticsDialog = dialog
                    dialog.setOnDismissListener {
                        if (diagnosticsDialog === dialog) {
                            diagnosticsDialog = null
                        }
                    }
                    try {
                        dialog.show()
                    } catch (t: Throwable) {
                        diagnosticsDialog = null
                        Log.w(TAG, "diagnosticsDialog show failed: ${t.message}")
                    }
                }.onFailure { err ->
                    Toast.makeText(this, "导出失败：${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        applyPeripheralSettings()
        inputManager?.registerInputDeviceListener(inputDeviceListener, splashHandler)
        trackpadOverlay.applyMenuTriggerMode(PocketLxSettings.getDesktopMenuTrigger(this))
        containerStore.getContainer(container.id)?.let { updated ->
            container = updated
            if (requestedOrientation != updated.orientationMode.activityOrientation) {
                requestedOrientation = updated.orientationMode.activityOrientation
            }
        }
        hideSystemBars()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        ViewCompat.requestApplyInsets(desktopRoot)
    }

    override fun onPointerCaptureChanged(hasCapture: Boolean) {
        super.onPointerCaptureChanged(hasCapture)
        handleHostPointerCaptureChanged(hasCapture)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            inputBridge.releaseAllPressedKeys()
        } else {
            hideSystemBars()
        }
        clipboardSyncManager.onHostWindowFocusChanged(hasFocus)
    }

    override fun onPause() {
        inputManager?.unregisterInputDeviceListener(inputDeviceListener)
        applyDeckDimBrightness(false)
        inputBridge.releaseAllPressedKeys()
        super.onPause()
    }

    override fun dispatchKeyShortcutEvent(event: KeyEvent): Boolean {
        if (desktopController.isSessionActive() && inputBridge.handleKeyEvent(event)) {
            return true
        }
        return super.dispatchKeyShortcutEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (KeycodeMap.isAndroidSystemKey(event.keyCode)) {
            return super.dispatchKeyEvent(event)
        }
        if (event.keyCode == KeyEvent.KEYCODE_BACK &&
            (event.repeatCount > 0 || desktopBackDialog?.isShowing == true)
        ) {
            return true
        }
        if (desktopController.isSessionActive()) {
            if (inputBridge.handleKeyEvent(event)) return true
            return super.dispatchKeyEvent(event)
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        runCatching { desktopBackDialog?.dismiss() }
        desktopBackDialog = null
        runCatching { diagnosticsDialog?.dismiss() }
        diagnosticsDialog = null
        ContainerRuntimeManager.clearActiveDesktop(container.id)
        teardownDesktopSession()
        executor.shutdownNow()
        super.onDestroy()
    }
}
