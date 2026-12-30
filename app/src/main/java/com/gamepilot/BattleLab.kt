package com.gamepilot

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.random.Random

internal enum class EffectKind { DAMAGE, HEAL, SHIELD, STAT, RESOURCE, ACTION, MOVE, DISPEL, IMMUNE }
internal enum class Stacking { ADD, MULTIPLY, REPLACE, REFRESH, STRONGEST }
internal enum class Target { SELF, ALLY, ENEMY, TEAM, OPPONENTS, AREA }
internal data class Modifier(val id:String,val stat:String,val amount:Long,
    val stacking:Stacking,val until:Int,val source:String,val divisor:Long)
internal class Combatant(val spec:JSONObject) {
    val id=spec.getString("id")
    val side=spec.getString("side")
    val base=spec.getJSONObject("stats")
    var hp=base.getLong("hp")
    var x=spec.optInt("x")
    var y=spec.optInt("y")
    val effects=mutableListOf<Modifier>()
    val cooldown=mutableMapOf<String,Int>()
    val skills=spec.rows("skills")+spec.rows("equipment").flatMap { it.rows("skills") }
    val pool=mutableMapOf<String,Long>()
    val metrics=mutableMapOf<String,Long>()
    init {
        require(hp>0 && skills.map { it.getString("id") }.distinct().size==skills.size)
        spec.optJSONObject("resources")?.let { values ->
            values.keys().forEach { pool[it]=values.getLong(it) }
        }
        for(item in spec.rows("equipment")+spec.rows("progression")) {
            item.optJSONObject("stats")?.let { values ->
                values.keys().forEach { base.put(it,Math.addExact(base.optLong(it),values.getLong(it))) }
            }
        }
        hp=base.getLong("hp")
    }
    fun stat(name:String):Long {
        if(name=="currentHp") return hp
        if(name.startsWith("pool_")) return pool.getValue(name.removePrefix("pool_"))
        return effects.filter { it.stat==name }.fold(base.getLong(name)) { v,m ->
            when(m.stacking) {
                Stacking.MULTIPLY -> Math.multiplyExact(v,m.amount)/m.divisor
                else -> Math.addExact(v,m.amount)
            }
        }
    }
    fun metric(name:String,n:Long) { metrics[name]=Math.addExact(metrics[name]?:0L,n) }
    fun apply(m:Modifier) {
        val existing=effects.filter { it.stat==m.stat && it.id==m.id }
        when(m.stacking) {
            Stacking.REFRESH -> if(existing.isNotEmpty()) {
                effects.replaceAll { if(it in existing) it.copy(until=m.until) else it }
                return
            }
            Stacking.STRONGEST -> if(existing.any { abs(it.amount)>=abs(m.amount) }) return
            else -> Unit
        }
        if(m.stacking !in setOf(Stacking.ADD,Stacking.MULTIPLY)) effects.removeAll(existing.toSet())
        effects.add(m)
    }
}

