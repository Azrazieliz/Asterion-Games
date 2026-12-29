package com.gamepilot

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class ServerCalendarTest {
    private val game = GameProfile(55, "Lighthouse", "local.fixture", 1, 30, true, emptyList(),
        resetHour = 4, resetMinute = 15, serverZone = "America/New_York", weekStart = 7)
    private fun at(iso: String) = Instant.parse(iso)

    @Test fun springGapAndFallOverlapDoNotMoveFourFifteenReset() {
        for (boundary in listOf("2026-03-08T08:15:00Z", "2026-11-01T09:15:00Z")) {
            val first = at(boundary)
            val previous = first.minusMillis(1)
            val clock = game.calendar
            assertEquals(clock.day(previous).plusDays(1), clock.day(first))
            assertEquals(clock.week(previous).plusWeeks(1), clock.week(first))
            assertEquals(clock.day(first), clock.week(first))
        }
    }

    @Test fun missingTimeFiresAtFirstValidMinute() {
        val clock = game.copy(hour = 2, resetHour = 2, resetMinute = 30).calendar
        val boundary = at("2026-03-08T07:00:00Z")
        assertEquals(boundary, clock.next(boundary.minusMillis(1)))
        assertEquals("2026-03-08", clock.day(boundary).toString())
        assertEquals(at("2026-03-09T06:30:00Z"), clock.next(boundary))
    }

    @Test fun repeatedLocalHourCannotTriggerTwiceOrReopenYesterday() {
        val clock = game.copy(resetHour = 1, resetMinute = 30).calendar
        val first = at("2026-11-01T05:30:00Z")
        val secondHour = at("2026-11-01T06:01:00Z")
        assertEquals(first, clock.next(first.minusSeconds(1)))
        assertEquals(at("2026-11-02T06:30:00Z"), clock.next(first))
        assertEquals(clock.day(first), clock.day(secondHour))
        assertEquals(clock.week(first), clock.week(secondHour))
    }

    @Test fun serverDaysAreIndependentOfDeviceTravelAndCatchUpExpiresAtReset() {
        val p = game.copy(serverZone = "Asia/Tokyo", daysMask = 1)
        val now = at("2026-12-27T16:30:00Z")
        for (phone in listOf("America/Los_Angeles", "Australia/Sydney", "UTC")) {
            val clock = ServerCalendar.from(p, ZoneId.of(phone))
            assertEquals(now, clock.next(now.minusMillis(1)))
            assertEquals(at("2027-01-03T16:30:00Z"), clock.next(now))
            assertTrue(clock.due(now.toEpochMilli(), now.plusSeconds(60).toEpochMilli()))
            assertFalse(clock.due(now.toEpochMilli(), now.minusSeconds(1).toEpochMilli()))
            assertFalse(clock.due(now.toEpochMilli(), at("2026-12-27T19:15:00Z").toEpochMilli()))
        }
    }

    @Test fun allDayPatternsAdvanceOverTwoYearsWithoutRepeat() {
        for (mask in 1..127) {
            val clock = game.copy(daysMask = mask).calendar
            var previous = at("2025-01-01T00:00:00Z")
            repeat(106 * Integer.bitCount(mask)) {
                val next = clock.next(previous)
                assertTrue(next > previous)
                val wall = next.atZone(clock.zone)
                assertTrue(mask and (1 shl wall.dayOfWeek.ordinal) != 0)
                assertEquals(clock.routine, wall.toLocalTime())
                previous = next
            }
        }
    }

    @Test fun invalidSettingsCannotWidenTheSchedule() {
        listOf(game.copy(daysMask = 0), game.copy(daysMask = 128), game.copy(weekStart = 8),
            game.copy(serverZone = "Unknown/Server"), game.copy(resetMinute = 60)).forEach {
            assertTrue(runCatching { it.calendar }.isFailure)
        }
    }
}
