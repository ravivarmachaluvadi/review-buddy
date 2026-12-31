package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiMethod
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.EditGroup
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.CompareScope
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberLocator
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import io.github.ravivarmachaluvadi.reviewbuddy.psi.byKey
import io.github.ravivarmachaluvadi.reviewbuddy.psi.readPsiInSmartMode
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperLinks
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperStatement
import java.nio.file.Path

/**
 * One method in a flow's tree. [change] is null for an unchanged step on the way to a changed method.
 *
 * @param removed on a Modified or Signature-changed step, the calls its base version made that it no longer makes
 * @param newCall this step is a call its parent (Modified or Signature-changed) didn't make on the base; never set on an
 *   Added method, which every call to is new
 * @param under when its parent calls it (phase 7d): one list of conditions, outer first, for each different set of them; an
 *   empty list is a call that always runs. Empty when no call is written there, as for an SQL step under its mapper method
 * @param byMessage its parent doesn't call it but sends a message it listens to (phase 7c)
 * @param sends the messages it sends to no listener that is known; only looked for where the calls it makes are
 * @param more it calls code of the project that isn't shown: the walk down ends here (phase 7j)
 * @param cut what it calls isn't shown here, because the flow is too large (phase 7p)
 * @param boundary what changes on the way into it: a transaction starts, another thread takes over (phase 8d)
 */
data class FlowStep(
    val method: MethodNode,
    val change: ChangeKind?,
    val children: List<FlowStep>,
    val removed: List<RemovedCall> = emptyList(),
    val newCall: Boolean = false,
    val under: List<List<Condition>> = emptyList(),
    val byMessage: MessageName? = null,
    val sends: List<UnlinkedSend> = emptyList(),
    val more: Boolean = false,
    val cut: Boolean = false,
    val boundary: Boundary = Boundary.NOTHING,
)

/** Calls [each] for this step and all below it, top to bottom. */
internal fun FlowStep.visitAll(each: (FlowStep) -> Unit) {
    each(this)
    children.forEach { it.visitAll(each) }
}

/** The branch changed this step or one below it. */
internal fun FlowStep.hasChange(): Boolean = change != null || children.any { it.hasChange() }

/** Keys of the changed methods and SQL statements in the tree, top to bottom, each once. */
internal fun FlowStep.changedKeys(): Set<String> = LinkedHashSet<String>().also { keys -> visitAll { if (it.change != null) keys += it.method.key } }

/**
 * Everything one entry point reaches that this branch changed. [root] is the entry point's own method.
 *
 * @param implementations a changed method with no body on this flow (an interface's, or an abstract one) whose only
 *   implementation in the project's main code is on this flow too: its key → the implementation's key. The diagrams
 *   draw the two as one box (phase 4i-3); the Flows tab, the Tour and the ticks keep both
 */
data class Flow(val entryPoint: EntryPoint, val root: FlowStep, val implementations: Map<String, String> = emptyMap())

enum class ReadingSection(val title: String) { FLOW("On a flow"), NO_FLOW("Not on any flow"), TESTS("Tests") }

/**
 * One changed member in the suggested reading order.
 *
 * @param path the file it's in, relative to the repository (as in the change map)
 * @param flow the label of the flow it's read with; null outside [ReadingSection.FLOW]
 * @param note why it's on no flow, e.g. "may be called dynamically (nothing in the code calls OrderEvents.on)"
 */
data class ReadingItem(val member: ChangedMember, val path: String, val section: ReadingSection, val flow: String?, val note: String?)

/**
 * @param removedCalls the calls each changed member (main code and tests, on a flow or not) no longer makes, by member
 *   key; a member that lost none isn't listed
 * @param leftOut for an older commit, how many of today's calls aren't followed because the commit didn't have them, or that
 *   can't be told (phase 7b, [CodeAtCommit])
 * @param offFlow each changed main-code method on no flow, by member key, with the calls it makes as steps (phase 6a). Not
 *   the deleted ones
 * @param farther how many changed methods on a flow have callers farther up than the walk goes ([followed] calls), so that more entry
 *   points may reach them (phase 7j)
 * @param notRead the code whose calls and changes aren't known, a line each ([NotRead], phase 7m)
 * @param callsInTransactions calls to other services while a transaction is open that a change of the branch has to do with (phase 8d)
 */
