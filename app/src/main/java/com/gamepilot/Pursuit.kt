package com.gamepilot

import org.json.JSONArray
import org.json.JSONObject

/** A pursuit selects and orders existing routes. No model or source record
 * can authorize a gesture, increase a farm allowance or turn a projection
 * into an observed balance. */
internal data class Pursuit(
    val goals:List<WorldPlanner.Goal>,
    val reserves:Map<String,Long> = emptyMap(),
    val capacities:Map<String,Long> = emptyMap(),
    val recovery:Map<String,WorldPlanner.Regeneration> = emptyMap()
) {
    init {
        require(goals.size<=64 && goals.map { it.fact }.distinct().size==goals.size)
        require(goals.all { valid(it.fact) } && reserves.all { valid(it.key) && it.value>=0 } &&
            capacities.all { valid(it.key) && it.value>=(reserves[it.key]?:0) } && recovery.keys.all(::valid))
    }
    fun document()=obj("goals" to JSONArray(goals.map { goal -> obj("fact" to goal.fact,
        "min" to goal.range.minimum,"max" to goal.range.maximum,"priority" to goal.priority,"due" to goal.deadline) }),
        "reserves" to JSONObject(reserves),"caps" to JSONObject(capacities),"recovery" to JSONArray(recovery.map { (name,r) ->
            obj("name" to name,"first" to r.first,"period" to r.period,"capacity" to r.capacity)
        }))
    fun store(account:AccountState,enable:Boolean) {
        require(goals.isNotEmpty() || !enable)
        require(GameAccessibilityService.instance?.playing!=true) { "Pause gameplay before changing the active strategy" }
        val value=document().put("enabled",enable).put("revision",java.util.UUID.randomUUID().toString())
        check(account.store.edit().putString(KEY,value.toString()).remove("pursuit.outcome").remove("pursuit.wake").remove("pursuit.plan").commit())
    }
    fun confirmed(direct:Map<String,Long>,now:Long)=goals.isNotEmpty() && goals.all {
        now<=it.deadline && it.range.accepts(direct[it.fact])
    }

    companion object {
        const val KEY="pursuit"
        fun name(text:String)=SceneFacts.normalize(text)
        fun valid(name:String)=SceneFacts.concept(name) && name==name(name) && !name.startsWith("#")
        fun key(id:String)="#done/$id"
        fun active(account:AccountState)=account.store.contains(KEY) && account.read(KEY).optBoolean("enabled") &&
            !ScheduledJobs.eventOnly(account.context,account.game)
        fun amounts(doc:JSONObject?):Map<String,Long> {
            if(doc==null) return emptyMap()
            val out=linkedMapOf<String,Long>()
            for(raw in doc.keys()) {
                val value=doc.get(raw)
                val key=name(raw)
                require(valid(key) && key !in out && (value is Long || value is Int) && doc.getLong(raw)>=0L) {
                    "Invalid or ambiguous quantity for $raw"
                }
                out[key]=doc.getLong(raw)
            }
            return out
        }
        fun read(doc:JSONObject):Pursuit=Pursuit(doc.rows("goals").map { row ->
            WorldPlanner.Goal(row.getString("fact"),WorldPlanner.Range(row.getLong("min"),row.getLong("max")),
                row.getInt("priority"),row.getLong("due"))
        },amounts(doc.optJSONObject("reserves")),amounts(doc.optJSONObject("caps")),doc.rows("recovery").associate { row ->
            row.getString("name") to WorldPlanner.Regeneration(row.getLong("first"),row.getLong("period"),row.getLong("capacity"))
        })
    }
}

internal object PursuitCompiler {
    data class Source(val key:String,val pin:String,val data:JSONObject,val version:String)
    data class Model(val problem:WorldPlanner.Problem,val origins:Map<String,String>,val allowed:Map<String,String>,
                     val warnings:List<String>,val evidence:Map<String,String>,val contexts:Map<String,String> = emptyMap()) {
        fun solve(admit:()->Boolean={true}):WorldPlanner.Report {
            val free=Runtime.getRuntime().let { it.maxMemory()-it.totalMemory()+it.freeMemory() }
            val estimate=1600+problem.stock.size*96L+problem.rules.size*48L
            val budget=(free/20/estimate).coerceIn(100,12000).toInt()
            return WorldPlanner.solve(problem,budget,admit)
        }
    }

    fun sources(book:GameBook)=book.list(Domain.ECONOMY,Authority.NORMALIZED).mapNotNull { row ->
        val data=row.getJSONObject("data")
        if(data.optString("kind") !in setOf("recipe","transformation","progression")) return@mapNotNull null
        Source(row.getString("key"),row.getString("fingerprint"),data,row.getString("version"))
    }.toList()

