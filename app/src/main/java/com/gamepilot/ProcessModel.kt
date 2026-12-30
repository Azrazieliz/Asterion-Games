package com.gamepilot

import java.math.BigDecimal
import java.math.BigInteger
import java.util.PriorityQueue
import java.util.SplittableRandom

/** A local experiment. Clock units are supplied by the author. All state
 * assignments in an outcome read the same pre-event values. */
internal data class ProcessModel(
    val clock: Clock,
    val horizon: Long,
    val initial: Map<String,String>,
    val derived: Map<String,String>,
    val events: List<Event>,
    val metric: String
) {
    enum class Clock { TURN, MILLISECOND, TICK }
    data class Event(
        val id:String,
        val outcomes: List<Outcome>,
        val after:String?=null,
        val delay:Long=0,
        val period:Long=0,
        val repetitions:Int=1,
        val priority:Int=0,
        val guard:String="1",
        val cooldown:Long=0
    )
    data class Outcome(val name:String, val assign:Map<String,String>, val weight:String="1")

    companion object {
        const val CURRENT_TIME="elapsed"
        const val LIMIT=1_000_000_000_000_000L
    }
}

/** No reflection, networking or generated code. Models execute against bounded
 * in-memory state and never write inventory or source knowledge. */
internal class ProcessEngine(val model: ProcessModel) {
    companion object {
        const val VERSION="decimal-events-v1"
        const val MAX_EVENTS=250_000
        private const val MAX_QUEUE=16_384
    }
    private val initial=model.initial.mapValues { NumericRule.decimal(it.value) }
    val graph=RuleGraph(initial.keys+ProcessModel.CURRENT_TIME,model.derived)
    private data class Effect(val name:String,val weight:NumericRule,val assignments:Map<String,NumericRule>)
    private data class Step(val spec:ProcessModel.Event,val guard:NumericRule,val effects:List<Effect>,val salt:Long)
    private val children:Map<String?,List<Step>>
    private fun compile(source:String,id:String)=NumericRule.compile(source).also { graph.requireKnown(it,id) }

    init {
        require(model.horizon in 0..ProcessModel.LIMIT) { "Invalid time horizon" }
        require(ProcessModel.CURRENT_TIME !in initial) { "elapsed is the simulation clock" }
        require(model.metric in graph.keys) { "Choose an existing measurement" }
        require(model.events.size<=512) { "Too many event definitions" }
        val ids=model.events.mapTo(mutableSetOf()) { it.id }
        require(ids.size==model.events.size) { "Event names must be distinct" }
        var clauses=0
        val compiled=model.events.map { step ->
            val id=step.id
            require(id.isNotBlank() && id.length<=96 && id==id.trim()) { "Invalid event name" }
            require(step.after==null || step.after in ids) { "Unknown trigger in $id" }
            require(step.delay in 0..ProcessModel.LIMIT && step.cooldown in 0..ProcessModel.LIMIT &&
                step.period in 0..ProcessModel.LIMIT && step.repetitions in 1..MAX_EVENTS &&
                (step.repetitions==1 || step.period>0)) { "Invalid timing for $id" }
            require(step.outcomes.size in 1..128) { "Specify between 1 and 128 outcomes in $id" }
            val names=mutableSetOf<String>()
            val effects=step.outcomes.map { outcome ->
                require(outcome.name.isNotBlank() && outcome.name.length<=96 && names.add(outcome.name)) {
                    "Name each outcome uniquely in $id"
                }
                require(initial.keys.containsAll(outcome.assign.keys)) { "Only initial values are writable in $id" }
                clauses+=1+outcome.assign.size
                require(clauses<=8192) { "The model has too many assignments" }
                Effect(outcome.name,compile(outcome.weight,id),outcome.assign.mapValues { compile(it.value,id) })
            }
            Step(step,compile(step.guard,id),effects,digest(id).take(15).toLong(16))
        }
        children=compiled.groupBy { it.spec.after }
        // Every triggered event must be reachable from an independent clock.
        val queue=java.util.ArrayDeque(children[null].orEmpty())
        var seen=0
        while(queue.isNotEmpty()) { seen++; queue.addAll(children[queue.remove().spec.id].orEmpty()) }
        require(seen==compiled.size) { "Trigger cycle. Use a clock and a guard for repeated feedback." }
        start(emptyMap())
    }

    private fun start(overrides:Map<String,BigDecimal>):RuleGraph.State {
        require(initial.keys.containsAll(overrides.keys)) { "Unknown input" }
        return graph.start(initial+overrides+(ProcessModel.CURRENT_TIME to BigDecimal.ZERO))
    }