data class FlowMap(
    val flows: List<Flow>,
    val readingOrder: List<ReadingItem>,
    val effort: EffortScore,
    val removedCalls: Map<String, List<RemovedCall>> = emptyMap(),
    val offFlow: Map<String, FlowStep> = emptyMap(),
    val leftOut: Int = 0,
    val farther: Int = 0,
    val followed: Int = GraphLimits.CALLER_DEPTH,
    val notRead: List<String> = emptyList(),
    val callsInTransactions: List<CallInTransaction> = emptyList(),
) {
    /**
     * The flows whose changes are all behind a call that can run any of [MANY_CLASSES] or more classes, and the methods that call so, the
     * most frequent first (phase 7m): in an application that hands each action to one `execute(Command)`, every entry point leads to every change.
     */
    val guessed: Pair<Int, List<String>> by lazy {
        val callers = HashMap<String, Int>()
        /** Whether a change is reached without such a call; [at] gets the calls passed over. */
        fun sure(step: FlowStep, at: MutableSet<String>): Boolean = step.children.any { child ->
            val open = child.under.isNotEmpty() && child.under.all { one -> one.any { it.classes >= MANY_CLASSES } }
            if (open) at += step.method.display
            !open && (child.change != null || sure(child, at))
        }
        val unsure = flows.count { flow ->
            val at = LinkedHashSet<String>()
            (flow.root.change == null && !sure(flow.root, at) && at.isNotEmpty()).also { if (it) at.forEach { name -> callers.merge(name, 1, Int::plus) } }
        }
        unsure to callers.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }).map { it.key }
    }

    /** By member key. Of a class moved to another module, the member that is there now; of two that are there, the one read first. */
    val itemByKey: Map<String, ReadingItem> by lazy { readingOrder.asReversed().byKey { it.member } }

    internal companion object {
        const val MANY_CLASSES = 20
    }
}

/**
 * Turns a branch's changed methods into flows, a reading order and an effort score.
 *
 * Flows: each changed method in main code is walked up to the entry points that reach it. All the paths from one entry
 * point make one tree: entry point → steps → changed methods, and under each changed method what it calls. A changed SQL
 * statement of a mapper XML file (phase 4f-2) is walked up from its mapper interface method, and its path ends with it as
 * an SQL step ([MethodNode.sql]); a changed `<sql>` fragment's path ends statement that includes it → fragment.
 *
 * Reading order: flows that reach the most changed methods first; inside a flow, top to bottom, so callers come before
 * the methods they call, and the steps under one method in the order it runs them (phase 4h-2). Each member is listed once. Then main-code changes on no flow, with the reason, then tests.
 * Whitespace-only (Mechanical) changes are left out.
 */
class FlowBuilder(private val project: Project, private val limits: GraphLimits = GraphLimits()) {

    private data class Change(val member: ChangedMember, val path: String, val isTest: Boolean)

    /** [implementation]: for a method with no body, the key of its only implementation in main code (phase 4i-3). */
    private data class Walked(val method: MethodNode, val walk: CallerWalk, val callees: List<CalleeNode>, val implementation: String? = null)

    /**
     * What walking up from a changed SQL statement found (phase 4f-2): [walks] whose paths end at the statement (for a
     * fragment, at the statement that includes it, then the fragment); [missing] says why there are none to walk.
     */
    private class Traced(val walks: List<CallerWalk>, val missing: String?)

