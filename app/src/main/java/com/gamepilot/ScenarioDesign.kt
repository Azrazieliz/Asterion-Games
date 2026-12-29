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

    fun compose(book:GameBook,key:String,choices:List<String>,metrics:List<String>,trials:Int,budget:Int=64,seed:Long=0):String {
        val encounter=requireNotNull(book.read(Domain.ENCOUNTER,Authority.NORMALIZED,key))
        val data=encounter.getJSONObject("data")
        val party=data.rows("party")
        require(metrics.isNotEmpty() && trials>0 && budget >= 2)
        require(eligible(book,key).toHashSet().containsAll(choices)) { "Kit or encounter changed" }
        val search=LineupSearch(choices,party.size,budget,seed)
        require(search.space > java.math.BigInteger.ONE) { "Select enough members for two assignments" }
        checkResources(party,search.space.min(budget.toBigInteger()).toInt(),trials,metrics.size)
        val design=obj("members" to JSONArray(choices),"positions" to JSONArray(party),
            "budget" to budget,"seed" to seed)
        val ranking=metrics.map { obj("name" to it,"maximize" to (it!="taken")) }
        val plan=obj("context" to data.getString("context"),"side" to data.getString("side"),
            "metrics" to JSONArray(ranking),"seeds" to JSONArray((0 until trials).toList()),
            "battle" to data.getJSONObject("battle"),"search" to design,"encounter" to key,
            "encounterPin" to encounter.getString("fingerprint"))
        val id="study-"+digest(plan.toString()).take(20)
        book.publish(Domain.SCENARIO,Authority.NORMALIZED,id,encounter.getString("version"),
            encounter.getString("source"),plan)
        return id
    }

    fun checkResources(party:List<JSONObject>,count:Int,trials:Int,metrics:Int) {
        require(party.isNotEmpty() && party.map { it.getString("id") }.distinct().size==party.size)
        require(count>0 && trials>0 && metrics>0)
        val runtime=Runtime.getRuntime()
        val free=runtime.maxMemory()-runtime.totalMemory()+runtime.freeMemory()
        // Only one candidate's trials are needed in memory while ranking.
        // Leave headroom for the engine, sample JSON and the current trace.
        val estimate=count.toBigInteger()*(party.toString().length*10L+2048L+metrics*256L).toBigInteger()+
            trials.toBigInteger()*(128L+metrics*64L).toBigInteger()
        require(estimate<(free/3).toBigInteger()) { "Reduce the number of evaluations or paired trials for available memory" }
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
                (a.getJSONArray(i).getLong(index).toBigInteger()-b.getJSONArray(i).getLong(index).toBigInteger()).toDouble()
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
