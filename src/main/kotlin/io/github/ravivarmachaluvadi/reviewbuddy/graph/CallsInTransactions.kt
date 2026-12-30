package io.github.ravivarmachaluvadi.reviewbuddy.graph

/**
 * A call to another service while a transaction is open, with a change of the branch between the transaction's start and the call (phase 8d).
 *
 * @param caller the method the call is written in, at [line] (0-based)
 * @param what "calls RestTemplate.postForEntity"
 * @param startedBy the methods whose transaction it is in, on different ways
 * @param joins none of them is known to start it: one may be open before
 * @param classes when [caller] is only one of several that a call on the way can run, how many; else 0
 * @param more so many others in the same transactions, each in another of those classes, that the branch didn't touch either
 */
data class CallInTransaction(val caller: MethodNode, val line: Int, val what: String, val startedBy: List<MethodNode>, val joins: Boolean = false, val classes: Int = 0, val more: Int = 0)

/**
 * Finds them on [flows], whose steps know the transaction they run in ([Boundaries]). Only the methods on the flows are read, each once, up to
 * [MOST_READ]. A way through a call that can run any of [FlowMap.MANY_CLASSES] or more classes says too little.
 */
internal class CallsInTransactions(private val read: (String) -> List<OutsideCall>) {

    private class Found(val caller: MethodNode, val call: OutsideCall, val changed: Boolean) {
        val startedBy = LinkedHashMap<String, MethodNode>()
        var joins = true
        var classes = Int.MAX_VALUE
    }

    private val found = LinkedHashMap<Triple<String, Int, String>, Found>()
    private val reading = HashMap<String, List<OutsideCall>>()

    fun on(flows: Collection<FlowStep>): List<CallInTransaction> {
        flows.forEach { visit(it, null, changed = false, classes = 0) }
        val sorted = found.values.sortedWith(compareBy({ it.caller.filePath.orEmpty() }, { it.call.line }, { it.call.what }))
        // hertzbeat sends a test message by any of 18 classes, with 25 such calls: one change above them is one hint
        val alike = sorted.filter { it.classes > 1 && !it.changed }.groupBy { it.startedBy.keys.toSet() to it.classes }.values.filter { it.size > ALIKE }
        val left = alike.flatMapTo(HashSet()) { it.drop(1) }
        val more = alike.associate { it.first() to it.size - 1 }
        return sorted.filter { it !in left }.map { CallInTransaction(it.caller, it.call.line, it.call.what, it.startedBy.values.toList(), it.joins, it.classes, more[it] ?: 0) }
    }

    /** [changed]: something is, from the start of the open transaction to [above]. [classes]: as in [CallInTransaction], on the same way. */
    private fun visit(step: FlowStep, above: FlowStep?, changed: Boolean, classes: Int) {
        val inside = step.boundary.inside
        val startsHere = above == null || inside !== above.boundary.inside
        val byCaller = above != null && inside.by?.key == above.method.key
        val here = step.change != null || if (startsHere) byCaller && above?.change != null else changed
        val oneOf = if (step.under.isEmpty()) 0 else step.under.minOf { one -> one.maxOfOrNull { it.classes } ?: 0 }
        val many = if (startsHere) oneOf.takeIf { byCaller } ?: 0 else maxOf(classes, oneOf)
        if (many < FlowMap.MANY_CLASSES && !step.method.outsideProject && (here && inside.open == Transaction.Open.YES || step.change != null)) {
            for (call in reading.getOrPut(step.method.key) { if (reading.size < MOST_READ) read(step.method.key) else emptyList() }) look(step, call, inside, here, many)
        }
        step.children.forEach { visit(it, step, here, many) }
    }

    private fun look(step: FlowStep, call: OutsideCall, inside: Transaction, changed: Boolean, classes: Int) {
        val at = Boundaries.enter(inside, Entering(setOf(call.way), null), step.method, step.method).inside
        val by = at.by ?: return
        // Started by the method's own code: only its own change counts
        if (at.open != Transaction.Open.YES || at.acrossServices || !(if (at === inside) changed else step.change != null)) return
        val known = found.getOrPut(Triple(step.method.filePath ?: step.method.key, call.line, call.what)) { Found(step.method, call, step.change != null) }
        known.startedBy.putIfAbsent(by.key, by)
        known.joins = known.joins && at.joins
        known.classes = minOf(known.classes, if (at === inside) classes else 0)
    }

    companion object {
        const val MOST_READ = 500

        /** So many calls that differ only in the class that runs are named one by one. */
        private const val ALIKE = 3
    }
}
