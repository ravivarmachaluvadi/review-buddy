package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiReference
import com.intellij.psi.PsiReferenceExpression
import java.util.IdentityHashMap
import java.util.PriorityQueue

/**
 * Finds every way that leads to a method (phase 7g, "How work gets here"). [CallGraphBuilder.callersUp], which the Flows tab
 * uses, keeps one shortest path for each entry point; here two ways from one entry point are two.
 *
 * - The callers are [CallGraphBuilder]'s: main code only (for a method in test code: test code too), through interfaces,
 *   field initializers and constructors, and only calls that can run this version of the method ([CallTargets.mayRun]).
 * - A way starts at an entry point, or at code nothing calls. An entry point that code calls as well has both ways.
 * - A listener has the ways of the code that sends to it as well (phase 7c, [MessageLinks]), marked as by message.
 * - No method is twice on one way, unless it runs on two objects that can't be the same one: an engine's inherited `build` that
 *   sets up another kind of engine, with the same `build` (phase 7m). Methods that only call each other are one way "called only in a circle".
 * - Limits, each said where it applies: [maxCalls] on one way, [maxMethods] whose callers are looked up (nearest first),
 *   [shown] ways returned, [counted] ways counted.
 *
 * Call [find] inside a read action, in smart mode.
 */
class WayFinder(
    private val project: Project,
    private val maxCalls: Int = MAX_CALLS,
    private val maxMethods: Int = GraphLimits.MOST_METHODS,
    private val shown: Int = SHOWN,
    private val counted: Int = COUNTED,
) {

    fun find(method: PsiMethod): Ways = Search(method).ways()

    /** Code on the way up, on one object ([Receivers], phase 7k), once its callers are looked up. [end]: why no way goes on above it. */
    private class Found(val code: CallGraphBuilder.Code, val self: Receivers.Self?, val calls: Int, val kept: Boolean = false) {
        val state = CallGraphBuilder.keyOn(code.node.key, self?.id.orEmpty())
        var lookedUp = false
        var entries: List<Pair<EntryPoint, CallGraphBuilder.Code>> = emptyList()
        var callers: List<CallGraphBuilder.Reaching> = emptyList()
        var end: CallerWalk? = null

        /** It ends here only for this object: on another one the same method is called, and that way is listed. */
        var goesOnElsewhere = false
    }

    /** A way being walked up: [found], called by nothing yet, and the rest of the way down from it. */
    private class Step(val found: Found, val caller: CallGraphBuilder.Reaching?, val down: Step?) {
        val calls: Int = if (down == null) 0 else down.calls + 1
        fun has(key: String, self: Receivers.Self? = null): Boolean =
            generateSequence(this) { it.down }.any { it.found.code.node.key == key && Receivers.canBeSame(it.found.self, self) }
    }

    /** A whole way: from [top], or from [entry]'s own method when that serves [top]'s mapping (an interface's). */
    private class Whole(val top: Step, val entry: Pair<EntryPoint, CallGraphBuilder.Code>?, val stop: Stop?) {
        val served = entry?.second?.takeIf { it.node.key != top.found.code.node.key }
        val length = top.calls + if (served != null) 1 else 0
        val text = (listOfNotNull(entry?.first?.label, served?.node?.display) + generateSequence(top) { it.down }.map { it.found.code.node.display }).joinToString("\n")
    }

    /** Why a way without an entry point starts where it does. */
    private enum class Stop { END, CUT, NOT_LOOKED_UP, CIRCLE }

    private inner class Search(method: PsiMethod) {
        private val startsInTest = ProjectCode.isTest(method)
        private val graph = CallGraphBuilder(project, GraphLimits(), startsInTest, then = null)
        private val withTests by lazy { CallGraphBuilder(project, withTests = true) }
        private val start = CallGraphBuilder.MethodCode(method)
        private val found = LinkedHashMap<String, Found>()
        private var searchCut = false
        private val searchStopped = "the search stopped after $maxMethods ${if (maxMethods == 1) "method" else "methods"}"

        /** The calls drawn, by caller and the object it is on: most ways share most of their calls. */
        private val callsDown = IdentityHashMap<CallGraphBuilder.Reaching, HashMap<String, Pair<WayCall, Receivers.Self?>>>()

        fun ways(): Ways {
            lookUp()
            val onward = found.values.filter { it.callers.isNotEmpty() }.mapTo(HashSet()) { it.code.node.key }
            for (at in found.values) at.goesOnElsewhere = at.end?.elsewhere?.isNotEmpty() == true && at.code.node.key in onward
            val toEntry = distances { it.entries.isNotEmpty() }
            val toStart = distances { !it.lookedUp || it.end != null && !it.goesOnElsewhere || it.entries.isNotEmpty() || it.calls == maxCalls }
            val whole = ArrayList<Whole>()
            val uncounted = !walk(toEntry, toStart, whole)
            val sorted = whole.sortedWith(compareBy({ it.entry == null }, { it.length }, { it.text }, { way -> generateSequence(way.top) { it.down }.joinToString("\n") { it.found.code.node.key } }))
            val kept = sorted.take(shown)
            val entries = found.values.flatMap { it.entries }
            return Ways(
                kept.map(::way),
                more = sorted.size - kept.size,
                uncounted = uncounted,
                searchCut = searchCut,
                entryLabels = entries.map { it.first.label }.distinct(),
                isEntry = found.values.first().entries.any { it.second.node.key == start.node.key },
                why = if (entries.isEmpty()) why(whole) else "",
                sentBy = found.values.first().callers.map { it.caller }.filter { it.message != null }.map { it.code.node.display }.distinct(),
                isEvent = found.values.first().callers.any { it.caller.message?.event == true },
                searchStopped = searchStopped,
            )
        }

        /** Looks up the callers, level by level, so that what the limit leaves out is the farthest. */
        private fun lookUp() {
            Found(start, null, 0).let { found[it.state] = it }
            val queue = ArrayDeque(found.values)
            val looked = HashSet<String>()
            while (queue.isNotEmpty()) {
                ProgressManager.checkCanceled()
                val current = queue.removeFirst()
                if (looked.size == maxMethods && current.code.node.key !in looked) {
                    searchCut = true
                    return
                }
                looked += current.code.node.key
                read(current)
                if (current.calls == maxCalls) continue
                for (caller in current.callers) {
                    val next = Found(caller.caller.code, caller.self, current.calls + 1, graph.isKept(caller.caller))
                    if (next.state !in found) found[next.state] = next.also(queue::add)
                }
            }
        }

        private fun read(current: Found) {
            current.lookedUp = true
            val code = current.code
            if (code is CallGraphBuilder.InitCode && code.isStatic) {
                val name = listOf(code.cls.name.orEmpty())
                current.end = if (current.kept) walkOf(code).copy(kept = name) else walkOf(code, loaded = name)
                return
            }
            if (code is CallGraphBuilder.MethodCode) {
                current.entries = EntryPointDetector.servedBy(code.method).map { (entryPoint, controller) -> entryPoint to CallGraphBuilder.MethodCode(controller) }
                    .ifEmpty { listOfNotNull(EntryPointDetector.detect(code.method)?.let { it.on(current.self) to code }) }
            }
            val callers = graph.callers(code).let { calls -> calls + graph.senders(code).filter { sender -> calls.none { it.code.node.key == sender.code.node.key } } }
            current.callers = graph.reaching(code, current.self, callers)
            if (current.callers.isNotEmpty() || current.entries.isNotEmpty()) return
            if (callers.isNotEmpty()) {
                current.end = walkOf(code).copy(elsewhere = listOf(graph.inFull(code)))
                return
            }
            when (val top = graph.topOf(code)) {
                is CallGraphBuilder.Top.Library -> current.entries = listOf(top.entryPoint to code)
                is CallGraphBuilder.Top.NeverCreated -> current.end = walkOf(code, never = listOf(top.cls))
                is CallGraphBuilder.Top.Created -> current.end = walkOf(code, uncreated = listOf(top.cls))
                CallGraphBuilder.Top.Dynamic -> current.end = walkOf(code, tops = listOf(graph.inFull(code)))
            }
        }

        private fun walkOf(
            code: CallGraphBuilder.Code,
            tops: List<MethodNode> = emptyList(),
            uncreated: List<String> = emptyList(),
            loaded: List<String> = emptyList(),
            never: List<String> = emptyList(),
        ) = CallerWalk(code.node, emptyList(), tops, cutAtDepth = false, uncreated, loaded, never)

        private fun stateOf(caller: CallGraphBuilder.Reaching) = CallGraphBuilder.keyOn(caller.caller.code.node.key, caller.self?.id.orEmpty())

        /** How many calls above each code the nearest one is where a way can start, by [startsAt]. Without a number: none is. */
        private fun distances(startsAt: (Found) -> Boolean): Map<String, Int> {
            val calls = HashMap<String, MutableList<String>>()
            found.forEach { (key, at) -> at.callers.forEach { calls.getOrPut(stateOf(it)) { ArrayList() } += key } }
            val distances = found.filterValues(startsAt).keys.associateWithTo(HashMap()) { 0 }
            val queue = ArrayDeque(distances.keys)
            while (queue.isNotEmpty()) {
                val key = queue.removeFirst()
                for (called in calls[key].orEmpty()) if (distances.putIfAbsent(called, distances.getValue(key) + 1) == null) queue += called
            }
            return distances
        }

        /**
         * Every way into [whole]: those that can reach an entry point first, then the shortest. It heads for the nearest start
         * ([toEntry], [toStart]), so that it finds whole ways at once where ways cross again and again. Code no way can start
         * above only leads into a circle. False when it stopped before the last way.
         */
        private fun walk(toEntry: Map<String, Int>, toStart: Map<String, Int>, whole: MutableList<Whole>): Boolean {
            val leading = toStart.keys
            fun left(step: Step) = step.found.state.let { toEntry[it] ?: toStart[it] ?: 0 }
            var made = 0
            val queue = PriorityQueue<Pair<Int, Step>>(
                compareBy({ (_, step) -> step.found.state !in toEntry }, { (_, step) -> step.calls + left(step) }, { (_, step) -> -step.calls }, { it.first }),
            )
            queue += made++ to Step(found.values.first(), null, null)
            var walked = 0
            while (queue.isNotEmpty()) {
                ProgressManager.checkCanceled()
                if (whole.size >= counted || walked++ >= MAX_STEPS || queue.size >= MAX_STEPS) return false
                val step = queue.remove().second
                val at = step.found
                at.entries.filterNot { (_, code) -> code.node.key != at.code.node.key && step.has(code.node.key) }.mapTo(whole) { Whole(step, it, null) }
                val on = at.callers.filterNot { step.has(it.caller.code.node.key, it.self) }
                when {
                    !at.lookedUp -> if (step.down != null) whole += Whole(step, null, Stop.NOT_LOOKED_UP)
                    at.end != null -> if (step.down != null && !at.goesOnElsewhere) whole += Whole(step, null, Stop.END)
                    on.isEmpty() -> if (at.state !in leading && step.down != null) whole += Whole(step, null, Stop.CIRCLE)
                    step.calls >= maxCalls -> if (at.entries.isEmpty()) whole += Whole(step, null, Stop.CUT)
                    else -> {
                        val out = at.state in leading
                        on.filter { !out || stateOf(it) in leading }.mapTo(queue) { made++ to Step(found.getValue(stateOf(it)), it, step) }
                    }
                }
            }
            return true
        }

        private fun way(whole: Whole): Way {
            val steps = generateSequence(whole.top) { it.down }.toList()
            val served = listOfNotNull(whole.served)
            var self: Receivers.Self? = null // from the entry point down
            val calls = steps.mapNotNull { step ->
                val called = step.down?.found?.code ?: return@mapNotNull null
                val caller = step.caller!!
                val (call, below) = callsDown.getOrPut(caller) { HashMap() }
                    .getOrPut(self?.id.orEmpty()) { call(caller.caller, called, self) to graph.objectBelow(caller.caller, called, self) }
                self = below
                call
            }
            return Way(
                whole.entry?.first,
                served.map { it.node } + steps.map { it.found.code.node },
                served.map { WayCall(CallSite(null, null)) } + calls,
                whole.stop?.let { reason(whole.top.found, it) },
                (whole.served ?: steps.first().found.code).let { Entering(setOf(CallGraphBuilder.firstWay(it)), around(it)) },
            )
        }

        private fun around(code: CallGraphBuilder.Code): Around? = (code as? CallGraphBuilder.MethodCode)?.let { Transactions.around(it.method) }

        /** One call for each step, the first written; when the method has more calls of the next one, [WayCall.under] speaks for them all. */
        private fun call(caller: CallGraphBuilder.Caller, called: CallGraphBuilder.Code, self: Receivers.Self?): WayCall {
            val entering = Entering(graph.waysOf(caller).toSet(), around(called))
            val written = caller.references.firstOrNull { it != null } ?: return WayCall(CallSite(null, null), entering = entering)
            // `publisher.publishEvent(paid)`, or `paid.forEach(publisher::publishEvent)`
            val name = (written as? PsiMethodCallExpression)?.methodExpression ?: written as? PsiReferenceExpression
            if (caller.message != null) return WayCall(CallSequenceBuilder.siteOf(name?.referenceNameElement ?: written), under = Conditions.together(graph.conditions(caller, called)), message = caller.message, entering = entering)
            val target = (written as? PsiReference)?.resolve() as? PsiMethod
            return WayCall(CallSequenceBuilder.siteOf(written), target?.let(ClientChains::isRemote) == true, Conditions.together(graph.conditions(caller, called, self)), entering = entering)
        }

        private fun reason(top: Found, stop: Stop): String = when (stop) {
            Stop.CUT -> "goes on above, not followed past $maxCalls calls"
            Stop.NOT_LOOKED_UP -> "its callers weren't looked up"
            Stop.CIRCLE -> CIRCLE
            Stop.END -> when {
                startsInTest && ProjectCode.isTest(top.code.element) -> "test code"
                onlyTests(top) -> listOfNotNull("only tests call ${graph.inFull(top.code).display}", NoEntryPoint.named(listOf(end(top)))).joinToString("; ")
                else -> NoEntryPoint.why(listOf(end(top)), maxCalls)
            }
        }

        /** Where [top] ends, with the calls that may be in code nobody reads. A search too. */
        private fun end(top: Found): CallerWalk = top.end!!.let { end ->
            val dynamic = listOf(top.code).filter { end.dynamicTops.isNotEmpty() }
            end.copy(unread = graph.unread(dynamic, end.uncreated), marks = graph.marks(dynamic), named = graph.named(dynamic))
        }

        /** Tests call [top] and nothing else can: no library, no code nobody reads, no function in static code, no main code on another object. Searches: only asked for what is shown. */
        private fun onlyTests(top: Found): Boolean {
            val end = top.end?.takeIf { !startsInTest && it.loadedClasses.isEmpty() && it.kept.isEmpty() && it.elsewhere.isEmpty() } ?: return false
            return withTests.callers(top.code).isNotEmpty() && graph.unread(listOf(top.code), end.uncreated).isEmpty()
        }

        /** With no entry point on any way: the reasons, each once, for the first [shown] ends. */
        private fun why(whole: List<Whole>): String {
            val ends = found.values.filter { it.end != null }.take(shown)
            val (tested, others) = ends.partition(::onlyTests)
            return listOfNotNull(
                others.takeIf { it.isNotEmpty() }?.let { left -> NoEntryPoint.why(left.map(::end), maxCalls) },
                tested.takeIf { it.isNotEmpty() }?.let { left -> listOfNotNull("only tests call ${left.joinToString(", ") { graph.inFull(it.code).display }}", NoEntryPoint.named(left.map(::end))).joinToString("; ") },
                CIRCLE.takeIf { whole.any { it.stop == Stop.CIRCLE } },
                "${NoEntryPoint.PAST_LIMIT} $maxCalls calls".takeIf { whole.any { it.stop == Stop.CUT } },
                searchStopped.takeIf { searchCut },
            ).joinToString("; ")
        }
    }

    companion object {
        const val MAX_CALLS = 20
        const val SHOWN = 50
        const val COUNTED = 1000

        /** Where the walk gives up on code whose ways cross again and again. */
        private const val MAX_STEPS = 50_000

        private const val CIRCLE = "called only in a circle"
    }
}
