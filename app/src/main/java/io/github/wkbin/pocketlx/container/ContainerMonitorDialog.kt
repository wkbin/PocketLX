package io.github.wkbin.pocketlx.container

import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.wkbin.pocketlx.R
import io.github.wkbin.pocketlx.onboarding.ReadinessChecker
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

object ContainerMonitorDialog {

    fun show(
        context: Context,
        containerName: String,
        rootfsDir: File,
        gpuSummary: String,
        useRoot: Boolean = false
    ) {
        val d = context.resources.displayMetrics.density
        val pad = (16f * d).toInt()
        val mainHandler = Handler(Looper.getMainLooper())
        val executor = Executors.newSingleThreadExecutor()

        var dismissed = false
        var prevTicks: Map<Int, Long> = emptyMap()
        var lastScanMs = 0L

        fun isHostAlive(): Boolean =
            (context as? Activity)?.let { !it.isFinishing && !it.isDestroyed } ?: true

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10f * d).toInt(), pad, (6f * d).toInt())
        }

        val tvSummary = TextView(context).apply {
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
        }
        val tvHostMem = TextView(context).apply {
            textSize = 12f
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            setPadding(0, (3f * d).toInt(), 0, 0)
        }
        val tvGpu = TextView(context).apply {
            textSize = 12f
            setTextColor(ContextCompat.getColor(context, R.color.accent_cyan))
            setPadding(0, (2f * d).toInt(), 0, (10f * d).toInt())
        }
        root.addView(tvSummary)
        root.addView(tvHostMem)
        root.addView(tvGpu)

        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (340f * d).toInt()
            )
            addView(listContainer)
        }
        root.addView(scroll)

        lateinit var refreshOnce: () -> Unit

        fun renderSnapshot(snap: ContainerMonitorSnapshot) {
            tvSummary.text = String.format(
                Locale.US,
                context.getString(R.string.monitor_summary),
                snap.processes.size,
                ReadinessChecker.formatBytes(snap.totalRssKb * 1024L),
                snap.totalCpuPercent
            )
            tvHostMem.text = context.getString(
                R.string.monitor_host_mem,
                ReadinessChecker.formatBytes(snap.hostMemAvailKb * 1024L),
                ReadinessChecker.formatBytes(snap.hostMemTotalKb * 1024L)
            )
            tvGpu.text = context.getString(R.string.monitor_gpu_label, snap.gpuSummary)

            listContainer.removeAllViews()
            if (snap.processes.isEmpty()) {
                val empty = TextView(context).apply {
                    text = context.getString(R.string.monitor_empty)
                    textSize = 13f
                    gravity = Gravity.CENTER
                    setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                    setPadding(0, (48f * d).toInt(), 0, (48f * d).toInt())
                }
                listContainer.addView(empty)
                return
            }

            snap.processes.forEachIndexed { idx, proc ->
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundResource(
                        when {
                            snap.processes.size == 1 -> R.drawable.bg_m3_group_single
                            idx == 0 -> R.drawable.bg_m3_group_top
                            idx == snap.processes.lastIndex -> R.drawable.bg_m3_group_bottom
                            else -> R.drawable.bg_m3_group_mid
                        }
                    )
                    setPadding((12f * d).toInt(), (9f * d).toInt(), (10f * d).toInt(), (9f * d).toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        if (idx > 0) topMargin = (3f * d).toInt()
                    }
                }

                val infoCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val tvTitle = TextView(context).apply {
                    text = "${proc.name}  (PID ${proc.pid})"
                    textSize = 13f
                    setTypeface(null, Typeface.BOLD)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                }
                val tvStats = TextView(context).apply {
                    val ram = ReadinessChecker.formatBytes(proc.rssKb * 1024L)
                    text = String.format(Locale.US, "%s · %.1f%% CPU · %dT", ram, proc.cpuPercent, proc.threads)
                    textSize = 11.5f
                    setTextColor(ContextCompat.getColor(context, R.color.accent_cyan))
                }
                val tvCmd = TextView(context).apply {
                    text = proc.command
                    textSize = 10.5f
                    typeface = Typeface.MONOSPACE
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                }
                infoCol.addView(tvTitle)
                infoCol.addView(tvStats)
                infoCol.addView(tvCmd)

                val btnKill = MaterialButton(context).apply {
                    text = context.getString(R.string.monitor_action_kill)
                    textSize = 11f
                    isAllCaps = false
                    minWidth = 0
                    minimumWidth = 0
                    minHeight = 0
                    minimumHeight = 0
                    insetTop = 0
                    insetBottom = 0
                    cornerRadius = (14f * d).toInt()
                    setPadding((10f * d).toInt(), (4f * d).toInt(), (10f * d).toInt(), (4f * d).toInt())
                    setTextColor(ContextCompat.getColor(context, R.color.accent_red))
                    backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.badge_err_bg))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        (30f * d).toInt()
                    ).apply {
                        marginStart = (8f * d).toInt()
                    }
                    setOnClickListener {
                        if (dismissed || !isHostAlive()) return@setOnClickListener
                        MaterialAlertDialogBuilder(context)
                            .setTitle(context.getString(R.string.monitor_kill_confirm_title, proc.name, proc.pid))
                            .setPositiveButton(R.string.monitor_action_kill) { _, _ ->
                                val ok = ContainerProcessMonitor.terminateProcess(proc.pid, force = false, useRoot = useRoot)
                                if (isHostAlive()) {
                                    Toast.makeText(
                                        context,
                                        if (ok) context.getString(R.string.monitor_kill_sent, proc.pid)
                                        else context.getString(R.string.monitor_kill_failed, proc.pid),
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                                mainHandler.postDelayed({ if (!dismissed && isHostAlive()) refreshOnce() }, 300L)
                            }
                            .setNeutralButton(R.string.monitor_action_force_kill) { _, _ ->
                                val ok = ContainerProcessMonitor.terminateProcess(proc.pid, force = true, useRoot = useRoot)
                                if (isHostAlive()) {
                                    Toast.makeText(
                                        context,
                                        if (ok) context.getString(R.string.monitor_kill_sent, proc.pid)
                                        else context.getString(R.string.monitor_kill_failed, proc.pid),
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                                mainHandler.postDelayed({ if (!dismissed && isHostAlive()) refreshOnce() }, 300L)
                            }
                            .setNegativeButton(R.string.action_cancel, null)
                            .show()
                    }
                }

                row.addView(infoCol)
                row.addView(btnKill)
                listContainer.addView(row)
            }
        }

        refreshOnce = {
            if (!dismissed && isHostAlive() && !executor.isShutdown) {
                runCatching {
                    executor.execute {
                        val now = System.currentTimeMillis()
                        val elapsedSec = if (lastScanMs > 0L) (now - lastScanMs) / 1000.0 else 0.0
                        val snap = ContainerProcessMonitor.scanContainer(
                            rootfsDir = rootfsDir,
                            prevCpuTicks = prevTicks,
                            elapsedSec = elapsedSec,
                            gpuSummary = gpuSummary,
                            useRoot = useRoot
                        )
                        prevTicks = snap.processes.associate { it.pid to it.cpuTicks }
                        lastScanMs = now
                        mainHandler.post {
                            if (!dismissed && isHostAlive()) {
                                renderSnapshot(snap)
                            }
                        }
                    }
                }
            }
        }

        val periodic = object : Runnable {
            override fun run() {
                if (!dismissed) {
                    refreshOnce()
                    mainHandler.postDelayed(this, 1500L)
                }
            }
        }

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(context.getString(R.string.monitor_title, containerName))
            .setView(root)
            .setNeutralButton(R.string.monitor_refresh, null)
            .setPositiveButton(R.string.action_close, null)
            .create()

        dialog.setOnDismissListener {
            dismissed = true
            mainHandler.removeCallbacks(periodic)
            executor.shutdownNow()
        }
        dialog.show()
        dialog.getButton(DialogInterface.BUTTON_NEUTRAL)?.setOnClickListener {
            refreshOnce()
        }
        mainHandler.post(periodic)
    }
}
