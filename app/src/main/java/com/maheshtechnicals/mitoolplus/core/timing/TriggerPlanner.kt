package com.maheshtechnicals.mitoolplus.core.timing

import com.maheshtechnicals.mitoolplus.core.FormatUtils
import com.maheshtechnicals.mitoolplus.data.model.TimingProfile
import com.maheshtechnicals.mitoolplus.data.model.TriggerPlan
import java.time.Instant
import java.time.LocalTime
import java.time.ZonedDateTime

object TriggerPlanner {

    const val MIN_CUSTOM_OFFSET_MS = 58_000
    const val MAX_CUSTOM_OFFSET_MS = 59_999
    const val MAX_CUSTOM_TIMINGS = 12

    private val EUROPE_OFFSETS = listOf(58700, 58800, 59100, 59300, 59500, 59800)
    private val ASIA_OFFSETS = listOf(58800, 59100, 59300, 59500, 59700)
    private val USA_AFRICA_OFFSETS = listOf(58500, 58800, 59100, 59300, 59500, 59700)

    fun nextMidnightBeijingMs(nowBeijingMs: Long): Long {
        val zdt = ZonedDateTime.ofInstant(
            Instant.ofEpochMilli(nowBeijingMs),
            FormatUtils.BEIJING_ZONE
        )
        val nextDayMidnight = zdt.toLocalDate()
            .plusDays(1)
            .atTime(LocalTime.MIDNIGHT)
            .atZone(FormatUtils.BEIJING_ZONE)
        return nextDayMidnight.toInstant().toEpochMilli()
    }

    /**
     * The instant to plan from so that a midnight that was already used is never planned again: tapping
     * "arm for tomorrow" slightly before 00:00 must give the reset after [skipMidnightBeijingMs].
     */
    fun planningNowMs(nowBeijingMs: Long, skipMidnightBeijingMs: Long): Long =
        maxOf(nowBeijingMs, skipMidnightBeijingMs + 1L)

    /** AUTO sends early by the one-way trip (about half the measured round trip) so the request arrives at 00:00. */
    private fun autoLeadMs(avgLatencyMs: Long): Long = avgLatencyMs.coerceIn(0L, 5_000L) / 2L

    fun validateCustomTimings(entries: List<Int>): List<Int> {
        return entries
            .filter { it in MIN_CUSTOM_OFFSET_MS..MAX_CUSTOM_OFFSET_MS }
            .distinct()
            .sorted()
            .take(MAX_CUSTOM_TIMINGS)
    }

    fun isValidCustomTiming(valueMs: Int): Boolean {
        return valueMs in MIN_CUSTOM_OFFSET_MS..MAX_CUSTOM_OFFSET_MS
    }

    fun plan(
        nowBeijingMs: Long,
        profile: TimingProfile,
        avgLatencyMs: Long,
        customTimingsMs: List<Int>
    ): TriggerPlan {
        val baseMidnight = nextMidnightBeijingMs(nowBeijingMs)
        val baseTriggers = computeTriggersForMidnight(
            midnightBeijingMs = baseMidnight,
            profile = profile,
            avgLatencyMs = avgLatencyMs,
            customTimingsMs = customTimingsMs
        )

        val primary = baseTriggers.firstOrNull() ?: baseMidnight
        return if (primary <= nowBeijingMs) {
            val tomorrowMidnight = ZonedDateTime.ofInstant(
                Instant.ofEpochMilli(baseMidnight),
                FormatUtils.BEIJING_ZONE
            ).plusDays(1).toInstant().toEpochMilli()
            TriggerPlan(
                profile = profile,
                midnightBeijingMs = tomorrowMidnight,
                triggerMomentsBeijingMs = computeTriggersForMidnight(
                    midnightBeijingMs = tomorrowMidnight,
                    profile = profile,
                    avgLatencyMs = avgLatencyMs,
                    customTimingsMs = customTimingsMs
                ),
                isTomorrow = true
            )
        } else {
            TriggerPlan(
                profile = profile,
                midnightBeijingMs = baseMidnight,
                triggerMomentsBeijingMs = baseTriggers,
                isTomorrow = false
            )
        }
    }

    private fun computeTriggersForMidnight(
        midnightBeijingMs: Long,
        profile: TimingProfile,
        avgLatencyMs: Long,
        customTimingsMs: List<Int>
    ): List<Long> {
        return when (profile) {
            TimingProfile.AUTO -> listOf(midnightBeijingMs - autoLeadMs(avgLatencyMs))
            TimingProfile.EUROPE -> offsetsToBeijingTimestamps(midnightBeijingMs, EUROPE_OFFSETS)
            TimingProfile.ASIA -> offsetsToBeijingTimestamps(midnightBeijingMs, ASIA_OFFSETS)
            TimingProfile.USA_AFRICA -> offsetsToBeijingTimestamps(midnightBeijingMs, USA_AFRICA_OFFSETS)
            TimingProfile.CUSTOM -> {
                val valid = validateCustomTimings(customTimingsMs)
                if (valid.isEmpty()) {
                    listOf(midnightBeijingMs - autoLeadMs(avgLatencyMs))
                } else {
                    offsetsToBeijingTimestamps(midnightBeijingMs, valid)
                }
            }
        }
    }

    private fun offsetsToBeijingTimestamps(midnightBeijingMs: Long, offsetsMs: List<Int>): List<Long> {
        val minuteStart = midnightBeijingMs - 60_000L
        return offsetsMs
            .filter { it in MIN_CUSTOM_OFFSET_MS..MAX_CUSTOM_OFFSET_MS }
            .sorted()
            .map { minuteStart + it.toLong() }
    }
}
