package io.github.wkbin.pocketlx.container

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.wkbin.pocketlx.R
import io.github.wkbin.pocketlx.desktop.DesktopActivity

class ContainerKeepAliveService : Service() {

    companion object {
        const val CHANNEL_ID = "pocketlx_container_keepalive"
        const val NOTIFICATION_ID = 1042
        const val ACTION_START = "io.github.wkbin.pocketlx.action.START_KEEPALIVE"
        const val ACTION_STOP = "io.github.wkbin.pocketlx.action.STOP_CONTAINER"
        const val EXTRA_CONTAINER_ID = "extra_container_id"
        const val EXTRA_CONTAINER_NAME = "extra_container_name"
        const val EXTRA_IS_HEADLESS = "extra_is_headless"

        fun start(
            context: Context,
            containerId: String,
            containerName: String,
            isHeadless: Boolean = false
        ) {
            val intent = Intent(context.applicationContext, ContainerKeepAliveService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_CONTAINER_ID, containerId)
                putExtra(EXTRA_CONTAINER_NAME, containerName)
                putExtra(EXTRA_IS_HEADLESS, isHeadless)
            }
            runCatching {
                ContextCompat.startForegroundService(context.applicationContext, intent)
            }
        }

        fun refreshOrStop(context: Context) {
            if (ContainerRuntimeManager.activeDesktopContainerId != null) {
                return
            }
            val headless = ContainerRuntimeManager.firstActiveHeadless()
            if (headless != null) {
                start(context, headless.first, headless.second, isHeadless = true)
            } else {
                stop(context)
            }
        }

        fun stopOrFallbackToHeadless(context: Context) {
            val headless = ContainerRuntimeManager.firstActiveHeadless()
            if (headless != null) {
                start(context, headless.first, headless.second, isHeadless = true)
            } else {
                stop(context)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context.applicationContext, ContainerKeepAliveService::class.java)
            runCatching {
                context.applicationContext.stopService(intent)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            ContainerRuntimeManager.requestStopAll()
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }

        val isHeadless = intent?.getBooleanExtra(EXTRA_IS_HEADLESS, false) ?: false
        val containerId = intent?.getStringExtra(EXTRA_CONTAINER_ID)
            ?: ContainerRuntimeManager.activeDesktopContainerId
            ?: ContainerRuntimeManager.firstActiveHeadless()?.first.orEmpty()
        val containerName = intent?.getStringExtra(EXTRA_CONTAINER_NAME)
            ?.takeIf { it.isNotBlank() }
            ?: ContainerRuntimeManager.firstActiveHeadless()?.second
            ?: "Linux"

        ensureChannel()
        val notification = buildNotification(containerId, containerName, isHeadless)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Throwable) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopForegroundCompat()
        super.onDestroy()
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.keepalive_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.keepalive_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(
        containerId: String,
        containerName: String,
        isHeadless: Boolean
    ): Notification {
        val openAsHeadless = isHeadless && ContainerRuntimeManager.activeDesktopContainerId == null
        val openIntent = if (openAsHeadless) {
            Intent(this, ContainerDetailActivity::class.java).apply {
                if (containerId.isNotBlank()) {
                    putExtra(ContainerDetailActivity.EXTRA_CONTAINER_ID, containerId)
                }
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        } else {
            Intent(this, DesktopActivity::class.java).apply {
                if (containerId.isNotBlank()) {
                    putExtra(DesktopActivity.EXTRA_CONTAINER_ID, containerId)
                }
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val openPending = PendingIntent.getActivity(this, 0, openIntent, piFlags)

        val stopIntent = Intent(this, ContainerKeepAliveService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(this, 1, stopIntent, piFlags)

        val contentText = getString(
            if (openAsHeadless) R.string.keepalive_notif_text_headless else R.string.keepalive_notif_text
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(getString(R.string.keepalive_notif_title, containerName))
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPending)
            .addAction(R.drawable.ic_stop_square, getString(R.string.keepalive_notif_stop), stopPending)
            .build()
    }
}
