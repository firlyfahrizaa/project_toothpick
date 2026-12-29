package com.toothpick.downloader.service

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
import com.toothpick.downloader.MainActivity
import com.toothpick.downloader.ToothpickApp
import com.toothpick.downloader.formatSpeed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import uniffi.toothpick_core.DownloadStatus

class DownloadForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        val initial = buildNotification("Preparing downloads...", 0, 0, true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                initial,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, initial)
        }

        val repo = (application as ToothpickApp).repository
        scope.launch {
            repo.downloads.collectLatest { items ->
                val active = items.filter {
                    it.status == DownloadStatus.DOWNLOADING ||
                        it.status == DownloadStatus.PROBING ||
                        it.status == DownloadStatus.QUEUED
                }
                if (active.isEmpty()) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return@collectLatest
                }
                val totalSpeed = active.sumOf { it.speedBps.toLong() }
                val knownTotal = active.mapNotNull { it.totalBytes?.toLong() }.sum()
                val downloaded = active.sumOf { it.downloadedBytes.toLong() }
                val progress = if (knownTotal > 0L) {
                    ((downloaded * 100L) / knownTotal).toInt().coerceIn(0, 100)
                } else {
                    0
                }
                val title = if (active.size == 1) {
                    active.first().filename
                } else {
                    "${active.size} active downloads"
                }
                val text = if (totalSpeed > 0L) {
                    "${formatSpeed(totalSpeed)} · $progress%"
                } else {
                    "Starting..."
                }
                val mgr = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                mgr.notify(
                    NOTIFICATION_ID,
                    buildNotification(title, progress, 100, knownTotal == 0L, text),
                )
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        val mgr = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Active Downloads",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Shows live progress for active Toothpick downloads"
            setShowBadge(false)
        }
        mgr.createNotificationChannel(channel)
    }

    private fun buildNotification(
        title: String,
        progress: Int,
        max: Int,
        indeterminate: Boolean,
        contentText: String = "",
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(max, progress, indeterminate)
            .setContentIntent(openIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "toothpick_downloads"
        private const val NOTIFICATION_ID = 1001

        fun start(context: Context) {
            val intent = Intent(context, DownloadForegroundService::class.java)
            context.startForegroundService(intent)
        }
    }
}