    private fun expression(row:JSONObject):WorldPlanner.Expression {
        val names=row.getJSONObject("bind")
        return WorldPlanner.Expression(row.getString("expression"),names.keys().asSequence().associateWith {
            Pursuit.name(names.getString(it)).also { name -> require(Pursuit.valid(name)) }
        })
    }
    fun interpret(id:String,doc:JSONObject):WorldPlanner.Rule {
        fun positive(key:String)=Pursuit.amounts(doc.optJSONObject(key)).filterValues { it>0 }
        val inputs=positive("inputs")
        val min=positive("minimum")
        val max=Pursuit.amounts(doc.optJSONObject("maximum"))
        val outputs=when(doc.optString("kind")) {
            "recipe" -> mapOf(Pursuit.name(doc.getString("output")).also { require(Pursuit.valid(it)) } to
                doc.getLong("quantity").also { require(it>0 && (doc.get("quantity") is Long || doc.get("quantity") is Int)) })
            "progression" -> emptyMap()
            else -> positive("outputs")
        }
        val formulas=doc.optJSONObject("set")?:JSONObject()
        val updates=formulas.keys().asSequence().associate { key ->
            Pursuit.name(key).also { require(Pursuit.valid(it)) } to expression(formulas.getJSONObject(key))
        }
        require(updates.size==formulas.length())
        return WorldPlanner.Rule(id,(min.keys+max.keys).associateWith {
            WorldPlanner.Range(min[it]?:0,max[it]?:Long.MAX_VALUE)
        },inputs,outputs,updates,doc.optJSONObject("guard")?.let(::expression),doc.optLong("opens",0),
            doc.optLong("closes",Long.MAX_VALUE),doc.optLong("durationMs",1000),doc.optLong("cooldownMs",0),
            doc.optLong("limit",Long.MAX_VALUE),doc.optDouble("effort",1.0),doc.optDouble("reliability",1.0))
    }

