package io.github.wkbin.pocketlx

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.google.android.material.materialswitch.MaterialSwitch
import io.github.wkbin.pocketlx.container.ContainerAdapter
import io.github.wkbin.pocketlx.container.ContainerDetailActivity
import io.github.wkbin.pocketlx.container.ContainerRuntimeManager
import io.github.wkbin.pocketlx.container.ContainerStore
import io.github.wkbin.pocketlx.container.CreateContainerActivity
import io.github.wkbin.pocketlx.container.LinuxContainer
import io.github.wkbin.pocketlx.desktop.DesktopActivity
import io.github.wkbin.pocketlx.onboarding.DiagnosticsExporter
import io.github.wkbin.pocketlx.onboarding.OnboardingPrefs
import io.github.wkbin.pocketlx.rootfs.GuestArch
import io.github.wkbin.pocketlx.rootfs.MirrorConfig
import io.github.wkbin.pocketlx.settings.DesktopMenuTrigger
import io.github.wkbin.pocketlx.settings.PocketLxSettings
import io.github.wkbin.pocketlx.shell.ContainerShellActivity
import java.io.File
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "PocketLX"
        const val EXTRA_SKIP_AUTO_START = "extra_skip_auto_start"
        const val EXTRA_OPEN_TAB = "extra_open_tab"
        const val TAB_CONTAINERS = "containers"
        const val TAB_SETTINGS = "settings"

        @Volatile
        private var hasAutoStartedInProcess = false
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
    private lateinit var tvHubBrandVersion: TextView
    private lateinit var switchAutoStartLast: MaterialSwitch
    private lateinit var toggleMenuTrigger: MaterialButtonToggleGroup
    private lateinit var btnTriggerThreeFinger: MaterialButton
    private lateinit var btnTriggerButton: MaterialButton
    private lateinit var btnTriggerBoth: MaterialButton
    private lateinit var rowDefaultMirror: LinearLayout
    private lateinit var tvDefaultMirrorValue: TextView
    private lateinit var switchGlobalVerboseLog: MaterialSwitch
    private lateinit var rowGlobalDiagnostics: LinearLayout
    private lateinit var tvGlobalCrashSummary: TextView
    private lateinit var bottomNavHub: BottomNavigationView

    private var suppressSettingsListeners = false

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
        setupBottomNav()

        if (intent.getStringExtra(EXTRA_OPEN_TAB) == TAB_SETTINGS) {
            bottomNavHub.selectedItemId = R.id.nav_settings
        } else {
            bottomNavHub.selectedItemId = R.id.nav_containers
        }

        ContainerRuntimeManager.addListener(runtimeListener)
        refreshContainers()
        refreshGlobalSettingsUi()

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
        tvHubBrandVersion = findViewById(R.id.tvHubBrandVersion)
        switchAutoStartLast = findViewById(R.id.switchAutoStartLast)
        toggleMenuTrigger = findViewById(R.id.toggleMenuTrigger)
        btnTriggerThreeFinger = findViewById(R.id.btnTriggerThreeFinger)
        btnTriggerButton = findViewById(R.id.btnTriggerButton)
        btnTriggerBoth = findViewById(R.id.btnTriggerBoth)
        rowDefaultMirror = findViewById(R.id.rowDefaultMirror)
        tvDefaultMirrorValue = findViewById(R.id.tvDefaultMirrorValue)
        switchGlobalVerboseLog = findViewById(R.id.switchGlobalVerboseLog)
        rowGlobalDiagnostics = findViewById(R.id.rowGlobalDiagnostics)
        tvGlobalCrashSummary = findViewById(R.id.tvGlobalCrashSummary)
        bottomNavHub = findViewById(R.id.bottomNavHub)
    }

    private fun applyEdgeToEdgeInsets() {
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, hubRoot).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }
        val baseNavBottom = bottomNavHub.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(hubRoot) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            // Keep top/side system bar insets on hubRoot so pinned headers & scrollable content clip cleanly
            v.setPadding(bars.left, bars.top, bars.right, 0)
            bottomNavHub.setPadding(
                0,
                bottomNavHub.paddingTop,
                0,
                baseNavBottom + bars.bottom
            )
            insets
        }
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
        tvHubBrandVersion.text = "版本 $versionName · ${GuestArch.host().debianArch}"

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
                    "已切换为三指轻触屏幕呼出桌面菜单（按返回键也可呼出）",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        rowDefaultMirror.setOnClickListener { showMirrorPickerDialog() }

        switchGlobalVerboseLog.setOnCheckedChangeListener { _, checked ->
            if (suppressSettingsListeners) return@setOnCheckedChangeListener
            PocketLxSettings.setVerboseSessionLogEnabled(this, checked)
        }

        rowGlobalDiagnostics.setOnClickListener { showGlobalDiagnosticsDialog() }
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

    private fun setupBottomNav() {
        bottomNavHub.setOnItemSelectedListener { item ->
            val showContainers = item.itemId == R.id.nav_containers
            tabContainers.visibility = if (showContainers) View.VISIBLE else View.GONE
            tabSettings.visibility = if (showContainers) View.GONE else View.VISIBLE
            if (showContainers) {
                refreshContainers()
            } else {
                refreshGlobalSettingsUi()
            }
            true
        }
    }

    private fun refreshContainers() {
        val list = containerStore.listContainers()
        adapter.submitList(list)

        val runningCount = ContainerRuntimeManager.countRunning(list.map { it.id })
        tvContainersSubtitle.text = when {
            list.isEmpty() -> "共 0 个，点击右下角创建"
            runningCount == 0 -> "共 ${list.size} 个，均已停止"
            else -> "共 ${list.size} 个，$runningCount 个运行中"
        }

        val isEmpty = list.isEmpty()
        rvContainers.visibility = if (isEmpty) View.GONE else View.VISIBLE
        layoutContainersEmpty.visibility = if (isEmpty) View.VISIBLE else View.GONE
    }

    private fun refreshGlobalSettingsUi() {
        suppressSettingsListeners = true
        switchAutoStartLast.isChecked = PocketLxSettings.isAutoStartLastContainerEnabled(this)
        val trigger = PocketLxSettings.getDesktopMenuTrigger(this)
        when (trigger) {
            DesktopMenuTrigger.THREE_FINGER -> toggleMenuTrigger.check(R.id.btnTriggerThreeFinger)
            DesktopMenuTrigger.BUTTON -> toggleMenuTrigger.check(R.id.btnTriggerButton)
            DesktopMenuTrigger.BOTH -> toggleMenuTrigger.check(R.id.btnTriggerBoth)
        }
        styleMenuTriggerButtons(trigger)
        switchGlobalVerboseLog.isChecked = PocketLxSettings.isVerboseSessionLogEnabled(this)
        suppressSettingsListeners = false

        val mirrorId = OnboardingPrefs.getSelectedImageMirrorId(this)
        val preset = MirrorConfig.DEFAULT_DOWNLOAD_MIRRORS.firstOrNull { it.id == mirrorId }
            ?: MirrorConfig.DEFAULT_DOWNLOAD_MIRRORS.first()
        tvDefaultMirrorValue.text = preset.displayNameZh

        val exitSummary = DiagnosticsExporter.getRecentExitSummary(this)
        tvGlobalCrashSummary.text = exitSummary.badgeText
    }

    private fun showMirrorPickerDialog() {
        val mirrors = MirrorConfig.DEFAULT_DOWNLOAD_MIRRORS
        val labels = mirrors.map { it.displayNameZh }.toTypedArray()
        val currentId = OnboardingPrefs.getSelectedImageMirrorId(this)
        val currentIdx = mirrors.indexOfFirst { it.id == currentId }.coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle("默认下载镜像源")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                OnboardingPrefs.setSelectedImageMirrorId(this, mirrors[which].id)
                refreshGlobalSettingsUi()
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun resolvePrimaryRootfsForDiagnostics(): File {
        val lastId = PocketLxSettings.getLastContainerId(this)
        val target = lastId?.let { containerStore.getContainer(it) }
            ?: containerStore.listContainers().firstOrNull()
        return if (target != null) containerStore.rootfsDir(target.id) else File(filesDir, "containers")
    }

    private fun showGlobalDiagnosticsDialog() {
        val summary = DiagnosticsExporter.getRecentExitSummary(this)
        val actions = arrayOf(
            "查看与复制日志",
            "分享诊断文件",
            "清理旧日志",
            "前往 GitHub 反馈"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("诊断与崩溃日志")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> exportAndHandleDiagnostics(preview = true)
                    1 -> exportAndHandleDiagnostics(preview = false)
                    2 -> clearOldDiagnostics()
                    3 -> DiagnosticsExporter.openGitHubIssue(this)
                }
            }
            .setNeutralButton(summary.badgeText.take(18), null)
            .setNegativeButton("关闭", null)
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
                        .setTitle("诊断日志预览")
                        .setView(ScrollView(this).apply { addView(tv) })
                        .setPositiveButton("分享文件") { _, _ -> DiagnosticsExporter.shareBundle(this, file) }
                        .setNeutralButton("复制全部") { _, _ ->
                            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("PocketLX Diagnostics", text))
                            Toast.makeText(this, "已复制诊断日志", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("关闭", null)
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
                    if (cleared > 0) "已清理 $cleared 项旧日志" else "暂无可清理的旧日志",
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

    override fun onDestroy() {
        ContainerRuntimeManager.removeListener(runtimeListener)
        executor.shutdownNow()
        super.onDestroy()
    }
}
