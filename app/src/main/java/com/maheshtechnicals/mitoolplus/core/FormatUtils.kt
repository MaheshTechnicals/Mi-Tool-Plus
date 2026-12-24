package com.maheshtechnicals.mitoolplus.core

import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

data class FormattedClockParts(
    val mainDigits: String,
    val millisPart: String?,
    val amPm: String?
)

object FormatUtils {
    val BEIJING_ZONE: ZoneId = ZoneId.of("Asia/Shanghai")
    private val timeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)
    private val CLOCK_24_HMS = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)
    private val CLOCK_12_HMS = DateTimeFormatter.ofPattern("hh:mm:ss", Locale.US)
    private val CLOCK_MILLIS_24 = DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.US)
    private val CLOCK_HM_24 = DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault())
    private val CLOCK_HM_12 = DateTimeFormatter.ofPattern("h:mm a", Locale.getDefault())
    private val DATE_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.getDefault())
    private val DAY_FORMATTER = DateTimeFormatter.ofPattern("d MMM", Locale.getDefault())

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    fun currentBeijingTime(): String {
        return ZonedDateTime.now(BEIJING_ZONE).format(timeFormatter)
    }

    fun millisUntilBeijingMidnight(offsetMillis: Int = 0): Long {
        val now = ZonedDateTime.now(BEIJING_ZONE)
        val nextMidnight = now.toLocalDate().plusDays(1).atStartOfDay(BEIJING_ZONE)
        val target = nextMidnight.plusNanos(offsetMillis.toLong() * 1_000_000L)
        val diff = Duration.between(now, target).toMillis()
        return if (diff > 0L) diff else Duration.between(now, nextMidnight).toMillis().coerceAtLeast(1L)
    }

    fun formatDuration(millis: Long): String {
        val totalSeconds = (millis.coerceAtLeast(0L) + 500L) / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.US, "%02dh %02dm %02ds", hours, minutes, seconds)
    }

    fun countdownToBeijingMidnight(): String {
        val now = ZonedDateTime.now(BEIJING_ZONE)
        val nextMidnight = now.toLocalDate().plusDays(1).atStartOfDay(BEIJING_ZONE)
        val diff = Duration.between(now, nextMidnight)
        val hours = diff.toHours()
        val minutes = diff.toMinutes() % 60
        val seconds = diff.seconds % 60
        return String.format(Locale.US, "%02dh %02dm %02ds", hours, minutes, seconds)
    }

    fun formatBeijingClockMs(beijingEpochMs: Long): String {
        val zdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(beijingEpochMs), BEIJING_ZONE)
        return zdt.format(CLOCK_MILLIS_24)
    }

    /** Beijing calendar day, e.g. "25 Dec": a midnight target is ambiguous without it. */
    fun formatBeijingDay(beijingEpochMs: Long): String =
        ZonedDateTime.ofInstant(Instant.ofEpochMilli(beijingEpochMs), BEIJING_ZONE).format(DAY_FORMATTER)

    fun formatBeijingClockParts(
        beijingEpochMs: Long,
        use12Hour: Boolean = true,
        showMillis: Boolean = true
    ): FormattedClockParts {
        val zdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(beijingEpochMs), BEIJING_ZONE)
        val main = zdt.format(if (use12Hour) CLOCK_12_HMS else CLOCK_24_HMS)
        val ms = if (showMillis) String.format(Locale.US, "%03d", zdt.nano / 1_000_000) else null
        val amPm = if (use12Hour) if (zdt.hour < 12) "AM" else "PM" else null
        return FormattedClockParts(mainDigits = main, millisPart = ms, amPm = amPm)
    }

    fun formatBeijingDisplay(
        beijingEpochMs: Long,
        use12Hour: Boolean = true,
        showMillis: Boolean = true
    ): String {
        val parts = formatBeijingClockParts(beijingEpochMs, use12Hour, showMillis)
        return buildString {
            append(parts.mainDigits)
            if (parts.millisPart != null) {
                append('.')
                append(parts.millisPart)
            }
            if (parts.amPm != null) {
                append(' ')
                append(parts.amPm)
            }
        }
    }

    fun formatOffsetMsFrom2359(offsetMs: Int, use12Hour: Boolean = false, showMillis: Boolean = true): String {
        val totalMs = offsetMs.coerceIn(0, 59_999)
        val sec = totalMs / 1000
        val ms = totalMs % 1000
        val hourStr = if (use12Hour) "11" else "23"
        val suffix = if (use12Hour) " PM" else ""
        return if (showMillis) {
            String.format(Locale.US, "%s:59:%02d.%03d%s", hourStr, sec, ms, suffix)
        } else {
            String.format(Locale.US, "%s:59:%02d%s", hourStr, sec, suffix)
        }
    }

    fun formatCountdown(remainingMs: Long, showMillis: Boolean = true): String {
        val safe = remainingMs.coerceAtLeast(0L)
        val totalSeconds = safe / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        val millis = safe % 1000
        return if (showMillis) {
            String.format(Locale.US, "%02d:%02d:%02d.%03d", hours, minutes, seconds, millis)
        } else {
            String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
        }
    }

    fun formatBeijingMidnightInLocal(
        midnightBeijingMs: Long,
        use12Hour: Boolean = true,
        localZone: ZoneId = ZoneId.systemDefault()
    ): String {
        val instant = Instant.ofEpochMilli(midnightBeijingMs)
        val localZdt = ZonedDateTime.ofInstant(instant, localZone)
        // ZoneOffset.id is "Z" for UTC.
        val zoneShort = localZone.rules.getOffset(instant).id.let { if (it == "Z") "+00:00" else it }
        val tzName = java.util.TimeZone.getTimeZone(localZone)
            .getDisplayName(localZone.rules.isDaylightSavings(instant), java.util.TimeZone.SHORT, Locale.getDefault())
        val hm = localZdt.format(if (use12Hour) CLOCK_HM_12 else CLOCK_HM_24)
        return if (tzName.contains(zoneShort)) "$hm $tzName" else "$hm $tzName ($zoneShort)"
    }

    fun formatRunDate(epochMs: Long): String {
        val zdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneId.systemDefault())
        return zdt.format(DATE_TIME_FORMATTER)
    }

    fun beijingProgressOfDay(beijingEpochMs: Long): Float {
        val zdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(beijingEpochMs), BEIJING_ZONE)
        val nanoOfDay = zdt.toLocalTime().toNanoOfDay().toDouble()
        val totalDayNanos = LocalTime.MAX.toNanoOfDay().toDouble() + 1.0
        return (nanoOfDay / totalDayNanos).toFloat().coerceIn(0f, 1f)
    }
}
