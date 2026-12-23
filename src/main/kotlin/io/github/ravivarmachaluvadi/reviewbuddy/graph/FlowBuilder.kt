package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiMethod
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.EditGroup
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberLocator
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import io.github.ravivarmachaluvadi.reviewbuddy.psi.readPsiInSmartMode
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperLinks
import java.nio.file.Path

/**
 * One method in a flow's tree. [change] is null for an unchanged step on the way to a changed method.
 *
 * @param removed on a Modified or Signature-changed step, the calls its base version made that it no longer makes
 * @param newCall this step is a call its parent (Modified or Signature-changed) didn't make on the base; never set on an
 *   Added method, which every call to is new
 */
data class FlowStep(
    val method: MethodNode,
    val change: ChangeKind?,
    val children: List<FlowStep>,
    val removed: List<RemovedCall> = emptyList(),
    val newCall: Boolean = false,
)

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
 * @param offFlow each changed main-code method on no flow, by member key, with the calls it makes as steps (phase 6a). Not
 *   the deleted ones
 */
data class FlowMap(
    val flows: List<Flow>,
    val readingOrder: List<ReadingItem>,
    val effort: EffortScore,
    val removedCalls: Map<String, List<RemovedCall>> = emptyMap(),
    val offFlow: Map<String, FlowStep> = emptyMap(),
)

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
        val changedMethods = main.filter { it.member.isMethod }.associateBy { it.member.key }
        // Phase 4f-2: changed SQL statements are read on flows too, after the methods that lead to them
        val onFlows = main.filter { it.member.isMethod || it.member.isStatement }.associateBy { it.member.key }

        val graph = CallGraphBuilder(project, limits)
        val walked = LinkedHashMap<String, Walked?>()
        for (change in changedMethods.values.filter { it.member.kind != ChangeKind.DELETED }) {
            ProgressManager.checkCanceled()
            // One read action per method: if typing interrupts it, only this method's walk starts again
            walked[change.member.key] = readPsiInSmartMode(project) {
                (MemberLocator.findInProject(project, change.member) as? PsiMethod)?.let { Walked(CallTargets.node(it), graph.callersUp(it), graph.calleesDown(it), onlyImplementation(it)) }
            }
        }

        // Phase 4e-2: what each Modified or Signature-changed method (main code and tests) no longer calls, and calls new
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

        // Phase 4f-2: each changed SQL statement walked up from its mapper method (one walk per mapper method)
        val mapperWalks = HashMap<String, CallerWalk>()
        val traced = LinkedHashMap<String, Traced?>()
        for (change in main.filter { it.member.isStatement && it.member.kind != ChangeKind.DELETED }) {
            ProgressManager.checkCanceled()
            traced[change.member.key] = readPsiInSmartMode(project) { trace(change, map, root, graph, mapperWalks) }
        }

        val walks = walked.values.filterNotNull().map { it.walk } + traced.values.filterNotNull().flatMap { it.walks }
        val runOrder = HashMap<String, List<String>>().apply { walks.forEach { putAll(it.runOrder) } }
        val implementations = walked.mapNotNull { (key, found) -> found?.implementation?.let { key to it } }.toMap()
        val trees = Trees(onFlows.mapValues { it.value.member.kind }, walked.mapValues { it.value?.callees.orEmpty() }, removedCalls, newCalls, runOrder)
        val flows = trees.build(walks)
            .map { flow -> withImplementations(flow, implementations) }
            .sortedWith(compareByDescending<Flow> { changedIn(it.root).size }.thenBy { it.entryPoint.label })

        val readingOrder = ArrayList<ReadingItem>()
        val placed = HashSet<String>()
        for (flow in flows) {
            for (key in changedIn(flow.root)) {
                val change = onFlows[key] ?: continue
                if (placed.add(key)) readingOrder += ReadingItem(change.member, change.path, ReadingSection.FLOW, flow.entryPoint.label, null)
            }
        }
        main.filter { it.member.key !in placed }.sortedWith(byPosition).forEach {
            readingOrder += ReadingItem(it.member, it.path, ReadingSection.NO_FLOW, null, whyNoFlow(it.member, walked, traced))
        }
        changes.filter { it.isTest }.sortedWith(byPosition).forEach {
            readingOrder += ReadingItem(it.member, it.path, ReadingSection.TESTS, null, null)
        }
        val effort = Effort.of(map, multiStepFlows(flows, map.sameEdits), hints, hintsFound, flowsFound = multiStepFlows(flows))
        val offFlow = walked.filterKeys { it !in placed }.mapNotNull { (key, found) -> found?.let { key to trees.from(it.method) } }.toMap()
        return FlowMap(flows, readingOrder, effort, removedCalls, offFlow)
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
            listOf(member.name to listOf(own))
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
            else "its mapper method ${namespace.substringAfterLast('.')}.${member.name} isn't in the project"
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
        fun visit(step: FlowStep) {
            keys += step.method.key
            step.children.forEach(::visit)
        }
        visit(flow.root)
        return flow.copy(implementations = implementations.filter { (declared, implementation) -> declared in keys && implementation in keys })
    }

    companion object {
        /**
         * The flows with a path to follow: a changed method is reached through at least one other method. A flow whose
         * only change is its own entry method adds nothing to read beyond that method, which is already counted; neither
         * does the interface's method that carries its mapping, listed under it (phase 6b).
         *
         * Phase 4f rule 4: flows whose changes are all members of the same set of same-edit [groups] (#18919: a controller
         * method and its query, each changed like the others) are one path read once, so they count as one.
         */
        fun multiStepFlows(flows: List<Flow>, groups: List<EditGroup> = emptyList()): Int {
            val multiStep = flows.filter { flow -> flow.root.children.any { hasChange(it) && flow.implementations[it.method.key] != flow.root.method.key } }
            if (groups.isEmpty()) return multiStep.size
            val seen = HashSet<Set<EditGroup>>()
            return multiStep.count { flow ->
                val inGroups = changedIn(flow.root).map { key -> groups.firstOrNull { key in it } }
                if (inGroups.all { it != null }) seen.add(inGroups.filterNotNull().toSet()) else true
            }
        }

        private fun hasChange(step: FlowStep): Boolean = step.change != null || step.children.any(::hasChange)

        /** Keys of the changed methods (and SQL statements) in a tree, top to bottom (each once). */
        private fun changedIn(root: FlowStep): List<String> {
            val keys = LinkedHashSet<String>()
            fun visit(step: FlowStep) {
                if (step.change != null) keys += step.method.key
                step.children.forEach(::visit)
            }
            visit(root)
            return keys.toList()
        }
    }

    private fun whyNoFlow(member: ChangedMember, walked: Map<String, Walked?>, traced: Map<String, Traced?>): String = when {
        member.type == MemberType.CLASS -> "class declarations aren't traced"
        member.type == MemberType.FIELD -> "fields aren't traced"
        member.kind == ChangeKind.DELETED -> "deleted on this branch"
        member.type == MemberType.STATEMENT -> traced[member.key]?.let { it.missing ?: reasons(it.walks) } ?: "not found in the project"
        else -> walked[member.key]?.walk?.let { reasons(listOf(it)) } ?: "not found in the project"
    }

    /** Why walks up found no entry point: what's at the top that nothing calls or creates, a class load, or the depth limit. */
    private fun reasons(walks: List<CallerWalk>): String = NoEntryPoint.why(walks, limits.callerDepth)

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
     * the walks found them. A parent with no run order (a step the walk down found) keeps the walk down's order, which
     * is already the run order.
     */
    private class Trees(
        private val changes: Map<String, ChangeKind>,
        private val callees: Map<String, List<CalleeNode>>,
        private val removedCalls: Map<String, List<RemovedCall>>,
        private val newCalls: Map<String, Set<String>>,
        private val runOrder: Map<String, List<String>>,
    ) {

        private inner class Step(val method: MethodNode, val change: ChangeKind?) {
            val children = LinkedHashMap<String, Step>()
            fun freeze(parentsNewCalls: Set<String> = emptySet()): FlowStep {
                val mine = newCalls[method.key].orEmpty()
                return FlowStep(
                    method,
                    change,
                    RunOrder.sort(children.values.toList(), runOrder[method.key].orEmpty()) { it.method.key }.map { it.freeze(mine) },
                    removed = if (change != null) removedCalls[method.key].orEmpty() else emptyList(),
                    newCall = method.key in parentsNewCalls && change != ChangeKind.ADDED,
                )
            }
        }

        fun build(walks: List<CallerWalk>): List<Flow> {
            val roots = LinkedHashMap<String, Pair<EntryPoint, Step>>()
            for (path in walks.flatMap { it.entryPaths }) {
                val top = path.methods.first()
                var step = roots.getOrPut(top.key) { path.entryPoint to newStep(top, emptySet()) }.second
                val above = mutableSetOf(top.key)
                for (method in path.methods.drop(1)) {
                    val ancestors = above.toSet()
                    step = step.children.getOrPut(method.key) { newStep(method, ancestors) }
                    above += method.key
                }
            }
            return roots.values.map { (entryPoint, root) -> Flow(entryPoint, root.freeze()) }
        }

        /** [method] with the calls it makes, for a changed one no walk up leads to. */
        fun from(method: MethodNode): FlowStep = newStep(method, emptySet()).freeze()

        private fun newStep(method: MethodNode, ancestors: Set<String>): Step {
            val step = Step(method, changes[method.key])
            if (step.change != null) attach(step, callees[method.key].orEmpty(), ancestors + method.key)
            return step
        }

        private fun attach(parent: Step, nodes: List<CalleeNode>, ancestors: Set<String>) {
            for (node in nodes) {
                if (node.method.key in ancestors) continue
                val child = parent.children.getOrPut(node.method.key) { newStep(node.method, ancestors) }
                attach(child, node.callees, ancestors + node.method.key)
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
     * (phase 6a), more may be found when that ends, and it says so.
     */
    fun entryPoints(map: FlowMap, shown: Int = 3, importing: Boolean = false): String {
        val labels = map.flows.map { it.entryPoint.label }
        if (labels.isEmpty()) return if (importing) NOT_FOUND_YET else "No entry point reaches these changes"
        val listed = labels.take(shown).joinToString(", ") + if (labels.size > shown) " and ${labels.size - shown} more" else ""
        val points = "${labels.size} ${if (labels.size == 1) "entry point" else "entry points"}"
        return if (importing) "Reached from $points so far: $listed ($STILL_IMPORTED)" else "Reached from $points: $listed"
    }

    private const val STILL_IMPORTED = "the project is still being imported"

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
