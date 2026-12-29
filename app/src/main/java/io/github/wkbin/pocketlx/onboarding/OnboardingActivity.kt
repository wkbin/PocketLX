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
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import io.github.wkbin.pocketlx.MainActivity
import io.github.wkbin.pocketlx.R
import io.github.wkbin.pocketlx.RootfsManager
import io.github.wkbin.pocketlx.rootfs.AptMirrorPreset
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

        private const val TOTAL_STEPS = 5
        private const val KEY_CURRENT_STEP = "key_current_step"
        private const val KEY_PENDING_IMPORT_URI = "key_pending_import_uri"
    }

    private lateinit var rootfsManager: RootfsManager
    private val executor = Executors.newCachedThreadPool()

    private var currentStep = 1
    private var hasProbedMirrors = false
    private var lastGpuRawJson: String = ""
    private var lastGpuSummary: String = "Checking…"
    private var pendingImportUri: Uri? = null

    private val installInProgress = AtomicBoolean(false)
    private val cancelInstallFlag = AtomicBoolean(false)

    // Header
    private lateinit var tvStepIndicator: TextView
    private lateinit var progressWizard: LinearProgressIndicator
    private lateinit var scrollOnboarding: ScrollView

    // Step containers
    private lateinit var step1Container: View
    private lateinit var step2Container: View
    private lateinit var step3Container: View
    private lateinit var step4Container: View
    private lateinit var step5Container: View

    // Step 1 views
    private lateinit var progressReadiness: LinearProgressIndicator
    private lateinit var tvReadinessSummary: TextView
    private lateinit var llReadinessItems: LinearLayout
    private lateinit var btnStep1Recheck: Button
    private lateinit var btnStep1Continue: Button
    private lateinit var btnStep1AlpineFallback: Button

    // Step 2 views
    private lateinit var tvMirrorProbeStatus: TextView
    private lateinit var btnProbeMirrors: Button
    private lateinit var rgImageMirrors: RadioGroup
    private lateinit var rbMirrorGhProxy: RadioButton
    private lateinit var rbMirrorGhfast: RadioButton
    private lateinit var rbMirrorGithub: RadioButton
    private lateinit var rbMirrorCustom: RadioButton
    private lateinit var etCustomMirrorUrl: EditText
    private lateinit var tvCustomMirrorError: TextView
    private lateinit var rgAptMirrors: RadioGroup
    private lateinit var rbAptTuna: RadioButton
    private lateinit var rbAptUstc: RadioButton
    private lateinit var rbAptAliyun: RadioButton
    private lateinit var rbAptOfficial: RadioButton

    // Step 3 views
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
    private lateinit var cardInstallError: MaterialCardView
    private lateinit var tvInstallErrorDetail: TextView
    private lateinit var btnStep3Back: Button
    private lateinit var btnStep3Next: Button

    // Step 5 views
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
            showStep(3)
            startLocalImport(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_onboarding)

        rootfsManager = RootfsManager(this)
        bindViews()
        setupListeners()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (currentStep > 1) {
                    if (currentStep == 3 && installInProgress.get()) {
                        cancelInstallFlag.set(true)
                        btnCancelInstall.isEnabled = false
                        tvInstallStage.text = "Cancelling…"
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
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_CURRENT_STEP, currentStep)
        outState.putString(KEY_PENDING_IMPORT_URI, pendingImportUri?.toString())
    }

    private fun bindViews() {
        tvStepIndicator = findViewById(R.id.tvStepIndicator)
        progressWizard = findViewById(R.id.progressWizard)
        scrollOnboarding = findViewById(R.id.scrollOnboarding)

        step1Container = findViewById(R.id.step1Container)
        step2Container = findViewById(R.id.step2Container)
        step3Container = findViewById(R.id.step3Container)
        step4Container = findViewById(R.id.step4Container)
        step5Container = findViewById(R.id.step5Container)

        progressReadiness = findViewById(R.id.progressReadiness)
        tvReadinessSummary = findViewById(R.id.tvReadinessSummary)
        llReadinessItems = findViewById(R.id.llReadinessItems)
        btnStep1Recheck = findViewById(R.id.btnStep1Recheck)
        btnStep1Continue = findViewById(R.id.btnStep1Continue)
        btnStep1AlpineFallback = findViewById(R.id.btnStep1AlpineFallback)

        tvMirrorProbeStatus = findViewById(R.id.tvMirrorProbeStatus)
        btnProbeMirrors = findViewById(R.id.btnProbeMirrors)
        rgImageMirrors = findViewById(R.id.rgImageMirrors)
        rbMirrorGhProxy = findViewById(R.id.rbMirrorGhProxy)
        rbMirrorGhfast = findViewById(R.id.rbMirrorGhfast)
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
        rbAptTuna = findViewById(R.id.rbAptTuna)
        rbAptUstc = findViewById(R.id.rbAptUstc)
        rbAptAliyun = findViewById(R.id.rbAptAliyun)
        rbAptOfficial = findViewById(R.id.rbAptOfficial)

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

        // Step 1
        btnStep1Recheck.setOnClickListener { runReadinessCheck() }
        btnStep1Continue.setOnClickListener { showStep(2) }
        btnStep1AlpineFallback.setOnClickListener { showStep(5) }

        // Step 2
        initMirrorSelections()
        btnProbeMirrors.setOnClickListener { runMirrorProbe() }
        rgImageMirrors.setOnCheckedChangeListener { _, checkedId ->
            val id = when (checkedId) {
                R.id.rbMirrorGhProxy -> MirrorConfig.PRESET_GH_PROXY.id
                R.id.rbMirrorGhfast -> MirrorConfig.PRESET_GHFAST.id
                R.id.rbMirrorGithub -> MirrorConfig.PRESET_GITHUB_DIRECT.id
                R.id.rbMirrorCustom -> "custom"
                else -> OnboardingPrefs.getSelectedImageMirrorId(this)
            }
            OnboardingPrefs.setSelectedImageMirrorId(this, id)
            etCustomMirrorUrl.visibility = if (checkedId == R.id.rbMirrorCustom) View.VISIBLE else View.GONE
            clearCustomMirrorError()
            clearInstallError()
        }
        etCustomMirrorUrl.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                OnboardingPrefs.setCustomMirrorUrl(this@OnboardingActivity, s?.toString().orEmpty())
                clearCustomMirrorError()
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
        }
        findViewById<Button>(R.id.btnCopyDownloadLink).setOnClickListener {
            persistCustomUrlIfNeeded()
            if (!validateCustomMirrorSelection()) return@setOnClickListener
            val preset = currentSelectedImageMirror()
            val url = MirrorConfig.buildArchiveUrl(preset)
            if (url.isBlank()) {
                showCustomMirrorError("Enter a valid custom mirror URL (http:// or https://)")
            } else {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("PocketLX Ubuntu Archive URL", url))
                Toast.makeText(this, "Copied download URL:\n$url", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<Button>(R.id.btnImportLocalStep2).setOnClickListener {
            persistCustomUrlIfNeeded()
            importArchiveLauncher.launch(arrayOf("*/*"))
        }
        findViewById<Button>(R.id.btnStep2Back).setOnClickListener {
            persistCustomUrlIfNeeded()
            showStep(1)
        }
        findViewById<Button>(R.id.btnStep2Next).setOnClickListener {
            persistCustomUrlIfNeeded()
            if (!validateCustomMirrorSelection()) return@setOnClickListener
            pendingImportUri = null
            clearInstallError()
            showStep(3)
        }

        // Step 3
        btnStartInstall.setOnClickListener {
            val uri = pendingImportUri
            if (uri != null) {
                startLocalImport(uri)
            } else {
                startMirrorInstall()
            }
        }
        btnCancelInstall.setOnClickListener {
            cancelInstallFlag.set(true)
            btnCancelInstall.isEnabled = false
            tvInstallStage.text = "Cancelling…"
        }
        btnSkipToAlpine.setOnClickListener {
            if (!installInProgress.get()) {
                showStep(4)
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
        findViewById<Button>(R.id.btnSwitchMirror).setOnClickListener { showStep(2) }
        findViewById<Button>(R.id.btnErrorImportLocal).setOnClickListener {
            importArchiveLauncher.launch(arrayOf("*/*"))
        }
        findViewById<Button>(R.id.btnErrorExportDiag).setOnClickListener {
            exportAndShowDiagnostics()
        }
        findViewById<Button>(R.id.btnErrorUseAlpine).setOnClickListener {
            showStep(5)
        }
        btnStep3Back.setOnClickListener {
            if (!installInProgress.get()) showStep(2)
        }
        btnStep3Next.setOnClickListener {
            if (!installInProgress.get()) showStep(4)
        }

        // Step 4
        findViewById<Button>(R.id.btnStep4Back).setOnClickListener { showStep(3) }
        findViewById<Button>(R.id.btnStep4Next).setOnClickListener { showStep(5) }

        // Step 5
        btnLaunchUbuntu.setOnClickListener { finishWithMode(MODE_UBUNTU) }
        btnLaunchAlpine.setOnClickListener { finishWithMode(MODE_ALPINE) }
        findViewById<Button>(R.id.btnStep5Back).setOnClickListener { showStep(4) }
        findViewById<Button>(R.id.btnStep5Diagnostics).setOnClickListener {
            exportAndShowDiagnostics()
        }
    }

    private fun showStep(step: Int) {
        currentStep = step.coerceIn(1, TOTAL_STEPS)

        step1Container.visibility = if (currentStep == 1) View.VISIBLE else View.GONE
        step2Container.visibility = if (currentStep == 2) View.VISIBLE else View.GONE
        step3Container.visibility = if (currentStep == 3) View.VISIBLE else View.GONE
        step4Container.visibility = if (currentStep == 4) View.VISIBLE else View.GONE
        step5Container.visibility = if (currentStep == 5) View.VISIBLE else View.GONE

        val stepTitle = when (currentStep) {
            1 -> getString(R.string.step1_name)
            2 -> getString(R.string.step2_name)
            3 -> getString(R.string.step3_name)
            4 -> getString(R.string.step4_name)
            else -> getString(R.string.step5_name)
        }
        tvStepIndicator.text = getString(R.string.onboarding_step_format, currentStep, TOTAL_STEPS, stepTitle)
        progressWizard.setProgressCompat(currentStep, true)
        scrollOnboarding.post { scrollOnboarding.scrollTo(0, 0) }

        when (currentStep) {
            2 -> {
                clearInstallError()
                if (!hasProbedMirrors) runMirrorProbe()
            }
            3 -> refreshStep3State()
            5 -> refreshStep5Summary()
        }
    }

    // --- Step 1: Readiness Check ---

    private fun runReadinessCheck() {
        btnStep1Recheck.isEnabled = false
        progressReadiness.visibility = View.VISIBLE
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
                val summaryColor = when {
                    eval.ubuntuReady -> R.color.accent_green
                    eval.hasHardwareGpu -> R.color.accent_amber
                    else -> R.color.accent_red
                }
                tvReadinessSummary.setTextColor(ContextCompat.getColor(this, summaryColor))

                renderReadinessItems(eval.items)

                btnStep1Continue.text = if (eval.ubuntuReady) {
                    getString(R.string.step1_continue)
                } else {
                    "Continue Anyway (Mirrors / Local Import)"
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

            val badgeColor = when (item.status) {
                ReadinessChecker.CheckStatus.PASS -> R.color.accent_green
                ReadinessChecker.CheckStatus.WARN -> R.color.accent_amber
                ReadinessChecker.CheckStatus.FAIL -> R.color.accent_red
            }
            val badgeText = when (item.status) {
                ReadinessChecker.CheckStatus.PASS -> "[PASS]"
                ReadinessChecker.CheckStatus.WARN -> "[WARN]"
                ReadinessChecker.CheckStatus.FAIL -> "[FAIL]"
            }

            val tvBadge = TextView(this).apply {
                text = badgeText
                textSize = 12f
                setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(this@OnboardingActivity, badgeColor))
                setPadding(0, 0, (8 * dp).toInt(), 0)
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

    // --- Step 2: Mirrors & Source ---

    private fun initMirrorSelections() {
        val savedImageId = OnboardingPrefs.getSelectedImageMirrorId(this)
        when (savedImageId) {
            MirrorConfig.PRESET_GH_PROXY.id -> rgImageMirrors.check(R.id.rbMirrorGhProxy)
            MirrorConfig.PRESET_GHFAST.id -> rgImageMirrors.check(R.id.rbMirrorGhfast)
            MirrorConfig.PRESET_GITHUB_DIRECT.id -> rgImageMirrors.check(R.id.rbMirrorGithub)
            "custom" -> rgImageMirrors.check(R.id.rbMirrorCustom)
            else -> rgImageMirrors.check(R.id.rbMirrorGithub)
        }
        etCustomMirrorUrl.setText(OnboardingPrefs.getCustomMirrorUrl(this))
        etCustomMirrorUrl.visibility = if (savedImageId == "custom") View.VISIBLE else View.GONE

        when (OnboardingPrefs.getSelectedAptMirrorId(this)) {
            MirrorConfig.APT_TUNA.id -> rgAptMirrors.check(R.id.rbAptTuna)
            MirrorConfig.APT_USTC.id -> rgAptMirrors.check(R.id.rbAptUstc)
            MirrorConfig.APT_ALIYUN.id -> rgAptMirrors.check(R.id.rbAptAliyun)
            else -> rgAptMirrors.check(R.id.rbAptOfficial)
        }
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
                "Enter a custom mirror URL (http:// or https://)"
            } else {
                "Invalid mirror URL. Use http:// or https:// with a valid host."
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

    private fun runMirrorProbe() {
        hasProbedMirrors = true
        btnProbeMirrors.isEnabled = false
        tvMirrorProbeStatus.text = getString(R.string.step2_probing)
        tvMirrorProbeStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))

        executor.execute {
            val results = MirrorConfig.probeMirrors(
                presets = MirrorConfig.DEFAULT_DOWNLOAD_MIRRORS,
                timeoutMs = 5_000
            )
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                btnProbeMirrors.isEnabled = true
                updateMirrorLabelsWithProbe(results)

                val best = results.firstOrNull { it.reachable }
                if (best != null) {
                    tvMirrorProbeStatus.text = "Fastest mirror: ${best.preset.name} (${best.latencyMs} ms)"
                    tvMirrorProbeStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
                } else {
                    tvMirrorProbeStatus.text = "No mirror reachable right now. You can use a custom URL or Import Local .tar.zst."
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
                "$base · Unreachable (${r.error ?: "error"})"
            }
        }
        rbMirrorGhProxy.text = formatLabel(getString(R.string.step2_mirror_gh_proxy), MirrorConfig.PRESET_GH_PROXY.id)
        rbMirrorGhfast.text = formatLabel(getString(R.string.step2_mirror_ghfast), MirrorConfig.PRESET_GHFAST.id)
        rbMirrorGithub.text = formatLabel(getString(R.string.step2_mirror_github), MirrorConfig.PRESET_GITHUB_DIRECT.id)
    }

    // --- Step 3: Golden Image Download & Extraction ---

    private fun refreshStep3State() {
        val apt = currentSelectedAptMirror()
        val uri = pendingImportUri
        val sourceText = if (uri != null) {
            "Source: Local archive (${uri.lastPathSegment ?: uri})\nAPT Mirror: ${apt.name}"
        } else {
            val mirror = currentSelectedImageMirror()
            val urlDisplay = if (mirror.id == "custom" && !OnboardingPrefs.isValidMirrorUrl(mirror.baseUrl)) {
                "(invalid or empty custom URL)"
            } else {
                MirrorConfig.buildArchiveUrl(mirror)
            }
            "Source: ${mirror.name}\nURL: $urlDisplay\nAPT Mirror: ${apt.name}"
        }
        tvInstallSourceInfo.text = sourceText

        if (!installInProgress.get()) {
            val alreadyInstalled = rootfsManager.isUbuntuInstalled()
            btnStep3Next.isEnabled = alreadyInstalled
            if (alreadyInstalled && cardInstallError.visibility != View.VISIBLE) {
                tvInstallStage.text = "Ubuntu 24.04 LTS + XFCE4 is already installed and verified."
                progressInstall.setProgressCompat(100, false)
                tvInstallPercent.text = "100%"
                tvSha256Status.text = "SHA-256: Verified (.pocketlx_ready present)"
                tvSha256Status.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
                btnStartInstall.text = getString(R.string.step3_reinstall)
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
                btnStartInstall.text = getString(R.string.step3_start_install)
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
            showInstallError("Mirror URL is empty or invalid. Switch mirror or enter a valid http(s):// URL.")
            return
        }

        beginInstallUi("Connecting to ${mirror.name}…")
        executor.execute {
            try {
                rootfsManager.installUbuntuFromMirror(
                    mirror = mirror,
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
                        onInstallSuccess(shaVerified = true)
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val wasCancelled = t is InterruptedIOException || cancelInstallFlag.get()
                        if (wasCancelled && currentStep != 3) {
                            resetInstallUiCancelledOffStep()
                        } else {
                            val msg = if (wasCancelled) {
                                "Download paused/cancelled by user. Tap Retry Download to resume from partial bytes."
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
        beginInstallUi("Preparing local .tar.zst import…")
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
                        if (wasCancelled && currentStep != 3) {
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
        tvInstallEta.text = "ETA --"
        tvInstallBytes.text = "0 MB / --"
        tvSha256Status.text = getString(R.string.step3_sha_pending)
        tvSha256Status.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
    }

    private fun updateTransferUi(p: RootfsManager.TransferProgress) {
        tvInstallStage.text = p.stage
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
        tvInstallEta.text = "ETA $etaText"

        val processedStr = ReadinessChecker.formatBytes(p.bytesProcessed)
        val totalStr = if (p.totalBytes > 0L) ReadinessChecker.formatBytes(p.totalBytes) else "--"
        tvInstallBytes.text = "$processedStr / $totalStr"

        val stageLower = p.stage.lowercase(Locale.US)
        when {
            stageLower.contains("verifying") -> {
                tvSha256Status.text = "SHA-256: Verifying integrity…"
                tvSha256Status.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
            }
            stageLower.contains("extracting") -> {
                tvSha256Status.text = if (pendingImportUri != null) {
                    "SHA-256: Local archive computed during extraction"
                } else {
                    "SHA-256: Verified"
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
        tvInstallEta.text = "ETA 00:00"
        tvInstallStage.text = "Ubuntu 24.04 LTS + XFCE4 installed successfully!"
        tvSha256Status.text = if (shaVerified) {
            "SHA-256: Verified"
        } else {
            "SHA-256: Recorded in .pocketlx_ready"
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
        tvInstallStage.text = "Setup interrupted"
        if (message.contains("SHA-256", ignoreCase = true)) {
            tvSha256Status.text = "SHA-256: Verification failed"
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

    // --- Step 5: Summary & Launch ---

    private fun refreshStep5Summary() {
        val ubuntuInstalled = rootfsManager.isUbuntuInstalled()
        val alpineInstalled = rootfsManager.isInstalled()
        val mirror = currentSelectedImageMirror()
        val apt = currentSelectedAptMirror()

        tvStep5Summary.text = buildString {
            appendLine("Ubuntu 24.04 XFCE4: ${if (ubuntuInstalled) "Installed (ready)" else "Not installed yet"}")
            appendLine("Alpine 3.21 CLI:    ${if (alpineInstalled) "Installed" else "Ready to bootstrap"}")
            appendLine("GPU Probe:          $lastGpuSummary")
            appendLine("Download Mirror:    ${mirror.name}")
            append("APT Mirror:         ${apt.name}")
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
                        .setTitle("Diagnostics Report Saved")
                        .setMessage("Saved to:\n$location\n\nIncludes PocketLX* logcat, GPU probe JSON, rootfs/socket status, and session logs.")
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

    override fun onDestroy() {
        cancelInstallFlag.set(true)
        executor.shutdownNow()
        super.onDestroy()
    }
}
