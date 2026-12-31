package com.gamepilot

import java.util.ArrayDeque
import java.util.PriorityQueue
import kotlin.math.max
import kotlin.math.min

/**
 * Open-vocabulary quantitative planning. Facts can denote an inventory count,
 * a location, a flag, a mode, or any observable integer property. Missing is
 * distinct from zero. A plan describes predictions and conveys no input rights.
 */
internal object WorldPlanner {
    data class Range(val minimum:Long=0,val maximum:Long=Long.MAX_VALUE) {
        init { require(minimum>=0 && maximum>=minimum) }
        fun accepts(value:Long?)=value!=null && value in minimum..maximum
        fun distance(value:Long?):Double=when {
            value==null -> 1.0
            value<minimum -> (minimum-value).toDouble()/minimum
            value>maximum -> (value-maximum).toDouble()/value
            else -> 0.0
        }
    }
    data class Goal(val fact:String,val range:Range,val priority:Int=1,val deadline:Long=Long.MAX_VALUE) {
        init { require(fact.isNotBlank() && priority in 1..10000 && deadline>=0) }
    }
    /** The assignments read the pre-state. Preconditions also apply to any
     * variable used by an expression, including a nonconsumable catalyst. */
    data class Expression(val source:String,val bindings:Map<String,String>) {
        private val code=NumericRule.compile(source)
        init { require(bindings.keys==code.references && bindings.values.none { it.isBlank() }) }
        fun value(state:Map<String,Long>)=code.evaluate(bindings.mapValues { state.getValue(it.value).toBigDecimal() })
    }
    data class Rule(
        val id:String,
        val requireFacts:Map<String,Range> = emptyMap(),
        val consume:Map<String,Long> = emptyMap(),
        val produce:Map<String,Long> = emptyMap(),
        val assign:Map<String,Expression> = emptyMap(),
        val guard:Expression?=null,
        val opens:Long=0,
        val closes:Long=Long.MAX_VALUE,
        val duration:Long=1,
        val cooldown:Long=0,
        val limit:Long=Long.MAX_VALUE,
        val effort:Double=1.0,
        val reliability:Double=1.0
    ) {
        val writes=consume.keys+produce.keys+assign.keys
        val reads=requireFacts.keys+writes+assign.values.flatMap { it.bindings.values }+guard?.bindings?.values.orEmpty()
        val penalty=effort/reliability
        init {
            require(id.isNotBlank() && writes.isNotEmpty() && reads.none { it.isBlank() })
            require(consume.values.all { it>0 } && produce.values.all { it>0 })
            require(assign.keys.none { it in produce || it in consume })
            require(opens>=0 && opens<closes && duration>=0 && cooldown>=0 && limit>=1)
            require(reliability>0.0 && reliability<=1.0 && effort>0.0 && penalty.isFinite())
        }
    }

    /** One unit every [period] milliseconds starting at [first]. */
    data class Regeneration(val first:Long,val period:Long,val capacity:Long) {
        init { require(first>=0 && period>0 && capacity>=0) }
        private fun count(at:Long):Long=if(at<first) 0 else Math.addExact(1,(at-first)/period)
        fun advance(value:Long,from:Long,to:Long):Long {
            if(value>=capacity) return value
            val change=count(to)-count(from)
            return value+min(capacity-value,change)
        }
        fun whenReady(from:Long,needed:Long):Long {
            require(needed>0)
            return Math.addExact(first,Math.multiplyExact(Math.addExact(count(from),needed-1),period))
        }
    }
    data class Problem(
        val stock:Map<String,Long>,val goals:List<Goal>,val rules:List<Rule>,
        val reserves:Map<String,Long> = emptyMap(),val capacities:Map<String,Long> = emptyMap(),
        val regeneration:Map<String,Regeneration> = emptyMap(),
        val start:Long=0,val until:Long=Long.MAX_VALUE,val waitingCostPerMs:Double=0.0
    ) {
        init {
            require(goals.isNotEmpty() && goals.distinctBy { it.fact }.size==goals.size)
            require(start>=0 && until>=start && waitingCostPerMs.isFinite() && waitingCostPerMs>=0)
            require(rules.distinctBy { it.id }.size==rules.size)
            for(map in listOf(stock,reserves,capacities)) require(map.all { it.key.isNotBlank() && it.value>=0 })
        }
    }

