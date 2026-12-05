package com.miforge.mitool.core

import java.time.Duration
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

object FormatUtils {
    private val beijingZone = ZoneId.of("Asia/Shanghai")
    private val timeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    fun currentBeijingTime(): String {
        return ZonedDateTime.now(beijingZone).format(timeFormatter)
    }

    fun millisUntilBeijingMidnight(offsetMillis: Int = 0): Long {
        val now = ZonedDateTime.now(beijingZone)
        val nextMidnight = now.toLocalDate().plusDays(1).atStartOfDay(beijingZone)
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
        val now = ZonedDateTime.now(beijingZone)
        val nextMidnight = now.toLocalDate().plusDays(1).atStartOfDay(beijingZone)
        val diff = Duration.between(now, nextMidnight)
        val hours = diff.toHours()
        val minutes = diff.toMinutes() % 60
        val seconds = diff.seconds % 60
        return String.format(Locale.US, "%02dh %02dm %02ds", hours, minutes, seconds)
    }
}
