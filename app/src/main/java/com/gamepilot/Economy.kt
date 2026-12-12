package com.gamepilot

import org.json.JSONArray
import org.json.JSONObject
import java.util.PriorityQueue

/** Costs and yields are a projection. Only observed balances update the account. */
internal object Economy {
    data class Node(val stock:List<Long>,val cost:Long,val parent:Node?,val operation:String?)
    fun plan(account:AccountState,stamina:Long):JSONObject {
        require(stamina>=0)
        val now=System.currentTimeMillis()
        val stock=requireNotNull(account.read("account").optJSONObject("data")?.optJSONObject("inventory")) {
            "Enter current inventory first"
        }
        val routes=account.pending(now).filter { it.optString("mode")=="FARM" }
        require(routes.isNotEmpty()) { "No authorized unmet farming objectives" }
        val items=routes.map { it.getString("item") }.distinct().sorted()
        val targets=items.map { item -> routes.filter { it.getString("item")==item }.maxOf { it.getLong("target") } }
        val initial=items.mapIndexed { i,item -> minOf(stock.getLong(item),targets[i]) }
        val reserve=routes.maxOf { it.optLong("reserve",0) }.coerceAtLeast(0)
        val budget=(stamina-reserve).coerceAtLeast(0)
        val best=mutableMapOf(initial to 0L)
        val open=PriorityQueue(compareBy<Node>{ it.cost }.thenBy { it.operation.orEmpty() })
        open.add(Node(initial,0,null,null))
        val free=Runtime.getRuntime().let { it.maxMemory()-it.totalMemory()+it.freeMemory() }
        val perNode=256L+items.size*64L
        while(open.isNotEmpty()) {
            if(!ResearchResources.admit(account.context) || (open.size.toLong()+best.size)*perNode>free/3)
                throw InterruptedException("Economic search deferred for device resources")
            val node=open.remove()
            if(node.cost!=best[node.stock]) continue
            if(node.stock==targets) {
                val actions=generateSequence(node) { it.parent }.mapNotNull { it.operation }.toList().asReversed()
                return obj("minimumStamina" to node.cost,"remaining" to stamina-node.cost,
                    "actions" to JSONArray(actions),"projectedInventory" to JSONObject(items.zip(targets).toMap()),
                    "assumption" to "Declared whole-unit yields, no random drops or refills")
            }
            for(route in routes) {
                val cost=Math.addExact(node.cost,route.getLong("stamina"))
                if(cost>budget) continue
                val yields=route.optJSONObject("coProducts")?:JSONObject()
                val updated=items.mapIndexed { i,item ->
                    val n=if(route.getString("item")==item) route.getLong("yield") else yields.optLong(item,0)
                    require(n>=0)
                    node.stock[i]+minOf(n,targets[i]-node.stock[i])
                }
                if(cost<(best[updated]?:Long.MAX_VALUE)) {
                    best[updated]=cost
                    open.add(Node(updated,cost,node,route.getString("id")))
                }
            }
        }
        return obj("status" to "No feasible full plan within reserve","budget" to budget)
    }
    fun rank(account:AccountState,op:JSONObject):Double {
        if(op.optString("mode")!="FARM") return 0.0
        val current=account.read("account").getJSONObject("data").getJSONObject("inventory").getLong(op.getString("item"))
        val deficit=op.getLong("target")-current
        return minOf(deficit,op.getLong("yield")).toDouble()/op.getLong("stamina")
    }
}