    /**
     * Searches the project's indexes: call it off the UI thread (it waits for indexing), or in a test. [hints] is the
     * number of risk hints the branch has, for the effort score (null when they couldn't be found), a rule's hints on one
     * same edit counted once; [hintsFound] the number before that. [root] is the repository's folder, so an SQL step can
     * open its mapper XML file.
     */
    fun build(map: ChangeMap, hints: Int? = 0, hintsFound: Int? = hints, root: Path? = null): FlowMap {
        val changes = map.files
            .flatMap { file -> file.members.map { Change(it, file.file.path, ImportanceGroups.isTestPath(file.file.path)) } }
            .filter { it.member.kind != ChangeKind.MECHANICAL }
        val main = changes.filterNot { it.isTest }
        val changedMethods = main.filter { it.member.isMethod }.byKey { it.member }
        // Phase 4f-2: changed SQL statements are read on flows too, after the methods that lead to them
        val onFlows = main.filter { it.member.isMethod || it.member.isStatement }.byKey { it.member }

        val graph = CallGraphBuilder(project, limits, withTests = false, then = CodeAtCommit.of(project, root, map.diff))
        val walked = LinkedHashMap<String, Walked?>()
        for (change in changedMethods.values.filter { it.member.kind != ChangeKind.DELETED }) {
            ProgressManager.checkCanceled()
            // One read action per method: if typing interrupts it, only this method's walk starts again
            walked[change.member.key] = readPsiInSmartMode(project) {
                (MemberLocator.findInProject(project, change.member) as? PsiMethod)?.let { Walked(CallTargets.node(it), graph.callersUp(it), graph.calleesDown(it), onlyImplementation(it)) }
            }
        }

        val (removedCalls, newCalls) = callChanges(map, changes)

        // Phase 4f-2: each changed SQL statement walked up from its mapper method (one walk per mapper method)
        val mapperWalks = HashMap<String, CallerWalk>()
        val traced = LinkedHashMap<String, Traced?>()
        for (change in main.filter { it.member.isStatement && it.member.kind != ChangeKind.DELETED }) {
            ProgressManager.checkCanceled()
            traced[change.member.key] = readPsiInSmartMode(project) { trace(change, map, root, graph, mapperWalks) }
        }

        val walks = walked.values.filterNotNull().map { it.walk } + traced.values.filterNotNull().flatMap { it.walks }
        val callees = walked.entries.associate { (it.key to "") to it.value?.callees.orEmpty() }
        val calleesOn = calleesOnEachObject(graph, walks, callees.values, changedMethods)
        val runOrder = HashMap<String, List<String>>().apply { walks.forEach { putAll(it.runOrder) } }
        val implementations = walked.mapNotNull { (key, found) -> found?.implementation?.let { key to it } }.toMap()
        val trees = Trees(onFlows.mapValues { it.value.member.kind }, callees + calleesOn, removedCalls, newCalls, runOrder, graph.conditions, graph.byMessage, graph.unlinkedSends, graph.entering, limits)
        val flows = trees.build(walks)
            .map { flow -> withImplementations(flow, implementations) }
            .sortedWith(compareByDescending<Flow> { it.root.changedKeys().size }.thenBy { it.entryPoint.label })

        val readingOrder = ArrayList<ReadingItem>()
        val placed = HashSet<String>()
        for (flow in flows) {
            for (key in flow.root.changedKeys()) {
                val change = onFlows[key] ?: continue
                if (placed.add(key)) readingOrder += ReadingItem(change.member, change.path, ReadingSection.FLOW, flow.entryPoint.label, null)
            }
        }
        // A key can stand for two members: a class moved to another module, or one that two modules have. The one not on the flow is listed too
        main.filter { it.member.key !in placed || it !== onFlows[it.member.key] }.sortedWith(byPosition).forEach {
            val why = if (it.member.key in placed && it.member.kind != ChangeKind.DELETED) SAME_NAME else whyNoFlow(it, map.diff, walked, traced)
            readingOrder += ReadingItem(it.member, it.path, ReadingSection.NO_FLOW, null, why)
        }
        changes.filter { it.isTest }.sortedWith(byPosition).forEach {
            readingOrder += ReadingItem(it.member, it.path, ReadingSection.TESTS, null, null)
        }
        val offFlow = walked.filterKeys { it !in placed }.mapNotNull { (key, found) -> found?.let { key to trees.from(it.method) } }.toMap()
        val outside = OutsideCalls(graph.messages)
        val inTransactions = CallsInTransactions { key -> readPsiInSmartMode(project) { graph.methodOf(key)?.let(outside::of).orEmpty() } }.on(flows.map { it.root } + offFlow.values)
        val effort = Effort.of(map, multiStepFlows(flows, map.sameEdits), hints?.plus(inTransactions.size), hintsFound?.plus(inTransactions.size), flowsFound = multiStepFlows(flows))
        val farther = walked.count { (key, found) -> key in placed && found?.walk?.cutAtDepth == true } + traced.count { (key, found) -> key in placed && found?.walks?.any { it.cutAtDepth } == true }
        val broken = map.files.filter { it.syntaxErrors }.mapTo(HashSet()) { it.file.path }
        val notRead = readPsiInSmartMode(project) { NotRead.lines(project, map) } + UnknownCalls(project).lines(flows.map { it.root } + offFlow.values, saidElsewhere = broken)
        return FlowMap(flows, readingOrder, effort, removedCalls, offFlow, graph.leftOut, farther, limits.callerDepth, notRead, inTransactions).also { it.guessed }
    }

