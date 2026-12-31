package io.github.wkbin.pocketlx.container

import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.TextInputEditText
import io.github.wkbin.pocketlx.R
import io.github.wkbin.pocketlx.RootfsManager
import io.github.wkbin.pocketlx.onboarding.OnboardingPrefs
import io.github.wkbin.pocketlx.onboarding.ReadinessChecker
import io.github.wkbin.pocketlx.rootfs.DesktopEnvironment
import io.github.wkbin.pocketlx.rootfs.MirrorConfig
import io.github.wkbin.pocketlx.settings.GpuRenderMode
import io.github.wkbin.pocketlx.settings.UiScaleMode
import java.io.InterruptedIOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class CreateContainerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CLONE_SOURCE_ID = "extra_clone_source_id"
        const val EXTRA_LAUNCH_CONTAINER_ID = "extra_launch_container_id"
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
        ALPINE_CLI(ContainerDistro.ALPINE, DesktopEnvironment.NONE, "Alpine Linux")
    }

    private lateinit var containerStore: ContainerStore
    private lateinit var rootfsManager: RootfsManager
    private val executor = Executors.newSingleThreadExecutor()
    private val cancelFlag = AtomicBoolean(false)

    private var currentStep = 1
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
    private lateinit var wizardFooter: FrameLayout
    private lateinit var btnWizardClose: ImageButton
    private lateinit var progressWizardTop: LinearProgressIndicator
    private lateinit var tvWizardStepCount: TextView
    private lateinit var btnWizardPrimary: MaterialButton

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
    private lateinit var progressWizardCircular: CircularProgressIndicator
    private lateinit var tvStep4Title: TextView
    private lateinit var tvStep4Stage: TextView
    private lateinit var progressWizardInstall: LinearProgressIndicator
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_create_container)

        containerStore = ContainerStore(this)
        rootfsManager = RootfsManager(this)
        existingContainers = containerStore.listContainers()
        selectedMirrorId = OnboardingPrefs.getSelectedImageMirrorId(this)

        bindViews()
        applyEdgeToEdgeInsets()
        setupListeners()

        val cloneExtra = intent.getStringExtra(EXTRA_CLONE_SOURCE_ID)
        if (!cloneExtra.isNullOrBlank() && existingContainers.any { it.id == cloneExtra }) {
            sourceType = SourceType.CLONE
            cloneSourceId = cloneExtra
            renderSourceSelection()
            goToStep(3)
        } else {
            cloneSourceId = existingContainers.firstOrNull()?.id
            renderSourceSelection()
            goToStep(1)
        }
    }

    private fun bindViews() {
        wizardRoot = findViewById(R.id.wizardRoot)
        wizardTopBar = findViewById(R.id.wizardTopBar)
        wizardFooter = findViewById(R.id.wizardFooter)
        btnWizardClose = findViewById(R.id.btnWizardClose)
        progressWizardTop = findViewById(R.id.progressWizardTop)
        tvWizardStepCount = findViewById(R.id.tvWizardStepCount)
        btnWizardPrimary = findViewById(R.id.btnWizardPrimary)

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

    private fun setupListeners() {
        btnWizardClose.setOnClickListener { handleWizardBackOrClose() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleWizardBackOrClose()
            }
        })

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
                Toast.makeText(this, "当前没有可克隆的已有容器", Toast.LENGTH_SHORT).show()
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
                R.id.chipDistroCustom -> ContainerDistro.CUSTOM
                else -> ContainerDistro.DEBIAN
            }
        }

        chipGroupLocalDesktop.setOnCheckedStateChangeListener { _, ids ->
            localPreferredDesktop = when (ids.firstOrNull()) {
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
            1 -> goToStep(2)
            2 -> {
                if (sourceType == SourceType.LOCAL_ARCHIVE && pickedArchiveUri == null) {
                    Toast.makeText(this, "请先选择本地镜像包文件", Toast.LENGTH_SHORT).show()
                    return
                }
                if (sourceType == SourceType.CLONE && cloneSourceId.isNullOrBlank()) {
                    Toast.makeText(this, "请先选择要克隆的容器", Toast.LENGTH_SHORT).show()
                    return
                }
                goToStep(3)
            }
            3 -> {
                goToStep(4)
                startCreation()
            }
        }
    }

    private fun handleWizardBackOrClose() {
        if (creating) {
            cancelFlag.set(true)
        } else if (currentStep in 2..3) {
            goToStep(currentStep - 1)
        } else {
            finish()
        }
    }

    private fun goToStep(step: Int) {
        currentStep = step
        progressWizardTop.progress = step
        tvWizardStepCount.text = "$step / 4"
        btnWizardClose.setImageResource(
            if (step in 2..3) R.drawable.ic_arrow_back else R.drawable.ic_close
        )

        step1View.visibility = if (step == 1) View.VISIBLE else View.GONE
        step2View.visibility = if (step == 2) View.VISIBLE else View.GONE
        step3View.visibility = if (step == 3) View.VISIBLE else View.GONE
        step4View.visibility = if (step == 4) View.VISIBLE else View.GONE
        wizardFooter.visibility = if (step < 4) View.VISIBLE else View.GONE

        when (step) {
            1 -> btnWizardPrimary.setText(R.string.wizard_next)
            2 -> {
                btnWizardPrimary.setText(R.string.wizard_next)
                renderStep2()
            }
            3 -> {
                btnWizardPrimary.setText(R.string.wizard_start_create)
                prepareStep3()
            }
            4 -> Unit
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
        highlightCard(cardPresetAlpine, onlinePreset == OnlinePreset.ALPINE_CLI)
        rowWizardMirror.visibility =
            if (onlinePreset == OnlinePreset.ALPINE_CLI) View.GONE else View.VISIBLE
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
        progressWizardCircular.isIndeterminate = true
        progressWizardInstall.progress = 0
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
                        progressWizardInstall.progress = p.percent.coerceIn(0, 100)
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
                                aptMirrorId = aptMirrorId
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
                                aptMirrorId = aptMirrorId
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
                            aptMirrorId = aptMirrorId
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
                        src.copy(
                            id = containerId,
                            name = finalName,
                            gpuMode = gpuMode,
                            uiScaleMode = scaleMode,
                            createdAtEpochMs = System.currentTimeMillis(),
                            lastLaunchedAtEpochMs = 0L
                        )
                    }
                }.also { created ->
                    containerStore.saveContainer(created)
                }
            }

            runOnUiThread {
                creating = false
                btnWizardClose.visibility = View.VISIBLE
                btnWizardCancel.visibility = View.GONE
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { created ->
                    createdContainerId = created.id
                    progressWizardCircular.isIndeterminate = false
                    progressWizardCircular.progress = 100
                    progressWizardInstall.progress = 100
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
                    progressWizardCircular.isIndeterminate = false
                    progressWizardCircular.progress = 0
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
        super.onDestroy()
    }
}