/** Turn order, formulas, activation windows and metric all come from one versioned scenario. */
internal class BattleLab(private val book:GameBook, private val scenario:JSONObject, seed:Long) {
    private val random=Random(seed)
    private val decimalRules=mutableMapOf<String,NumericRule>()
    private val units=scenario.rows("units").map { Combatant(JSONObject(it.toString())) }
    private var turn=0
    private val log=JSONArray()
    private val active=mutableSetOf<Pair<String,String>>()
    private fun distance(a:Combatant,b:Combatant)=abs(a.x-b.x)+abs(a.y-b.y)
    private fun amount(rule:JSONObject,a:Combatant,b:Combatant):Long {
        require(listOf("constant","formula","decimalFormula").count(rule::has)==1) {
            "Specify exactly one constant or calculation"
        }
        if(rule.has("constant")) return rule.getLong("constant")
        val variables=rule.getJSONObject("variables")
        val input=variables.keys().asSequence().associateWith { key ->
            val ref=variables.getString(key)
            when(ref.substringBefore('.')) {
                "actor" -> a.stat(ref.substringAfter('.'))
                "target" -> b.stat(ref.substringAfter('.'))
                "team" -> units.count { it.side==a.side && it.hp>0 }.toLong()
                "distance" -> distance(a,b).toLong()
                "turn" -> turn.toLong()
                "rules" -> scenario.getJSONObject("constants").getLong(ref.substringAfter('.'))
                else -> error("Unresolved operand $ref")
            }
        }
        if(rule.has("decimalFormula")) {
            val text=rule.getString("decimalFormula")
            val compiled=decimalRules.getOrPut(text) { NumericRule.compile(text) }
            require(input.keys.containsAll(compiled.references)) { "Unbound combat operand" }
            val result=compiled.evaluate(input.mapValues { it.value.toBigDecimal() })
            return result.longValueExact() // Fractional outcomes need explicit floor, ceil or round.
        }
        return book.calculate(rule.getString("formula"),input)
    }
    private fun eligible(rule:JSONObject,a:Combatant,b:Combatant):Boolean =
        rule.rows("when").all { c ->
            val n=amount(c,a,b)
            n in c.optLong("min",Long.MIN_VALUE)..c.optLong("max",Long.MAX_VALUE)
        } && rule.words("requires").all { tag -> units.any { it.hp>0 && it.side==a.side && tag in it.spec.words("tags") } } &&
            rule.words("blockedBy").none { tag -> a.effects.any { it.id==tag } }

