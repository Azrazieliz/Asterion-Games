package com.gamepilot

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/** Civil-time schedule. A missing wall time fires at the end of the gap.
 * An overlap fires once, at the first occurrence, even if the device restarts. */
internal class ServerCalendar(
    val zone: ZoneId,
    val reset: LocalTime,
    val weekStart: DayOfWeek,
    val routine: LocalTime,
    val days: Set<DayOfWeek>
) {
    init { require(days.isNotEmpty()) }

    private fun instant(date: LocalDate, time: LocalTime): Instant {
        val wall = date.atTime(time)
        val rules = zone.rules
        val first = rules.getValidOffsets(wall).firstOrNull()
        return if (first != null) wall.toInstant(first) else requireNotNull(rules.getTransition(wall)).instant
    }

    fun day(at: Instant): LocalDate {
        val today = at.atZone(zone).toLocalDate()
        return if (at < instant(today, reset)) today.minusDays(1) else today
    }

    fun week(at: Instant): LocalDate = day(at).with(TemporalAdjusters.previousOrSame(weekStart))

    fun next(after: Instant): Instant {
        var date = after.atZone(zone).toLocalDate()
        while (true) {
            if (date.dayOfWeek in days) {
                val occurrence = instant(date, routine)
                if (occurrence > after) return occurrence
            }
            date = date.plusDays(1)
        }
    }

    /** Do not replay an old routine after its game day has already closed. */
    fun due(scheduledAt: Long, now: Long): Boolean =
        scheduledAt > 0 && scheduledAt <= now &&
            day(Instant.ofEpochMilli(scheduledAt)) == day(Instant.ofEpochMilli(now))

    companion object {
        const val EVERY_DAY = 127
        fun from(game: GameProfile, deviceZone: ZoneId = ZoneId.systemDefault()): ServerCalendar {
            require(game.daysMask in 1..EVERY_DAY)
            return ServerCalendar(
                if (game.serverZone.isEmpty()) deviceZone else ZoneId.of(game.serverZone),
                LocalTime.of(game.resetHour, game.resetMinute), DayOfWeek.of(game.weekStart),
                LocalTime.of(game.hour, game.minute),
                DayOfWeek.values().filterTo(mutableSetOf()) { game.daysMask and (1 shl it.ordinal) != 0 }
            )
        }
    }
}

internal val GameProfile.calendar get() = ServerCalendar.from(this)
internal val GameProfile.zoneLabel get() = serverZone.ifEmpty { "Device time" }
