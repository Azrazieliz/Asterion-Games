package com.gamepilot

import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal

/** No engine fixtures. These rules and variable names belong to this test. */
class UnseenMechanicTest {
    private fun observation(i:Int,j:Int,k:Int,result:Int)=MechanicInduction.Sample(mapOf(
        "风" to i.toBigDecimal(),"echo" to j.toBigDecimal(),"third" to k.toBigDecimal()),result.toBigDecimal(),"$i/$j/$k")

    @Test fun infersCoupledNonlinearEffectsAndExecutesOnUnseenCombinations() {
        val rng=java.util.Random(478302)
        fun independent(i:Int,j:Int,k:Int)=observation(i,j,k,9+i*j*3-2*i*i+4*j)
        val rows=List(90) { independent(rng.nextInt(20),rng.nextInt(19),rng.nextInt(80)) }
        val fit=MechanicInduction.infer(rows)
        val candidate=requireNotNull(fit.forecast) { fit.toString() }
        assertEquals(setOf("风","echo"),candidate.variables)
        val expression=NumericRule.compile(candidate.source)
        repeat(50) {
            val r=independent(20+rng.nextInt(20),24+rng.nextInt(30),rng.nextInt(96))
            assertEquals(0,expression.evaluate(r.x).compareTo(r.y))
        }
        assertEquals(fit,MechanicInduction.infer(rows.reversed()))
        assertTrue(fit.validation>=20)
    }

    @Test fun discoversConditionalInteractionWithAHiddenThreshold() {
        val rows=(0..12).flatMap { x -> (0..8).map { j ->
            observation(x,j,(x*x+3*j)%7,if(x>=6) 4*j+11 else j+11)
        } }
        val result=MechanicInduction.infer(rows)
        val formula=NumericRule.compile(requireNotNull(result.forecast) { result.toString() }.source)
        for(x in listOf(5,6)) {
            val r=observation(x,12,70,if(x==5) 23 else 59)
            assertEquals(0,formula.evaluate(r.x).compareTo(r.y))
        }
        assertFalse("third" in formula.references)
    }

    @Test fun proposesAnInterventionInsteadOfTrustingSpuriousCorrelationAndRejectsChangedLaws() {
        val twins=(0..40).map { observation(it,it,0,it*7+1) }
        val ambiguous=MechanicInduction.infer(twins)
        assertEquals(ambiguous.toString(),MechanicInduction.Status.AMBIGUOUS,ambiguous.status)
        assertNull(ambiguous.forecast)
        val experiment=ambiguous.probe!!
        assertNotEquals(experiment.inputs["风"],experiment.inputs["echo"])
        assertTrue(experiment.predictions.distinct().size>1)
        val held=twins+observation(12,12,0,9)
        val conflict=MechanicInduction.infer(held)
        assertEquals(MechanicInduction.Status.CONTRADICTION,conflict.status)
        assertEquals(2,conflict.contradictions.size)
        assertNull(conflict.forecast)
        assertEquals(MechanicInduction.Status.SPARSE,MechanicInduction.infer(List(100){ twins.first() }).status)
    }

    @Test fun independentHoldoutCanRefuteAnApparentlyPerfectFit() {
        val rows=(0..45).map { observation(it,0,0,it*3+3) }
        val fit=MechanicInduction.infer(rows)
        val hidden=fit.validationOrigins.first()
        val revised=rows.map { if(it.origin==hidden) it.copy(y=BigDecimal.TEN) else it }
        val broken=MechanicInduction.infer(revised)
        assertTrue(broken.candidates.first().trainError<1e-10)
        assertTrue(broken.candidates.first().testError>0)
        assertNull(broken.forecast)
    }
}