    /** Phase 4e-2: what each Modified or Signature-changed method (main code and tests) no longer calls, and the keys of what it calls new. */
    private fun callChanges(map: ChangeMap, changes: List<Change>): Pair<Map<String, List<RemovedCall>>, Map<String, Set<String>>> {
        val matcher = CallMatcher(project, map)
        val callChanges = map.files.flatMap { it.calls.entries }.associate { it.key to it.value }
        val removedCalls = LinkedHashMap<String, List<RemovedCall>>()
        val newCalls = HashMap<String, Set<String>>()
        for (change in changes.filter { it.member.key in callChanges }) {
            ProgressManager.checkCanceled()
            val calls = callChanges.getValue(change.member.key)
            val (removed, added) = readPsiInSmartMode(project) { matcher.removed(change.member, calls) to matcher.added(change.member, calls) }
            if (removed.isNotEmpty()) removedCalls[change.member.key] = removed
            if (added.isNotEmpty()) newCalls[change.member.key] = added
        }
        return removedCalls to newCalls
    }

    /**
     * Phase 7k: the same method calls less on one object than on any, so each changed one is walked down on every object the
     * [walks] up and the [callees] bring it. By its key and the object's name.
     */
    private fun calleesOnEachObject(
        graph: CallGraphBuilder, walks: List<CallerWalk>, callees: Collection<List<CalleeNode>>, changedMethods: Map<String, Change>,
    ): Map<Pair<String, String>, List<CalleeNode>> {
        val calleesOn = HashMap<Pair<String, String>, List<CalleeNode>>()
        val open = ArrayDeque(walks.flatMap { walk -> walk.entryPaths.flatMap { path -> path.methods.mapIndexed { i, method -> method.key to path.objectOf(i) } } })
        fun add(nodes: List<CalleeNode>) {
            for (node in nodes) {
                open += node.method.key to node.on
                add(node.callees)
            }
        }
        callees.forEach(::add)
        while (open.isNotEmpty()) {
            ProgressManager.checkCanceled()
            val at = open.removeFirst()
            val change = changedMethods[at.first]?.takeIf { at.second.isNotEmpty() && at !in calleesOn && it.member.kind != ChangeKind.DELETED } ?: continue
            calleesOn[at] = readPsiInSmartMode(project) { (MemberLocator.findInProject(project, change.member) as? PsiMethod)?.let { graph.calleesDown(it, at.second) } }.orEmpty().also(::add)
        }
        return calleesOn
    }

    /**
     * Walks up from a changed statement's mapper method: the class its namespace names, the method its id names. A
     * fragment (`<sql>`) is walked up from the mapper method of each statement of its file that includes it. Inside a
     * read action.
     */
    private fun trace(change: Change, map: ChangeMap, root: Path?, graph: CallGraphBuilder, cache: MutableMap<String, CallerWalk>): Traced {
        val member = change.member
        val namespace = member.classFqn
        val file = map.files.firstOrNull { it.file.path == change.path }?.mapperFile
        val filePath = root?.resolve(change.path)?.toString()?.replace('\\', '/')
        val own = MethodNode(member.key, FlowText.describe(member), filePath, member.line, sql = true)
        val fragment = (file?.statement(member.name)?.tag ?: member.signature.substringBefore(' ')) == "sql"

        // Where each walk up starts (a statement's id), and the SQL steps that follow its mapper method
        val starts: List<Pair<String, List<MethodNode>>> = if (!fragment) {
            listOf(MapperStatement.id(member.name) to listOf(own))
        } else {
            file?.let { mapper -> MapperLinks.including(mapper, member.name).map { it.id to listOf(MapperLinks.node(namespace, it, filePath), own) } }.orEmpty()
        }
        if (starts.isEmpty()) return Traced(emptyList(), "no statement in its file includes it")

        val walks = starts.flatMap { (id, steps) ->
            MapperLinks.methods(project, namespace, id).map { method ->
                val walk = cache.getOrPut(CallTargets.node(method).key) { graph.callersUp(method) }
                walk.copy(entryPaths = walk.entryPaths.map { path -> path.copy(methods = path.methods + steps) })
            }
        }
        if (walks.isEmpty()) {
            val missing = if (fragment) "no statement that includes it has a mapper method in the project"
            else "its mapper method ${namespace.substringAfterLast('.')}.${MapperStatement.id(member.name)} isn't in the project"
            return Traced(emptyList(), missing)
        }
        return Traced(walks, null)
    }

