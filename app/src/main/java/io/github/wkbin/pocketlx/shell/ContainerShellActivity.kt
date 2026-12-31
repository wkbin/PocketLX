package io.github.wkbin.pocketlx.shell

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.wkbin.pocketlx.MainActivity
import io.github.wkbin.pocketlx.PocketLxSession
import io.github.wkbin.pocketlx.R
import io.github.wkbin.pocketlx.RootfsManager
import io.github.wkbin.pocketlx.camera.HostCameraBridge
import io.github.wkbin.pocketlx.container.ContainerRuntimeManager
import io.github.wkbin.pocketlx.container.ContainerStore
import io.github.wkbin.pocketlx.container.LinuxContainer
import io.github.wkbin.pocketlx.network.ContainerNetworkConfigHelper
import io.github.wkbin.pocketlx.onboarding.DiagnosticsExporter
import io.github.wkbin.pocketlx.root.RootEngineManager
import io.github.wkbin.pocketlx.settings.ContainerEngine
import io.github.wkbin.pocketlx.settings.PocketLxSettings
import io.github.wkbin.pocketlx.storage.SharedStorageHelper
import io.github.wkbin.pocketlx.telemetry.HostBatteryBridge
import io.github.wkbin.pocketlx.ui.AdaptiveLayout
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class ContainerShellActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CONTAINER_ID = "extra_container_id"
    }

    private data class ExtraKeySpec(
        val id: String,
        val label: String,
        val isModifier: Boolean = false,
        val onClick: () -> Unit
    )

    private lateinit var containerStore: ContainerStore
    private lateinit var rootfsManager: RootfsManager
    private lateinit var session: PocketLxSession
    private lateinit var emulator: VtTerminalEmulator
    private var hostBatteryBridge: HostBatteryBridge? = null
    private var hostCameraBridge: HostCameraBridge? = null
    private val executor = Executors.newSingleThreadExecutor()

    private var containerId: String = ""
    private var container: LinuxContainer? = null
    private var rootfsDir: File = File("")
    private var debugLoader: Boolean = false
    private var pendingAutoExec: String? = null
    private var sessionStarted = false
    private val sessionGen = AtomicInteger(0)
    private var oscTitle: String = ""

    private lateinit var shellRoot: LinearLayout
    private lateinit var shellHeader: LinearLayout
    private lateinit var shellExtraKeysBar: LinearLayout
    private lateinit var layoutExtraKeys: LinearLayout
    private lateinit var btnShellBack: ImageButton
    private lateinit var btnShellPaste: MaterialButton
    private lateinit var btnShellMore: ImageButton
    private lateinit var btnToggleKeyboard: MaterialButton
    private lateinit var tvShellTitle: TextView
    private lateinit var tvShellSubtitle: TextView
    private lateinit var terminalView: TerminalEmulatorView

    private var btnCtrlKey: MaterialButton? = null
    private var btnAltKey: MaterialButton? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_container_shell)

        containerStore = ContainerStore(this)
        containerStore.migrateLegacyIfNeeded()
        rootfsManager = RootfsManager(this)

        val requestedId = intent.getStringExtra(EXTRA_CONTAINER_ID)
        val resolved = requestedId?.let { containerStore.getContainer(it) }
            ?: containerStore.listContainers().firstOrNull()

        if (resolved == null) {
            Toast.makeText(this, R.string.shell_no_container, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        container = resolved
        requestedOrientation = resolved.orientationMode.activityOrientation
        containerId = resolved.id
        rootfsDir = containerStore.rootfsDir(resolved.id)
        debugLoader = intent.getBooleanExtra("debug_loader", false)
        pendingAutoExec = intent.getStringExtra(MainActivity.EXTRA_AUTO_LAUNCH_EXEC)
            ?.takeIf { it.isNotBlank() }

        val effectiveEngine = RootEngineManager.resolveEffectiveEngine(this, resolved.engine)
        if (resolved.engine.isRootBased() && effectiveEngine == ContainerEngine.LXKERNEL) {
            Toast.makeText(this, R.string.detail_engine_fallback_toast, Toast.LENGTH_LONG).show()
        }
        session = PocketLxSession(
            loaderPath = rootfsManager.loaderFile.absolutePath,
            rootfsPath = rootfsDir.absolutePath,
            engine = effectiveEngine,
            rootHelperPath = rootfsManager.rootHelperFile.absolutePath,
            suPath = RootEngineManager.findSuBinary(),
            pid1UseSystemd = resolved.pid1UseSystemd
        )
        emulator = VtTerminalEmulator(initialRows = 32, initialCols = 80, maxScrollback = 2000)

        bindViews()
        applyEdgeToEdgeInsets()
        setupTerminal()
        applyAdaptiveLayout()
        setupHeaderActions()

        val isZh = PocketLxSettings.isChineseLocale(this)
        val engineTag = when (effectiveEngine) {
            ContainerEngine.ROOT_PID1 -> if (isZh) " · Root PID 1" else " · Root PID 1"
            ContainerEngine.ROOT_CHROOT -> if (isZh) " · Root 引擎" else " · Root Engine"
            ContainerEngine.LXKERNEL -> ""
        }
        tvShellTitle.text = "${resolved.name} · root Shell$engineTag"
        updateSubtitle(emulator.rows, emulator.cols)

        // Start PTY once the terminal view knows its real measured rows/cols
        hostBatteryBridge = HostBatteryBridge(this, rootfsDir).also { it.start() }
        if (resolved.cameraEnabled &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        ) {
            hostCameraBridge = HostCameraBridge(this, rootfsDir).also { it.start() }
        }
        terminalView.post {
            if (!isFinishing && !isDestroyed && !sessionStarted) {
                startInteractiveShell(terminalView.currentRows(), terminalView.currentCols())
            }
        }
    }

    private fun bindViews() {
        shellRoot = findViewById(R.id.shellRoot)
        shellHeader = findViewById(R.id.shellHeader)
        shellExtraKeysBar = findViewById(R.id.shellExtraKeysBar)
        layoutExtraKeys = findViewById(R.id.layoutExtraKeys)
        btnShellBack = findViewById(R.id.btnShellBack)
        btnShellPaste = findViewById(R.id.btnShellPaste)
        btnShellMore = findViewById(R.id.btnShellMore)
        btnToggleKeyboard = findViewById(R.id.btnToggleKeyboard)
        tvShellTitle = findViewById(R.id.tvShellTitle)
        tvShellSubtitle = findViewById(R.id.tvShellSubtitle)
        terminalView = findViewById(R.id.terminalView)
    }

    private fun applyEdgeToEdgeInsets() {
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, shellRoot).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = false
        }
        val baseHeaderTop = shellHeader.paddingTop
        val baseBarBottom = shellExtraKeysBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(shellRoot) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, 0, bars.right, 0)
            shellHeader.setPadding(
                shellHeader.paddingLeft,
                baseHeaderTop + bars.top,
                shellHeader.paddingRight,
                shellHeader.paddingBottom
            )
            shellExtraKeysBar.setPadding(
                shellExtraKeysBar.paddingLeft,
                shellExtraKeysBar.paddingTop,
                shellExtraKeysBar.paddingRight,
                baseBarBottom + maxOf(bars.bottom, ime.bottom)
            )
            insets
        }
        ViewCompat.requestApplyInsets(shellRoot)
    }

    private fun applyAdaptiveLayout(config: Configuration = resources.configuration) {
        val isTablet = AdaptiveLayout.classify(config).isTablet
        val headerPadH = AdaptiveLayout.dpToPx(shellHeader, if (isTablet) 20 else 12)
        shellHeader.setPadding(
            headerPadH,
            shellHeader.paddingTop,
            headerPadH,
            shellHeader.paddingBottom
        )
        btnToggleKeyboard.layoutParams = (btnToggleKeyboard.layoutParams as LinearLayout.LayoutParams).apply {
            height = AdaptiveLayout.dpToPx(btnToggleKeyboard, if (isTablet) 36 else 32)
        }
        buildExtraKeysBar(isTablet)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyAdaptiveLayout(newConfig)
        ViewCompat.requestApplyInsets(shellRoot)
    }

    private fun setupTerminal() {
        terminalView.emulator = emulator
        terminalView.onSendBytes = { bytes ->
            session.writeBytes(bytes)
        }
        terminalView.onTerminalSizeChanged = { rows, cols ->
            if (sessionStarted) {
                session.resize(rows, cols)
            }
            updateSubtitle(rows, cols)
        }
        terminalView.onModifiersChanged = { ctrl, alt ->
            updateModifierVisuals(ctrl, alt)
        }
        terminalView.onLongPressMenu = {
            showTerminalActionsDialog()
        }
        emulator.onResponse = { resp ->
            session.writeBytes(resp)
        }
        emulator.onTitleChanged = { title ->
            oscTitle = title.trim()
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    updateSubtitle(terminalView.currentRows(), terminalView.currentCols())
                }
            }
        }
    }

    private fun setupHeaderActions() {
        btnShellBack.setOnClickListener { navigateBackToHub() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                navigateBackToHub()
            }
        })
        btnShellPaste.setOnClickListener { pasteFromClipboard() }
        btnShellMore.setOnClickListener { showMorePopup() }
        btnToggleKeyboard.setOnClickListener { terminalView.toggleSoftKeyboard() }
    }

    private fun buildExtraKeysBar(isTablet: Boolean = AdaptiveLayout.classify(this).isTablet) {
        layoutExtraKeys.removeAllViews()
        val d = resources.displayMetrics.density
        val keyHeightPx = ((if (isTablet) 36f else 32f) * d).toInt()
        val keyPadHPx = ((if (isTablet) 13f else 10f) * d).toInt()
        val keyMarginEndPx = ((if (isTablet) 6f else 5f) * d).toInt()
        val keys = listOf(
            ExtraKeySpec("esc", "ESC") { terminalView.sendSpecialKey(TerminalKeyEncoder.SpecialKey.ESC) },
            ExtraKeySpec("tab", "TAB") { terminalView.sendSpecialKey(TerminalKeyEncoder.SpecialKey.TAB) },
            ExtraKeySpec("ctrl", "CTRL", isModifier = true) { terminalView.toggleCtrl() },
            ExtraKeySpec("alt", "ALT", isModifier = true) { terminalView.toggleAlt() },
            ExtraKeySpec("left", "←") { terminalView.sendSpecialKey(TerminalKeyEncoder.SpecialKey.LEFT) },
            ExtraKeySpec("down", "↓") { terminalView.sendSpecialKey(TerminalKeyEncoder.SpecialKey.DOWN) },
            ExtraKeySpec("up", "↑") { terminalView.sendSpecialKey(TerminalKeyEncoder.SpecialKey.UP) },
            ExtraKeySpec("right", "→") { terminalView.sendSpecialKey(TerminalKeyEncoder.SpecialKey.RIGHT) },
            ExtraKeySpec("home", "HOME") { terminalView.sendSpecialKey(TerminalKeyEncoder.SpecialKey.HOME) },
            ExtraKeySpec("end", "END") { terminalView.sendSpecialKey(TerminalKeyEncoder.SpecialKey.END) },
            ExtraKeySpec("pgup", "PGUP") { terminalView.sendSpecialKey(TerminalKeyEncoder.SpecialKey.PAGE_UP) },
            ExtraKeySpec("pgdn", "PGDN") { terminalView.sendSpecialKey(TerminalKeyEncoder.SpecialKey.PAGE_DOWN) },
            ExtraKeySpec("ctrlc", "^C") { terminalView.sendDirectBytes(byteArrayOf(0x03)) },
            ExtraKeySpec("ctrld", "^D") { terminalView.sendDirectBytes(byteArrayOf(0x04)) },
            ExtraKeySpec("ctrlz", "^Z") { terminalView.sendDirectBytes(byteArrayOf(0x1A)) },
            ExtraKeySpec("pipe", "|") { terminalView.sendTextWithModifiers("|") },
            ExtraKeySpec("slash", "/") { terminalView.sendTextWithModifiers("/") },
            ExtraKeySpec("dash", "-") { terminalView.sendTextWithModifiers("-") },
            ExtraKeySpec("tilde", "~") { terminalView.sendTextWithModifiers("~") },
            ExtraKeySpec("colon", ":") { terminalView.sendTextWithModifiers(":") }
        )

        keys.forEach { spec ->
            val btn = MaterialButton(this).apply {
                text = spec.label
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                isAllCaps = false
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                insetTop = 0
                insetBottom = 0
                gravity = Gravity.CENTER
                cornerRadius = (8f * d).toInt()
                setPadding(keyPadHPx, 0, keyPadHPx, 0)
                setTextColor(Color.parseColor("#E2E8F0"))
                backgroundTintList = ColorStateList.valueOf(Color.parseColor("#1E293B"))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    keyHeightPx
                ).apply {
                    marginEnd = keyMarginEndPx
                }
                setOnClickListener { spec.onClick() }
            }
            if (spec.id == "ctrl") btnCtrlKey = btn
            if (spec.id == "alt") btnAltKey = btn
            layoutExtraKeys.addView(btn)
        }
        updateModifierVisuals(terminalView.ctrlArmed, terminalView.altArmed)
    }

    private fun updateModifierVisuals(ctrl: Boolean, alt: Boolean) {
        val activeBg = ContextCompat.getColor(this, R.color.m3_primary_pill)
        val activeFg = ContextCompat.getColor(this, R.color.m3_on_primary_pill)
        val idleBg = Color.parseColor("#1E293B")
        val idleFg = Color.parseColor("#E2E8F0")

        btnCtrlKey?.apply {
            backgroundTintList = ColorStateList.valueOf(if (ctrl) activeBg else idleBg)
            setTextColor(if (ctrl) activeFg else idleFg)
        }
        btnAltKey?.apply {
            backgroundTintList = ColorStateList.valueOf(if (alt) activeBg else idleBg)
            setTextColor(if (alt) activeFg else idleFg)
        }
    }

    private fun updateSubtitle(rows: Int, cols: Int) {
        val base = if (oscTitle.isNotBlank()) {
            oscTitle
        } else {
            getString(R.string.shell_isolation_sub, containerId)
        }
        tvShellSubtitle.text = "$base · ${cols}×${rows}"
    }

    private fun startInteractiveShell(rows: Int, cols: Int) {
        val c = container ?: return
        sessionStarted = true
        val shellBin = when {
            File(rootfsDir, "bin/bash").exists() -> "/bin/bash"
            File(rootfsDir, "usr/bin/bash").exists() -> "/usr/bin/bash"
            else -> "/bin/sh"
        }
        val sharedHost = SharedStorageHelper.resolveHostSharedDir(this, c.sharedStorageEnabled)
        SharedStorageHelper.ensureCustomMountPoints(rootfsDir, c.customMounts)
        val customMountsEnv = c.buildCustomMountsEnvValue().ifBlank { null }
        val baseEnv = PocketLxSession.buildShellEnv(
            hostname = c.effectiveHostname(),
            sharedHostDir = sharedHost?.absolutePath,
            customMountsEnv = customMountsEnv,
            extraEnv = c.customEnv,
            shellBin = shellBin
        )
        val gen = sessionGen.incrementAndGet()
        val effectiveEngine = RootEngineManager.resolveEffectiveEngine(this, c.engine)
        val helperPath = rootfsManager.rootHelperFile.absolutePath

        executor.execute {
            runCatching {
                ContainerNetworkConfigHelper.syncNetworkConfig(applicationContext, rootfsDir, c)
            }
            var env = baseEnv
            if (effectiveEngine == ContainerEngine.ROOT_PID1) {
                val bootRes = RootEngineManager.bootPid1Container(
                    rootfsDir = rootfsDir,
                    rootHelperPath = helperPath,
                    sharedHostDir = sharedHost?.absolutePath,
                    customMountsEnv = customMountsEnv,
                    hostname = c.effectiveHostname(),
                    useSystemd = c.pid1UseSystemd
                )
                if (bootRes.ok && bootRes.hostPid > 1) {
                    env = env + "__POCKETLX_ENTER_PID=${bootRes.hostPid}"
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed || sessionGen.get() != gen) return@runOnUiThread
                val ok = session.startInteractivePty(
                    guestCmd = shellBin,
                    args = arrayOf("-l"),
                    env = env,
                    rows = rows,
                    cols = cols,
                    onBytes = { data, len ->
                        if (sessionGen.get() != gen) return@startInteractivePty
                        emulator.feed(data, len)
                        terminalView.notifyOutputUpdated()
                    },
                    onExit = { code ->
                        if (sessionGen.get() != gen) return@startInteractivePty
                        ContainerRuntimeManager.setShellActive(containerId, false)
                        emulator.feed("\r\n\u001B[33m[Shell exited with code $code]\u001B[0m\r\n")
                        terminalView.notifyOutputUpdated()
                    },
                    debugLog = debugLoader,
                    targetRootfsPath = rootfsDir.absolutePath
                )

                if (ok) {
                    ContainerRuntimeManager.setShellActive(containerId, true)
                    session.resize(terminalView.currentRows(), terminalView.currentCols())
                    val autoExec = pendingAutoExec
                    pendingAutoExec = null
                    if (!autoExec.isNullOrBlank()) {
                        shellRoot.postDelayed({
                            if (!isFinishing && !isDestroyed && session.isRunning()) {
                                session.sendLine(autoExec)
                            }
                        }, 400L)
                    }
                } else {
                    emulator.feed("\u001B[31m[ERROR] Failed to launch $shellBin in ${rootfsDir.absolutePath}\u001B[0m\r\n")
                    terminalView.notifyOutputUpdated()
                }
            }
        }
    }

    private fun restartShell() {
        sessionGen.incrementAndGet()
        session.stop()
        emulator.reset()
        oscTitle = ""
        sessionStarted = false
        startInteractiveShell(terminalView.currentRows(), terminalView.currentCols())
    }

    private fun pasteFromClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val text = cm?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (text.isEmpty()) {
            Toast.makeText(this, R.string.shell_clipboard_empty, Toast.LENGTH_SHORT).show()
            return
        }
        terminalView.scrollToBottom()
        session.writeBytes(TerminalKeyEncoder.encodePaste(text, emulator.bracketedPasteMode))
    }

    private fun copyText(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, R.string.shell_copied, Toast.LENGTH_SHORT).show()
    }

    private fun showMorePopup() {
        val popup = PopupMenu(this, btnShellMore)
        popup.menu.add(0, 1, 0, getString(R.string.shell_menu_copy_visible))
        popup.menu.add(0, 2, 1, getString(R.string.shell_menu_copy_all))
        popup.menu.add(0, 3, 2, getString(R.string.shell_menu_font_larger))
        popup.menu.add(0, 4, 3, getString(R.string.shell_menu_font_smaller))
        popup.menu.add(0, 5, 4, getString(R.string.shell_menu_font_reset))
        popup.menu.add(0, 6, 5, getString(R.string.shell_menu_clear))
        popup.menu.add(0, 7, 6, getString(R.string.shell_menu_restart))
        popup.menu.add(0, 8, 7, getString(R.string.shell_menu_diagnostics))
        popup.setOnMenuItemClickListener { item ->
            handleMenuAction(item.itemId)
            true
        }
        popup.show()
    }

    private fun showTerminalActionsDialog() {
        val labels = arrayOf(
            getString(R.string.shell_menu_paste),
            getString(R.string.shell_menu_copy_visible),
            getString(R.string.shell_menu_copy_all),
            getString(R.string.shell_menu_font_larger),
            getString(R.string.shell_menu_font_smaller),
            getString(R.string.shell_menu_clear),
            getString(R.string.shell_menu_restart)
        )
        MaterialAlertDialogBuilder(this)
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> pasteFromClipboard()
                    1 -> handleMenuAction(1)
                    2 -> handleMenuAction(2)
                    3 -> handleMenuAction(3)
                    4 -> handleMenuAction(4)
                    5 -> handleMenuAction(6)
                    6 -> handleMenuAction(7)
                }
            }
            .show()
    }

    private fun handleMenuAction(id: Int) {
        when (id) {
            1 -> copyText("PocketLX Screen", terminalView.getVisibleText())
            2 -> copyText("PocketLX Transcript", emulator.getTranscriptText())
            3 -> terminalView.adjustFontSize(1.5f)
            4 -> terminalView.adjustFontSize(-1.5f)
            5 -> terminalView.resetFontSize()
            6 -> {
                emulator.clearScrollbackAndScreen()
                terminalView.scrollToBottom()
                terminalView.notifyOutputUpdated()
                if (session.isRunning()) {
                    session.writeBytes(byteArrayOf(0x0C)) // Ctrl+L redraw prompt
                }
            }
            7 -> restartShell()
            8 -> exportDiagnostics()
        }
    }

    private fun exportDiagnostics() {
        btnShellMore.isEnabled = false
        executor.execute {
            val res = DiagnosticsExporter.exportBundle(applicationContext, rootfsDir, "")
            runOnUiThread {
                btnShellMore.isEnabled = true
                if (isFinishing || isDestroyed) return@runOnUiThread
                res.onSuccess { file ->
                    DiagnosticsExporter.shareBundle(this, file)
                }.onFailure { err ->
                    Toast.makeText(this, "导出失败：${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun navigateBackToHub() {
        if (isTaskRoot) {
            val intent = Intent(this, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_SKIP_AUTO_START, true)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(intent)
        }
        finish()
    }

    override fun onDestroy() {
        sessionGen.incrementAndGet()
        hostBatteryBridge?.stop()
        hostBatteryBridge = null
        hostCameraBridge?.stop()
        hostCameraBridge = null
        ContainerRuntimeManager.setShellActive(containerId, false)
        session.release()
        executor.shutdownNow()
        super.onDestroy()
    }
}
