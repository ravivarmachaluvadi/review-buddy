package io.github.ravivarmachaluvadi.reviewbuddy.graph

/**
 * Whether a transaction is open where a piece of code runs, as far as the code tells (phase 8d).
 *
 * @param by the method that starts it, or [joins] one that may be open already
 * @param acrossServices as in [Around]
 */
data class Transaction(val open: Open, val by: MethodNode? = null, val joins: Boolean = false, val acrossServices: Boolean = false) {
    enum class Open { NO, YES, UNKNOWN }

    companion object {
        val NONE = Transaction(Open.NO)
        val UNKNOWN = Transaction(Open.UNKNOWN)
    }
}

/**
 * What changes on the way into a step: "starts a transaction", "in another thread"; empty [words] when nothing does.
 *
 * @param why the annotation that says so, and where it stands
 * @param inside the transaction the step's own code runs in
 */
data class Boundary(val words: String = "", val why: String = "", val inside: Transaction = Transaction.UNKNOWN) {
    val shown: String? get() = words.ifEmpty { null }

    companion object {
        val NOTHING = Boundary()
    }
}

/** What decides that: the [ways] of the calls to a step, and what Spring does [around] it. */
data class Entering(val ways: Set<CallWay>, val around: Around?)

/**
 * Follows the open transaction from step to step (phase 8d), by Spring's rules: it belongs to its thread, and what a method asks for counts
 * only when it is called on another object. Works on what is known already, and asks nothing about the code.
 */
object Boundaries {

    private const val STARTS = "starts a transaction"
    private const val IF_NONE = "$STARTS if none is open"
    private const val OWN = "in a transaction of its own"
    private const val THREAD = "in another thread"

    /** Where nothing of the project is open yet. A library may call from inside one, and so may who publishes an event. */
    private val NOTHING_OPEN = setOf(
        EntryPointKind.HTTP, EntryPointKind.GRAPHQL, EntryPointKind.GRPC, EntryPointKind.WEBSOCKET, EntryPointKind.AI_TOOL, EntryPointKind.KAFKA, EntryPointKind.RABBITMQ,
        EntryPointKind.ROCKETMQ, EntryPointKind.JMS, EntryPointKind.SQS, EntryPointKind.PULSAR, EntryPointKind.STREAM, EntryPointKind.SCHEDULED, EntryPointKind.QUARTZ,
        EntryPointKind.STARTUP, EntryPointKind.MAIN, EntryPointKind.EXCEPTION_HANDLER, EntryPointKind.BEAN,
    )

    /** Before [entryPoint]'s own method; null: who calls it isn't known. */
    fun before(entryPoint: EntryPoint?): Transaction = if (entryPoint?.kind in NOTHING_OPEN) Transaction.NONE else Transaction.UNKNOWN

    /** From code of [caller] that runs in [from] into [method]. With nothing known about the calls ([entering] null) all goes on as it was. */
    fun enter(from: Transaction, entering: Entering?, caller: MethodNode?, method: MethodNode): Boundary {
        if (entering == null) return Boundary(inside = from)
        val different = entering.ways.map { enter(from, it, entering.around, caller, method) }.distinct()
        if (different.size < 2) return different.firstOrNull() ?: Boundary(inside = from)
        // The caller has several calls to it, and it isn't known which one runs
        return Boundary(different.map { it.words }.distinct().singleOrNull().orEmpty(), inside = different.map { it.inside }.distinct().singleOrNull() ?: Transaction.UNKNOWN)
    }