    fun compile(a:AccountState,pursuit:Pursuit,now:Long,knowledge:List<Source>,live:Map<String,Long> = emptyMap(),
                executable:Boolean=false):Model {
        require(pursuit.goals.isNotEmpty()) { "Add a target first" }
        val warnings=mutableListOf<String>()
        val stock=linkedMapOf<String,Long>()
        val evidence=linkedMapOf<String,String>()
        val reserves=pursuit.reserves.toMutableMap()
        val capacities=pursuit.capacities.toMutableMap()
        fun merge(values:Map<String,Long>,source:String) {
            for((name,n) in values) if(Pursuit.valid(name)) { stock[name]=n; evidence[name]=source }
        }
        val personal=a.read("account").optJSONObject("data")
        val inventory=personal?.optJSONObject("inventory")
        if(inventory!=null) {
            val candidates=inventory.keys().asSequence().filter { Pursuit.valid(Pursuit.name(it)) }.groupBy(Pursuit::name)
            for((key,options) in candidates) {
                val values=options.map { inventory.getLong(it) }.distinct()
                if(values.size!=1 || values.first()<0) warnings.add("Conflicting account data for $key")
                else merge(mapOf(key to values.first()),"Inventory")
            }
        }
        val roster=personal?.optJSONObject("characters")
        roster?.keys()?.forEach { key ->
            val entity=roster.getJSONObject(key)
            for(field in entity.keys()) {
                val value=entity.get(field)
                if(value is Int || value is Long) {
                    val fact=Pursuit.name(entity.optString("name",key)+" "+field)
                    if(entity.getLong(field)>=0) merge(mapOf(fact to entity.getLong(field)),"Personal roster")
                }
            }
        }
        val observations=a.read(WorldEvidence.OBSERVATIONS)
        for(fact in observations.keys()) {
            val row=observations.getJSONObject(fact)
            if(row.optBoolean("conflict")) {
                stock.remove(fact); evidence.remove(fact)
                warnings.add("Conflicting readings for $fact")
            } else if(now-row.getLong("at") in 0..86400000L)
                merge(mapOf(fact to row.getLong("n")),if(row.optBoolean("direct")) "Repeated observation" else "Spatial match")
        }
        merge(live,"Current screen")
        val rules=mutableListOf<WorldPlanner.Rule>()
        val origins=linkedMapOf<String,String>()
        val allowed=linkedMapOf<String,String>()
        val operations=a.entries("operation.").associateBy { it.getString("id") }
        val projections=knowledge.associateBy { it.pin }
        val contexts=linkedMapOf<String,String>()
        val forecasts=Practice(a).use { it.active() }.groupBy { it.route }
        for((id,op) in operations) stock[Pursuit.key(id)]=if(a.resolved(op,now)) 1 else 0
        for((id,op) in operations) {
            if(!a.available(op,now)) continue
            val dependencies=op.words("depends").associate { Pursuit.key(it) to WorldPlanner.Range(1) }
            val marker=Pursuit.key(id)
            val earned=mapOf(marker to 1L)
            val type=op.getString("mode")
            val local=a.read("prediction.$id")
            val pinned=local.optString("pin")==digest(op.toString())
            val bound=if(pinned) projections[local.optString("source")] else null
            val manual=if(pinned) local.optJSONObject("definition") else null
            val cited=op.optJSONObject("dynamics")
            val truth=bound?.data ?:manual ?:cited
            val rule=when {
                type=="FARM" -> {
                    val farm=FarmLedger(a,op,now)
                    val policy=farm.policy
                    val usage=farm.usage
                    val name=Pursuit.name(op.getString("item"))
                    if(!Pursuit.valid(name) || name=="stamina") continue
                    val remaining=minOf((policy.attempts?:Long.MAX_VALUE)-usage.attempts,
                        ((policy.budget?:Long.MAX_VALUE)-usage.committed)/policy.stamina)
                    if(remaining<=0) continue
                    val sample=farm.sample
                    val projection=op.getLong("yield")
                    val estimate=if(sample.runs>=3) kotlin.math.floor((sample.mean*sample.runs+projection)/(sample.runs+1)).toLong()
                        .coerceIn(1,projection) else projection
                    val reliability=(sample.drops+1.0)/(sample.runs+1.0)
                    val target=op.getLong("target")
                    reserves["stamina"]=maxOf(reserves["stamina"]?:0L,policy.reserve)
                    policy.capacity?.let { capacities[name]=minOf(it,capacities[name]?:Long.MAX_VALUE) }
                    val gains=Pursuit.amounts(op.optJSONObject("coProducts")).filterValues { it>0 }+(name to estimate)
                    origins[id]="Farm projection · "+sample.runs+" verified runs"
                    WorldPlanner.Rule(id,dependencies+(name to WorldPlanner.Range(0,target-1)),
                        mapOf("stamina" to policy.stamina),gains,limit=remaining,
                        effort=policy.stamina.toDouble(),reliability=reliability,duration=op.optLong("durationMs",1000))
                }
                truth!=null -> {
                    val opRule=interpret(id,truth)
                    origins[id]=bound?.let { it.key+" · "+it.version }?:"Approved route forecast"
                    opRule.copy(requireFacts=opRule.requireFacts+dependencies,produce=opRule.produce+earned,limit=1)
                }
                else -> {
                    val learned=WorldEvidence.learned(a,op)
                    val applicable=forecasts[digest(op.toString())].orEmpty().filter {
                        it.projected(stock)?.let { n -> n>stock.getValue(it.metric) }==true
                    }
                    val scene=applicable.map { it.scene }.distinct().singleOrNull()
                    val effects=applicable.filter { it.scene==scene }
                    val changes=effects.associate { it.metric to it.expression() }
                    val ranges=effects.flatMap { it.limits.entries }.groupBy({it.key},{it.value}).mapValues { (_,bounds) ->
                        WorldPlanner.Range(bounds.maxOf { it.minimum },bounds.minOf { it.maximum })
                    }
                    val outputs=(learned.associate { it.fact to it.value }-changes.keys)+earned
                    origins[id]=when {
                        scene!=null -> {
                            contexts[id]=scene
                            "Fitted pre-action measurements · "+effects.minOf { it.report.getInt("test") }+" reserved observations"
                        }
                        learned.isEmpty() -> "Verified outcome required"
                        else -> "Action versus idle observations"
                    }
                    WorldPlanner.Rule(id,dependencies+ranges,produce=outputs,assign=changes,limit=1,
                        reliability=if(effects.isNotEmpty()) .8 else if(learned.isEmpty()) 1.0 else .7)
                }
            }
            val event=if(type=="EVENTS") a.event(op.getString("event")) else null
            val close=minOf(rule.closes,event?.optLong("end")?:Long.MAX_VALUE)
            if(close<=rule.opens) continue
            rules.add(rule.copy(closes=close))
            allowed[id]=digest(op.toString())
        }
        if(!executable) {
            for(source in knowledge) {
                if(source.data.optString("kind")=="progression") continue
                val id="#model/"+source.key
                val rule=runCatching { interpret(id,source.data) }.getOrNull()
                if(rule==null) { warnings.add("Incomplete mechanics for "+source.key); continue }
                origins[id]="Codex projection only · "+source.version
                rules.add(rule)
            }
        }
        val p=WorldPlanner.Problem(stock,pursuit.goals,rules,reserves,capacities,pursuit.recovery,
            start=now,waitingCostPerMs=.00001)
        return Model(p,origins,allowed,warnings,evidence,contexts)
    }
}