    private val byPosition = compareBy<Change>({ it.path }, { it.member.line ?: it.member.baseLine ?: 0 })

    /**
     * Phase 4i-3: a method with no body (an interface's, or an abstract one) whose project has exactly one implementation
     * in main code (a fake in test code doesn't count), so the diagrams can draw the two as one box. Null for a method with
     * a body (a default method is code to read), and for two or more implementations: which one runs isn't known. Inside a
     * read action.
     */
    private fun onlyImplementation(method: PsiMethod): String? =
        if (CallTargets.isAbstract(method)) CallTargets.implementationsOf(method).singleOrNull()?.let { CallTargets.node(it).key } else null

    /** The pairs of [implementations] with both methods on [flow]. */
    private fun withImplementations(flow: Flow, implementations: Map<String, String>): Flow {
        if (implementations.isEmpty()) return flow
        val keys = HashSet<String>()
        flow.root.visitAll { keys += it.method.key }
        return flow.copy(implementations = implementations.filter { (declared, implementation) -> declared in keys && implementation in keys })
    }

    companion object {
        internal const val NOT_FOUND = "not found in the project"
        /** As many flows of the largest size together: past that each shows what a method calls once at most (phase 7p). */
        private const val FLOWS_AT_ONCE = 10

        /** A flow of this part of the largest size is always shown whole, however large the others are. */
        private const val SMALL_FLOW = 100

        private const val SAME_NAME = "a class of the same name in another folder is on a flow"

        /**
         * The flows with a path to follow: a changed method is reached through at least one other method. A flow whose
         * only change is its own entry method adds nothing to read beyond that method, which is already counted; neither
         * does the interface's method that carries its mapping, listed under it (phase 6b).
         *
         * Phase 4f rule 4: flows whose changes are all members of the same set of same-edit [groups] (#18919: a controller
         * method and its query, each changed like the others) are one path read once, so they count as one.
         */
        fun multiStepFlows(flows: List<Flow>, groups: List<EditGroup> = emptyList()): Int {
            val multiStep = flows.filter { flow -> flow.root.children.any { it.hasChange() && flow.implementations[it.method.key] != flow.root.method.key } }
            if (groups.isEmpty()) return multiStep.size
            val seen = HashSet<Set<EditGroup>>()
            return multiStep.count { flow ->
                val inGroups = flow.root.changedKeys().map { key -> groups.firstOrNull { key in it } }
                if (inGroups.all { it != null }) seen.add(inGroups.filterNotNull().toSet()) else true
            }
        }
    }

    private fun whyNoFlow(change: Change, diff: BranchDiff, walked: Map<String, Walked?>, traced: Map<String, Traced?>): String {
        val member = change.member
        return when {
            member.type == MemberType.CLASS -> "class declarations aren't traced"
            member.type == MemberType.FIELD -> "fields aren't traced"
            member.kind == ChangeKind.DELETED -> when (diff.scope) {
                CompareScope.Branch -> "deleted on this branch"
                CompareScope.Uncommitted -> "deleted, not committed yet"
                is CompareScope.Commit -> "deleted in this commit"
            }
            member.type == MemberType.STATEMENT -> traced[member.key]?.let { it.missing ?: reasons(it.walks, diff) } ?: NOT_FOUND
            else -> walked[member.key]?.walk?.let { reasons(listOf(it), diff) }
                ?: if (change.path in diff.since || change.path in diff.since.values) "not in today's code: renamed, moved or deleted since this commit" else NOT_FOUND
        }
    }

