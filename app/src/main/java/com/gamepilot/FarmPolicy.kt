package com.gamepilot

import kotlin.math.min
import kotlin.math.sqrt

/** Limits are per authorized objective and reset cycle. An attempt consumes its
 * allowance before dispatch, including an interrupted attempt with unknown outcome.
 * This accounting is separate from the observed in-game balance. */
internal data class FarmPolicy(
    val stamina: Long,
    val reserve: Long,
    val attempts: Long? = null,
    val budget: Long? = null,
    val capacity: Long? = null
) {
    init {
        require(stamina > 0 && reserve >= 0)
        require(listOfNotNull(attempts, budget, capacity).all { it > 0 })
    }

    data class Usage(val attempts: Long = 0, val committed: Long = 0) {
        init { require(attempts >= 0 && committed >= 0) }
    }
    data class Observation(val stock: Long, val energy: Long, val limit: Long? = null)
    enum class Stop(val reason: String) {
        RUNS("Attempt limit reached"), COST("Stamina budget exhausted"),
        CHANGED("Waiting for matching inventory and stamina observations"),
        STOCK("Inventory target reached"), FULL("Insufficient inventory space"),
        LOW("Stamina reserve protected")
    }

    fun exhausted(usage: Usage): Stop? = when {
        usage.attempts >= (attempts ?: Long.MAX_VALUE) -> Stop.RUNS
        usage.committed > (budget ?: Long.MAX_VALUE) - stamina -> Stop.COST
        else -> null
    }

    fun check(usage: Usage, before: Observation?, now: Observation?, target: Long, expected: Long): Stop? {
        exhausted(usage)?.let { return it }
        if (now == null || before != now || now.stock < 0 || now.energy < 0 || expected <= 0 ||
            (now.limit != null && now.limit < now.stock)) return Stop.CHANGED
        if (now.stock >= target) return Stop.STOCK
        val ceiling = min(capacity ?: Long.MAX_VALUE, now.limit ?: Long.MAX_VALUE)
        if (ceiling - now.stock < expected) return Stop.FULL
        if (now.energy - stamina < reserve) return Stop.LOW
        return null
    }

    fun charge(used: Usage): Usage {
        check(exhausted(used) == null)
        return Usage(Math.addExact(used.attempts, 1), Math.addExact(used.committed, stamina))
    }

    /** Require the same stable postcondition twice. No-drop runs are real
     * observations only with the exact energy debit and terminal route proof. */
    fun verifiedYield(start: Observation, first: Observation?, second: Observation?): Long? {
        if (first == null || first != second || first.stock < start.stock || first.energy < 0 ||
            first.limit?.let { first.stock > it } == true ||
            start.energy - first.energy != stamina) return null
        return first.stock - start.stock
    }
}

/** Streaming estimates include zero yields. Keep projected yields separate
 * from measurements and shrink early decisions toward the declared projection. */
internal data class YieldSample(val runs: Long = 0, val mean: Double = 0.0, val m2: Double = 0.0, val drops: Long = 0) {
    init {
        require(runs >= 0 && mean.isFinite() && mean >= 0 && m2.isFinite() && m2 >= 0 && drops in 0..runs)
    }

    fun observe(amount: Long): YieldSample {
        require(amount >= 0)
        val count = Math.addExact(runs, 1)
        val delta = amount - mean
        val next = mean + delta / count
        return YieldSample(count, next, m2 + delta * (amount - next), drops + if (amount > 0) 1 else 0)
    }

    val standardError get() = if (runs > 1) sqrt(m2 / (runs - 1) / runs) else null
    fun efficiency(projected: Long, deficit: Long, cost: Long): Double {
        require(projected > 0 && deficit > 0 && cost > 0)
        val estimate = (mean * runs + projected) / (runs.toDouble() + 1)
        return min(deficit.toDouble(), estimate) / cost
    }
}

internal object FarmCounters {
    private const val NUM = """(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)"""
    private val counter = Regex("""^(.+?)(?:\s*:\s*|\s+)($NUM)(?:\s*/\s*($NUM))?$""")
    private val energyNames = setOf("ap", "stamina", "スタミナ", "体力", "體力")
    private fun normalize(s: String) = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC)
        .lowercase(java.util.Locale.ROOT).trim().replace(Regex("""\s+"""), " ")

    fun read(labels: List<String>, item: String): FarmPolicy.Observation? {
        val name = normalize(item)
        if (name.isBlank() || name in energyNames) return null
        val stock = mutableSetOf<Pair<Long, Long?>>()
        val energy = mutableSetOf<Long>()
        for (raw in labels) {
            val text = normalize(raw)
            val match = counter.matchEntire(text)
            if (match == null) {
                if ((energyNames + name).any { text.startsWith("$it:") }) return null
                continue
            }
            val key = match.groupValues[1]
            if (key != name && key !in energyNames) continue
            val amount = match.groupValues[2].replace(",", "").toLongOrNull() ?: return null
            val cap = match.groups[3]?.let { it.value.replace(",", "").toLongOrNull() ?: return null }
            if (key == name) stock.add(amount to cap) else energy.add(amount)
        }
        val (amount, limit) = stock.singleOrNull() ?: return null
        return FarmPolicy.Observation(amount, energy.singleOrNull() ?: return null, limit)
    }
}
