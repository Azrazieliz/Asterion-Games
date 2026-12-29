package com.gamepilot

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class FarmSearchTest {
    private fun route(id: String, cost: Long, a: Long, b: Long, count: Long? = null, item: Int = 0) =
        FarmSearch.Route(id, item, listOf(a, b), FarmPolicy(cost, 2, count))

    @Test fun limitedFastRouteAndCoProductsArePlannedTogether() {
        val choices = listOf(route("both", 3, 5, 3, 1), route("a", 9, 6, 0), route("b", 7, 0, 3, item = 1))
        val plan = FarmSearch.solve(listOf(0, 0), listOf(10, 6), choices, 21, 1000) { true }!!
        assertEquals(19L, plan.cost)
        assertEquals(setOf("a", "both", "b"), plan.steps.toSet())
        assertNull(FarmSearch.solve(listOf(0, 0), listOf(10, 6), choices, 20, 1000) { true })
    }

    @Test fun priorCommitmentsAndOverflowCannotBeSpentTwice() {
        val used = route("both", 1, 2, 1, 1).copy(used = FarmPolicy.Usage(1, 1))
        val other = route("b", 3, 1, 1, item = 1)
        val capped = route("a", 2, 1, 0).copy(policy = FarmPolicy(2, 0, capacity = 1))
        val plan = FarmSearch.solve(listOf(0, 0), listOf(1, 1), listOf(used, other, capped), 5, 100) { true }
        assertEquals(listOf("b"), plan!!.steps)
        assertNull(FarmSearch.solve(listOf(0, 0), listOf(1, 2), listOf(used, other, capped), 20, 100) { true })
    }

    @Test fun generatedSmallInstancesAgreeWithIndependentEnumeration() {
        val r = Random(83907)
        repeat(150) {
            val x = r.nextLong(1, 12)
            val y = r.nextLong(1, 12)
            val a = route("a", r.nextLong(1, 9), r.nextLong(1, 6), 0, r.nextLong(1, 5))
            val b = route("b", r.nextLong(1, 9), 0, r.nextLong(1, 6), r.nextLong(1, 5), 1)
            val c = route("c", r.nextLong(1, 9), r.nextLong(1, 6), 0, r.nextLong(1, 5))
            val stamina = r.nextLong(3, 50)
            var optimal: Long? = null
            for (i in 0..a.policy.attempts!!) for (j in 0..b.policy.attempts!!) for (k in 0..c.policy.attempts!!) {
                val cost = i * a.policy.stamina + j * b.policy.stamina + k * c.policy.stamina
                if (i * a.yield[0] + k * c.yield[0] >= x && j * b.yield[1] >= y && cost <= stamina - 2)
                    optimal = minOf(cost, optimal ?: Long.MAX_VALUE)
            }
            val plan = FarmSearch.solve(listOf(0, 0), listOf(x, y), listOf(a, b, c), stamina, 5000) { true }
            assertEquals("trial $it", optimal, plan?.cost)
        }
    }

    @Test(expected = InterruptedException::class)
    fun deferredSearchDoesNotClaimInfeasibility() {
        FarmSearch.solve(listOf(0, 0), listOf(1, 1), listOf(route("joint", 1, 1, 1)), 4, 20) { false }
    }
}