    /** Why walks up found no entry point: what's at the top that nothing calls or creates, a class load, or the depth limit. */
    private fun reasons(walks: List<CallerWalk>, diff: BranchDiff): String {
        val why = NoEntryPoint.why(walks, limits.callerDepth)
        // An older commit may have had a call that is gone today
        return if (diff.since.isEmpty()) why else why.replace("nothing in the code ", "nothing in today's code ")
    }

    /**
     * Builds one tree per entry point by laying the walked paths over each other. A changed method brings the methods
     * it calls along with it; when those are changed too they bring theirs. A method already above in the same branch
     * isn't added again, so a cycle ends.
     *
     * A changed step carries the calls it no longer makes ([removedCalls]); a step its Modified or Signature-changed
     * parent didn't call on the base ([newCalls] holds the keys each one's new calls reach) is a new call, unless it is an
     * Added method, which every call to is.
     *
     * The steps under one parent are listed in the order the parent runs them ([runOrder], phase 4h-2), not the order
     * the walks found them. Each step has when its parent calls it ([conditions], phase 7d), and whether
     * it does so by a message ([byMessage], phase 7c). A parent with no run order (a step the walk down found) keeps the walk down's order, which
     * is already the run order.
     *
     * A step also has the object it runs on ([EntryPath.objects], phase 7k), and brings only the calls it makes there.
     *
     * A method is on each way that leads to it, so where nearly all the code is new each layer multiplies the steps: 80 methods had
     * 2.8 million (phase 7p). Past [GraphLimits.flowSteps] a changed method brings its calls only the first time it is on the flow.
     * Once all flows together have [FLOWS_AT_ONCE] times as many, that is so for each flow that isn't small ([SMALL_FLOW]), and at
     * twice as many a call isn't even shown the first time. The ways up to the changes always stay.
     */
    private class Trees(
        private val changes: Map<String, ChangeKind>,
        private val callees: Map<Pair<String, String>, List<CalleeNode>>,
        private val removedCalls: Map<String, List<RemovedCall>>,
        private val newCalls: Map<String, Set<String>>,
        private val runOrder: Map<String, List<String>>,
        private val conditions: Map<Pair<String, String>, List<List<Condition>>>,
        private val byMessage: Map<Pair<String, String>, MessageName>,
        private val sends: Map<String, List<UnlinkedSend>>,
        private val entering: Map<Pair<String, String>, Entering>,
        private val limits: GraphLimits,
    ) {
        private var steps = 0

        /** How large a flow is by now, and whose calls it shows. */
        private class Size { var steps = 0; val shown = HashSet<Pair<String, String>>() }

        private inner class Step(val method: MethodNode, val change: ChangeKind?, val on: String) {
            val children = LinkedHashMap<String, Step>()
            var more = false
            var cut = false
            fun freeze(boundary: Boundary, parentsNewCalls: Set<String> = emptySet(), under: List<List<Condition>> = emptyList(), message: MessageName? = null): FlowStep {
                val mine = newCalls[method.key].orEmpty()
                return FlowStep(
                    method,
                    change,
                    RunOrder.sort(children.values.toList(), runOrder[method.key].orEmpty()) { it.method.key }.map {
                        val ends = method.key to it.method.key
                        val here = CallGraphBuilder.keyOn(method.key, on) to it.method.key
                        it.freeze(Boundaries.enter(boundary.inside, entering[here] ?: entering[ends], method, it.method), mine, (conditions[here] ?: conditions[ends]).orEmpty(), byMessage[ends])
                    },
                    removed = if (change != null) removedCalls[method.key].orEmpty() else emptyList(),
                    newCall = method.key in parentsNewCalls && change != ChangeKind.ADDED,
                    under = under,
                    byMessage = message,
                    sends = sends[method.key].orEmpty(),
                    more = more && change == null,
                    cut = cut,
                    boundary = boundary,
                )
            }
        }

        /** Into a flow's first step, by [entryPoint], or from nobody known. */
        private fun first(entryPoint: EntryPoint?, method: MethodNode): Boundary =
            Boundaries.enter(Boundaries.before(entryPoint), entering[CallGraphBuilder.NOBODY to method.key], null, method)

        fun build(walks: List<CallerWalk>): List<Flow> {
            val roots = LinkedHashMap<String, Step>()
            val entryPoints = HashMap<String, EntryPoint>()
            val sizes = HashMap<String, Size>()
            for (path in walks.flatMap { it.entryPaths }) {
                val top = path.methods.first()
                entryPoints.merge(top.key, path.entryPoint, EntryPoint::and)
                val size = sizes.getOrPut(top.key, ::Size)
                var step = roots.getOrPut(top.key) { newStep(top, emptyList(), path.objectOf(0), size) }
                val above = mutableListOf(top.key to path.onThisWay(0))
                for ((i, method) in path.methods.withIndex().drop(1)) {
                    val ancestors = above.toList()
                    step = step.children.getOrPut(method.key) { newStep(method, ancestors, path.objectOf(i), size) }
                    above += method.key to path.onThisWay(i)
                }
            }
            return roots.map { (key, root) -> Flow(entryPoints.getValue(key), root.freeze(first(entryPoints.getValue(key), root.method))) }
        }

        /** [method] with the calls it makes, for a changed one no walk up leads to. */
        fun from(method: MethodNode): FlowStep = newStep(method, emptyList(), "", Size()).freeze(first(null, method))

        private fun newStep(method: MethodNode, ancestors: List<Pair<String, String>>, on: String, size: Size): Step {
            val step = Step(method, changes[method.key], on)
            steps++
            size.steps++
            if (step.change == null) return step
            val calls = (callees[method.key to on] ?: callees[method.key to ""]).orEmpty()
            val first = size.shown.add(method.key to on)
            val most = limits.flowSteps.toLong() * FLOWS_AT_ONCE
            val fits = size.steps < limits.flowSteps && steps < most || size.steps < limits.flowSteps / SMALL_FLOW || first && steps < 2 * most || ancestors.isEmpty()
            if (fits && ancestors.size < limits.flowDepth) attach(step, calls, ancestors + (method.key to on), size) else step.cut = calls.isNotEmpty()
            return step
        }

        private fun attach(parent: Step, nodes: List<CalleeNode>, ancestors: List<Pair<String, String>>, size: Size) {
            for (node in nodes) {
                if (Receivers.goesRound(ancestors, node.method.key, node.on)) continue
                val child = parent.children.getOrPut(node.method.key) { newStep(node.method, ancestors, node.on, size) }
                if (node.more) child.more = true
                attach(child, node.callees, ancestors + (node.method.key to node.on), size)
            }
        }
    }
}