    enum class Cause { UNKNOWN_BALANCE, UNKNOWN_PRODUCER, RESERVE, CAPACITY, WINDOW, REQUIREMENT, ARITHMETIC, LIMIT, BUDGET, NO_PROGRESS }
    data class Gap(val cause:Cause,val fact:String,val rule:String="")
    data class Action(val rule:String,val times:Long,val start:Long,val finish:Long,
                      val before:Map<String,Long>,val after:Map<String,Long>)
    data class Plan(val steps:List<Action>,val cost:Double,val finish:Long,val result:Map<String,Long>)
    data class Report(val plan:Plan?,val alternatives:List<Plan>,val partial:Plan?,
                      val gaps:Set<Gap>,val considered:Int,val exhaustive:Boolean,val dependencies:Set<String>)
    private data class State(val facts:Map<String,Long>,val used:Map<String,Long>,val ready:Map<String,Long>)
    private class Node(val state:State,val time:Long,val cost:Double,val distance:Double,
                       val previous:Node?,val action:Action?,val serial:Int,val potential:Double) {
        var expanded=false
        fun plan():Plan {
            val steps=ArrayDeque<Action>()
            var cursor:Node?=this
            while(cursor!=null) {
                cursor.action?.let(steps::addFirst)
                cursor=cursor.previous
            }
            return Plan(steps.toList(),cost,time,state.facts)
        }
    }

    /** Discover prerequisite chains by relevance, including capacity blockers.
     * Each fact and rule is visited at most once regardless of cycles. */
    private class Relevance(p:Problem) {
        val facts=linkedSetOf<String>()
        val rules=linkedSetOf<Rule>()
        val levels=linkedMapOf<String,Int>()
        val demands=mutableMapOf<String,MutableSet<Long>>()
        init {
            val producers=mutableMapOf<String,MutableList<Rule>>()
            for(r in p.rules) for(f in r.writes) producers.getOrPut(f) { mutableListOf() }.add(r)
            val queue=ArrayDeque<Pair<String,Int>>()
            fun demand(name:String,n:Long) { demands.getOrPut(name) { sortedSetOf() }.add(n) }
            for(g in p.goals) {
                queue.add(g.fact to 0)
                demand(g.fact,g.range.minimum)
                if(g.range.maximum<Long.MAX_VALUE) demand(g.fact,g.range.maximum)
            }
            while(queue.isNotEmpty()) {
                val (fact,depth)=queue.removeFirst()
                if(!facts.add(fact)) continue
                levels[fact]=depth
                for(r in producers[fact].orEmpty()) {
                    if(!rules.add(r)) continue
                    for(key in r.reads) queue.add(key to depth+1)
                    r.requireFacts.forEach { (name,range) ->
                        demand(name,range.minimum)
                        if(range.maximum<Long.MAX_VALUE) demand(name,range.maximum)
                    }
                    r.consume.forEach { (name,n) ->
                        val floor=p.reserves[name]?:0
                        if(n<=Long.MAX_VALUE-floor) demand(name,n+floor)
                    }
                }
            }
            // Propagate useful batch boundaries backward. These are shortcuts
            // only. Single firings are always retained by the forward search.
            for(r in rules.sortedBy { rule -> rule.produce.keys.minOfOrNull { levels[it]?:Int.MAX_VALUE }?:Int.MAX_VALUE }) {
                for((out,amount) in r.produce) {
                    val gain=amount-(r.consume[out]?:0)
                    if(gain<=0) continue
                    for(n in demands[out].orEmpty().take(32)) {
                        val missing=n-(p.stock[out]?:0)
                        if(missing<=0) continue
                        val count=1+(missing-1)/gain
                        for((key,cost) in r.consume) {
                            val floor=p.reserves[key]?:0
                            if(count<=(Long.MAX_VALUE-floor)/cost) demand(key,count*cost+floor)
                        }
                    }
                }
            }
        }
    }

    private fun advance(p:Problem,facts:Map<String,Long>,from:Long,to:Long):Map<String,Long> {
        if(p.regeneration.isEmpty() || from==to) return facts
        val next=facts.toMutableMap()
        for((name,rule) in p.regeneration) facts[name]?.let { next[name]=rule.advance(it,from,to) }
        return next
    }

