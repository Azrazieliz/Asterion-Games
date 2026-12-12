package com.gamepilot

import org.json.JSONArray
import org.json.JSONObject

/** Material expansion is hypothetical. Every conversion must name its edition-specific source. */
internal object Progression {
    private data class Recipe(val key:String,val output:String,val quantity:Long,val inputs:Map<String,Long>,val pin:String)
    private data class Allocation(
        val available:Map<String,Long>,
        val shortfall:Map<String,Long> = emptyMap(),
        val conversions:List<JSONObject> = emptyList(),
        val external:Set<String> = emptySet()
    )
    private fun amounts(data:JSONObject)=data.keys().asSequence().associateWith { key ->
        val n=data.get(key)
        require(n is Int || n is Long) { "Whole quantities required for $key" }
        data.getLong(key).also { require(it>=0) }
    }
    fun projects(book:GameBook)=book.list(Domain.ECONOMY,Authority.NORMALIZED)
        .filter { it.getJSONObject("data").optString("kind")=="progression" }.map { it.getString("key") }.toList()

    fun needs(a:AccountState,book:GameBook,key:String):JSONObject {
        val project=requireNotNull(book.read(Domain.ECONOMY,Authority.NORMALIZED,key))
        val version=project.getString("version")
        val plan=project.getJSONObject("data")
        require(plan.getString("kind")=="progression")
        val data=a.read("account").getJSONObject("data")
        val inventory=amounts(data.getJSONObject("inventory"))
        val recipes=book.list(Domain.ECONOMY,Authority.NORMALIZED).filter { row ->
            row.getString("version")==version && row.getJSONObject("data").optString("kind")=="recipe"
        }.map { row ->
            val rule=row.getJSONObject("data")
            val input=amounts(rule.getJSONObject("inputs")).filterValues { it>0 }
            require(input.isNotEmpty())
            Recipe(row.getString("key"),rule.getString("output"),rule.getLong("quantity").also { require(it>0) },
                input,row.getString("fingerprint"))
        }.groupBy { it.output }
        fun expand(start:Allocation,item:String,required:Long,path:Set<String>):Sequence<Allocation> = sequence {
            if(!ResearchResources.admit(a.context)) throw InterruptedException("Progression research deferred")
            val have=start.available[item]?:0L
            val used=minOf(required,have)
            val deficit=required-used
            val after=start.copy(available=start.available+(item to (have-used)))
            if(deficit==0L) { yield(after); return@sequence }
            val missing=Math.addExact(start.shortfall[item]?:0L,deficit)
            yield(after.copy(shortfall=start.shortfall+(item to missing),
                external=if(item in inventory) start.external else start.external+item))
            if(item in path) return@sequence
            for(recipe in recipes[item].orEmpty()) {
                val batches=1+(deficit-1)/recipe.quantity
                val leftover=Math.multiplyExact(batches,recipe.quantity)-deficit
                var options=sequenceOf(after)
                for((part,units) in recipe.inputs) {
                    val needed=Math.multiplyExact(batches,units)
                    options=options.flatMap { expand(it,part,needed,path+item) }
                }
                for(result in options) {
                    val changes=obj("recipe" to recipe.key,"pin" to recipe.pin,"batches" to batches,
                        "output" to item,"leftover" to leftover)
                    yield(result.copy(available=result.available+(item to Math.addExact(leftover,result.available[item]?:0L)),
                        conversions=result.conversions+changes))
                }
            }
        }
        val reserve=amounts(plan.optJSONObject("reserve")?:JSONObject())
        val usable=inventory.mapValues { (id,n) -> (n-(reserve[id]?:0L)).coerceAtLeast(0) }
        var allocations=sequenceOf(Allocation(usable))
        for((item,amount) in amounts(plan.getJSONObject("required"))) {
            allocations=allocations.flatMap { expand(it,item,amount,emptySet()) }
        }
        val nondominated=mutableListOf<Allocation>()
        fun atMost(x:Allocation,y:Allocation)=x.shortfall.all { (item,n) -> n<=(y.shortfall[item]?:0L) }
        for(candidate in allocations) {
            if(nondominated.any { atMost(it,candidate) && it.conversions.size<=candidate.conversions.size }) continue
            nondominated.removeAll { atMost(candidate,it) && candidate.conversions.size<=it.conversions.size }
            nondominated.add(candidate)
        }
        val approaches=nondominated.map { result ->
            val goals=JSONObject()
            result.shortfall.forEach { (item,extra) ->
                if(item in inventory) goals.put(item,Math.addExact(inventory.getValue(item),extra))
            }
            obj("missing" to JSONObject(result.shortfall),"inventoryUnknown" to JSONArray(result.external),
                "proposedTargets" to goals,"conversions" to JSONArray(result.conversions))
        }
        val output=obj("project" to key,"version" to version,"sourcePin" to project.getString("fingerprint"),
            "inventoryPin" to digest(data.getJSONObject("inventory").toString()),"alternatives" to JSONArray(approaches))
        a.save("projection."+digest(key),output)
        return output
    }
    fun apply(a:AccountState,proposal:JSONObject,index:Int):Int {
        val stock=a.read("account").getJSONObject("data").getJSONObject("inventory")
        check(digest(stock.toString())==proposal.getString("inventoryPin")) { "Inventory changed" }
        val goals=proposal.getJSONArray("alternatives").getJSONObject(index).getJSONObject("proposedTargets")
        val edit=a.store.edit()
        var changed=0
        for(op in a.entries("operation.")) {
            if(op.optString("mode")!="FARM" || op.has("trial") || op.has("ruleKey")) continue
            val item=op.getString("item")
            if(!goals.has(item) || goals.getLong(item)<=op.getLong("target")) continue
            op.put("target",goals.getLong(item))
            edit.putString("operation."+op.getString("id"),op.toString())
            changed++
        }
        check(edit.commit())
        return changed
    }
}
