package com.gamepilot

import java.math.BigDecimal
import java.util.ArrayDeque

/** Validated dependency graph. A graph may be shared across trials, but each
 * state owns its values. Failed recomputation never changes a prior state. */
internal class RuleGraph(inputs: Set<String>, definitions: Map<String,String>) {
    val inputs=inputs.toSet()
    val rules:Map<String,NumericRule>
    val keys=this.inputs+definitions.keys
    private val readers:Map<String,List<String>>
    private val order:Map<String,Int>

    init {
        require(keys.size in 1..2048 && keys.all(NumericRule::validName)) { "Invalid variable set" }
        require(keys.size==inputs.size+definitions.size) { "A variable cannot be both an input and a formula" }
        val compiled=definitions.mapValues { NumericRule.compile(it.value) }
        val dependents=mutableMapOf<String,MutableList<String>>()
        val wait=mutableMapOf<String,Int>()
        val available=ArrayDeque<String>()
        for ((key,rule) in compiled) {
            requireKnown(rule,key)
            rule.references.forEach { dep -> dependents.getOrPut(dep) { mutableListOf() }.add(key) }
            val pending=rule.references.count { it in compiled }
            wait[key]=pending
            if (pending==0) available.add(key)
        }
        val sorted=linkedMapOf<String,NumericRule>()
        while(available.isNotEmpty()) {
            val name=available.removeFirst()
            sorted[name]=compiled.getValue(name)
            for(child in dependents[name].orEmpty()) {
                val n=wait.getValue(child)-1
                wait[child]=n
                if(n==0) available.add(child)
            }
        }
        require(sorted.size==compiled.size) { "Cyclic dependency involving "+(compiled.keys-sorted.keys).take(6).joinToString() }
        rules=sorted
        order=rules.keys.withIndex().associate { it.value to it.index }
        readers=dependents
    }

    fun requireKnown(rule:NumericRule,field:String) {
        val missing=rule.references-keys
        require(missing.isEmpty()) { "Unknown variables in $field · "+missing.joinToString() }
    }

    fun dependencies(name:String): List<String> {
        require(name in keys)
        val pending=ArrayDeque<String>()
        val seen=linkedSetOf<String>()
        pending.add(name)
        while(pending.isNotEmpty()) {
            val next=pending.removeFirst()
            if(seen.add(next)) rules[next]?.references?.forEach { pending.add(it) }
        }
        return seen.toList().drop(1)
    }

    inner class State internal constructor(initial:Map<String,BigDecimal>) {
        private val data=linkedMapOf<String,BigDecimal>()
        val values:Map<String,BigDecimal> = java.util.Collections.unmodifiableMap(data)
        init {
            require(initial.keys==inputs) { "The initial state must provide exactly the declared inputs" }
            for ((key,value) in initial) data[key]=NumericRule.checked(value)
            for ((key,rule) in rules) data[key]=rule.evaluate(data)
        }

        /** Each affected formula executes at most once in topological order.
         * Rollback is proportional to the changed part of the graph. */
        fun update(changes:Map<String,BigDecimal>):List<String> {
            require(inputs.containsAll(changes.keys)) { "Only input variables can be assigned" }
            val before=mutableMapOf<String,BigDecimal>()
            val recalculated=mutableListOf<String>()
            val pending=java.util.TreeSet(compareBy<String> { order.getValue(it) })
            fun assign(key:String,value:BigDecimal) {
                val current=data.getValue(key)
                if(current.compareTo(value)==0) return
                before[key]=current
                data[key]=value
                pending.addAll(readers[key].orEmpty())
            }
            try {
                for((key,value) in changes) assign(key,NumericRule.checked(value))
                while(pending.isNotEmpty()) {
                    if(Thread.currentThread().isInterrupted) throw InterruptedException()
                    val key=pending.pollFirst()!!
                    recalculated.add(key)
                    assign(key,rules.getValue(key).evaluate(data))
                }
            } catch (e:Exception) {
                data.putAll(before)
                throw e
            }
            return recalculated
        }
    }

    fun start(initial:Map<String,BigDecimal>)=State(initial)
}