    private fun apply(p:Problem,node:Node,r:Rule,times:Long,gaps:MutableSet<Gap>):Pair<State,Action>? {
        val state=node.state
        fun blocked(cause:Cause,fact:String=r.id):Nothing? {
            if(gaps.size<256) gaps.add(Gap(cause,fact,r.id))
            return null
        }
        if(times>r.limit-(state.used[r.id]?:0)) return blocked(Cause.LIMIT)
        val start=maxOf(node.time,r.opens,state.ready[r.id]?:0)
        val end=Math.addExact(start,Math.multiplyExact(times,r.duration))
        if(start>=r.closes || end>min(p.until,r.closes)) return blocked(Cause.WINDOW)
        val stock=advance(p,state.facts,node.time,start)
        for(key in r.reads) if(key !in stock) return blocked(Cause.UNKNOWN_BALANCE,key)
        if(r.guard!=null && r.guard.value(stock).signum()==0) return blocked(Cause.REQUIREMENT)
        val next=stock.toMutableMap()
        for((key,range) in r.requireFacts) {
            val initial=stock.getValue(key)
            val delta=(r.produce[key]?:0)-(r.consume[key]?:0)
            val last=Math.addExact(initial,Math.multiplyExact(times-1,delta))
            if(!range.accepts(initial) || !range.accepts(last)) return blocked(Cause.REQUIREMENT,key)
        }
        for(key in r.writes) {
            val initial=stock.getValue(key)
            val spend=r.consume[key]?:0L
            val gain=r.produce[key]?:0L
            val delta=gain-spend
            val last=Math.addExact(initial,Math.multiplyExact(times-1,delta))
            val floor=p.reserves[key]?:0L
            if(spend>0 && min(initial,last)-spend<floor)
                return blocked(if(floor>0) Cause.RESERVE else Cause.REQUIREMENT,key)
            val output=r.assign[key]?.value(stock)?.longValueExact() ?: Math.addExact(last,delta)
            if(output<0 || (output<initial && output<floor)) return blocked(Cause.RESERVE,key)
            if(output>initial && output>(p.capacities[key]?:Long.MAX_VALUE)) return blocked(Cause.CAPACITY,key)
            next[key]=output
        }
        if(next==stock) return null
        val final=advance(p,next,start,end)
        val used=if(r.limit==Long.MAX_VALUE) state.used else state.used+(r.id to (times+(state.used[r.id]?:0L)))
        var ready=state.ready.filterValues { it>end }
        if(r.cooldown>0) ready=ready+(r.id to Math.addExact(end,r.cooldown))
        val action=Action(r.id,times,start,end,stock.filterKeys { it in r.reads },final.filterKeys { it in r.writes })
        return State(final,used,ready) to action
    }

    private fun batches(r:Rule,node:Node,relevance:Relevance,p:Problem):Set<Long> {
        if(r.cooldown!=0L || r.limit==1L || r.assign.isNotEmpty() || r.guard!=null ||
            p.regeneration.isNotEmpty()) return setOf(1L)
        val choices=linkedSetOf(1L)
        var upper=r.limit-(node.state.used[r.id]?:0L)
        for(key in r.writes) {
            val have=node.state.facts[key] ?: continue
            val delta=(r.produce[key]?:0)-(r.consume[key]?:0)
            if(delta==0L) continue
            if(delta<0) upper=min(upper,(have-(p.reserves[key]?:0)).coerceAtLeast(0)/(-delta))
            else upper=min(upper,((p.capacities[key]?:Long.MAX_VALUE)-have).coerceAtLeast(0)/delta)
            for(target in relevance.demands[key].orEmpty().take(32)) {
                if(delta>0 && have<target) choices.add(1+(target-have-1)/delta)
                if(delta<0 && have>target) choices.add(1+(have-target-1)/(-delta))
            }
        }
        val biggest=choices.maxOrNull()?:1L
        if(upper in 2 until biggest) choices.add(upper)
        return choices
    }

