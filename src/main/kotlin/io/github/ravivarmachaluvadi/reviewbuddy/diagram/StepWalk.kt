package io.github.ravivarmachaluvadi.reviewbuddy.diagram

import io.github.ravivarmachaluvadi.reviewbuddy.graph.BlockKind
import io.github.ravivarmachaluvadi.reviewbuddy.graph.BlockSteps
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallPath
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallSequence
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallSequenceBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallSite
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Exit
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MethodNode
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SeqBlock
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SeqBranch
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SeqCall
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SeqEvent
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SeqSend
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind

/** What the reader presses in the step by step picture of "Flow from here" (phase 9). */
sealed interface StepPress {
    /** Draws the next call of the same method. */
    data object Next : StepPress

    /** Opens the call just drawn, and draws the first one in it. */
    data object Into : StepPress

    /** Leaves the method gone into, and draws the next call of its caller. */
    data object Return : StepPress

    data object Back : StepPress

    /** From the start again: only the method. */
    data object Again : StepPress

    /** The [way]-th of [StepNext.Question.ways]. */
    data class Choose(val way: Int) : StepPress
}

/** What comes after the last step drawn. */
sealed interface StepNext {
    data class Call(val path: CallPath) : StepNext

    /** The code goes one of several ways, and only the reader knows which. [site] is the condition's line, in [within]. [oneRuns]: these are implementations, and not conditions. */
    data class Question(val key: String, val ways: List<StepWay>, val site: CallSite, val within: MethodNode, val oneRuns: Boolean = false) : StepNext

    data class End(val text: String) : StepNext
}

/** One way of a [StepNext.Question]: the branch [index], or [NONE]. [full] is the label uncut. */
data class StepWay(val label: String, val full: String, val index: Int) {
    companion object {
        /** Past the block, with none of its branches. */
        const val NONE = -1
    }
}

/**
 * Where the reader is. Nothing of it names a place in the text, so it stays right while the code is edited elsewhere.
 *
 * @param trail the steps drawn, by their [CallPath]s
 * @param opened the calls gone into
 * @param chosen the way taken in a block, by [BlockSteps.key]
 * @param returned the calls left with Return, and after how many steps
 */
data class StepState(val trail: List<String> = emptyList(), val opened: Set<CallPath> = emptySet(), val chosen: Map<String, Int> = emptyMap(), val returned: Map<CallPath, Int> = emptyMap())

/** A method's calls, walked into where they are [opened] ([CallSequenceBuilder.steps]). */
class StepTree(val sequence: CallSequence, val opened: Set<CallPath>)

/**
 * Going through a method's calls step by step (phase 9): the picture holds only the steps taken, and only the ways chosen. Nothing in
 * here changes: a press gives a new one ([press]), and so does an edit of the code ([with]), which keeps the steps up to the first
 * that is no longer there.
 */
