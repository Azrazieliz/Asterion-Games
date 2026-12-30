package com.gamepilot

import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal
import kotlin.random.Random

class NumericRuleTest {
    private fun evaluate(text:String) = NumericRule.compile(text).evaluate(emptyMap())
    private fun checkDecimal(expected:String,actual:BigDecimal) =
        assertEquals("$expected vs $actual",0,actual.compareTo(BigDecimal(expected)))

    @Test fun precedenceRoundingLazyConditionalsAndContinuousScaling() {
        checkDecimal("0.3",evaluate("0.1+.2"))
        checkDecimal("512",evaluate("2^3^2"))
        checkDecimal("-4",evaluate("-2^2"))
        checkDecimal(".25",evaluate("2 ^ -2"))
        checkDecimal("1",evaluate("3 >= 2 && 2 != 1 && (0.50 == .5 || unavailable)"))
        checkDecimal("0",evaluate("0 && 1/0"))
        checkDecimal("3.34",evaluate("if(!0,round(3.345,2),1/0)"))
        checkDecimal("16",evaluate("clamp(lerp(2,30,0.5), 3, 18)"))
        checkDecimal("27.5",evaluate("curve(7, 0,10, 4,20, 8,30)"))
        checkDecimal("10",evaluate("curve(-7, 0,10, 4,20, 8,30)"))
        checkDecimal("30",evaluate("curve(500, 0,10, 4,20, 8,30)"))
        checkDecimal("-3",evaluate("floor(-1.5) + ceil(-1.5)"))
        val rule=NumericRule.compile("攻撃力 * (1 + bonus) + bonus")
        assertEquals(setOf("攻撃力","bonus"),rule.references)
        checkDecimal("15.5",rule.evaluate(mapOf("攻撃力" to BigDecimal.TEN,"bonus" to BigDecimal("0.5"))))
    }

    @Test fun refusesUnboundedMalformedOrAmbiguousExpressions() {
        listOf("", "raw()", "a+b", "2**3","call(1)","round(1,33)","1/0","1 2","3 +",
            "x=3","'abc'","min(2)","curve(1,2,3,2,9)","clamp(1,3,0)","0^-1","1^129","4^.5",
            "1" + "+1".repeat(80),"(".repeat(60)+"1"+")".repeat(60),"9".repeat(130),
            "1 + ".repeat(1100)+"2","3;exit").forEach {
            assertTrue(it,runCatching { evaluate(it) }.isFailure)
        }
        assertTrue(runCatching { NumericRule.decimal("1e99999") }.isFailure)
        assertTrue(runCatching { NumericRule.checked(BigDecimal("1E-1000000000")) }.isFailure)
    }

    @Test fun dependencyUpdatesAreAtomicAndPropagateOnlyIfValuesChange() {
        val graph=RuleGraph(setOf("a","b"),linkedMapOf("final" to "z+b2", "z" to "12/(a-4)",
            "b2" to "2*b", "tier" to "floor(a/10)", "reward" to "tier*10"))
        val state=graph.start(mapOf("a" to BigDecimal.ONE,"b" to BigDecimal.TEN))
        assertEquals(setOf("z","a","b2","b"),graph.dependencies("final").toSet())
        assertEquals(setOf("z","tier","final"),state.update(mapOf("a" to BigDecimal("2"))).toSet())
        assertTrue(state.update(mapOf("a" to BigDecimal("2.0"))).isEmpty())
        val old=state.values.toMap()
        assertTrue(runCatching { state.update(mapOf("a" to BigDecimal("4"),"b" to BigDecimal.ZERO)) }.isFailure)
        assertTrue(runCatching { state.update(mapOf("z" to BigDecimal.ZERO)) }.isFailure)
        assertEquals(old,state.values)
        checkDecimal("14",state.values.getValue("final"))
        assertTrue(runCatching { RuleGraph(setOf("x"),mapOf("x" to "0")) }.isFailure)
        assertTrue(runCatching { RuleGraph(setOf("x"),mapOf("y" to "u")) }.isFailure)
        assertTrue(runCatching { RuleGraph(setOf("x"),mapOf("y" to "x+z","z" to "2*y")) }.isFailure)
    }

    @Test fun randomIncrementalEvaluationMatchesFreshUnorderedDags() {
        val rng=Random(17041)
        repeat(30) {
            val inputs=(0..4).associate { "n$it" to rng.nextInt(50).toBigDecimal() }.toMutableMap()
            val definitions=(5..59).shuffled(rng).associate { i ->
                "n$i" to "n"+rng.nextInt(i)+" + n"+rng.nextInt(i)+" * "+rng.nextInt(1,4)
            }
            val graph=RuleGraph(inputs.keys,definitions)
            val state=graph.start(inputs)
            repeat(30) {
                val changes=List(3) { "n"+rng.nextInt(5) to rng.nextInt(-50,50).toBigDecimal() }.toMap()
                inputs.putAll(changes)
                val dirty=state.update(changes)
                assertEquals(dirty.size,dirty.distinct().size)
                assertEquals(graph.start(inputs).values,state.values)
            }
        }
    }
}