    private fun targets(a:Combatant,b:Combatant,e:JSONObject):List<Combatant> {
        val side=a.side
        val candidates=when(Target.valueOf(e.getString("target"))) {
            Target.SELF -> listOf(a)
            Target.ALLY -> listOf(b).filter { it.side==side }
            Target.ENEMY -> listOf(b).filter { it.side!=side }
            Target.TEAM -> units.filter { it.side==side }
            Target.OPPONENTS -> units.filter { it.side!=side }
            Target.AREA -> units.filter { distance(b,it)<=e.getInt("radius") &&
                (e.getBoolean("friendlyFire") || it.side!=side) }
        }
        return candidates.filter { it.hp>0 && distance(a,it)<=e.optInt("range",Int.MAX_VALUE) && eligible(e,a,it) }
    }
    private fun trigger(tag:String,owner:Combatant,other:Combatant) {
        owner.skills.filter { it.optString("trigger")==tag }.sortedBy { it.optInt("order") }
            .forEach { activate(owner,other,it) }
    }
    private fun resolve(a:Combatant,b:Combatant,e:JSONObject) {
        val kind=EffectKind.valueOf(e.getString("kind"))
        val tag=e.getString("id")
        if(b.effects.any { it.stat=="immune:$tag" || it.stat=="immune:$kind" }) return
        val chance=e.optInt("chanceBps",10000)
        require(chance in 0..10000)
        if(random.nextInt(10000)>=chance) return
        val n=amount(e,a,b)
        fun modifier(stat:String)=Modifier(tag,stat,n,Stacking.valueOf(e.getString("stack")),
            Math.addExact(turn,e.getInt("duration").also { require(it>0) }),a.id,e.optLong("divisor",1))
        when(kind) {
            EffectKind.DAMAGE -> {
                require(n>=0)
                var left=n
                for(shield in b.effects.filter { it.stat=="shield" }) {
                    val used=minOf(shield.amount,left)
                    left-=used
                    b.effects[b.effects.indexOf(shield)]=shield.copy(amount=shield.amount-used)
                    b.metric("absorbed",used)
                }
                b.effects.removeAll { it.stat=="shield" && it.amount==0L }
                val dealt=minOf(left,b.hp)
                b.hp-=dealt
                a.metric("damage",dealt)
                b.metric("taken",dealt)
                if(dealt>0) {
                    trigger("HIT",a,b)
                    trigger("DAMAGED",b,a)
                    if(b.hp==0L) trigger("KILL",a,b)
                }
            }
            EffectKind.HEAL -> {
                require(n>=0)
                val restored=minOf(n,(b.stat("hp")-b.hp).coerceAtLeast(0))
                b.hp+=restored
                a.metric("healing",restored)
            }
            EffectKind.SHIELD -> { require(n>=0); b.apply(modifier("shield")) }
            EffectKind.STAT -> b.apply(modifier(e.getString("stat")))
            EffectKind.IMMUNE -> b.apply(modifier("immune:"+e.getString("against")))
            EffectKind.DISPEL -> b.effects.removeAll { it.id==e.getString("remove") }
            EffectKind.ACTION,EffectKind.RESOURCE -> {
                val key=if(kind==EffectKind.ACTION) "actions" else e.getString("resource")
                val v=Math.addExact(b.pool[key]?:0L,n)
                require(v>=0)
                b.pool[key]=v
            }
            EffectKind.MOVE -> {
                b.x=Math.addExact(b.x,Math.multiplyExact(e.getInt("dx"),Math.toIntExact(n)))
                b.y=Math.addExact(b.y,Math.multiplyExact(e.getInt("dy"),Math.toIntExact(n)))
            }
        }
        log.put(obj("turn" to turn,"actor" to a.id,"target" to b.id,"effect" to tag,"amount" to n,"hp" to b.hp))
    }
    private fun activate(a:Combatant,b:Combatant,skill:JSONObject):Boolean {
        val id=skill.getString("id")
        val key=a.id to id
        if(a.hp<=0 || turn<(a.cooldown[id]?:0) || !eligible(skill,a,b) || key in active) return false
        val costs=skill.optJSONObject("cost") ?: JSONObject()
        if(costs.keys().asSequence().any { costs.getLong(it)<0 || (a.pool[it]?:0L)<costs.getLong(it) }) return false
        val steps=skill.rows("effects").sortedBy { it.optInt("order") }
        require(steps.isNotEmpty())
        if(steps.none { targets(a,b,it).isNotEmpty() }) return false
        active.add(key)
        try {
            costs.keys().forEach { a.pool[it]=(a.pool[it]?:0L)-costs.getLong(it) }
            a.cooldown[id]=Math.addExact(turn,skill.getInt("cooldown").also { require(it>=0) })
            steps.forEach { effect -> targets(a,b,effect).forEach { resolve(a,it,effect) } }
            a.metric("activations",1)
            return true
        } finally { active.remove(key) }
    }
    fun run():JSONObject {
        require(units.isNotEmpty() && units.distinctBy { it.id }.size==units.size)
        for(step in scenario.rows("timeline").also { require(it.isNotEmpty()) }) {
            check(!Thread.currentThread().isInterrupted)
            val next=step.getInt("turn")
            require(next>=turn)
            turn=next
            units.forEach { unit -> unit.effects.removeAll { it.until<=turn } }
            val a=units.single { it.id==step.getString("actor") }
            if(a.hp<=0) continue
            val b=units.single { it.id==step.getString("target") }
            step.optJSONObject("income")?.let { income ->
                income.keys().forEach { a.pool[it]=Math.addExact(a.pool[it]?:0L,income.getLong(it)) }
            }
            trigger("START",a,b)
            val order=step.words("priority")
            val used=order.firstOrNull { name ->
                activate(a,b,a.skills.single { it.getString("id")==name && it.optString("trigger","MANUAL")=="MANUAL" })
            }
            log.put(obj("turn" to turn,"actor" to a.id,"action" to (used?:"pass")))
            trigger("END",a,b)
        }
        return obj("trace" to log,"state" to JSONArray(units.map { u ->
            obj("id" to u.id,"side" to u.side,"hp" to u.hp,"x" to u.x,"y" to u.y,
                "resources" to JSONObject(u.pool),"metrics" to JSONObject(u.metrics))
        }))
    }
}
