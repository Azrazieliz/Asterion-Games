package com.gamepilot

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
        val metricsUsed=plan.rows("metrics")
        require(metricsUsed.isNotEmpty() && metricsUsed.all { it.getString("name") in metrics })
        val seeds=plan.getJSONArray("seeds")
        require(seeds.length()>0)
        val candidates=plan.rows("candidates")
        require(candidates.distinctBy { it.getString("id") }.size==candidates.size)
        val scores=linkedMapOf<String,List<Double>>()
        val excluded=JSONObject()
        val evidence=JSONObject()
        for(candidate in candidates) {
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
                    roster.put(unit)
                    pins.put(character.getString("fingerprint"))
                }
                require(pins.length()>0)
                val runKey=digest(record.getString("fingerprint")+pins.toString()+name+"battle-v1")
                val checkpoint=book.read(Domain.EXPERIMENT,Authority.SIMULATION,runKey)?.getJSONObject("data") ?: JSONObject()
                val samples=checkpoint.optJSONArray("samples") ?: JSONArray()
                while(samples.length()<seeds.length()) {
                    if(!admit()) throw InterruptedException("Retained at trial ${samples.length()}")
                    val seed=seeds.getLong(samples.length())
                    val output=BattleLab(book,combat,seed).run()
                    samples.put(JSONArray(metricsUsed.map { measure(output,it.getString("name"),plan.getString("side")) }))
                    checkpoint.put("samples",samples).put("last",output).put("seed",seed).put("pins",pins)
                    book.publish(Domain.EXPERIMENT,Authority.SIMULATION,runKey,version,key,checkpoint)
                }
                evidence.put(name,runKey)
                metricsUsed.indices.map { index ->
                    (0 until samples.length()).map { samples.getJSONArray(it).getDouble(index) }.average()
                }
            }
            resolved.onSuccess { scores[name]=it }.onFailure {
                if(it is InterruptedException || it is Error) throw it
                excluded.put(name,it.message?:it.javaClass.simpleName)
            }
        }
        // Pareto fronts have no weights. Incomparable tradeoffs remain in the same front.
        fun dominates(a:List<Double>,b:List<Double>):Boolean {
            val signs=a.indices.map { i ->
                a[i].compareTo(b[i]) * if(metricsUsed[i].getBoolean("maximize")) 1 else -1
            }
            return signs.all { it>=0 } && signs.any { it>0 }
        }
        val remaining=scores.keys.toMutableSet()
        val fronts=JSONArray()
        while(remaining.isNotEmpty()) {
            val leaders=remaining.filter { id -> remaining.none { other -> dominates(scores.getValue(other),scores.getValue(id)) } }
            val label=listOf("EX","SSS","SS","S","A","B","C","D").getOrNull(fronts.length())?:"Front ${fronts.length()+1}"
            fronts.put(obj("tier" to label,"members" to JSONArray(leaders)))
            remaining.removeAll(leaders.toSet())
        }
        val result=obj("scenario" to key,"context" to plan.getString("context"),"metrics" to JSONArray(metricsUsed),
            "means" to JSONObject(scores),"simulatedFronts" to (if(scores.size>1) fronts else JSONArray()),
            "excluded" to excluded,"evidence" to evidence,"trials" to seeds.length(),"scenarioPin" to record.getString("fingerprint"))
        book.publish(Domain.SCENARIO,Authority.SIMULATION,key,version,"Paired scenario trials",result)
        return result
    }
}
