package io.github.ravivarmachaluvadi.reviewbuddy.graph

/**
 * Whether a transaction is open where a piece of code runs, as far as the code tells (phase 8d).
 *
 * @param by the method that starts it, or [joins] one that may be open already
 * @param acrossServices as in [Around]
 */
data class Transaction(val open: Open, val by: MethodNode? = null, val joins: Boolean = false, val acrossServices: Boolean = false) {
    enum class Open {
        NO, YES, UNKNOWN,

        /**
         * It is committed or rolled back, but Spring clears it away only after those it tells about that: `afterCommit`, and listeners after the
         * commit. Who asks for one there joins it, and nothing commits what is saved then. Tried with Spring 5.3, 6.2 and 7.0, as the two below.
         */
        OVER,

        /** Over too, and all listeners are told: who listens to the end of a transaction no longer hears an event that is published now. */
        TOLD,

        /** The same, but a method has asked for one again: Spring tells listeners that it has ended, and not that it was committed. */
        JOINED,
        ;

        val isOver: Boolean get() = this == OVER || this == TOLD || this == JOINED
    }

    companion object {
        val NONE = Transaction(Open.NO)
        val OVER = Transaction(Open.OVER)
        val TOLD = Transaction(Open.TOLD)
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

    /** "starts a transaction: @Transactional on the method", for whoever points at it. */
    val full: String? get() = shown?.let { if (why.isEmpty()) it else "$it: $why" }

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
    private const val AFTERWARDS = "after the transaction"
    private const val UNHEARD = "heard only in a transaction, and none is seen"
    private const val WHY_UNHEARD = "Spring leaves the listener out when no transaction is open, unless it says fallbackExecution = true. Transactions set up in XML or by a pointcut aren't seen"
    private const val TOO_LATE = "not heard, the transaction is over by then"
    private const val WHY_TOO_LATE = "The event is published after the commit, when Spring has told the listeners already. It leaves this one out, without an error. A method with REQUIRES_NEW that publishes it, or a plain @EventListener here, cures that"
    private const val IN_FINISHED = "in the finished transaction"
    private const val NONE_STARTED = ". The old transaction isn't cleared away yet, so none is started, and what is saved here may be lost. REQUIRES_NEW starts one"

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
        val listener = way.through.lastOrNull().takeIf { it == CallWay.Runner.LISTENER || it == CallWay.Runner.LATE_LISTENER }
        for (runner in way.through.dropLast(if (listener == null) 0 else 1) + listOf(null) + listOfNotNull(listener)) when (runner) {
            // Where the event is published
            null -> way.waiting?.let { unheard(it, inside.open) }?.let { return it }
            CallWay.Runner.THREAD -> leave(Transaction.NONE, THREAD)
            CallWay.Runner.AFTER_COMMIT -> leave(Transaction.OVER, AFTERWARDS)
            CallWay.Runner.AFTERWARDS -> leave(Transaction.TOLD, AFTERWARDS)
            CallWay.Runner.LISTENER -> leave(Transaction.NONE, null)
            CallWay.Runner.LATE_LISTENER -> leave(if (inside.open == Transaction.Open.YES || inside.open.isOver || way.waiting?.orAtOnce == false) Transaction.TOLD else inside.copy(by = null), null)
            CallWay.Runner.SOMEBODY -> leave(Transaction.UNKNOWN, null)
            CallWay.Runner.TRANSACTION -> if (inside.open.isOver) {
                inside = joined(inside)
                words += IN_FINISHED
            } else if (inside.open != Transaction.Open.YES) {
                inside = Transaction(Transaction.Open.YES, caller, joins = inside.open == Transaction.Open.UNKNOWN)
                words += "in a transaction"
            }
        }
        if (!way.proxied || around == null) return Boundary(words.joinToString(", "), inside = inside)
        // A listener's way says so already
        if (around.async) leave(Transaction.NONE, THREAD.takeIf { way.through.lastOrNull() != CallWay.Runner.LISTENER })
        val open = inside.open
        var why = around.why
        val starts = if (around.readOnly) "starts a read-only transaction" else STARTS
        when (around.asks) {
            Asks.ONE -> if (open.isOver) {
                inside = joined(inside)
                words += IN_FINISHED
                why += NONE_STARTED
            } else if (open != Transaction.Open.YES) {
                inside = Transaction(Transaction.Open.YES, method, joins = open == Transaction.Open.UNKNOWN, acrossServices = around.acrossServices)
                words += if (open == Transaction.Open.NO) starts else IF_NONE
            }
            Asks.ITS_OWN -> {
                inside = Transaction(Transaction.Open.YES, method, acrossServices = around.acrossServices || inside.acrossServices)
                words += if (open == Transaction.Open.NO || open.isOver) starts else OWN
            }
            Asks.NONE -> {
                inside = Transaction.NONE
                if (open == Transaction.Open.YES) words += "outside the transaction"
            }
            Asks.REACTIVE -> inside = Transaction.UNKNOWN
            Asks.NOTHING -> Unit
        }
        return Boundary(words.joinToString(", "), if (words.isEmpty()) "" else why, inside)
    }

    private fun joined(finished: Transaction): Transaction = if (finished.open == Transaction.Open.TOLD) finished.copy(open = Transaction.Open.JOINED) else finished

    /** What is said of a listener that is [waiting], and doesn't hear an event published where the transaction is [open]; null: it does, or may. */
    private fun unheard(waiting: Waiting, open: Transaction.Open): Boundary? {
        val isHeard = when (open) {
            Transaction.Open.YES, Transaction.Open.UNKNOWN -> true
            Transaction.Open.NO, Transaction.Open.TOLD -> waiting.orAtOnce
            Transaction.Open.OVER -> waiting.phase == Phase.AFTER_COMMIT || waiting.phase == Phase.AFTER_COMPLETION
            Transaction.Open.JOINED -> waiting.phase == Phase.BEFORE_COMMIT || waiting.phase == Phase.AFTER_COMPLETION
        }
        return if (isHeard) null else if (open == Transaction.Open.NO) Boundary(UNHEARD, WHY_UNHEARD) else Boundary(TOO_LATE, WHY_TOO_LATE)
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
