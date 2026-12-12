package com.gamepilot

import org.json.JSONArray
import org.json.JSONObject

internal object MechanicInquiry {
    fun investigate(book:GameBook,key:String):JSONObject {
        val record=requireNotNull(book.read(Domain.RULE,Authority.HYPOTHESIS,key))
        val data=record.getJSONObject("data")
        val response=when(data.getString("method")) {
            "compare" -> Kernel.request("reasoning.discriminate",obj(
                "candidates" to data.getJSONArray("candidates"),"points" to data.getJSONArray("points")))
            "deduce","counterfactual" -> {
                val query=obj("facts" to data.getJSONArray("facts"),"rules" to data.getJSONArray("rules"),
                    "queries" to data.getJSONArray("queries"))
                val alternate=data.getString("method")=="counterfactual"
                if(alternate) for(k in listOf("add_facts","remove_sources","remove_facts")) query.put(k,data.optJSONArray(k))
                val report=Kernel.request(if(alternate) "reasoning.counterfactual" else "reasoning.deduce",query)
                val replay=Kernel.request("reasoning.verify_proof",obj("proof" to report))
                obj("deduction" to report,"independentReplay" to replay)
            }
            else -> error("Unsupported investigation method")
        }
        response.put("sourcePin",record.getString("fingerprint"))
        book.publish(Domain.EXPERIMENT,Authority.HYPOTHESIS,key,record.getString("version"),
            record.getString("source"),response)
        return response
    }
    fun proposal(book:GameBook,key:String,output:String):JSONObject {
        require(output.isNotBlank())
        val record=requireNotNull(book.read(Domain.EXPERIMENT,Authority.HYPOTHESIS,key))
        val data=record.getJSONObject("data")
        require(data.getString("sourcePin")==book.read(Domain.RULE,Authority.HYPOTHESIS,key)?.getString("fingerprint"))
        val point=data.rows("ranked_experiments").first { it.getBoolean("all_predictions_executed") && it.getInt("distinct_outcomes")>1 }
        val ticket=obj("key" to key,"version" to record.getString("version"),"pin" to record.getString("fingerprint"),
            "input" to point.getJSONObject("input"),"output" to GameKnowledge.normalize(output))
        val ref=digest(ticket.toString())
        book.publish(Domain.EXPERIMENT,Authority.STRATEGY,ref,record.getString("version"),key,
            obj("ticket" to ticket,"predictions" to point.getJSONArray("outcomes"),"frozen" to data.getJSONArray("frozen_hypotheses")))
        return obj("id" to "trial_$ref","cycle" to ref,"mode" to "DAILIES","trial" to ticket,
            "proof" to "","steps" to JSONArray().put(obj("screen" to "","action" to "","after" to "","final" to true)))
    }
    fun matches(ticket:JSONObject,frame:LiveFrame):Boolean {
        val stats=LiveUnderstanding.quantities(frame)
        val input=ticket.getJSONObject("input")
        return input.length()>0 && input.keys().asSequence().all {
            stats[GameKnowledge.normalize(it)]==input.getLong(it)
        }
    }
    fun settle(a:AccountState,book:GameBook) {
        for((key,raw) in a.store.all) {
            if(!key.startsWith("proof.trial_") || a.store.contains("settled.$key")) continue
            val receipt=JSONObject(raw as String)
            val ticket=receipt.optJSONObject("trial")?:continue
            val ref=digest(ticket.toString())
            val plan=book.read(Domain.EXPERIMENT,Authority.STRATEGY,ref)?.getJSONObject("data")?:continue
            if(plan.getJSONObject("ticket").toString()!=ticket.toString() || receipt.optString("operation")!="trial_$ref") continue
            val measured=receipt.getLong("measured")
            val comparison=plan.rows("predictions").map { row ->
                obj("hypothesis" to row.getString("hypothesis"),"predicted" to row.getLong("predicted"),
                    "consistent" to (measured==row.getLong("predicted")))
            }
            book.publish(Domain.EXPERIMENT,Authority.EMPIRICAL,ref,ticket.getString("version"),
                "Two live observations",obj("measured" to measured,"ticket" to ticket,"comparison" to JSONArray(comparison),
                    "at" to receipt.getLong("at"),"frozen" to plan.getJSONArray("frozen")))
            a.store.edit().putBoolean("settled.$key",true).commit()
        }
    }
}
