package io.github.wkbin.pocketlx

import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "PocketLX"
        private const val MAX_OUTPUT_CHARS = 60_000
        private val ANSI_REGEX = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]|\u001B\\][^\u0007]*\u0007")
    }

    private lateinit var rootfsManager: RootfsManager
    private lateinit var session: PocketLxSession
    private val executor = Executors.newSingleThreadExecutor()

    private lateinit var tvStatus: TextView
    private lateinit var tvOutput: TextView
    private lateinit var scrollTerminal: ScrollView
    private lateinit var progressBar: ProgressBar
    private lateinit var etCommand: EditText
    private lateinit var btnSetup: Button
    private lateinit var btnSelfTest: Button
    private lateinit var btnTabTerminal: Button
    private lateinit var btnTabDesktop: Button
    private lateinit var panelTerminal: LinearLayout
    private lateinit var panelDesktop: FrameLayout
    private lateinit var tvDesktopInfo: TextView
    private lateinit var surfaceDesktop: SurfaceView

    private val outputBuffer = StringBuilder()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        rootfsManager = RootfsManager(this)
        session = PocketLxSession(
            loaderPath = rootfsManager.loaderFile.absolutePath,
            rootfsPath = rootfsManager.rootfsDir.absolutePath
        )

        bindViews()
        setupListeners()
        setupDesktopSurface()

        appendLine("=== PocketLX M1 (Direction B: Mobile Linux Workstation) ===")
        appendLine("Device: ${Build.MODEL} (${Build.HARDWARE}) | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        appendLine("Loader: ${rootfsManager.loaderFile.absolutePath} (exists=${rootfsManager.loaderFile.exists()}, exec=${rootfsManager.loaderFile.canExecute()})")
        appendLine("Rootfs: ${rootfsManager.rootfsDir.absolutePath}")
        appendLine("")

        Log.i(TAG, "Started on ${Build.MODEL} SDK=${Build.VERSION.SDK_INT} loader=${rootfsManager.loaderFile.absolutePath} exists=${rootfsManager.loaderFile.exists()} canExec=${rootfsManager.loaderFile.canExecute()}")

        val autoBootstrap = intent.getBooleanExtra("auto_bootstrap", false)
        val runSelfTest = intent.getBooleanExtra("run_selftest", false)
        val debugLoader = intent.getBooleanExtra("debug_loader", false)

        updateRootfsStatus()

        if (rootfsManager.isInstalled()) {
            if (runSelfTest) {
                executeSelfTestSuite(debugLoader)
            } else {
                startInteractiveShell(debugLoader)
            }
        } else if (autoBootstrap) {
            bootstrapAlpine(runSelfTestAfter = runSelfTest, debugLoader = debugLoader)
        } else {
            appendLine("[Info] Alpine rootfs not installed yet. Tap 'Setup' to download & extract Alpine ${RootfsManager.ALPINE_VERSION} (aarch64).")
        }
    }

    private fun bindViews() {
        tvStatus = findViewById(R.id.tvStatus)
        tvOutput = findViewById(R.id.tvOutput)
        scrollTerminal = findViewById(R.id.scrollTerminal)
        progressBar = findViewById(R.id.progressBar)
        etCommand = findViewById(R.id.etCommand)
        btnSetup = findViewById(R.id.btnSetup)
        btnSelfTest = findViewById(R.id.btnSelfTest)
        btnTabTerminal = findViewById(R.id.btnTabTerminal)
        btnTabDesktop = findViewById(R.id.btnTabDesktop)
        panelTerminal = findViewById(R.id.panelTerminal)
        panelDesktop = findViewById(R.id.panelDesktop)
        tvDesktopInfo = findViewById(R.id.tvDesktopInfo)
        surfaceDesktop = findViewById(R.id.surfaceDesktop)
    }

    private fun setupListeners() {
        btnSetup.setOnClickListener {
            bootstrapAlpine(runSelfTestAfter = false, debugLoader = false)
        }

        btnSelfTest.setOnClickListener {
            if (!rootfsManager.isInstalled()) {
                bootstrapAlpine(runSelfTestAfter = true, debugLoader = false)
            } else {
                executeSelfTestSuite(debugLoader = false)
            }
        }

        btnTabTerminal.setOnClickListener {
            panelTerminal.visibility = View.VISIBLE
            panelDesktop.visibility = View.GONE
        }

        btnTabDesktop.setOnClickListener {
            panelTerminal.visibility = View.GONE
            panelDesktop.visibility = View.VISIBLE
        }

        findViewById<Button>(R.id.btnSend).setOnClickListener { sendInputCommand() }
        etCommand.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                sendInputCommand()
                true
            } else {
                false
            }
        }

        findViewById<Button>(R.id.btnQuickId).setOnClickListener { runOrSend("id") }
        findViewById<Button>(R.id.btnQuickUname).setOnClickListener { runOrSend("uname -a") }
        findViewById<Button>(R.id.btnQuickOs).setOnClickListener { runOrSend("cat /etc/os-release") }
        findViewById<Button>(R.id.btnQuickApk).setOnClickListener { runOrSend("apk update") }
        findViewById<Button>(R.id.btnQuickBench).setOnClickListener { runOrSendBenchmark() }
        findViewById<Button>(R.id.btnQuickClear).setOnClickListener {
            outputBuffer.clear()
            tvOutput.text = ""
        }
    }

    private fun setupDesktopSurface() {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(dm)
        val socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else Build.BOARD
        val info = """
            Display: ${dm.widthPixels} x ${dm.heightPixels} @ ${dm.densityDpi} dpi
            SoC: ${Build.HARDWARE} ($socModel)
            ABI: ${Build.SUPPORTED_ABIS.joinToString(", ")}
            Socket: /tmp/wayland-0 (M2 embedded compositor)
            Render path: AHardwareBuffer -> SurfaceView (zero-copy)
        """.trimIndent()
        tvDesktopInfo.text = info

        surfaceDesktop.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                Log.i(TAG, "Desktop SurfaceView created")
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                Log.i(TAG, "Desktop SurfaceView resized: ${width}x${height}")
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                Log.i(TAG, "Desktop SurfaceView destroyed")
            }
        })
    }

    private fun updateRootfsStatus() {
        val installed = rootfsManager.isInstalled()
        tvStatus.text = if (installed) {
            "Alpine ${RootfsManager.ALPINE_VERSION} ready · seccomp-bpf + SIGSYS"
        } else {
            "Rootfs not installed · tap Setup"
        }
    }

    private fun sendInputCommand() {
        val cmd = etCommand.text.toString().trim()
        if (cmd.isEmpty()) return
        etCommand.text.clear()
        runOrSend(cmd)
    }

    private fun runOrSend(cmd: String) {
        if (!rootfsManager.isInstalled()) {
            appendLine("[Warn] Please tap 'Setup' first to install Alpine rootfs.")
            return
        }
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

    private fun runOrSendBenchmark() {
        if (!rootfsManager.isInstalled()) {
            appendLine("[Warn] Install Alpine rootfs first.")
            return
        }
        appendLine("=== Running Syscall Benchmark (5,000 iterations) ===")
        executor.execute {
            val benchCmd = """
                i=0
                while [ ${'$'}i -lt 5000 ]; do
                    test -e /etc/os-release
                    i=${'$'}((i + 1))
                done
                echo DONE_5000
            """.trimIndent()
            val t0 = System.currentTimeMillis()
            val (code, out) = session.runCommandBlocking(benchCmd)
            val dt = System.currentTimeMillis() - t0
            Log.i(TAG, "BENCH exit=$code wall_ms=$dt out=${out.trim()}")
            runOnUiThread {
                appendRaw(out)
                appendLine("[benchmark exit=$code, wall=${dt}ms for 5000 stat iterations]")
            }
        }
    }

    private fun bootstrapAlpine(runSelfTestAfter: Boolean, debugLoader: Boolean) {
        btnSetup.isEnabled = false
        btnSelfTest.isEnabled = false
        progressBar.visibility = View.VISIBLE
        progressBar.progress = 0
        appendLine("[Setup] Installing Alpine ${RootfsManager.ALPINE_VERSION} (aarch64)...")
        Log.i(TAG, "Starting Alpine bootstrap")

        executor.execute {
            try {
                rootfsManager.installAlpine { stage, pct ->
                    runOnUiThread {
                        tvStatus.text = stage
                        progressBar.progress = pct
                    }
                }
                runOnUiThread {
                    progressBar.visibility = View.GONE
                    btnSetup.isEnabled = true
                    btnSelfTest.isEnabled = true
                    updateRootfsStatus()
                    appendLine("[Setup] Alpine ${RootfsManager.ALPINE_VERSION} installed successfully!")
                    if (runSelfTestAfter) {
                        executeSelfTestSuite(debugLoader)
                    } else {
                        startInteractiveShell(debugLoader)
                    }
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Alpine bootstrap failed", e)
                runOnUiThread {
                    progressBar.visibility = View.GONE
                    btnSetup.isEnabled = true
                    btnSelfTest.isEnabled = true
                    tvStatus.text = "Setup failed"
                    appendLine("[ERROR] Setup failed: ${e.message}")
                }
            }
        }
    }

    private fun startInteractiveShell(debugLoader: Boolean) {
        appendLine("[Shell] Launching /bin/sh inside Alpine rootfs...")
        val ok = session.startShell(
            onOutput = { chunk ->
                runOnUiThread { appendRaw(chunk) }
            },
            onExit = { code ->
                runOnUiThread {
                    appendLine("\n[Shell exited with code $code]")
                }
            },
            debugLog = debugLoader
        )
        if (!ok) {
            appendLine("[ERROR] Failed to spawn /bin/sh via liblxloader.so")
            Log.e(TAG, "startShell failed")
        }
    }

    private fun executeSelfTestSuite(debugLoader: Boolean) {
        btnSelfTest.isEnabled = false
        appendLine("")
        appendLine("========== PocketLX M1 Self-Test Suite ==========")
        Log.i(TAG, "SELFTEST_BEGIN")

        executor.execute {
            session.stop()
            val tests = listOf(
                Triple("T1_ID", "id", "uid=0(root) gid=0(root)"),
                Triple("T2_OS_RELEASE", "cat /etc/os-release", "3.21"),
                Triple("T3_PWD_LS", "pwd && ls /", "bin"),
                Triple("T4_PIPE_FORK", "/bin/sh -c 'ls /bin | wc -l'", ""),
                Triple(
                    "T5_SHEBANG",
                    "printf '#!/bin/sh\\necho POCKETLX_OK\\n' > /tmp/test.sh && chmod +x /tmp/test.sh && /tmp/test.sh",
                    "POCKETLX_OK"
                ),
                Triple(
                    "T6_SYMLINK_PROC",
                    "readlink /etc/os-release && ls -d /proc/self /dev/null /dev/shm",
                    "os-release"
                ),
                Triple(
                    "T7_BENCH_5000",
                    "i=0; while [ \$i -lt 5000 ]; do test -e /etc/os-release; i=\$((i+1)); done; echo DONE_5000",
                    "DONE_5000"
                )
            )

            var passed = 0
            for ((name, cmd, expect) in tests) {
                val t0 = System.currentTimeMillis()
                val (code, rawOut) = session.runCommandBlocking(cmd, debugLog = debugLoader)
                val dt = System.currentTimeMillis() - t0
                val clean = rawOut.trim()
                val ok = (code == 0) && (expect.isEmpty() || clean.contains(expect)) &&
                    !(name == "T4_PIPE_FORK" && (clean.toIntOrNull() ?: 0) <= 0)
                if (ok) passed++

                val tag = if (ok) "PASS" else "FAIL"
                val summary = "[$tag] $name (exit=$code, ${dt}ms): ${clean.replace("\n", " | ")}"
                Log.i(TAG, "SELFTEST $summary")
                runOnUiThread { appendLine(summary) }
            }

            val finalMsg = "SELFTEST_DONE passed=$passed/${tests.size}"
            Log.i(TAG, finalMsg)
            runOnUiThread {
                appendLine("========== $finalMsg ==========")
                appendLine("")
                btnSelfTest.isEnabled = true
                startInteractiveShell(debugLoader = false)
            }
        }
    }

    private fun appendLine(line: String) {
        appendRaw(line + "\n")
    }

    private fun appendRaw(text: String) {
        val cleaned = ANSI_REGEX.replace(text, "").replace("\r", "")
        outputBuffer.append(cleaned)
        if (outputBuffer.length > MAX_OUTPUT_CHARS) {
            outputBuffer.delete(0, outputBuffer.length - MAX_OUTPUT_CHARS)
        }
        tvOutput.text = outputBuffer.toString()
        scrollTerminal.post {
            scrollTerminal.fullScroll(View.FOCUS_DOWN)
        }
    }

    override fun onDestroy() {
        session.stop()
        executor.shutdownNow()
        super.onDestroy()
    }
}
