package io.github.wkbin.pocketlx.apps

import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.HorizontalScrollView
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
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import io.github.wkbin.pocketlx.PocketLxSession
import io.github.wkbin.pocketlx.R
import io.github.wkbin.pocketlx.RootfsManager
import io.github.wkbin.pocketlx.container.ContainerStore
import io.github.wkbin.pocketlx.container.LinuxContainer
import io.github.wkbin.pocketlx.network.ContainerNetworkConfigHelper
import io.github.wkbin.pocketlx.root.RootEngineManager
import io.github.wkbin.pocketlx.settings.PocketLxSettings
import io.github.wkbin.pocketlx.shortcuts.AppShortcutManager
import io.github.wkbin.pocketlx.shortcuts.DesktopEntryScanner
import io.github.wkbin.pocketlx.storage.SharedStorageHelper
import io.github.wkbin.pocketlx.ui.AdaptiveLayout
import java.io.File

class AppCenterActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CONTAINER_ID = "extra_container_id"
    }

    private lateinit var containerStore: ContainerStore
    private lateinit var rootfsManager: RootfsManager
    private lateinit var container: LinuxContainer
    private lateinit var rootfsDir: File

    private lateinit var appCenterRoot: LinearLayout
    private lateinit var appCenterTopBar: LinearLayout
    private lateinit var scrollAppCategoryChips: HorizontalScrollView
    private lateinit var tvAppCenterSubtitle: TextView
    private lateinit var chipGroupAppCategory: ChipGroup
    private lateinit var layoutAppCatalogList: LinearLayout

    private var selectedCategory: AppCategory? = null
    private var activeSession: PocketLxSession? = null
    private var activeDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_app_center)

        containerStore = ContainerStore(this)
        rootfsManager = RootfsManager(this)
        val cid = intent.getStringExtra(EXTRA_CONTAINER_ID).orEmpty()
        val resolved = containerStore.getContainer(cid)
        if (resolved == null) {
            Toast.makeText(this, R.string.shell_no_container, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        container = resolved
        rootfsDir = containerStore.rootfsDir(container.id)

        appCenterRoot = findViewById(R.id.appCenterRoot)
        appCenterTopBar = findViewById(R.id.appCenterTopBar)
        scrollAppCategoryChips = findViewById(R.id.scrollAppCategoryChips)
        tvAppCenterSubtitle = findViewById(R.id.tvAppCenterSubtitle)
        chipGroupAppCategory = findViewById(R.id.chipGroupAppCategory)
        layoutAppCatalogList = findViewById(R.id.layoutAppCatalogList)

        applyEdgeToEdgeInsets()
        applyAdaptiveLayout()
        findViewById<ImageButton>(R.id.btnAppCenterBack).setOnClickListener { finish() }
        tvAppCenterSubtitle.text = "${container.name} · ${container.localizedSubtitle(this)}"

        chipGroupAppCategory.setOnCheckedStateChangeListener { _, checkedIds ->
            selectedCategory = when (checkedIds.firstOrNull()) {
                R.id.chipAppDev -> AppCategory.DEV
                R.id.chipAppOffice -> AppCategory.OFFICE_MEDIA
                R.id.chipAppSystem -> AppCategory.CHINESE_SYSTEM
                else -> null
            }
            renderCatalog()
        }

        renderCatalog()
    }

    private fun applyEdgeToEdgeInsets() {
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, appCenterRoot).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }
        val baseTop = appCenterTopBar.paddingTop
        val baseBottom = layoutAppCatalogList.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(appCenterRoot) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, 0, bars.right, 0)
            appCenterTopBar.setPadding(
                appCenterTopBar.paddingLeft,
                baseTop + bars.top,
                appCenterTopBar.paddingRight,
                appCenterTopBar.paddingBottom
            )
            layoutAppCatalogList.setPadding(
                layoutAppCatalogList.paddingLeft,
                layoutAppCatalogList.paddingTop,
                layoutAppCatalogList.paddingRight,
                baseBottom + bars.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(appCenterRoot)
    }

    private fun applyAdaptiveLayout(config: Configuration = resources.configuration) {
        val mode = AdaptiveLayout.classify(config)
        AdaptiveLayout.applyCenteredHorizontalPadding(
            view = appCenterTopBar,
            config = config,
            mode = mode,
            phonePaddingDp = 16,
            tabletMaxWidthDp = 1160,
            tabletMinPaddingDp = 24
        )
        AdaptiveLayout.applyCenteredHorizontalPadding(
            view = scrollAppCategoryChips,
            config = config,
            mode = mode,
            phonePaddingDp = 20,
            tabletMaxWidthDp = 1160,
            tabletMinPaddingDp = 28
        )
        AdaptiveLayout.applyCenteredHorizontalPadding(
            view = layoutAppCatalogList,
            config = config,
            mode = mode,
            phonePaddingDp = 20,
            tabletMaxWidthDp = 1160,
            tabletMinPaddingDp = 28
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyAdaptiveLayout(newConfig)
        renderCatalog()
        ViewCompat.requestApplyInsets(appCenterRoot)
    }

    private fun renderCatalog() {
        val isZh = PocketLxSettings.isChineseLocale(this)
        val apps = LinuxAppCatalog.appsForDistro(container.distro, selectedCategory)
        layoutAppCatalogList.removeAllViews()
        val inflater = LayoutInflater.from(this)
        val config = resources.configuration
        val cols = AdaptiveLayout.appCenterGridColumns(
            config.smallestScreenWidthDp,
            config.screenWidthDp
        )

        if (cols <= 1) {
            val gapPx = (3f * resources.displayMetrics.density).toInt().coerceAtLeast(1)
            apps.forEachIndexed { idx, spec ->
                val row = inflater.inflate(R.layout.item_app_catalog_card, layoutAppCatalogList, false)
                val bgRes = when {
                    apps.size == 1 -> R.drawable.bg_m3_group_single
                    idx == 0 -> R.drawable.bg_m3_group_top
                    idx == apps.lastIndex -> R.drawable.bg_m3_group_bottom
                    else -> R.drawable.bg_m3_group_mid
                }
                row.setBackgroundResource(bgRes)
                if (idx > 0) {
                    (row.layoutParams as? LinearLayout.LayoutParams)?.let {
                        it.topMargin = gapPx
                        row.layoutParams = it
                    }
                }
                bindAppCard(row, spec, isZh)
                layoutAppCatalogList.addView(row)
            }
            return
        }

        val gapPx = AdaptiveLayout.dpToPx(layoutAppCatalogList, 12)
        apps.chunked(cols).forEachIndexed { rowIdx, rowSpecs ->
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                isBaselineAligned = false
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = if (rowIdx > 0) gapPx else 0
                }
            }
            for (colIdx in 0 until cols) {
                val spec = rowSpecs.getOrNull(colIdx)
                if (spec != null) {
                    val card = inflater.inflate(R.layout.item_app_catalog_card, rowLayout, false)
                    card.setBackgroundResource(R.drawable.bg_m3_group_single)
                    card.layoutParams = LinearLayout.LayoutParams(
                        0,
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        1f
                    ).apply {
                        marginEnd = if (colIdx < cols - 1) gapPx else 0
                    }
                    val tvDesc = card.findViewById<TextView>(R.id.tvAppDesc)
                    (tvDesc.layoutParams as? LinearLayout.LayoutParams)?.let { descLp ->
                        descLp.height = 0
                        descLp.weight = 1f
                        tvDesc.layoutParams = descLp
                    }
                    bindAppCard(card, spec, isZh)
                    rowLayout.addView(card)
                } else {
                    val spacer = View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, 1, 1f).apply {
                            marginEnd = if (colIdx < cols - 1) gapPx else 0
                        }
                    }
                    rowLayout.addView(spacer)
                }
            }
            layoutAppCatalogList.addView(rowLayout)
        }
    }

    private fun bindAppCard(row: View, spec: LinuxAppSpec, isZh: Boolean) {
        val tvName = row.findViewById<TextView>(R.id.tvAppName)
        val tvBadge = row.findViewById<TextView>(R.id.tvAppInstalledBadge)
        val tvDesc = row.findViewById<TextView>(R.id.tvAppDesc)
        val btnAction = row.findViewById<MaterialButton>(R.id.btnAppAction)
        val btnPin = row.findViewById<MaterialButton>(R.id.btnAppPin)

        val installed = spec.isInstalled(rootfsDir)
        tvName.text = spec.localizedName(isZh)
        tvDesc.text = spec.localizedDesc(isZh)
        tvBadge.visibility = if (installed) View.VISIBLE else View.GONE
        if (installed) {
            tvBadge.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.badge_ok_bg)
            )
        }

        if (installed) {
            btnAction.setText(R.string.apps_btn_uninstall)
            btnAction.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.m3_secondary_pill)
            )
            btnAction.setTextColor(ContextCompat.getColor(this, R.color.m3_on_secondary_pill))
            btnAction.setOnClickListener { runAppCommand(spec, install = false) }
        } else {
            btnAction.setText(R.string.apps_btn_install)
            btnAction.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.m3_primary_pill)
            )
            btnAction.setTextColor(ContextCompat.getColor(this, R.color.m3_on_primary_pill))
            btnAction.setOnClickListener { runAppCommand(spec, install = true) }
        }

        if (installed && container.hasDesktop() && spec.desktopFileHint != null) {
            btnPin.visibility = View.VISIBLE
            btnPin.setOnClickListener {
                val entries = DesktopEntryScanner.scan(rootfsDir, isZh)
                val matched = entries.firstOrNull {
                    it.id.contains(spec.desktopFileHint, ignoreCase = true)
                }
                if (matched != null) {
                    val ok = AppShortcutManager.pinShortcut(
                        context = this,
                        container = container,
                        label = matched.name,
                        execCommand = matched.execCommand,
                        iconFile = matched.iconFile,
                        terminalApp = matched.terminal
                    )
                    Toast.makeText(
                        this,
                        if (ok) R.string.shortcuts_pin_sent else R.string.shortcuts_pin_unsupported,
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(this, R.string.shortcuts_desktop_not_found, Toast.LENGTH_SHORT).show()
                }
            }
        } else {
            btnPin.visibility = View.GONE
        }
    }

    private fun runAppCommand(spec: LinuxAppSpec, install: Boolean) {
        val isZh = PocketLxSettings.isChineseLocale(this)
        val cmd = if (install) spec.installCommand else spec.uninstallCommand
        val title = if (install) {
            getString(R.string.apps_installing_title, spec.localizedName(isZh))
        } else {
            getString(R.string.apps_uninstalling_title, spec.localizedName(isZh))
        }

        val d = resources.displayMetrics.density
        val pad = (16f * d).toInt()
        val progress = LinearProgressIndicator(this).apply {
            isIndeterminate = true
            setIndicatorColor(ContextCompat.getColor(this@AppCenterActivity, R.color.m3_primary_pill))
            trackColor = ContextCompat.getColor(this@AppCenterActivity, R.color.progress_track)
        }
        val tvLog = TextView(this).apply {
            text = "$cmd\n\n"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(ContextCompat.getColor(this@AppCenterActivity, R.color.shell_console_text))
            setBackgroundColor(ContextCompat.getColor(this@AppCenterActivity, R.color.shell_console_bg))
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
                activeSession?.stop()
                dlg.dismiss()
            }
            .create()
        activeDialog = dialog
        dialog.show()

        val logBuf = StringBuilder("$ ").append(spec.id).append("\n")
        val effectiveEngine = RootEngineManager.resolveEffectiveEngine(this, container.engine)
        val session = PocketLxSession(
            loaderPath = rootfsManager.loaderFile.absolutePath,
            rootfsPath = rootfsDir.absolutePath,
            engine = effectiveEngine,
            rootHelperPath = rootfsManager.rootHelperFile.absolutePath,
            suPath = RootEngineManager.findSuBinary(),
            pid1UseSystemd = container.pid1UseSystemd
        )
        activeSession = session

        val sharedDir = SharedStorageHelper.resolveHostSharedDir(this, container.sharedStorageEnabled)
        val baseEnv = linkedMapOf(
            "HOME" to "/root",
            "USER" to "root",
            "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "DEBIAN_FRONTEND" to "noninteractive",
            "LANG" to "C.UTF-8"
        )
        val baseCmdEnv = PocketLxSession.buildCommandEnv(
            baseEnv = baseEnv,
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
                args = arrayOf("-c", cmd),
                env = baseCmdEnv,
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
                        activeSession = null
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        progress.isIndeterminate = false
                        progress.progress = 100
                        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setText(R.string.action_close)
                        val statusMsg = if (code == 0) {
                            getString(R.string.apps_done_ok)
                        } else {
                            getString(R.string.apps_done_err, code)
                        }
                        logBuf.append("\n").append(statusMsg).append("\n")
                        tvLog.text = logBuf.toString()
                        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
                        renderCatalog()
                    }
                },
                targetRootfsPath = rootfsDir.absolutePath
            )

            if (!ok) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    progress.isIndeterminate = false
                    dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setText(R.string.action_close)
                    tvLog.text = "Failed to spawn package manager session."
                }
            }
        }, "PocketLX-AppCenter-Launch").apply {
            isDaemon = true
            start()
        }
    }

    override fun onDestroy() {
        activeSession?.stop()
        activeSession = null
        activeDialog?.dismiss()
        activeDialog = null
        super.onDestroy()
    }
}
