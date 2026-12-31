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
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.wkbin.pocketlx.ui.WavyLinearProgressView
import io.github.wkbin.pocketlx.R
import io.github.wkbin.pocketlx.RootfsManager
import io.github.wkbin.pocketlx.apps.AppCenterActivity
import io.github.wkbin.pocketlx.desktop.DesktopActivity
import io.github.wkbin.pocketlx.display.DesktopResolutionScaler
import io.github.wkbin.pocketlx.onboarding.DiagnosticsExporter
import io.github.wkbin.pocketlx.onboarding.ReadinessChecker
import io.github.wkbin.pocketlx.rootfs.MirrorConfig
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

    private lateinit var containerStore: ContainerStore
    private lateinit var rootfsManager: RootfsManager
    private val executor = Executors.newSingleThreadExecutor()

    private var containerId: String = ""
    private var container: LinuxContainer? = null
    private var cachedSizeBytes: Long = -1L

    private lateinit var detailRoot: LinearLayout
    private lateinit var detailTopBar: LinearLayout
    private lateinit var detailContent: LinearLayout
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
    private lateinit var rowDetailGpu: LinearLayout
    private lateinit var tvDetailGpuValue: TextView
    private lateinit var rowDetailDisplay: LinearLayout
    private lateinit var tvDetailScaleValue: TextView
    private lateinit var rowDetailNetwork: LinearLayout
    private lateinit var tvDetailNetworkValue: TextView
    private lateinit var rowDetailApps: LinearLayout
    private lateinit var rowDetailAudio: LinearLayout
    private lateinit var tvDetailAudioValue: TextView
    private lateinit var rowDetailShortcuts: LinearLayout
    private lateinit var rowDetailLogs: LinearLayout
    private lateinit var tvDetailLogsSub: TextView
    private lateinit var rowDetailShell: LinearLayout
    private lateinit var rowDetailStorage: LinearLayout
    private lateinit var tvDetailStorageValue: TextView

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            containerStore.updateContainer(containerId) {
                it.copy(microphoneEnabled = true, audioEnabled = true)
            }
            bindContainer()
        } else {
            Toast.makeText(this, R.string.detail_audio_mic_denied, Toast.LENGTH_LONG).show()
        }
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
        loadStorageSizeAsync()
    }

    private fun bindViews() {
        detailRoot = findViewById(R.id.detailRoot)
        detailTopBar = findViewById(R.id.detailTopBar)
        detailContent = findViewById(R.id.detailContent)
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
        rowDetailGpu = findViewById(R.id.rowDetailGpu)
        tvDetailGpuValue = findViewById(R.id.tvDetailGpuValue)
        rowDetailDisplay = findViewById(R.id.rowDetailDisplay)
        tvDetailScaleValue = findViewById(R.id.tvDetailScaleValue)
        rowDetailNetwork = findViewById(R.id.rowDetailNetwork)
        tvDetailNetworkValue = findViewById(R.id.tvDetailNetworkValue)
        rowDetailApps = findViewById(R.id.rowDetailApps)
        rowDetailAudio = findViewById(R.id.rowDetailAudio)
        tvDetailAudioValue = findViewById(R.id.tvDetailAudioValue)
        rowDetailShortcuts = findViewById(R.id.rowDetailShortcuts)
        rowDetailLogs = findViewById(R.id.rowDetailLogs)
        tvDetailLogsSub = findViewById(R.id.tvDetailLogsSub)
        rowDetailShell = findViewById(R.id.rowDetailShell)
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
            insets
        }
        ViewCompat.requestApplyInsets(detailRoot)
    }

    private fun setupListeners() {
        btnDetailBack.setOnClickListener { finish() }
        btnDetailMore.setOnClickListener { showMoreMenu() }
        btnDetailStart.setOnClickListener { startOrEnterContainer() }
        btnDetailSecondary.setOnClickListener {
            val c = container ?: return@setOnClickListener
            if (ContainerRuntimeManager.isDesktopRunning(c.id)) {
                ContainerRuntimeManager.requestStopDesktop()
                Toast.makeText(this, R.string.detail_stopping, Toast.LENGTH_SHORT).show()
            } else {
                repairContainerConfig()
            }
        }
        rowDetailGpu.setOnClickListener { showGpuModeDialog() }
        rowDetailDisplay.setOnClickListener { showUiScaleDialog() }
        rowDetailNetwork.setOnClickListener { showNetworkMirrorDialog() }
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

        if (desktopRunning) {
            btnDetailSecondary.setText(R.string.detail_btn_stop)
            btnDetailSecondary.setIconResource(R.drawable.ic_stop_square)
        } else {
            btnDetailSecondary.setText(R.string.detail_btn_repair)
            btnDetailSecondary.setIconResource(R.drawable.ic_build_wrench)
        }

        val hasDesktop = c.hasDesktop()
        rowDetailGpu.visibility = if (hasDesktop) View.VISIBLE else View.GONE
        rowDetailDisplay.visibility = if (hasDesktop) View.VISIBLE else View.GONE
        rowDetailAudio.visibility = if (hasDesktop) View.VISIBLE else View.GONE
        rowDetailNetwork.setBackgroundResource(
            if (hasDesktop) R.drawable.bg_m3_group_mid else R.drawable.bg_m3_group_top
        )
        (rowDetailNetwork.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            val d = resources.displayMetrics.density
            lp.topMargin = ((if (hasDesktop) 3f else 16f) * d).toInt()
            rowDetailNetwork.layoutParams = lp
        }

        tvDetailAudioValue.text = getString(
            when {
                c.audioEnabled && c.microphoneEnabled -> R.string.detail_audio_status_mic
                c.audioEnabled -> R.string.detail_audio_status_on
                else -> R.string.detail_audio_status_off
            }
        )

        tvDetailLogsSub.text = getString(
            if (hasDesktop) R.string.detail_row_logs_sub else R.string.detail_row_logs_sub_cli
        )

        tvDetailGpuValue.text = c.gpuMode.localizedTitle(this)
        tvDetailScaleValue.text = c.uiScaleMode.localizedTitle(this)
        val aptPreset = MirrorConfig.DEFAULT_APT_MIRRORS.firstOrNull { it.id == c.aptMirrorId }
            ?: MirrorConfig.DEFAULT_APT_MIRROR
        tvDetailNetworkValue.text = if (c.distro == ContainerDistro.UBUNTU) {
            getString(R.string.detail_network_ubuntu, aptPreset.localizedName(this))
        } else {
            getString(R.string.detail_network_shared)
        }
        val sizeText = if (cachedSizeBytes >= 0L) ReadinessChecker.formatBytes(cachedSizeBytes) else getString(R.string.detail_calculating)
        val mountDesc = SharedStorageHelper.describeMountSource(
            this, c.sharedStorageEnabled, PocketLxSettings.isChineseLocale(this)
        )
        tvDetailSize.text = sizeText
        tvDetailStorageValue.text = "$mountDesc · $sizeText"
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
                rootfsManager.ensureContainerConfig(
                    targetDir = rootfs,
                    distro = c.distro,
                    aptMirror = aptPreset,
                    uiScale = scaled.uiScale,
                    xftDpi = scaled.xftDpi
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
                containerStore.updateContainer(c.id) { it.copy(gpuMode = mode) }
                bindContainer()
                dialog.dismiss()
                if (ContainerRuntimeManager.isDesktopRunning(c.id)) {
                    Toast.makeText(this, R.string.detail_restart_hint, Toast.LENGTH_SHORT).show()
                }
            }
            list.addView(row)
        }
        dialog.show()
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

    private fun showNetworkMirrorDialog() {
        val c = container ?: return
        if (c.distro != ContainerDistro.UBUNTU) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.detail_row_network)
                .setMessage(R.string.detail_network_shared)
                .setPositiveButton(R.string.action_ok, null)
                .show()
            return
        }
        val mirrors = MirrorConfig.DEFAULT_APT_MIRRORS
        val labels = mirrors.map { it.localizedName(this) }.toTypedArray()
        val idx = mirrors.indexOfFirst { it.id == c.aptMirrorId }.coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.detail_row_network)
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
            getString(R.string.detail_audio_toggle_mic)
        )
        val checked = booleanArrayOf(c.audioEnabled, c.microphoneEnabled)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.detail_row_audio)
            .setMultiChoiceItems(items, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton(R.string.action_save) { _, _ ->
                val wantPlayback = checked[0]
                val wantMic = checked[1]
                if (wantMic && ContextCompat.checkSelfPermission(
                        this, Manifest.permission.RECORD_AUDIO
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    containerStore.updateContainer(c.id) {
                        it.copy(audioEnabled = wantPlayback, microphoneEnabled = false)
                    }
                    bindContainer()
                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    containerStore.updateContainer(c.id) {
                        it.copy(audioEnabled = wantPlayback, microphoneEnabled = wantMic)
                    }
                    bindContainer()
                    if (ContainerRuntimeManager.isDesktopRunning(c.id)) {
                        Toast.makeText(this, R.string.detail_restart_hint, Toast.LENGTH_SHORT).show()
                    }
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
                    3 -> launchExportPicker(c)
                    4 -> showIsolatedPathDialog(c)
                }
            }
            .setNegativeButton(R.string.action_close, null)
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
