package com.maheshtechnicals.mitoolplus.core.timing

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
import androidx.core.app.ServiceCompat
import com.maheshtechnicals.mitoolplus.R
import com.maheshtechnicals.mitoolplus.universal.util.UniLogger

/**
 * Foreground service (type `specialUse`: a wait of up to a day for a user-chosen instant) that keeps the process and the
 * CPU awake while a Mi Apply burst is armed, so screen-off, Doze or backgrounding cannot delay it.
 */
class ApplyArmService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var isForeground = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_HOLD -> hold(intent, startId)
            ACTION_CANCEL -> {
                // Cancelling releases this service through the session; a leftover notification is dropped here.
                val session = ApplyArmSession.existing()
                if (session?.isActive == true) session.cancel() else shutdown(startId)
            }
            else -> shutdown(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    private fun hold(intent: Intent, startId: Int) {
        val notification = buildOngoing(
            title = intent.getStringExtra(EXTRA_TITLE) ?: "Mi Apply armed",
            detail = intent.getStringExtra(EXTRA_DETAIL).orEmpty(),
            countdownToMs = intent.getLongExtra(EXTRA_COUNTDOWN_TO, 0L)
        )
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                } else {
                    0
                }
            )
            isForeground = true
        } catch (e: Exception) {
            UniLogger.logError("Mi Apply foreground service refused: ${e.message}")
            if (!isForeground) {
                shutdown(startId)
                return
            }
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
        }
        acquireWakeLock(intent.getLongExtra(EXTRA_HOLD_MS, DEFAULT_HOLD_MS))
    }

    private fun shutdown(startId: Int) {
        releaseWakeLock()
        isForeground = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    private fun acquireWakeLock(timeoutMs: Long) {
        releaseWakeLock()
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MiToolPlus::MiApplyArmed").apply {
            setReferenceCounted(false)
            acquire(timeoutMs)
        }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    private fun buildOngoing(title: String, detail: String, countdownToMs: Long): Notification {
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL_ARMED, "Mi Apply armed burst", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while a midnight unlock request is scheduled"
                setShowBadge(false)
            }
        )
        val cancel = PendingIntent.getService(
            this,
            0,
            Intent(this, ApplyArmService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ARMED)
            .setSmallIcon(R.drawable.ic_stat_mitool)
            .setContentTitle(title)
            .setContentText(detail)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openAppIntent(this))
            .addAction(0, "Cancel", cancel)
        if (countdownToMs > 0L) {
            builder.setWhen(countdownToMs).setShowWhen(true).setUsesChronometer(true).setChronometerCountDown(true)
        }
        return builder.build()
    }

    companion object {
        const val ACTION_HOLD = "com.maheshtechnicals.mitoolplus.action.APPLY_HOLD"
        const val ACTION_RELEASE = "com.maheshtechnicals.mitoolplus.action.APPLY_RELEASE"
        const val ACTION_CANCEL = "com.maheshtechnicals.mitoolplus.action.APPLY_CANCEL"
        const val EXTRA_TITLE = "title"
        const val EXTRA_DETAIL = "detail"
        const val EXTRA_HOLD_MS = "holdMs"
        const val EXTRA_COUNTDOWN_TO = "countdownTo"

        private const val CHANNEL_ARMED = "mitoolplus_apply_armed"
        private const val NOTIFICATION_ID = 4301
        private const val DEFAULT_HOLD_MS = 10 * 60_000L

        /** The launcher intent brings the running task forward without delivering a new intent to the activity. */
        internal fun openAppIntent(context: Context): PendingIntent? =
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
                PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            }
    }
}

/** [ApplyKeepAlive] on top of [ApplyArmService], a result notification and a small preferences marker. */
class AndroidApplyKeepAlive(private val context: Context) : ApplyKeepAlive {

    private val prefs = context.getSharedPreferences("mi_apply_arm", Context.MODE_PRIVATE)
    private var holding = false

    override fun hold(title: String, detail: String, holdForMs: Long, countdownToWallClockMs: Long?) {
        context.getSystemService(NotificationManager::class.java)?.cancel(RESULT_NOTIFICATION_ID)
        val intent = Intent(context, ApplyArmService::class.java)
            .setAction(ApplyArmService.ACTION_HOLD)
            .putExtra(ApplyArmService.EXTRA_TITLE, title)
            .putExtra(ApplyArmService.EXTRA_DETAIL, detail)
            .putExtra(ApplyArmService.EXTRA_HOLD_MS, holdForMs)
            .putExtra(ApplyArmService.EXTRA_COUNTDOWN_TO, countdownToWallClockMs ?: 0L)
        runCatching {
            if (holding) context.startService(intent) else context.startForegroundService(intent)
            holding = true
        }.onFailure { UniLogger.logError("Mi Apply could not start its foreground service: ${it.message}") }
    }

    override fun release(resultTitle: String?, resultDetail: String) {
        if (holding) {
            holding = false
            val intent = Intent(context, ApplyArmService::class.java).setAction(ApplyArmService.ACTION_RELEASE)
            // startService keeps the order behind a pending hold; stopService could overtake startForeground and crash.
            if (runCatching { context.startService(intent) }.isFailure) {
                context.stopService(Intent(context, ApplyArmService::class.java))
            }
        }
        if (resultTitle != null) postResult(resultTitle, resultDetail)
    }

    override fun saveMarker(marker: ArmMarker?) {
        val editor = prefs.edit().clear()
        if (marker != null) {
            editor.putLong(KEY_ARMED_AT, marker.armedAtMs)
                .putString(KEY_PROFILE, marker.profile)
                .putInt(KEY_COUNT, marker.burstCount)
                .putInt(KEY_INTERVAL, marker.burstIntervalMs)
        }
        editor.apply()
    }

    override fun takeMarker(): ArmMarker? {
        val armedAt = prefs.getLong(KEY_ARMED_AT, 0L)
        if (armedAt == 0L) return null
        val marker = ArmMarker(
            armedAtMs = armedAt,
            profile = prefs.getString(KEY_PROFILE, null).orEmpty(),
            burstCount = prefs.getInt(KEY_COUNT, 0),
            burstIntervalMs = prefs.getInt(KEY_INTERVAL, 0)
        )
        saveMarker(null)
        return marker
    }

    private fun postResult(title: String, detail: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_RESULT, "Mi Apply results", NotificationManager.IMPORTANCE_DEFAULT)
        )
        manager.notify(
            RESULT_NOTIFICATION_ID,
            NotificationCompat.Builder(context, CHANNEL_RESULT)
                .setSmallIcon(R.drawable.ic_stat_mitool)
                .setContentTitle(title)
                .setContentText(detail)
                .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
                .setAutoCancel(true)
                .setContentIntent(ApplyArmService.openAppIntent(context))
                .build()
        )
    }

    private companion object {
        const val CHANNEL_RESULT = "mitoolplus_apply_result"
        const val RESULT_NOTIFICATION_ID = 4302
        const val KEY_ARMED_AT = "armedAt"
        const val KEY_PROFILE = "profile"
        const val KEY_COUNT = "burstCount"
        const val KEY_INTERVAL = "burstIntervalMs"
    }
}
