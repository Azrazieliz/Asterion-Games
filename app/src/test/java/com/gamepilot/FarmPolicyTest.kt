package com.gamepilot

import com.gamepilot.FarmPolicy.*
import org.junit.Assert.*
import org.junit.Test

class FarmPolicyTest {
    private val plan = FarmPolicy(stamina = 10, reserve = 25, attempts = 4, budget = 32, capacity = 200)
    private val start = Observation(stock = 65, energy = 35)

    @Test fun interruptedAttemptsRemainChargedEvenAfterRestart() {
        var used = Usage()
        repeat(3) {
            assertNull(plan.check(used, start, start, 100, 8))
            val saved = plan.charge(used)
            used = Usage(saved.attempts, saved.committed)
        }
        assertEquals(Stop.COST, plan.exhausted(used))
        assertEquals(Stop.RUNS, plan.copy(budget = null).exhausted(Usage(4, 40)))
        assertTrue(runCatching { plan.charge(used) }.isFailure)
    }

    @Test fun energyAndInventoryLimitsAreInclusiveAndRejectConflictingReads() {
        fun reason(value: Observation, prior: Observation? = value) = plan.check(Usage(), prior, value, 199, 8)
        assertNull(reason(start))
        assertEquals(Stop.LOW, reason(start.copy(energy = 34)))
        assertEquals(Stop.CHANGED, reason(start, start.copy(energy = 36)))
        assertEquals(Stop.FULL, reason(start.copy(stock = 193)))
        assertEquals(Stop.FULL, reason(start.copy(limit = 70)))
        assertEquals(Stop.STOCK, reason(start.copy(stock = 199)))
        assertEquals(Stop.COST, plan.exhausted(Usage(1, Long.MAX_VALUE)))
    }

    @Test fun arbitraryLocalizedLabelsRequireExactUnambiguousCounters() {
        val frame = listOf("月の石 ３：１，２３４／２，０００", "体力：５０／１００", "Level: 44")
        assertEquals(Observation(1234, 50, 2000), FarmCounters.read(frame, "月の石 3"))
        assertNull(FarmCounters.read(frame + "AP: 75", "月の石 3"))
        assertNull(FarmCounters.read(frame + "月の石 3: 0", "月の石 3"))
        assertNull(FarmCounters.read(listOf("ore: 3,2", "AP: 9"), "ore"))
        assertNull(FarmCounters.read(listOf("ore: 123456789012345678901", "AP: 9"), "ore"))
        assertNull(FarmCounters.read(listOf("ore: 7", "AP: 9"), "AP"))
    }

    @Test fun noDropRequiresExactSpendAndConsecutivePostActionObservations() {
        val empty = start.copy(energy = 25)
        assertEquals(0L, plan.verifiedYield(start, empty, empty))
        assertNull(plan.verifiedYield(start, start, start))
        val success = empty.copy(stock = 78)
        assertNull(plan.verifiedYield(start, empty, success))
        assertNull(plan.verifiedYield(start, success.copy(energy = 24), success.copy(energy = 24)))
        assertEquals(13L, plan.verifiedYield(start, success, success))
    }

    @Test fun observedYieldChangesRoutePreferenceAndIncludesDryRuns() {
        var learned = YieldSample()
        val alternative = YieldSample().efficiency(5, 100, 10)
        assertTrue(learned.efficiency(10, 100, 10) > alternative)
        listOf(0L, 0L, 0L, 4L).forEach { learned = learned.observe(it) }
        assertEquals(1L, learned.drops)
        assertEquals(1.0, learned.mean, 1e-10)
        assertEquals(1.0, learned.standardError!!, 1e-10)
        assertTrue(learned.efficiency(10, 100, 10) < alternative)
    }
}
