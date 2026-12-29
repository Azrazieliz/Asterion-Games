package com.gamepilot

import java.math.BigInteger
import org.json.JSONArray
import org.json.JSONObject

internal object ComparativeResearch {
    private val metrics=setOf("damage","taken","healing","absorbed","activations","hp")
    private fun measure(result:JSONObject,metric:String,side:String):Long {
        require(metric in metrics)
        val members=result.rows("state").filter { it.getString("side")==side }
        require(members.isNotEmpty())
        return members.fold(0L) { total,row -> Math.addExact(total,if(metric=="hp") row.getLong(metric)
            else row.getJSONObject("metrics").optLong(metric)) }
    }

    // One candidate slot can represent a complete team. Paired seeds keep trials comparable.
    fun compare(book:GameBook,key:String,admit:()->Boolean):JSONObject {
        val record=requireNotNull(book.read(Domain.SCENARIO,Authority.NORMALIZED,key))
        val version=record.getString("version")
        val plan=record.getJSONObject("data")
        if(plan.has("encounterPin")) require(book.read(Domain.ENCOUNTER,Authority.NORMALIZED,
            plan.getString("encounter"))?.getString("fingerprint")==plan.getString("encounterPin")) {
            "Encounter revised. Recompose this study."
        }
        val metricsUsed=plan.rows("metrics")
        metricsUsed.forEach { it.getBoolean("maximize") }
        require(metricsUsed.isNotEmpty() && metricsUsed.all { it.getString("name") in metrics })
        val seeds=plan.getJSONArray("seeds")
        require(seeds.length()>0 && (0 until seeds.length()).map { seeds.getLong(it) }.distinct().size==seeds.length())
        val candidates=plan.rows("candidates")
        require(candidates.distinctBy { it.getString("id") }.size==candidates.size)
        val scores=linkedMapOf<String,List<Double>>()
        val excluded=JSONObject()
        val evidence=JSONObject()
        val totals=linkedMapOf<String,List<BigInteger>>()
        val errors=JSONObject()
        val evaluated=JSONArray()
        fun evaluate(candidate: JSONObject): List<BigInteger>? {
            if(!admit() || Thread.currentThread().isInterrupted) throw InterruptedException("Study deferred")
            evaluated.put(candidate)
            val name=candidate.getString("id")
            val resolved=runCatching {
                val pins=JSONArray()
                val combat=JSONObject(plan.getJSONObject("battle").toString())
                val roster=combat.getJSONArray("units")
                for(slot in candidate.rows("slots")) {
                    val character=book.read(Domain.CHARACTER,Authority.NORMALIZED,slot.getString("character"))
                        ?: error("No normalized kit")
                    require(character.getString("version")==version) { "Patch mismatch" }
                    val kit=character.getJSONObject("data")
                    require(kit.optBoolean("released") && kit.optBoolean("complete") && kit.rows("skills").isNotEmpty()
                        && kit.words("unresolved").isEmpty()) { "Release or kit unresolved" }
                    val unit=JSONObject(kit.toString())
                    for(k in listOf("id","side","x","y")) unit.put(k,slot.get(k))
                    require(unit.getString("side")==plan.getString("side"))
                    for(turn in combat.rows("timeline").filter { it.optString("actor")==unit.getString("id") }) {
                        if(turn.optBoolean("useKitOrder")) turn.put("priority",JSONArray(unit.rows("skills")
                            .filter { it.optString("trigger","MANUAL")=="MANUAL" }.map { it.getString("id") }))
                    }
                    roster.put(unit)
                    pins.put(character.getString("fingerprint"))
                }
                require(pins.length()>0)
                require(combat.rows("timeline").any { turn -> candidate.rows("slots").any { it.getString("id")==turn.getString("actor") } }) {
                    "No candidate action window"
                }
                val runKey=digest(record.getString("fingerprint")+pins.toString()+name+"battle-v2")
                val checkpoint=book.read(Domain.EXPERIMENT,Authority.SIMULATION,runKey)?.getJSONObject("data") ?: JSONObject()
                val samples=checkpoint.optJSONArray("samples") ?: JSONArray()
                require(samples.length() <= seeds.length())
                var saved=samples.length()
                fun save() {
                    if(saved==samples.length()) return
                    book.publish(Domain.EXPERIMENT,Authority.SIMULATION,runKey,version,key,checkpoint)
                    saved=samples.length()
                }
                while(samples.length()<seeds.length()) {
                    if(!admit() || Thread.currentThread().isInterrupted) {
                        save()
                        throw InterruptedException("Retained at trial ${samples.length()}")
                    }
                    val seed=seeds.getLong(samples.length())
                    val output=BattleLab(book,combat,seed).run()
                    samples.put(JSONArray(metricsUsed.map { measure(output,it.getString("name"),plan.getString("side")) }))
                    checkpoint.put("samples",samples).put("last",output).put("seed",seed).put("pins",pins)
                    if(samples.length()==1 || samples.length()-saved>=32) save()
                }
                save()
                val stats=metricsUsed.indices.map { index ->
                    TrialSummary.of(samples.length()) { samples.getJSONArray(it).getLong(index) }
                }
                scores[name]=stats.map { it.mean }
                errors.put(name,JSONArray(stats.map { it.standardError ?: JSONObject.NULL }))
                evidence.put(name,runKey)
                stats.mapIndexed { i,stat -> if(metricsUsed[i].getBoolean("maximize")) stat.total else -stat.total }
            }
            resolved.onSuccess { totals[name]=it }.onFailure {
                if(it is InterruptedException || it is Error) throw it
                excluded.put(name,it.message?:it.javaClass.simpleName)
            }
            return resolved.getOrNull()
        }
        var space=candidates.size.toBigInteger()
        val design=plan.optJSONObject("search")
        if(design!=null) {
            require(candidates.isEmpty()) { "Ambiguous roster design" }
            val party=design.rows("positions")
            val budget=design.getInt("budget")
            val engine=LineupSearch(design.words("members"),party.size,budget,design.getLong("seed"))
            space=engine.space
            ScenarioDesign.checkResources(party,space.min(budget.toBigInteger()).toInt(),seeds.length(),metricsUsed.size)
            engine.run { team ->
                val slots=JSONArray(party.mapIndexed { i,position ->
                    JSONObject(position.toString()).put("character",team[i])
                })
                val id=team.joinToString(" + ") { it.replace("%","%25").replace("+","%2B") }
                evaluate(obj("id" to id,"slots" to slots))
            }
        } else {
            require(candidates.isNotEmpty())
            candidates.forEach { evaluate(it) }
        }
        val fronts=JSONArray()
        for(leaders in LineupSearch.fronts(totals)) {
            val label=listOf("EX","SSS","SS","S","A","B","C","D").getOrNull(fronts.length())?:"Front ${fronts.length()+1}"
            fronts.put(obj("tier" to label,"members" to JSONArray(leaders)))
        }
        val result=obj("scenario" to key,"context" to plan.getString("context"),"metrics" to JSONArray(metricsUsed),
            "evaluated" to evaluated,"space" to space.toString(),"standardErrors" to errors,
            "exhaustive" to (space==evaluated.length().toBigInteger()),"adaptive" to (design!=null),
            "means" to JSONObject(scores),"simulatedFronts" to (if(scores.size>1) fronts else JSONArray()),
            "excluded" to excluded,"evidence" to evidence,"trials" to seeds.length(),"scenarioPin" to record.getString("fingerprint"))
        book.publish(Domain.SCENARIO,Authority.SIMULATION,key,version,"Paired scenario trials",result)
        return result
    }
}
