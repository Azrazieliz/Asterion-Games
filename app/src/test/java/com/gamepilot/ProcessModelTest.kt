package com.gamepilot

import com.gamepilot.ProcessModel.Clock
import com.gamepilot.ProcessModel.Event
import com.gamepilot.ProcessModel.Outcome
import java.math.BigDecimal
import org.junit.Assert.*
import org.junit.Test

class ProcessModelTest {
    private val switch=Event("switch",listOf(Outcome("swap",mapOf("a" to "b","b" to "a"))),
        delay=1,period=1,repetitions=6,priority=3,cooldown=2)
    private val record=Event("record",listOf(Outcome("add",mapOf("points" to "points+value"))),
        after="switch",guard="a>b")
    private val model=ProcessModel(Clock.TURN,6,mapOf("a" to "2","b" to "4","points" to "0"),
        mapOf("value" to "a*elapsed", "score" to "points+b"),listOf(record,switch),"score")

    @Test fun triggersReadTheSamePreStateAndRespectGuardCooldownAndHorizon() {
        val result=ProcessEngine(model).run(22L)
        assertEquals(9,result.processed)
        assertEquals(5,result.fired)
        assertEquals(listOf(1L,5L),result.trace.filter { it.event=="record" && !it.skipped }.map { it.time })
        assertEquals(3,result.trace.count { it.result=="Cooling down" })
        assertEquals(1,result.trace.count { it.result=="Condition unmet" })
        assertEquals(26,result.score.intValueExact())
        assertEquals(24,result.final.getValue("value").intValueExact())
        val skipped=ProcessEngine(model.copy(horizon=0)).run(48L)
        assertEquals(0,skipped.processed)
        assertEquals(4,skipped.score.intValueExact())
    }
    @Test fun repeatedDelayedTriggersAndPriorityAreReproducible() {
        fun pulse(name:String,value:String,p:Int)=Event(name,listOf(Outcome("add",mapOf("points" to value))),priority=p)
        val delayed=pulse("decay","points*0.5",4).copy(after="add",delay=1500,period=500,repetitions=3)
        val events=listOf(pulse("add","points+2",1),delayed,pulse("initialize","10",10))
        val engine=ProcessEngine(model.copy(clock=Clock.MILLISECOND,horizon=2000,events=events))
        val result=engine.run(117)
        assertEquals(listOf("initialize","add","decay","decay"),result.trace.map { it.event })
        assertEquals(7,result.score.intValueExact())
        assertEquals(result,engine.run(117))
        assertEquals(0,engine.run(117,traceLimit=0).trace.size)
    }
    @Test fun malformedModelsAndIncompleteRunsCannotProduceAnEstimate() {
        val bad=listOf(model.copy(metric="none"),model.copy(horizon=-1),
            model.copy(initial=model.initial+("elapsed" to "3")),
            model.copy(events=listOf(switch,switch)),
            model.copy(events=listOf(record)),
            model.copy(events=listOf(switch.copy(period=0))),
            model.copy(events=listOf(switch.copy(after="record"),record)),
            model.copy(events=listOf(switch.copy(guard="undefined"))),
            model.copy(events=listOf(switch.copy(outcomes=listOf(Outcome("bad",mapOf("score" to "0")))))),
            model.copy(events=listOf(switch.copy(outcomes=listOf(Outcome("bad",emptyMap(),"-1"))))),
            model.copy(events=listOf(switch.copy(outcomes=listOf(Outcome("bad",emptyMap(),"0"))))))
        bad.forEach { assertTrue(runCatching { ProcessEngine(it).run(0) }.isFailure) }
        val engine=ProcessEngine(model)
        assertTrue(runCatching { engine.run(0,eventBudget=7) }.isFailure)
        assertTrue(runCatching { engine.run(0,admit={false}) }.exceptionOrNull() is InterruptedException)
        assertTrue(runCatching { engine.run(0,mapOf("score" to BigDecimal.ZERO)) }.isFailure)
        assertTrue(runCatching { ProcessStudy.sensitivity(engine,"b",listOf(BigDecimal.ONE),50,4,{false}) }.isFailure)
    }

    private fun randomModel()=model.copy(events=listOf(Event("find",listOf(
        Outcome("lost",emptyMap(),"0.875"),Outcome("found",mapOf("points" to "points+a"),"0.125")),
        period=1,repetitions=4)),metric="points")

    @Test fun samplesWeightedOutcomesIndependentlyAndPairsAlternativeInputs() {
        val m=randomModel()
        val engine=ProcessEngine(m)
        val experiment=ProcessStudy.sensitivity(engine,"a",listOf(4.toBigDecimal()),2048,3981L)
        assertEquals(2,experiment.results.size)
        val baseline=experiment.results.first()
        val alternative=experiment.results.last()
        assertTrue(baseline.distribution.mean.toDouble() in .89..1.11)
        assertEquals(baseline.distribution,alternative.change)
        assertEquals(0,alternative.decreased)
        assertTrue(alternative.increased>0)
        assertEquals(baseline.first,engine.run(baseline.first.seed))
        val modified=m.copy(events=listOf(Event("noise",listOf(Outcome("one",emptyMap()),Outcome("two",emptyMap()))))+m.events)
        val withNoise=ProcessEngine(modified)
        for(seed in 10L..70L) assertEquals(engine.run(seed).score,withNoise.run(seed).score)
        val giant=ProcessEngine(m.copy(events=m.events.map { step -> step.copy(outcomes=step.outcomes.map {
            it.copy(weight="("+it.weight+")*10^45") }) }))
        for(seed in 2L..60L) assertTrue(giant.run(seed).score.intValueExact() in 0..8)
    }

    @Test fun quantifiesErrorAndFlagsContradictionsWithoutUpdatingTheModel() {
        val engine=ProcessEngine(model)
        val fit=ProcessStudy.validate(engine,listOf(
            ProcessStudy.Observation("trial one",emptyMap(),26.toBigDecimal()),
            ProcessStudy.Observation("trial two",emptyMap(),30.toBigDecimal())
        ),3,42)
        assertEquals(-2,fit.bias.intValueExact())
        assertEquals(2,fit.absoluteError.intValueExact())
        assertEquals(listOf(false,true),fit.residuals.map { it.outsideCentralRange })
        assertEquals(26,engine.run(123).score.intValueExact())
    }

    @Test fun constantSmallAndVeryLargeSamplesKeepTheirScaleAndError() {
        assertNull(ProcessStudy.summarize(listOf(BigDecimal.ONE)).lower95)
        val stats=ProcessStudy.summarize(listOf("999999999999999999999999999999","1000000000000000000000000000001")
            .map(::BigDecimal))
        assertEquals(0,stats.mean.compareTo(BigDecimal("1e30")))
        assertEquals(0,stats.standardError!!.compareTo(BigDecimal.ONE))
        assertEquals(12.707,stats.margin95!!.toDouble(),1e-8)
        val tiny=ProcessStudy.summarize(listOf(BigDecimal("1e-300"),BigDecimal("2e-300"),BigDecimal("3e-300")))
        assertEquals(1/kotlin.math.sqrt(3.0),tiny.standardError!!.scaleByPowerOfTen(300).toDouble(),1e-14)
    }
}
