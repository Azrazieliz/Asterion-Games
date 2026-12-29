package com.gamepilot

import java.util.PriorityQueue

/** Exact minimum cost for declared integer yields. Finite route allowances
 * participate in state equality, so a cheap prefix cannot crowd out a viable one. */
internal object FarmSearch {
    data class Route(val id: String, val item: Int, val yield: List<Long>, val policy: FarmPolicy,
                     val used: FarmPolicy.Usage = FarmPolicy.Usage(), val until: Long = Long.MAX_VALUE)
    data class Plan(val cost: Long, val steps: List<String>, val stock: List<Long>)
    private data class State(val stock: List<Long>, val remaining: List<Long>)
    private class Node(val state: State, val cost: Long, val bound: Long, val previous: Node?, val via: String?)

    fun solve(initial: List<Long>, targets: List<Long>, routes: List<Route>, stamina: Long,
              maxStates: Long, allowed: () -> Boolean): Plan? {
        require(stamina >= 0 && initial.size == targets.size && initial.all { it >= 0 } && targets.all { it >= 0 })
        require(routes.isNotEmpty() && routes.distinctBy { it.id }.size == routes.size)
        val limits = routes.map { route ->
            require(route.item in initial.indices && route.yield.size == initial.size &&
                route.yield.all { it >= 0 } && route.yield[route.item] > 0)
            val policy = route.policy
            val runs = policy.attempts?.let { (it - route.used.attempts).coerceAtLeast(0) }
            val energy = policy.budget?.let { (it - route.used.committed).coerceAtLeast(0) / policy.stamina }
            minOf(runs ?: Long.MAX_VALUE, energy ?: Long.MAX_VALUE)
        }
        val storage = initial.indices.map { i ->
            routes.filter { it.item == i }.mapNotNull { it.policy.capacity }.minOrNull() ?: Long.MAX_VALUE
        }
        val reserve = routes.maxOf { it.policy.reserve }
        val budget = (stamina - reserve).coerceAtLeast(0)
        // Each bound covers only one item. Summing them would double-charge co-products.
        val floor = initial.indices.map { i ->
            routes.filter { it.yield[i] > 0 }.minOfOrNull { it.policy.stamina / it.yield[i] } ?: 0L
        }
        fun bound(state: State): Long = targets.indices.maxOfOrNull { i ->
            val gap = (targets[i] - state.stock[i]).coerceAtLeast(0)
            if (gap != 0L && Long.MAX_VALUE / gap < floor[i]) Long.MAX_VALUE else gap * floor[i]
        } ?: 0L
        val start = State(initial, limits)
        val best = mutableMapOf(start to 0L)
        val open = PriorityQueue(compareBy<Node> { it.bound }.thenByDescending { it.cost }.thenBy { it.via.orEmpty() })
        open.add(Node(start, 0, bound(start), null, null))
        while (open.isNotEmpty()) {
            if (Thread.currentThread().isInterrupted || best.size.toLong() + open.size > maxStates ||
                !allowed()) throw InterruptedException("Economic search deferred for device resources")
            val node = open.remove()
            if (node.cost != best[node.state]) continue
            val stock = node.state.stock
            if (targets.indices.all { stock[it] >= targets[it] }) {
                val path = generateSequence(node) { it.previous }.mapNotNull { it.via }.toList().asReversed()
                return Plan(node.cost, path, stock)
            }
            routes.forEachIndexed { index, route ->
                val remaining = node.state.remaining[index]
                val policy = route.policy
                if (remaining <= 0 || policy.stamina > budget - node.cost) return@forEachIndexed
                if (stock[route.item] >= minOf(route.until, targets[route.item])) return@forEachIndexed
                if (stock.indices.any { route.yield[it] > 0 && storage[it] - stock[it] < route.yield[it] })
                    return@forEachIndexed
                // Retain excess stock when a capacity constraint can affect a later co-product.
                val next = stock.mapIndexed { i, n ->
                    if (storage[i] < Long.MAX_VALUE) n + route.yield[i]
                    else n + minOf(route.yield[i], (targets[i] - n).coerceAtLeast(0))
                }
                val counts = if (remaining == Long.MAX_VALUE) node.state.remaining
                    else node.state.remaining.toMutableList().apply { set(index, remaining - 1) }
                val state = State(next, counts)
                val cost = node.cost + policy.stamina
                val lower = bound(state)
                if (lower > budget - cost || best[state]?.let { it <= cost } == true) return@forEachIndexed
                best[state] = cost
                open.add(Node(state, cost, cost + lower, node, route.id))
            }
        }
        return null
    }
}
