package com.gamepilot

import com.asterion.control.NativeControlKernel
import org.json.JSONArray
import org.json.JSONObject

internal object StrategicPlanner {
    private fun screen(label:String)=obj("predicate" to "visible","arguments" to JSONArray().put(GameKnowledge.normalize(label)))
    private fun task(op:JSONObject,initial:String):JSONObject {
        val pin=digest(op.toString())
        val operators=op.rows("steps").mapIndexed { index,step ->
            val start=screen(step.getString("screen"))
            val finish=screen(step.getString("after"))
            obj("id" to "route$index","action" to obj("index" to index),
                "preconditions" to JSONArray().put(start),"add" to JSONArray().put(finish),
                "delete" to JSONArray().put(start),"sources" to JSONArray().put(pin))
        }
        return obj("initial" to JSONArray().put(screen(initial)),
            "goal" to JSONArray().put(screen(op.getString("proof"))),"operators" to JSONArray(operators))
    }
    fun advance(a:AccountState,op:JSONObject):JSONObject {
        val fingerprint=digest(op.toString())
        val key="plan.$fingerprint"
        val current=a.read(key)
        val results=current.optJSONObject("results")?:JSONObject()
        for(label in op.rows("steps").map { it.getString("screen") }.distinct()) {
            if(results.optJSONObject(label)?.optString("state") in setOf("plan_found","unresolved")) continue
            if(!ResearchResources.admit(a.context)) break
            val runtime=Runtime.getRuntime()
            val memory=(runtime.maxMemory()-runtime.totalMemory()+runtime.freeMemory())/4
            val q=task(op,label)
            val plan=NativeControlKernel.plan(a.context,q,memory)
            if(plan.getBoolean("complete")) {
                val proof=Kernel.request("cognition.plan.verify",q.put("plan",plan.getJSONArray("plan")))
                check(proof.getBoolean("verified"))
                plan.put("replay",proof)
            }
            results.put(label,plan)
            a.save(key,current.put("results",results).put("pin",fingerprint))
        }
        return current
    }
    fun order(a:AccountState,op:JSONObject,labels:List<String>):List<JSONObject> {
        val rows=op.rows("steps")
        val results=a.read("plan."+digest(op.toString())).optJSONObject("results")?:return rows
        val path=results.keys().asSequence().filter { GameKnowledge.normalize(it) in labels }
            .map { results.getJSONObject(it) }.filter { it.optJSONObject("replay")?.optBoolean("verified")==true }
            .map { it.rows("plan") }.filter { it.isNotEmpty() }.minByOrNull { it.size }?:return rows
        val first=path.first().getJSONObject("action").getInt("index")
        return listOf(rows[first])+rows.filterIndexed { i,_ -> i!=first }
    }
}
