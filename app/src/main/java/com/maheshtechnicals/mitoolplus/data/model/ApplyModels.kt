package com.maheshtechnicals.mitoolplus.data.model

sealed interface AccountApplyState {
    data object NotChecked : AccountApplyState
    data object Checking : AccountApplyState
    data object ReadyToApply : AccountApplyState
    data class Approved(val until: String) : AccountApplyState
    data class Blocked(val until: String) : AccountApplyState
    data object AccountTooNew : AccountApplyState
    data object TokenExpired : AccountApplyState
    data class Unknown(val note: String) : AccountApplyState
}

enum class ApplyOutcome {
    APPROVED,
    QUOTA_REACHED,
    BLOCKED,
    TOKEN_EXPIRED,
    NO_RESPONSE,
    CANCELLED,
    /** The armed schedule woke up after the 00:00 reset had passed; nothing was sent. */
    MISSED
}

sealed interface ApplyRunState {
    data object Idle : ApplyRunState

    /** Arming in progress: clock sync and latency probe. */
    data object Preparing : ApplyRunState

    data class Armed(
        val triggerAtBeijingMs: Long,
        val triggerMomentsBeijingMs: List<Long>,
        val isTomorrow: Boolean
    ) : ApplyRunState

    data class Running(val sent: Int, val total: Int) : ApplyRunState
    data class Finished(
        val outcome: ApplyOutcome,
        val validUntil: String = "",
        val retryAfter: String = "",
        val requestsSent: Int = 0,
        val avgDriftMs: Double = 0.0,
        val badResponseCount: Int = 0
    ) : ApplyRunState

    /** A schedule exists or requests are being sent: burst settings are locked. */
    val isActive: Boolean
        get() = this is Preparing || this is Armed || this is Running
}

enum class TimingProfile(val displayName: String, val description: String) {
    AUTO("Auto", "Targets midnight minus half the measured latency (one-way trip)"),
    EUROPE("Europe", "6 multi-shot offsets (58.7s – 59.8s)"),
    ASIA("Asia", "5 multi-shot offsets (58.8s – 59.7s)"),
    USA_AFRICA("USA / Africa", "6 multi-shot offsets (58.5s – 59.7s)"),
    CUSTOM("Custom", "User-defined millisecond offsets after 23:59:00")
}

enum class NtpServerOption(val host: String, val label: String) {
    GOOGLE("time.google.com", "Google (time.google.com)"),
    ANDROID("time.android.com", "Android (time.android.com)"),
    CLOUDFLARE("time.cloudflare.com", "Cloudflare (time.cloudflare.com)")
}

enum class LatencyQuality {
    GREAT,
    GOOD,
    POOR
}

data class NtpSyncResult(
    val offsetMs: Long,
    val rttMs: Long,
    val serverUsed: String,
    val syncedAtMonotonicNanos: Long,
    val syncedBeijingEpochMs: Long,
    val usedDeviceClockFallback: Boolean = false
)

data class LatencyResult(
    val httpLatencyMs: Long,
    val tcpLatencyMs: Long,
    val avgLatencyMs: Long,
    val quality: LatencyQuality,
    val measuredAtEpochMs: Long
)

data class TriggerPlan(
    val profile: TimingProfile,
    val midnightBeijingMs: Long,
    val triggerMomentsBeijingMs: List<Long>,
    val isTomorrow: Boolean
) {
    val primaryTriggerBeijingMs: Long
        get() = triggerMomentsBeijingMs.firstOrNull() ?: midnightBeijingMs
}

enum class ApplyLogLevel {
    INFO,
    SUCCESS,
    WARNING,
    ERROR
}

data class ApplyLogEntry(
    val id: Long,
    val timestampMs: Long,
    val beijingFormatted: String,
    val level: ApplyLogLevel,
    val message: String
)

data class BurstRequestRecord(
    val index: Int,
    val triggerMomentIndex: Int,
    val scheduledBeijingMs: Long,
    val actualSentBeijingMs: Long,
    val responseBeijingMs: Long?,
    val httpCode: Int?,
    val apiCode: Int?,
    val applyResult: Int?,
    val deadlineFormat: String?,
    val errorNote: String? = null
) {
    val driftMs: Long
        get() = actualSentBeijingMs - scheduledBeijingMs
}

data class ApplyHistoryRun(
    val id: Long,
    val startedAtMs: Long,
    val profile: String,
    val outcome: ApplyOutcome,
    val requestsSent: Int,
    val avgDriftMs: Double,
    val ntpOffsetMs: Long,
    val burstCount: Int,
    val burstIntervalMs: Int,
    val logs: List<ApplyLogEntry> = emptyList()
)

data class MiApplySettings(
    val timingProfile: TimingProfile = TimingProfile.AUTO,
    val customTimingsMs: List<Int> = listOf(59_400, 59_600),
    val ntpServer: NtpServerOption = NtpServerOption.GOOGLE,
    val burstCount: Int = 20,
    val burstIntervalMs: Int = 100,
    val use12HourClock: Boolean = true,
    val showMilliseconds: Boolean = true,
    val keepScreenOn: Boolean = true,
    val unlockWaitEndMs: Long = 0L,
    val unlockWaitHours: Int = 0
) {
    /** True when [other] would produce a different burst schedule (display-only options do not count). */
    fun changesScheduleComparedTo(other: MiApplySettings): Boolean =
        timingProfile != other.timingProfile ||
            customTimingsMs != other.customTimingsMs ||
            ntpServer != other.ntpServer ||
            burstCount != other.burstCount ||
            burstIntervalMs != other.burstIntervalMs
}
