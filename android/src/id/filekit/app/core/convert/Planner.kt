package id.filekit.app.core.convert

import java.util.PriorityQueue

/** The cheapest way from one format to another. Empty [edges] never happens: same-format is not a route. */
data class Route(val from: Format, val to: Format, val edges: List<Edge>) {
    val lossy get() = edges.any { it.lossy }
    /** Plugins this route needs but that are not installed. */
    fun lockedBy(registry: Registry): List<String> = edges.filter(registry::isLocked).mapNotNull { it.plugin }.distinct()
}

/**
 * Dijkstra over the registry with weight = 1000 × lossy + cost (spec/CONVERSIONS.md):
 * fewer lossy steps always win, speed breaks ties. Locked edges are walked too, so the menu
 * can show what a plugin would unlock.
 */
class Planner(private val registry: Registry) {

    private val outgoing: Map<String, List<Edge>> = registry.edges.groupBy { it.from }

    /** Every format reachable from [from], except [from] itself, with its best route. */
    fun routesFrom(from: Format): List<Route> {
        val dist = hashMapOf(from.id to 0)
        val via = hashMapOf<String, Edge>()
        val queue = PriorityQueue<Pair<String, Int>>(11, compareBy { it.second }) // 11: the constructor without it is from Android 7
        queue += from.id to 0
        while (queue.isNotEmpty()) {
            val (node, d) = queue.poll()!!
            if (d > (dist[node] ?: Int.MAX_VALUE)) continue
            for (edge in outgoing[node].orEmpty()) {
                // A plugin-locked step costs a little extra, so an unlocked route wins a tie.
                val next = d + edge.weight + if (registry.isLocked(edge)) LOCK_PENALTY else 0
                if (next < (dist[edge.to] ?: Int.MAX_VALUE)) {
                    dist[edge.to] = next
                    via[edge.to] = edge
                    queue += edge.to to next
                }
            }
        }
        return registry.formats.values
            .filter { it.id != from.id && it.id in via }
            .map { to -> Route(from, to, path(via, from.id, to.id)) }
            .sortedWith(compareBy<Route>({ it.lockedBy(registry).isNotEmpty() }, { it.to.name.lowercase() }))
    }

    /**
     * Targets for a batch: every source not already in that format must reach it, and at
     * least one source must differ (files already in the target format are skipped).
     * Each target comes with one route per differing source format.
     */
    fun commonTargets(sources: List<Format>): List<Pair<Format, List<Route>>> {
        val distinct = sources.distinctBy { it.id }
        val perSource = distinct.associate { src -> src.id to routesFrom(src).associateBy { it.to.id } }
        val candidates = perSource.values.flatMap { it.keys }.toSet()
        return candidates.mapNotNull { id ->
            val others = distinct.filter { it.id != id }
            val routes = others.map { perSource.getValue(it.id)[id] ?: return@mapNotNull null }
            if (routes.isEmpty()) null else registry.formats.getValue(id) to routes
        }.sortedWith(compareBy({ (_, r) -> r.any { it.lockedBy(registry).isNotEmpty() } }, { (f, _) -> f.name.lowercase() }))
    }

    private fun path(via: Map<String, Edge>, from: String, to: String): List<Edge> {
        val edges = ArrayDeque<Edge>()
        var node = to
        while (node != from) {
            val edge = via.getValue(node)
            edges.addFirst(edge)
            node = edge.from
        }
        return edges.toList()
    }

    private companion object {
        const val LOCK_PENALTY = 1
    }
}
