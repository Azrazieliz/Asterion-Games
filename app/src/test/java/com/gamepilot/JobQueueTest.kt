package com.gamepilot

import org.junit.Assert.*
import org.junit.Test

class JobQueueTest {
    private val routine = PendingJob(18, "18/main/a", 500L, false)
    private val event = PendingJob(27, "27/jp/b", 900L, true, 1100L)
    private fun restore(jobs: List<PendingJob>) = PendingJob.decode(PendingJob.encode(jobs),
        { error("legacy event flag not expected") }, { error("legacy retry time not expected") })

    @Test fun processDeathPreservesTriggerOrderScopeAndRetryState() {
        val restored = restore(listOf(routine, event))
        assertEquals(listOf(routine, event), restored)
        val pending = restored.last()
        assertFalse(pending.ready("27/jp/b", 601099, false))
        assertTrue(pending.ready("27/jp/b", 601100, false))
        assertFalse(pending.ready("27/global/b", 601100, true))
        assertFalse(pending.ready("27/jp/c", 601100, true))
        assertFalse(pending.ready("27/jp/b", 100, true))
    }

    @Test fun oldRowsCannotBeAssignedToTheCurrentInstallationByIdAlone() {
        val old = PendingJob.decode("""[{"id":26,"queuedAt":2200}]""", { it == 26 }, { 3020 }).single()
        assertTrue(old.eventOnly)
        assertFalse(old.ready("26/global/c", 4000, true))
        assertEquals(old, restore(listOf(old)).single())
    }

    @Test fun pauseRecoveryCannotBroadenAnEventOrDelayANewDailyRoutine() {
        assertEquals(event, event.coalesce(null, 3000))
        assertEquals(event, event.coalesce(true, 4000))
        val combined = event.coalesce(false, 5000)
        assertFalse(combined.eventOnly)
        assertTrue(combined.ready("27/jp/b", 5000, false))
        assertFalse(combined.coalesce(true, 7000).eventOnly)
    }

    @Test fun incompleteOrInvalidQueueIsNeverTreatedAsEmpty() {
        for (raw in listOf("[", """[{"id":3}]""", """[{"id":4,"queuedAt":-1}]""")) {
            assertTrue(runCatching { PendingJob.decode(raw, { false }, { 0 }) }.isFailure)
        }
    }
}
