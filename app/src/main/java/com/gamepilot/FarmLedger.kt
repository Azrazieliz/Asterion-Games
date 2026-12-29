package com.gamepilot

import android.content.SharedPreferences
import org.json.JSONObject

/** All keys live in the active account store. Changing the projected yield,
 * target or ordering does not replenish the period's spending allowance. */
internal class FarmLedger(private val account: AccountState, private val op: JSONObject, now: Long) {
    private val id = op.getString("id")
    private val item = op.getString("item")
    private val period = account.period(now, op.getString("cycle"))
    private val usageKey = "allowance.$id.$period"
    private val sampleKey = "yield." + digest(org.json.JSONArray(listOf(id, item, op.getString("stage"),
        op.optString("version"), op.optString("rulePin"), op.getLong("stamina"), op.getJSONArray("steps"))).toString())
    private fun amount(name: String): Long? {
        if (!op.has(name)) return null
        val n = op.get(name)
        require(n is Int || n is Long) { "Whole quantities required for $name" }
        return op.getLong(name)
    }

    val policy = FarmPolicy(requireNotNull(amount("stamina")), amount("reserve") ?: 0,
        amount("attemptLimit"), amount("staminaBudget"), amount("inventoryLimit"))
    val usage get() = account.read(usageKey).let { FarmPolicy.Usage(it.optLong("attempts"), it.optLong("committed")) }
    val sample get() = account.read(sampleKey).let {
        YieldSample(it.optLong("runs"), it.optDouble("mean", 0.0), it.optDouble("m2", 0.0), it.optLong("drops"))
    }

    fun charge(editor: SharedPreferences.Editor) {
        val next = policy.charge(usage)
        editor.putString(usageKey, obj("attempts" to next.attempts, "committed" to next.committed).toString())
    }

    fun record(editor: SharedPreferences.Editor, amount: Long) {
        val next = sample.observe(amount)
        editor.putString(sampleKey, obj("runs" to next.runs, "mean" to next.mean,
            "m2" to next.m2, "drops" to next.drops).toString())
    }
}