    private data class Alarm(val at:Long,val serial:Long,val step:Step,val remaining:Int)
    data class Trace(val time:Long,val event:String,val result:String,val changes:Map<String,BigDecimal>,
                     val measurement:BigDecimal,val skipped:Boolean)
    data class Run(val seed:Long,val final:Map<String,BigDecimal>,val processed:Int,val fired:Int,
                   val trace:List<Trace>,val score:BigDecimal)

    /** Integer rejection sampling preserves exact decimal ratios. Each event
     * type owns its random stream, independent of unrelated events. */
    private fun choose(step:Step,values:Map<String,BigDecimal>,random:SplittableRandom):Effect {
        val weights=step.effects.map { it.weight.evaluate(values) }
        require(weights.all { it.signum()>=0 } && weights.any { it.signum()>0 }) {
            "Weights for "+step.spec.id+" must be non-negative with positive total"
        }
        if(weights.size==1) return step.effects.single()
        val scale=weights.maxOf { it.scale() }
        val counts=weights.map { it.setScale(scale).unscaledValue() }
        val total=counts.fold(BigInteger.ZERO,BigInteger::add)
        var sample:BigInteger
        if(total.bitLength()<63) sample=BigInteger.valueOf(random.nextLong(total.toLong()))
        else {
            val bits=total.bitLength()
            val bytes=ByteArray((bits+7)/8)
            do {
                for(i in bytes.indices) bytes[i]=random.nextInt(256).toByte()
                bytes[0]=(bytes[0].toInt() and (255 ushr (8*bytes.size-bits))).toByte()
                sample=BigInteger(1,bytes)
            } while(sample>=total)
        }
        counts.forEachIndexed { index,count ->
            if(sample<count) return step.effects[index]
            sample=sample.subtract(count)
        }
        error("Outcome selection outside distribution")
    }

    fun run(seed:Long,overrides:Map<String,BigDecimal> = emptyMap(),traceLimit:Int=128,
            eventBudget:Int=MAX_EVENTS,admit:()->Boolean={true}):Run {
        require(traceLimit in 0..4096 && eventBudget in 1..MAX_EVENTS)
        val state=start(overrides)
        var serial=0L
        val alarms=PriorityQueue(compareBy<Alarm> { it.at }.thenByDescending { it.step.spec.priority }.thenBy { it.serial })
        val available=mutableMapOf<String,Long>()
        val streams=mutableMapOf<String,SplittableRandom>()
        val trace=mutableListOf<Trace>()
        var traceCells=0
        fun schedule(step:Step,at:Long,count:Int) {
            if(at>model.horizon) return
            require(alarms.size<MAX_QUEUE) { "Too many pending events. Reduce simultaneous triggers." }
            alarms.add(Alarm(at,serial++,step,count))
        }
        fun emit(id:String?,now:Long) {
            for(child in children[id].orEmpty()) schedule(child,now+child.spec.delay,child.spec.repetitions)
        }
        var processed=0
        var fired=0
        emit(null,0)
        fun checkBudget() {
            if(Thread.currentThread().isInterrupted || !admit()) throw InterruptedException("Experiment paused")
        }
        checkBudget()
        while(alarms.isNotEmpty()) {
            require(processed<eventBudget) { "Event budget exhausted. No partial score was recorded." }
            if(++processed%64==0) checkBudget()
            val alarm=alarms.remove()
            val step=alarm.step
            val spec=step.spec
            val now=alarm.at
            state.update(mapOf(ProcessModel.CURRENT_TIME to now.toBigDecimal()))
            if(alarm.remaining>1) schedule(step,now+spec.period,alarm.remaining-1)
            var assigned=emptyMap<String,BigDecimal>()
            var skipped=true
            val label=when {
                now<(available[spec.id]?:0L) -> "Cooling down"
                step.guard.evaluate(state.values).signum()==0 -> "Condition unmet"
                else -> {
                    val effect=choose(step,state.values,streams.getOrPut(spec.id) { SplittableRandom(seed xor step.salt) })
                    assigned=effect.assignments.mapValues { it.value.evaluate(state.values) }
                    state.update(assigned)
                    available[spec.id]=now+spec.cooldown
                    fired++
                    skipped=false
                    emit(spec.id,now)
                    effect.name
                }
            }
            if(trace.size<traceLimit && traceCells<16384) {
                traceCells+=1+assigned.size
                trace.add(Trace(now,spec.id,label,assigned,state.values.getValue(model.metric),skipped))
            }
        }
        checkBudget()
        state.update(mapOf(ProcessModel.CURRENT_TIME to model.horizon.toBigDecimal()))
        return Run(seed,state.values,processed,fired,trace,state.values.getValue(model.metric))
    }
}
