package io.github.wkbin.pocketlx.shell

import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton
import io.github.wkbin.pocketlx.MainActivity
import io.github.wkbin.pocketlx.PocketLxSession
import io.github.wkbin.pocketlx.R
import io.github.wkbin.pocketlx.RootfsManager
import io.github.wkbin.pocketlx.container.ContainerRuntimeManager
import io.github.wkbin.pocketlx.container.ContainerStore
import io.github.wkbin.pocketlx.onboarding.DiagnosticsExporter
import io.github.wkbin.pocketlx.storage.SharedStorageHelper
import java.io.File
import java.util.concurrent.Executors

class ContainerShellActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CONTAINER_ID = "extra_container_id"
        private const val MAX_OUTPUT_CHARS = 60_000
        private val ANSI_REGEX = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]|\u001B\\][^\u0007]*\u0007")
    }

    private lateinit var containerStore: ContainerStore
    private lateinit var rootfsManager: RootfsManager
    private lateinit var session: PocketLxSession
    private val executor = Executors.newSingleThreadExecutor()

    private var containerId: String = ""
    private var rootfsDir: File = File("")
    private val outputBuffer = StringBuilder()

    private lateinit var shellRoot: LinearLayout
    private lateinit var shellHeader: LinearLayout
    private lateinit var shellInputBar: LinearLayout
    private lateinit var btnShellBack: ImageButton
    private lateinit var tvShellTitle: TextView
    private lateinit var tvShellSubtitle: TextView
    private lateinit var btnShellDiagnostics: MaterialButton
    private lateinit var scrollShell: ScrollView
    private lateinit var tvShellOutput: TextView
    private lateinit var etShellCommand: EditText
    private lateinit var btnShellSend: MaterialButton

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_container_shell)

        containerStore = ContainerStore(this)
        containerStore.migrateLegacyIfNeeded()
        rootfsManager = RootfsManager(this)

        val requestedId = intent.getStringExtra(EXTRA_CONTAINER_ID)
        val container = requestedId?.let { containerStore.getContainer(it) }
            ?: containerStore.listContainers().firstOrNull()

        if (container != null) {
            containerId = container.id
            rootfsDir = containerStore.rootfsDir(container.id)
        } else {
            Toast.makeText(this, R.string.shell_no_container, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        session = PocketLxSession(
            loaderPath = rootfsManager.loaderFile.absolutePath,
            rootfsPath = rootfsDir.absolutePath
        )

        bindViews()
        applyEdgeToEdgeInsets()

        tvShellTitle.text = "${container.name} · root Shell"
        tvShellSubtitle.text = getString(R.string.shell_isolation_sub, container.id)

        btnShellBack.setOnClickListener { navigateBackToHub() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                navigateBackToHub()
            }
        })
        btnShellDiagnostics.setOnClickListener { exportDiagnostics() }
        btnShellSend.setOnClickListener { sendInputCommand() }
        etShellCommand.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                sendInputCommand()
                true
            } else false
        }
        findViewById<MaterialButton>(R.id.btnQuickId).setOnClickListener { runOrSend("id") }
        findViewById<MaterialButton>(R.id.btnQuickUname).setOnClickListener { runOrSend("uname -a") }
        findViewById<MaterialButton>(R.id.btnQuickOs).setOnClickListener { runOrSend("cat /etc/os-release") }
        findViewById<MaterialButton>(R.id.btnQuickClear).setOnClickListener {
            outputBuffer.clear()
            tvShellOutput.text = ""
        }

        val sub = container.localizedSubtitle(this)
        val bannerText = if (sub.startsWith(container.name, ignoreCase = true)) {
            sub
        } else {
            "${container.name} · $sub"
        }
        appendLine("=== $bannerText ===")
        appendLine("Rootfs: ${rootfsDir.absolutePath}")
        appendLine("")

        val debugLoader = intent.getBooleanExtra("debug_loader", false)
        val autoExec = intent.getStringExtra(MainActivity.EXTRA_AUTO_LAUNCH_EXEC)?.takeIf { it.isNotBlank() }
        val sharedHost = SharedStorageHelper.resolveHostSharedDir(this, container.sharedStorageEnabled)
        startInteractiveShell(debugLoader, sharedHost?.absolutePath)
        if (autoExec != null) {
            shellRoot.postDelayed({
                if (!isFinishing && !isDestroyed) runOrSend(autoExec)
            }, 400L)
        }
    }

    private fun bindViews() {
        shellRoot = findViewById(R.id.shellRoot)
        shellHeader = findViewById(R.id.shellHeader)
        shellInputBar = findViewById(R.id.shellInputBar)
        btnShellBack = findViewById(R.id.btnShellBack)
        tvShellTitle = findViewById(R.id.tvShellTitle)
        tvShellSubtitle = findViewById(R.id.tvShellSubtitle)
        btnShellDiagnostics = findViewById(R.id.btnShellDiagnostics)
        scrollShell = findViewById(R.id.scrollShell)
        tvShellOutput = findViewById(R.id.tvShellOutput)
        etShellCommand = findViewById(R.id.etShellCommand)
        btnShellSend = findViewById(R.id.btnShellSend)
    }

    private fun applyEdgeToEdgeInsets() {
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, shellRoot).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }
        val baseHeaderTop = shellHeader.paddingTop
        val baseInputBottom = shellInputBar.paddingBottom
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
            shellInputBar.setPadding(
                shellInputBar.paddingLeft,
                shellInputBar.paddingTop,
                shellInputBar.paddingRight,
                baseInputBottom + maxOf(bars.bottom, ime.bottom)
            )
            insets
        }
        ViewCompat.requestApplyInsets(shellRoot)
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

    private fun startInteractiveShell(debugLoader: Boolean, sharedHostPath: String? = null) {
        val shellBin = when {
            File(rootfsDir, "bin/bash").exists() -> "/bin/bash"
            File(rootfsDir, "usr/bin/bash").exists() -> "/usr/bin/bash"
            else -> "/bin/sh"
        }
        val env = buildList {
            add("HOME=/root")
            add("USER=root")
            add("LOGNAME=root")
            add("TERM=xterm-256color")
            add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
            if (!sharedHostPath.isNullOrBlank()) {
                add("__POCKETLX_SHARED_HOST=$sharedHostPath")
            }
        }.toTypedArray()
        val ok = session.startCommand(
            guestCmd = shellBin,
            args = arrayOf("-l"),
            env = env,
            onOutput = { chunk -> runOnUiThread { appendRaw(chunk) } },
            onExit = { code ->
                ContainerRuntimeManager.setShellActive(containerId, false)
                runOnUiThread { appendLine("\n[Shell exited with code $code]") }
            },
            debugLog = debugLoader,
            targetRootfsPath = rootfsDir.absolutePath
        )
        if (ok) {
            ContainerRuntimeManager.setShellActive(containerId, true)
        } else {
            appendLine("[ERROR] Failed to launch $shellBin in ${rootfsDir.absolutePath}")
        }
    }

    private fun sendInputCommand() {
        val cmd = etShellCommand.text.toString().trim()
        if (cmd.isEmpty()) return
        etShellCommand.text.clear()
        runOrSend(cmd)
    }

    private fun runOrSend(cmd: String) {
        if (session.isRunning()) {
            session.sendLine(cmd)
        } else {
            appendLine("$ $cmd")
            executor.execute {
                val (code, out) = session.runCommandBlocking(cmd)
                runOnUiThread {
                    if (out.isNotEmpty()) appendRaw(out)
                    if (!out.endsWith("\n")) appendLine("")
                    appendLine("[exit=$code]")
                }
            }
        }
    }

    private fun exportDiagnostics() {
        btnShellDiagnostics.isEnabled = false
        executor.execute {
            val res = DiagnosticsExporter.exportBundle(applicationContext, rootfsDir, "")
            runOnUiThread {
                btnShellDiagnostics.isEnabled = true
                res.onSuccess { file ->
                    DiagnosticsExporter.shareBundle(this, file)
                }.onFailure { err ->
                    Toast.makeText(this, "导出失败：${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun appendLine(line: String) = appendRaw(line + "\n")

    private fun appendRaw(text: String) {
        val cleaned = ANSI_REGEX.replace(text, "").replace("\r", "")
        outputBuffer.append(cleaned)
        if (outputBuffer.length > MAX_OUTPUT_CHARS) {
            outputBuffer.delete(0, outputBuffer.length - MAX_OUTPUT_CHARS)
        }
        tvShellOutput.text = outputBuffer.toString()
        scrollShell.post { scrollShell.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    override fun onDestroy() {
        ContainerRuntimeManager.setShellActive(containerId, false)
        session.stop()
        executor.shutdownNow()
        super.onDestroy()
    }
}
