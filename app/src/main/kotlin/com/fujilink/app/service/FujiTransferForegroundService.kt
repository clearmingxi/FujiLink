package com.fujilink.app.service

import android.Manifest.permission.POST_NOTIFICATIONS
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.fujilink.app.FujiLinkApplication
import com.fujilink.app.MainActivity
import com.fujilink.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class FujiTransferForegroundService : Service() {
    private val transfers get() = (application as FujiLinkApplication).container.foreground
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val notifications by lazy { checkNotNull(getSystemService(NotificationManager::class.java)) }
    private var updates: Job? = null
    private var foreground = false
    private var displayed: TransferNotice? = null

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(NotificationChannel(CHANNEL_ID,
            getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notice = transfers.notice.value
        if (!foreground) {
            // Even if the connection ended while the start was in flight, satisfy the platform's promotion deadline.
            val initial = notice ?: TransferNotice(R.string.notification_connecting)
            foreground = startForegroundSafely(transfers::recordStartFailure) {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(initial),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            }
            if (!foreground) {
                stopSelf()
                return START_NOT_STICKY
            }
            displayed = initial
        }
        if (notice == null) {
            finishForeground()
            return START_NOT_STICKY
        }
        if (notice != displayed) updateNotification(notice)
        when (intent?.action) {
            ACTION_PAUSE -> transfers.runAction(NotificationAction.PAUSE)
            ACTION_CANCEL -> transfers.runAction(NotificationAction.CANCEL)
        }
        if (updates?.isActive != true) {
            updates = scope.launch {
                transfers.notice.collect { current ->
                    if (current == null) finishForeground()
                    else if (current != displayed && foreground) {
                        updateNotification(current)
                        delay(400) // Coalesce fast USB chunks to stay under the notification update rate limit.
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        removeNotification()
        super.onDestroy()
    }

    private fun finishForeground() {
        removeNotification()
        stopSelf()
    }

    private fun updateNotification(notice: TransferNotice) {
        if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            notifications.notify(NOTIFICATION_ID, notification(notice))
            displayed = notice
        }
    }

    private fun removeNotification() {
        if (foreground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
            displayed = null
        }
    }

    private fun notification(notice: TransferNotice): Notification = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_transfer)
        .setContentTitle(getString(notice.title))
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE))
        .setCategory(NotificationCompat.CATEGORY_PROGRESS)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .apply {
            notice.progress?.let { progress ->
                setContentText(getString(R.string.notification_progress, progress.complete, progress.total, progress.speed))
                setProgress(100, progress.percent ?: 0, progress.percent == null)
            }
            if (notice.canPause) addAction(0, getString(R.string.notification_pause), command(ACTION_PAUSE))
            if (notice.canCancel) addAction(0, getString(R.string.notification_cancel), command(ACTION_CANCEL))
        }
        .build()

    private fun command(action: String): PendingIntent = PendingIntent.getService(this, 0,
        Intent(this, FujiTransferForegroundService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE)

    companion object {
        internal const val CHANNEL_ID = "camera_transfer"
        internal const val NOTIFICATION_ID = 1
        internal const val ACTION_PAUSE = "com.fujilink.app.PAUSE_TRANSFERS"
        internal const val ACTION_CANCEL = "com.fujilink.app.CANCEL_TRANSFERS"
    }
}
