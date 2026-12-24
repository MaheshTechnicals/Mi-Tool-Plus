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
import android.os.Handler
import android.os.Looper
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.maheshtechnicals.mitoolplus.MainActivity
import com.maheshtechnicals.mitoolplus.R
import com.maheshtechnicals.mitoolplus.usb.UsbHub
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Foreground service keeping long-running fastboot / ADB sideload / ZIP extraction transfers
 * alive across screen-off or background transitions with a notification & cancel action.
 */
class FlashForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var isForeground = false
    private val handler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                // Ask the operation to stop but keep the foreground protection until its owner reports that it has ended
                // (the screen then calls stop()). A USB write may still be finishing; dropping the notification and the
                // wake lock now would expose exactly that moment (audit D3). The delayed stop is only a fail-safe.
                _cancelRequests.tryEmit(Unit)
                getSystemService(NotificationManager::class.java)?.notify(
                    NOTIFICATION_ID, buildNotification("Cancelling...", "Waiting for the current step to end", -1, true)
                )
                handler.removeCallbacksAndMessages(null)
                handler.postDelayed({ stopForegroundAndSelf() }, CANCEL_FAILSAFE_MS)
                return START_NOT_STICKY
            }

            ACTION_STOP -> {
                // The marker was already cleared by stop(); clearing it here could wipe the one of a newer start().
                stopForegroundAndSelf()
                return START_NOT_STICKY
            }

            ACTION_START, ACTION_UPDATE -> {
                val title = intent.getStringExtra(EXTRA_TITLE) ?: "USB Operation Running"
                val detail = intent.getStringExtra(EXTRA_DETAIL) ?: "Do not unplug the USB cable"
                val percent = intent.getIntExtra(EXTRA_PERCENT, -1)
                val indeterminate = intent.getBooleanExtra(EXTRA_IS_INDETERMINATE, percent < 0)

                acquireWakeLock()

                val notification = buildNotification(title, detail, percent, indeterminate)
                handler.removeCallbacksAndMessages(null)
                // An update without a prior start (or after a stop) must still become a real foreground service, otherwise
                // it is a background service whose notification can never be removed (audit D5).
                if (intent.action == ACTION_START || !isForeground) {
                    if (!enterForeground(notification)) {
                        _serviceFailures.tryEmit("Android refused to keep the transfer in the foreground. Keep the app open until it finishes.")
                        stopForegroundAndSelf()
                    }
                } else {
                    getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
                }
            }
        }
        return START_NOT_STICKY
    }

    /** Android 15+: dataSync services get a time budget. Stop promptly and notify active transfer owners (audit U09 / F14). */
    override fun onTimeout(startId: Int, fgsType: Int) {
        com.maheshtechnicals.mitoolplus.universal.util.UniLogger.log("Foreground service time budget reached - stopping transfer and service; an interrupted device write must be re-checked before repeating")
        _timeoutRequests.tryEmit(Unit)
        _cancelRequests.tryEmit(Unit)
        stopForegroundAndSelf()
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    /**
     * `connectedDevice` is the documented type for talking to a USB device and has no time limit; `dataSync` (limited to
     * 6 h per 24 h and shared with downloads) is only the fallback. Never throws: a refusal is reported to the caller.
     */
    private fun enterForeground(notification: Notification): Boolean {
        val types = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            listOf(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else listOf(0)
        for (type in types) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(NOTIFICATION_ID, notification, type)
                else startForeground(NOTIFICATION_ID, notification)
                isForeground = true
                return true
            } catch (e: Exception) {
                com.maheshtechnicals.mitoolplus.universal.util.UniLogger.logError("startForeground(type=$type) refused: ${e.message}")
            }
        }
        return false
    }

    private fun stopForegroundAndSelf() {
        handler.removeCallbacksAndMessages(null)
        releaseWakeLock()
        isForeground = false
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        // Also remove a notification that was posted without startForeground.
        getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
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
            .setSmallIcon(R.drawable.ic_stat_mitool)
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

        private const val CANCEL_FAILSAFE_MS = 120_000L

        /** Owner of the calls that name none (the Mi screens). Every one of its operations holds the USB lease. */
        internal const val OWNER_DEFAULT = "app"

        private val owners = ForegroundOwners()
        private val previousRun = PreviousRunLabel()

        private val _serviceFailures = MutableSharedFlow<String>(extraBufferCapacity = 2)
        /** Emits when Android refused to start the foreground service, so the UI can say the transfer is unprotected. */
        val serviceFailures = _serviceFailures.asSharedFlow()

        private val _timeoutRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 2)
        val timeoutRequests = _timeoutRequests.asSharedFlow()

        internal fun emitTimeoutForTest() {
            _timeoutRequests.tryEmit(Unit)
            _cancelRequests.tryEmit(Unit)
        }

        fun start(context: Context, title: String, detail: String, percent: Int = -1, owner: String = OWNER_DEFAULT) {
            markOperationInProgress(context, title)
            owners.acquire(owner, title)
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

        /** Does nothing once [owner] has stopped: a late progress report must not revive the service (T21). */
        fun update(context: Context, title: String, detail: String, percent: Int, owner: String = OWNER_DEFAULT) {
            if (!owners.isActive(owner)) return
            val intent = Intent(context, FlashForegroundService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_DETAIL, detail)
                putExtra(EXTRA_PERCENT, percent)
                putExtra(EXTRA_IS_INDETERMINATE, percent < 0)
            }
            runCatching { context.startService(intent) }
        }

        /**
         * Releases [owner]; the service goes on while someone else still runs an operation.
         * [keepMarker]: the operation was cut off, so the next start of the app should say so.
         */
        fun stop(context: Context, owner: String = OWNER_DEFAULT, keepMarker: Boolean = false) {
            val remaining = owners.release(owner, UsbHub.isBusy.value)
            if (remaining != null) {
                markOperationInProgress(context, remaining)
                return
            }
            if (!keepMarker) clearInterruptedMarker(context)
            val intent = Intent(context, FlashForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }

        fun markOperationInProgress(context: Context, label: String) {
            previousRun.capture { consumeInterruptedLabel(context) }
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_IN_PROGRESS, true)
                .putString(KEY_OP_LABEL, label)
                .apply()
        }

        /** The operation an earlier process was cut off in, once per process; null when there was none. */
        fun takeInterruptedLabel(context: Context): String? = previousRun.take { consumeInterruptedLabel(context) }

        fun clearInterruptedMarker(context: Context) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_IN_PROGRESS, false)
                .remove(KEY_OP_LABEL)
                .apply()
        }

        private fun consumeInterruptedLabel(context: Context): String? {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val wasRunning = prefs.getBoolean(KEY_IN_PROGRESS, false)
            if (!wasRunning) return null
            val label = prefs.getString(KEY_OP_LABEL, null) ?: "USB Flash / Sideload"
            prefs.edit().putBoolean(KEY_IN_PROGRESS, false).remove(KEY_OP_LABEL).apply()
            return label
        }
    }
}

/**
 * Who needs the foreground service right now. The Mi screens and the Universal Flasher share it, so one finishing must
 * not drop the protection of the other.
 */
internal class ForegroundOwners {
    private val labels = LinkedHashMap<String, String>()

    @Synchronized fun acquire(owner: String, label: String) {
        labels[owner] = label
    }

    @Synchronized fun isActive(owner: String): Boolean = owner in labels

    /**
     * The label of an operation that still needs the service, or null when it can stop. An entry of the default owner
     * without a USB lease is left over from a job that was cancelled without stop().
     */
    @Synchronized fun release(owner: String, usbBusy: Boolean): String? {
        labels.remove(owner)
        if (!usbBusy) labels.remove(FlashForegroundService.OWNER_DEFAULT)
        return labels.values.lastOrNull()
    }
}

/** What an earlier process left in the marker: read before this process writes its own, and handed out once. */
internal class PreviousRunLabel {
    private var read = false
    private var label: String? = null

    @Synchronized fun capture(readAndClear: () -> String?) {
        if (read) return
        read = true
        label = readAndClear()
    }

    @Synchronized fun take(readAndClear: () -> String?): String? {
        capture(readAndClear)
        return label.also { label = null }
    }
}