    private fun enter(from: Transaction, way: CallWay, around: Around?, caller: MethodNode?, method: MethodNode): Boundary {
        var inside = from
        val words = ArrayList<String>()
        fun leave(to: Transaction, word: String?) {
            inside = to
            words.clear()
            word?.let(words::add)
        }
        for (runner in way.through) when (runner) {
            CallWay.Runner.THREAD -> leave(Transaction.NONE, THREAD)
            CallWay.Runner.AFTERWARDS -> leave(Transaction.NONE, "after the transaction")
            CallWay.Runner.LISTENER -> leave(Transaction.NONE, null)
            CallWay.Runner.SOMEBODY -> leave(Transaction.UNKNOWN, null)
            CallWay.Runner.TRANSACTION -> if (inside.open != Transaction.Open.YES) {
                inside = Transaction(Transaction.Open.YES, caller, joins = inside.open == Transaction.Open.UNKNOWN)
                words += "in a transaction"
            }
        }
        if (!way.proxied || around == null) return Boundary(words.joinToString(", "), inside = inside)
        // A listener's way says so already
        if (around.async) leave(Transaction.NONE, THREAD.takeIf { way.through.lastOrNull() != CallWay.Runner.LISTENER })
        val open = inside.open
        val starts = if (around.readOnly) "starts a read-only transaction" else STARTS
        when (around.asks) {
            Asks.ONE -> if (open != Transaction.Open.YES) {
                inside = Transaction(Transaction.Open.YES, method, joins = open == Transaction.Open.UNKNOWN, acrossServices = around.acrossServices)
                words += if (open == Transaction.Open.NO) starts else IF_NONE
            }
            Asks.ITS_OWN -> {
                inside = Transaction(Transaction.Open.YES, method, acrossServices = around.acrossServices || inside.acrossServices)
                words += if (open == Transaction.Open.NO) starts else OWN
            }
            Asks.NONE -> {
                inside = Transaction.NONE
                if (open == Transaction.Open.YES) words += "outside the transaction"
            }
            Asks.REACTIVE -> inside = Transaction.UNKNOWN
            Asks.NOTHING -> Unit
        }
        return Boundary(words.joinToString(", "), if (words.isEmpty()) "" else around.why, inside)
    }

    /** One word for the same step reached in [different] ways. Where one of them finds a transaction open and another doesn't, both are true. */
    fun words(different: Collection<String>): String {
        val each = different.distinct()
        return when {
            each.size < 2 -> each.firstOrNull().orEmpty()
            each.all { it.isEmpty() || it.startsWith("starts a ") } -> IF_NONE
            each.all { it == OWN || it.startsWith("starts a ") } -> OWN
            else -> ""
        }
    }

    /** The same step reached in [different] ways, as one. */
    fun either(different: List<Boundary>): Boundary {
        val each = different.distinct()
        return each.singleOrNull() ?: Boundary(words(each.map { it.words }), each.map { it.why }.distinct().singleOrNull().orEmpty(), each.map { it.inside }.distinct().singleOrNull() ?: Transaction.UNKNOWN)
    }

    /** [events], the calls of a private method that isn't drawn, as calls of the one that calls it by [hidden]: `pool.submit(() -> work(x))`. */
    fun through(hidden: Entering, events: List<SeqEvent>): List<SeqEvent> = if (hidden.ways.all { it.through.isEmpty() }) events else events.map { event ->
        when (event) {
            is SeqCall -> event.copy(entering = event.entering?.let { own -> own.copy(ways = hidden.ways.flatMap { outer -> own.ways.map { it.inside(outer) } }.toSet()) })
            is SeqBlock -> event.copy(branches = event.branches.map { it.copy(events = through(hidden, it.events)) })
            is SeqSend -> event
        }
    }

    /** The calls in [events], made by code of [caller] that runs in [from], with what changes on the way into each. */
    fun mark(events: List<SeqEvent>, from: Transaction, caller: MethodNode): List<SeqEvent> = events.map { event ->
        when (event) {
            is SeqCall -> enter(from, event.entering, caller, event.method).let { event.copy(boundary = it, inner = mark(event.inner, it.inside, event.method)) }
            is SeqBlock -> event.copy(branches = event.branches.map { it.copy(events = mark(it.events, from, caller)) })
            is SeqSend -> event
        }
    }
}
