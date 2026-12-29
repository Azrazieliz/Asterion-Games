package com.gamepilot

import org.json.JSONArray
import org.json.JSONObject

/** Costs and yields are a projection. Only observed balances update the account. */
internal object Economy {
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
        val choices = routes.map { route ->
            val ledger = FarmLedger(account, route, now)
            val products = route.optJSONObject("coProducts")
            val main = items.indexOf(route.getString("item"))
            val yields = items.mapIndexed { index, key ->
                if (index == main) route.getLong("yield") else products?.optLong(key, 0) ?: 0L
            }
            FarmSearch.Route(route.getString("id"), main, yields, ledger.policy, ledger.usage, route.getLong("target"))
        }
        val free = Runtime.getRuntime().let { it.maxMemory() - it.totalMemory() + it.freeMemory() }
        val perNode = 512L + (items.size + routes.size) * 64L
        val plan = FarmSearch.solve(initial, targets, choices, stamina, free / 3 / perNode) {
            ResearchResources.admit(account.context)
        } ?: return obj("status" to "No full plan within the remaining budgets and capacity", "budget" to budget)
        return obj("minimumStamina" to plan.cost, "remaining" to stamina - plan.cost,
            "actions" to JSONArray(plan.steps), "projectedInventory" to JSONObject(items.zip(plan.stock).toMap()),
            "assumption" to "Declared whole-unit yields, no random drops or refills")
    }
    fun rank(account:AccountState,op:JSONObject):Double {
        if(op.optString("mode")!="FARM") return 0.0
        val current=account.read("account").getJSONObject("data").getJSONObject("inventory").getLong(op.getString("item"))
        val deficit=op.getLong("target")-current
        val learned = FarmLedger(account, op, System.currentTimeMillis()).sample
        return learned.efficiency(op.getLong("yield"), deficit, op.getLong("stamina"))
    }
}
