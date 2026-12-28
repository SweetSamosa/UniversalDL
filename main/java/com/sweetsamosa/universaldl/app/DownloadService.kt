package com.sweetsamosa.universaldl.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Keeps the process alive and manages download progress & completion notifications with sound. */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val notifiedCompletedIds = mutableSetOf<String>()
    private var lastCompletedEvent = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        lastCompletedEvent = Manager.ui.value.downloadCompletedEvent

        // Pre-mark already completed tasks from earlier sessions so we only notify new completions.
        Manager.ui.value.activeTasks
            .filter { it.state == TaskStatus.COMPLETED }
            .forEach { notifiedCompletedIds.add(it.id) }

        // Progress channel (silent)
        val chProgress = NotificationChannel(CH_PROGRESS, "Download Progress", NotificationManager.IMPORTANCE_LOW)

        // Completion channel (with sound and vibration)
        val audioAttr = AudioAttributes.Builder()
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .build()
        val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

        val chDone = NotificationChannel(CH_DONE, "Completed Downloads", NotificationManager.IMPORTANCE_HIGH).apply {
            enableVibration(true)
            setSound(soundUri, audioAttr)
        }

        nm.createNotificationChannel(chProgress)
        nm.createNotificationChannel(chDone)

        startForeground(ID, buildProgress(Manager.ui.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

        scope.launch {
            Manager.ui.collect { s ->
                // Post a completion notification for every newly completed task.
                var postedTaskCompletion = false
                s.activeTasks.forEach { task ->
                    if (task.state == TaskStatus.COMPLETED && notifiedCompletedIds.add(task.id)) {
                        postedTaskCompletion = true
                        val notifId = DONE_ID_BASE + (task.id.hashCode() and 0x7FFF)
                        val body = cleanTitle(task.title)
                            ?: "Saved ${task.filesSaved} file(s) to Downloads"
                        nm.notify(notifId, buildCompletedNotification(body))
                    }
                }

                // Fallback for flows outside activeTasks (e.g. Clip Cutter).
                if (s.downloadCompletedEvent > lastCompletedEvent) {
                    lastCompletedEvent = s.downloadCompletedEvent
                    if (!postedTaskCompletion) {
                        val body = cleanTitle(s.clipState.info?.title)
                            ?: cleanTitle(s.info?.title)
                            ?: "Saved to Downloads"
                        nm.notify(DONE_ID_BASE + 1, buildCompletedNotification(body))
                    }
                }

                val activeCount = s.activeTasks.count { it.state == TaskStatus.QUEUED || it.state == TaskStatus.DOWNLOADING }
                if (s.busy || activeCount > 0) {
                    nm.notify(ID, buildProgress(s))
                } else {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun open() = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE
    )

    private fun openDownloads() = PendingIntent.getActivity(
        this,
        10,
        Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_TAB, 3)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun cleanTitle(raw: String?): String? {
        val t = raw?.trim().orEmpty()
        if (t.isBlank()) return null
        if (t.startsWith("http://", ignoreCase = true) || t.startsWith("https://", ignoreCase = true)) return null
        return t
    }

    private fun buildCompletedNotification(text: String): Notification {
        return Notification.Builder(this, CH_DONE)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Download Completed")
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openDownloads())
            .build()
    }

    private fun buildProgress(s: UiState): Notification {
        val active = s.activeTasks.filter { it.state == TaskStatus.QUEUED || it.state == TaskStatus.DOWNLOADING }
        val activeDownloading = active.firstOrNull { it.state == TaskStatus.DOWNLOADING && cleanTitle(it.title) != null }
        val firstTitled = activeDownloading ?: active.firstOrNull { cleanTitle(it.title) != null }

        val titleName = when {
            active.size > 1 -> firstTitled?.let { cleanTitle(it.title) } ?: "Downloading ${active.size} items…"
            active.size == 1 -> cleanTitle(active.first().title)
                ?: cleanTitle(s.info?.title)
                ?: "Downloading media…"
            else -> cleanTitle(s.info?.title) ?: "Downloading media…"
        }
        val contentText = if (active.size > 1) {
            val downloading = active.count { it.state == TaskStatus.DOWNLOADING }
            "${active.size} left • $downloading active"
        } else {
            s.status
        }
        return Notification.Builder(this, CH_PROGRESS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(titleName)
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, (s.progress * 100).toInt().coerceAtLeast(0), s.progress < 0)
            .setContentIntent(open())
            .build()
    }

    companion object {
        const val EXTRA_OPEN_TAB = "extra_open_tab"
        private const val CH_PROGRESS = "downloads_progress"
        private const val CH_DONE = "downloads_completed_sound_v3"
        private const val ID = 1
        private const val DONE_ID_BASE = 1000
    }
}
