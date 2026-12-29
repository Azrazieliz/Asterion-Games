package com.gamepilot

import org.json.JSONArray
import org.json.JSONObject

/** Factorial contrasts stay inside one scenario and reuse the exact paired simulation evidence. */
internal object TeamEffects {
    private data class Lineup(val slots:Map<String,String>,val key:String)
    fun study(book:GameBook,report:JSONObject,admit:()->Boolean):JSONObject {
        val key=report.getString("scenario")
        val plan=requireNotNull(book.read(Domain.SCENARIO,Authority.NORMALIZED,key))
        require(report.getString("scenarioPin")==plan.getString("fingerprint")) { "Scenario changed" }
        val evidence=report.getJSONObject("evidence")
        val metrics=report.rows("metrics")
        val evaluated=if(report.has("evaluated")) report.rows("evaluated") else plan.getJSONObject("data").rows("candidates")
        val lineups=evaluated.mapNotNull { candidate ->
            val id=candidate.getString("id")
            if(!evidence.has(id)) return@mapNotNull null
            val slots=candidate.rows("slots").associate { slot ->
                val position=listOf("id","side","x","y").joinToString("|") { slot.get(it).toString() }
                position to slot.getString("character")
            }
            Lineup(slots,id)
        }
        require(lineups.map { it.slots }.distinct().size==lineups.size) { "Ambiguous duplicate lineups" }
        val index=lineups.associateBy { it.slots }
        val cache=mutableMapOf<String,JSONArray>()
        fun data(team:Lineup):JSONArray=cache.getOrPut(team.key) {
            val row=book.read(Domain.EXPERIMENT,Authority.SIMULATION,evidence.getString(team.key))!!.getJSONObject("data")
            row.getJSONArray("samples")
        }
        val substitutions=JSONArray()
        val interactions=JSONArray()
        for(base in lineups) {
            if(!admit()) throw InterruptedException("Team analysis deferred")
            val singles=lineups.filter { variant ->
                variant.slots.keys==base.slots.keys && variant.slots.count { (position,id) -> base.slots[position]!=id }==1
            }
            for(one in singles) {
                val slot=one.slots.keys.single { one.slots[it]!=base.slots[it] }
                if(one.slots.getValue(slot)<=base.slots.getValue(slot)) continue
                val comparison=ScenarioDesign.paired(book,report,one.key,base.key)
                substitutions.put(comparison.put("slot",slot))
                for(two in singles) {
                    val other=two.slots.keys.single { two.slots[it]!=base.slots[it] }
                    if(other<=slot || two.slots.getValue(other)<=base.slots.getValue(other)) continue
                    val both=index[one.slots+(other to two.slots.getValue(other))]?:continue
                    val effects=metrics.mapIndexed { metric,info ->
                        val values=(0 until report.getInt("trials")).map { trial ->
                            fun outcome(team:Lineup)=data(team).getJSONArray(trial).getDouble(metric)
                            outcome(both)-outcome(one)-outcome(two)+outcome(base)
                        }
                        val mean=values.average()
                        obj("metric" to info.getString("name"),"interaction" to mean,
                            "beneficialTrials" to values.count { if(info.getBoolean("maximize")) it>0 else it<0 },
                            "trials" to values.size)
                    }
                    interactions.put(obj("baseline" to base.key,"first" to one.key,"second" to two.key,
                        "combined" to both.key,"effects" to JSONArray(effects)))
                }
            }
        }
        val output=obj("scenario" to key,"matchedChanges" to substitutions,
            "pairedInteractions" to interactions,"evidence" to evidence,
            "scope" to "Simulated contrasts at fixed positions, roster background and seeds")
        book.publish(Domain.TEAM,Authority.SIMULATION,key,plan.getString("version"),report.getString("scenarioPin"),output)
        return output
    }
}