    fun solve(p:Problem,budget:Int=8000,admit:()->Boolean={true}):Report {
        require(budget in 1..500_000)
        val relevance=Relevance(p)
        val gaps=linkedSetOf<Gap>()
        val progress=p.goals.sumOf { it.priority.toDouble() }
        fun missing(stock:Map<String,Long>)=p.goals.sumOf { it.priority*it.range.distance(stock[it.fact]) }/progress
        val active=relevance.rules.sortedBy { it.id }
        for(g in p.goals) {
            if(g.fact !in p.stock) gaps.add(Gap(Cause.UNKNOWN_BALANCE,g.fact))
            if(!g.range.accepts(p.stock[g.fact]) && active.none { g.fact in it.writes } && g.fact !in p.regeneration)
                gaps.add(Gap(Cause.UNKNOWN_PRODUCER,g.fact))
        }
        // Prioritize newly enabled intermediate states over repeating a large
        // but now redundant batch. Saturating at demand prevents production
        // loops from monopolizing the exploration queue. Cost search stays
        // independent and can still recover a less obvious alternative.
        val supplied=active.flatMap { it.produce.keys+it.assign.keys }.toSet()
        val landmarks=relevance.demands.mapNotNull { (name,amounts) ->
            val need=amounts.maxOrNull()?:return@mapNotNull null
            val depth=relevance.levels[name]?:return@mapNotNull null
            if(need<=0 || depth==0 || name !in supplied) return@mapNotNull null
            Triple(name,need,1.0/(depth*depth.toDouble()))
        }
        fun potential(stock:Map<String,Long>)=landmarks.sumOf { (name,n,weight) ->
            weight*min(n,stock[name]?:0L)/n
        }
        val queue=PriorityQueue(compareBy<Node> { it.cost }.thenBy { it.distance }.thenBy { it.time }.thenBy { it.serial })
        val explore=PriorityQueue(compareBy<Node> { it.distance }.thenByDescending { it.potential }.thenBy { it.cost }.thenBy { it.serial })
        val seen=HashMap<State,MutableList<Node>>()
        var serial=0
        var exhausted=false
        val root=Node(State(p.stock,emptyMap(),emptyMap()),p.start,0.0,missing(p.stock),null,null,serial++,potential(p.stock))
        var best=root
        val wins=mutableListOf<Plan>()
        var ceiling=Double.POSITIVE_INFINITY
        fun offer(node:Node) {
            if(node.cost>ceiling || !node.cost.isFinite()) return
            val labels=seen.getOrPut(node.state) { mutableListOf() }
            // Without regeneration an earlier identical state can always wait.
            fun dominates(a:Node,b:Node)=a.cost<=b.cost && (a.time==b.time ||
                (p.regeneration.isEmpty() && a.time<=b.time && a.cost+(b.time-a.time)*p.waitingCostPerMs<=b.cost))
            if(labels.any { dominates(it,node) }) return
            labels.removeAll { if(dominates(node,it)) { it.expanded=true; true } else false }
            labels.add(node)
            if(node.distance<best.distance || (node.distance==best.distance && (node.potential>best.potential ||
                    node.potential==best.potential && node.cost<best.cost))) best=node
            if(node.distance==0.0) {
                ceiling=min(ceiling,node.cost)
                wins.add(node.plan())
                return
            }
            if(node.cost<ceiling) { queue.add(node); explore.add(node) }
        }
        offer(root)
        var expanded=0
        var considered=0
        while(queue.isNotEmpty()) {
            if(Thread.currentThread().isInterrupted || !admit()) throw InterruptedException()
            if(expanded>=budget || serial>budget*6 || considered>budget*64) { exhausted=true; break }
            val node=if(expanded%3==0 && explore.isNotEmpty()) explore.remove() else queue.remove()
            if(node.expanded || node.cost>=ceiling) continue
            node.expanded=true
            expanded++
            fun next(state:State,action:Action,stepCost:Double) {
                if(p.goals.any { action.finish>it.deadline && (!it.range.accepts(node.state.facts[it.fact]) ||
                        !it.range.accepts(state.facts[it.fact])) }) {
                    if(gaps.size<256) gaps.add(Gap(Cause.WINDOW,action.rule))
                    return
                }
                offer(Node(state,action.finish,node.cost+stepCost+(action.finish-node.time)*p.waitingCostPerMs,
                    missing(state.facts),node,action,serial++,potential(state.facts)))
            }
            for(r in active) {
                if(node.cost+r.penalty>ceiling) continue
                for(times in batches(r,node,relevance,p)) {
                    if(++considered>budget*64 || serial>budget*6) { exhausted=true; break }
                    try {
                        val (state,action)=apply(p,node,r,times,gaps)?:continue
                        next(state,action,r.penalty*times)
                    } catch(_:ArithmeticException) { if(gaps.size<256) gaps.add(Gap(Cause.ARITHMETIC,r.id)) }
                    catch(_:IllegalArgumentException) { if(gaps.size<256) gaps.add(Gap(Cause.ARITHMETIC,r.id)) }
                }
                if(exhausted) break
            }
            for((name,regen) in p.regeneration) {
                val have=node.state.facts[name] ?: continue
                if(have>=regen.capacity || name !in relevance.facts) continue
                for(target in (relevance.demands[name].orEmpty().take(32)+listOf(have+1,regen.capacity)).distinct()) {
                    if(target<=have || target>regen.capacity) continue
                    try {
                        val whenReady=regen.whenReady(node.time,target-have)
                        if(whenReady>p.until) continue
                        val facts=advance(p,node.state.facts,node.time,whenReady)
                        val wait=Action("",1,node.time,whenReady,mapOf(name to have),mapOf(name to facts.getValue(name)))
                        next(node.state.copy(facts=facts),wait,0.0)
                    } catch(_:ArithmeticException) { gaps.add(Gap(Cause.ARITHMETIC,name)) }
                }
            }
        }
        if(exhausted) gaps.add(Gap(Cause.BUDGET,"search"))
        if(wins.isEmpty() && gaps.isEmpty()) gaps.add(Gap(Cause.NO_PROGRESS,p.goals.first().fact))
        val plans=wins.sortedWith(compareBy<Plan> { it.cost }.thenBy { it.finish })
        val solved=plans.firstOrNull()
        return Report(solved,plans.drop(1).take(4),best.takeIf { solved==null && it!==root }?.plan(),
            if(solved!=null) emptySet() else gaps,expanded,!exhausted,relevance.facts)
    }
}
