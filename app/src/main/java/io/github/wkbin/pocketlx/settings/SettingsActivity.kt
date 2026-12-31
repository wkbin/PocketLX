package io.github.wkbin.pocketlx.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.View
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
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import io.github.wkbin.pocketlx.MainActivity
import io.github.wkbin.pocketlx.R
import io.github.wkbin.pocketlx.RootfsManager
import io.github.wkbin.pocketlx.container.ContainerStore
import io.github.wkbin.pocketlx.display.DesktopResolutionScaler
import io.github.wkbin.pocketlx.display.GpuDiagnostics
import io.github.wkbin.pocketlx.onboarding.DiagnosticsExporter
import io.github.wkbin.pocketlx.onboarding.OnboardingActivity
import io.github.wkbin.pocketlx.onboarding.OnboardingPrefs
import io.github.wkbin.pocketlx.rootfs.DesktopEnvironment
import io.github.wkbin.pocketlx.rootfs.GuestArch
import io.github.wkbin.pocketlx.ui.AdaptiveLayout
import java.io.File
import java.util.concurrent.Executors

/**
 * Crash-isolated Settings & Diagnostics page.
 * Intentionally avoids initializing DesktopSurfaceController, PocketLxDisplayNative,
 * or liblxloader.so so users can always inspect/share logs and switch GPU modes
 * via the home-screen app shortcut even when desktop startup crashes immediately.
 */
class SettingsActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_FROM_MAIN = "extra_from_main"
        const val EXTRA_LAST_GPU_JSON = "extra_last_gpu_json"
        const val EXTRA_RESTART_DESKTOP = "extra_restart_desktop"
        const val EXTRA_OPEN_ONBOARDING_STEP = "extra_open_onboarding_step"
    }

    private val executor = Executors.newSingleThreadExecutor()

    private lateinit var settingsRoot: LinearLayout
    private lateinit var settingsHeader: LinearLayout
    private lateinit var scrollSettings: ScrollView
    private lateinit var settingsColumnsContainer: LinearLayout
    private lateinit var settingsColLeft: LinearLayout
    private lateinit var settingsColRight: LinearLayout
    private lateinit var cardSettingsLogs: MaterialCardView
    private lateinit var settingsFooter: LinearLayout
    private lateinit var settingsFooterInner: LinearLayout
    private lateinit var btnSettingsBack: ImageButton
    private lateinit var tvSettingsSubtitle: TextView

    private lateinit var cardGpuZink: MaterialCardView
    private lateinit var cardGpuTurnip: MaterialCardView
    private lateinit var cardGpuZinkSafe: MaterialCardView
    private lateinit var cardGpuSoftware: MaterialCardView
    private lateinit var chipGroupUiScale: ChipGroup
    private lateinit var switchVerboseLog: MaterialSwitch
    private lateinit var layoutRestartNotice: LinearLayout
    private lateinit var btnApplyRestart: MaterialButton

    private lateinit var tvCrashStatusBadge: TextView
    private lateinit var btnShareLogs: MaterialButton
    private lateinit var btnPreviewLogs: MaterialButton
    private lateinit var btnClearLogs: MaterialButton
    private lateinit var btnReportIssue: MaterialButton

    private lateinit var tvEnvironmentSummary: TextView
    private lateinit var btnSwitchDesktop: MaterialButton
    private lateinit var btnRepairConfig: MaterialButton
    private lateinit var btnLaunchDesktop: MaterialButton

    private var fromMain: Boolean = false
    private var lastGpuJson: String = ""
    private var settingsDirty: Boolean = false
    private var suppressListeners: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        fromMain = intent.getBooleanExtra(EXTRA_FROM_MAIN, false)
        lastGpuJson = intent.getStringExtra(EXTRA_LAST_GPU_JSON).orEmpty()

        bindViews()
        applyEdgeToEdgeInsets()
        applyAdaptiveLayout()
        bindInitialState()
        setupListeners()
    }

    private fun bindViews() {
        settingsRoot = findViewById(R.id.settingsRoot)
        settingsHeader = findViewById(R.id.settingsHeader)
        scrollSettings = findViewById(R.id.scrollSettings)
        settingsColumnsContainer = findViewById(R.id.settingsColumnsContainer)
        settingsColLeft = findViewById(R.id.settingsColLeft)
        settingsColRight = findViewById(R.id.settingsColRight)
        cardSettingsLogs = findViewById(R.id.cardSettingsLogs)
        settingsFooter = findViewById(R.id.settingsFooter)
        settingsFooterInner = findViewById(R.id.settingsFooterInner)
        btnSettingsBack = findViewById(R.id.btnSettingsBack)
        tvSettingsSubtitle = findViewById(R.id.tvSettingsSubtitle)

        cardGpuZink = findViewById(R.id.cardGpuZink)
        cardGpuTurnip = findViewById(R.id.cardGpuTurnip)
        cardGpuZinkSafe = findViewById(R.id.cardGpuZinkSafe)
        cardGpuSoftware = findViewById(R.id.cardGpuSoftware)
        chipGroupUiScale = findViewById(R.id.chipGroupUiScale)
        switchVerboseLog = findViewById(R.id.switchVerboseLog)
        layoutRestartNotice = findViewById(R.id.layoutRestartNotice)
        btnApplyRestart = findViewById(R.id.btnApplyRestart)

        tvCrashStatusBadge = findViewById(R.id.tvCrashStatusBadge)
        btnShareLogs = findViewById(R.id.btnShareLogs)
        btnPreviewLogs = findViewById(R.id.btnPreviewLogs)
        btnClearLogs = findViewById(R.id.btnClearLogs)
        btnReportIssue = findViewById(R.id.btnReportIssue)

        tvEnvironmentSummary = findViewById(R.id.tvEnvironmentSummary)
        btnSwitchDesktop = findViewById(R.id.btnSwitchDesktop)
        btnRepairConfig = findViewById(R.id.btnRepairConfig)
        btnLaunchDesktop = findViewById(R.id.btnLaunchDesktop)
    }

    private fun applyEdgeToEdgeInsets() {
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, settingsRoot).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }
        val baseHeaderTop = settingsHeader.paddingTop
        val baseFooterBottom = settingsFooter.paddingBottom
        val baseRootLeft = settingsRoot.paddingLeft
        val baseRootRight = settingsRoot.paddingRight

        ViewCompat.setOnApplyWindowInsetsListener(settingsRoot) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(baseRootLeft + bars.left, 0, baseRootRight + bars.right, 0)
            settingsHeader.setPadding(
                settingsHeader.paddingLeft,
                baseHeaderTop + bars.top,
                settingsHeader.paddingRight,
                settingsHeader.paddingBottom
            )
            settingsFooter.setPadding(
                settingsFooter.paddingLeft,
                settingsFooter.paddingTop,
                settingsFooter.paddingRight,
                baseFooterBottom + bars.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(settingsRoot)
    }

    private fun applyAdaptiveLayout(config: Configuration = resources.configuration) {
        val mode = AdaptiveLayout.classify(config)
        val twoCol = mode.isExpanded
        AdaptiveLayout.applyTwoColumnLayout(
            container = settingsColumnsContainer,
            leftCol = settingsColLeft,
            rightCol = settingsColRight,
            isTwoColumn = twoCol,
            leftWeight = 1.1f,
            rightWeight = 0.95f,
            columnGapDp = 16
        )
        (cardSettingsLogs.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.topMargin = AdaptiveLayout.dpToPx(cardSettingsLogs, if (twoCol) 0 else 12)
            cardSettingsLogs.layoutParams = lp
        }
        val maxWidthDp = if (twoCol) 1120 else 680
        AdaptiveLayout.applyCenteredHorizontalPadding(
            view = settingsHeader,
            config = config,
            mode = mode,
            phonePaddingDp = 12,
            tabletMaxWidthDp = maxWidthDp,
            tabletMinPaddingDp = 24
        )
        AdaptiveLayout.applyCenteredHorizontalPadding(
            view = scrollSettings,
            config = config,
            mode = mode,
            phonePaddingDp = 16,
            tabletMaxWidthDp = maxWidthDp,
            tabletMinPaddingDp = 24
        )
        AdaptiveLayout.applyCenteredHorizontalPadding(
            view = settingsFooterInner,
            config = config,
            mode = mode,
            phonePaddingDp = 16,
            tabletMaxWidthDp = 520,
            tabletMinPaddingDp = 24
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyAdaptiveLayout(newConfig)
        ViewCompat.requestApplyInsets(settingsRoot)
    }

    private fun bindInitialState() {
        tvSettingsSubtitle.setText(
            if (fromMain) R.string.settings_subtitle_main else R.string.settings_subtitle_isolated
        )
        settingsFooter.visibility = if (fromMain) View.GONE else View.VISIBLE
        btnApplyRestart.setText(
            if (fromMain) R.string.settings_btn_restart_now else R.string.settings_btn_start_now
        )

        suppressListeners = true
        highlightGpuMode(PocketLxSettings.getGpuRenderMode(this))
        when (PocketLxSettings.getUiScaleMode(this)) {
            UiScaleMode.AUTO -> chipGroupUiScale.check(R.id.chipScaleAuto)
            UiScaleMode.SCALE_1X -> chipGroupUiScale.check(R.id.chipScale1x)
            UiScaleMode.SCALE_1_5X -> chipGroupUiScale.check(R.id.chipScale15x)
            UiScaleMode.SCALE_2X -> chipGroupUiScale.check(R.id.chipScale2x)
        }
        switchVerboseLog.isChecked = PocketLxSettings.isVerboseSessionLogEnabled(this)
        suppressListeners = false

        layoutRestartNotice.visibility = if (settingsDirty) View.VISIBLE else View.GONE
        refreshCrashStatus()
        refreshEnvironmentSummary()
    }

    private fun setupListeners() {
        btnSettingsBack.setOnClickListener {
            finish()
        }

        cardGpuZink.setOnClickListener { selectGpuMode(GpuRenderMode.ZINK_HARDWARE) }
        cardGpuTurnip.setOnClickListener {
            if (!GpuDiagnostics.hasKgslDevice()) {
                AlertDialog.Builder(this)
                    .setTitle(R.string.detail_gpu_turnip_warn_title)
                    .setMessage(R.string.detail_gpu_turnip_warn_msg)
                    .setPositiveButton(R.string.action_save) { _, _ ->
                        selectGpuMode(GpuRenderMode.TURNIP_ADRENO)
                    }
                    .setNegativeButton(R.string.action_cancel, null)
                    .show()
            } else {
                selectGpuMode(GpuRenderMode.TURNIP_ADRENO)
            }
        }
        cardGpuZinkSafe.setOnClickListener { selectGpuMode(GpuRenderMode.ZINK_SAFE) }
        cardGpuSoftware.setOnClickListener { selectGpuMode(GpuRenderMode.SOFTWARE_LLVMPIPE) }

        chipGroupUiScale.setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppressListeners || checkedIds.isEmpty()) return@setOnCheckedStateChangeListener
            val mode = when (checkedIds.first()) {
                R.id.chipScale1x -> UiScaleMode.SCALE_1X
                R.id.chipScale15x -> UiScaleMode.SCALE_1_5X
                R.id.chipScale2x -> UiScaleMode.SCALE_2X
                else -> UiScaleMode.AUTO
            }
            if (PocketLxSettings.getUiScaleMode(this) != mode) {
                PocketLxSettings.setUiScaleMode(this, mode)
                markSettingsDirty()
            }
        }

        switchVerboseLog.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            if (PocketLxSettings.isVerboseSessionLogEnabled(this) != isChecked) {
                PocketLxSettings.setVerboseSessionLogEnabled(this, isChecked)
                markSettingsDirty()
            }
        }

        btnApplyRestart.setOnClickListener { launchOrRestartDesktop() }
        btnLaunchDesktop.setOnClickListener { launchOrRestartDesktop() }

        btnShareLogs.setOnClickListener { exportAndShareLogs() }
        btnPreviewLogs.setOnClickListener { previewAndCopyLogs() }
        btnClearLogs.setOnClickListener { clearOldLogs() }
        btnReportIssue.setOnClickListener { DiagnosticsExporter.openGitHubIssue(this) }

        btnSwitchDesktop.setOnClickListener { openDesktopSwitchOnboarding() }
        btnRepairConfig.setOnClickListener { repairDesktopConfig() }
    }

    private fun selectGpuMode(mode: GpuRenderMode) {
        val changed = PocketLxSettings.getGpuRenderMode(this) != mode
        PocketLxSettings.setGpuRenderMode(this, mode)
        highlightGpuMode(mode)
        if (changed) {
            markSettingsDirty()
        }
    }

    private fun highlightGpuMode(active: GpuRenderMode) {
        val density = resources.displayMetrics.density
        val activeStrokePx = (2f * density).toInt().coerceAtLeast(2)
        val idleStrokePx = (1f * density).toInt().coerceAtLeast(1)
        val activeColor = ContextCompat.getColor(this, R.color.border_active)
        val idleColor = ContextCompat.getColor(this, R.color.border_subtle)

        val pairs = listOf(
            cardGpuZink to (active == GpuRenderMode.ZINK_HARDWARE),
            cardGpuTurnip to (active == GpuRenderMode.TURNIP_ADRENO),
            cardGpuZinkSafe to (active == GpuRenderMode.ZINK_SAFE),
            cardGpuSoftware to (active == GpuRenderMode.SOFTWARE_LLVMPIPE)
        )
        for ((card, selected) in pairs) {
            card.strokeWidth = if (selected) activeStrokePx else idleStrokePx
            card.strokeColor = if (selected) activeColor else idleColor
        }
    }

    private fun markSettingsDirty() {
        settingsDirty = true
        layoutRestartNotice.visibility = View.VISIBLE
    }

    private fun refreshCrashStatus() {
        val summary = DiagnosticsExporter.getRecentExitSummary(this)
        val bgRes = if (summary.hasCrash) R.color.badge_err_bg else R.color.badge_ok_bg
        val fgRes = if (summary.hasCrash) R.color.accent_red else R.color.accent_green
        tvCrashStatusBadge.text = summary.badgeText
        tvCrashStatusBadge.setTextColor(ContextCompat.getColor(this, fgRes))
        tvCrashStatusBadge.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = resources.displayMetrics.density * 8f
            setColor(ContextCompat.getColor(this@SettingsActivity, bgRes))
        }
    }

    private fun refreshEnvironmentSummary() {
        val store = ContainerStore(this)
        val containers = runCatching { store.listContainers() }.getOrDefault(emptyList())
        val desktopLabel = if (containers.isNotEmpty()) {
            val first = containers.first()
            "共 ${containers.size} 个容器 · ${first.name} (${first.desktop.shortName})"
        } else {
            val rootfsManager = RootfsManager(this)
            if (rootfsManager.isUbuntuInstalled()) {
                when (rootfsManager.getInstalledUbuntuDesktop()) {
                    DesktopEnvironment.KDE -> "Ubuntu 24.04 KDE Plasma"
                    DesktopEnvironment.DDE -> "Deepin 27.0 DDE"
                    DesktopEnvironment.XFCE -> "Ubuntu 24.04 XFCE4"
                    DesktopEnvironment.NONE -> "Ubuntu 24.04 仅终端"
                }
            } else {
                "尚未创建容器"
            }
        }
        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL.takeIf { it.isNotBlank() && it != Build.UNKNOWN } ?: Build.HARDWARE
        } else {
            Build.HARDWARE
        }
        tvEnvironmentSummary.text = "$desktopLabel · ${GuestArch.host().debianArch} · $soc"
    }

    private fun resolveLogRootfsDir(): File {
        val store = ContainerStore(this)
        val first = runCatching { store.listContainers().firstOrNull() }.getOrNull()
        if (first != null) {
            val dir = store.rootfsDir(first.id)
            if (dir.exists()) return dir
        }
        val ubuntuDir = File(filesDir, "rootfs_ubuntu")
        return if (ubuntuDir.exists()) ubuntuDir else File(filesDir, "rootfs")
    }

    private fun exportAndShareLogs() {
        btnShareLogs.isEnabled = false
        val rootfsDir = resolveLogRootfsDir()
        executor.execute {
            val result = DiagnosticsExporter.exportBundle(applicationContext, rootfsDir, lastGpuJson)
            runOnUiThread {
                btnShareLogs.isEnabled = true
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { file ->
                    DiagnosticsExporter.shareBundle(this, file)
                }.onFailure { err ->
                    Toast.makeText(this, "导出日志失败：${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun previewAndCopyLogs() {
        btnPreviewLogs.isEnabled = false
        val rootfsDir = resolveLogRootfsDir()
        executor.execute {
            val result = DiagnosticsExporter.exportBundle(applicationContext, rootfsDir, lastGpuJson)
            val previewText = result.getOrNull()?.let { file ->
                runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
            }
            runOnUiThread {
                btnPreviewLogs.isEnabled = true
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { file ->
                    val text = previewText.orEmpty().ifBlank { "日志为空" }
                    val dp16 = (16f * resources.displayMetrics.density).toInt()
                    val tv = TextView(this).apply {
                        this.text = text.take(40_000)
                        textSize = 11f
                        typeface = Typeface.MONOSPACE
                        setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.text_primary))
                        setTextIsSelectable(true)
                        setPadding(dp16, dp16, dp16, dp16)
                    }
                    val scroll = ScrollView(this).apply { addView(tv) }
                    AlertDialog.Builder(this)
                        .setTitle("诊断日志预览")
                        .setView(scroll)
                        .setPositiveButton("分享文件") { _, _ ->
                            DiagnosticsExporter.shareBundle(this, file)
                        }
                        .setNeutralButton("复制全部") { _, _ ->
                            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("PocketLX Diagnostics", text))
                            Toast.makeText(this, "已复制诊断日志", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("关闭", null)
                        .show()
                }.onFailure { err ->
                    Toast.makeText(this, "生成日志失败：${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun clearOldLogs() {
        val rootfsDir = resolveLogRootfsDir()
        executor.execute {
            val cleared = DiagnosticsExporter.clearDiagnosticsAndTempLogs(applicationContext, rootfsDir)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                Toast.makeText(
                    this,
                    if (cleared > 0) "已清理 $cleared 项旧日志" else "暂无可清理的旧日志",
                    Toast.LENGTH_SHORT
                ).show()
                refreshCrashStatus()
            }
        }
    }

    private fun repairDesktopConfig() {
        btnRepairConfig.isEnabled = false
        val rootfsManager = RootfsManager(this)
        if (!rootfsManager.isUbuntuInstalled()) {
            btnRepairConfig.isEnabled = true
            Toast.makeText(this, "尚未安装 Ubuntu 桌面，无需修复", Toast.LENGTH_SHORT).show()
            return
        }
        val aptMirror = OnboardingPrefs.resolveAptMirrorPreset(this)
        val uiScaleMode = PocketLxSettings.getUiScaleMode(this)
        val dm = resources.displayMetrics
        val scaled = DesktopResolutionScaler.compute(
            physicalWidth = dm.widthPixels,
            physicalHeight = dm.heightPixels,
            dpi = dm.densityDpi,
            uiScaleOverride = uiScaleMode.scaleOverride
        )
        executor.execute {
            val result = runCatching {
                rootfsManager.ensureUbuntuConfig(
                    aptMirror = aptMirror,
                    uiScale = scaled.uiScale,
                    xftDpi = scaled.xftDpi
                )
            }
            runOnUiThread {
                btnRepairConfig.isEnabled = true
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess {
                    markSettingsDirty()
                    Toast.makeText(this, "桌面配置已修复，重启桌面后生效", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    Toast.makeText(this, "修复失败：${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun openDesktopSwitchOnboarding() {
        if (fromMain) {
            setResult(RESULT_OK, Intent().putExtra(EXTRA_OPEN_ONBOARDING_STEP, 2))
            finish()
        } else {
            val intent = Intent(this, OnboardingActivity::class.java).apply {
                putExtra(OnboardingActivity.EXTRA_START_STEP, 2)
            }
            startActivity(intent)
        }
    }

    private fun launchOrRestartDesktop() {
        if (fromMain) {
            setResult(RESULT_OK, Intent().putExtra(EXTRA_RESTART_DESKTOP, true))
            finish()
        } else {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            finish()
        }
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }
}
