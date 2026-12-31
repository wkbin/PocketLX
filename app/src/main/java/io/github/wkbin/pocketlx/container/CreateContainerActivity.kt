package io.github.wkbin.pocketlx.container

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.textfield.TextInputEditText
import io.github.wkbin.pocketlx.R
import io.github.wkbin.pocketlx.RootfsManager
import io.github.wkbin.pocketlx.network.ContainerNetworkConfigHelper
import io.github.wkbin.pocketlx.onboarding.OnboardingPrefs
import io.github.wkbin.pocketlx.onboarding.ReadinessChecker
import io.github.wkbin.pocketlx.root.RootEngineManager
import io.github.wkbin.pocketlx.rootfs.DesktopEnvironment
import io.github.wkbin.pocketlx.rootfs.MirrorConfig
import io.github.wkbin.pocketlx.settings.ContainerEngine
import io.github.wkbin.pocketlx.settings.GpuRenderMode
import io.github.wkbin.pocketlx.settings.PocketLxSettings
import io.github.wkbin.pocketlx.settings.UiScaleMode
import io.github.wkbin.pocketlx.storage.SharedStorageHelper
import io.github.wkbin.pocketlx.ui.AdaptiveLayout
import io.github.wkbin.pocketlx.ui.WavyCircularProgressView
import io.github.wkbin.pocketlx.ui.WavyLinearProgressView
import java.io.InterruptedIOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class CreateContainerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CLONE_SOURCE_ID = "extra_clone_source_id"
        const val EXTRA_LAUNCH_CONTAINER_ID = "extra_launch_container_id"
        const val EXTRA_CHECK_ONLY = "extra_check_only"
        const val EXTRA_PERMISSIONS_ONLY = "extra_permissions_only"
        private const val TOTAL_STEPS = 6
    }

    private enum class SourceType {
        DOWNLOAD,
        LOCAL_ARCHIVE,
        CLONE
    }

    private enum class OnlinePreset(
        val distro: ContainerDistro,
        val desktop: DesktopEnvironment,
        val defaultName: String
    ) {
        UBUNTU_KDE(ContainerDistro.UBUNTU, DesktopEnvironment.KDE, "Ubuntu 24.04 KDE"),
        UBUNTU_XFCE(ContainerDistro.UBUNTU, DesktopEnvironment.XFCE, "Ubuntu 24.04 XFCE"),
        DEBIAN_XFCE(ContainerDistro.DEBIAN, DesktopEnvironment.XFCE, "Debian 12 XFCE"),
        DEEPIN_DDE(ContainerDistro.DEEPIN, DesktopEnvironment.DDE, "Deepin 27.0 DDE"),
        ARCH_CLI(ContainerDistro.ARCH, DesktopEnvironment.NONE, "Arch Linux"),
        ALPINE_CLI(ContainerDistro.ALPINE, DesktopEnvironment.NONE, "Alpine Linux")
    }

    private lateinit var containerStore: ContainerStore
    private lateinit var rootfsManager: RootfsManager
    private val executor = Executors.newSingleThreadExecutor()
    private val envCheckExecutor = Executors.newSingleThreadExecutor()
    private val cancelFlag = AtomicBoolean(false)

    private var currentStep = 0
    private var hasRenderedStep = false
    private var checkOnlyMode = false
    private var permissionsOnlyMode = false
    private var startedForClone = false
    private var checkingEnv = false
    private var hasRunEnvCheckOnce = false
    private var lastEnvReport: ReadinessChecker.EnvironmentPreflightReport? = null
    private var sourceType = SourceType.DOWNLOAD
    private var onlinePreset = OnlinePreset.UBUNTU_KDE
    private var selectedMirrorId = ""
    private var pickedArchiveUri: Uri? = null
    private var pickedArchiveLabel: String = ""
    private var localDistro = ContainerDistro.DEBIAN
    private var localPreferredDesktop: DesktopEnvironment? = null
    private var cloneSourceId: String? = null
    private var pendingNewId: String = ""
    private var createdContainerId: String? = null
    private var creating = false
    private var existingContainers: List<LinuxContainer> = emptyList()

    private lateinit var wizardRoot: LinearLayout
    private lateinit var wizardTopBar: LinearLayout
    private lateinit var wizardScrollView: ScrollView
    private lateinit var wizardScrollContent: LinearLayout
    private lateinit var wizardFooter: FrameLayout
    private lateinit var btnWizardClose: ImageButton
    private lateinit var progressWizardTop: WavyLinearProgressView
    private lateinit var tvWizardStepCount: TextView
    private lateinit var btnWizardPrimary: MaterialButton

    private lateinit var stepCheckView: LinearLayout
    private lateinit var btnRecheckEnv: ImageButton
    private lateinit var cardEnvSummary: MaterialCardView
    private lateinit var progressEnvChecking: CircularProgressIndicator
    private lateinit var tvEnvSummaryIcon: TextView
    private lateinit var tvEnvSummaryTitle: TextView
    private lateinit var tvEnvSummarySub: TextView
    private lateinit var layoutEnvCheckItems: LinearLayout
    private lateinit var stepPermissionsView: LinearLayout
    private lateinit var layoutEnvPermItems: LinearLayout
    private var lastPermPromptMs: Long = 0L

    private lateinit var step1View: LinearLayout
    private lateinit var cardSrcDownload: MaterialCardView
    private lateinit var cardSrcLocal: MaterialCardView
    private lateinit var cardSrcClone: MaterialCardView
    private lateinit var rbSrcDownload: RadioButton
    private lateinit var rbSrcLocal: RadioButton
    private lateinit var rbSrcClone: RadioButton
    private lateinit var tvSrcCloneSub: TextView

    private lateinit var step2View: LinearLayout
    private lateinit var tvStep2Title: TextView
    private lateinit var tvStep2Subtitle: TextView
    private lateinit var groupStep2Download: LinearLayout
    private lateinit var cardPresetUbuntuKde: MaterialCardView
    private lateinit var cardPresetUbuntuXfce: MaterialCardView
    private lateinit var cardPresetDebianXfce: MaterialCardView
    private lateinit var cardPresetDeepinDde: MaterialCardView
    private lateinit var cardPresetArchCli: MaterialCardView
    private lateinit var cardPresetAlpine: MaterialCardView
    private lateinit var rowWizardMirror: LinearLayout
    private lateinit var tvWizardMirrorValue: TextView
    private lateinit var groupStep2Local: LinearLayout
    private lateinit var cardPickArchive: MaterialCardView
    private lateinit var tvPickedFileTitle: TextView
    private lateinit var tvPickedFileSub: TextView
    private lateinit var chipGroupDistroTag: ChipGroup
    private lateinit var chipGroupLocalDesktop: ChipGroup
    private lateinit var groupStep2Clone: LinearLayout

    private lateinit var step3View: LinearLayout
    private lateinit var etContainerName: TextInputEditText
    private lateinit var groupStep3Graphics: LinearLayout
    private lateinit var chipGroupWizardGpu: ChipGroup
    private lateinit var chipGroupWizardScale: ChipGroup
    private lateinit var tvWizardIsolationSummary: TextView

    private lateinit var step4View: LinearLayout
    private lateinit var progressWizardCircular: WavyCircularProgressView
    private lateinit var tvStep4Title: TextView
    private lateinit var tvStep4Stage: TextView
    private lateinit var progressWizardInstall: WavyLinearProgressView
    private lateinit var tvStep4Stats: TextView
    private lateinit var btnWizardCancel: MaterialButton
    private lateinit var layoutWizardDoneActions: LinearLayout
    private lateinit var btnWizardLaunchNow: MaterialButton
    private lateinit var btnWizardBackHub: MaterialButton

    private val pickArchiveLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            pickedArchiveUri = uri
            pickedArchiveLabel = queryDisplayName(uri) ?: getString(R.string.wizard_pick_file_title)
            tvPickedFileTitle.text = pickedArchiveLabel
            tvPickedFileSub.text = getString(R.string.wizard_pick_file_repick)
        }
    }

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val elapsed = SystemClock.elapsedRealtime() - lastPermPromptMs
        if (!granted && elapsed < 250L) {
            openNotificationSettings()
        }
        renderPermissionItems()
    }

    private val micPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val elapsed = SystemClock.elapsedRealtime() - lastPermPromptMs
        if (!granted && elapsed < 250L) {
            openAppDetailsSettings()
        }
        renderPermissionItems()
    }

    private val cameraPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val elapsed = SystemClock.elapsedRealtime() - lastPermPromptMs
        if (!granted && elapsed < 250L) {
            openAppDetailsSettings()
        }
        renderPermissionItems()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_create_container)

        containerStore = ContainerStore(this)
        rootfsManager = RootfsManager(this)
        existingContainers = containerStore.listContainers()
        selectedMirrorId = OnboardingPrefs.getSelectedImageMirrorId(this)

        bindViews()
        applyEdgeToEdgeInsets()
        applyAdaptiveLayout()
        setupListeners()

        checkOnlyMode = intent.getBooleanExtra(EXTRA_CHECK_ONLY, false)
        permissionsOnlyMode = intent.getBooleanExtra(EXTRA_PERMISSIONS_ONLY, false)
        val cloneExtra = intent.getStringExtra(EXTRA_CLONE_SOURCE_ID)
        startedForClone = !checkOnlyMode &&
            !permissionsOnlyMode &&
            !cloneExtra.isNullOrBlank() &&
            existingContainers.any { it.id == cloneExtra }

        if (checkOnlyMode) {
            progressWizardTop.visibility = View.INVISIBLE
            tvWizardStepCount.visibility = View.INVISIBLE
            goToStep(1)
            runEnvironmentCheck()
        } else if (permissionsOnlyMode) {
            progressWizardTop.visibility = View.INVISIBLE
            tvWizardStepCount.visibility = View.INVISIBLE
            goToStep(2)
        } else if (startedForClone) {
            sourceType = SourceType.CLONE
            cloneSourceId = cloneExtra
            renderSourceSelection()
            goToStep(5)
        } else {
            cloneSourceId = existingContainers.firstOrNull()?.id
            renderSourceSelection()
            goToStep(1)
            runEnvironmentCheck()
        }
    }

    override fun onResume() {
        super.onResume()
        if (currentStep == 1 && !checkingEnv && hasRunEnvCheckOnce) {
            runEnvironmentCheck()
        } else if (currentStep == 2) {
            renderPermissionItems()
        }
    }

    private fun bindViews() {
        wizardRoot = findViewById(R.id.wizardRoot)
        wizardTopBar = findViewById(R.id.wizardTopBar)
        wizardScrollView = findViewById(R.id.wizardScrollView)
        wizardScrollContent = findViewById(R.id.wizardScrollContent)
        wizardFooter = findViewById(R.id.wizardFooter)
        btnWizardClose = findViewById(R.id.btnWizardClose)
        progressWizardTop = findViewById(R.id.progressWizardTop)
        tvWizardStepCount = findViewById(R.id.tvWizardStepCount)
        btnWizardPrimary = findViewById(R.id.btnWizardPrimary)

        stepCheckView = findViewById(R.id.wizardStepCheck)
        btnRecheckEnv = findViewById(R.id.btnRecheckEnv)
        cardEnvSummary = findViewById(R.id.cardEnvSummary)
        progressEnvChecking = findViewById(R.id.progressEnvChecking)
        tvEnvSummaryIcon = findViewById(R.id.tvEnvSummaryIcon)
        tvEnvSummaryTitle = findViewById(R.id.tvEnvSummaryTitle)
        tvEnvSummarySub = findViewById(R.id.tvEnvSummarySub)
        layoutEnvCheckItems = findViewById(R.id.layoutEnvCheckItems)
        stepPermissionsView = findViewById(R.id.wizardStepPermissions)
        layoutEnvPermItems = findViewById(R.id.layoutEnvPermItems)

        step1View = findViewById(R.id.wizardStep1)
        cardSrcDownload = findViewById(R.id.cardSrcDownload)
        cardSrcLocal = findViewById(R.id.cardSrcLocal)
        cardSrcClone = findViewById(R.id.cardSrcClone)
        rbSrcDownload = findViewById(R.id.rbSrcDownload)
        rbSrcLocal = findViewById(R.id.rbSrcLocal)
        rbSrcClone = findViewById(R.id.rbSrcClone)
        tvSrcCloneSub = findViewById(R.id.tvSrcCloneSub)

        step2View = findViewById(R.id.wizardStep2)
        tvStep2Title = findViewById(R.id.tvStep2Title)
        tvStep2Subtitle = findViewById(R.id.tvStep2Subtitle)
        groupStep2Download = findViewById(R.id.groupStep2Download)
        cardPresetUbuntuKde = findViewById(R.id.cardPresetUbuntuKde)
        cardPresetUbuntuXfce = findViewById(R.id.cardPresetUbuntuXfce)
        cardPresetDebianXfce = findViewById(R.id.cardPresetDebianXfce)
        cardPresetDeepinDde = findViewById(R.id.cardPresetDeepinDde)
        cardPresetArchCli = findViewById(R.id.cardPresetArchCli)
        cardPresetAlpine = findViewById(R.id.cardPresetAlpine)
        rowWizardMirror = findViewById(R.id.rowWizardMirror)
        tvWizardMirrorValue = findViewById(R.id.tvWizardMirrorValue)
        groupStep2Local = findViewById(R.id.groupStep2Local)
        cardPickArchive = findViewById(R.id.cardPickArchive)
        tvPickedFileTitle = findViewById(R.id.tvPickedFileTitle)
        tvPickedFileSub = findViewById(R.id.tvPickedFileSub)
        chipGroupDistroTag = findViewById(R.id.chipGroupDistroTag)
        chipGroupLocalDesktop = findViewById(R.id.chipGroupLocalDesktop)
        groupStep2Clone = findViewById(R.id.groupStep2Clone)

        step3View = findViewById(R.id.wizardStep3)
        etContainerName = findViewById(R.id.etContainerName)
        groupStep3Graphics = findViewById(R.id.groupStep3Graphics)
        chipGroupWizardGpu = findViewById(R.id.chipGroupWizardGpu)
        chipGroupWizardScale = findViewById(R.id.chipGroupWizardScale)
        tvWizardIsolationSummary = findViewById(R.id.tvWizardIsolationSummary)

        step4View = findViewById(R.id.wizardStep4)
        progressWizardCircular = findViewById(R.id.progressWizardCircular)
        tvStep4Title = findViewById(R.id.tvStep4Title)
        tvStep4Stage = findViewById(R.id.tvStep4Stage)
        progressWizardInstall = findViewById(R.id.progressWizardInstall)
        val d = resources.displayMetrics.density
        progressWizardTop.max = TOTAL_STEPS
        progressWizardTop.setProgressCompat(1, animate = false)
        progressWizardInstall.apply {
            strokeWidthPx = 6f * d
            amplitudePx = 3.8f * d
            wavelengthPx = 34f * d
        }
        tvStep4Stats = findViewById(R.id.tvStep4Stats)
        btnWizardCancel = findViewById(R.id.btnWizardCancel)
        layoutWizardDoneActions = findViewById(R.id.layoutWizardDoneActions)
        btnWizardLaunchNow = findViewById(R.id.btnWizardLaunchNow)
        btnWizardBackHub = findViewById(R.id.btnWizardBackHub)
    }

    private fun applyEdgeToEdgeInsets() {
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, wizardRoot).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }
        val baseTop = wizardTopBar.paddingTop
        val baseFooterBottom = wizardFooter.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(wizardRoot) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, 0, bars.right, 0)
            wizardTopBar.setPadding(
                wizardTopBar.paddingLeft,
                baseTop + bars.top,
                wizardTopBar.paddingRight,
                wizardTopBar.paddingBottom
            )
            val bottom = maxOf(bars.bottom, ime.bottom)
            wizardFooter.setPadding(
                wizardFooter.paddingLeft,
                wizardFooter.paddingTop,
                wizardFooter.paddingRight,
                baseFooterBottom + bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(wizardRoot)
    }

    private fun applyAdaptiveLayout(config: Configuration = resources.configuration) {
        val mode = AdaptiveLayout.classify(config)
        AdaptiveLayout.applyCenteredHorizontalPadding(
            view = wizardTopBar,
            config = config,
            mode = mode,
            phonePaddingDp = 18,
            tabletMaxWidthDp = 680,
            tabletMinPaddingDp = 28
        )
        AdaptiveLayout.applyCenteredHorizontalPadding(
            view = wizardScrollContent,
            config = config,
            mode = mode,
            phonePaddingDp = 20,
            tabletMaxWidthDp = 680,
            tabletMinPaddingDp = 28
        )
        AdaptiveLayout.applyCenteredHorizontalPadding(
            view = wizardFooter,
            config = config,
            mode = mode,
            phonePaddingDp = 20,
            tabletMaxWidthDp = 680,
            tabletMinPaddingDp = 28
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyAdaptiveLayout(newConfig)
        ViewCompat.requestApplyInsets(wizardRoot)
    }

    private fun setupListeners() {
        btnWizardClose.setOnClickListener { handleWizardBackOrClose() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleWizardBackOrClose()
            }
        })

        btnRecheckEnv.setOnClickListener { runEnvironmentCheck() }

        cardSrcDownload.setOnClickListener {
            sourceType = SourceType.DOWNLOAD
            renderSourceSelection()
        }
        cardSrcLocal.setOnClickListener {
            sourceType = SourceType.LOCAL_ARCHIVE
            renderSourceSelection()
        }
        cardSrcClone.setOnClickListener {
            if (existingContainers.isEmpty()) {
                Toast.makeText(this, R.string.wizard_err_no_clone, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            sourceType = SourceType.CLONE
            renderSourceSelection()
        }

        cardPresetUbuntuKde.setOnClickListener {
            onlinePreset = OnlinePreset.UBUNTU_KDE
            renderOnlinePresets()
        }
        cardPresetUbuntuXfce.setOnClickListener {
            onlinePreset = OnlinePreset.UBUNTU_XFCE
            renderOnlinePresets()
        }
        cardPresetDebianXfce.setOnClickListener {
            onlinePreset = OnlinePreset.DEBIAN_XFCE
            renderOnlinePresets()
        }
        cardPresetDeepinDde.setOnClickListener {
            onlinePreset = OnlinePreset.DEEPIN_DDE
            renderOnlinePresets()
        }
        cardPresetArchCli.setOnClickListener {
            onlinePreset = OnlinePreset.ARCH_CLI
            renderOnlinePresets()
        }
        cardPresetAlpine.setOnClickListener {
            onlinePreset = OnlinePreset.ALPINE_CLI
            renderOnlinePresets()
        }
        rowWizardMirror.setOnClickListener { showMirrorDialog() }

        cardPickArchive.setOnClickListener {
            pickArchiveLauncher.launch(arrayOf("*/*"))
        }

        chipGroupDistroTag.setOnCheckedStateChangeListener { _, ids ->
            localDistro = when (ids.firstOrNull()) {
                R.id.chipDistroDeepin -> ContainerDistro.DEEPIN
                R.id.chipDistroUbuntu -> ContainerDistro.UBUNTU
                R.id.chipDistroAlpine -> ContainerDistro.ALPINE
                R.id.chipDistroArch -> ContainerDistro.ARCH
                R.id.chipDistroCustom -> ContainerDistro.CUSTOM
                else -> ContainerDistro.DEBIAN
            }
        }

        chipGroupLocalDesktop.setOnCheckedStateChangeListener { _, ids ->
            localPreferredDesktop = when (ids.firstOrNull()) {
                R.id.chipDesktopDde -> DesktopEnvironment.DDE
                R.id.chipDesktopKde -> DesktopEnvironment.KDE
                R.id.chipDesktopXfce -> DesktopEnvironment.XFCE
                R.id.chipDesktopNone -> DesktopEnvironment.NONE
                else -> null
            }
        }

        btnWizardPrimary.setOnClickListener { onPrimaryClicked() }
        btnWizardCancel.setOnClickListener { cancelFlag.set(true) }
        btnWizardBackHub.setOnClickListener {
            setResult(RESULT_OK)
            finish()
        }
        btnWizardLaunchNow.setOnClickListener {
            val id = createdContainerId
            if (!id.isNullOrBlank()) {
                setResult(RESULT_OK, Intent().putExtra(EXTRA_LAUNCH_CONTAINER_ID, id))
            }
            finish()
        }

        if (existingContainers.isEmpty()) {
            cardSrcClone.alpha = 0.5f
            tvSrcCloneSub.text = getString(R.string.wizard_src_clone_empty)
        }
        updateMirrorLabel()
    }

    private fun onPrimaryClicked() {
        when (currentStep) {
            1 -> {
                if (checkOnlyMode) {
                    finish()
                    return
                }
                val report = lastEnvReport
                if (checkingEnv || report == null || report.hasBlocker) return
                goToStep(2)
            }
            2 -> {
                if (permissionsOnlyMode) {
                    finish()
                    return
                }
                goToStep(3)
            }
            3 -> goToStep(4)
            4 -> {
                if (sourceType == SourceType.LOCAL_ARCHIVE && pickedArchiveUri == null) {
                    Toast.makeText(this, R.string.wizard_err_no_file, Toast.LENGTH_SHORT).show()
                    return
                }
                if (sourceType == SourceType.CLONE && cloneSourceId.isNullOrBlank()) {
                    Toast.makeText(this, R.string.wizard_err_no_clone_src, Toast.LENGTH_SHORT).show()
                    return
                }
                goToStep(5)
            }
            5 -> {
                goToStep(6)
                startCreation()
            }
        }
    }

    private fun handleWizardBackOrClose() {
        if (creating) {
            cancelFlag.set(true)
        } else if (checkOnlyMode || permissionsOnlyMode || (startedForClone && currentStep == 5)) {
            finish()
        } else if (currentStep in 2..5) {
            goToStep(currentStep - 1)
        } else {
            finish()
        }
    }

    private fun goToStep(step: Int) {
        val previousStep = currentStep
        val animateTransition = hasRenderedStep && step != previousStep
        currentStep = step
        hasRenderedStep = true

        progressWizardTop.max = TOTAL_STEPS
        progressWizardTop.setProgressCompat(step, animate = animateTransition)
        tvWizardStepCount.text = "$step / $TOTAL_STEPS"
        val showBackArrow = !checkOnlyMode && !permissionsOnlyMode && !startedForClone && step in 2..5
        btnWizardClose.setImageResource(
            if (showBackArrow) R.drawable.ic_arrow_back else R.drawable.ic_close
        )

        val views = listOf(stepCheckView, stepPermissionsView, step1View, step2View, step3View, step4View)
        views.forEachIndexed { idx, v ->
            v.animate().cancel()
            v.visibility = if (idx + 1 == step) View.VISIBLE else View.GONE
            v.alpha = 1f
            v.translationX = 0f
        }
        val activeView = views.getOrNull(step - 1)
        if (animateTransition && activeView != null) {
            val offset = (if (step > previousStep) 24f else -24f) * resources.displayMetrics.density
            activeView.alpha = 0f
            activeView.translationX = offset
            activeView.animate()
                .alpha(1f)
                .translationX(0f)
                .setDuration(220L)
                .setInterpolator(FastOutSlowInInterpolator())
                .start()
        }

        wizardFooter.visibility = if (step < 6) View.VISIBLE else View.GONE
        wizardScrollView.post { wizardScrollView.scrollTo(0, 0) }

        when (step) {
            1 -> updateStep1Cta()
            2 -> {
                btnWizardPrimary.isEnabled = true
                btnWizardPrimary.setText(
                    if (permissionsOnlyMode) R.string.wizard_check_cta_done else R.string.wizard_next
                )
                renderPermissionItems()
            }
            3 -> {
                btnWizardPrimary.isEnabled = true
                btnWizardPrimary.setText(R.string.wizard_next)
            }
            4 -> {
                btnWizardPrimary.isEnabled = true
                btnWizardPrimary.setText(R.string.wizard_next)
                renderStep2()
            }
            5 -> {
                btnWizardPrimary.isEnabled = true
                btnWizardPrimary.setText(R.string.wizard_start_create)
                prepareStep3()
            }
            6 -> Unit
        }
    }

    private fun runEnvironmentCheck() {
        if (checkingEnv) return
        checkingEnv = true
        btnRecheckEnv.isEnabled = false
        btnRecheckEnv.alpha = 0.5f
        progressEnvChecking.visibility = View.VISIBLE
        tvEnvSummaryIcon.visibility = View.GONE
        tvEnvSummaryTitle.setText(R.string.wizard_check_scanning_title)
        tvEnvSummaryTitle.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        tvEnvSummarySub.setText(R.string.wizard_check_scanning_sub)
        cardEnvSummary.setCardBackgroundColor(ContextCompat.getColor(this, R.color.bg_card_tonal))
        cardEnvSummary.strokeColor = ContextCompat.getColor(this, R.color.border_subtle)
        updateStep1Cta()

        envCheckExecutor.execute {
            val report = ReadinessChecker.runEnvironmentPreflight(applicationContext)
            runOnUiThread {
                checkingEnv = false
                hasRunEnvCheckOnce = true
                lastEnvReport = report
                if (isFinishing || isDestroyed) return@runOnUiThread
                btnRecheckEnv.isEnabled = true
                btnRecheckEnv.alpha = 1f
                renderEnvironmentReport(report)
                if (currentStep == 1) updateStep1Cta()
            }
        }
    }

    private fun updateStep1Cta() {
        if (checkingEnv) {
            btnWizardPrimary.isEnabled = false
            btnWizardPrimary.setText(R.string.wizard_check_cta_checking)
            return
        }
        if (checkOnlyMode) {
            btnWizardPrimary.isEnabled = true
            btnWizardPrimary.setText(R.string.wizard_check_cta_done)
            return
        }
        val report = lastEnvReport
        when {
            report == null -> {
                btnWizardPrimary.isEnabled = false
                btnWizardPrimary.setText(R.string.wizard_check_cta_checking)
            }
            report.hasBlocker -> {
                btnWizardPrimary.isEnabled = false
                btnWizardPrimary.setText(R.string.wizard_check_cta_blocked)
            }
            report.warningCount > 0 -> {
                btnWizardPrimary.isEnabled = true
                btnWizardPrimary.setText(R.string.wizard_check_cta_ignore_continue)
            }
            else -> {
                btnWizardPrimary.isEnabled = true
                btnWizardPrimary.setText(R.string.wizard_next)
            }
        }
    }

    private fun renderEnvironmentReport(report: ReadinessChecker.EnvironmentPreflightReport) {
        progressEnvChecking.visibility = View.GONE
        tvEnvSummaryIcon.visibility = View.VISIBLE
        tvEnvSummaryTitle.text = report.summaryTitle
        tvEnvSummarySub.text = report.summarySubtitle

        val (summaryIcon, summaryColorRes, summaryBgRes) = when {
            report.hasBlocker -> Triple("×", R.color.accent_red, R.color.badge_err_bg)
            report.warningCount > 0 -> Triple("!", R.color.accent_amber, R.color.badge_warn_bg)
            else -> Triple("✓", R.color.accent_green, R.color.badge_ok_bg)
        }
        val accentColor = ContextCompat.getColor(this, summaryColorRes)
        val bgColor = ContextCompat.getColor(this, summaryBgRes)
        tvEnvSummaryIcon.text = summaryIcon
        tvEnvSummaryIcon.setTextColor(accentColor)
        tvEnvSummaryTitle.setTextColor(
            ContextCompat.getColor(this, if (report.allPassed) R.color.text_primary else summaryColorRes)
        )
        cardEnvSummary.setCardBackgroundColor(bgColor)
        cardEnvSummary.strokeColor = ContextCompat.getColor(this, R.color.border_subtle)

        layoutEnvCheckItems.removeAllViews()
        val inflater = LayoutInflater.from(this)
        val gapPx = (3f * resources.displayMetrics.density).toInt().coerceAtLeast(1)
        val items = report.items
        items.forEachIndexed { idx, item ->
            val row = inflater.inflate(R.layout.item_env_check_row, layoutEnvCheckItems, false)
            val bgRes = when {
                items.size == 1 -> R.drawable.bg_m3_group_single
                idx == 0 -> R.drawable.bg_m3_group_top
                idx == items.lastIndex -> R.drawable.bg_m3_group_bottom
                else -> R.drawable.bg_m3_group_mid
            }
            row.setBackgroundResource(bgRes)
            if (idx > 0) {
                val lp = row.layoutParams as? LinearLayout.LayoutParams
                lp?.topMargin = gapPx
                row.layoutParams = lp
            }

            val flIconBg = row.findViewById<FrameLayout>(R.id.flCheckIconBg)
            val tvIcon = row.findViewById<TextView>(R.id.tvCheckIcon)
            val tvTitle = row.findViewById<TextView>(R.id.tvCheckTitle)
            val tvBadge = row.findViewById<TextView>(R.id.tvCheckBadge)
            val tvDetail = row.findViewById<TextView>(R.id.tvCheckDetail)
            val tvRem = row.findViewById<TextView>(R.id.tvCheckRemediation)
            val btnAction = row.findViewById<MaterialButton>(R.id.btnCheckAction)

            val (iconStr, colorRes, chipBgRes, badgeTextRes) = when (item.status) {
                ReadinessChecker.CheckStatus.PASS ->
                    Quad("✓", R.color.accent_green, R.color.badge_ok_bg, R.string.wizard_check_status_pass)
                ReadinessChecker.CheckStatus.WARN ->
                    Quad("!", R.color.accent_amber, R.color.badge_warn_bg, R.string.wizard_check_status_warn)
                ReadinessChecker.CheckStatus.FAIL ->
                    Quad("×", R.color.accent_red, R.color.badge_err_bg, R.string.wizard_check_status_fail)
            }
            val statusColor = ContextCompat.getColor(this, colorRes)
            val statusBg = ContextCompat.getColor(this, chipBgRes)
            flIconBg.backgroundTintList = ColorStateList.valueOf(statusBg)
            tvIcon.text = iconStr
            tvIcon.setTextColor(statusColor)
            tvTitle.text = item.title
            tvBadge.setText(badgeTextRes)
            tvBadge.setTextColor(statusColor)
            tvBadge.backgroundTintList = ColorStateList.valueOf(statusBg)
            tvDetail.text = item.detail

            if (item.remediation.isNotBlank()) {
                tvRem.visibility = View.VISIBLE
                tvRem.text = item.remediation
                tvRem.setTextColor(
                    ContextCompat.getColor(
                        this,
                        if (item.status == ReadinessChecker.CheckStatus.FAIL) R.color.accent_red else R.color.accent_amber
                    )
                )
            } else {
                tvRem.visibility = View.GONE
            }

            when (item.action) {
                ReadinessChecker.CheckAction.OPEN_DEVELOPER_OPTIONS -> {
                    btnAction.visibility = View.VISIBLE
                    btnAction.setText(R.string.wizard_check_action_dev)
                    btnAction.setOnClickListener { openDeveloperOptionsOrGuide(report.developerOptionsEnabled) }
                }
                ReadinessChecker.CheckAction.OPEN_STORAGE_SETTINGS -> {
                    btnAction.visibility = View.VISIBLE
                    btnAction.setText(R.string.wizard_check_action_storage)
                    btnAction.setOnClickListener { openStorageSettings() }
                }
                ReadinessChecker.CheckAction.NONE -> {
                    btnAction.visibility = View.GONE
                }
            }

            layoutEnvCheckItems.addView(row)
        }
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    private data class PermissionRowItem(
        val titleRes: Int,
        val detailRes: Int,
        val granted: Boolean,
        val optional: Boolean,
        val onRequest: () -> Unit
    )

    private fun renderPermissionItems() {
        if (!::layoutEnvPermItems.isInitialized) return
        val notifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED &&
                NotificationManagerCompat.from(this).areNotificationsEnabled()
        } else {
            NotificationManagerCompat.from(this).areNotificationsEnabled()
        }
        val batteryIgnored = getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(packageName) == true
        val storageGranted = SharedStorageHelper.hasAllFilesAccess(this)
        val micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val cameraGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

        val items = listOf(
            PermissionRowItem(
                titleRes = R.string.wizard_perm_notif_title,
                detailRes = R.string.wizard_perm_notif_detail,
                granted = notifGranted,
                optional = false,
                onRequest = { requestNotificationPermission() }
            ),
            PermissionRowItem(
                titleRes = R.string.wizard_perm_battery_title,
                detailRes = R.string.wizard_perm_battery_detail,
                granted = batteryIgnored,
                optional = false,
                onRequest = { requestIgnoreBatteryOptimization() }
            ),
            PermissionRowItem(
                titleRes = R.string.wizard_perm_storage_title,
                detailRes = R.string.wizard_perm_storage_detail,
                granted = storageGranted,
                optional = true,
                onRequest = { requestAllFilesAccess() }
            ),
            PermissionRowItem(
                titleRes = R.string.wizard_perm_mic_title,
                detailRes = R.string.wizard_perm_mic_detail,
                granted = micGranted,
                optional = true,
                onRequest = { requestMicPermission() }
            ),
            PermissionRowItem(
                titleRes = R.string.wizard_perm_camera_title,
                detailRes = R.string.wizard_perm_camera_detail,
                granted = cameraGranted,
                optional = true,
                onRequest = { requestCameraPermission() }
            ),
            PermissionRowItem(
                titleRes = R.string.wizard_perm_root_title,
                detailRes = R.string.wizard_perm_root_detail,
                granted = PocketLxSettings.isRootAccessGranted(this),
                optional = true,
                onRequest = { requestRootPermission() }
            )
        )

        layoutEnvPermItems.removeAllViews()
        val inflater = LayoutInflater.from(this)
        val gapPx = (3f * resources.displayMetrics.density).toInt().coerceAtLeast(1)
        items.forEachIndexed { idx, item ->
            val row = inflater.inflate(R.layout.item_env_check_row, layoutEnvPermItems, false)
            val bgRes = when {
                items.size == 1 -> R.drawable.bg_m3_group_single
                idx == 0 -> R.drawable.bg_m3_group_top
                idx == items.lastIndex -> R.drawable.bg_m3_group_bottom
                else -> R.drawable.bg_m3_group_mid
            }
            row.setBackgroundResource(bgRes)
            if (idx > 0) {
                val lp = row.layoutParams as? LinearLayout.LayoutParams
                lp?.topMargin = gapPx
                row.layoutParams = lp
            }

            val flIconBg = row.findViewById<FrameLayout>(R.id.flCheckIconBg)
            val tvIcon = row.findViewById<TextView>(R.id.tvCheckIcon)
            val tvTitle = row.findViewById<TextView>(R.id.tvCheckTitle)
            val tvBadge = row.findViewById<TextView>(R.id.tvCheckBadge)
            val tvDetail = row.findViewById<TextView>(R.id.tvCheckDetail)
            val tvRem = row.findViewById<TextView>(R.id.tvCheckRemediation)
            val btnAction = row.findViewById<MaterialButton>(R.id.btnCheckAction)

            val (iconStr, colorRes, chipBgRes, badgeTextRes) = when {
                item.granted ->
                    Quad("✓", R.color.accent_green, R.color.badge_ok_bg, R.string.wizard_perm_status_granted)
                item.optional ->
                    Quad("○", R.color.text_secondary, R.color.badge_neutral_bg, R.string.wizard_perm_status_optional)
                else ->
                    Quad("!", R.color.accent_amber, R.color.badge_warn_bg, R.string.wizard_perm_status_pending)
            }
            val statusColor = ContextCompat.getColor(this, colorRes)
            val statusBg = ContextCompat.getColor(this, chipBgRes)
            flIconBg.backgroundTintList = ColorStateList.valueOf(statusBg)
            tvIcon.text = iconStr
            tvIcon.setTextColor(statusColor)
            tvTitle.setText(item.titleRes)
            tvBadge.setText(badgeTextRes)
            tvBadge.setTextColor(statusColor)
            tvBadge.backgroundTintList = ColorStateList.valueOf(statusBg)
            tvDetail.setText(item.detailRes)
            tvRem.visibility = View.GONE

            if (item.granted) {
                btnAction.visibility = View.GONE
            } else {
                btnAction.visibility = View.VISIBLE
                btnAction.setText(R.string.wizard_perm_action_grant)
                btnAction.setOnClickListener { item.onRequest() }
            }

            layoutEnvPermItems.addView(row)
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            lastPermPromptMs = SystemClock.elapsedRealtime()
            notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            openNotificationSettings()
        }
    }

    private fun openNotificationSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        }
        if (!runCatching { startActivity(intent) }.isSuccess) {
            openAppDetailsSettings()
        }
    }

    private fun requestIgnoreBatteryOptimization() {
        val req = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName")
        )
        if (!runCatching { startActivity(req) }.isSuccess) {
            val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            if (!runCatching { startActivity(fallback) }.isSuccess) {
                openAppDetailsSettings()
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

    private fun requestMicPermission() {
        lastPermPromptMs = SystemClock.elapsedRealtime()
        micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun requestCameraPermission() {
        lastPermPromptMs = SystemClock.elapsedRealtime()
        cameraPermLauncher.launch(Manifest.permission.CAMERA)
    }

    private fun requestRootPermission() {
        Toast.makeText(this, R.string.settings_root_checking, Toast.LENGTH_SHORT).show()
        executor.execute {
            val probe = RootEngineManager.requestRootAccess(applicationContext)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                renderPermissionItems()
                Toast.makeText(
                    this,
                    if (probe.granted) R.string.settings_root_granted_toast else R.string.settings_root_denied_toast,
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun openAppDetailsSettings() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        }
    }

    private fun openDeveloperOptionsOrGuide(devEnabled: Boolean) {
        if (devEnabled) {
            val launched = runCatching {
                startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
            }.isSuccess
            if (launched) {
                Toast.makeText(this, R.string.wizard_check_dev_toast, Toast.LENGTH_LONG).show()
                return
            }
        }
        showPhantomProcGuideDialog()
    }

    private fun showPhantomProcGuideDialog() {
        val msg = getString(
            R.string.wizard_check_phantom_dialog_msg,
            ReadinessChecker.PHANTOM_PROC_ADB_CMD
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.wizard_check_phantom_dialog_title)
            .setMessage(msg)
            .setPositiveButton(R.string.wizard_check_phantom_open_settings) { _, _ ->
                val ok = runCatching {
                    startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS))
                }.isSuccess
                if (!ok) {
                    runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
                }
            }
            .setNeutralButton(R.string.wizard_check_phantom_copy_adb) { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(
                    ClipData.newPlainText("PocketLX ADB Command", ReadinessChecker.PHANTOM_PROC_ADB_CMD)
                )
                Toast.makeText(this, R.string.wizard_check_phantom_adb_copied, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.action_close, null)
            .show()
    }

    private fun openStorageSettings() {
        val actions = listOf(
            Settings.ACTION_INTERNAL_STORAGE_SETTINGS,
            Settings.ACTION_MEMORY_CARD_SETTINGS,
            Settings.ACTION_SETTINGS
        )
        for (action in actions) {
            val ok = runCatching { startActivity(Intent(action)) }.isSuccess
            if (ok) return
        }
    }

    private fun renderSourceSelection() {
        highlightCard(cardSrcDownload, sourceType == SourceType.DOWNLOAD)
        highlightCard(cardSrcLocal, sourceType == SourceType.LOCAL_ARCHIVE)
        highlightCard(cardSrcClone, sourceType == SourceType.CLONE)
        rbSrcDownload.isChecked = sourceType == SourceType.DOWNLOAD
        rbSrcLocal.isChecked = sourceType == SourceType.LOCAL_ARCHIVE
        rbSrcClone.isChecked = sourceType == SourceType.CLONE
    }

    private fun renderStep2() {
        groupStep2Download.visibility = if (sourceType == SourceType.DOWNLOAD) View.VISIBLE else View.GONE
        groupStep2Local.visibility = if (sourceType == SourceType.LOCAL_ARCHIVE) View.VISIBLE else View.GONE
        groupStep2Clone.visibility = if (sourceType == SourceType.CLONE) View.VISIBLE else View.GONE
        when (sourceType) {
            SourceType.DOWNLOAD -> {
                tvStep2Title.text = getString(R.string.wizard_step2_dl_title)
                tvStep2Subtitle.text = getString(R.string.wizard_step2_dl_sub)
                renderOnlinePresets()
            }
            SourceType.LOCAL_ARCHIVE -> {
                tvStep2Title.text = getString(R.string.wizard_step2_local_title)
                tvStep2Subtitle.text = getString(R.string.wizard_step2_local_sub)
            }
            SourceType.CLONE -> {
                tvStep2Title.text = getString(R.string.wizard_step2_clone_title)
                tvStep2Subtitle.text = getString(R.string.wizard_step2_clone_sub)
                renderCloneList()
            }
        }
    }

    private fun renderOnlinePresets() {
        highlightCard(cardPresetUbuntuKde, onlinePreset == OnlinePreset.UBUNTU_KDE)
        highlightCard(cardPresetUbuntuXfce, onlinePreset == OnlinePreset.UBUNTU_XFCE)
        highlightCard(cardPresetDebianXfce, onlinePreset == OnlinePreset.DEBIAN_XFCE)
        highlightCard(cardPresetDeepinDde, onlinePreset == OnlinePreset.DEEPIN_DDE)
        highlightCard(cardPresetArchCli, onlinePreset == OnlinePreset.ARCH_CLI)
        highlightCard(cardPresetAlpine, onlinePreset == OnlinePreset.ALPINE_CLI)
        rowWizardMirror.visibility =
            if (onlinePreset == OnlinePreset.ALPINE_CLI || onlinePreset == OnlinePreset.ARCH_CLI) {
                View.GONE
            } else {
                View.VISIBLE
            }
    }

    private fun renderCloneList() {
        groupStep2Clone.removeAllViews()
        val inflater = LayoutInflater.from(this)
        for (c in existingContainers) {
            val row = inflater.inflate(R.layout.item_container_card, groupStep2Clone, false)
            val card = row.findViewById<MaterialCardView>(R.id.cardContainer)
            val iv = row.findViewById<android.widget.ImageView>(R.id.ivPreviewThumb)
            val badge = row.findViewById<TextView>(R.id.tvPreviewBadge)
            val dock = row.findViewById<View>(R.id.viewPreviewDock)
            row.findViewById<TextView>(R.id.tvContainerName).text = c.name
            row.findViewById<TextView>(R.id.tvContainerMeta).text = c.localizedSubtitle(this)
            row.findViewById<MaterialButton>(R.id.btnContainerAction).visibility = View.GONE
            ContainerPreviewHelper.bindPreview(this, c, iv, badge, dock)
            highlightCard(card, cloneSourceId == c.id)
            card.setOnClickListener {
                cloneSourceId = c.id
                renderCloneList()
            }
            groupStep2Clone.addView(row)
        }
    }

    private fun prepareStep3() {
        val (distro, defaultName, hasDesktop) = when (sourceType) {
            SourceType.DOWNLOAD -> Triple(
                onlinePreset.distro,
                onlinePreset.defaultName,
                onlinePreset.desktop != DesktopEnvironment.NONE
            )
            SourceType.LOCAL_ARCHIVE -> Triple(
                localDistro,
                "${localDistro.displayName} 容器",
                localPreferredDesktop != DesktopEnvironment.NONE
            )
            SourceType.CLONE -> {
                val src = existingContainers.firstOrNull { it.id == cloneSourceId }
                val d = src?.distro ?: ContainerDistro.CUSTOM
                Triple(d, "${src?.name ?: "Linux"} 副本", src?.hasDesktop() != false)
            }
        }
        pendingNewId = ContainerStore.generateContainerId(distro)
        etContainerName.setText(defaultName)
        groupStep3Graphics.visibility = if (hasDesktop) View.VISIBLE else View.GONE
        val avail = ReadinessChecker.formatBytes(rootfsManager.getAvailableStorageBytes())
        tvWizardIsolationSummary.text = "files/containers/$pendingNewId/rootfs\n$avail"
    }

    private fun selectedGpuMode(): GpuRenderMode = when (chipGroupWizardGpu.checkedChipId) {
        R.id.chipWizardGpuSafe -> GpuRenderMode.ZINK_SAFE
        R.id.chipWizardGpuSw -> GpuRenderMode.SOFTWARE_LLVMPIPE
        else -> GpuRenderMode.ZINK_HARDWARE
    }

    private fun selectedUiScaleMode(): UiScaleMode = when (chipGroupWizardScale.checkedChipId) {
        R.id.chipWizardScale15x -> UiScaleMode.SCALE_1_5X
        R.id.chipWizardScale2x -> UiScaleMode.SCALE_2X
        else -> UiScaleMode.AUTO
    }

    private fun startCreation() {
        creating = true
        cancelFlag.set(false)
        btnWizardClose.visibility = View.INVISIBLE
        btnWizardCancel.visibility = View.VISIBLE
        layoutWizardDoneActions.visibility = View.GONE
        progressWizardCircular.resetIndeterminate()
        progressWizardInstall.isIndeterminate = true
        progressWizardInstall.setProgressCompat(0, animate = false)
        tvStep4Title.text = getString(R.string.wizard_step4_creating)
        tvStep4Stage.text = getString(R.string.wizard_step4_preparing)
        tvStep4Stats.text = ""

        val containerId = pendingNewId.ifBlank { ContainerStore.generateContainerId(ContainerDistro.CUSTOM) }
        val finalName = etContainerName.text?.toString()?.trim().orEmpty()
            .ifEmpty { "Linux 容器" }
        val targetRootfs = containerStore.rootfsDir(containerId)
        val gpuMode = selectedGpuMode()
        val scaleMode = selectedUiScaleMode()
        val aptMirrorId = OnboardingPrefs.getSelectedAptMirrorId(this)
        val aptMirror = MirrorConfig.DEFAULT_APT_MIRRORS.firstOrNull { it.id == aptMirrorId }
            ?: MirrorConfig.DEFAULT_APT_MIRROR
        val dlMirror = MirrorConfig.DEFAULT_DOWNLOAD_MIRRORS.firstOrNull { it.id == selectedMirrorId }
            ?: MirrorConfig.DEFAULT_DOWNLOAD_MIRRORS.first()

        executor.execute {
            val result = runCatching {
                containerStore.ensureContainerDirectories(containerId)
                val progressCb: (RootfsManager.TransferProgress) -> Unit = { p ->
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        tvStep4Stage.text = p.stage
                        if (p.percent > 0 || p.totalBytes > 0L) {
                            val pct = p.percent.coerceIn(0, 100)
                            progressWizardCircular.isIndeterminate = false
                            progressWizardCircular.progress = pct
                            progressWizardInstall.isIndeterminate = false
                            progressWizardInstall.progress = pct
                        } else {
                            progressWizardCircular.isIndeterminate = true
                            progressWizardInstall.isIndeterminate = true
                        }
                        if (p.totalBytes > 0L) {
                            val speed = if (p.bytesPerSecond > 0L) {
                                " · ${ReadinessChecker.formatBytes(p.bytesPerSecond)}/s"
                            } else ""
                            tvStep4Stats.text = "${ReadinessChecker.formatBytes(p.bytesProcessed)} / ${ReadinessChecker.formatBytes(p.totalBytes)}$speed"
                        } else if (p.bytesProcessed > 0L) {
                            tvStep4Stats.text = ReadinessChecker.formatBytes(p.bytesProcessed)
                        }
                    }
                }

                val defaultEngine = if (PocketLxSettings.isRootAccessGranted(this)) {
                    PocketLxSettings.getDefaultContainerEngine(this)
                } else {
                    ContainerEngine.LXKERNEL
                }

                when (sourceType) {
                    SourceType.DOWNLOAD -> when (onlinePreset) {
                        OnlinePreset.ALPINE_CLI -> {
                            rootfsManager.installAlpineToDir(
                                targetDir = targetRootfs,
                                isCancelled = { cancelFlag.get() },
                                onProgress = progressCb
                            )
                            LinuxContainer(
                                id = containerId,
                                name = finalName,
                                distro = ContainerDistro.ALPINE,
                                osVersion = RootfsManager.ALPINE_VERSION,
                                desktop = DesktopEnvironment.NONE,
                                gpuMode = gpuMode,
                                uiScaleMode = scaleMode,
                                aptMirrorId = aptMirrorId,
                                hostname = LinuxContainer.suggestHostname(finalName, ContainerDistro.ALPINE),
                                engine = defaultEngine
                            )
                        }
                        OnlinePreset.ARCH_CLI -> {
                            rootfsManager.installArchToDir(
                                targetDir = targetRootfs,
                                aptMirror = aptMirror,
                                isCancelled = { cancelFlag.get() },
                                onProgress = progressCb
                            )
                            LinuxContainer(
                                id = containerId,
                                name = finalName,
                                distro = ContainerDistro.ARCH,
                                osVersion = RootfsManager.ARCH_VERSION,
                                desktop = DesktopEnvironment.NONE,
                                gpuMode = gpuMode,
                                uiScaleMode = scaleMode,
                                aptMirrorId = aptMirrorId,
                                hostname = LinuxContainer.suggestHostname(finalName, ContainerDistro.ARCH),
                                engine = defaultEngine
                            )
                        }
                        OnlinePreset.DEBIAN_XFCE -> {
                            val detected = rootfsManager.installDebianToDir(
                                targetDir = targetRootfs,
                                mirror = dlMirror,
                                aptMirror = aptMirror,
                                desktop = onlinePreset.desktop,
                                isCancelled = { cancelFlag.get() },
                                onProgress = progressCb
                            )
                            LinuxContainer(
                                id = containerId,
                                name = finalName,
                                distro = ContainerDistro.DEBIAN,
                                osVersion = "12 Bookworm",
                                desktop = detected,
                                gpuMode = gpuMode,
                                uiScaleMode = scaleMode,
                                aptMirrorId = aptMirrorId,
                                hostname = LinuxContainer.suggestHostname(finalName, ContainerDistro.DEBIAN),
                                engine = defaultEngine
                            )
                        }
                        OnlinePreset.DEEPIN_DDE -> {
                            val detected = rootfsManager.installDeepinToDir(
                                targetDir = targetRootfs,
                                mirror = dlMirror,
                                aptMirror = aptMirror,
                                desktop = onlinePreset.desktop,
                                isCancelled = { cancelFlag.get() },
                                onProgress = progressCb
                            )
                            LinuxContainer(
                                id = containerId,
                                name = finalName,
                                distro = ContainerDistro.DEEPIN,
                                osVersion = RootfsManager.DEEPIN_VERSION,
                                desktop = detected,
                                gpuMode = gpuMode,
                                uiScaleMode = scaleMode,
                                aptMirrorId = aptMirrorId,
                                hostname = LinuxContainer.suggestHostname(finalName, ContainerDistro.DEEPIN),
                                engine = defaultEngine
                            )
                        }
                        OnlinePreset.UBUNTU_KDE, OnlinePreset.UBUNTU_XFCE -> {
                            val detected = rootfsManager.installUbuntuToDir(
                                targetDir = targetRootfs,
                                mirror = dlMirror,
                                aptMirror = aptMirror,
                                desktop = onlinePreset.desktop,
                                isCancelled = { cancelFlag.get() },
                                onProgress = progressCb
                            )
                            LinuxContainer(
                                id = containerId,
                                name = finalName,
                                distro = ContainerDistro.UBUNTU,
                                osVersion = "24.04 LTS",
                                desktop = detected,
                                gpuMode = gpuMode,
                                uiScaleMode = scaleMode,
                                aptMirrorId = aptMirrorId,
                                hostname = LinuxContainer.suggestHostname(finalName, ContainerDistro.UBUNTU),
                                engine = defaultEngine
                            )
                        }
                    }
                    SourceType.LOCAL_ARCHIVE -> {
                        val uri = pickedArchiveUri ?: throw IllegalStateException("未选择本地镜像文件")
                        val detected = rootfsManager.importArchiveToDir(
                            uri = uri,
                            targetDir = targetRootfs,
                            distro = localDistro,
                            aptMirror = aptMirror,
                            preferredDesktop = localPreferredDesktop,
                            isCancelled = { cancelFlag.get() },
                            onProgress = progressCb
                        )
                        LinuxContainer(
                            id = containerId,
                            name = finalName,
                            distro = localDistro,
                            osVersion = localDistro.defaultVersion,
                            desktop = detected,
                            gpuMode = gpuMode,
                            uiScaleMode = scaleMode,
                            aptMirrorId = aptMirrorId,
                            hostname = LinuxContainer.suggestHostname(finalName, localDistro),
                            engine = defaultEngine
                        )
                    }
                    SourceType.CLONE -> {
                        val srcId = cloneSourceId ?: throw IllegalStateException("未选择克隆源")
                        val src = containerStore.getContainer(srcId)
                            ?: throw IllegalStateException("源容器不存在")
                        rootfsManager.cloneRootfs(
                            sourceRootfsDir = containerStore.rootfsDir(srcId),
                            targetRootfsDir = targetRootfs,
                            isCancelled = { cancelFlag.get() },
                            onProgress = progressCb
                        )
                        val clonedEngine = if (PocketLxSettings.isRootAccessGranted(this)) {
                            src.engine
                        } else {
                            ContainerEngine.LXKERNEL
                        }
                        src.copy(
                            id = containerId,
                            name = finalName,
                            gpuMode = gpuMode,
                            uiScaleMode = scaleMode,
                            hostname = LinuxContainer.suggestHostname(finalName, src.distro),
                            engine = clonedEngine,
                            createdAtEpochMs = System.currentTimeMillis(),
                            lastLaunchedAtEpochMs = 0L
                        )
                    }
                }.also { created ->
                    containerStore.saveContainer(created)
                    runCatching {
                        ContainerNetworkConfigHelper.syncNetworkConfig(applicationContext, targetRootfs, created)
                    }
                }
            }

            runOnUiThread {
                creating = false
                btnWizardClose.visibility = View.VISIBLE
                btnWizardCancel.visibility = View.GONE
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { created ->
                    createdContainerId = created.id
                    progressWizardCircular.setCompleted()
                    progressWizardInstall.isIndeterminate = false
                    progressWizardInstall.setProgressCompat(100, animate = true)
                    tvStep4Title.text = getString(R.string.wizard_step4_done)
                    tvStep4Stage.text = "${created.name} · ${created.localizedSubtitle(this)}\ncontainers/${created.id}/rootfs"
                    layoutWizardDoneActions.visibility = View.VISIBLE
                }.onFailure { err ->
                    runCatching { containerStore.deleteContainer(containerId) }
                    val msg = if (err is InterruptedIOException) {
                        getString(R.string.wizard_step4_cancelled)
                    } else {
                        "${getString(R.string.wizard_step4_failed)}: ${err.message}"
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    tvStep4Title.text = if (err is InterruptedIOException) {
                        getString(R.string.wizard_step4_cancelled)
                    } else {
                        getString(R.string.wizard_step4_failed)
                    }
                    tvStep4Stage.text = err.message ?: ""
                    progressWizardCircular.setFailed()
                    progressWizardInstall.isIndeterminate = false
                    layoutWizardDoneActions.visibility = View.VISIBLE
                    btnWizardLaunchNow.visibility = View.GONE
                }
            }
        }
    }

    private fun showMirrorDialog() {
        val mirrors = MirrorConfig.DEFAULT_DOWNLOAD_MIRRORS
        val labels = mirrors.map { it.localizedName(this) }.toTypedArray()
        val idx = mirrors.indexOfFirst { it.id == selectedMirrorId }.coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.wizard_mirror_label)
            .setSingleChoiceItems(labels, idx) { dialog, which ->
                selectedMirrorId = mirrors[which].id
                OnboardingPrefs.setSelectedImageMirrorId(this, selectedMirrorId)
                updateMirrorLabel()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun updateMirrorLabel() {
        val preset = MirrorConfig.DEFAULT_DOWNLOAD_MIRRORS.firstOrNull { it.id == selectedMirrorId }
            ?: MirrorConfig.DEFAULT_DOWNLOAD_MIRRORS.first()
        tvWizardMirrorValue.text = preset.localizedName(this)
    }

    private fun highlightCard(card: MaterialCardView, selected: Boolean) {
        val d = resources.displayMetrics.density
        card.setCardBackgroundColor(
            ContextCompat.getColor(this, if (selected) R.color.bg_card_selected else R.color.bg_card)
        )
        card.strokeColor = ContextCompat.getColor(
            this,
            if (selected) R.color.m3_primary_pill else R.color.border_subtle
        )
        card.strokeWidth = ((if (selected) 1.5f else 1f) * d).toInt().coerceAtLeast(1)
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
    }

    override fun onDestroy() {
        cancelFlag.set(true)
        executor.shutdownNow()
        envCheckExecutor.shutdownNow()
        super.onDestroy()
    }
}