class StepRun private constructor(
    private val tree: StepTree,
    private val options: FromHereOptions,
    private val changes: Map<String, ChangeKind>,
    asked: StepState,
    private val before: List<StepState>,
    /** What the last press couldn't do, for the line above the picture. */
    val note: String?,
    private val visible: List<SeqEvent> = FlowFromHere.visible(tree.sequence.events, options, changes),
) {
    private val walk = StepWalk(tree.sequence.start, visible, asked)
    private val state: StepState get() = walk.settled

    /** What is drawn: calls, and blocks with the one branch taken. */
    val events: List<SeqEvent> get() = walk.drawn
    val sequence: CallSequence get() = tree.sequence.copy(events = events)
    val next: StepNext get() = walk.next
    val step: Int get() = state.trail.size

    /** The last step, if it is a call. */
    val last: SeqCall? get() = walk.last as? SeqCall
    val lastSite: CallSite? get() = when (val last = walk.last) {
        is SeqCall -> last.site
        is SeqSend -> last.site
        else -> null
    }

    /** The method whose code the last step stands in. */
    val within: MethodNode get() = walk.within

    /** The ways not taken just before the last step. */
    val otherWays: Int get() = walk.otherWays

    /** Conditions just before the last step that would have ended the method, and had nothing to draw: "if order == null (returns)". */
    val passed: List<String> get() = walk.passed
    val truncated: Boolean get() = tree.sequence.truncated

    /** Every call that has to be walked into for this and for going back. */
    val opened: Set<CallPath> get() = before.flatMapTo(HashSet(state.opened)) { it.opened }

    fun can(press: StepPress): Boolean = when (press) {
        StepPress.Next -> next is StepNext.Call
        StepPress.Into -> last.let { it != null && it.more && it.path !in state.opened }
        StepPress.Return -> walk.inside.isNotEmpty()
        StepPress.Back -> before.isNotEmpty()
        StepPress.Again -> state != StepState()
        is StepPress.Choose -> (next as? StepNext.Question)?.ways?.getOrNull(press.way) != null
    }

    /** What has to be walked into first, when [press] goes into a call that wasn't yet; else null. */
    fun opens(press: StepPress): Set<CallPath>? =
        if (press != StepPress.Into || !can(press) || last!!.path in tree.opened) null else opened + listOf(last!!.path)

    /** The same place in [tree], the code walked again. */
    fun with(tree: StepTree, options: FromHereOptions, changes: Map<String, ChangeKind>): StepRun = StepRun(tree, options, changes, state, before, note)

    fun press(press: StepPress): StepRun {
        if (!can(press)) return this
        return when (press) {
            StepPress.Next -> to(advanced(walk))
            StepPress.Into -> {
                val path = last!!.path
                val inside = StepWalk(tree.sequence.start, visible, state.copy(opened = state.opened + listOf(path)))
                if (path in inside.inside) to(advanced(inside)) else StepRun(tree, options, changes, state, before, "Nothing to show inside ${last!!.method.display}", visible)
            }
            StepPress.Return -> to(advanced(StepWalk(tree.sequence.start, visible, state.copy(returned = state.returned + (walk.inside.last() to step)))))
            StepPress.Again -> to(StepState())
            is StepPress.Choose -> {
                val question = next as StepNext.Question
                to(advanced(StepWalk(tree.sequence.start, visible, state.copy(chosen = state.chosen + (question.key to question.ways[press.way].index)))))
            }
            StepPress.Back -> back()
        }
    }

    /** What changed in the code may have taken steps away: then it goes back to the first place that looks different. */
    private fun back(): StepRun {
        for (i in before.indices.reversed()) {
            val earlier = StepRun(tree, options, changes, before[i], before.take(i), null, visible)
            if (i == 0 || earlier.state != state) return earlier
        }
        return this
    }

    private fun to(next: StepState) = StepRun(tree, options, changes, next, before + listOf(state), null, visible)

    /** With the next call drawn, if it is one. */
    private fun advanced(walk: StepWalk): StepState =
        walk.settled.let { if (walk.next is StepNext.Call) it.copy(trail = it.trail + StepWalk.name((walk.next as StepNext.Call).path)) else it }

    companion object {
        fun start(tree: StepTree, options: FromHereOptions, changes: Map<String, ChangeKind>): StepRun = StepRun(tree, options, changes, StepState(), emptyList(), null)
    }
}

/**
 * Runs through [events] as the code does, along the ways chosen, as far as the steps of [state] go. What comes then is [next].
 */
private class StepWalk(private val start: MethodNode, events: List<SeqEvent>, private val state: StepState) {

    /** Why the code after something doesn't run: [exit] leaves what has the id [to], or Return left the call [call]. */
    private class Left(val exit: Exit?, val to: Int = BlockSteps.METHOD, val call: CallPath? = null)

    val drawn = ArrayList<SeqEvent>()
    var next: StepNext = StepNext.End("End of the flow")
        private set
    var last: SeqEvent? = null
        private set
    private var lastIn: MethodNode = start
    var passed: List<String> = emptyList()
        private set
    var otherWays = 0
        private set

    /** The opened calls around what comes next, outer first. Empty at the end. */
    var inside: List<CallPath> = emptyList()
        private set

    private val frames = ArrayList<SeqCall>()
    private var stopped = false
    private var steps = 0
    private val used = HashMap<String, Int>()
    private val passing = ArrayList<String>()
    private var others = 0

