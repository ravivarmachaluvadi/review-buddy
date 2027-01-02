package io.github.ravivarmachaluvadi.reviewbuddy.graph

/**
 * One call on a [Way]: where it is written (unknown for one Java makes by itself), whether it crosses the network, and when it
 * runs. With a [message] it is no call: the message sent there is what the next method listens to (phase 7c). [entering]: how it gets there (phase 8d).
 */
data class WayCall(val site: CallSite, val remote: Boolean = false, val under: List<Condition> = emptyList(), val message: MessageName? = null, val entering: Entering? = null)

/**
 * One way work gets to a method (phase 7g), from where it starts down to the method.
 *
 * @param entryPoint where outside work enters; null when no entry point is known, and then [reason] says why
 * @param methods from the first method (the entry point's, or the one nothing calls) to the method picked; one is there twice only when it runs on two different objects
 * @param calls `calls[i]` is the call from `methods[i]` to `methods[i + 1]`
 * @param entering how work gets to the first method (phase 8d)
 */
data class Way(val entryPoint: EntryPoint?, val methods: List<MethodNode>, val calls: List<WayCall>, val reason: String? = null, val entering: Entering? = null) {

    /** The same way found again after an edit, although lines have moved. */
    val id: String get() = (listOf(entryPoint?.label.orEmpty()) + methods.map { it.key }).joinToString("\n")
}

/**
 * All ways to a method, those from an entry point first, the shortest first.
 *
 * @param more how many ways were found and aren't in [ways]
 * @param uncounted there are more than that: the counting stopped
 * @param searchCut not every caller was looked up, so ways can be missing; [searchStopped] says after how many
 * @param entryLabels the entry points on all ways found, those of [ways] and the others, each once
 * @param isEntry the method picked is an entry point itself
 * @param why with no entry point: the reasons, for the line above the diagram
 * @param sentBy for a listener, the methods that send what it listens to, each once (phase 7c); [isEvent]: that is an application's own event
 */
data class Ways(
    val ways: List<Way>,
    val more: Int = 0,
    val uncounted: Boolean = false,
    val searchCut: Boolean = false,
    val entryLabels: List<String> = emptyList(),
    val isEntry: Boolean = false,
    val why: String = "",
    val searchStopped: String = "",
    val sentBy: List<String> = emptyList(),
    val isEvent: Boolean = false,
) {
    /** One row for each way: "POST /orders > OrderController.create > placeOrder". Two that would read the same get their parameters. */
    fun rows(): List<String> {
        val plain = ways.map { row(it) { method -> method.display } }
        val twice = plain.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        return plain.mapIndexed { i, row -> (if (row in twice) row(ways[i], ::withParameters) else row) + (ways[i].reason?.let { " · $it" } ?: "") }
    }

    /** What the list doesn't show, for its last row; null when it shows everything. */
    fun rest(): String? = listOfNotNull(
        when {
            uncounted -> "and more than $more more"
            more > 0 -> "and $more more"
            else -> null
        },
        if (searchCut) "$searchStopped: there may be more ways" else null,
    ).joinToString("; ").ifEmpty { null }

    private fun row(way: Way, name: (MethodNode) -> String): String {
        val last = name(way.methods.last()).let { if (it.startsWith("new ")) it else it.substringAfter('.') }
        val steps = (way.methods.dropLast(1).map(name) + last).mapIndexed { i, step -> if (i == 0) step else way.calls[i - 1].message?.let { "${it.kind}: $step" } ?: step }
        return (listOfNotNull(way.entryPoint?.label) + steps).joinToString(" > ")
    }

    /** `Two.go(int)`, for the method keyed `shop.Two#go(int)`. */
    private fun withParameters(method: MethodNode): String =
        if ('(' in method.key) method.display + "(" + method.key.substringAfter('(') else method.display
}