/** Flows and the reading order as plain text lines: for tests and the public-PR report. */
object FlowText {

    /** Every path from the entry point to a leaf, e.g. "POST /orders → OrderService.placeOrder → OrderRepository.save". */
    fun paths(flow: Flow): List<String> {
        val lines = ArrayList<String>()
        fun walk(step: FlowStep, text: String) {
            if (step.children.isEmpty()) lines += text else step.children.forEach { walk(it, "$text → ${name(it.method)}") }
        }
        walk(flow.root, flow.entryPoint.label)
        return lines
    }

    /** e.g. "On a flow · POST /orders · OrderService.placeOrder(Order, String)". */
    fun readingOrder(map: FlowMap): List<String> =
        map.readingOrder.map { listOfNotNull(it.section.title, it.flow, describe(it.member), it.note).joinToString(" · ") }

    /**
     * For the Overview header: "Reached from 2 entry points: POST /orders, GET /orders/{id}/total". Past [shown] entry
     * points the rest are counted ("and 4 more"); none says so plainly. While Gradle or Maven is [importing] the project
     * (phase 6a), more may be found when that ends, and it says so. For an [olderCommit] (phase 7b) only today's code was searched.
     */
    fun entryPoints(map: FlowMap, shown: Int = 3, importing: Boolean = false, olderCommit: Boolean = false): String {
        val labels = map.flows.map { it.entryPoint.label }
        if (labels.isEmpty()) return when {
            importing -> NOT_FOUND_YET
            olderCommit -> "No entry point in today's code reaches these changes"
            else -> notSure(map) ?: "No entry point reaches these changes"
        }
        val listed = labels.take(shown).joinToString(", ") + if (labels.size > shown) " and ${labels.size - shown} more" else ""
        val points = "${labels.size} ${if (labels.size == 1) "entry point" else "entry points"}"
        return if (importing) "Reached from $points so far: $listed ($STILL_IMPORTED)" else "Reached from $points: $listed" + listOfNotNull(guessed(map), farther(map)).joinToString("") { ". $it" }
    }

