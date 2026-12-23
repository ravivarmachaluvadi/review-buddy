package io.github.ravivarmachaluvadi.reviewbuddy.hints

import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowMap
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowStep

/**
 * Names the endpoints that reach each query hint's statement or method (phase 4f-2): "used by GET /cluster/list-paging".
 * The rules read file texts and run before the flows, which need the indexes, so this runs once the flows are found.
 */
object HintEndpoints {

    /** Endpoints listed in a hint's text; the rest are counted ("and 2 more"). */
    const val SHOWN = 3

    /**
     * [hints] with each [HintKind.REPOSITORY_QUERY] hint's [Hint.endpoints]: the entry points of the flows its member is
     * on, in the flows' order. A hint no flow reaches, and every other kind, stays as it is. When nothing gains an
     * endpoint the same list comes back, so the Hints tab, which compares lists by identity, isn't redrawn.
     */
    fun add(hints: List<Hint>, flows: FlowMap): List<Hint> {
        val reachedFrom = LinkedHashMap<String, LinkedHashSet<String>>()
        for (flow in flows.flows) {
            fun visit(step: FlowStep) {
                reachedFrom.getOrPut(step.method.key) { LinkedHashSet() } += flow.entryPoint.label
                step.children.forEach(::visit)
            }
            visit(flow.root)
        }
        var changed = false
        val named = hints.map { hint ->
            val endpoints = hint.member?.key?.takeIf { hint.kind == HintKind.REPOSITORY_QUERY }?.let(reachedFrom::get)
            if (endpoints == null || endpoints.toList() == hint.endpoints) {
                hint
            } else {
                changed = true
                hint.copy(endpoints = endpoints.toList())
            }
        }
        return if (changed) named else hints
    }

    /** "used by GET /a, GET /b, GET /c and 2 more". */
    fun words(endpoints: List<String>): String =
        "used by " + endpoints.take(SHOWN).joinToString(", ") + if (endpoints.size > SHOWN) " and ${endpoints.size - SHOWN} more" else ""
}