    init {
        val left = run(events, drawn)
        if (!stopped) {
            if (left?.exit == Exit.THROW) next = StepNext.End("It ends here with an error")
            if (others > 0 || passing.isNotEmpty()) shown()
        }
    }

    /** [state] without what the code no longer has. */
    val settled: StepState = StepState(state.trail.take(steps), state.opened.filterTo(HashSet()) { name(it) in state.trail.take(steps) }, used, state.returned.filterValues { it <= steps })

    val within: MethodNode get() = lastIn

    private fun here(): MethodNode = frames.lastOrNull()?.method ?: start

    private fun shown() {
        passed = passing.toList()
        otherWays = others
        passing.clear()
        others = 0
    }

    private fun stop(at: StepNext) {
        stopped = true
        next = at
        inside = frames.map { it.path }
    }

    /** Whether the code of a call gone into stops here, because Return left it after this step. */
    private fun leaves(): Left? = frames.firstOrNull { call -> state.returned[call.path]?.let { steps >= it } == true }?.let { Left(null, call = it.path) }

    /** The code after an event that leaves, or after the last step, isn't run. */
    private fun run(events: List<SeqEvent>, out: MutableList<SeqEvent>): Left? {
        for (event in events) {
            val left = when (event) {
                is SeqCall -> call(event, out)
                is SeqSend -> leaves() ?: null.also { if (step(event, event.path)) out += event }
                is SeqBlock -> block(event, event.steps ?: BlockSteps(), out)
            }
            if (stopped) return null
            if (left != null) return left
        }
        return null
    }

    /** Takes the step [event], if the trail has it; else this is what comes next. */
    private fun step(event: SeqEvent, path: CallPath): Boolean {
        if (state.trail.getOrNull(steps) != name(path)) {
            stop(StepNext.Call(path))
            return false
        }
        steps++
        last = event
        lastIn = here()
        shown()
        return true
    }

    private fun call(call: SeqCall, out: MutableList<SeqEvent>): Left? {
        leaves()?.let { return it }
        if (!step(call, call.path)) return null
        if (call.path !in state.opened) {
            out += call.copy(inner = emptyList())
            return null
        }
        frames += call
        val inner = ArrayList<SeqEvent>()
        val left = run(call.inner, inner)
        frames.removeLast()
        out += call.copy(inner = inner, more = left?.call == call.path)
        return when {
            left == null -> null
            left.call != null -> left.takeIf { it.call != call.path }
            // Who sends a message doesn't hear of an error in its listener
            else -> left.takeIf { it.exit == Exit.THROW && call.message == null }
        }
    }

    private fun block(block: SeqBlock, steps: BlockSteps, out: MutableList<SeqEvent>): Left? = when (block.kind) {
        BlockKind.EXIT -> Left(steps.exit, steps.to)
        BlockKind.SCOPE -> run(block.branches.single().events, out).unless(steps.id)
        BlockKind.TRY -> attempt(block, steps, out)
        else -> if (steps.asks) fork(block, steps, out) else branch(block, 0, out).unless(steps.id)
    }

    /** An [Exit] that leaves only the block [id] has done so. */
    private fun Left?.unless(id: Int): Left? = this?.takeIf { it.call != null || it.exit == Exit.THROW || it.to != id }

    /** Runs the branch [index] of [block], which is then drawn with that branch alone. */
    private fun branch(block: SeqBlock, index: Int, out: MutableList<SeqEvent>): Left? {
        val inner = ArrayList<SeqEvent>()
        var at = index
        var left = run(block.branches[at].events, inner)
        // A `case` without a `break` runs on into the next one
        while (left == null && !stopped && block.branches[at].runsOn && at < block.branches.lastIndex) left = run(block.branches[++at].events, inner)
        FlowFromHere.tidy(SeqBlock(block.kind, block.branches.mapIndexed { i, it -> SeqBranch(it.label, if (i == index) inner else emptyList()) }))?.let(out::add)
        return left
    }

    private fun fork(block: SeqBlock, steps: BlockSteps, out: MutableList<SeqEvent>): Left? {
        if (block.branches.none { draws(it.events) }) return guard(block, steps)
        leaves()?.let { return it }
        val none = if (steps.complete) null else if (block.kind == BlockKind.OPT) "skip" else "none of these"
        val way = choice(block.branches, none, steps) ?: return null
        return if (way == StepWay.NONE) null else branch(block, way, out).unless(steps.id)
    }

