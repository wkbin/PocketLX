package io.github.wkbin.pocketlx.devserver

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import io.github.wkbin.pocketlx.ui.AdaptiveLayout
import io.github.wkbin.pocketlx.PocketLxSession
import io.github.wkbin.pocketlx.R
import io.github.wkbin.pocketlx.RootfsManager
import io.github.wkbin.pocketlx.container.ContainerProcessMonitor
import io.github.wkbin.pocketlx.container.ContainerRuntimeManager
import io.github.wkbin.pocketlx.container.ContainerStore
import io.github.wkbin.pocketlx.container.HeadlessServiceManager
import io.github.wkbin.pocketlx.container.LinuxContainer
import io.github.wkbin.pocketlx.network.ContainerNetworkConfigHelper
import io.github.wkbin.pocketlx.root.RootEngineManager
import io.github.wkbin.pocketlx.settings.PocketLxSettings
import io.github.wkbin.pocketlx.storage.SharedStorageHelper
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class DevServerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CONTAINER_ID = "extra_container_id"
        private const val PREFS_NAME = "pocketlx_dev_server"
        private const val POLL_INTERVAL_MS = 3000L
    }

    private lateinit var prefs: SharedPreferences
    private lateinit var containerStore: ContainerStore
    private lateinit var rootfsManager: RootfsManager
    private lateinit var containerId: String
    private lateinit var container: LinuxContainer
    private lateinit var rootfsDir: File

    private val worker = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scanInFlight = AtomicBoolean(false)
    private var pollingActive = false
    private var activeCommandSession: PocketLxSession? = null
    private var activeDialog: AlertDialog? = null

    private var currentNetInfo = NetworkAddressInfo(null, emptyList(), "lo · 127.0.0.1")
    private var currentPorts: List<ListeningPortInfo> = emptyList()
    private var sshPortOpen = false
    private var codePortOpen = false

    private lateinit var devServerRoot: LinearLayout
    private lateinit var devServerTopBar: LinearLayout
    private lateinit var devServerContent: LinearLayout
    private lateinit var devServerColumnsContainer: LinearLayout
    private lateinit var devServerColLeft: LinearLayout
    private lateinit var devServerColRight: LinearLayout
    private lateinit var cardDevCodeServer: MaterialCardView
    private lateinit var tvDevSubtitle: TextView
    private lateinit var tvDevLanIp: TextView
    private lateinit var tvDevLanSummary: TextView
    private lateinit var tvDevKeepAliveBadge: TextView
    private lateinit var btnDevCopyIp: MaterialButton
    private lateinit var btnDevLogs: MaterialButton

    private lateinit var tvDevSshBadge: TextView
    private lateinit var tvDevSshCmd: TextView
    private lateinit var tvDevSshHint: TextView
    private lateinit var btnDevSshToggle: MaterialButton
    private lateinit var btnDevSshCopy: MaterialButton
    private lateinit var btnDevSshPort: MaterialButton
    private lateinit var btnDevSshPassword: MaterialButton
    private lateinit var btnDevSshPubKey: MaterialButton

    private lateinit var tvDevCodeBadge: TextView
    private lateinit var tvDevCodeUrl: TextView
    private lateinit var tvDevCodeHint: TextView
    private lateinit var btnDevCodeToggle: MaterialButton
    private lateinit var btnDevCodeCopy: MaterialButton
    private lateinit var btnDevCodeOpen: MaterialButton
    private lateinit var btnDevCodeConfig: MaterialButton

    private lateinit var tvDevPortsCount: TextView
    private lateinit var btnDevAddPort: MaterialButton
    private lateinit var layoutDevPortsList: LinearLayout
    private lateinit var tvDevPortsEmpty: TextView

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!pollingActive || isFinishing || isDestroyed) return
            refreshLiveStateAsync()
            mainHandler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    private val runtimeListener: () -> Unit = {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                reloadContainer()
                renderStaticState()
                refreshLiveStateAsync()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_dev_server)

        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        containerStore = ContainerStore(this)
        rootfsManager = RootfsManager(this)

        containerId = intent.getStringExtra(EXTRA_CONTAINER_ID).orEmpty()
        val resolved = containerStore.getContainer(containerId)
        if (resolved == null) {
            Toast.makeText(this, R.string.shell_no_container, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        container = resolved
        rootfsDir = containerStore.rootfsDir(container.id)

        bindViews()
        applyEdgeToEdgeInsets()
        applyAdaptiveLayout()
        setupListeners()
        ContainerRuntimeManager.addListener(runtimeListener)
        renderStaticState()
    }

    override fun onResume() {
        super.onResume()
        reloadContainer()
        renderStaticState()
        pollingActive = true
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.post(pollRunnable)
    }

    override fun onPause() {
        pollingActive = false
        mainHandler.removeCallbacks(pollRunnable)
        super.onPause()
    }

    override fun onDestroy() {
        pollingActive = false
        mainHandler.removeCallbacks(pollRunnable)
        ContainerRuntimeManager.removeListener(runtimeListener)
        activeCommandSession?.stop()
        activeCommandSession = null
        activeDialog?.dismiss()
        activeDialog = null
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun bindViews() {
        devServerRoot = findViewById(R.id.devServerRoot)
        devServerTopBar = findViewById(R.id.devServerTopBar)
        devServerContent = findViewById(R.id.devServerContent)
        devServerColumnsContainer = findViewById(R.id.devServerColumnsContainer)
        devServerColLeft = findViewById(R.id.devServerColLeft)
        devServerColRight = findViewById(R.id.devServerColRight)
        cardDevCodeServer = findViewById(R.id.cardDevCodeServer)
        tvDevSubtitle = findViewById(R.id.tvDevSubtitle)
        tvDevLanIp = findViewById(R.id.tvDevLanIp)
        tvDevLanSummary = findViewById(R.id.tvDevLanSummary)
        tvDevKeepAliveBadge = findViewById(R.id.tvDevKeepAliveBadge)
        btnDevCopyIp = findViewById(R.id.btnDevCopyIp)
        btnDevLogs = findViewById(R.id.btnDevLogs)

        tvDevSshBadge = findViewById(R.id.tvDevSshBadge)
        tvDevSshCmd = findViewById(R.id.tvDevSshCmd)
        tvDevSshHint = findViewById(R.id.tvDevSshHint)
        btnDevSshToggle = findViewById(R.id.btnDevSshToggle)
        btnDevSshCopy = findViewById(R.id.btnDevSshCopy)
        btnDevSshPort = findViewById(R.id.btnDevSshPort)
        btnDevSshPassword = findViewById(R.id.btnDevSshPassword)
        btnDevSshPubKey = findViewById(R.id.btnDevSshPubKey)

        tvDevCodeBadge = findViewById(R.id.tvDevCodeBadge)
        tvDevCodeUrl = findViewById(R.id.tvDevCodeUrl)
        tvDevCodeHint = findViewById(R.id.tvDevCodeHint)
        btnDevCodeToggle = findViewById(R.id.btnDevCodeToggle)
        btnDevCodeCopy = findViewById(R.id.btnDevCodeCopy)
        btnDevCodeOpen = findViewById(R.id.btnDevCodeOpen)
        btnDevCodeConfig = findViewById(R.id.btnDevCodeConfig)

        tvDevPortsCount = findViewById(R.id.tvDevPortsCount)
        btnDevAddPort = findViewById(R.id.btnDevAddPort)
        layoutDevPortsList = findViewById(R.id.layoutDevPortsList)
        tvDevPortsEmpty = findViewById(R.id.tvDevPortsEmpty)
    }

    private fun applyEdgeToEdgeInsets() {
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, devServerRoot).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }
        val baseTop = devServerTopBar.paddingTop
        val baseBottom = devServerContent.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(devServerRoot) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, 0, bars.right, 0)
            devServerTopBar.setPadding(
                devServerTopBar.paddingLeft,
                baseTop + bars.top,
                devServerTopBar.paddingRight,
                devServerTopBar.paddingBottom
            )
            devServerContent.setPadding(
                devServerContent.paddingLeft,
                devServerContent.paddingTop,
                devServerContent.paddingRight,
                baseBottom + bars.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(devServerRoot)
    }

    private fun applyAdaptiveLayout(config: Configuration = resources.configuration) {
        val mode = AdaptiveLayout.classify(config)
        val twoCol = mode.isExpanded
        AdaptiveLayout.applyTwoColumnLayout(
            container = devServerColumnsContainer,
            leftCol = devServerColLeft,
            rightCol = devServerColRight,
            isTwoColumn = twoCol,
            leftWeight = 1f,
            rightWeight = 1f,
            columnGapDp = 16
        )
        (cardDevCodeServer.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.topMargin = AdaptiveLayout.dpToPx(cardDevCodeServer, if (twoCol) 18 else 14)
            cardDevCodeServer.layoutParams = lp
        }
        val maxWidthDp = if (twoCol) 1160 else 680
        AdaptiveLayout.applyCenteredHorizontalPadding(
            view = devServerTopBar,
            config = config,
            mode = mode,
            phonePaddingDp = 16,
            tabletMaxWidthDp = maxWidthDp,
            tabletMinPaddingDp = 24
        )
        AdaptiveLayout.applyCenteredHorizontalPadding(
            view = devServerContent,
            config = config,
            mode = mode,
            phonePaddingDp = 20,
            tabletMaxWidthDp = maxWidthDp,
            tabletMinPaddingDp = 28
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyAdaptiveLayout(newConfig)
        ViewCompat.requestApplyInsets(devServerRoot)
    }

    private fun setupListeners() {
        findViewById<ImageButton>(R.id.btnDevBack).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.btnDevRefresh).setOnClickListener {
            reloadContainer()
            renderStaticState()
            refreshLiveStateAsync()
        }
        btnDevCopyIp.setOnClickListener {
            val ip = currentNetInfo.primaryLanIp ?: "127.0.0.1"
            copyText("PocketLX LAN IP", ip, getString(R.string.devserver_copied, ip))
        }
        btnDevLogs.setOnClickListener { showServiceLogsDialog() }

        btnDevSshToggle.setOnClickListener { onSshToggleClicked() }
        btnDevSshCopy.setOnClickListener {
            val cmd = DevServerHelper.buildSshConnectCommand(currentNetInfo.primaryLanIp, getSshPort())
            copyText("PocketLX SSH", cmd, getString(R.string.devserver_copied, cmd))
        }
        btnDevSshPort.setOnClickListener { showSshPortDialog() }
        btnDevSshPassword.setOnClickListener { showSshPasswordDialog() }
        btnDevSshPubKey.setOnClickListener { showSshPubKeyDialog() }

        btnDevCodeToggle.setOnClickListener { onCodeServerToggleClicked() }
        btnDevCodeCopy.setOnClickListener {
            val url = DevServerHelper.buildHttpUrl(currentNetInfo.primaryLanIp, getCodePort())
            copyText("code-server URL", url, getString(R.string.devserver_copied, url))
        }
        btnDevCodeOpen.setOnClickListener {
            val url = DevServerHelper.buildHttpUrl(currentNetInfo.primaryLanIp, getCodePort())
            openUrlInBrowser(url)
        }
        btnDevCodeConfig.setOnClickListener { showCodeServerConfigDialog() }

        btnDevAddPort.setOnClickListener { showAddProbePortDialog() }
    }

    private fun reloadContainer() {
        containerStore.getContainer(containerId)?.let { container = it }
    }

    private fun getSshPort(): Int {
        val fromCmd = DevServerHelper.extractManagedPort(
            container.startupCommands,
            DevServerHelper.SSH_MARKER,
            -1
        )
        if (fromCmd in 1024..65535) return fromCmd
        return DevServerHelper.sanitizePort(
            prefs.getInt("${containerId}_ssh_port", DevServerHelper.DEFAULT_SSH_PORT),
            DevServerHelper.DEFAULT_SSH_PORT
        )
    }

    private fun saveSshPort(port: Int) {
        prefs.edit().putInt("${containerId}_ssh_port", port).apply()
    }

    private fun getCodePort(): Int {
        val fromCmd = DevServerHelper.extractManagedPort(
            container.startupCommands,
            DevServerHelper.CODE_SERVER_MARKER,
            -1
        )
        if (fromCmd in 1024..65535) return fromCmd
        return DevServerHelper.sanitizePort(
            prefs.getInt("${containerId}_code_port", DevServerHelper.DEFAULT_CODE_SERVER_PORT),
            DevServerHelper.DEFAULT_CODE_SERVER_PORT
        )
    }

    private fun saveCodePort(port: Int) {
        prefs.edit().putInt("${containerId}_code_port", port).apply()
    }

    private fun getCodePassword(): String =
        prefs.getString("${containerId}_code_pwd", "").orEmpty()

    private fun saveCodePassword(pwd: String) {
        prefs.edit().putString("${containerId}_code_pwd", pwd).apply()
    }

    private fun getCustomProbePorts(): Set<Int> {
        val raw = prefs.getStringSet("${containerId}_extra_ports", emptySet()).orEmpty()
        return raw.mapNotNull { it.toIntOrNull() }.filter { it in 1..65535 }.toSet()
    }

    private fun addCustomProbePort(port: Int) {
        val updated = prefs.getStringSet("${containerId}_extra_ports", emptySet()).orEmpty().toMutableSet()
        updated.add(port.toString())
        prefs.edit().putStringSet("${containerId}_extra_ports", updated).apply()
    }

    private fun removeCustomProbePort(port: Int) {
        val updated = prefs.getStringSet("${containerId}_extra_ports", emptySet()).orEmpty().toMutableSet()
        updated.remove(port.toString())
        prefs.edit().putStringSet("${containerId}_extra_ports", updated).apply()
    }

    private fun renderStaticState() {
        tvDevSubtitle.text = "${container.name} · ${container.localizedSubtitle(this)}"

        val ip = currentNetInfo.primaryLanIp ?: "127.0.0.1"
        tvDevLanIp.text = ip
        val extraIps = currentNetInfo.allLanIps.filter { it != ip }
        tvDevLanSummary.text = if (currentNetInfo.primaryLanIp == null) {
            getString(R.string.devserver_lan_ip_none)
        } else if (extraIps.isNotEmpty()) {
            getString(
                R.string.devserver_lan_summary_extra,
                currentNetInfo.interfaceSummary,
                extraIps.joinToString(", ")
            )
        } else {
            currentNetInfo.interfaceSummary
        }

        val headlessRunning = HeadlessServiceManager.isRunning(container.id)
        val desktopRunning = ContainerRuntimeManager.isDesktopRunning(container.id)
        when {
            headlessRunning -> {
                tvDevKeepAliveBadge.text = getString(R.string.devserver_keepalive_active)
                tvDevKeepAliveBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
                tvDevKeepAliveBadge.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.badge_ok_bg))
            }
            desktopRunning -> {
                tvDevKeepAliveBadge.text = getString(R.string.devserver_keepalive_desktop)
                tvDevKeepAliveBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
                tvDevKeepAliveBadge.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.bg_card_tonal))
            }
            else -> {
                tvDevKeepAliveBadge.text = getString(R.string.devserver_keepalive_idle)
                tvDevKeepAliveBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                tvDevKeepAliveBadge.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.badge_neutral_bg))
            }
        }

        // SSH Card
        val sshInstalled = DevServerHelper.isSshInstalled(rootfsDir)
        val sshManaged = DevServerHelper.hasManagedService(container.startupCommands, DevServerHelper.SSH_MARKER)
        val sshPort = getSshPort()
        val sshActive = sshPortOpen || (sshManaged && headlessRunning)
        tvDevSshCmd.text = DevServerHelper.buildSshConnectCommand(currentNetInfo.primaryLanIp, sshPort)
        tvDevSshHint.text = getString(R.string.devserver_ssh_default_pwd_hint)

        when {
            sshActive -> {
                tvDevSshBadge.text = getString(R.string.devserver_status_running_port, sshPort)
                tvDevSshBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
                tvDevSshBadge.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.badge_ok_bg))
                btnDevSshToggle.setText(R.string.devserver_ssh_stop)
                btnDevSshToggle.setIconResource(R.drawable.ic_stop_square)
                btnDevSshToggle.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.m3_secondary_pill))
                btnDevSshToggle.setTextColor(ContextCompat.getColor(this, R.color.m3_on_secondary_pill))
                btnDevSshToggle.iconTint =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.m3_on_secondary_pill))
            }
            sshInstalled -> {
                tvDevSshBadge.text = getString(R.string.devserver_status_stopped)
                tvDevSshBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                tvDevSshBadge.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.badge_neutral_bg))
                btnDevSshToggle.setText(R.string.devserver_ssh_start)
                btnDevSshToggle.setIconResource(R.drawable.ic_play_arrow)
                btnDevSshToggle.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.m3_primary_pill))
                btnDevSshToggle.setTextColor(ContextCompat.getColor(this, R.color.m3_on_primary_pill))
                btnDevSshToggle.iconTint =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.m3_on_primary_pill))
            }
            else -> {
                tvDevSshBadge.text = getString(R.string.devserver_status_not_installed)
                tvDevSshBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
                tvDevSshBadge.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.badge_warn_bg))
                btnDevSshToggle.setText(R.string.devserver_ssh_install_start)
                btnDevSshToggle.setIconResource(R.drawable.ic_download)
                btnDevSshToggle.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.m3_primary_pill))
                btnDevSshToggle.setTextColor(ContextCompat.getColor(this, R.color.m3_on_primary_pill))
                btnDevSshToggle.iconTint =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.m3_on_primary_pill))
            }
        }
        btnDevSshPassword.isEnabled = sshInstalled
        btnDevSshPubKey.isEnabled = sshInstalled

        // code-server Card
        val csSupported = DevServerHelper.supportsCodeServer(container.distro)
        val csInstalled = DevServerHelper.isCodeServerInstalled(rootfsDir)
        val csManaged = DevServerHelper.hasManagedService(container.startupCommands, DevServerHelper.CODE_SERVER_MARKER)
        val csPort = getCodePort()
        val csPwd = getCodePassword()
        val csActive = codePortOpen || (csManaged && headlessRunning)
        tvDevCodeUrl.text = DevServerHelper.buildHttpUrl(currentNetInfo.primaryLanIp, csPort)
        tvDevCodeHint.text = when {
            !csSupported -> getString(R.string.devserver_code_alpine_unsupported)
            csPwd.isNotBlank() -> getString(R.string.devserver_code_auth_pwd)
            else -> getString(R.string.devserver_code_auth_none)
        }
        btnDevCodeToggle.isEnabled = csSupported

        when {
            !csSupported -> {
                tvDevCodeBadge.text = getString(R.string.devserver_status_unsupported)
                tvDevCodeBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                tvDevCodeBadge.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.badge_neutral_bg))
                btnDevCodeToggle.setText(R.string.devserver_code_start)
                btnDevCodeToggle.setIconResource(R.drawable.ic_play_arrow)
            }
            csActive -> {
                tvDevCodeBadge.text = getString(R.string.devserver_status_running_port, csPort)
                tvDevCodeBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
                tvDevCodeBadge.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.badge_ok_bg))
                btnDevCodeToggle.setText(R.string.devserver_stop_short)
                btnDevCodeToggle.setIconResource(R.drawable.ic_stop_square)
                btnDevCodeToggle.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.m3_secondary_pill))
                btnDevCodeToggle.setTextColor(ContextCompat.getColor(this, R.color.m3_on_secondary_pill))
                btnDevCodeToggle.iconTint =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.m3_on_secondary_pill))
            }
            csInstalled -> {
                tvDevCodeBadge.text = getString(R.string.devserver_status_stopped)
                tvDevCodeBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                tvDevCodeBadge.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.badge_neutral_bg))
                btnDevCodeToggle.setText(R.string.devserver_code_start)
                btnDevCodeToggle.setIconResource(R.drawable.ic_play_arrow)
                btnDevCodeToggle.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.m3_primary_pill))
                btnDevCodeToggle.setTextColor(ContextCompat.getColor(this, R.color.m3_on_primary_pill))
                btnDevCodeToggle.iconTint =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.m3_on_primary_pill))
            }
            else -> {
                tvDevCodeBadge.text = getString(R.string.devserver_status_not_installed)
                tvDevCodeBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
                tvDevCodeBadge.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.badge_warn_bg))
                btnDevCodeToggle.setText(R.string.devserver_code_install_start)
                btnDevCodeToggle.setIconResource(R.drawable.ic_download)
                btnDevCodeToggle.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.m3_primary_pill))
                btnDevCodeToggle.setTextColor(ContextCompat.getColor(this, R.color.m3_on_primary_pill))
                btnDevCodeToggle.iconTint =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.m3_on_primary_pill))
            }
        }
    }

    private fun refreshLiveStateAsync() {
        if (!scanInFlight.compareAndSet(false, true)) return
        val sshPort = getSshPort()
        val codePort = getCodePort()
        val extraPorts = getCustomProbePorts() + DevServerHelper.extractPortsFromCommands(container.startupCommands)
        val useRoot = container.engine.isRootBased() && PocketLxSettings.isRootAccessGranted(this)

        worker.execute {
            try {
                val netInfo = DevServerHelper.detectLanAddresses()
                val snapshot = runCatching {
                    ContainerProcessMonitor.scanContainer(
                        rootfsDir = rootfsDir,
                        prevCpuTicks = emptyMap(),
                        elapsedSec = 0.0,
                        gpuSummary = "",
                        useRoot = useRoot
                    )
                }.getOrNull()
                val ports = DevServerHelper.probeListeningPorts(
                    extraPorts = extraPorts,
                    processes = snapshot?.processes.orEmpty(),
                    sshPort = sshPort,
                    codeServerPort = codePort
                )
                val openSet = ports.map { it.port }.toSet()
                val sshOpen = sshPort in openSet
                val csOpen = codePort in openSet

                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    currentNetInfo = netInfo
                    currentPorts = ports
                    sshPortOpen = sshOpen
                    codePortOpen = csOpen
                    renderStaticState()
                    renderPortsList(ports)
                }
            } finally {
                scanInFlight.set(false)
            }
        }
    }

    private fun renderPortsList(ports: List<ListeningPortInfo>) {
        layoutDevPortsList.removeAllViews()
        if (ports.isEmpty()) {
            tvDevPortsCount.text = getString(R.string.devserver_ports_count_zero)
            tvDevPortsEmpty.visibility = View.VISIBLE
            return
        }
        tvDevPortsCount.text = getString(R.string.devserver_ports_count, ports.size)
        tvDevPortsEmpty.visibility = View.GONE

        val d = resources.displayMetrics.density
        val gapPx = (3f * d).toInt().coerceAtLeast(1)
        val customPorts = getCustomProbePorts()
        val ip = currentNetInfo.primaryLanIp ?: "127.0.0.1"

        ports.forEachIndexed { idx, info ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((14f * d).toInt(), (11f * d).toInt(), (10f * d).toInt(), (11f * d).toInt())
                setBackgroundResource(
                    when {
                        ports.size == 1 -> R.drawable.bg_m3_group_single
                        idx == 0 -> R.drawable.bg_m3_group_top
                        idx == ports.lastIndex -> R.drawable.bg_m3_group_bottom
                        else -> R.drawable.bg_m3_group_mid
                    }
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx > 0) topMargin = gapPx
                }
            }

            val badge = TextView(this).apply {
                text = ":${info.port}"
                textSize = 12f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(ContextCompat.getColor(this@DevServerActivity, R.color.accent_green))
                setBackgroundResource(R.drawable.bg_floating_pill)
                backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(this@DevServerActivity, R.color.badge_ok_bg)
                )
                setPadding((9f * d).toInt(), (4f * d).toInt(), (9f * d).toInt(), (4f * d).toInt())
            }

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = (10f * d).toInt()
                }
            }
            val labelText = if (!info.processName.isNullOrBlank()) {
                "${info.label} · ${info.processName}"
            } else {
                info.label
            }
            textCol.addView(TextView(this).apply {
                text = labelText
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(ContextCompat.getColor(this@DevServerActivity, R.color.text_primary))
            })
            val targetAddr = if (info.isHttp) "http://$ip:${info.port}" else "$ip:${info.port}"
            textCol.addView(TextView(this).apply {
                text = targetAddr
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setTextColor(ContextCompat.getColor(this@DevServerActivity, R.color.text_secondary))
            })

            val copyBtn = MaterialButton(
                this,
                null,
                com.google.android.material.R.attr.borderlessButtonStyle
            ).apply {
                text = getString(R.string.devserver_copy_short)
                textSize = 12f
                isAllCaps = false
                insetTop = 0
                insetBottom = 0
                minWidth = 0
                minimumWidth = 0
                setPadding((10f * d).toInt(), 0, (10f * d).toInt(), 0)
                setTextColor(ContextCompat.getColor(this@DevServerActivity, R.color.accent_cyan))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    (34f * d).toInt()
                )
                setOnClickListener {
                    copyText("Port ${info.port}", targetAddr, getString(R.string.devserver_copied, targetAddr))
                }
            }

            row.addView(badge)
            row.addView(textCol)
            row.addView(copyBtn)

            if (info.isHttp) {
                val openBtn = MaterialButton(
                    this,
                    null,
                    com.google.android.material.R.attr.borderlessButtonStyle
                ).apply {
                    text = getString(R.string.devserver_open)
                    textSize = 12f
                    isAllCaps = false
                    insetTop = 0
                    insetBottom = 0
                    minWidth = 0
                    minimumWidth = 0
                    setPadding((8f * d).toInt(), 0, (10f * d).toInt(), 0)
                    setTextColor(ContextCompat.getColor(this@DevServerActivity, R.color.m3_primary_pill))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        (34f * d).toInt()
                    )
                    setOnClickListener { openUrlInBrowser(targetAddr) }
                }
                row.addView(openBtn)
            }

            if (info.port in customPorts) {
                row.setOnLongClickListener {
                    MaterialAlertDialogBuilder(this)
                        .setTitle(":${info.port}")
                        .setMessage(R.string.devserver_remove_port_confirm)
                        .setPositiveButton(R.string.action_delete) { _, _ ->
                            removeCustomProbePort(info.port)
                            refreshLiveStateAsync()
                        }
                        .setNegativeButton(R.string.action_cancel, null)
                        .show()
                    true
                }
            }
            layoutDevPortsList.addView(row)
        }
    }

    private fun onSshToggleClicked() {
        val sshManaged = DevServerHelper.hasManagedService(container.startupCommands, DevServerHelper.SSH_MARKER)
        val headlessRunning = HeadlessServiceManager.isRunning(container.id)
        if (sshPortOpen || (sshManaged && headlessRunning)) {
            updateManagedServiceAndRestart(DevServerHelper.SSH_MARKER, null) {
                Toast.makeText(this, R.string.devserver_ssh_stopped_toast, Toast.LENGTH_SHORT).show()
            }
            return
        }

        if (!DevServerHelper.isSshInstalled(rootfsDir)) {
            runLiveCommandDialog(
                title = getString(R.string.devserver_ssh_installing_title),
                command = DevServerHelper.buildSshInstallCommand(container.distro)
            ) { code ->
                if (code == 0 && DevServerHelper.isSshInstalled(rootfsDir)) {
                    val cmd = DevServerHelper.buildSshStartCommand(getSshPort())
                    updateManagedServiceAndRestart(DevServerHelper.SSH_MARKER, cmd) {
                        Toast.makeText(this, R.string.devserver_ssh_started_toast, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            return
        }

        val cmd = DevServerHelper.buildSshStartCommand(getSshPort())
        updateManagedServiceAndRestart(DevServerHelper.SSH_MARKER, cmd) {
            Toast.makeText(this, R.string.devserver_ssh_started_toast, Toast.LENGTH_SHORT).show()
        }
    }

    private fun onCodeServerToggleClicked() {
        if (!DevServerHelper.supportsCodeServer(container.distro)) {
            Toast.makeText(this, R.string.devserver_code_alpine_unsupported, Toast.LENGTH_LONG).show()
            return
        }
        val csManaged = DevServerHelper.hasManagedService(container.startupCommands, DevServerHelper.CODE_SERVER_MARKER)
        val headlessRunning = HeadlessServiceManager.isRunning(container.id)
        if (codePortOpen || (csManaged && headlessRunning)) {
            updateManagedServiceAndRestart(DevServerHelper.CODE_SERVER_MARKER, null) {
                Toast.makeText(this, R.string.devserver_code_stopped_toast, Toast.LENGTH_SHORT).show()
            }
            return
        }

        if (!DevServerHelper.isCodeServerInstalled(rootfsDir)) {
            runLiveCommandDialog(
                title = getString(R.string.devserver_code_installing_title),
                command = DevServerHelper.buildCodeServerInstallCommand(container.distro)
            ) { code ->
                if (code == 0 && DevServerHelper.isCodeServerInstalled(rootfsDir)) {
                    val cmd = DevServerHelper.buildCodeServerStartCommand(getCodePort(), getCodePassword())
                    updateManagedServiceAndRestart(DevServerHelper.CODE_SERVER_MARKER, cmd) {
                        Toast.makeText(this, R.string.devserver_code_started_toast, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            return
        }

        val cmd = DevServerHelper.buildCodeServerStartCommand(getCodePort(), getCodePassword())
        updateManagedServiceAndRestart(DevServerHelper.CODE_SERVER_MARKER, cmd) {
            Toast.makeText(this, R.string.devserver_code_started_toast, Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateManagedServiceAndRestart(
        marker: String,
        command: String?,
        onDone: () -> Unit
    ) {
        val updated = containerStore.updateContainer(container.id) { current ->
            val cmds = DevServerHelper.upsertManagedServiceCommand(current.startupCommands, marker, command)
            current.copy(startupCommands = cmds)
        } ?: return
        container = updated
        renderStaticState()

        worker.execute {
            val ok = HeadlessServiceManager.restartHeadless(
                context = applicationContext,
                container = updated,
                rootfsDir = rootfsDir,
                loaderPath = rootfsManager.loaderFile.absolutePath,
                rootHelperPath = rootfsManager.rootHelperFile.absolutePath
            )
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (ok) {
                    onDone()
                } else {
                    Toast.makeText(this, R.string.detail_services_start_failed, Toast.LENGTH_SHORT).show()
                }
                renderStaticState()
                mainHandler.postDelayed({ refreshLiveStateAsync() }, 600L)
            }
        }
    }

    private fun showSshPortDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(getSshPort().toString())
            hint = "1024 - 65535"
        }
        val wrap = paddedInput(input)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.devserver_ssh_port_dialog_title)
            .setView(wrap)
            .setPositiveButton(R.string.action_save) { _, _ ->
                val port = input.text?.toString()?.trim()?.toIntOrNull()
                if (port == null || port !in 1024..65535) {
                    Toast.makeText(this, R.string.devserver_invalid_port, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                saveSshPort(port)
                val isManaged = DevServerHelper.hasManagedService(container.startupCommands, DevServerHelper.SSH_MARKER)
                if (isManaged && HeadlessServiceManager.isRunning(container.id)) {
                    updateManagedServiceAndRestart(
                        DevServerHelper.SSH_MARKER,
                        DevServerHelper.buildSshStartCommand(port)
                    ) {
                        Toast.makeText(this, getString(R.string.devserver_port_updated, port), Toast.LENGTH_SHORT).show()
                    }
                } else {
                    renderStaticState()
                    Toast.makeText(this, getString(R.string.devserver_port_updated, port), Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showSshPasswordDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            hint = getString(R.string.devserver_ssh_pwd_hint)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.devserver_ssh_password_dialog_title)
            .setView(paddedInput(input))
            .setPositiveButton(R.string.action_save) { _, _ ->
                val pwd = input.text?.toString().orEmpty()
                if (pwd.isBlank()) {
                    Toast.makeText(this, R.string.devserver_empty_password, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                runQuickGuestCommand(
                    command = DevServerHelper.buildSetPasswordCommand(pwd),
                    okMsg = getString(R.string.devserver_pwd_updated),
                    errMsg = getString(R.string.devserver_cmd_failed)
                )
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showSshPubKeyDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            maxLines = 6
            hint = "ssh-ed25519 AAAA... user@host"
            typeface = Typeface.MONOSPACE
            textSize = 12f
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.devserver_ssh_pubkey_dialog_title)
            .setView(paddedInput(input))
            .setPositiveButton(R.string.action_save) { _, _ ->
                val raw = input.text?.toString().orEmpty().trim()
                if (raw.isBlank() || (!raw.startsWith("ssh-") && !raw.startsWith("ecdsa-"))) {
                    Toast.makeText(this, R.string.devserver_invalid_pubkey, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                runQuickGuestCommand(
                    command = DevServerHelper.buildAppendAuthorizedKeyCommand(raw),
                    okMsg = getString(R.string.devserver_pubkey_added),
                    errMsg = getString(R.string.devserver_cmd_failed)
                )
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showCodeServerConfigDialog() {
        val d = resources.displayMetrics.density
        val pad = (20f * d).toInt()
        val etPort = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(getCodePort().toString())
            hint = "1024 - 65535"
        }
        val etPwd = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setText(getCodePassword())
            hint = getString(R.string.devserver_code_pwd_hint)
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10f * d).toInt(), pad, 0)
            addView(TextView(context).apply {
                text = getString(R.string.devserver_ssh_port)
                textSize = 12f
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            })
            addView(etPort)
            addView(TextView(context).apply {
                text = getString(R.string.devserver_code_pwd_label)
                textSize = 12f
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                setPadding(0, (12f * d).toInt(), 0, 0)
            })
            addView(etPwd)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.devserver_code_config)
            .setView(body)
            .setPositiveButton(R.string.action_save) { _, _ ->
                val port = etPort.text?.toString()?.trim()?.toIntOrNull()
                if (port == null || port !in 1024..65535) {
                    Toast.makeText(this, R.string.devserver_invalid_port, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val pwd = etPwd.text?.toString().orEmpty()
                saveCodePort(port)
                saveCodePassword(pwd)
                val isManaged = DevServerHelper.hasManagedService(
                    container.startupCommands,
                    DevServerHelper.CODE_SERVER_MARKER
                )
                if (isManaged && HeadlessServiceManager.isRunning(container.id)) {
                    updateManagedServiceAndRestart(
                        DevServerHelper.CODE_SERVER_MARKER,
                        DevServerHelper.buildCodeServerStartCommand(port, pwd)
                    ) {
                        Toast.makeText(this, R.string.devserver_code_config_saved, Toast.LENGTH_SHORT).show()
                    }
                } else {
                    renderStaticState()
                    Toast.makeText(this, R.string.devserver_code_config_saved, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showAddProbePortDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "e.g. 8088"
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.devserver_add_port_dialog_title)
            .setView(paddedInput(input))
            .setPositiveButton(R.string.action_save) { _, _ ->
                val port = input.text?.toString()?.trim()?.toIntOrNull()
                if (port == null || port !in 1..65535) {
                    Toast.makeText(this, R.string.devserver_invalid_port, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                addCustomProbePort(port)
                refreshLiveStateAsync()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showServiceLogsDialog() {
        val d = resources.displayMetrics.density
        val pad = (16f * d).toInt()
        val logText = HeadlessServiceManager.getLiveLog(container.id, rootfsDir)
            .ifBlank { getString(R.string.detail_services_logs_empty) }
        val tv = TextView(this).apply {
            text = logText
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setTextColor(ContextCompat.getColor(context, R.color.shell_console_text))
            setBackgroundColor(ContextCompat.getColor(context, R.color.shell_console_bg))
            setPadding(pad, pad, pad, pad)
        }
        val scroll = ScrollView(this).apply {
            addView(tv)
            post { fullScroll(ScrollView.FOCUS_DOWN) }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.devserver_service_logs)
            .setView(scroll)
            .setPositiveButton(R.string.action_close, null)
            .setNeutralButton(R.string.devserver_copy_short) { _, _ ->
                copyText("PocketLX Service Logs", logText, getString(R.string.devserver_copied_generic))
            }
            .setNegativeButton(R.string.detail_services_logs_clear) { _, _ ->
                HeadlessServiceManager.clearLog(container.id, rootfsDir)
                Toast.makeText(this, R.string.devserver_logs_cleared, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun runQuickGuestCommand(command: String, okMsg: String, errMsg: String) {
        val effectiveEngine = RootEngineManager.resolveEffectiveEngine(this, container.engine)
        val session = PocketLxSession(
            loaderPath = rootfsManager.loaderFile.absolutePath,
            rootfsPath = rootfsDir.absolutePath,
            engine = effectiveEngine,
            rootHelperPath = rootfsManager.rootHelperFile.absolutePath,
            suPath = RootEngineManager.findSuBinary(),
            pid1UseSystemd = container.pid1UseSystemd
        )
        val sharedDir = SharedStorageHelper.resolveHostSharedDir(this, container.sharedStorageEnabled)
        val env = PocketLxSession.buildCommandEnv(
            baseEnv = linkedMapOf(
                "HOME" to "/root",
                "USER" to "root",
                "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                "LANG" to "C.UTF-8"
            ),
            hostname = container.effectiveHostname(),
            sharedHostDir = sharedDir?.absolutePath,
            customMountsEnv = container.buildCustomMountsEnvValue().ifBlank { null },
            extraEnv = container.customEnv
        )
        worker.execute {
            val started = session.startCommand(
                guestCmd = "/bin/sh",
                args = arrayOf("-c", command),
                env = env,
                onOutput = {},
                onExit = { code ->
                    session.release()
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            Toast.makeText(this, if (code == 0) okMsg else "$errMsg ($code)", Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                targetRootfsPath = rootfsDir.absolutePath
            )
            if (!started) {
                session.release()
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this, errMsg, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun runLiveCommandDialog(
        title: String,
        command: String,
        onComplete: (Int) -> Unit
    ) {
        val d = resources.displayMetrics.density
        val pad = (16f * d).toInt()
        val progress = LinearProgressIndicator(this).apply {
            isIndeterminate = true
            setIndicatorColor(ContextCompat.getColor(this@DevServerActivity, R.color.m3_primary_pill))
            trackColor = ContextCompat.getColor(this@DevServerActivity, R.color.progress_track)
        }
        val tvLog = TextView(this).apply {
            text = ""
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(ContextCompat.getColor(this@DevServerActivity, R.color.shell_console_text))
            setBackgroundColor(ContextCompat.getColor(this@DevServerActivity, R.color.shell_console_bg))
            setPadding(pad / 2, pad / 2, pad / 2, pad / 2)
        }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (260f * d).toInt()
            ).apply {
                topMargin = (12f * d).toInt()
            }
            addView(tvLog)
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(progress)
            addView(scroll)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(body)
            .setCancelable(false)
            .setNegativeButton(R.string.action_cancel) { dlg, _ ->
                activeCommandSession?.stop()
                dlg.dismiss()
            }
            .create()
        activeDialog = dialog
        dialog.show()

        val logBuf = StringBuilder()
        val effectiveEngine = RootEngineManager.resolveEffectiveEngine(this, container.engine)
        val session = PocketLxSession(
            loaderPath = rootfsManager.loaderFile.absolutePath,
            rootfsPath = rootfsDir.absolutePath,
            engine = effectiveEngine,
            rootHelperPath = rootfsManager.rootHelperFile.absolutePath,
            suPath = RootEngineManager.findSuBinary(),
            pid1UseSystemd = container.pid1UseSystemd
        )
        activeCommandSession = session

        val sharedDir = SharedStorageHelper.resolveHostSharedDir(this, container.sharedStorageEnabled)
        val cmdEnv = PocketLxSession.buildCommandEnv(
            baseEnv = linkedMapOf(
                "HOME" to "/root",
                "USER" to "root",
                "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                "DEBIAN_FRONTEND" to "noninteractive",
                "LANG" to "C.UTF-8"
            ),
            hostname = container.effectiveHostname(),
            sharedHostDir = sharedDir?.absolutePath,
            customMountsEnv = container.buildCustomMountsEnvValue().ifBlank { null },
            extraEnv = container.customEnv
        )

        Thread({
            runCatching {
                ContainerNetworkConfigHelper.syncNetworkConfig(applicationContext, rootfsDir, container)
            }
            val ok = session.startCommand(
                guestCmd = "/bin/sh",
                args = arrayOf("-c", command),
                env = cmdEnv,
                onOutput = { chunk ->
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        logBuf.append(chunk.replace("\r", ""))
                        if (logBuf.length > 24_000) {
                            logBuf.delete(0, logBuf.length - 24_000)
                        }
                        tvLog.text = logBuf.toString()
                        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
                    }
                },
                onExit = { code ->
                    runOnUiThread {
                        activeCommandSession = null
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        progress.isIndeterminate = false
                        progress.progress = 100
                        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setText(R.string.action_close)
                        val msg = if (code == 0) {
                            getString(R.string.apps_done_ok)
                        } else {
                            getString(R.string.apps_done_err, code)
                        }
                        logBuf.append("\n").append(msg).append("\n")
                        tvLog.text = logBuf.toString()
                        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
                        renderStaticState()
                        if (code == 0) {
                            dialog.dismiss()
                            onComplete(code)
                        }
                    }
                },
                targetRootfsPath = rootfsDir.absolutePath
            )
            if (!ok) {
                runOnUiThread {
                    activeCommandSession = null
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    progress.isIndeterminate = false
                    dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setText(R.string.action_close)
                    tvLog.text = getString(R.string.devserver_cmd_failed)
                }
            }
        }, "PocketLX-DevServer-Install").apply {
            isDaemon = true
            start()
        }
    }

    private fun paddedInput(view: View): LinearLayout {
        val d = resources.displayMetrics.density
        val pad = (20f * d).toInt()
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10f * d).toInt(), pad, 0)
            addView(view)
        }
    }

    private fun copyText(label: String, text: String, toastMessage: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, toastMessage, Toast.LENGTH_SHORT).show()
    }

    private fun openUrlInBrowser(url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            Toast.makeText(this, R.string.devserver_open_browser_failed, Toast.LENGTH_SHORT).show()
        }
    }
}
