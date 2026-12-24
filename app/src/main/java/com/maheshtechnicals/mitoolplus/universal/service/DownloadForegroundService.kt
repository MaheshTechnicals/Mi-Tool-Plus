package com.maheshtechnicals.mitoolplus.universal.service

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
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.maheshtechnicals.mitoolplus.MainActivity
import com.maheshtechnicals.mitoolplus.R
import com.maheshtechnicals.mitoolplus.core.DlStatus
import com.maheshtechnicals.mitoolplus.core.formatSize
import com.maheshtechnicals.mitoolplus.core.RomDownloader

/** Keeps ROM downloads alive in the background and shows combined progress in a notification. */
class DownloadForegroundService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    // Shares refresh()'s lock: a download that ends while this runs must still see whether the service started.
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = synchronized(lock) { handleStart(startId) }

    private fun handleStart(startId: Int): Int {
        val active = RomDownloader.tasks.value.filter { it.isActive }
        ensureChannel()
        if (active.isEmpty()) {
            // Android kills the app if startForegroundService() is not followed by startForeground(),
            // so satisfy that contract once before shutting down.
            if (!started) {
                val placeholder = NotificationCompat.Builder(this, CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat_mitool).setContentTitle("Downloads").build()
                enterForeground(placeholder)
            }
            release()
            started = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId) // a newer pending start must still be delivered
            return START_NOT_STICKY
        }
        val notification = build(active)
        if (!started) {
            if (!enterForeground(notification)) {
                // Android refused (for example the 6 h dataSync budget is used up): downloads keep running while the app is
                // open and resume from their saved map; do not retry in a loop (audit D12).
                timedOut = true
                release()
                stopSelf(startId)
                return START_NOT_STICKY
            }
            started = true
        } else getSystemService(NotificationManager::class.java)?.notify(ID, notification)
        acquire()
        return START_NOT_STICKY
    }

    /** Downloads resume from their saved map, so a timeout just stops the service cleanly (audit U09). */
    override fun onTimeout(startId: Int, fgsType: Int) {
        // Starting dataSync again before the user returns to the app throws; remember it so refresh() does not try.
        timedOut = true
        started = false
        release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun enterForeground(notification: Notification): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(ID, notification)
        true
    } catch (e: Exception) {
        com.maheshtechnicals.mitoolplus.universal.util.UniLogger.logError("Download service could not enter the foreground: ${e.message}")
        false
    }

    override fun onDestroy() { started = false; release(); super.onDestroy() }

    private fun build(active: List<com.maheshtechnicals.mitoolplus.core.DownloadTask>): Notification {
        val first = active.first()
        val total = active.sumOf { it.total }
        val got = active.sumOf { it.downloaded }
        val pct = if (total > 0) (got * 100 / total).toInt() else 0
        val speed = active.sumOf { it.speedBps }
        val title = if (active.size == 1) first.item.fileName else "${active.size} downloads"
        val text = when (first.status) {
            DlStatus.VERIFYING -> "Verifying checksum… ${first.verifyPercent}%"
            DlStatus.DOWNLOADING -> "$pct%  •  ${formatSize(speed)}/s"
            else -> "Connecting…"
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_mitool)
            .setContentTitle(title).setContentText(text)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
            .setProgress(100, pct, first.status != DlStatus.DOWNLOADING)
            .build()
    }

    private fun ensureChannel() {
        val m = getSystemService(NotificationManager::class.java) ?: return
        if (m.getNotificationChannel(CHANNEL) == null) {
            m.createNotificationChannel(
                NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Progress of ROM, recovery and app downloads"
                    setShowBadge(false)
                }
            )
        }
    }

    private fun acquire() {
        if (wakeLock?.isHeld == true) return
        wakeLock = getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MiToolPlus::RomDownload")
            ?.apply { setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L) }
    }

    private fun release() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    companion object {
        private const val CHANNEL = "mitoolplus_rom_downloads"
        private const val ID = 4202
        @Volatile private var started = false
        /** True after the system stopped or refused the service; cleared by the next user-initiated refresh. */
        @Volatile private var timedOut = false
        @Volatile private var appContext: Context? = null
        @Volatile private var lastUpdate = 0L
        private val lock = Any()

        /** Start / update / stop the service to match the current downloads. Safe to call often. */
        fun refresh(context: Context?) {
            synchronized(lock) {
                if (context != null) {
                    appContext = context.applicationContext
                    timedOut = false   // a user action means the app is in the foreground again
                }
                val c = appContext ?: return
                if (timedOut && RomDownloader.tasks.value.any { it.isActive }) return
                val now = System.currentTimeMillis()
                if (context == null && now - lastUpdate < 1000) return
                lastUpdate = now
                val intent = Intent(c, DownloadForegroundService::class.java)
                runCatching {
                    if (RomDownloader.tasks.value.none { it.isActive }) {
                        // Nothing to show: never start a foreground service for it. A start that has not reached
                        // onStartCommand yet must not be stopped either (Android kills the app if startForeground() never
                        // follows); it stops itself there.
                        if (started) c.stopService(intent)
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) c.startForegroundService(intent)
                    else c.startService(intent)
                }
            }
        }
    }
}