    /** The way chosen among [branches] and [none]; null: it has to be asked first. */
    private fun choice(branches: List<SeqBranch>, none: String?, steps: BlockSteps): Int? {
        val oneOf = CallSequenceBuilder.ONE_OF
        val oneRuns = branches.first().label.startsWith(oneOf)
        val ways = branches.mapIndexed { i, branch -> StepWay(named(branch.label.removePrefix(oneOf), branch.events), named(branch.full.removePrefix(oneOf), branch.events), i) }
        val all = if (none == null) ways else if (none == NO_ERROR) listOf(StepWay(none, none, StepWay.NONE)) + ways else ways + StepWay(none, none, StepWay.NONE)
        val way = state.chosen[steps.key]?.takeIf { chosen -> all.any { it.index == chosen } }
        if (way == null) {
            stop(StepNext.Question(steps.key, all, steps.site, here(), oneRuns))
            return null
        }
        used[steps.key] = way
        others += all.size - 1
        return way
    }

    /** "if order == null (returns)", and "otherwise" for a bare `else`. */
    private fun named(label: String, events: List<SeqEvent>): String = label.ifEmpty { "otherwise" } + leaving(events)?.exit?.words?.let { " ($it)" }.orEmpty()

    /** With nothing to draw in any branch it isn't worth a question: the code goes on where it can, and what would have ended it is said. */
    private fun guard(block: SeqBlock, steps: BlockSteps): Left? {
        val ends = ArrayList<Left>()
        for (branch in block.branches) {
            val left = leaving(branch.events).unless(steps.id) ?: return null
            ends += left
            if (left.exit?.words != null) passing += named(branch.label, branch.events)
        }
        return if (steps.complete) ends.firstOrNull { it.exit != Exit.THROW } ?: ends.first() else null
    }

    /** `try`: what it tries, then a `catch` when the reader says so (or something was thrown), and the `finally` in any case. */
    private fun attempt(block: SeqBlock, steps: BlockSteps, out: MutableList<SeqEvent>): Left? {
        val catches = block.branches.drop(1).dropLast(1)
        var left = run(block.branches.first().events, out)
        if (stopped || left?.call != null) return left
        val thrown = left?.exit == Exit.THROW
        if (catches.isNotEmpty() && (thrown || catches.any { draws(it.events) })) {
            leaves()?.let { return it }
            val way = choice(catches, if (thrown) NOT_CAUGHT else NO_ERROR, steps) ?: return null
            if (way != StepWay.NONE) left = branch(SeqBlock(BlockKind.OPT, listOf(catches[way])), 0, out)
            if (stopped || left?.call != null) return left
        }
        val last = run(block.branches.last().events, out)
        return if (stopped) null else last ?: left
    }

    private fun draws(events: List<SeqEvent>): Boolean = events.any { it !is SeqBlock || it.branches.any { branch -> draws(branch.events) } }

    /** How [events] end, whatever happens; null: they may run to their end. */
    private fun leaving(events: List<SeqEvent>): Left? = events.firstNotNullOfOrNull { event ->
        val block = event as? SeqBlock ?: return@firstNotNullOfOrNull null
        val steps = block.steps ?: BlockSteps()
        when (block.kind) {
            BlockKind.EXIT -> Left(steps.exit, steps.to)
            BlockKind.SCOPE -> leaving(block.branches.single().events).unless(steps.id)
            BlockKind.TRY -> leaving(block.branches.last().events) ?: leaving(block.branches.first().events)?.takeIf { it.exit != Exit.THROW || block.branches.size == 2 }
            BlockKind.LOOP -> null
            else -> if (!steps.complete) null else block.branches.map { leaving(it.events).unless(steps.id) }.let { all -> if (all.all { it != null }) all.first() else null }
        }
    }

    companion object {
        private const val NO_ERROR = "no error"
        private const val NOT_CAUGHT = "not caught here"

        fun name(path: CallPath): String = path.joinToString("\n")
    }
}