    /** Which entry points may not lead to a change at all (phase 7m); null when none is known to be so. */
    fun guessed(map: FlowMap): String? {
        val (flows, callers) = map.guessed
        val many = "that can run any of ${FlowMap.MANY_CLASSES} or more classes"
        return when (flows) {
            0 -> null
            1 -> "1 of them only through a call $many (${callers.first()}): which one it runs isn't known, so it may not reach a change"
            else -> "$flows of them only through calls $many (such as ${callers.first()}): which one runs isn't known, so they may not reach a change"
        }
    }

    /** What the limit of the walks up leaves out (phase 7j); null when nothing. */
    fun farther(map: FlowMap): String? = when (map.farther) {
        0 -> null
        1 -> "More may reach 1 method: its callers more than ${map.followed} calls away aren't followed"
        else -> "More may reach ${map.farther} methods: their callers more than ${map.followed} calls away aren't followed"
    }

    /** What the limit of the walks down leaves out of [flows] (phase 7j), and which are too large to show whole (phase 7p); null when nothing. */
    fun deeper(flows: List<Flow>): String? {
        val ends = HashSet<String>()
        var large = 0
        flows.forEach { flow ->
            var cut = false
            flow.root.visitAll { step ->
                if (step.more) ends += step.method.key
                cut = cut || step.cut
            }
            if (cut) large++
        }
        val which = if (flows.size == 1) "This flow is" else if (large == 1) "1 flow is" else "$large flows are"
        return listOfNotNull(
            if (ends.isEmpty()) null else "The calls of ${ends.size} ${if (ends.size == 1) "method" else "methods"} aren't shown: calls are followed ${GraphLimits.CALLEE_DEPTH} levels below a change",
            if (large == 0) null else "$which too large to show whole: further down, what a method calls is shown once at most",
        ).joinToString(". ").ifEmpty { null }
    }

    private const val STILL_IMPORTED = "the project is still being imported"

    /**
     * With no flow at all: why that is no proof that there is none (phase 7k). IntelliJ doesn't have the changed methods, so nothing was
     * looked for; or callers past the limit weren't looked up. Null when every way was followed to its end.
     */
    fun notSure(map: FlowMap): String? {
        val lost = map.readingOrder.count { it.member.isMethod && it.note == FlowBuilder.NOT_FOUND }
        return when {
            lost == 1 -> "No entry point found, but 1 changed method isn't in the project as IntelliJ knows it: is its source folder set?"
            lost > 1 -> "No entry point found, but $lost changed methods aren't in the project as IntelliJ knows it: are their source folders set?"
            map.readingOrder.any { NoEntryPoint.PAST_LIMIT in it.note.orEmpty() } -> "No entry point found within ${map.followed} calls of these changes"
            else -> null
        }
    }

    /** Instead of "No entry point reaches ..", and of why a method is on no flow, while the project is being imported. */
    const val NOT_FOUND_YET = "No entry point found yet: $STILL_IMPORTED"

    /** The same for one method, after how it changed: "Added · 2 callers · on no flow yet: ..". */
    const val ON_NO_FLOW_YET = "on no flow yet: $STILL_IMPORTED"

    fun describe(member: ChangedMember): String = when (member.type) {
        MemberType.CLASS -> "class ${member.name}"
        MemberType.CONSTRUCTOR -> "new ${member.signature}"
        // "ClusterMapper: select queryClusterListPaging": the mapper interface its namespace names, then the statement
        MemberType.STATEMENT -> "${member.classFqn.substringAfterLast('.')}: ${member.signature}"
        else -> "${member.classFqn.substringAfterLast('.')}.${member.signature}"
    }

    private fun name(method: MethodNode) = method.display + if (method.outsideProject) " [outside this project]" else ""
}
