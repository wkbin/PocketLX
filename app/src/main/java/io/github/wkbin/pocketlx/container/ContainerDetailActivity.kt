package io.github.wkbin.pocketlx.container

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.wkbin.pocketlx.ui.AdaptiveLayout
import io.github.wkbin.pocketlx.ui.WavyLinearProgressView
import io.github.wkbin.pocketlx.R
import io.github.wkbin.pocketlx.RootfsManager
import io.github.wkbin.pocketlx.apps.AppCenterActivity
import io.github.wkbin.pocketlx.desktop.DesktopActivity
import io.github.wkbin.pocketlx.devserver.DevServerActivity
import io.github.wkbin.pocketlx.devserver.DevServerHelper
import io.github.wkbin.pocketlx.display.DesktopResolutionScaler
import io.github.wkbin.pocketlx.display.GpuDiagnostics
import io.github.wkbin.pocketlx.network.ContainerNetworkConfigHelper
import io.github.wkbin.pocketlx.onboarding.DiagnosticsExporter
import io.github.wkbin.pocketlx.onboarding.ReadinessChecker
import io.github.wkbin.pocketlx.root.RootEngineManager
import io.github.wkbin.pocketlx.rootfs.MirrorConfig
import io.github.wkbin.pocketlx.settings.ContainerEngine
import io.github.wkbin.pocketlx.settings.DisplayOrientationMode
import io.github.wkbin.pocketlx.settings.GpuRenderMode
import io.github.wkbin.pocketlx.settings.PocketLxSettings
import io.github.wkbin.pocketlx.settings.UiScaleMode
import io.github.wkbin.pocketlx.shell.ContainerShellActivity
import io.github.wkbin.pocketlx.shortcuts.AppShortcutManager
import io.github.wkbin.pocketlx.shortcuts.DesktopEntryScanner
import io.github.wkbin.pocketlx.storage.ContainerDocumentsProvider
import io.github.wkbin.pocketlx.storage.SharedStorageHelper
import java.io.File
import java.io.InterruptedIOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class ContainerDetailActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CONTAINER_ID = "extra_container_id"
    }

    private enum class DetailSection {
        OVERVIEW,
        DISPLAY,
        SYSTEM,
        STORAGE
    }

    private var activeSection: DetailSection = DetailSection.OVERVIEW
    private var isTwoPaneMode: Boolean = false

    private lateinit var containerStore: ContainerStore
    private lateinit var rootfsManager: RootfsManager
    private val executor = Executors.newSingleThreadExecutor()

    private var containerId: String = ""
    private var container: LinuxContainer? = null
    private var cachedSizeBytes: Long = -1L

    private lateinit var detailRoot: LinearLayout
    private lateinit var detailTopBar: LinearLayout
    private lateinit var detailPanesContainer: LinearLayout
    private lateinit var detailPaneDivider: View
    private lateinit var scrollViewDetail: ScrollView
    private lateinit var detailContent: LinearLayout
    private lateinit var scrollViewSubpage: ScrollView
    private lateinit var detailSubpageContent: LinearLayout
    private lateinit var detailOverviewContainer: LinearLayout
    private lateinit var detailSubpageContainer: LinearLayout
    private lateinit var tvSubpageTitle: TextView
    private lateinit var tvSubpageSubtitle: TextView
    private lateinit var subGroupDisplay: LinearLayout
    private lateinit var subGroupSystem: LinearLayout
    private lateinit var subGroupStorage: LinearLayout
    private lateinit var btnDetailBack: ImageButton
    private lateinit var btnDetailMore: ImageButton
    private lateinit var tvDetailTitle: TextView
    private lateinit var tvDetailSubtitle: TextView
    private lateinit var ivDetailThumb: ImageView
    private lateinit var tvDetailPreviewBadge: TextView
    private lateinit var tvDetailStatus: TextView
    private lateinit var tvDetailSize: TextView
    private lateinit var btnDetailStart: MaterialButton
    private lateinit var btnDetailSecondary: MaterialButton
    private lateinit var rowDetailGroupDisplay: LinearLayout
    private lateinit var tvDetailGroupDisplaySummary: TextView
    private lateinit var rowDetailGroupSystem: LinearLayout
    private lateinit var tvDetailGroupSystemSummary: TextView
    private lateinit var rowDetailGroupStorage: LinearLayout
    private lateinit var tvDetailGroupStorageSummary: TextView
    private lateinit var rowDetailEngine: LinearLayout
    private lateinit var tvDetailEngineValue: TextView
    private lateinit var rowDetailGpu: LinearLayout
    private lateinit var tvDetailGpuValue: TextView
    private lateinit var rowDetailDisplay: LinearLayout
    private lateinit var tvDetailScaleValue: TextView
    private lateinit var rowDetailNetwork: LinearLayout
    private lateinit var tvDetailNetworkValue: TextView
    private lateinit var rowDetailEnv: LinearLayout
    private lateinit var tvDetailEnvValue: TextView
    private lateinit var rowDetailServices: LinearLayout
    private lateinit var tvDetailServicesValue: TextView
    private lateinit var rowDetailApps: LinearLayout
    private lateinit var rowDetailAudio: LinearLayout
    private lateinit var tvDetailAudioValue: TextView
    private lateinit var rowDetailShortcuts: LinearLayout
    private lateinit var rowDetailLogs: LinearLayout
    private lateinit var tvDetailLogsSub: TextView
    private lateinit var rowDetailShell: LinearLayout
    private lateinit var rowDetailDevServer: LinearLayout
    private lateinit var tvDetailDevServerValue: TextView
    private lateinit var rowDetailMonitor: LinearLayout
    private lateinit var rowDetailStorage: LinearLayout
    private lateinit var tvDetailStorageValue: TextView

    private val pickMountFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            val resolvedHost = SharedStorageHelper.resolveTreeUriToHostPath(uri)
            if (resolvedHost != null) {
                showAddMountFormDialog(resolvedHost)
            } else {
                showAddMountFormDialog("")
            }
        }
    }

    private val mediaPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micResult = results[Manifest.permission.RECORD_AUDIO]
        val camResult = results[Manifest.permission.CAMERA]
        if (micResult == true || camResult == true) {
            containerStore.updateContainer(containerId) {
                it.copy(
                    microphoneEnabled = if (micResult == true) true else it.microphoneEnabled,
                    audioEnabled = if (micResult == true) true else it.audioEnabled,
                    cameraEnabled = if (camResult == true) true else it.cameraEnabled
                )
            }
            if (ContainerRuntimeManager.isDesktopRunning(containerId)) {
                Toast.makeText(this, R.string.detail_restart_hint, Toast.LENGTH_SHORT).show()
            }
        }
        if (micResult == false) {
            Toast.makeText(this, R.string.detail_audio_mic_denied, Toast.LENGTH_LONG).show()
        }
        if (camResult == false) {
            Toast.makeText(this, R.string.detail_audio_camera_denied, Toast.LENGTH_LONG).show()
        }
        bindContainer()
    }

    private val exportDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/gzip")
    ) { uri ->
        if (uri != null) {
            startContainerExport(uri)
        }
    }

    private val runtimeListener: () -> Unit = {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) bindContainer()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_container_detail)

        containerStore = ContainerStore(this)
        rootfsManager = RootfsManager(this)
        containerId = intent.getStringExtra(EXTRA_CONTAINER_ID).orEmpty()
        if (containerId.isBlank() || containerStore.getContainer(containerId) == null) {
            Toast.makeText(this, "未找到该容器", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        bindViews()
        applyEdgeToEdgeInsets()
        setupListeners()
        ContainerRuntimeManager.addListener(runtimeListener)
        bindContainer()
        applyAdaptiveLayout()
        loadStorageSizeAsync()
    }

    private fun bindViews() {
        detailRoot = findViewById(R.id.detailRoot)
        detailTopBar = findViewById(R.id.detailTopBar)
        detailPanesContainer = findViewById(R.id.detailPanesContainer)
        detailPaneDivider = findViewById(R.id.detailPaneDivider)
        scrollViewDetail = findViewById(R.id.scrollViewDetail)
        detailContent = findViewById(R.id.detailContent)
        scrollViewSubpage = findViewById(R.id.scrollViewSubpage)
        detailSubpageContent = findViewById(R.id.detailSubpageContent)
        detailOverviewContainer = findViewById(R.id.detailOverviewContainer)
        detailSubpageContainer = findViewById(R.id.detailSubpageContainer)
        tvSubpageTitle = findViewById(R.id.tvSubpageTitle)
        tvSubpageSubtitle = findViewById(R.id.tvSubpageSubtitle)
        subGroupDisplay = findViewById(R.id.subGroupDisplay)
        subGroupSystem = findViewById(R.id.subGroupSystem)
        subGroupStorage = findViewById(R.id.subGroupStorage)
        btnDetailBack = findViewById(R.id.btnDetailBack)
        btnDetailMore = findViewById(R.id.btnDetailMore)
        tvDetailTitle = findViewById(R.id.tvDetailTitle)
        tvDetailSubtitle = findViewById(R.id.tvDetailSubtitle)
        ivDetailThumb = findViewById(R.id.ivDetailThumb)
        tvDetailPreviewBadge = findViewById(R.id.tvDetailPreviewBadge)
        tvDetailStatus = findViewById(R.id.tvDetailStatus)
        tvDetailSize = findViewById(R.id.tvDetailSize)
        btnDetailStart = findViewById(R.id.btnDetailStart)
        btnDetailSecondary = findViewById(R.id.btnDetailSecondary)
        rowDetailGroupDisplay = findViewById(R.id.rowDetailGroupDisplay)
        tvDetailGroupDisplaySummary = findViewById(R.id.tvDetailGroupDisplaySummary)
        rowDetailGroupSystem = findViewById(R.id.rowDetailGroupSystem)
        tvDetailGroupSystemSummary = findViewById(R.id.tvDetailGroupSystemSummary)
        rowDetailGroupStorage = findViewById(R.id.rowDetailGroupStorage)
        tvDetailGroupStorageSummary = findViewById(R.id.tvDetailGroupStorageSummary)
        rowDetailEngine = findViewById(R.id.rowDetailEngine)
        tvDetailEngineValue = findViewById(R.id.tvDetailEngineValue)
        rowDetailGpu = findViewById(R.id.rowDetailGpu)
        tvDetailGpuValue = findViewById(R.id.tvDetailGpuValue)
        rowDetailDisplay = findViewById(R.id.rowDetailDisplay)
        tvDetailScaleValue = findViewById(R.id.tvDetailScaleValue)
        rowDetailNetwork = findViewById(R.id.rowDetailNetwork)
        tvDetailNetworkValue = findViewById(R.id.tvDetailNetworkValue)
        rowDetailEnv = findViewById(R.id.rowDetailEnv)
        tvDetailEnvValue = findViewById(R.id.tvDetailEnvValue)
        rowDetailServices = findViewById(R.id.rowDetailServices)
        tvDetailServicesValue = findViewById(R.id.tvDetailServicesValue)
        rowDetailApps = findViewById(R.id.rowDetailApps)
        rowDetailAudio = findViewById(R.id.rowDetailAudio)
        tvDetailAudioValue = findViewById(R.id.tvDetailAudioValue)
        rowDetailShortcuts = findViewById(R.id.rowDetailShortcuts)
        rowDetailLogs = findViewById(R.id.rowDetailLogs)
        tvDetailLogsSub = findViewById(R.id.tvDetailLogsSub)
        rowDetailShell = findViewById(R.id.rowDetailShell)
        rowDetailDevServer = findViewById(R.id.rowDetailDevServer)
        tvDetailDevServerValue = findViewById(R.id.tvDetailDevServerValue)
        rowDetailMonitor = findViewById(R.id.rowDetailMonitor)
        rowDetailStorage = findViewById(R.id.rowDetailStorage)
        tvDetailStorageValue = findViewById(R.id.tvDetailStorageValue)
    }

    private fun applyEdgeToEdgeInsets() {
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, detailRoot).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }
        val baseTop = detailTopBar.paddingTop
        val baseBottom = detailContent.paddingBottom
        val baseSubpageBottom = detailSubpageContent.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(detailRoot) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, 0, bars.right, 0)
            detailTopBar.setPadding(
                detailTopBar.paddingLeft,
                baseTop + bars.top,
                detailTopBar.paddingRight,
                detailTopBar.paddingBottom
            )
            detailContent.setPadding(
                detailContent.paddingLeft,
                detailContent.paddingTop,
                detailContent.paddingRight,
                baseBottom + bars.bottom
            )
            detailSubpageContent.setPadding(
                detailSubpageContent.paddingLeft,
                detailSubpageContent.paddingTop,
                detailSubpageContent.paddingRight,
                baseSubpageBottom + bars.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(detailRoot)
    }

    private fun applyAdaptiveLayout(config: Configuration = resources.configuration) {
        val mode = AdaptiveLayout.classify(config)
        val twoPane = mode.isExpanded
        isTwoPaneMode = twoPane

        if (twoPane) {
            detailPanesContainer.orientation = LinearLayout.HORIZONTAL
            detailPanesContainer.isBaselineAligned = false
            AdaptiveLayout.applyCenteredHorizontalPadding(
                view = detailTopBar,
                config = config,
                mode = mode,
                phonePaddingDp = 16,
                tabletMaxWidthDp = 1240,
                tabletMinPaddingDp = 24
            )
            AdaptiveLayout.applyCenteredHorizontalPadding(
                view = detailPanesContainer,
                config = config,
                mode = mode,
                phonePaddingDp = 0,
                tabletMaxWidthDp = 1240,
                tabletMinPaddingDp = 12
            )
            scrollViewDetail.layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.MATCH_PARENT,
                0.92f
            )
            scrollViewSubpage.layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.MATCH_PARENT,
                1.18f
            )
            detailPaneDivider.visibility = View.VISIBLE
            val leftPad = AdaptiveLayout.dpToPx(detailContent, 20)
            val rightPad = AdaptiveLayout.dpToPx(detailSubpageContent, 24)
            detailContent.setPadding(leftPad, detailContent.paddingTop, leftPad, detailContent.paddingBottom)
            detailSubpageContent.setPadding(rightPad, detailSubpageContent.paddingTop, rightPad, detailSubpageContent.paddingBottom)
            if (activeSection == DetailSection.OVERVIEW) {
                activeSection = DetailSection.DISPLAY
            }
        } else {
            detailPanesContainer.orientation = LinearLayout.VERTICAL
            detailPanesContainer.setPadding(0, 0, 0, 0)
            detailPaneDivider.visibility = View.GONE
            scrollViewDetail.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            scrollViewSubpage.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            AdaptiveLayout.applyCenteredHorizontalPadding(
                view = detailTopBar,
                config = config,
                mode = mode,
                phonePaddingDp = 16,
                tabletMaxWidthDp = 680,
                tabletMinPaddingDp = 24
            )
            AdaptiveLayout.applyCenteredHorizontalPadding(
                view = detailContent,
                config = config,
                mode = mode,
                phonePaddingDp = 20,
                tabletMaxWidthDp = 680,
                tabletMinPaddingDp = 28
            )
            AdaptiveLayout.applyCenteredHorizontalPadding(
                view = detailSubpageContent,
                config = config,
                mode = mode,
                phonePaddingDp = 20,
                tabletMaxWidthDp = 680,
                tabletMinPaddingDp = 28
            )
        }
        showSection(activeSection, animate = false)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyAdaptiveLayout(newConfig)
        ViewCompat.requestApplyInsets(detailRoot)
    }

    private fun setupListeners() {
        btnDetailBack.setOnClickListener { handleDetailBack() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleDetailBack()
            }
        })
        btnDetailMore.setOnClickListener { showMoreMenu() }
        btnDetailStart.setOnClickListener { startOrEnterContainer() }
        btnDetailSecondary.setOnClickListener {
            val c = container ?: return@setOnClickListener
            when {
                ContainerRuntimeManager.isDesktopRunning(c.id) -> {
                    ContainerRuntimeManager.requestStopDesktop()
                    Toast.makeText(this, R.string.detail_stopping, Toast.LENGTH_SHORT).show()
                }
                HeadlessServiceManager.isRunning(c.id) -> {
                    HeadlessServiceManager.stopHeadless(this, c.id)
                    Toast.makeText(this, R.string.detail_services_stopped, Toast.LENGTH_SHORT).show()
                    bindContainer()
                }
                else -> repairContainerConfig()
            }
        }
        rowDetailGroupDisplay.setOnClickListener { showSection(DetailSection.DISPLAY) }
        rowDetailGroupSystem.setOnClickListener { showSection(DetailSection.SYSTEM) }
        rowDetailGroupStorage.setOnClickListener { showSection(DetailSection.STORAGE) }
        rowDetailEngine.setOnClickListener { showEngineModeDialog() }
        rowDetailGpu.setOnClickListener { showGpuModeDialog() }
        rowDetailDisplay.setOnClickListener { showDisplayDialog() }
        rowDetailNetwork.setOnClickListener { showNetworkDialog() }
        rowDetailEnv.setOnClickListener { showEnvAndHostnameDialog() }
        rowDetailServices.setOnClickListener { showServicesDialog() }
        rowDetailApps.setOnClickListener {
            startActivity(
                Intent(this, AppCenterActivity::class.java).apply {
                    putExtra(AppCenterActivity.EXTRA_CONTAINER_ID, containerId)
                }
            )
        }
        rowDetailAudio.setOnClickListener { showAudioDialog() }
        rowDetailShortcuts.setOnClickListener { showShortcutsDialog() }
        rowDetailLogs.setOnClickListener { exportAndPreviewLogs() }
        rowDetailShell.setOnClickListener { openRootShell() }
        rowDetailDevServer.setOnClickListener {
            startActivity(
                Intent(this, DevServerActivity::class.java).apply {
                    putExtra(DevServerActivity.EXTRA_CONTAINER_ID, containerId)
                }
            )
        }
        rowDetailMonitor.setOnClickListener {
            val c = container ?: return@setOnClickListener
            ContainerMonitorDialog.show(
                context = this,
                containerName = c.name,
                rootfsDir = containerStore.rootfsDir(c.id),
                gpuSummary = c.gpuMode.localizedTitle(this),
                useRoot = c.engine.isRootBased() && PocketLxSettings.isRootAccessGranted(this)
            )
        }
        rowDetailStorage.setOnClickListener { showStorageDialog() }
    }

    private fun bindContainer() {
        val c = containerStore.getContainer(containerId)
        if (c == null) {
            finish()
            return
        }
        container = c
        val running = ContainerRuntimeManager.isRunning(c.id)
        val desktopRunning = ContainerRuntimeManager.isDesktopRunning(c.id)

        tvDetailTitle.text = c.name
        tvDetailSubtitle.text = c.localizedSubtitle(this)
        ContainerPreviewHelper.bindPreview(this, c, ivDetailThumb, tvDetailPreviewBadge)

        tvDetailStatus.text = if (running) {
            getString(R.string.hub_status_running)
        } else {
            getString(R.string.hub_status_stopped)
        }
        tvDetailStatus.setTextColor(
            ContextCompat.getColor(this, if (running) R.color.accent_green else R.color.text_primary)
        )

        btnDetailStart.text = when {
            running && c.hasDesktop() -> getString(R.string.hub_action_enter)
            c.hasDesktop() -> getString(R.string.hub_action_start)
            else -> getString(R.string.hub_action_shell)
        }
        btnDetailStart.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (running) R.color.accent_cyan else R.color.m3_primary_pill)
        )

        val headlessRunning = HeadlessServiceManager.isRunning(c.id)
        if (desktopRunning) {
            btnDetailSecondary.setText(R.string.detail_btn_stop)
            btnDetailSecondary.setIconResource(R.drawable.ic_stop_square)
        } else if (headlessRunning) {
            btnDetailSecondary.setText(R.string.detail_btn_stop_bg)
            btnDetailSecondary.setIconResource(R.drawable.ic_stop_square)
        } else {
            btnDetailSecondary.setText(R.string.detail_btn_repair)
            btnDetailSecondary.setIconResource(R.drawable.ic_build_wrench)
        }

        tvDetailServicesValue.text = when {
            headlessRunning -> getString(R.string.detail_services_running_fmt, c.startupCommands.size)
            c.startupCommands.isNotEmpty() -> getString(R.string.detail_services_idle_fmt, c.startupCommands.size)
            else -> getString(R.string.detail_services_idle_none)
        }
        tvDetailServicesValue.setTextColor(
            ContextCompat.getColor(this, if (headlessRunning) R.color.accent_green else R.color.text_secondary)
        )

        val sshManaged = DevServerHelper.hasManagedService(c.startupCommands, DevServerHelper.SSH_MARKER)
        val csManaged = DevServerHelper.hasManagedService(c.startupCommands, DevServerHelper.CODE_SERVER_MARKER)
        if (headlessRunning) {
            val lanIp = runCatching { DevServerHelper.detectLanAddresses().primaryLanIp }.getOrNull() ?: "127.0.0.1"
            val parts = mutableListOf<String>()
            if (sshManaged) {
                parts.add("SSH :${DevServerHelper.extractManagedPort(c.startupCommands, DevServerHelper.SSH_MARKER, DevServerHelper.DEFAULT_SSH_PORT)}")
            }
            if (csManaged) {
                parts.add("code-server :${DevServerHelper.extractManagedPort(c.startupCommands, DevServerHelper.CODE_SERVER_MARKER, DevServerHelper.DEFAULT_CODE_SERVER_PORT)}")
            }
            parts.add(lanIp)
            tvDetailDevServerValue.text = parts.joinToString(" · ")
            tvDetailDevServerValue.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
        } else {
            tvDetailDevServerValue.text = getString(R.string.detail_row_dev_server_sub)
            tvDetailDevServerValue.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }

        val hasDesktop = c.hasDesktop()
        rowDetailGpu.visibility = if (hasDesktop) View.VISIBLE else View.GONE
        rowDetailDisplay.visibility = View.VISIBLE
        rowDetailAudio.visibility = if (hasDesktop) View.VISIBLE else View.GONE

        val engineLabel = c.engine.localizedTitle(this)
        tvDetailEngineValue.text = if (c.engine.isRootBased() && !PocketLxSettings.isRootAccessGranted(this)) {
            engineLabel + getString(R.string.detail_engine_ungranted_suffix)
        } else {
            engineLabel
        }

        val audioBase = getString(
            when {
                c.audioEnabled && c.microphoneEnabled -> R.string.detail_audio_status_mic
                c.audioEnabled -> R.string.detail_audio_status_on
                else -> R.string.detail_audio_status_off
            }
        )
        tvDetailAudioValue.text = if (c.cameraEnabled) {
            audioBase + getString(R.string.detail_audio_status_camera_suffix)
        } else {
            audioBase
        }

        tvDetailLogsSub.text = getString(
            if (hasDesktop) R.string.detail_row_logs_sub else R.string.detail_row_logs_sub_cli
        )

        tvDetailGpuValue.text = c.gpuMode.localizedTitle(this)
        tvDetailScaleValue.text = if (hasDesktop) {
            "${c.uiScaleMode.localizedTitle(this)} · ${c.orientationMode.localizedTitle(this)}"
        } else {
            c.orientationMode.localizedTitle(this)
        }
        val aptPreset = MirrorConfig.DEFAULT_APT_MIRRORS.firstOrNull { it.id == c.aptMirrorId }
            ?: MirrorConfig.DEFAULT_APT_MIRROR
        val dnsBadge = if (c.dnsMode == DnsMode.CUSTOM && c.customDnsServers.isNotEmpty()) {
            getString(R.string.detail_network_dns_custom, c.customDnsServers.size)
        } else {
            getString(R.string.detail_network_dns_auto)
        }
        val netPrefix = if (supportsMirrorSwitch(c.distro)) {
            aptPreset.localizedName(this)
        } else {
            getString(R.string.detail_network_shared)
        }
        val proxySuffix = if (c.hasProxyConfigured()) {
            " · ${getString(R.string.detail_network_proxy_tag)}"
        } else {
            ""
        }
        tvDetailNetworkValue.text = "$netPrefix · $dnsBadge$proxySuffix"

        val hostLabel = c.effectiveHostname()
        tvDetailEnvValue.text = if (c.customEnv.isEmpty()) {
            getString(R.string.detail_env_value_none, hostLabel)
        } else {
            getString(R.string.detail_env_value_fmt, hostLabel, c.customEnv.size)
        }
        val sizeText = if (cachedSizeBytes >= 0L) ReadinessChecker.formatBytes(cachedSizeBytes) else getString(R.string.detail_calculating)
        val mountDesc = SharedStorageHelper.describeMountSource(
            this, c.sharedStorageEnabled, PocketLxSettings.isChineseLocale(this)
        )
        tvDetailSize.text = sizeText
        val extraMountsSuffix = if (c.customMounts.isNotEmpty()) {
            getString(R.string.mounts_count_suffix, c.customMounts.size)
        } else {
            ""
        }
        tvDetailStorageValue.text = "$mountDesc$extraMountsSuffix · $sizeText"

        tvDetailGroupDisplaySummary.text = if (hasDesktop) {
            "${c.gpuMode.localizedTitle(this)} · ${c.uiScaleMode.localizedTitle(this)} · ${tvDetailAudioValue.text}"
        } else {
            "${c.orientationMode.localizedTitle(this)} · ${getString(R.string.detail_row_shortcuts)}"
        }
        tvDetailGroupSystemSummary.text = listOf(
            engineLabel,
            netPrefix,
            hostLabel,
            tvDetailServicesValue.text.toString()
        ).joinToString(" · ")
        tvDetailGroupStorageSummary.text = getString(R.string.detail_group_storage_sub_fmt, sizeText)

        if (activeSection != DetailSection.OVERVIEW) {
            tvSubpageSubtitle.text = "${c.name} · ${c.localizedSubtitle(this)}"
        }

        applyGroupRowBackgrounds(listOf(rowDetailGpu, rowDetailDisplay, rowDetailAudio, rowDetailShortcuts))
        applyGroupRowBackgrounds(listOf(rowDetailEngine, rowDetailNetwork, rowDetailEnv, rowDetailServices))
        applyGroupRowBackgrounds(listOf(rowDetailStorage, rowDetailMonitor, rowDetailLogs))
    }

    private fun handleDetailBack() {
        if (!isTwoPaneMode && activeSection != DetailSection.OVERVIEW) {
            showSection(DetailSection.OVERVIEW)
        } else {
            finish()
        }
    }

    private fun showSection(section: DetailSection, animate: Boolean = true) {
        val c = container
        if (isTwoPaneMode) {
            val effective = if (section == DetailSection.OVERVIEW) DetailSection.DISPLAY else section
            activeSection = effective
            scrollViewDetail.visibility = View.VISIBLE
            detailOverviewContainer.visibility = View.VISIBLE
            scrollViewSubpage.visibility = View.VISIBLE
            detailSubpageContainer.visibility = View.VISIBLE
            btnDetailMore.visibility = View.VISIBLE
            subGroupDisplay.visibility = if (effective == DetailSection.DISPLAY) View.VISIBLE else View.GONE
            subGroupSystem.visibility = if (effective == DetailSection.SYSTEM) View.VISIBLE else View.GONE
            subGroupStorage.visibility = if (effective == DetailSection.STORAGE) View.VISIBLE else View.GONE
            tvSubpageTitle.setText(
                when (effective) {
                    DetailSection.DISPLAY -> R.string.detail_group_display
                    DetailSection.SYSTEM -> R.string.detail_group_system
                    DetailSection.STORAGE -> R.string.detail_group_storage
                    DetailSection.OVERVIEW -> R.string.detail_group_display
                }
            )
            tvSubpageSubtitle.text = if (c != null) "${c.name} · ${c.localizedSubtitle(this)}" else ""
            scrollViewSubpage.scrollTo(0, 0)
            updateTwoPaneSelectionHighlight(effective)
            if (animate) {
                detailSubpageContainer.animate().cancel()
                detailSubpageContainer.alpha = 0f
                detailSubpageContainer.animate().alpha(1f).setDuration(140L).start()
            } else {
                detailSubpageContainer.alpha = 1f
            }
            return
        }

        activeSection = section
        updateTwoPaneSelectionHighlight(null)
        val targetView: View
        if (section == DetailSection.OVERVIEW) {
            scrollViewDetail.visibility = View.VISIBLE
            detailOverviewContainer.visibility = View.VISIBLE
            scrollViewSubpage.visibility = View.GONE
            detailSubpageContainer.visibility = View.GONE
            btnDetailMore.visibility = View.VISIBLE
            scrollViewDetail.scrollTo(0, 0)
            targetView = detailOverviewContainer
        } else {
            scrollViewDetail.visibility = View.GONE
            detailOverviewContainer.visibility = View.GONE
            scrollViewSubpage.visibility = View.VISIBLE
            detailSubpageContainer.visibility = View.VISIBLE
            btnDetailMore.visibility = View.GONE
            subGroupDisplay.visibility = if (section == DetailSection.DISPLAY) View.VISIBLE else View.GONE
            subGroupSystem.visibility = if (section == DetailSection.SYSTEM) View.VISIBLE else View.GONE
            subGroupStorage.visibility = if (section == DetailSection.STORAGE) View.VISIBLE else View.GONE
            tvSubpageTitle.setText(
                when (section) {
                    DetailSection.DISPLAY -> R.string.detail_group_display
                    DetailSection.SYSTEM -> R.string.detail_group_system
                    DetailSection.STORAGE -> R.string.detail_group_storage
                    DetailSection.OVERVIEW -> R.string.detail_group_display
                }
            )
            tvSubpageSubtitle.text = if (c != null) "${c.name} · ${c.localizedSubtitle(this)}" else ""
            scrollViewSubpage.scrollTo(0, 0)
            targetView = detailSubpageContainer
        }
        if (animate) {
            targetView.animate().cancel()
            targetView.alpha = 0f
            targetView.animate().alpha(1f).setDuration(140L).start()
        } else {
            targetView.alpha = 1f
        }
    }

    private fun updateTwoPaneSelectionHighlight(active: DetailSection?) {
        val selectedTint = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.bg_card_selected))
        ViewCompat.setBackgroundTintList(
            rowDetailGroupDisplay,
            if (active == DetailSection.DISPLAY) selectedTint else null
        )
        ViewCompat.setBackgroundTintList(
            rowDetailGroupSystem,
            if (active == DetailSection.SYSTEM) selectedTint else null
        )
        ViewCompat.setBackgroundTintList(
            rowDetailGroupStorage,
            if (active == DetailSection.STORAGE) selectedTint else null
        )
    }

    private fun applyGroupRowBackgrounds(rows: List<View>) {
        val visible = rows.filter { it.visibility == View.VISIBLE }
        if (visible.isEmpty()) return
        val density = resources.displayMetrics.density
        val firstMargin = (16f * density).toInt()
        val midMargin = (3f * density).toInt()
        visible.forEachIndexed { index, view ->
            val bgRes = when {
                visible.size == 1 -> R.drawable.bg_m3_group_single
                index == 0 -> R.drawable.bg_m3_group_top
                index == visible.lastIndex -> R.drawable.bg_m3_group_bottom
                else -> R.drawable.bg_m3_group_mid
            }
            view.setBackgroundResource(bgRes)
            val lp = view.layoutParams as? LinearLayout.LayoutParams
            if (lp != null) {
                lp.topMargin = if (index == 0) firstMargin else midMargin
                view.layoutParams = lp
            }
        }
    }

    private fun loadStorageSizeAsync() {
        val dir = containerStore.rootfsDir(containerId)
        executor.execute {
            val bytes = rootfsManager.computeDirectorySizeBytes(dir)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                cachedSizeBytes = bytes
                bindContainer()
            }
        }
    }

    private fun startOrEnterContainer() {
        val c = container ?: return
        containerStore.markLaunched(c.id)
        if (c.hasDesktop()) {
            val intent = Intent(this, DesktopActivity::class.java).apply {
                putExtra(DesktopActivity.EXTRA_CONTAINER_ID, c.id)
            }
            startActivity(intent)
        } else {
            openRootShell()
        }
    }

    private fun openRootShell() {
        val c = container ?: return
        val intent = Intent(this, ContainerShellActivity::class.java).apply {
            putExtra(ContainerShellActivity.EXTRA_CONTAINER_ID, c.id)
        }
        startActivity(intent)
    }

    private fun repairContainerConfig() {
        val c = container ?: return
        btnDetailSecondary.isEnabled = false
        val rootfs = containerStore.rootfsDir(c.id)
        val aptPreset = MirrorConfig.DEFAULT_APT_MIRRORS.firstOrNull { it.id == c.aptMirrorId }
            ?: MirrorConfig.DEFAULT_APT_MIRROR
        val dm = resources.displayMetrics
        val scaled = DesktopResolutionScaler.compute(
            physicalWidth = dm.widthPixels,
            physicalHeight = dm.heightPixels,
            dpi = dm.densityDpi,
            uiScaleOverride = c.uiScaleMode.scaleOverride
        )
        executor.execute {
            val res = runCatching {
                val (syncedHost, syncedDns) = ContainerNetworkConfigHelper.syncNetworkConfig(
                    applicationContext, rootfs, c
                )
                val sourceLabel = if (c.dnsMode == DnsMode.CUSTOM && c.customDnsServers.isNotEmpty()) {
                    "custom"
                } else {
                    "host-sync"
                }
                rootfsManager.ensureContainerConfig(
                    targetDir = rootfs,
                    distro = c.distro,
                    aptMirror = aptPreset,
                    uiScale = scaled.uiScale,
                    xftDpi = scaled.xftDpi,
                    hostname = syncedHost,
                    resolvConfContent = ContainerNetworkConfigHelper.buildResolvConfContent(syncedDns, sourceLabel)
                )
            }
            runOnUiThread {
                btnDetailSecondary.isEnabled = true
                if (isFinishing || isDestroyed) return@runOnUiThread
                res.onSuccess {
                    Toast.makeText(this, R.string.detail_repair_done, Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    Toast.makeText(this, "修复失败：${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showEngineModeDialog() {
        val c = container ?: return
        val engines = ContainerEngine.entries
        val d = resources.displayMetrics.density
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (8f * d).toInt(), 0, (4f * d).toInt())
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.detail_engine_dialog_title)
            .setView(list)
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        val inflater = LayoutInflater.from(this)
        for (engine in engines) {
            val row = inflater.inflate(R.layout.item_gpu_mode_option, list, false)
            row.findViewById<TextView>(R.id.tvOptionTitle).text = engine.localizedTitle(this)
            row.findViewById<TextView>(R.id.tvOptionSubtitle).text = engine.localizedSubtitle(this)
            row.findViewById<RadioButton>(R.id.rbOptionSelected).isChecked = engine == c.engine
            row.setOnClickListener {
                dialog.dismiss()
                if (engine == c.engine) return@setOnClickListener
                when (engine) {
                    ContainerEngine.ROOT_CHROOT -> handleSwitchToRootEngine(c)
                    ContainerEngine.ROOT_PID1 -> handleSwitchToPid1Engine(c)
                    ContainerEngine.LXKERNEL -> handleSwitchToRootlessEngine(c)
                }
            }
            list.addView(row)
        }
        dialog.show()
    }

    private fun handleSwitchToRootEngine(c: LinuxContainer) {
        val confirmAndSave = {
            val applySwitch = {
                containerStore.updateContainer(c.id) { it.copy(engine = ContainerEngine.ROOT_CHROOT) }
                bindContainer()
                Toast.makeText(this, R.string.detail_engine_switched_root, Toast.LENGTH_SHORT).show()
            }
            if (RootEngineManager.isHost16KbPageSize()) {
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.detail_engine_16k_confirm_title)
                    .setMessage(R.string.detail_engine_16k_confirm_msg)
                    .setPositiveButton(R.string.action_ok) { _, _ -> applySwitch() }
                    .setNegativeButton(R.string.action_cancel, null)
                    .show()
            } else {
                applySwitch()
            }
        }
        if (PocketLxSettings.isRootAccessGranted(this)) {
            confirmAndSave()
            return
        }
        Toast.makeText(this, R.string.detail_engine_requesting_root, Toast.LENGTH_SHORT).show()
        executor.execute {
            val probe = RootEngineManager.requestRootAccess(applicationContext)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (probe.granted) {
                    confirmAndSave()
                } else {
                    Toast.makeText(this, R.string.detail_engine_root_denied, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun handleSwitchToPid1Engine(c: LinuxContainer) {
        val runProbeAndShow = {
            Toast.makeText(this, R.string.detail_pid1_probing, Toast.LENGTH_SHORT).show()
            val helperPath = rootfsManager.rootHelperFile.absolutePath
            executor.execute {
                val caps = RootEngineManager.probeKernelCapabilities(helperPath)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    showKernelProbeDialog(caps, allowSwitchToPid1 = true, targetContainer = c)
                }
            }
        }
        if (PocketLxSettings.isRootAccessGranted(this)) {
            runProbeAndShow()
            return
        }
        Toast.makeText(this, R.string.detail_engine_requesting_root, Toast.LENGTH_SHORT).show()
        executor.execute {
            val probe = RootEngineManager.requestRootAccess(applicationContext)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (probe.granted) {
                    runProbeAndShow()
                } else {
                    Toast.makeText(this, R.string.detail_engine_root_denied, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showKernelProbeDialog(
        caps: io.github.wkbin.pocketlx.root.RootKernelCapabilities,
        allowSwitchToPid1: Boolean,
        targetContainer: LinuxContainer
    ) {
        fun mark(ok: Boolean): String = if (ok) "✓" else "✗"
        val isZh = PocketLxSettings.isChineseLocale(this)
        val summary = buildString {
            appendLine("Kernel: ${caps.kernelRelease}")
            appendLine("Page Size: ${caps.pageSize} bytes")
            appendLine()
            appendLine("${mark(caps.mntNs)} MNT NS (CLONE_NEWNS)")
            appendLine("${mark(caps.pidNs)} PID NS (CLONE_NEWPID)")
            appendLine("${mark(caps.utsNs)} UTS NS (CLONE_NEWUTS)")
            appendLine("${mark(caps.ipcNs)} IPC NS (CLONE_NEWIPC)")
            appendLine("${mark(caps.netNs)} NET NS (CLONE_NEWNET)")
            appendLine("${mark(caps.userNs)} USER NS (CLONE_NEWUSER)")
            appendLine("${mark(caps.cgroupV2)} cgroup v2")
            appendLine("${mark(caps.devptsNewInstance)} devpts (newinstance)")
            appendLine("${mark(caps.sysvIpc)} SysV IPC")
            appendLine()
            if (caps.systemdReady) {
                append(if (isZh) "结论：支持真 PID 1，且具备 systemd / OpenRC 运行条件。" else "Result: True PID 1 ready; systemd/OpenRC prerequisites met.")
            } else if (caps.pid1Ready) {
                append(if (isZh) "结论：支持真 PID 1（推荐内置轻量 Reaper；systemd 所需项不完整）。" else "Result: True PID 1 ready (built-in reaper recommended; systemd incomplete).")
            } else {
                append(getString(R.string.detail_pid1_unsupported))
            }
            if (caps.error.isNotBlank()) {
                append("\n\nError: ").append(caps.error)
            }
        }
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.detail_pid1_probe_title)
            .setMessage(summary)
        if (allowSwitchToPid1 && caps.pid1Ready) {
            builder.setPositiveButton(R.string.action_ok) { _, _ ->
                val apply = {
                    containerStore.updateContainer(targetContainer.id) {
                        it.copy(
                            engine = ContainerEngine.ROOT_PID1,
                            pid1UseSystemd = if (caps.systemdReady) it.pid1UseSystemd else false
                        )
                    }
                    bindContainer()
                    Toast.makeText(this, R.string.detail_pid1_switched, Toast.LENGTH_SHORT).show()
                }
                if (RootEngineManager.isHost16KbPageSize()) {
                    MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.detail_engine_16k_confirm_title)
                        .setMessage(R.string.detail_engine_16k_confirm_msg)
                        .setPositiveButton(R.string.action_ok) { _, _ -> apply() }
                        .setNegativeButton(R.string.action_cancel, null)
                        .show()
                } else {
                    apply()
                }
            }
            builder.setNegativeButton(R.string.action_cancel, null)
        } else {
            builder.setPositiveButton(R.string.action_close, null)
        }
        builder.show()
    }

    private fun handleSwitchToRootlessEngine(c: LinuxContainer) {
        val wasRoot = c.engine.isRootBased()
        val wasPid1 = c.engine == ContainerEngine.ROOT_PID1
        containerStore.updateContainer(c.id) { it.copy(engine = ContainerEngine.LXKERNEL) }
        bindContainer()
        if (wasRoot && PocketLxSettings.isRootAccessGranted(this)) {
            Toast.makeText(this, R.string.detail_engine_reclaiming_files, Toast.LENGTH_SHORT).show()
            val cDir = containerStore.containerDir(c.id)
            val rootfs = containerStore.rootfsDir(c.id)
            val helperPath = rootfsManager.rootHelperFile.absolutePath
            executor.execute {
                if (wasPid1) {
                    RootEngineManager.stopPid1Container(rootfs, helperPath)
                }
                RootEngineManager.reclaimContainerOwnership(cDir)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this, R.string.detail_engine_switched_lxkernel, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        } else {
            Toast.makeText(this, R.string.detail_engine_switched_lxkernel, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showGpuModeDialog() {
        val c = container ?: return
        val modes = GpuRenderMode.entries
        val d = resources.displayMetrics.density
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (8f * d).toInt(), 0, (4f * d).toInt())
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.detail_row_gpu)
            .setView(list)
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        val inflater = LayoutInflater.from(this)
        for (mode in modes) {
            val row = inflater.inflate(R.layout.item_gpu_mode_option, list, false)
            row.findViewById<TextView>(R.id.tvOptionTitle).text = mode.localizedTitle(this)
            row.findViewById<TextView>(R.id.tvOptionSubtitle).text = mode.localizedSubtitle(this)
            row.findViewById<RadioButton>(R.id.rbOptionSelected).isChecked = mode == c.gpuMode
            row.setOnClickListener {
                dialog.dismiss()
                val applyGpu = {
                    containerStore.updateContainer(c.id) { it.copy(gpuMode = mode) }
                    bindContainer()
                    if (ContainerRuntimeManager.isDesktopRunning(c.id)) {
                        Toast.makeText(this, R.string.detail_restart_hint, Toast.LENGTH_SHORT).show()
                    }
                }
                if (mode == GpuRenderMode.TURNIP_ADRENO && !GpuDiagnostics.hasKgslDevice()) {
                    MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.detail_gpu_turnip_warn_title)
                        .setMessage(R.string.detail_gpu_turnip_warn_msg)
                        .setPositiveButton(R.string.action_save) { _, _ -> applyGpu() }
                        .setNegativeButton(R.string.action_cancel, null)
                        .show()
                } else {
                    applyGpu()
                }
            }
            list.addView(row)
        }
        dialog.show()
    }

    private fun showDisplayDialog() {
        val c = container ?: return
        if (!c.hasDesktop()) {
            showOrientationDialog()
            return
        }
        val items = arrayOf(
            getString(R.string.detail_display_action_scale),
            getString(R.string.detail_display_action_orientation)
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.detail_row_display)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showUiScaleDialog()
                    1 -> showOrientationDialog()
                }
            }
            .setNegativeButton(R.string.action_close, null)
            .show()
    }

    private fun showOrientationDialog() {
        val c = containerStore.getContainer(containerId) ?: return
        val modes = DisplayOrientationMode.entries
        val labels = modes.map { it.localizedTitle(this) }.toTypedArray()
        val idx = modes.indexOf(c.orientationMode).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.detail_orientation_dialog_title)
            .setSingleChoiceItems(labels, idx) { dialog, which ->
                val chosen = modes[which]
                containerStore.updateContainer(c.id) { it.copy(orientationMode = chosen) }
                bindContainer()
                dialog.dismiss()
                Toast.makeText(
                    this,
                    getString(R.string.detail_orientation_saved, chosen.localizedTitle(this)),
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showUiScaleDialog() {
        val c = container ?: return
        val modes = UiScaleMode.entries
        val labels = modes.map { it.localizedTitle(this) }.toTypedArray()
        val idx = modes.indexOf(c.uiScaleMode).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.detail_row_display)
            .setSingleChoiceItems(labels, idx) { dialog, which ->
                val chosen = modes[which]
                containerStore.updateContainer(c.id) { it.copy(uiScaleMode = chosen) }
                bindContainer()
                dialog.dismiss()
                if (ContainerRuntimeManager.isDesktopRunning(c.id)) {
                    Toast.makeText(this, R.string.detail_restart_hint, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun supportsMirrorSwitch(distro: ContainerDistro): Boolean =
        distro == ContainerDistro.UBUNTU ||
            distro == ContainerDistro.DEBIAN ||
            distro == ContainerDistro.ARCH

    private fun showNetworkDialog() {
        val c = container ?: return
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        if (supportsMirrorSwitch(c.distro)) {
            actions.add(getString(R.string.detail_network_action_mirror) to { showNetworkMirrorDialog() })
        }
        actions.add(getString(R.string.detail_network_action_dns) to { showDnsDialog() })
        actions.add(getString(R.string.detail_network_action_proxy) to { showProxyPresetDialog() })
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.detail_row_network)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                actions[which].second.invoke()
            }
            .setNegativeButton(R.string.action_close, null)
            .show()
    }

    private fun showNetworkMirrorDialog() {
        val c = container ?: return
        if (!supportsMirrorSwitch(c.distro)) return
        val mirrors = MirrorConfig.DEFAULT_APT_MIRRORS
        val labels = mirrors.map { it.localizedName(this) }.toTypedArray()
        val idx = mirrors.indexOfFirst { it.id == c.aptMirrorId }.coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.detail_network_action_mirror)
            .setSingleChoiceItems(labels, idx) { dialog, which ->
                val chosen = mirrors[which]
                containerStore.updateContainer(c.id) { it.copy(aptMirrorId = chosen.id) }
                bindContainer()
                dialog.dismiss()
                repairContainerConfig()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showDnsDialog() {
        val c = containerStore.getContainer(containerId) ?: return
        val d = resources.displayMetrics.density
        val pad = (16f * d).toInt()
        val hostDns = ContainerNetworkConfigHelper.queryHostDnsServers(this)
        val detectedText = if (hostDns.isNotEmpty()) {
            getString(R.string.detail_dns_detected, hostDns.joinToString(", "))
        } else {
            getString(R.string.detail_dns_detected_none)
        }
        val tvDetected = TextView(this).apply {
            text = detectedText
            textSize = 12.5f
            setTextColor(ContextCompat.getColor(this@ContainerDetailActivity, R.color.accent_cyan))
            setPadding(0, 0, 0, (10f * d).toInt())
        }
        val rbAuto = RadioButton(this).apply {
            text = getString(R.string.detail_dns_mode_auto)
            isChecked = c.dnsMode == DnsMode.AUTO_SYNC
        }
        val rbCustom = RadioButton(this).apply {
            text = getString(R.string.detail_dns_mode_custom)
            isChecked = c.dnsMode == DnsMode.CUSTOM
        }
        val etServers = EditText(this).apply {
            hint = getString(R.string.detail_dns_input_hint)
            setText(c.customDnsServers.joinToString(", "))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 2
            visibility = if (rbCustom.isChecked) View.VISIBLE else View.GONE
        }
        rbAuto.setOnClickListener {
            rbAuto.isChecked = true
            rbCustom.isChecked = false
            etServers.visibility = View.GONE
        }
        rbCustom.setOnClickListener {
            rbCustom.isChecked = true
            rbAuto.isChecked = false
            etServers.visibility = View.VISIBLE
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10f * d).toInt(), pad, 0)
            addView(tvDetected)
            addView(rbAuto)
            addView(rbCustom)
            addView(etServers)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.detail_dns_dialog_title)
            .setView(wrap)
            .setPositiveButton(R.string.action_save) { _, _ ->
                if (rbCustom.isChecked) {
                    val parsed = LinuxContainer.parseDnsServerList(etServers.text.toString())
                    if (parsed.isEmpty()) {
                        Toast.makeText(this, R.string.detail_dns_invalid, Toast.LENGTH_LONG).show()
                        return@setPositiveButton
                    }
                    val updated = containerStore.updateContainer(c.id) {
                        it.copy(dnsMode = DnsMode.CUSTOM, customDnsServers = parsed)
                    }
                    if (updated != null) {
                        bindContainer()
                        executor.execute {
                            val written = ContainerNetworkConfigHelper.syncResolvConf(
                                applicationContext, containerStore.rootfsDir(updated.id), updated
                            )
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed) {
                                    Toast.makeText(
                                        this,
                                        getString(R.string.detail_dns_saved_custom, written.joinToString(", ")),
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        }
                    }
                } else {
                    val updated = containerStore.updateContainer(c.id) {
                        it.copy(dnsMode = DnsMode.AUTO_SYNC)
                    }
                    if (updated != null) {
                        bindContainer()
                        executor.execute {
                            val written = ContainerNetworkConfigHelper.syncResolvConf(
                                applicationContext, containerStore.rootfsDir(updated.id), updated
                            )
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed) {
                                    Toast.makeText(
                                        this,
                                        getString(R.string.detail_dns_saved_auto, written.joinToString(", ")),
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        }
                    }
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showProxyPresetDialog() {
        val c = containerStore.getContainer(containerId) ?: return
        val items = mutableListOf(
            getString(R.string.detail_proxy_clash),
            getString(R.string.detail_proxy_v2ray),
            getString(R.string.detail_proxy_custom)
        )
        if (c.hasProxyConfigured()) {
            items.add(getString(R.string.detail_proxy_clear))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.detail_proxy_title)
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0 -> applyProxyPresetAndSave(c.id, "http://127.0.0.1:7890", "socks5://127.0.0.1:7890")
                    1 -> applyProxyPresetAndSave(c.id, "http://127.0.0.1:10809", "socks5://127.0.0.1:10808")
                    2 -> showCustomProxyInputDialog(c.id)
                    3 -> {
                        containerStore.updateContainer(c.id) { cur ->
                            cur.copy(customEnv = ContainerNetworkConfigHelper.clearProxyEnv(cur.customEnv))
                        }
                        bindContainer()
                        Toast.makeText(this, R.string.detail_proxy_cleared, Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showCustomProxyInputDialog(cId: String) {
        val d = resources.displayMetrics.density
        val pad = (16f * d).toInt()
        val et = EditText(this).apply {
            hint = getString(R.string.detail_proxy_custom_hint)
            setText("http://127.0.0.1:7890")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(et)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.detail_proxy_title)
            .setView(wrap)
            .setPositiveButton(R.string.action_save) { _, _ ->
                val normalized = ContainerNetworkConfigHelper.normalizeProxyEndpoint(et.text.toString())
                if (normalized == null) {
                    Toast.makeText(this, R.string.detail_proxy_invalid, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                applyProxyPresetAndSave(cId, normalized, normalized)
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun applyProxyPresetAndSave(cId: String, httpUrl: String, socksUrl: String) {
        containerStore.updateContainer(cId) { cur ->
            cur.copy(
                customEnv = ContainerNetworkConfigHelper.applyProxyPreset(
                    existingEnv = cur.customEnv,
                    httpProxyUrl = httpUrl,
                    socksProxyUrl = socksUrl
                )
            )
        }
        bindContainer()
        Toast.makeText(this, R.string.detail_proxy_saved, Toast.LENGTH_LONG).show()
    }

    private fun showEnvAndHostnameDialog() {
        val c = containerStore.getContainer(containerId) ?: return
        val actions = arrayOf(
            getString(R.string.detail_env_action_hostname, c.effectiveHostname()),
            getString(R.string.detail_env_action_vars, c.customEnv.size)
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.detail_row_env)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> showHostnameDialog()
                    1 -> showCustomEnvDialog()
                }
            }
            .setNegativeButton(R.string.action_close, null)
            .show()
    }

    private fun showHostnameDialog() {
        val c = containerStore.getContainer(containerId) ?: return
        val d = resources.displayMetrics.density
        val pad = (16f * d).toInt()
        val et = EditText(this).apply {
            hint = getString(R.string.detail_hostname_hint)
            setText(c.effectiveHostname())
            setSelection(text.length)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(et)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.detail_hostname_title)
            .setView(wrap)
            .setPositiveButton(R.string.action_save) { _, _ ->
                val raw = et.text.toString().trim().lowercase()
                if (!LinuxContainer.isValidHostname(raw)) {
                    Toast.makeText(this, R.string.detail_hostname_invalid, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val updated = containerStore.updateContainer(c.id) { it.copy(hostname = raw) }
                if (updated != null) {
                    bindContainer()
                    executor.execute {
                        val synced = ContainerNetworkConfigHelper.syncHostnameFiles(
                            containerStore.rootfsDir(updated.id), updated.hostname, applicationContext
                        )
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                Toast.makeText(
                                    this,
                                    getString(R.string.detail_hostname_saved, synced),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showCustomEnvDialog() {
        val c = containerStore.getContainer(containerId) ?: return
        val entries = c.customEnv.entries.toList()
        val items = ArrayList<String>(entries.size + 3)
        items.add(getString(R.string.detail_env_add))
        items.add(getString(R.string.detail_env_proxy_preset))
        for ((k, v) in entries) {
            items.add("$k=$v")
        }
        if (entries.isNotEmpty()) {
            items.add(getString(R.string.detail_env_clear_all))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.detail_env_dialog_title)
            .setItems(items.toTypedArray()) { _, which ->
                when {
                    which == 0 -> showEditEnvVarDialog(null, "")
                    which == 1 -> showProxyPresetDialog()
                    entries.isNotEmpty() && which == items.lastIndex -> {
                        containerStore.updateContainer(c.id) { it.copy(customEnv = emptyMap()) }
                        bindContainer()
                        Toast.makeText(this, R.string.detail_env_cleared, Toast.LENGTH_SHORT).show()
                    }
                    else -> {
                        val target = entries.getOrNull(which - 2) ?: return@setItems
                        MaterialAlertDialogBuilder(this)
                            .setTitle(getString(R.string.detail_env_edit_title, target.key))
                            .setMessage("${target.key}=${target.value}")
                            .setPositiveButton(R.string.action_edit) { _, _ ->
                                showEditEnvVarDialog(target.key, target.value)
                            }
                            .setNeutralButton(R.string.action_delete) { _, _ ->
                                containerStore.updateContainer(c.id) { cur ->
                                    cur.copy(customEnv = cur.customEnv - target.key)
                                }
                                bindContainer()
                                Toast.makeText(this, R.string.detail_env_removed, Toast.LENGTH_SHORT).show()
                            }
                            .setNegativeButton(R.string.action_cancel, null)
                            .show()
                    }
                }
            }
            .setNegativeButton(R.string.action_close, null)
            .show()
    }

    private fun showEditEnvVarDialog(existingKey: String?, existingValue: String) {
        val c = containerStore.getContainer(containerId) ?: return
        val d = resources.displayMetrics.density
        val pad = (16f * d).toInt()
        val etKey = EditText(this).apply {
            hint = getString(R.string.detail_env_key_hint)
            setText(existingKey.orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val etVal = EditText(this).apply {
            hint = getString(R.string.detail_env_val_hint)
            setText(existingValue)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(etKey)
            addView(etVal)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(
                if (existingKey == null) getString(R.string.detail_env_add)
                else getString(R.string.detail_env_edit_title, existingKey)
            )
            .setView(wrap)
            .setPositiveButton(R.string.action_save) { _, _ ->
                val newKey = etKey.text.toString().trim()
                val newVal = LinuxContainer.sanitizeEnvValue(etVal.text.toString())
                if (!LinuxContainer.isValidEnvKey(newKey)) {
                    Toast.makeText(this, R.string.detail_env_invalid_key, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val alreadyHas = c.customEnv.containsKey(newKey) || existingKey == newKey
                if (!alreadyHas && c.customEnv.size >= LinuxContainer.MAX_CUSTOM_ENV) {
                    Toast.makeText(
                        this,
                        getString(R.string.detail_env_limit_reached, LinuxContainer.MAX_CUSTOM_ENV),
                        Toast.LENGTH_LONG
                    ).show()
                    return@setPositiveButton
                }
                containerStore.updateContainer(c.id) { cur ->
                    val next = LinkedHashMap(cur.customEnv)
                    if (existingKey != null && existingKey != newKey) {
                        next.remove(existingKey)
                    }
                    next[newKey] = newVal
                    cur.copy(customEnv = LinuxContainer.sanitizeCustomEnv(next))
                }
                bindContainer()
                Toast.makeText(this, R.string.detail_env_saved, Toast.LENGTH_LONG).show()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showServicesDialog() {
        val c = containerStore.getContainer(containerId) ?: return
        if (c.engine == ContainerEngine.ROOT_PID1 && PocketLxSettings.isRootAccessGranted(this)) {
            val rootfs = containerStore.rootfsDir(c.id)
            executor.execute {
                val pid1Alive = RootEngineManager.isPid1Running(rootfs)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        presentServicesDialog(c, pid1Alive)
                    }
                }
            }
        } else {
            presentServicesDialog(c, pid1Alive = false)
        }
    }

    private fun presentServicesDialog(c: LinuxContainer, pid1Alive: Boolean) {
        val running = HeadlessServiceManager.isRunning(c.id)
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        if (running) {
            actions.add(getString(R.string.detail_services_action_stop) to {
                HeadlessServiceManager.stopHeadless(this, c.id)
                Toast.makeText(this, R.string.detail_services_stopped, Toast.LENGTH_SHORT).show()
                bindContainer()
            })
        } else {
            actions.add(getString(R.string.detail_services_action_start) to {
                startHeadlessForContainer(c)
            })
        }
        actions.add(getString(R.string.detail_services_action_logs) to {
            showServiceLogsDialog(c)
        })
        actions.add(getString(R.string.detail_services_action_cmds, c.startupCommands.size) to {
            showStartupCommandsDialog()
        })
        if (c.hasDesktop()) {
            val toggleLabel = getString(
                if (c.runStartupOnDesktop) R.string.detail_services_action_autorun_on
                else R.string.detail_services_action_autorun_off
            )
            actions.add(toggleLabel to {
                containerStore.updateContainer(c.id) { it.copy(runStartupOnDesktop = !it.runStartupOnDesktop) }
                bindContainer()
            })
        }
        if (c.engine == ContainerEngine.ROOT_PID1 && PocketLxSettings.isRootAccessGranted(this)) {
            val rootfs = containerStore.rootfsDir(c.id)
            val helperPath = rootfsManager.rootHelperFile.absolutePath
            if (pid1Alive) {
                actions.add(getString(R.string.detail_pid1_action_stop) to {
                    executor.execute {
                        RootEngineManager.stopPid1Container(rootfs, helperPath)
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                Toast.makeText(this, R.string.detail_pid1_stopped, Toast.LENGTH_SHORT).show()
                                bindContainer()
                            }
                        }
                    }
                })
            } else {
                actions.add(getString(R.string.detail_pid1_action_boot) to {
                    val sharedDir = SharedStorageHelper.resolveHostSharedDir(this, c.sharedStorageEnabled)
                    executor.execute {
                        val res = RootEngineManager.bootPid1Container(
                            rootfsDir = rootfs,
                            rootHelperPath = helperPath,
                            sharedHostDir = sharedDir?.absolutePath,
                            customMountsEnv = c.buildCustomMountsEnvValue().ifBlank { null },
                            hostname = c.effectiveHostname(),
                            useSystemd = c.pid1UseSystemd
                        )
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                if (res.ok) {
                                    Toast.makeText(
                                        this,
                                        getString(R.string.detail_pid1_booted, res.hostPid, res.mode),
                                        Toast.LENGTH_LONG
                                    ).show()
                                } else {
                                    Toast.makeText(
                                        this,
                                        getString(R.string.detail_pid1_boot_failed, res.error),
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                                bindContainer()
                            }
                        }
                    }
                })
            }
            val initLabel = getString(
                if (c.pid1UseSystemd) R.string.detail_pid1_action_init_systemd
                else R.string.detail_pid1_action_init_reaper
            )
            actions.add(initLabel to {
                containerStore.updateContainer(c.id) { it.copy(pid1UseSystemd = !it.pid1UseSystemd) }
                bindContainer()
            })
            actions.add(getString(R.string.detail_pid1_action_probe) to {
                executor.execute {
                    val caps = RootEngineManager.probeKernelCapabilities(helperPath)
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            showKernelProbeDialog(caps, allowSwitchToPid1 = false, targetContainer = c)
                        }
                    }
                }
            })
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.detail_row_services)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                actions[which].second.invoke()
            }
            .setNegativeButton(R.string.action_close, null)
            .show()
    }

    private fun startHeadlessForContainer(c: LinuxContainer) {
        val rootfs = containerStore.rootfsDir(c.id)
        val loaderPath = rootfsManager.loaderFile.absolutePath
        val helperPath = rootfsManager.rootHelperFile.absolutePath
        executor.execute {
            val ok = HeadlessServiceManager.startHeadless(
                context = applicationContext,
                container = c,
                rootfsDir = rootfs,
                loaderPath = loaderPath,
                rootHelperPath = helperPath
            )
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                Toast.makeText(
                    this,
                    if (ok) R.string.detail_services_started else R.string.detail_services_start_failed,
                    Toast.LENGTH_SHORT
                ).show()
                bindContainer()
            }
        }
    }

    private fun showServiceLogsDialog(c: LinuxContainer) {
        val rootfs = containerStore.rootfsDir(c.id)
        val dp16 = (16f * resources.displayMetrics.density).toInt()
        val text = HeadlessServiceManager.getLiveLog(c.id, rootfs)
            .ifBlank { getString(R.string.detail_services_logs_empty) }
        val tv = TextView(this).apply {
            this.text = text.takeLast(40_000)
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(ContextCompat.getColor(this@ContainerDetailActivity, R.color.text_primary))
            setTextIsSelectable(true)
            setPadding(dp16, dp16, dp16, dp16)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.detail_services_logs_title, c.name))
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton(R.string.action_close, null)
            .setNeutralButton(R.string.detail_services_logs_clear) { _, _ ->
                HeadlessServiceManager.clearLog(c.id, rootfs)
                Toast.makeText(this, R.string.detail_services_logs_cleared, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.shell_menu_copy_all) { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("PocketLX Services Log", text))
                Toast.makeText(this, R.string.shell_copied, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showStartupCommandsDialog() {
        val c = containerStore.getContainer(containerId) ?: return
        val cmds = c.startupCommands
        val items = ArrayList<String>(cmds.size + 3)
        items.add(getString(R.string.detail_services_cmd_add))
        items.add(getString(R.string.detail_services_cmd_preset))
        for (cmd in cmds) {
            items.add(cmd)
        }
        if (cmds.isNotEmpty()) {
            items.add(getString(R.string.detail_services_cmd_clear_all))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.detail_services_cmds_title)
            .setItems(items.toTypedArray()) { _, which ->
                when {
                    which == 0 -> showEditStartupCmdDialog(-1, "")
                    which == 1 -> showStartupPresetDialog()
                    cmds.isNotEmpty() && which == items.lastIndex -> {
                        containerStore.updateContainer(c.id) { it.copy(startupCommands = emptyList()) }
                        bindContainer()
                        Toast.makeText(this, R.string.detail_services_cmd_cleared, Toast.LENGTH_SHORT).show()
                    }
                    else -> {
                        val idx = which - 2
                        val target = cmds.getOrNull(idx) ?: return@setItems
                        MaterialAlertDialogBuilder(this)
                            .setTitle(R.string.detail_services_cmd_edit_title)
                            .setMessage(target)
                            .setPositiveButton(R.string.action_edit) { _, _ ->
                                showEditStartupCmdDialog(idx, target)
                            }
                            .setNeutralButton(R.string.action_delete) { _, _ ->
                                containerStore.updateContainer(c.id) { cur ->
                                    cur.copy(startupCommands = cur.startupCommands.filterIndexed { i, _ -> i != idx })
                                }
                                bindContainer()
                                Toast.makeText(this, R.string.detail_services_cmd_removed, Toast.LENGTH_SHORT).show()
                            }
                            .setNegativeButton(R.string.action_cancel, null)
                            .show()
                    }
                }
            }
            .setNegativeButton(R.string.action_close, null)
            .show()
    }

    private fun showStartupPresetDialog() {
        val c = containerStore.getContainer(containerId) ?: return
        val isZh = PocketLxSettings.isChineseLocale(this)
        val presets = HeadlessServiceManager.PRESETS
        val labels = presets.map { "${it.localizedTitle(isZh)}\n${it.localizedHint(isZh)}" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.detail_services_preset_title)
            .setItems(labels) { _, which ->
                val p = presets[which]
                if (c.startupCommands.size >= LinuxContainer.MAX_STARTUP_COMMANDS &&
                    p.command !in c.startupCommands
                ) {
                    Toast.makeText(
                        this,
                        getString(R.string.detail_services_cmd_limit, LinuxContainer.MAX_STARTUP_COMMANDS),
                        Toast.LENGTH_LONG
                    ).show()
                    return@setItems
                }
                containerStore.updateContainer(c.id) { cur ->
                    cur.copy(startupCommands = LinuxContainer.sanitizeStartupCommands(cur.startupCommands + p.command))
                }
                bindContainer()
                Toast.makeText(this, R.string.detail_services_cmd_saved, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showEditStartupCmdDialog(editIndex: Int, initialValue: String) {
        val c = containerStore.getContainer(containerId) ?: return
        val d = resources.displayMetrics.density
        val pad = (16f * d).toInt()
        val et = EditText(this).apply {
            hint = getString(R.string.detail_services_cmd_hint)
            setText(initialValue)
            setSelection(text.length)
            typeface = Typeface.MONOSPACE
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(et)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(
                if (editIndex < 0) getString(R.string.detail_services_cmd_add)
                else getString(R.string.detail_services_cmd_edit_title)
            )
            .setView(wrap)
            .setPositiveButton(R.string.action_save) { _, _ ->
                val cleaned = LinuxContainer.sanitizeStartupCommand(et.text.toString())
                if (cleaned.isEmpty()) return@setPositiveButton
                if (editIndex < 0 && c.startupCommands.size >= LinuxContainer.MAX_STARTUP_COMMANDS &&
                    cleaned !in c.startupCommands
                ) {
                    Toast.makeText(
                        this,
                        getString(R.string.detail_services_cmd_limit, LinuxContainer.MAX_STARTUP_COMMANDS),
                        Toast.LENGTH_LONG
                    ).show()
                    return@setPositiveButton
                }
                containerStore.updateContainer(c.id) { cur ->
                    val next = cur.startupCommands.toMutableList()
                    if (editIndex in next.indices) {
                        next[editIndex] = cleaned
                    } else {
                        next.add(cleaned)
                    }
                    cur.copy(startupCommands = LinuxContainer.sanitizeStartupCommands(next))
                }
                bindContainer()
                Toast.makeText(this, R.string.detail_services_cmd_saved, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun exportAndPreviewLogs() {
        val c = container ?: return
        val rootfs = containerStore.rootfsDir(c.id)
        rowDetailLogs.isEnabled = false
        executor.execute {
            val result = DiagnosticsExporter.exportBundle(applicationContext, rootfs, "")
            val previewText = result.getOrNull()?.let { runCatching { it.readText(Charsets.UTF_8) }.getOrNull() }
            runOnUiThread {
                rowDetailLogs.isEnabled = true
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { file ->
                    val dp16 = (16f * resources.displayMetrics.density).toInt()
                    val text = previewText.orEmpty().ifBlank { "日志为空" }
                    val tv = TextView(this).apply {
                        this.text = text.take(40_000)
                        textSize = 11f
                        typeface = Typeface.MONOSPACE
                        setTextColor(ContextCompat.getColor(this@ContainerDetailActivity, R.color.text_primary))
                        setTextIsSelectable(true)
                        setPadding(dp16, dp16, dp16, dp16)
                    }
                    MaterialAlertDialogBuilder(this)
                        .setTitle("${c.name} · 诊断日志")
                        .setView(ScrollView(this).apply { addView(tv) })
                        .setPositiveButton("分享") { _, _ -> DiagnosticsExporter.shareBundle(this, file) }
                        .setNeutralButton("复制") { _, _ ->
                            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("PocketLX Diagnostics", text))
                            Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("关闭", null)
                        .show()
                }.onFailure { err ->
                    Toast.makeText(this, "导出失败：${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showAudioDialog() {
        val c = container ?: return
        val items = arrayOf(
            getString(R.string.detail_audio_toggle_playback),
            getString(R.string.detail_audio_toggle_mic),
            getString(R.string.detail_audio_toggle_camera)
        )
        val checked = booleanArrayOf(c.audioEnabled, c.microphoneEnabled, c.cameraEnabled)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.detail_row_audio)
            .setMultiChoiceItems(items, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton(R.string.action_save) { _, _ ->
                val wantPlayback = checked[0]
                val wantMic = checked[1]
                val wantCam = checked[2]
                val needMicPerm = wantMic && ContextCompat.checkSelfPermission(
                    this, Manifest.permission.RECORD_AUDIO
                ) != PackageManager.PERMISSION_GRANTED
                val needCamPerm = wantCam && ContextCompat.checkSelfPermission(
                    this, Manifest.permission.CAMERA
                ) != PackageManager.PERMISSION_GRANTED

                containerStore.updateContainer(c.id) {
                    it.copy(
                        audioEnabled = wantPlayback,
                        microphoneEnabled = wantMic && !needMicPerm,
                        cameraEnabled = wantCam && !needCamPerm
                    )
                }
                bindContainer()
                val permsToRequest = ArrayList<String>(2)
                if (needMicPerm) permsToRequest.add(Manifest.permission.RECORD_AUDIO)
                if (needCamPerm) permsToRequest.add(Manifest.permission.CAMERA)
                if (permsToRequest.isNotEmpty()) {
                    mediaPermissionsLauncher.launch(permsToRequest.toTypedArray())
                } else if (ContainerRuntimeManager.isDesktopRunning(c.id)) {
                    Toast.makeText(this, R.string.detail_restart_hint, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showShortcutsDialog() {
        val c = container ?: return
        val isZh = PocketLxSettings.isChineseLocale(this)
        val rootfs = containerStore.rootfsDir(c.id)
        executor.execute {
            val entries = if (c.hasDesktop()) DesktopEntryScanner.scan(rootfs, isZh) else emptyList()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val labels = ArrayList<String>(entries.size + 1)
                labels.add(getString(R.string.shortcuts_custom_entry))
                entries.forEach { labels.add(it.name) }
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.shortcuts_picker_title)
                    .setItems(labels.toTypedArray()) { _, which ->
                        if (which == 0) {
                            showCustomShortcutDialog()
                        } else {
                            val app = entries[which - 1]
                            val ok = AppShortcutManager.pinShortcut(
                                context = this,
                                container = c,
                                label = app.name,
                                execCommand = app.execCommand,
                                iconFile = app.iconFile,
                                terminalApp = app.terminal
                            )
                            Toast.makeText(
                                this,
                                if (ok) R.string.shortcuts_pin_sent else R.string.shortcuts_pin_unsupported,
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                    .setNegativeButton(R.string.action_close, null)
                    .show()
            }
        }
    }

    private fun showCustomShortcutDialog() {
        val c = container ?: return
        val d = resources.displayMetrics.density
        val pad = (16f * d).toInt()
        val etLabel = EditText(this).apply { hint = getString(R.string.shortcuts_custom_label_hint) }
        val etCmd = EditText(this).apply { hint = getString(R.string.shortcuts_custom_cmd_hint) }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(etLabel)
            addView(etCmd)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.shortcuts_custom_title)
            .setView(wrap)
            .setPositiveButton(R.string.action_ok) { _, _ ->
                val label = etLabel.text.toString().trim()
                val cmd = etCmd.text.toString().trim()
                if (cmd.isEmpty()) return@setPositiveButton
                val ok = AppShortcutManager.pinShortcut(
                    context = this,
                    container = c,
                    label = label.ifEmpty { cmd.substringBefore(' ') },
                    execCommand = cmd,
                    terminalApp = !c.hasDesktop()
                )
                Toast.makeText(
                    this,
                    if (ok) R.string.shortcuts_pin_sent else R.string.shortcuts_pin_unsupported,
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showStorageDialog() {
        val c = container ?: return
        val actions = arrayOf(
            getString(R.string.detail_storage_action_browse),
            getString(R.string.detail_storage_action_all_files),
            getString(R.string.detail_storage_action_toggle_mount),
            getString(R.string.detail_storage_action_custom_mounts),
            getString(R.string.detail_storage_action_export),
            getString(R.string.detail_storage_action_path)
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.detail_row_storage)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> openContainerInFilesApp(c)
                    1 -> requestAllFilesAccess()
                    2 -> {
                        val next = !c.sharedStorageEnabled
                        containerStore.updateContainer(c.id) { it.copy(sharedStorageEnabled = next) }
                        bindContainer()
                        Toast.makeText(
                            this,
                            if (next) R.string.detail_storage_mount_enabled else R.string.detail_storage_mount_disabled,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    3 -> showCustomMountsDialog()
                    4 -> launchExportPicker(c)
                    5 -> showIsolatedPathDialog(c)
                }
            }
            .setNegativeButton(R.string.action_close, null)
            .show()
    }

    private fun showCustomMountsDialog() {
        val c = containerStore.getContainer(containerId) ?: return
        val items = ArrayList<String>(c.customMounts.size + 1)
        items.add(getString(R.string.mounts_add_entry))
        if (c.customMounts.isEmpty()) {
            Toast.makeText(this, R.string.mounts_empty_hint, Toast.LENGTH_SHORT).show()
        } else {
            for (m in c.customMounts) {
                items.add("${m.hostPath} → ${m.guestPath}")
            }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.mounts_dialog_title)
            .setItems(items.toTypedArray()) { _, which ->
                if (which == 0) {
                    val choices = arrayOf(
                        getString(R.string.mounts_pick_folder),
                        getString(R.string.mounts_manual_path)
                    )
                    MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.mounts_add_entry)
                        .setItems(choices) { _, mode ->
                            if (mode == 0) {
                                runCatching { pickMountFolderLauncher.launch(null) }
                                    .onFailure { showAddMountFormDialog("") }
                            } else {
                                showAddMountFormDialog("/storage/emulated/0/Documents/")
                            }
                        }
                        .setNegativeButton(R.string.action_cancel, null)
                        .show()
                } else {
                    val target = c.customMounts.getOrNull(which - 1) ?: return@setItems
                    MaterialAlertDialogBuilder(this)
                        .setTitle(target.guestPath)
                        .setMessage("${target.hostPath} → ${target.guestPath}")
                        .setPositiveButton(R.string.action_delete) { _, _ ->
                            containerStore.updateContainer(c.id) { cur ->
                                cur.copy(customMounts = cur.customMounts.filterNot { it == target })
                            }
                            bindContainer()
                            Toast.makeText(this, R.string.mounts_removed, Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton(R.string.action_cancel, null)
                        .show()
                }
            }
            .setNegativeButton(R.string.action_close, null)
            .show()
    }

    private fun showAddMountFormDialog(prefillHost: String) {
        val c = containerStore.getContainer(containerId) ?: return
        val d = resources.displayMetrics.density
        val pad = (16f * d).toInt()
        val folderName = prefillHost.trimEnd('/').substringAfterLast('/')
            .lowercase()
            .replace(Regex("""[^a-z0-9._-]+"""), "-")
            .trim('-')
            .ifEmpty { "work" }
        val etHost = EditText(this).apply {
            hint = getString(R.string.mounts_host_path_hint)
            setText(prefillHost)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val etGuest = EditText(this).apply {
            hint = getString(R.string.mounts_guest_path_hint)
            setText("/mnt/$folderName")
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(etHost)
            addView(etGuest)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.mounts_add_entry)
            .setView(wrap)
            .setPositiveButton(R.string.action_save) { _, _ ->
                val host = etHost.text.toString().trim().trimEnd('/')
                val rawGuest = etGuest.text.toString().trim()
                if (host.isEmpty() || !host.startsWith("/")) {
                    Toast.makeText(this, R.string.mounts_invalid_host, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                if (!LinuxContainer.isValidCustomGuestPath(rawGuest)) {
                    Toast.makeText(this, R.string.mounts_invalid_guest, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val normGuest = LinuxContainer.normalizeGuestMountPath(rawGuest)
                val alreadyExists = c.customMounts.any { it.guestPath == normGuest }
                if (!alreadyExists && c.customMounts.size >= LinuxContainer.MAX_CUSTOM_MOUNTS) {
                    Toast.makeText(
                        this,
                        getString(R.string.mounts_limit_reached, LinuxContainer.MAX_CUSTOM_MOUNTS),
                        Toast.LENGTH_LONG
                    ).show()
                    return@setPositiveButton
                }
                val spec = CustomMountSpec(hostPath = host, guestPath = normGuest)
                containerStore.updateContainer(c.id) { cur ->
                    val filtered = cur.customMounts.filterNot { it.guestPath == normGuest }
                    cur.copy(customMounts = filtered + spec)
                }
                SharedStorageHelper.ensureCustomMountPoints(containerStore.rootfsDir(c.id), listOf(spec))
                bindContainer()
                val toastRes = if (host.startsWith("/storage/emulated/0") &&
                    !SharedStorageHelper.hasAllFilesAccess(this)
                ) {
                    R.string.mounts_need_permission_hint
                } else {
                    R.string.mounts_saved
                }
                Toast.makeText(this, toastRes, Toast.LENGTH_LONG).show()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun openContainerInFilesApp(c: LinuxContainer) {
        val authority = ContainerDocumentsProvider.authority(packageName)
        val rootUri = DocumentsContract.buildRootUri(authority, c.id)
        val viewIntent = Intent(Intent.ACTION_VIEW, rootUri).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        val ok = runCatching { startActivity(viewIntent) }.isSuccess
        if (!ok) {
            val browseIntent = Intent("android.intent.action.VIEW").apply {
                setDataAndType(
                    DocumentsContract.buildTreeDocumentUri(
                        authority, ContainerDocumentsProvider.encodeDocumentId(c.id, "")
                    ),
                    DocumentsContract.Document.MIME_TYPE_DIR
                )
            }
            if (!runCatching { startActivity(browseIntent) }.isSuccess) {
                Toast.makeText(this, R.string.detail_storage_no_files_app, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun requestAllFilesAccess() {
        val ok = runCatching {
            startActivity(SharedStorageHelper.createAllFilesAccessIntent(this))
        }.isSuccess
        if (!ok) {
            runCatching { startActivity(SharedStorageHelper.createAllFilesFallbackIntent()) }
        }
    }

    private fun launchExportPicker(c: LinuxContainer) {
        val slug = c.name.replace(Regex("""[^a-zA-Z0-9._-]+"""), "_").trim('_').ifEmpty { c.id }
        exportDocumentLauncher.launch("pocketlx-$slug.tar.gz")
    }

    private fun startContainerExport(uri: android.net.Uri) {
        val c = container ?: return
        val rootfs = containerStore.rootfsDir(c.id)
        val cancelFlag = AtomicBoolean(false)
        val d = resources.displayMetrics.density
        val pad = (20f * d).toInt()
        val progress = WavyLinearProgressView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (24f * d).toInt()
            )
            strokeWidthPx = 5.5f * d
            amplitudePx = 3.5f * d
            isIndeterminate = true
        }
        val tvStats = TextView(this).apply {
            text = getString(R.string.detail_export_progress)
            textSize = 13f
            gravity = Gravity.START
            setTextColor(ContextCompat.getColor(this@ContainerDetailActivity, R.color.text_secondary))
            setPadding(0, (12f * d).toInt(), 0, 0)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
            addView(progress)
            addView(tvStats)
        }
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.detail_storage_action_export)
            .setView(box)
            .setCancelable(false)
            .setNegativeButton(R.string.action_cancel) { d0, _ ->
                cancelFlag.set(true)
                d0.dismiss()
            }
            .show()

        executor.execute {
            val res = runCatching {
                val out = contentResolver.openOutputStream(uri)
                    ?: throw IllegalStateException("Cannot open destination URI")
                out.use { stream ->
                    ContainerExporter.exportToTarGz(
                        rootfsDir = rootfs,
                        outStream = stream,
                        isCancelled = { cancelFlag.get() }
                    ) { p ->
                        runOnUiThread {
                            if (isFinishing || isDestroyed || !dlg.isShowing) return@runOnUiThread
                            val speed = if (p.bytesPerSecond > 0L) " · ${ReadinessChecker.formatBytes(p.bytesPerSecond)}/s" else ""
                            tvStats.text = "${p.stage} · ${ReadinessChecker.formatBytes(p.bytesProcessed)}$speed"
                        }
                    }
                }
            }
            runOnUiThread {
                if (dlg.isShowing) dlg.dismiss()
                if (isFinishing || isDestroyed) return@runOnUiThread
                res.onSuccess { bytes ->
                    Toast.makeText(
                        this,
                        getString(R.string.detail_export_done, ReadinessChecker.formatBytes(bytes)),
                        Toast.LENGTH_LONG
                    ).show()
                }.onFailure { err ->
                    if (err !is InterruptedIOException) {
                        Toast.makeText(
                            this,
                            getString(R.string.detail_export_failed, err.message ?: "error"),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private fun showIsolatedPathDialog(c: LinuxContainer) {
        val rootfs = containerStore.rootfsDir(c.id)
        val sizeStr = if (cachedSizeBytes >= 0L) ReadinessChecker.formatBytes(cachedSizeBytes) else getString(R.string.detail_calculating)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.detail_storage_action_path)
            .setMessage(getString(R.string.detail_storage_msg, rootfs.absolutePath, sizeStr))
            .setPositiveButton(R.string.action_close, null)
            .setNeutralButton(R.string.detail_clean_tmp_log) { _, _ ->
                executor.execute {
                    val tmpLog = File(rootfs, "tmp/pocketlx_session.log")
                    if (tmpLog.exists()) runCatching { tmpLog.writeText("", Charsets.UTF_8) }
                    runOnUiThread {
                        Toast.makeText(this, R.string.detail_clean_tmp_done, Toast.LENGTH_SHORT).show()
                        loadStorageSizeAsync()
                    }
                }
            }
            .setNegativeButton(R.string.detail_menu_delete) { _, _ -> confirmDeleteContainer() }
            .show()
    }

    private fun showMoreMenu() {
        val popup = PopupMenu(this, btnDetailMore)
        popup.menu.add(0, 1, 0, getString(R.string.detail_menu_rename))
        popup.menu.add(0, 2, 1, getString(R.string.detail_menu_clone))
        popup.menu.add(0, 4, 2, getString(R.string.detail_menu_export))
        popup.menu.add(0, 3, 3, getString(R.string.detail_menu_delete))
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> showRenameDialog()
                2 -> {
                    val intent = Intent(this, CreateContainerActivity::class.java).apply {
                        putExtra(CreateContainerActivity.EXTRA_CLONE_SOURCE_ID, containerId)
                    }
                    startActivity(intent)
                }
                4 -> container?.let { launchExportPicker(it) }
                3 -> confirmDeleteContainer()
            }
            true
        }
        popup.show()
    }

    private fun showRenameDialog() {
        val c = container ?: return
        val dp16 = (16f * resources.displayMetrics.density).toInt()
        val input = EditText(this).apply {
            setText(c.name)
            inputType = InputType.TYPE_CLASS_TEXT
            setSelection(c.name.length)
            setPadding(dp16, dp16, dp16, dp16)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.detail_rename_title)
            .setView(input)
            .setPositiveButton(R.string.action_save) { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isNotEmpty()) {
                    containerStore.updateContainer(c.id) { it.copy(name = newName) }
                    bindContainer()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun confirmDeleteContainer() {
        val c = container ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.detail_delete_title, c.name))
            .setMessage(R.string.detail_delete_msg)
            .setPositiveButton(R.string.action_delete) { _, _ ->
                if (ContainerRuntimeManager.isDesktopRunning(c.id)) {
                    ContainerRuntimeManager.requestStopDesktop()
                }
                executor.execute {
                    if (c.engine == ContainerEngine.ROOT_PID1 && PocketLxSettings.isRootAccessGranted(this)) {
                        RootEngineManager.stopPid1Container(
                            containerStore.rootfsDir(c.id),
                            rootfsManager.rootHelperFile.absolutePath
                        )
                    }
                    containerStore.deleteContainer(c.id)
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            Toast.makeText(this, "已删除容器「${c.name}」", Toast.LENGTH_SHORT).show()
                            finish()
                        }
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        bindContainer()
    }

    override fun onDestroy() {
        ContainerRuntimeManager.removeListener(runtimeListener)
        executor.shutdownNow()
        super.onDestroy()
    }
}
