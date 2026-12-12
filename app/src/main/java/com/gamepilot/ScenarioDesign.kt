package com.gamepilot

import org.json.JSONArray
import org.json.JSONObject

/** Design a matched substitution study. Same opponent, time horizon and resources for each roster. */
internal object ScenarioDesign {
    fun designs(book:GameBook)=book.list(Domain.ENCOUNTER,Authority.NORMALIZED).map { it.getString("key") }.toList()

    fun eligible(book:GameBook,key:String):List<String> {
        val encounter=requireNotNull(book.read(Domain.ENCOUNTER,Authority.NORMALIZED,key))
        return book.list(Domain.CHARACTER,Authority.NORMALIZED).filter { row ->
            val kit=row.getJSONObject("data")
            row.getString("version")==encounter.getString("version") && kit.optBoolean("released") &&
                kit.optBoolean("complete") && kit.words("unresolved").isEmpty()
        }.map { it.getString("key") }.sorted().toList()
    }

    fun compose(book:GameBook,key:String,choices:List<String>,metrics:List<String>,trials:Int):String {
        val encounter=requireNotNull(book.read(Domain.ENCOUNTER,Authority.NORMALIZED,key))
        val data=encounter.getJSONObject("data")
        val party=data.rows("party")
        require(choices.distinct().size==choices.size && party.isNotEmpty() && choices.size>party.size)
        require(metrics.isNotEmpty() && trials>0)
        val candidates=JSONArray()
        fun assign(selected:List<String>,start:Int) {
            if(Thread.currentThread().isInterrupted) throw InterruptedException()
            if(selected.size==party.size) {
                val slots=JSONArray(party.mapIndexed { i,position ->
                    JSONObject(position.toString()).put("character",selected[i])
                })
                candidates.put(obj("id" to selected.joinToString(" + "),"slots" to slots))
                return
            }
            for(i in start..choices.size-(party.size-selected.size)) assign(selected+choices[i],i+1)
        }
        var count=java.math.BigInteger.ONE
        for(i in 1..party.size) count=count.multiply((choices.size-i+1).toBigInteger()).divide(i.toBigInteger())
        val runtime=Runtime.getRuntime()
        val free=runtime.maxMemory()-runtime.totalMemory()+runtime.freeMemory()
        val estimate=count*(party.toString().length*10L+2048L+trials.toLong()*metrics.size*32L).toBigInteger()
        require(estimate<(free/2).toBigInteger()) { "Roster combinations exceed available memory. Select fewer characters or trials." }
        assign(emptyList(),0)
        val ranking=metrics.map { obj("name" to it,"maximize" to (it!="taken")) }
        val plan=obj("context" to data.getString("context"),"side" to data.getString("side"),
            "metrics" to JSONArray(ranking),"seeds" to JSONArray((0 until trials).toList()),
            "battle" to data.getJSONObject("battle"),"candidates" to candidates,"encounter" to key,
            "encounterPin" to encounter.getString("fingerprint"))
        val id="study-"+digest(plan.toString()).take(20)
        book.publish(Domain.SCENARIO,Authority.NORMALIZED,id,encounter.getString("version"),
            encounter.getString("source"),plan)
        return id
    }

    fun paired(book:GameBook,result:JSONObject,left:String,right:String):JSONObject {
        val refs=result.getJSONObject("evidence")
        fun samples(id:String)=requireNotNull(book.read(Domain.EXPERIMENT,Authority.SIMULATION,
            refs.getString(id))).getJSONObject("data").getJSONArray("samples")
        val a=samples(left)
        val b=samples(right)
        require(a.length()==b.length() && a.length()>0)
        val measures=result.rows("metrics").mapIndexed { index,metric ->
            val differences=(0 until a.length()).map { i ->
                a.getJSONArray(i).getDouble(index)-b.getJSONArray(i).getDouble(index)
            }
            val mean=differences.average()
            val n=differences.size
            val se=if(n>1) kotlin.math.sqrt(differences.sumOf { (it-mean)*(it-mean) }/(n-1)/n) else null
            obj("metric" to metric.getString("name"),"delta" to mean,"standardError" to se,
                "higher" to differences.count { it>0 },"equal" to differences.count { it==0.0 },
                "lower" to differences.count { it<0 })
        }
        return obj("left" to left,"right" to right,"pairedTrials" to a.length(),"differences" to JSONArray(measures))
    }
}
