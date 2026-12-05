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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Foreground service keeping long-running fastboot / ADB sideload / ZIP extraction transfers
 * alive across screen-off or background transitions with a notification & cancel action.
 */
class FlashForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                _cancelRequests.tryEmit(Unit)
                stopForegroundAndSelf()
                return START_NOT_STICKY
            }

            ACTION_STOP -> {
                clearInterruptedMarker(this)
                stopForegroundAndSelf()
                return START_NOT_STICKY
            }

            ACTION_START, ACTION_UPDATE -> {
                val title = intent.getStringExtra(EXTRA_TITLE) ?: "USB Operation Running"
                val detail = intent.getStringExtra(EXTRA_DETAIL) ?: "Do not unplug the USB cable"
                val percent = intent.getIntExtra(EXTRA_PERCENT, -1)
                val indeterminate = intent.getBooleanExtra(EXTRA_IS_INDETERMINATE, percent < 0)

                acquireWakeLock()
                markOperationInProgress(this, title)

                val notification = buildNotification(title, detail, percent, indeterminate)
                if (intent.action == ACTION_START) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        startForeground(
                            NOTIFICATION_ID,
                            notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                        )
                    } else {
                        startForeground(NOTIFICATION_ID, notification)
                    }
                } else {
                    val manager = getSystemService(NotificationManager::class.java)
                    manager?.notify(NOTIFICATION_ID, notification)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    private fun stopForegroundAndSelf() {
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MiToolPlus::UsbFlashWakeLock").apply {
            setReferenceCounted(false)
            acquire(2 * 60 * 60 * 1000L) // 2 hours safety cap
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "USB Flash & Sideload Progress",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows progress for Fastboot ROM flashing, partition flashing, and ADB sideload"
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(
        title: String,
        detail: String,
        percent: Int,
        indeterminate: Boolean
    ): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = Intent(this, FlashForegroundService::class.java).apply {
            action = ACTION_CANCEL
        }
        val cancelPending = PendingIntent.getService(
            this,
            1,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(detail)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .setProgress(100, percent.coerceIn(0, 100), indeterminate)
            .addAction(0, "Cancel", cancelPending)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "mitoolplus_flash_ops"
        private const val NOTIFICATION_ID = 4201
        private const val PREFS_NAME = "universal_flash_state"
        private const val KEY_IN_PROGRESS = "in_progress"
        private const val KEY_OP_LABEL = "operation_label"

        const val ACTION_START = "com.maheshtechnicals.mitoolplus.action.FLASH_START"
        const val ACTION_UPDATE = "com.maheshtechnicals.mitoolplus.action.FLASH_UPDATE"
        const val ACTION_STOP = "com.maheshtechnicals.mitoolplus.action.FLASH_STOP"
        const val ACTION_CANCEL = "com.maheshtechnicals.mitoolplus.action.FLASH_CANCEL"

        const val EXTRA_TITLE = "title"
        const val EXTRA_DETAIL = "detail"
        const val EXTRA_PERCENT = "percent"
        const val EXTRA_IS_INDETERMINATE = "indeterminate"

        private val _cancelRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 2)
        val cancelRequests = _cancelRequests.asSharedFlow()

        fun start(context: Context, title: String, detail: String, percent: Int = -1) {
            markOperationInProgress(context, title)
            val intent = Intent(context, FlashForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_DETAIL, detail)
                putExtra(EXTRA_PERCENT, percent)
                putExtra(EXTRA_IS_INDETERMINATE, percent < 0)
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun update(context: Context, title: String, detail: String, percent: Int) {
            val intent = Intent(context, FlashForegroundService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_DETAIL, detail)
                putExtra(EXTRA_PERCENT, percent)
                putExtra(EXTRA_IS_INDETERMINATE, percent < 0)
            }
            runCatching { context.startService(intent) }
        }

        fun stop(context: Context) {
            clearInterruptedMarker(context)
            val intent = Intent(context, FlashForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }

        fun markOperationInProgress(context: Context, label: String) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_IN_PROGRESS, true)
                .putString(KEY_OP_LABEL, label)
                .apply()
        }

        fun clearInterruptedMarker(context: Context) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_IN_PROGRESS, false)
                .remove(KEY_OP_LABEL)
                .apply()
        }

        fun consumeInterruptedLabel(context: Context): String? {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val wasRunning = prefs.getBoolean(KEY_IN_PROGRESS, false)
            if (!wasRunning) return null
            val label = prefs.getString(KEY_OP_LABEL, null) ?: "USB Flash / Sideload"
            prefs.edit().putBoolean(KEY_IN_PROGRESS, false).remove(KEY_OP_LABEL).apply()
            return label
        }
    }
}
