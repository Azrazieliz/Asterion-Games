package com.gamepilot

import org.junit.Assert.*
import org.junit.Test
import java.math.BigInteger
import java.util.Random

class LineupSearchTest {
    @Test fun smallAssignmentsMatchRecursiveOracleWithPositionChanges() {
        for(n in 1..7) for(k in 1..minOf(n,4)) {
            val roster=List(n) { "member$it" }
            val oracle=mutableSetOf<List<String>>()
            fun visit(path:List<String>) {
                if(path.size==k) oracle.add(path)
                else (roster-path.toSet()).forEach { visit(path+it) }
            }
            visit(emptyList())
            val search=LineupSearch(roster,k,oracle.size,72)
            val actual=mutableSetOf<List<String>>()
            assertEquals(oracle.size.toBigInteger(),search.space)
            assertEquals(oracle.size,search.run { assertTrue(actual.add(it)); null })
            assertEquals(oracle,actual)
        }
    }

    @Test fun interruptedLargeStudyReusesDeterministicPrefixWithoutDuplicateTeams() {
        val roster=List(50000) { "hero-$it" }
        val cache=linkedMapOf<List<String>,List<BigInteger>>()
        fun run(interrupt:Boolean):List<List<String>> {
            val seen=mutableListOf<List<String>>()
            val search=LineupSearch(roster,8,200,101)
            assertTrue(search.space>Long.MAX_VALUE.toBigInteger())
            val count=search.run { team ->
                if(interrupt && seen.size==90) throw InterruptedException()
                seen.add(team)
                assertEquals(8,team.distinct().size)
                cache.getOrPut(team) {
                    val ids=team.map { it.substringAfter('-').toInt() }
                    listOf(ids.sum().toBigInteger(),(-ids.first()).toBigInteger())
                }
            }
            assertEquals(200,count)
            return seen
        }
        assertThrows(InterruptedException::class.java) { run(true) }
        val prefix=cache.keys.toList()
        val actual=run(false)
        assertEquals(prefix,actual.take(90))
        assertEquals(200,cache.size)
        assertEquals(200,actual.distinct().size)
        assertEquals(actual,run(false))
    }

    @Test fun rankingsMatchExhaustiveDominanceIncludingTiesAndTradeoffs() {
        val r=Random(892)
        repeat(100) {
            val d=1+r.nextInt(5)
            val values=List(1+r.nextInt(45)) { i -> "team$i" }.associateWith {
                List(d) { (r.nextInt(12)-6).toBigInteger() }
            }
            val expected=mutableListOf<Set<String>>()
            val left=values.toMutableMap()
            while(left.isNotEmpty()) {
                val leaders=left.filterValues { x -> left.values.none { y ->
                    (x!=y) && x.indices.all { i -> y[i]>=x[i] }
                }}.keys
                expected.add(leaders)
                leaders.forEach { left.remove(it) }
            }
            assertEquals(expected,LineupSearch.fronts(values).map { it.toSet() })
        }
    }

    @Test fun exactAggregateProtectsCloseResultsAndVarianceNearLongLimit() {
        val a=TrialSummary.of(2) { Long.MAX_VALUE-it }
        val b=TrialSummary.of(2) { Long.MAX_VALUE }
        assertEquals(0.5,a.standardError!!,0.0)
        assertNull(TrialSummary.of(1) { 0L }.standardError)
        assertEquals(listOf(listOf("b"),listOf("a")),LineupSearch.fronts(
            mapOf("a" to listOf(a.total),"b" to listOf(b.total))))
    }

    @Test fun rejectsDuplicateMembersAndChangingObjectiveDimensions() {
        assertThrows(IllegalArgumentException::class.java) { LineupSearch(listOf("x","x"),2,3,1) }
        val s=LineupSearch(listOf("x","y"),1,2,1)
        assertThrows(IllegalArgumentException::class.java) {
            s.run { if(it.first()=="x") listOf(BigInteger.ZERO) else listOf(BigInteger.ONE,BigInteger.ONE) }
        }
    }
}
