package io.github.wkbin.pocketlx.onboarding

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import io.github.wkbin.pocketlx.MainActivity
import io.github.wkbin.pocketlx.R
import io.github.wkbin.pocketlx.RootfsManager
import io.github.wkbin.pocketlx.rootfs.AptMirrorPreset
import io.github.wkbin.pocketlx.rootfs.DesktopEnvironment
import io.github.wkbin.pocketlx.rootfs.MirrorConfig
import io.github.wkbin.pocketlx.rootfs.MirrorPreset
import io.github.wkbin.pocketlx.rootfs.MirrorProbeResult
import java.io.File
import java.io.InterruptedIOException
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class OnboardingActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_LAUNCH_MODE = "launch_mode"
        const val MODE_UBUNTU = "ubuntu"
        const val MODE_ALPINE = "alpine"
        const val EXTRA_START_STEP = "start_step"

        private const val TOTAL_STEPS = 3
        private const val KEY_CURRENT_STEP = "key_current_step"
        private const val KEY_PENDING_IMPORT_URI = "key_pending_import_uri"
    }

    private lateinit var rootfsManager: RootfsManager
    private val executor = Executors.newCachedThreadPool()

    private var currentStep = 1
    private var hasProbedMirrors = false
    private var userManuallySelectedMirror = false
    private var updatingMirrorSelectionInternally = false
    private var readinessDetailsExpanded = false
    private var mirrorDrawerExpanded = false
    private var lastGpuRawJson: String = ""
    private var lastGpuSummary: String = "检测中…"
    private var pendingImportUri: Uri? = null
    private var selectedDesktop: DesktopEnvironment = DesktopEnvironment.XFCE

    private val installInProgress = AtomicBoolean(false)
    private val cancelInstallFlag = AtomicBoolean(false)

    // Header
    private lateinit var tvStepIndicator: TextView
    private lateinit var progressWizard: LinearProgressIndicator
    private lateinit var scrollOnboarding: ScrollView

    // 3 step containers
    private lateinit var step1Container: View
    private lateinit var step2Container: View
    private lateinit var step3Container: View

    // Step 1: Welcome & Readiness
    private lateinit var tvReadinessIcon: TextView
    private lateinit var progressReadiness: LinearProgressIndicator
    private lateinit var tvReadinessSummary: TextView
    private lateinit var btnToggleReadinessDetails: Button
    private lateinit var llReadinessItems: LinearLayout
    private lateinit var btnStep1Recheck: Button
    private lateinit var btnStep1Continue: Button
    private lateinit var btnStep1AlpineFallback: Button

    // Step 2: Install + collapsible Mirror/Offline drawer
    private lateinit var cardDesktopXfce: MaterialCardView
    private lateinit var cardDesktopKde: MaterialCardView
    private lateinit var tvDesktopXfceTitle: TextView
    private lateinit var tvDesktopKdeTitle: TextView
    private lateinit var tvInstallSourceInfo: TextView
    private lateinit var tvInstallStage: TextView
    private lateinit var progressInstall: LinearProgressIndicator
    private lateinit var tvInstallPercent: TextView
    private lateinit var tvInstallSpeed: TextView
    private lateinit var tvInstallEta: TextView
    private lateinit var tvInstallBytes: TextView
    private lateinit var tvSha256Status: TextView
    private lateinit var btnStartInstall: Button
    private lateinit var btnCancelInstall: Button
    private lateinit var btnSkipToAlpine: Button
    private lateinit var btnToggleMirrorOptions: Button
    private lateinit var cardMirrorAdvanced: MaterialCardView
    private lateinit var tvMirrorProbeStatus: TextView
    private lateinit var btnProbeMirrors: Button
    private lateinit var rgImageMirrors: RadioGroup
    private lateinit var rbMirrorGhProxy: RadioButton
    private lateinit var rbMirrorGithub: RadioButton
    private lateinit var rbMirrorCustom: RadioButton
    private lateinit var etCustomMirrorUrl: EditText
    private lateinit var tvCustomMirrorError: TextView
    private lateinit var rgAptMirrors: RadioGroup
    private lateinit var cardInstallError: MaterialCardView
    private lateinit var tvInstallErrorDetail: TextView
    private lateinit var btnStep3Back: Button
    private lateinit var btnStep3Next: Button

    // Step 3: Ready to Launch
    private lateinit var tvStep5Summary: TextView
    private lateinit var tvStep5UbuntuHint: TextView
    private lateinit var btnLaunchUbuntu: Button
    private lateinit var btnLaunchAlpine: Button

    private val importArchiveLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            pendingImportUri = uri
            clearInstallError()
            showStep(2)
            startLocalImport(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_onboarding)

        rootfsManager = RootfsManager(this)
        bindViews()
        applyEdgeToEdgeInsets()
        setupListeners()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (currentStep > 1) {
                    if (currentStep == 2 && installInProgress.get()) {
                        cancelInstallFlag.set(true)
                        btnCancelInstall.isEnabled = false
                        tvInstallStage.text = "正在暂停…"
                    }
                    showStep(currentStep - 1)
                } else {
                    finish()
                }
            }
        })

        val savedUriString = savedInstanceState?.getString(KEY_PENDING_IMPORT_URI)
        if (!savedUriString.isNullOrBlank()) {
            pendingImportUri = Uri.parse(savedUriString)
        }
        val initialStep = savedInstanceState?.getInt(KEY_CURRENT_STEP)
            ?: intent.getIntExtra(EXTRA_START_STEP, 1)
        showStep(initialStep.coerceIn(1, TOTAL_STEPS))
        runReadinessCheck()
        // Silently probe reachable mirrors in background so Step 2 already picks the fastest one
        if (!hasProbedMirrors) {
            runMirrorProbe()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_CURRENT_STEP, currentStep)
        outState.putString(KEY_PENDING_IMPORT_URI, pendingImportUri?.toString())
    }

    private fun applyEdgeToEdgeInsets() {
        val root = findViewById<View>(R.id.onboardingRoot)
        val header = findViewById<View>(R.id.onboardingHeader)
        WindowInsetsControllerCompat(window, root).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        val baseHeaderTop = header.paddingTop
        val baseScrollBottom = scrollOnboarding.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, 0, bars.right, 0)
            header.setPadding(
                header.paddingLeft,
                baseHeaderTop + bars.top,
                header.paddingRight,
                header.paddingBottom
            )
            scrollOnboarding.setPadding(
                scrollOnboarding.paddingLeft,
                scrollOnboarding.paddingTop,
                scrollOnboarding.paddingRight,
                baseScrollBottom + bars.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    private fun bindViews() {
        tvStepIndicator = findViewById(R.id.tvStepIndicator)
        progressWizard = findViewById(R.id.progressWizard)
        scrollOnboarding = findViewById(R.id.scrollOnboarding)

        step1Container = findViewById(R.id.step1Container)
        step2Container = findViewById(R.id.step2Container)
        step3Container = findViewById(R.id.step3Container)

        tvReadinessIcon = findViewById(R.id.tvReadinessIcon)
        progressReadiness = findViewById(R.id.progressReadiness)
        tvReadinessSummary = findViewById(R.id.tvReadinessSummary)
        btnToggleReadinessDetails = findViewById(R.id.btnToggleReadinessDetails)
        llReadinessItems = findViewById(R.id.llReadinessItems)
        btnStep1Recheck = findViewById(R.id.btnStep1Recheck)
        btnStep1Continue = findViewById(R.id.btnStep1Continue)
        btnStep1AlpineFallback = findViewById(R.id.btnStep1AlpineFallback)

        cardDesktopXfce = findViewById(R.id.cardDesktopXfce)
        cardDesktopKde = findViewById(R.id.cardDesktopKde)
        tvDesktopXfceTitle = findViewById(R.id.tvDesktopXfceTitle)
        tvDesktopKdeTitle = findViewById(R.id.tvDesktopKdeTitle)
        tvInstallSourceInfo = findViewById(R.id.tvInstallSourceInfo)
        tvInstallStage = findViewById(R.id.tvInstallStage)
        progressInstall = findViewById(R.id.progressInstall)
        tvInstallPercent = findViewById(R.id.tvInstallPercent)
        tvInstallSpeed = findViewById(R.id.tvInstallSpeed)
        tvInstallEta = findViewById(R.id.tvInstallEta)
        tvInstallBytes = findViewById(R.id.tvInstallBytes)
        tvSha256Status = findViewById(R.id.tvSha256Status)
        btnStartInstall = findViewById(R.id.btnStartInstall)
        btnCancelInstall = findViewById(R.id.btnCancelInstall)
        btnSkipToAlpine = findViewById(R.id.btnSkipToAlpine)
        btnToggleMirrorOptions = findViewById(R.id.btnToggleMirrorOptions)
        cardMirrorAdvanced = findViewById(R.id.cardMirrorAdvanced)
        tvMirrorProbeStatus = findViewById(R.id.tvMirrorProbeStatus)
        btnProbeMirrors = findViewById(R.id.btnProbeMirrors)
        rgImageMirrors = findViewById(R.id.rgImageMirrors)
        rbMirrorGhProxy = findViewById(R.id.rbMirrorGhProxy)
        rbMirrorGithub = findViewById(R.id.rbMirrorGithub)
        rbMirrorCustom = findViewById(R.id.rbMirrorCustom)
        etCustomMirrorUrl = findViewById(R.id.etCustomMirrorUrl)
        tvCustomMirrorError = TextView(this).apply {
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@OnboardingActivity, R.color.accent_red))
            visibility = View.GONE
            val dp = resources.displayMetrics.density
            setPadding((4 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt(), 0)
        }
        val customParent = etCustomMirrorUrl.parent as? LinearLayout
        val customIdx = customParent?.indexOfChild(etCustomMirrorUrl) ?: -1
        if (customParent != null && customIdx >= 0) {
            customParent.addView(tvCustomMirrorError, customIdx + 1)
        }
        rgAptMirrors = findViewById(R.id.rgAptMirrors)
        cardInstallError = findViewById(R.id.cardInstallError)
        tvInstallErrorDetail = findViewById(R.id.tvInstallErrorDetail)
        btnStep3Back = findViewById(R.id.btnStep3Back)
        btnStep3Next = findViewById(R.id.btnStep3Next)

        tvStep5Summary = findViewById(R.id.tvStep5Summary)
        tvStep5UbuntuHint = findViewById(R.id.tvStep5UbuntuHint)
        btnLaunchUbuntu = findViewById(R.id.btnLaunchUbuntu)
        btnLaunchAlpine = findViewById(R.id.btnLaunchAlpine)
    }

    private fun setupListeners() {
        findViewById<Button>(R.id.btnHeaderDiagnostics).setOnClickListener {
            exportAndShowDiagnostics()
        }

        // Step 1: Welcome & Readiness
        btnStep1Recheck.setOnClickListener { runReadinessCheck() }
        btnToggleReadinessDetails.setOnClickListener {
            readinessDetailsExpanded = !readinessDetailsExpanded
            updateReadinessDetailsVisibility()
        }
        btnStep1Continue.setOnClickListener {
            if (rootfsManager.isUbuntuInstalled()) {
                showStep(3)
            } else {
                showStep(2)
            }
        }
        btnStep1AlpineFallback.setOnClickListener { showStep(3) }

        // Step 2: Install & Collapsible Mirror Drawer
        selectedDesktop = if (rootfsManager.isUbuntuInstalled()) {
            rootfsManager.getInstalledUbuntuDesktop()
        } else {
            OnboardingPrefs.getSelectedDesktop(this)
        }
        updateDesktopSelectorUi()
        cardDesktopXfce.setOnClickListener { selectDesktop(DesktopEnvironment.XFCE) }
        cardDesktopKde.setOnClickListener { selectDesktop(DesktopEnvironment.KDE) }
        initMirrorSelections()
        btnToggleMirrorOptions.setOnClickListener {
            mirrorDrawerExpanded = !mirrorDrawerExpanded
            updateMirrorDrawerVisibility()
        }
        btnProbeMirrors.setOnClickListener { runMirrorProbe(forceAutoSelect = false) }
        rgImageMirrors.setOnCheckedChangeListener { _, checkedId ->
            val id = when (checkedId) {
                R.id.rbMirrorGhProxy -> MirrorConfig.PRESET_GH_PROXY.id
                R.id.rbMirrorGithub -> MirrorConfig.PRESET_GITHUB_DIRECT.id
                R.id.rbMirrorCustom -> "custom"
                else -> OnboardingPrefs.getSelectedImageMirrorId(this)
            }
            if (!updatingMirrorSelectionInternally) {
                userManuallySelectedMirror = true
            }
            OnboardingPrefs.setSelectedImageMirrorId(this, id)
            etCustomMirrorUrl.visibility = if (checkedId == R.id.rbMirrorCustom) View.VISIBLE else View.GONE
            clearCustomMirrorError()
            clearInstallError()
            refreshStep2SourceLine()
        }
        etCustomMirrorUrl.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                OnboardingPrefs.setCustomMirrorUrl(this@OnboardingActivity, s?.toString().orEmpty())
                clearCustomMirrorError()
                refreshStep2SourceLine()
            }
        })
        rgAptMirrors.setOnCheckedChangeListener { _, checkedId ->
            val id = when (checkedId) {
                R.id.rbAptTuna -> MirrorConfig.APT_TUNA.id
                R.id.rbAptUstc -> MirrorConfig.APT_USTC.id
                R.id.rbAptAliyun -> MirrorConfig.APT_ALIYUN.id
                R.id.rbAptOfficial -> MirrorConfig.APT_OFFICIAL.id
                else -> OnboardingPrefs.getSelectedAptMirrorId(this)
            }
            OnboardingPrefs.setSelectedAptMirrorId(this, id)
            clearInstallError()
            refreshStep2SourceLine()
        }
        findViewById<Button>(R.id.btnCopyDownloadLink).setOnClickListener {
            persistCustomUrlIfNeeded()
            if (!validateCustomMirrorSelection()) return@setOnClickListener
            val preset = currentSelectedImageMirror()
            val url = MirrorConfig.buildArchiveUrl(preset, desktop = selectedDesktop)
            if (url.isBlank()) {
                showCustomMirrorError("请输入有效的 http:// 或 https:// 下载地址")
            } else {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("PocketLX Ubuntu 镜像地址", url))
                Toast.makeText(this, "已复制下载链接", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<Button>(R.id.btnImportLocalStep2).setOnClickListener {
            persistCustomUrlIfNeeded()
            importArchiveLauncher.launch(arrayOf("*/*"))
        }

        btnStartInstall.setOnClickListener {
            val uri = pendingImportUri
            if (uri != null) {
                startLocalImport(uri)
            } else {
                if (!validateCustomMirrorSelection()) {
                    mirrorDrawerExpanded = true
                    updateMirrorDrawerVisibility()
                    return@setOnClickListener
                }
                startMirrorInstall()
            }
        }
        btnCancelInstall.setOnClickListener {
            cancelInstallFlag.set(true)
            btnCancelInstall.isEnabled = false
            tvInstallStage.text = "正在暂停…"
        }
        btnSkipToAlpine.setOnClickListener {
            if (!installInProgress.get()) {
                showStep(3)
            }
        }
        findViewById<Button>(R.id.btnRetryInstall).setOnClickListener {
            val uri = pendingImportUri
            if (uri != null) {
                startLocalImport(uri)
            } else {
                startMirrorInstall()
            }
        }
        findViewById<Button>(R.id.btnSwitchMirror).setOnClickListener {
            mirrorDrawerExpanded = true
            updateMirrorDrawerVisibility()
            scrollOnboarding.post {
                scrollOnboarding.smoothScrollTo(0, cardMirrorAdvanced.top)
            }
        }
        findViewById<Button>(R.id.btnErrorImportLocal).setOnClickListener {
            importArchiveLauncher.launch(arrayOf("*/*"))
        }
        findViewById<Button>(R.id.btnErrorExportDiag).setOnClickListener {
            exportAndShowDiagnostics()
        }
        findViewById<Button>(R.id.btnErrorUseAlpine).setOnClickListener {
            showStep(3)
        }
        btnStep3Back.setOnClickListener {
            if (!installInProgress.get()) showStep(1)
        }
        btnStep3Next.setOnClickListener {
            if (!installInProgress.get()) showStep(3)
        }

        // Step 3: Ready to Launch
        btnLaunchUbuntu.setOnClickListener { finishWithMode(MODE_UBUNTU) }
        btnLaunchAlpine.setOnClickListener { finishWithMode(MODE_ALPINE) }
        findViewById<Button>(R.id.btnStep5Back).setOnClickListener { showStep(2) }
        findViewById<Button>(R.id.btnStep5Diagnostics).setOnClickListener {
            exportAndShowDiagnostics()
        }
    }

    private fun showStep(step: Int) {
        currentStep = step.coerceIn(1, TOTAL_STEPS)

        step1Container.visibility = if (currentStep == 1) View.VISIBLE else View.GONE
        step2Container.visibility = if (currentStep == 2) View.VISIBLE else View.GONE
        step3Container.visibility = if (currentStep == 3) View.VISIBLE else View.GONE

        val stepTitle = when (currentStep) {
            1 -> getString(R.string.step1_name)
            2 -> getString(R.string.step2_name)
            else -> getString(R.string.step3_name)
        }
        tvStepIndicator.text = getString(R.string.onboarding_step_format, currentStep, TOTAL_STEPS, stepTitle)
        progressWizard.setProgressCompat(currentStep, true)
        scrollOnboarding.post { scrollOnboarding.scrollTo(0, 0) }

        when (currentStep) {
            2 -> refreshStep2State()
            3 -> refreshStep3Summary()
        }
    }

    // --- Step 1: Welcome & Readiness ---

    private fun updateReadinessDetailsVisibility() {
        llReadinessItems.visibility = if (readinessDetailsExpanded) View.VISIBLE else View.GONE
        btnToggleReadinessDetails.text = getString(
            if (readinessDetailsExpanded) R.string.step1_details_hide else R.string.step1_details_show
        )
    }

    private fun runReadinessCheck() {
        btnStep1Recheck.isEnabled = false
        progressReadiness.visibility = View.VISIBLE
        tvReadinessIcon.text = "…"
        tvReadinessIcon.setTextColor(ContextCompat.getColor(this, R.color.ubuntu_orange))
        tvReadinessSummary.text = getString(R.string.step1_checking)
        tvReadinessSummary.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        llReadinessItems.removeAllViews()

        executor.execute {
            val report = ReadinessChecker.runChecks(applicationContext)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                lastGpuRawJson = report.gpuRawJson
                lastGpuSummary = report.gpuInfo.toSummary()
                progressReadiness.visibility = View.GONE
                btnStep1Recheck.isEnabled = true

                val eval = report.evaluation
                tvReadinessSummary.text = eval.summaryMessage
                val (icon, colorRes) = when {
                    eval.ubuntuReady -> "✓" to R.color.accent_green
                    eval.hasHardwareGpu -> "!" to R.color.accent_amber
                    else -> "×" to R.color.accent_red
                }
                tvReadinessIcon.text = icon
                tvReadinessIcon.setTextColor(ContextCompat.getColor(this, colorRes))
                tvReadinessSummary.setTextColor(ContextCompat.getColor(this, if (eval.ubuntuReady) R.color.text_primary else colorRes))

                renderReadinessItems(eval.items)
                // Clean by default when everything passes; auto-expand if user needs to see a warning/failure
                readinessDetailsExpanded = !eval.ubuntuReady
                updateReadinessDetailsVisibility()

                btnStep1Continue.text = when {
                    rootfsManager.isUbuntuInstalled() -> getString(R.string.step1_continue_installed)
                    eval.ubuntuReady -> getString(R.string.step1_continue)
                    else -> "继续（可查看或本地导入）"
                }
            }
        }
    }

    private fun renderReadinessItems(items: List<ReadinessChecker.ReadinessItem>) {
        llReadinessItems.removeAllViews()
        val dp = resources.displayMetrics.density
        for (item in items) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(ContextCompat.getColor(this@OnboardingActivity, R.color.bg_elevated))
                val padH = (12 * dp).toInt()
                val padV = (10 * dp).toInt()
                setPadding(padH, padV, padH, padV)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (8 * dp).toInt()
                }
            }

            val topLine = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }

            val (badgeColor, badgeText) = when (item.status) {
                ReadinessChecker.CheckStatus.PASS -> R.color.accent_green to "✓ 正常"
                ReadinessChecker.CheckStatus.WARN -> R.color.accent_amber to "! 提示"
                ReadinessChecker.CheckStatus.FAIL -> R.color.accent_red to "× 异常"
            }

            val tvBadge = TextView(this).apply {
                text = badgeText
                textSize = 12f
                setTextColor(ContextCompat.getColor(this@OnboardingActivity, badgeColor))
                setPadding(0, 0, (10 * dp).toInt(), 0)
            }
            val tvTitle = TextView(this).apply {
                text = item.title
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(this@OnboardingActivity, R.color.text_primary))
            }
            topLine.addView(tvBadge)
            topLine.addView(tvTitle)

            val tvDetail = TextView(this).apply {
                text = item.detail
                textSize = 12f
                setTextColor(ContextCompat.getColor(this@OnboardingActivity, R.color.text_secondary))
                setPadding(0, (3 * dp).toInt(), 0, 0)
            }

            row.addView(topLine)
            row.addView(tvDetail)

            if (item.remediation.isNotBlank()) {
                val tvFix = TextView(this).apply {
                    text = item.remediation
                    textSize = 11f
                    setTextColor(ContextCompat.getColor(this@OnboardingActivity, badgeColor))
                    setPadding(0, (4 * dp).toInt(), 0, 0)
                }
                row.addView(tvFix)
            }

            llReadinessItems.addView(row)
        }
    }

    // --- Step 2: Desktop Picker, Mirrors (collapsed drawer) & Install ---

    private fun selectDesktop(desktop: DesktopEnvironment) {
        if (installInProgress.get()) return
        if (selectedDesktop == desktop) return
        selectedDesktop = desktop
        OnboardingPrefs.setSelectedDesktop(this, desktop)
        pendingImportUri = null
        clearInstallError()
        updateDesktopSelectorUi()
        refreshStep2State()
    }

    private fun updateDesktopSelectorUi() {
        val density = resources.displayMetrics.density
        val orange = ContextCompat.getColor(this, R.color.ubuntu_orange)
        val subtle = ContextCompat.getColor(this, R.color.border_subtle)
        val primary = ContextCompat.getColor(this, R.color.text_primary)
        val secondary = ContextCompat.getColor(this, R.color.text_secondary)
        val selectedStrokePx = (2f * density).toInt().coerceAtLeast(2)
        val idleStrokePx = (1f * density).toInt().coerceAtLeast(1)

        val xfceSelected = selectedDesktop == DesktopEnvironment.XFCE
        cardDesktopXfce.strokeColor = if (xfceSelected) orange else subtle
        cardDesktopXfce.strokeWidth = if (xfceSelected) selectedStrokePx else idleStrokePx
        tvDesktopXfceTitle.setTextColor(if (xfceSelected) primary else secondary)

        val kdeSelected = selectedDesktop == DesktopEnvironment.KDE
        cardDesktopKde.strokeColor = if (kdeSelected) orange else subtle
        cardDesktopKde.strokeWidth = if (kdeSelected) selectedStrokePx else idleStrokePx
        tvDesktopKdeTitle.setTextColor(if (kdeSelected) primary else secondary)
    }

    private fun updateMirrorDrawerVisibility() {
        cardMirrorAdvanced.visibility = if (mirrorDrawerExpanded) View.VISIBLE else View.GONE
        btnToggleMirrorOptions.text = getString(
            if (mirrorDrawerExpanded) R.string.step2_toggle_hide else R.string.step2_toggle_show
        )
    }

    private fun initMirrorSelections() {
        val savedImageId = OnboardingPrefs.getSelectedImageMirrorId(this)
        updatingMirrorSelectionInternally = true
        when (savedImageId) {
            MirrorConfig.PRESET_GH_PROXY.id -> rgImageMirrors.check(R.id.rbMirrorGhProxy)
            MirrorConfig.PRESET_GITHUB_DIRECT.id -> rgImageMirrors.check(R.id.rbMirrorGithub)
            "custom" -> rgImageMirrors.check(R.id.rbMirrorCustom)
            MirrorConfig.PRESET_GHFAST.id -> {
                // Migrate legacy ghfast.top preference to reachable gh-proxy.com
                OnboardingPrefs.setSelectedImageMirrorId(this, MirrorConfig.PRESET_GH_PROXY.id)
                rgImageMirrors.check(R.id.rbMirrorGhProxy)
            }
            else -> rgImageMirrors.check(R.id.rbMirrorGithub)
        }
        updatingMirrorSelectionInternally = false

        etCustomMirrorUrl.setText(OnboardingPrefs.getCustomMirrorUrl(this))
        etCustomMirrorUrl.visibility = if (savedImageId == "custom") View.VISIBLE else View.GONE

        when (OnboardingPrefs.getSelectedAptMirrorId(this)) {
            MirrorConfig.APT_TUNA.id -> rgAptMirrors.check(R.id.rbAptTuna)
            MirrorConfig.APT_USTC.id -> rgAptMirrors.check(R.id.rbAptUstc)
            MirrorConfig.APT_ALIYUN.id -> rgAptMirrors.check(R.id.rbAptAliyun)
            else -> rgAptMirrors.check(R.id.rbAptOfficial)
        }
        updateMirrorDrawerVisibility()
    }

    private fun persistCustomUrlIfNeeded() {
        val custom = etCustomMirrorUrl.text.toString().trim()
        OnboardingPrefs.setCustomMirrorUrl(this, custom)
    }

    private fun showCustomMirrorError(message: String) {
        etCustomMirrorUrl.error = message
        tvCustomMirrorError.text = message
        tvCustomMirrorError.visibility = View.VISIBLE
        etCustomMirrorUrl.requestFocus()
    }

    private fun clearCustomMirrorError() {
        etCustomMirrorUrl.error = null
        tvCustomMirrorError.text = ""
        tvCustomMirrorError.visibility = View.GONE
    }

    private fun validateCustomMirrorSelection(): Boolean {
        if (rgImageMirrors.checkedRadioButtonId != R.id.rbMirrorCustom) {
            clearCustomMirrorError()
            return true
        }
        val url = etCustomMirrorUrl.text.toString().trim()
        return if (OnboardingPrefs.isValidMirrorUrl(url)) {
            clearCustomMirrorError()
            true
        } else {
            val msg = if (url.isEmpty()) {
                "请输入自定义镜像地址（http:// 或 https://）"
            } else {
                "镜像地址格式无效，请使用有效的 http:// 或 https:// 链接。"
            }
            showCustomMirrorError(msg)
            false
        }
    }

    private fun clearInstallError() {
        cardInstallError.visibility = View.GONE
        tvInstallErrorDetail.text = ""
    }

    private fun currentSelectedImageMirror(): MirrorPreset {
        persistCustomUrlIfNeeded()
        return OnboardingPrefs.resolveImageMirrorPreset(this)
    }

    private fun currentSelectedAptMirror(): AptMirrorPreset {
        return OnboardingPrefs.resolveAptMirrorPreset(this)
    }

    private fun friendlyMirrorName(preset: MirrorPreset): String = when (preset.id) {
        MirrorConfig.PRESET_GH_PROXY.id -> "国内加速 (gh-proxy.com)"
        MirrorConfig.PRESET_GITHUB_DIRECT.id -> "全球直连 (GitHub)"
        "custom" -> "自定义镜像"
        else -> preset.name
    }

    private fun friendlyAptName(apt: AptMirrorPreset): String = when (apt.id) {
        MirrorConfig.APT_TUNA.id -> "清华 TUNA"
        MirrorConfig.APT_USTC.id -> "中科大 USTC"
        MirrorConfig.APT_ALIYUN.id -> "阿里云"
        else -> "Ubuntu 官方"
    }

    private fun refreshStep2SourceLine() {
        val apt = currentSelectedAptMirror()
        val uri = pendingImportUri
        val text = if (uri != null) {
            "本地镜像导入：${uri.lastPathSegment ?: uri}\n软件源：${friendlyAptName(apt)}"
        } else {
            val mirror = currentSelectedImageMirror()
            if (mirror.id == "custom") {
                val urlDisplay = if (OnboardingPrefs.isValidMirrorUrl(mirror.baseUrl)) {
                    MirrorConfig.buildArchiveUrl(mirror, desktop = selectedDesktop)
                } else {
                    "未填写有效地址"
                }
                "当前下载源：自定义镜像（$urlDisplay）\n软件源：${friendlyAptName(apt)}"
            } else {
                "桌面：${selectedDesktop.shortName} · 下载源：${friendlyMirrorName(mirror)} · 软件源：${friendlyAptName(apt)}"
            }
        }
        tvInstallSourceInfo.text = text
    }

    private fun runMirrorProbe(forceAutoSelect: Boolean = true) {
        hasProbedMirrors = true
        btnProbeMirrors.isEnabled = false
        tvMirrorProbeStatus.text = getString(R.string.step2_probing)
        tvMirrorProbeStatus.setTextColor(ContextCompat.getColor(this, R.color.ubuntu_orange))

        // Exclude dead ghfast.top from active UI probing while keeping MirrorConfig constant intact
        val activeMirrors = listOf(MirrorConfig.PRESET_GH_PROXY, MirrorConfig.PRESET_GITHUB_DIRECT)

        executor.execute {
            val results = MirrorConfig.probeMirrors(
                presets = activeMirrors,
                timeoutMs = 5_000,
                desktop = selectedDesktop
            )
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                btnProbeMirrors.isEnabled = true
                updateMirrorLabelsWithProbe(results)

                val best = results.firstOrNull { it.reachable }
                if (best != null) {
                    val isCustom = rgImageMirrors.checkedRadioButtonId == R.id.rbMirrorCustom
                    if (forceAutoSelect && !userManuallySelectedMirror && !isCustom) {
                        updatingMirrorSelectionInternally = true
                        when (best.preset.id) {
                            MirrorConfig.PRESET_GH_PROXY.id -> rgImageMirrors.check(R.id.rbMirrorGhProxy)
                            MirrorConfig.PRESET_GITHUB_DIRECT.id -> rgImageMirrors.check(R.id.rbMirrorGithub)
                        }
                        updatingMirrorSelectionInternally = false
                        OnboardingPrefs.setSelectedImageMirrorId(this, best.preset.id)
                    }
                    tvMirrorProbeStatus.text = "已测速：最快为 ${friendlyMirrorName(best.preset)}（${best.latencyMs} ms）"
                    tvMirrorProbeStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
                    refreshStep2SourceLine()
                } else {
                    tvMirrorProbeStatus.text = "暂时无法连接内置下载源，可使用自定义链接或导入本地镜像。"
                    tvMirrorProbeStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
                }
            }
        }
    }

    private fun updateMirrorLabelsWithProbe(results: List<MirrorProbeResult>) {
        val byId = results.associateBy { it.preset.id }
        fun formatLabel(base: String, id: String): String {
            val r = byId[id] ?: return base
            return if (r.reachable) {
                "$base · ${r.latencyMs} ms"
            } else {
                "$base · 不可达"
            }
        }
        rbMirrorGhProxy.text = formatLabel(getString(R.string.step2_mirror_gh_proxy), MirrorConfig.PRESET_GH_PROXY.id)
        rbMirrorGithub.text = formatLabel(getString(R.string.step2_mirror_github), MirrorConfig.PRESET_GITHUB_DIRECT.id)
    }

    private fun refreshStep2State() {
        refreshStep2SourceLine()

        if (!installInProgress.get()) {
            val alreadyInstalled = rootfsManager.isUbuntuInstalled()
            val installedDesktop = rootfsManager.getInstalledUbuntuDesktop()
            btnStep3Next.isEnabled = alreadyInstalled
            updateDesktopSelectorUi()
            if (alreadyInstalled && installedDesktop == selectedDesktop && cardInstallError.visibility != View.VISIBLE) {
                tvInstallStage.text = "Ubuntu 24.04 ${selectedDesktop.shortName} 已安装完成，可直接进入。"
                progressInstall.setProgressCompat(100, false)
                tvInstallPercent.text = "100%"
                tvSha256Status.text = "完整性校验：已通过"
                tvSha256Status.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
                btnStartInstall.text = "重新安装 / 更新 ${selectedDesktop.shortName}"
            } else if (alreadyInstalled && installedDesktop != selectedDesktop && cardInstallError.visibility != View.VISIBLE) {
                tvInstallStage.text = "当前已安装 ${installedDesktop.shortName}，点击下方可切换并安装 ${selectedDesktop.shortName} 桌面。"
                progressInstall.setProgressCompat(0, false)
                tvInstallPercent.text = getString(R.string.step3_percent_default)
                tvInstallSpeed.text = getString(R.string.step3_speed_default)
                tvInstallEta.text = getString(R.string.step3_eta_default)
                tvInstallBytes.text = getString(R.string.step3_bytes_default)
                tvSha256Status.text = getString(R.string.step3_sha_pending)
                tvSha256Status.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                btnStartInstall.text = "下载并切换为 ${selectedDesktop.shortName}"
            } else if (!alreadyInstalled) {
                if (cardInstallError.visibility != View.VISIBLE) {
                    tvInstallStage.text = getString(R.string.step3_stage_idle)
                    progressInstall.setProgressCompat(0, false)
                    tvInstallPercent.text = getString(R.string.step3_percent_default)
                    tvInstallSpeed.text = getString(R.string.step3_speed_default)
                    tvInstallEta.text = getString(R.string.step3_eta_default)
                    tvInstallBytes.text = getString(R.string.step3_bytes_default)
                    tvSha256Status.text = getString(R.string.step3_sha_pending)
                    tvSha256Status.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                }
                btnStartInstall.text = "开始下载并安装 ${selectedDesktop.shortName}"
            }
        }
    }

    private fun startMirrorInstall() {
        if (installInProgress.get()) return
        val mirror = currentSelectedImageMirror()
        val aptMirror = currentSelectedAptMirror()
        if (mirror.baseUrl.isBlank() ||
            (mirror.id == "custom" && !OnboardingPrefs.isValidMirrorUrl(mirror.baseUrl))
        ) {
            showInstallError("下载地址为空或格式无效，请展开「下载源与本地导入」更换镜像。")
            return
        }

        val targetDesktop = selectedDesktop
        beginInstallUi("正在连接 ${friendlyMirrorName(mirror)}（${targetDesktop.shortName}）…")
        executor.execute {
            try {
                rootfsManager.installUbuntuFromMirror(
                    mirror = mirror,
                    aptMirror = aptMirror,
                    desktop = targetDesktop,
                    isCancelled = { cancelInstallFlag.get() }
                ) { progress ->
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            updateTransferUi(progress)
                        }
                    }
                }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        onInstallSuccess(shaVerified = true)
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val wasCancelled = t is InterruptedIOException || cancelInstallFlag.get()
                        if (wasCancelled && currentStep != 2) {
                            resetInstallUiCancelledOffStep()
                        } else {
                            val msg = if (wasCancelled) {
                                "下载已暂停，点击「重试下载」可断点续传。"
                            } else {
                                t.message ?: t.javaClass.simpleName
                            }
                            showInstallError(msg)
                        }
                    }
                }
            }
        }
    }

    private fun startLocalImport(uri: Uri) {
        if (installInProgress.get()) return
        val aptMirror = currentSelectedAptMirror()
        beginInstallUi("正在准备导入本地镜像…")
        executor.execute {
            try {
                rootfsManager.importUbuntuFromUri(
                    uri = uri,
                    aptMirror = aptMirror,
                    isCancelled = { cancelInstallFlag.get() }
                ) { progress ->
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            updateTransferUi(progress)
                        }
                    }
                }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        onInstallSuccess(shaVerified = false)
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val wasCancelled = t is InterruptedIOException || cancelInstallFlag.get()
                        if (wasCancelled && currentStep != 2) {
                            resetInstallUiCancelledOffStep()
                        } else {
                            showInstallError(t.message ?: t.javaClass.simpleName)
                        }
                    }
                }
            }
        }
    }

    private fun beginInstallUi(initialStage: String) {
        installInProgress.set(true)
        cancelInstallFlag.set(false)
        cardInstallError.visibility = View.GONE
        btnStartInstall.isEnabled = false
        btnCancelInstall.visibility = View.VISIBLE
        btnCancelInstall.isEnabled = true
        btnSkipToAlpine.isEnabled = false
        btnStep3Back.isEnabled = false
        btnStep3Next.isEnabled = false
        tvInstallStage.text = initialStage
        progressInstall.setProgressCompat(0, false)
        tvInstallPercent.text = "0%"
        tvInstallSpeed.text = "0.0 MB/s"
        tvInstallEta.text = "预计 --"
        tvInstallBytes.text = "0 MB / --"
        tvSha256Status.text = getString(R.string.step3_sha_pending)
        tvSha256Status.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
    }

    private fun localizeStage(stage: String): String {
        val lower = stage.lowercase(Locale.US)
        return when {
            lower.contains("fetching sha-256") -> "正在获取镜像校验信息…"
            lower.contains("verifying cached") -> "正在校验本地缓存镜像…"
            lower.contains("verifying sha-256") -> "正在校验镜像完整性…"
            lower.contains("computing archive") -> "正在计算镜像校验值…"
            lower.contains("downloading") -> "正在下载 Ubuntu 24.04 系统镜像…"
            lower.contains("copying local") -> "正在读取本地镜像文件…"
            lower.contains("extracting") -> "正在高速解压安装系统…"
            lower.contains("configuring") -> "正在配置中文与软件源…"
            lower.contains("finalizing") -> "正在完成最后准备…"
            lower.contains("ready") -> "Ubuntu 24.04 安装完成"
            else -> stage
        }
    }

    private fun updateTransferUi(p: RootfsManager.TransferProgress) {
        tvInstallStage.text = localizeStage(p.stage)
        val pct = p.percent.coerceIn(0, 100)
        progressInstall.setProgressCompat(pct, true)
        tvInstallPercent.text = "$pct%"

        val mbPerSec = p.bytesPerSecond / (1024.0 * 1024.0)
        tvInstallSpeed.text = String.format(Locale.US, "%.1f MB/s", mbPerSec)

        val etaText = if (p.totalBytes > 0L && p.bytesPerSecond > 0L && p.bytesProcessed < p.totalBytes) {
            val remSec = ((p.totalBytes - p.bytesProcessed) / p.bytesPerSecond).coerceAtLeast(1L)
            formatDuration(remSec)
        } else {
            "--"
        }
        tvInstallEta.text = "预计 $etaText"

        val processedStr = ReadinessChecker.formatBytes(p.bytesProcessed)
        val totalStr = if (p.totalBytes > 0L) ReadinessChecker.formatBytes(p.totalBytes) else "--"
        tvInstallBytes.text = "$processedStr / $totalStr"

        val stageLower = p.stage.lowercase(Locale.US)
        when {
            stageLower.contains("verifying") -> {
                tvSha256Status.text = "完整性校验：校验中…"
                tvSha256Status.setTextColor(ContextCompat.getColor(this, R.color.ubuntu_orange))
            }
            stageLower.contains("extracting") -> {
                tvSha256Status.text = if (pendingImportUri != null) {
                    "完整性校验：已记录本地镜像校验值"
                } else {
                    "完整性校验：已通过"
                }
                tvSha256Status.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
            }
        }
    }

    private fun onInstallSuccess(shaVerified: Boolean) {
        installInProgress.set(false)
        btnStartInstall.isEnabled = true
        btnStartInstall.text = getString(R.string.step3_reinstall)
        btnCancelInstall.visibility = View.GONE
        btnSkipToAlpine.isEnabled = true
        btnStep3Back.isEnabled = true
        btnStep3Next.isEnabled = true
        cardInstallError.visibility = View.GONE

        progressInstall.setProgressCompat(100, true)
        tvInstallPercent.text = "100%"
        tvInstallEta.text = "已完成"
        tvInstallStage.text = "Ubuntu 24.04 ${selectedDesktop.shortName} 桌面安装完成！"
        tvSha256Status.text = if (shaVerified) {
            "完整性校验：已通过"
        } else {
            "完整性校验：已记录本地镜像校验值"
        }
        tvSha256Status.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
    }

    private fun resetInstallUiCancelledOffStep() {
        installInProgress.set(false)
        btnStartInstall.isEnabled = true
        btnCancelInstall.visibility = View.GONE
        btnCancelInstall.isEnabled = true
        btnSkipToAlpine.isEnabled = true
        btnStep3Back.isEnabled = true
        btnStep3Next.isEnabled = rootfsManager.isUbuntuInstalled()
        clearInstallError()
        tvInstallStage.text = getString(R.string.step3_stage_idle)
    }

    private fun showInstallError(message: String) {
        installInProgress.set(false)
        btnStartInstall.isEnabled = true
        btnCancelInstall.visibility = View.GONE
        btnSkipToAlpine.isEnabled = true
        btnStep3Back.isEnabled = true
        btnStep3Next.isEnabled = rootfsManager.isUbuntuInstalled()

        cardInstallError.visibility = View.VISIBLE
        tvInstallErrorDetail.text = message
        tvInstallStage.text = "安装已中断"
        if (message.contains("SHA-256", ignoreCase = true)) {
            tvSha256Status.text = "完整性校验：未通过"
            tvSha256Status.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
        }
    }

    private fun formatDuration(seconds: Long): String {
        val hrs = seconds / 3600L
        val mins = (seconds % 3600L) / 60L
        val secs = seconds % 60L
        return if (hrs > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hrs, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }

    // --- Step 3: Summary & Launch ---

    private fun refreshStep3Summary() {
        val ubuntuInstalled = rootfsManager.isUbuntuInstalled()
        val alpineInstalled = rootfsManager.isInstalled()
        val mirror = currentSelectedImageMirror()
        val apt = currentSelectedAptMirror()

        val installedDesktop = rootfsManager.getInstalledUbuntuDesktop()
        tvStep5Summary.text = buildString {
            appendLine("桌面系统：Ubuntu 24.04 ${installedDesktop.shortName}（${if (ubuntuInstalled) "已安装" else "未安装"}）")
            appendLine("命令行环境：Alpine 3.21（${if (alpineInstalled) "已安装" else "按需自动下载"}）")
            appendLine("图形加速：$lastGpuSummary")
            appendLine("镜像下载源：${friendlyMirrorName(mirror)}")
            append("软件源：${friendlyAptName(apt)}")
        }

        btnLaunchUbuntu.isEnabled = ubuntuInstalled
        tvStep5UbuntuHint.visibility = if (ubuntuInstalled) View.GONE else View.VISIBLE
    }

    private fun finishWithMode(mode: String) {
        OnboardingPrefs.setCompleted(this, true)
        val resultIntent = Intent().putExtra(EXTRA_LAUNCH_MODE, mode)
        setResult(RESULT_OK, resultIntent)
        if (callingActivity == null && isTaskRoot) {
            val mainIntent = Intent(this, MainActivity::class.java).apply {
                putExtra(EXTRA_LAUNCH_MODE, mode)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(mainIntent)
        }
        finish()
    }

    // --- Diagnostics Export Dialog ---

    private fun exportAndShowDiagnostics() {
        val targetRootfs: File = if (rootfsManager.ubuntuRootfsDir.exists()) {
            rootfsManager.ubuntuRootfsDir
        } else {
            rootfsManager.rootfsDir
        }
        executor.execute {
            val gpuJson = lastGpuRawJson.ifBlank {
                ReadinessChecker.probeHardwareGpu().second
            }
            val result = DiagnosticsExporter.exportBundle(applicationContext, targetRootfs, gpuJson)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { file ->
                    val location = DiagnosticsExporter.getDisplayLocation(file)
                    MaterialAlertDialogBuilder(this)
                        .setTitle("诊断报告已保存")
                        .setMessage("已保存至：\n$location\n\n包含运行日志、GPU 信息、系统状态与桌面启动日志。")
                        .setPositiveButton("分享") { _, _ ->
                            DiagnosticsExporter.shareBundle(this, file)
                        }
                        .setNeutralButton("复制") { _, _ ->
                            val copied = DiagnosticsExporter.copyReportToClipboard(this, file)
                            Toast.makeText(
                                this,
                                if (copied) "已复制到剪贴板" else "复制失败",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        .setNegativeButton("反馈问题") { _, _ ->
                            DiagnosticsExporter.openGitHubIssue(this)
                        }
                        .show()
                }.onFailure { err ->
                    Toast.makeText(
                        this,
                        "导出诊断失败：${err.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    override fun onDestroy() {
        cancelInstallFlag.set(true)
        executor.shutdownNow()
        super.onDestroy()
    }
}
