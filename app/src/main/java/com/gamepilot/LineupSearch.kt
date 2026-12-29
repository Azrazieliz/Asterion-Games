package com.gamepilot

import java.math.BigInteger
import java.util.Random

/**
 * Assign distinct members to ordered positions. An evaluator receives just the
 * assignment and returns signed objective totals (larger is better), or null
 * for a rejected trial. Search has no access to catalogue rankings or tiers.
 */
internal class LineupSearch(
    private val members: List<String>,
    private val slots: Int,
    private val budget: Int,
    seed: Long
) {
    private val random = Random(seed)
    init {
        require(slots in 1..members.size && members.distinct().size == members.size)
        require(members.none { it.isBlank() } && budget > 0)
    }
    val space: BigInteger = (0 until slots).fold(BigInteger.ONE) { n, i ->
        n * (members.size - i).toBigInteger()
    }

    // Mixed-radix unranking avoids constructing the permutations. The free
    // positions are represented by a sparse, shrinking Fisher-Yates array.
    private fun unrank(index: BigInteger): List<String> {
        val moved = mutableMapOf<Int, Int>()
        var rank = index
        return List(slots) { slot ->
            val size = members.size - slot
            val (next, offset) = rank.divideAndRemainder(size.toBigInteger())
            rank = next
            val pos = offset.toInt()
            val member = moved[pos] ?: pos
            moved[pos] = moved[size - 1] ?: (size - 1)
            members[member]
        }
    }

    fun run(evaluate: (List<String>) -> List<BigInteger>?): Int {
        val seen = hashSetOf<List<String>>()
        val frontier = linkedMapOf<List<String>, List<BigInteger>>()
        val exhaustive = space <= budget.toBigInteger()
        var cursor = BigInteger.ZERO
        var dimension: Int? = null
        while (seen.size < budget && cursor < space) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            var candidate: List<String>? = null
            // Alternate broad sampling with substitutions and swaps near
            // non-dominated teams. Fall back to the next unseen permutation.
            if (!exhaustive) {
                for (attempt in 0..7) {
                    val trial = if (frontier.isEmpty() || seen.size % 4 == 0 || attempt > 3) {
                        var index: BigInteger
                        do { index = BigInteger(space.bitLength(), random) } while (index >= space)
                        unrank(index)
                    } else {
                        val team = frontier.keys.elementAt(random.nextInt(frontier.size)).toMutableList()
                        val i = random.nextInt(slots)
                        val replacement = if (random.nextInt(4) == 0) team[random.nextInt(slots)]
                            else members[random.nextInt(members.size)]
                        val j = team.indexOf(replacement)
                        if (j >= 0) team[j] = team[i]
                        team[i] = replacement
                        team
                    }
                    if (trial !in seen) { candidate = trial; break }
                }
            }
            while (candidate == null && cursor < space) {
                val next = unrank(cursor)
                cursor++
                if (next !in seen) candidate = next
            }
            val team = candidate ?: break
            seen += team
            val scores = evaluate(team) ?: continue
            if (dimension == null) dimension = scores.size
            require(scores.isNotEmpty() && scores.size == dimension)
            if (exhaustive || frontier.values.any { dominates(it, scores) }) continue
            frontier.entries.removeAll { dominates(scores, it.value) }
            frontier[team] = scores
        }
        return seen.size
    }

    companion object {
        private fun dominates(a: List<BigInteger>, b: List<BigInteger>) =
            a.indices.all { a[it] >= b[it] } && a.indices.any { a[it] > b[it] }

        /** Sort lexicographically, so every possible dominator is earlier.
         * Longest dominance chain determines the front in quadratic time,
         * with linear auxiliary memory even for a complete ordering. */
        fun fronts(scores: Map<String, List<BigInteger>>): List<List<String>> {
            if (scores.isEmpty()) return emptyList()
            val dimensions = scores.values.first().size
            require(dimensions > 0 && scores.values.all { it.size == dimensions })
            val order = scores.entries.sortedWith { a, b ->
                var delta = 0
                for (i in 0 until dimensions) {
                    delta = b.value[i].compareTo(a.value[i])
                    if (delta != 0) break
                }
                if (delta == 0) a.key.compareTo(b.key) else delta
            }
            val depth = IntArray(order.size)
            val groups = mutableListOf<MutableList<String>>()
            for ((i, row) in order.withIndex()) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                for (j in 0 until i) if (depth[j] >= depth[i] && dominates(order[j].value, row.value))
                    depth[i] = depth[j] + 1
                if (depth[i] == groups.size) groups.add(mutableListOf())
                groups[depth[i]].add(row.key)
            }
            return groups
        }
    }
}

internal data class TrialSummary(val total: BigInteger, val mean: Double, val standardError: Double?) {
    companion object {
        // Integer sums and squares keep small differences at large magnitudes
        // meaningful. Convert to floating point only for the final display.
        fun of(count: Int, sample: (Int) -> Long): TrialSummary {
            require(count > 0)
            var sum = BigInteger.ZERO
            var squares = BigInteger.ZERO
            repeat(count) {
                val n = sample(it).toBigInteger()
                sum += n
                squares += n * n
            }
            val se = if (count < 2) null else kotlin.math.sqrt(
                (count.toBigInteger() * squares - sum * sum).toDouble() / count / count / (count - 1))
            return TrialSummary(sum, sum.toDouble() / count, se)
        }
    }
}
