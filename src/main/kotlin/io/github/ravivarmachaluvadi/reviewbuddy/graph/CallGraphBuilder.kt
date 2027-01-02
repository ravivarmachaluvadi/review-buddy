package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.psi.CommonClassNames
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.JavaRecursiveElementWalkingVisitor
import com.intellij.psi.PsiAnnotation
import com.intellij.psi.PsiAnonymousClass
import com.intellij.psi.PsiArrayType
import com.intellij.psi.PsiCallExpression
import com.intellij.psi.PsiCapturedWildcardType
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassInitializer
import com.intellij.psi.PsiClassObjectAccessExpression
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiEnumConstantInitializer
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiExpressionStatement
import com.intellij.psi.PsiField
import com.intellij.psi.PsiFunctionalExpression
import com.intellij.psi.PsiImportStaticReferenceElement
import com.intellij.psi.PsiInstanceOfExpression
import com.intellij.psi.PsiJavaCodeReferenceElement
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiLiteral
import com.intellij.psi.PsiLocalVariable
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiMethodReferenceExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.PsiNewExpression
import com.intellij.psi.PsiPattern
import com.intellij.psi.PsiPrimitiveType
import com.intellij.psi.PsiReference
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiResourceList
import com.intellij.psi.PsiResourceListElement
import com.intellij.psi.PsiSubstitutor
import com.intellij.psi.PsiSuperExpression
import com.intellij.psi.PsiType
import com.intellij.psi.PsiTypeCastExpression
import com.intellij.psi.PsiTypeElement
import com.intellij.psi.PsiTypeParameter
import com.intellij.psi.PsiWildcardType
import com.intellij.psi.impl.source.tree.JavaElementType
import com.intellij.psi.javadoc.PsiDocComment
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.GlobalSearchScopesCore
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.search.UsageSearchContext
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.MethodSignatureUtil
import com.intellij.psi.util.PsiMethodUtil
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiUtil
import com.intellij.psi.util.PsiUtilCore
import com.intellij.psi.util.TypeConversionUtil
import com.intellij.util.JavaPsiConstructorUtil
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * A method in a flow, as plain data: results never hold IntelliJ's parsed code, so they can be kept and shown after the
 * read action that produced them has ended.
 *
 * @param key the same key the change map uses, e.g. `shop.OrderService#placeOrder(Order)`
 * @param display what the reviewer sees: `OrderService.placeOrder`, or `new DiscountPolicy` for a constructor
 * @param filePath the file's full path; null outside this project
 * @param line 0-based line of the method's name; null outside this project
 * @param outsideProject a library method called on one of this project's types, e.g. `OrderRepository.save`
 * @param sql an SQL step (phase 4f-2): a statement of a mapper XML file (its [key] is the statement's member key,
 *   `shop.OrderMapper#sql:findOpen`), or a mapper method written with `@Select`, `@Insert`, `@Update` or `@Delete`
 */
data class MethodNode(
    val key: String,
    val display: String,
    val filePath: String?,
    val line: Int?,
    val outsideProject: Boolean = false,
    val trivial: Boolean = false,
    val sql: Boolean = false,
)

/**
 * One way up from a method to an entry point. [methods] starts at the entry point's method and ends at the start. [objects]: for each
 * of them, which object it runs on when that is known better than by its class ([Receivers], phase 7k), else "". [onThisWay]: the same
 * with what the rest of the way asks for: an entry point can run on many objects, but only on some of them it gets to the start (phase 7n).
 */
data class EntryPath(val entryPoint: EntryPoint, val methods: List<MethodNode>, val objects: List<String> = emptyList(), val onThisWay: List<String> = objects) {
    fun objectOf(index: Int): String = objects.getOrElse(index) { "" }
    fun onThisWay(index: Int): String = onThisWay.getOrElse(index) { "" }
}

/**
 * Everything found walking up from one method.
 *
 * @param entryPaths one path per entry point reached, the shortest one. A path can pass through a field (or an
 *   initializer block) whose initializer makes the call, and a constructor that runs it (phase 4h-1)
 * @param dynamicTops methods at the top of a chain that aren't entry points and that nothing in the production code calls:
 *   something outside the code (reflection, XML wiring, events by name) must call them
 * @param cutAtDepth the walk stopped at the depth limit with callers still above it
 * @param uncreated classes at the top of a chain that nothing in the production code creates, by simple name: a framework
 *   (Spring) may create them, running their constructors and field initializers
 * @param loadedClasses classes whose static fields, `static { }` blocks or enum constants make a call on the chain: it
 *   runs once, when Java first uses the class, not from an entry point
 * @param neverCreated classes at the top of a chain whose private constructor nothing calls: a utility class's way of
 *   saying it is never created
 * @param runOrder for each step on [entryPaths] (by key), what it runs in the order it runs it ([RunOrder], phase 4h-2):
 *   the Flows tab lists the steps under it in that order
 * @param notThen for an older commit: a way up ended at calls, or an entry point, that the commit didn't have (phase 7b)
 * @param elsewhere methods where a way up ended although they are called: only on objects that don't come this way ([Receivers], phase 7k)
 * @param unread the [dynamicTops] (by key) and the [uncreated] of which "nothing in the code calls it" isn't known or isn't
 *   so, with what to say instead: where a call may be ([NotRead]), or which versions its calls run (phase 7m)
 * @param marks of the [dynamicTops] (by key) the annotations of the project's own that stand on them, "@MessageHandler": code that looks for
 *   one may call the method (phase 8b)
 * @param named of the [dynamicTops] (by key) where a call by reflection names them, "OrderService.java:14" (phase 8c)
 * @param kept classes with a lambda or method reference in static code that makes a call on the chain: it runs when that is called, which
 *   isn't followed (phase 7p)
 */
data class CallerWalk(
    val start: MethodNode,
    val entryPaths: List<EntryPath>,
    val dynamicTops: List<MethodNode>,
    val cutAtDepth: Boolean,
    val uncreated: List<String> = emptyList(),
    val loadedClasses: List<String> = emptyList(),
    val neverCreated: List<String> = emptyList(),
    val runOrder: Map<String, List<String>> = emptyMap(),
    val notThen: Boolean = false,
    val elsewhere: List<MethodNode> = emptyList(),
    val unread: Map<String, String> = emptyMap(),
    val kept: List<String> = emptyList(),
    val marks: Map<String, List<String>> = emptyMap(),
    val named: Map<String, List<String>> = emptyMap(),
)

/** Why walks up found no entry point, as the Flows tab and "Flow from here" both say it. */
object NoEntryPoint {

    /** Before the number of calls the walk up goes. */
    const val PAST_LIMIT = "no entry point within"

    /** Before the reason, where a line stands by itself. */
    const val NOT_REACHED = "Not reached from an entry point"

    /** So many annotations of one method are named. */
    private const val MARKS = 3

    fun why(walks: List<CallerWalk>, callerDepth: Int): String {
        val unread = walks.flatMap { it.unread.entries }.associate { it.key to it.value }
        val (maybe, tops) = walks.flatMap { it.dynamicTops }.distinctBy { it.key }.partition { it.key in unread }
        val (maybeCreated, uncreated) = walks.flatMap { it.uncreated }.distinct().partition { it in unread }
        val loaded = walks.flatMap { it.loadedClasses }.distinct()
        val never = walks.flatMap { it.neverCreated }.distinct()
        val kept = walks.flatMap { it.kept }.distinct()
        val reasons = ArrayList<String>()
        if (tops.isNotEmpty()) reasons += "may be called dynamically (nothing in the code calls ${tops.joinToString(", ") { it.display }})"
        val marks = walks.flatMap { it.marks.entries }.associate { it.key to it.value }
        tops.mapNotNull { top -> marks[top.key]?.let { top.display to it } }.ifEmpty { null }?.let { marked ->
            reasons += marked.joinToString(", ") { (display, own) -> "$display has ${own.take(MARKS).joinToString(" and ")}" } + ", the project's own"
        }
        named(walks)?.let { reasons += it }
        maybe.groupBy({ unread.getValue(it.key) }, { it.display }).forEach { (where, methods) -> reasons += "$where (${methods.joinToString(", ")})" }
        if (uncreated.isNotEmpty()) reasons += "may be created by a framework (nothing in the code creates ${uncreated.joinToString(", ")})"
        maybeCreated.groupBy { unread.getValue(it) }.forEach { (where, classes) -> reasons += "$where (${classes.joinToString(", ")})" }
        if (never.isNotEmpty()) reasons += "not meant to be created (nothing in the code calls the private constructor of ${never.joinToString(", ")})"
        if (loaded.isNotEmpty()) reasons += "runs when ${loaded.joinToString(", ")} ${if (loaded.size == 1) "is" else "are"} first used"
        if (kept.isNotEmpty()) reasons += "may be called through a function in static code of ${kept.joinToString(", ")}, whose calls aren't followed"
        val elsewhere = walks.flatMap { it.elsewhere }.distinctBy { it.key }
        if (elsewhere.isNotEmpty()) reasons += "no way found: all calls of ${elsewhere.joinToString(", ") { it.display }} are on objects of other classes"
        if (walks.any { it.cutAtDepth }) reasons += "$PAST_LIMIT $callerDepth calls"
        if (walks.any { it.notThen }) reasons += "today's ways to it weren't there in this commit, or can't be checked"
        return reasons.ifEmpty { listOf("may be called dynamically (no entry point found)") }.joinToString("; ")
    }

    /** "a call by reflection names verifySql: SqlService.java:190". It never says that it calls it: mostly the code doesn't tell which class is meant. */
    fun named(walks: List<CallerWalk>): String? {
        val places = walks.flatMap { it.named.entries }.associate { it.key to it.value }
        val named = walks.flatMap { it.dynamicTops }.distinctBy { it.key }.mapNotNull { top -> places[top.key]?.let { named(top.display.substringAfterLast('.').substringBefore('('), it) } }
        return named.distinct().ifEmpty { null }?.joinToString("; ")
    }

    fun named(method: String, places: List<String>): String = "a call by reflection names $method: ${places.joinToString(", ")}"
}

/**
 * A method called from the one above it, with the methods it calls in turn. [more]: it calls code of the project, but the walk
 * ends here. [on]: the object it runs on, as in [EntryPath.objects].
 */
data class CalleeNode(val method: MethodNode, val callees: List<CalleeNode>, val more: Boolean = false, val on: String = "")

/**
 * How far the walks go: [callerDepth] steps up towards entry points, [calleeDepth] levels down from a changed method. A flow with more than
 * [flowSteps] steps, or [flowDepth] calls in a row, isn't shown whole (phase 7p).
 */
data class GraphLimits(val callerDepth: Int = CALLER_DEPTH, val calleeDepth: Int = CALLEE_DEPTH, val flowSteps: Int = FLOW_STEPS, val flowDepth: Int = FLOW_DEPTH) {
    companion object {
        const val CALLER_DEPTH = 8
        const val CALLEE_DEPTH = 2

        /** The largest flow of a real pull request so far has 28,095 steps. */
        const val FLOW_STEPS = 100_000
        const val FLOW_DEPTH = 500

        /** How many methods' callers are looked up for one method: one that is used everywhere would take minutes. */
        const val MOST_METHODS = 500
    }
}

/**
 * Walks the calls around a method, using IntelliJ's indexes (so only in smart mode, inside a read action).
 *
 * Up: who calls it, and who calls those, until an entry point. Callers are found by searching for references to the
 * method and to the project methods it overrides, so a call through an interface counts, when it can run this version of
 * the method ([CallTargets.mayRun]). Nor does a way count on which each call can happen but not on one object ([Receivers],
 * phase 7k). Only production code counts; a call inside a lambda or an anonymous class belongs to the method around it.
 *
 * Down: what it calls, in the order it runs it (phase 4h-2). A call goes to every version of the method it can run
 * ([CallTargets.runs]): an interface's implementations, a class's own and its children's; a library method called on one of
 * the project's types (`repository.save(order)`) is a last step, marked outside the project.
 *
 * Both follow a message from the code that sends it to the methods that listen to it (phase 7c, [MessageLinks]); [callers] alone
 * doesn't, since a test that calls the sender doesn't run the listener.
 *
 * @param withTests callers in test code count too: only for finding the tests that reach a method (phase 7a, [callers])
 * @param then for an older commit, what its code was: calls it didn't have aren't followed (phase 7b)
 */
class CallGraphBuilder internal constructor(private val project: Project, private val limits: GraphLimits, private val withTests: Boolean, private val then: CodeAtCommit?) {

    constructor(project: Project, limits: GraphLimits = GraphLimits(), withTests: Boolean = false) : this(project, limits, withTests, null)

    private val scope = if (withTests) GlobalSearchScope.projectScope(project) else GlobalSearchScopesCore.projectProductionScope(project)

    /** Run orders already worked out, by key: one builder walks every changed method of a branch, over shared steps. */
    private val runOrders = HashMap<String, List<String>>()
    private val runOrder by lazy { RunOrder(project, messages) }

    internal val messages = MessageLinks(project)

    /** Sender's key and listener's key → the message. One that is called there too isn't in [byMessage]. */
    private val sentBetween = HashMap<Pair<String, String>, MessageName>()
    private val calledBetween = HashSet<Pair<String, String>>()
    val byMessage: Map<Pair<String, String>, MessageName> get() = sentBetween - calledBetween

    /** What each method whose calls were read sends to no listener that is known, by its key. */
    private val sentToNobody = HashMap<String, LinkedHashSet<UnlinkedSend>>()
    val unlinkedSends: Map<String, List<UnlinkedSend>> get() = sentToNobody.mapValues { it.value.toList() }

    /** The calls and entry points of today's code that [then] didn't have, each once; and the methods they led to. */
    private val notThen = HashSet<String>()
    private val lostCallers = HashSet<String>()

    /** How many of today's calls and entry points weren't followed, because the commit shown didn't have them. */
    val leftOut: Int get() = notThen.size

    /** Caller's key and called method's key → when the one calls the other, each different set of conditions once. */
    private val whenCalled = HashMap<Pair<String, String>, LinkedHashSet<List<Condition>>>()

    /** By the same keys, how its calls get there (phase 8d); and by a method's key alone what Spring does around it. An entry point's has no caller. */
    private val waysIn = HashMap<Pair<String, String>, LinkedHashSet<CallWay>>()
    private val around = HashMap<String, Around?>()

    /** The methods on the walks so far, by key; one can have become invalid since. */
    private val methods = HashMap<String, PsiMethod>()

    /** The [methods] one, while the code it was read from is still there. */
    internal fun methodOf(key: String): PsiMethod? = methods[key]?.takeIf { it.isValid }

    /** What decides where a transaction starts and ends between the steps of the walks so far. For an older commit nothing: that is today's code. */
    val entering: Map<Pair<String, String>, Entering> get() = if (then == null) waysIn.mapValues { (ends, ways) -> Entering(ways, around[ends.second]) } else emptyMap()

    private fun note(caller: String, called: Code, ways: () -> Collection<CallWay>) {
        if (then == null) waysIn.getOrPut(caller to called.node.key) { LinkedHashSet() } += ways()
        if (called is MethodCode) note(called.method, called.node.key)
    }

    /** Somebody outside the project calls it, or nobody known does: on its bean, if it is one's. */
    private fun noteFirst(code: Code) = note(NOBODY, code) { listOf(firstWay(code)) }

    private fun note(method: PsiMethod, key: String) {
        if (then == null && methods.put(key, method) == null) around[key] = Transactions.around(method)
    }

    /** The objects methods run on in the walks so far, by the names [EntryPath.objects] and [CalleeNode.on] give them (phase 7k). */
    private val objects = HashMap<String, Receivers.Self>()

    private fun nameOf(self: Receivers.Self?): String = self?.id.orEmpty().also { if (self != null) objects[it] = self }

    /** When the steps of the walks so far call each other (phase 7d), by the keys of the caller ([keyOn] its object) and of what it calls. */
    val conditions: Map<Pair<String, String>, List<List<Condition>>> get() = whenCalled.mapValues { it.value.toList() }

    /**
     * When [caller] runs [callee], through the calls [written] in it: a list of conditions for each call, in the order written,
     * without repeats. For an older commit they are read from its own code.
     */
    internal fun conditions(caller: Code, callee: Code, written: List<PsiElement?>, self: Receivers.Self? = null): List<List<Condition>> {
        val name = (callee as? MethodCode)?.method?.name ?: createdClass(callee)?.name.orEmpty()
        return conditions(caller, callee.element, name, written.filterNotNull()) { call ->
            if (callee is MethodCode) Receivers.resolved(call)?.let { oneOf(it, versions(call, it, Receivers.homeOf(call, caller.home), self), call) } else null
        }
    }

    /** The same for one of [callers] or [senders]. */
    internal fun conditions(caller: Caller, callee: Code, self: Receivers.Self? = null): List<List<Condition>> =
        if (caller.message == null) conditions(caller.code, callee, caller.references, self)
        else caller.references.filterNotNull().map { Conditions.of(it) + listOfNotNull(caller.only[it]) }.distinct()

    /** [oneOf]: for a call, that it runs one of several versions. In an older commit's code that can't be asked, so today's calls say it. */
    private fun conditions(caller: Code, callee: PsiElement?, name: String, calls: List<PsiElement>, oneOf: (PsiElement) -> Condition?): List<List<Condition>> {
        val old = then?.callsThen(caller.element, callee, name)
        val today = if (old == null) null else calls.firstNotNullOfOrNull(oneOf)
        return (old ?: calls).sortedBy { it.textOffset }.map { Conditions.of(it) + listOfNotNull(if (old == null) oneOf(it) else today) }.distinct()
    }

    /** The versions of [called] that [call] runs, in code of the class [home] on the object [self], each with the object it runs on then. */
    private fun versions(call: PsiElement, called: PsiMethod, home: PsiClass?, self: Receivers.Self?): List<Pair<PsiMethod, Receivers.Self?>> =
        Receivers.below(call, called, home, self, CallTargets.runs(call, called, withTests), withTests)

    private fun oneOf(called: PsiMethod, versions: List<Pair<PsiMethod, Receivers.Self?>>, call: PsiElement): Condition? = oneOf(CallTargets.names(called, versions.map { it.first }, call))

    private fun oneOf(names: List<String>): Condition? = if (names.size < 2) null else Conditions.oneOf(names)

    private fun wasThere(caller: Code, callee: Code): Boolean {
        if (then == null || then.called(caller.element, callee.element)) return true
        notThen += "${caller.node.key} → ${callee.node.key}"
        return false
    }

    /** The same for the entry point [method] is today: another address then, or none, and today's label would be wrong. */
    private fun wasEntry(method: PsiMethod): Boolean {
        if (then == null || then.sameEntry(method)) return true
        notThen += CallTargets.node(method).key
        return false
    }

    /**
     * Code a walk up passes through, keyed by its [node]'s key: a method or constructor; a field whose initializer (or an
     * initializer block that) makes the call; or the constructor Java writes for a class that has none.
     */
    internal sealed interface Code {
        val node: MethodNode
        val element: PsiElement

        /** The class whose object runs it. */
        val home: PsiClass?
    }

    /**
     * Code that runs other code, with the [references] that say so: a call's, a `new`'s. A null one is no call written
     * anywhere: a constructor running the fields' initializers, or a subclass's running its parent's. With a [message] the
     * code calls nothing: it sends that where the references are, and the listener runs [only] in some cases, as one of several handlers
     * or for some events.
     */
    internal class Caller(val code: Code, val message: MessageName? = null, val only: Map<PsiElement, Condition> = emptyMap()) {
        val references = ArrayList<PsiElement?>()
    }

    internal class MethodCode(val method: PsiMethod) : Code {
        override val element get() = method
        override val node = CallTargets.node(method)
        override val home get() = method.containingClass
    }

    /** An initializer: a field's, or a `{ }` block. [isStatic] ones run when the class loads, the others when it's created. */
    internal class InitCode(val cls: PsiClass, val member: PsiMember, override val node: MethodNode, val isStatic: Boolean) : Code {
        override val element get() = member
        override val home get() = cls
    }

    /** The constructor of a class with none written: `new X()` and a subclass's constructors run it. */
    internal class DefaultConstructor(val cls: PsiClass) : Code {
        override val element get() = cls
        override val node = CallTargets.defaultConstructor(cls)
        override val home get() = cls
    }

    /** One of the [callers] of some code, with those of its calls that can run it on the object it runs on, and its own object then. */
    internal class Reaching(val caller: Caller, val self: Receivers.Self?, val all: Caller)

    /** Those of [callers] that can run [code] on [self] (phase 7k). */
    internal fun reaching(code: Code, self: Receivers.Self?, callers: List<Caller>): List<Reaching> = callers.mapNotNull { caller ->
        if (caller.message != null) return@mapNotNull Reaching(caller, null, caller)
        val steps = caller.references.map { it to Receivers.above(it, (code as? MethodCode)?.method, code.home, self, Receivers.homeOf(it, caller.code.home), withTests) }.filter { it.second.possible }
        if (steps.isEmpty()) return@mapNotNull null
        val mine = steps.map { it.second.self }.reduce { a, b -> Receivers.either(a, b, caller.code.home, withTests) }
        Reaching(if (steps.size == caller.references.size) caller else Caller(caller.code).apply { steps.mapTo(references) { it.first } }, mine, caller)
    }

    /** The object [callee] runs on when [caller], itself on [self], runs it. */
    internal fun objectBelow(caller: Caller?, callee: Code, self: Receivers.Self?): Receivers.Self? {
        if (caller == null || caller.message != null) return null
        return caller.references.map { Receivers.next(it, (callee as? MethodCode)?.method, callee.home, Receivers.homeOf(it, caller.code.home), self, withTests) }
            .reduce { a, b -> Receivers.either(a, b, callee.home, withTests) }
    }

    /** Code on a way up: [down] is what it calls, with the calls in [by], one step closer to the start. */
    private class At(val code: Code, val self: Receivers.Self?, val depth: Int, val down: At?, val by: Caller?) {
        val state = keyOn(code.node.key, self?.id.orEmpty())
        fun has(caller: Reaching): Boolean =
            generateSequence(this) { it.down }.any { it.code.node.key == caller.caller.code.node.key && Receivers.canBeSame(it.self, caller.self) }
    }

    /**
     * Breadth first, so each entry point is reached by its shortest path and each method is visited once for each object it can run
     * on (with the look at the path so far that is also the cycle guard). Entry points end a path, but not one the code calls too
     * ([EntryPoint.alsoCalled]); so do methods nothing calls ([topOf]), and static initializers, which run when their class
     * loads. From an interface's method that carries a mapping the path
     * goes on to the controller that implements it, where the request enters. From a listener it goes on to the code that sends
     * what it listens to, and the listener stays an entry point of its own: other applications may send to it too.
     */
    fun callersUp(method: PsiMethod): CallerWalk {
        val start = At(MethodCode(method), null, 0, null, null)
        val seen = hashSetOf(start.state)
        val queue = ArrayDeque(listOf(start))
        val entries = LinkedHashMap<String, Pair<EntryPoint, At>>()
        val tops = ArrayList<Code>()
        val uncreated = LinkedHashSet<String>()
        val never = LinkedHashSet<String>()
        val loaded = LinkedHashSet<String>()
        val kept = LinkedHashSet<String>()
        val elsewhere = ArrayList<Code>()
        val onward = HashSet<String>()
        var cut = false
        var lost = false

        fun enter(entryPoint: EntryPoint, at: At) {
            val here = entryPoint.on(at.self)
            entries.merge(at.code.node.key, here to at) { (known, first), _ -> known.and(here) to first }
        }
        fun goOn(at: At, caller: Reaching) {
            val next = At(caller.caller.code, caller.self, at.depth + 1, at, caller.all)
            // On any object is already looked at: nothing new on one of them
            if (next.code.node.key !in seen && !at.has(caller) && seen.add(next.state)) queue += next
        }
        /** Follows [callers] of [at], or notes that the limit leaves some out no way has met yet. */
        fun goOn(at: At, callers: List<Reaching>) {
            if (at.depth < limits.callerDepth) callers.forEach { goOn(at, it) }
            else if (callers.any { it.caller.code.node.key !in seen && !at.has(it) }) cut = true
        }

        while (queue.isNotEmpty()) {
            ProgressManager.checkCanceled()
            val at = queue.removeFirst()
            val current = at.code
            val enters = (current as? MethodCode)?.let { code -> entered.getOrPut(code.node.key) { Enters(EntryPointDetector.servedBy(code.method), EntryPointDetector.detect(code.method)) } }
            val served = enters?.served.orEmpty()
            if (served.isNotEmpty()) {
                for ((entryPoint, controller) in served) {
                    if (!wasEntry(controller)) {
                        lost = true
                        continue
                    }
                    enter(entryPoint, At(MethodCode(controller), null, at.depth, at, null))
                }
                continue
            }
            val entryPoint = enters?.here
            if (entryPoint != null) {
                if (wasEntry(current.method)) enter(entryPoint, at) else lost = true
                if (!entryPoint.alsoCalled) {
                    goOn(at, senders(current).map { Reaching(it, null, it) })
                    continue
                }
            }
            if (current is InitCode && current.isStatic) {
                (if (at.by?.let(::isKept) == true) kept else loaded) += current.cls.name.orEmpty()
                continue
            }
            val callers = callers(current, viaImplementations = true)
            val reaching = reaching(current, at.self, callers)
            if (reaching.isNotEmpty()) onward += current.node.key
            when {
                callers.isEmpty() && current.node.key in lostCallers -> lost = true
                callers.isEmpty() && entryPoint != null -> Unit
                callers.isEmpty() -> when (val top = topOf(current)) {
                    is Top.NeverCreated -> never += top.cls
                    is Top.Created -> uncreated += top.cls
                    is Top.Library -> if (wasEntry(top.method)) enter(top.entryPoint, at) else lost = true
                    Top.Dynamic -> tops += current
                }
                reaching.isEmpty() -> elsewhere += current
                else -> goOn(at, reaching)
            }
        }

        val order = LinkedHashMap<String, List<String>>()
        val paths = entries.values.map { (entryPoint, top) ->
            val way = generateSequence(top) { it.down }.toList()
            for (at in way) order[at.code.node.key] = runOrders.getOrPut(at.code.node.key) { runOrderOf(at.code) }
            entryPath(entryPoint, way)
        }
        return CallerWalk(start.code.node, paths, tops.map(::inFull), cut, uncreated.toList(), loaded.toList(), never.toList(), order, lost, elsewhere.filter { it.node.key !in onward }.map(::inFull), if (paths.isEmpty()) unread(tops, uncreated) else emptyMap(), kept.toList(), if (paths.isEmpty()) marks(tops) else emptyMap(), if (paths.isEmpty()) named(tops) else emptyMap())
    }

    /** For [CallerWalk.named]. */
    internal fun named(tops: List<Code>): Map<String, List<String>> =
        tops.mapNotNull { top -> (top as? MethodCode)?.let { it.node.key to NamedMethods.places(it.method) } }.filter { it.second.isNotEmpty() }.toMap()

    /** For [CallerWalk.marks]. */
    internal fun marks(tops: List<Code>): Map<String, List<String>> =
        tops.mapNotNull { top -> (top as? MethodCode)?.let { it.node.key to EntryPointDetector.ownAnnotations(it.method) } }.filter { it.second.isNotEmpty() }.toMap()

    /** Whether [by] makes its calls only in a lambda or as `X::y`: they don't run when its own code does (phase 7p). */
    internal fun isKept(by: Caller): Boolean =
        by.references.isNotEmpty() && by.references.all { PsiTreeUtil.getParentOfType(it, PsiFunctionalExpression::class.java, false, PsiMember::class.java) != null }

    /** A [way] found going up, walked down again from its entry point: what that holds says on which object the next one runs. Notes how each calls the next. */
    private fun entryPath(entryPoint: EntryPoint, way: List<At>): EntryPath {
        val selves = ArrayList<Receivers.Self?>().apply { add(null) }
        noteFirst(way.first().code)
        for ((at, called) in way.zipWithNext()) {
            ProgressManager.checkCanceled()
            val self = selves.last()
            val ends = at.code.node.key to called.code.node.key
            if (at.by?.message != null) sentBetween[ends] = at.by.message else calledBetween += ends
            // The ways of a large branch share most of their steps
            selves += stepsDown.getOrPut(Triple(keyOn(ends.first, nameOf(self)), ends.second, at.by)) {
                whenCalled.getOrPut(keyOn(ends.first, nameOf(self)) to ends.second) { LinkedHashSet() } +=
                    if (at.by == null) conditions(at.code, called.code, emptyList()) else conditions(at.by, called.code, self)
                note(keyOn(ends.first, nameOf(self)), called.code) { waysOf(at.by) }
                Optional.ofNullable(objectBelow(at.by, called.code, self))
            }.orElse(null)
        }
        val onThisWay = way.zip(selves) { at, self -> nameOf(Receivers.both(at.self, self)) }
        return EntryPath(entryPoint, way.map { it.code.node }, selves.map(::nameOf), onThisWay)
    }

    /** How the calls of [caller] get to what it calls (phase 8d). */
    internal fun waysOf(caller: Caller?): List<CallWay> = when {
        caller == null -> listOf(CallWay.ITS_OWN)
        caller.message != null -> caller.references.map { CallWay.of(caller.message, it) }
        else -> caller.references.map { if (it == null) CallWay.ITS_OWN else CallWay.of(it) }
    }

    /** For [CallerWalk.unread]. */
    internal fun unread(tops: List<Code>, uncreated: Collection<String>): Map<String, String> {
        val found = LinkedHashMap<String, String>()
        fun add(key: String, search: () -> String?) {
            unreadFound.getOrPut(key) { Optional.ofNullable(search()) }.ifPresent { found[key] = it }
        }
        for (top in tops) if (top is MethodCode) add(top.node.key) { CallTargets.perhapsCalled(top.method, scope)?.let { "may be called $it" } ?: CallTargets.replacing(top.method, scope)?.let { "every call of it runs $it instead" } }
        for (name in uncreated) add(name) { NotRead.uses(project, name)?.let { "may be created $it" } }
        return found
    }

    /** The object each step already walked runs on, by the caller with its object, what it calls, and the calls. */
    private val stepsDown = HashMap<Triple<String, String, Caller?>, Optional<Receivers.Self>>()

    private val unreadFound = HashMap<String, Optional<String>>()

    private fun runOrderOf(code: Code): List<String> = when (code) {
        is MethodCode -> runOrder.of(code.method)
        is InitCode -> runOrder.of(code.member)
        is DefaultConstructor -> runOrder.ofJavaWritten(code.cls)
    }

    /** How code runs that nothing in the code calls, as far as it can be told. */
    internal sealed interface Top {
        /** A library calls [method], which overrides one of its own (phase 6b). */
        class Library(val entryPoint: EntryPoint, val method: PsiMethod) : Top

        /** A constructor: a framework may create [cls]. */
        class Created(val cls: String) : Top

        /** A constructor of a class whose constructors are all private: [cls] isn't meant to be created. */
        class NeverCreated(val cls: String) : Top

        data object Dynamic : Top
    }

    internal fun topOf(code: Code): Top {
        val created = createdClass(code)
        val name = created?.name.orEmpty()
        return when {
            created != null && created.constructors.size > 1 && isCreated(created) -> Top.Dynamic // by another constructor
            created != null && created.constructors.let { all -> all.isNotEmpty() && all.all { it.hasModifierProperty(PsiModifier.PRIVATE) } } -> Top.NeverCreated(name)
            created != null -> Top.Created(name)
            else -> (code as? MethodCode)?.let { own -> EntryPointDetector.calledByLibrary(own.method)?.let { Top.Library(it, own.method) } } ?: Top.Dynamic
        }
    }

    /** The class [code] creates when it's a constructor, written or not; null for any other code. */
    private fun createdClass(code: Code): PsiClass? = when {
        code is DefaultConstructor -> code.cls
        code is MethodCode && code.method.isConstructor -> code.method.containingClass
        else -> null
    }

    /** Whether the code creates a [cls], or a class that extends it (phase 7p). An enum's constants do. */
    private fun isCreated(cls: PsiClass): Boolean =
        cls.isEnum || CallTargets.inheritorsOf(cls).any { ProjectCode.isSource(it) && counts(it) } || CallTargets.creations(cls, scope).any(::counts)

    /** [code] as a reason names it: with its types where its class has another method, or constructor, called the same (phase 7p). */
    internal fun inFull(code: Code): MethodNode {
        val method = (code as? MethodCode)?.method?.takeIf(JavaMembers::isOneOfSeveral) ?: return code.node
        return code.node.copy(display = code.node.display + JavaMembers.methodSignature(method).removePrefix(method.name))
    }

    /** The methods [method] calls, [GraphLimits.calleeDepth] levels down, each level in the order they run ([RunOrder]). */
    fun calleesDown(method: PsiMethod): List<CalleeNode> = calleesDown(method, "")

    /** The same on the object that [EntryPath.objects] or [CalleeNode.on] of this builder's walks names [on]. */
    internal fun calleesDown(method: PsiMethod, on: String): List<CalleeNode> {
        noteFirst(MethodCode(method))
        return callees(method, level = 1, onPath = listOf(CallTargets.node(method).key to on), objects[on]?.takeIf { it.isValid })
    }

    /** [callers] already looked up, by key, while the code is [callersAsOf]: the walks of a large branch share most of their way up. */
    private val callersFound = HashMap<String, List<Caller>>()

    /** What comes in at a method, by its key: the walks up from hundreds of changes meet at the same methods. */
    private val entered = HashMap<String, Enters>()

    /** @param served as [EntryPointDetector.servedBy] says; [here]: as [EntryPointDetector.detect] does */
    private class Enters(val served: List<Pair<EntryPoint, PsiMethod>>, val here: EntryPoint?)
    private var callersAsOf = -1L

    /**
     * The code that runs [code], sorted by file and position: production code, and tests when asked [withTests].
     *
     * @param viaImplementations for a method with no body, calls to what implements it count too: the Flows tab reads the
     *   two as one (phase 4i-3)
     */
    internal fun callers(code: Code, viaImplementations: Boolean = false): List<Caller> {
        val now = PsiModificationTracker.getInstance(project).modificationCount
        if (now != callersAsOf) callersFound.clear()
        callersAsOf = now
        return callersFound.getOrPut("${code.node.key} $viaImplementations") { findCallers(code, viaImplementations) }
    }

    private fun findCallers(code: Code, viaImplementations: Boolean): List<Caller> {
        val callers = LinkedHashMap<String, Caller>()
        fun add(caller: Code?, reference: PsiElement? = null) {
            if (caller == null || caller.node.key == code.node.key) return
            if (!wasThere(caller, code)) {
                lostCallers += code.node.key
                return
            }
            callers.getOrPut(caller.node.key) { Caller(caller) }.references += reference
        }
        when (code) {
            is MethodCode -> {
                CallTargets.callsOf(code.method, scope, viaImplementations) { withTests || !ProjectCode.isTest(it) }.forEach { add(enclosingCode(it), it) }
                if (code.method.isConstructor && !code.method.hasParameters()) code.method.containingClass?.let(::launcher)?.let { add(it) }
            }
            // An instance initializer runs in each constructor that doesn't hand over to another with this(…)
            is InitCode -> creators(code.cls).forEach { add(it) }
            is DefaultConstructor -> {
                for (reference in Searches.uses(code.cls, scope)) {
                    val element = reference.element
                    if (counts(element) && createsWith(element)) add(enclosingCode(element), element)
                }
                // A subclass's constructors run it first, `super()` written or not; an anonymous one is a `new` above
                Searches.children(code.cls, scope, direct = true)
                    .filter { it !is PsiAnonymousClass && counts(it) }
                    .forEach { subclass -> creators(subclass).forEach { add(it) } }
                launcher(code.cls)?.let { add(it) }
            }
        }
        return callers.values.sortedWith(compareBy({ it.code.node.filePath.orEmpty() }, { it.code.node.line ?: 0 }))
    }

    /** The code that sends what [code], a listener, listens to, sorted as [callers]. */
    internal fun senders(code: Code): List<Caller> {
        val listener = (code as? MethodCode)?.method ?: return emptyList()
        val senders = LinkedHashMap<String, Pair<Code, MutableList<Sent>>>()
        for (sent in messages.sendersOf(listener)) {
            val sender = enclosingCode(sent.call)?.takeIf { it.node.key != code.node.key } ?: continue
            if (!wasSent(sent, sender.element, listener)) {
                notThen += "${sender.node.key} → ${code.node.key}"
                continue
            }
            senders.getOrPut(sender.node.key) { sender to ArrayList() }.second += sent
        }
        return senders.values.map { (sender, sent) ->
            val only = sent.mapNotNull { one -> one.conditions[listener]?.let { (one.call as PsiElement) to it } }.toMap()
            Caller(sender, sent.map { it.to(listener) }.reduce(MessageName::and), only).also { caller -> sent.mapTo(caller.references) { it.call } }
        }
    }

    /** Whether the commit shown had what [sent] says too, also the method of the project's own that hands it on. */
    private fun wasSent(sent: Sent, sender: PsiElement, listener: PsiMethod?): Boolean =
        then == null || then.sent(sender, listener) && sent.through?.let { then.sent(it, null) } != false

    /**
     * An instance `main` [cls] declares (Java 25, JEP 512): Java creates [cls] with its no-argument constructor and then
     * runs it, so the walk treats that `main` as what creates the class, and its flow shows the creation under it.
     */
    private fun launcher(cls: PsiClass): Code? = CallTargets.instanceMain(cls)?.let(::MethodCode)

    private fun counts(element: PsiElement): Boolean =
        element.containingFile is PsiJavaFile && PsiTreeUtil.getParentOfType(element, PsiDocComment::class.java) == null && (withTests || !ProjectCode.isTest(element))

    /** The constructors that create [cls] and run its instance initializers: the written ones, or Java's own. */
    private fun creators(cls: PsiClass): List<Code> {
        val written = cls.constructors
        if (written.isEmpty()) return listOf(DefaultConstructor(cls))
        return written.filterNot(::handsOver).map(::MethodCode)
    }

    /** A constructor that calls `this(…)`: the one it hands over to runs the initializers. */
    private fun handsOver(constructor: PsiMethod): Boolean = JavaPsiConstructorUtil.isChainedConstructorCall(CallTargets.constructorCall(constructor))

    /** A reference to a class that creates one: `new X(…)`, `new X() { … }` or `X::new`. */
    private fun createsWith(reference: PsiElement): Boolean = when (val parent = reference.parent) {
        is PsiNewExpression -> parent.classReference == reference && !parent.isArrayCreation
        is PsiAnonymousClass -> parent.baseClassReference == reference && parent.parent is PsiNewExpression
        is PsiMethodReferenceExpression -> parent.isConstructor && parent.qualifier == reference
        else -> false
    }

    /**
     * The code a reference sits in: its method, or the field or initializer block whose initializer holds it. A lambda
     * is part of the code around it; so is an anonymous or local class. A subclass with no constructor written, which
     * IntelliJ reports as calling its parent's constructor, is its own Java-written constructor.
     *
     * A method of an enum's constant, or of an anonymous class in static code, stands for itself: when Java loads the class it only makes
     * the object, and the method runs when somebody calls it (phases 7o and 7p). A test class's fields count as its tests' code, so its
     * anonymous classes don't.
     */
    internal fun enclosingCode(element: PsiElement): Code? {
        var member: PsiMember = PsiTreeUtil.getNonStrictParentOfType<PsiMember>(element, PsiMethod::class.java, PsiField::class.java, PsiClassInitializer::class.java)
            ?: return (element as? PsiClass)?.takeIf { it !is PsiAnonymousClass && !PsiUtil.isLocalClass(it) && it.constructors.isEmpty() }?.let(::DefaultConstructor)
        while (true) {
            val cls = member.containingClass ?: return null
            if (cls !is PsiAnonymousClass && !PsiUtil.isLocalClass(cls)) return code(member, cls)
            val around = PsiTreeUtil.getParentOfType<PsiMember>(cls, PsiMethod::class.java, PsiField::class.java, PsiClassInitializer::class.java) ?: return null
            val isInStaticCode = around !is PsiMethod && around.hasModifierProperty(PsiModifier.STATIC)
            if (member is PsiMethod && isInStaticCode && (cls is PsiEnumConstantInitializer || !ProjectCode.isTest(member))) return MethodCode(member)
            member = around
        }
    }

    private fun code(member: PsiMember, cls: PsiClass): Code = when (member) {
        is PsiMethod -> MethodCode(member)
        else -> InitCode(cls, member, CallTargets.initializer(member, cls), member.hasModifierProperty(PsiModifier.STATIC))
    }

    private fun callees(method: PsiMethod, level: Int, onPath: List<Pair<String, String>>, self: Receivers.Self?): List<CalleeNode> {
        val body = method.body ?: return emptyList()
        val found = LinkedHashMap<String, Triple<MethodNode, PsiMethod?, Receivers.Self?>>()
        fun add(node: MethodNode, psi: PsiMethod?, on: Receivers.Self? = null) {
            if (Receivers.goesRound(onPath, node.key, on?.id.orEmpty())) return
            val before = found[node.key]
            found[node.key] = if (before == null) Triple(node, psi, on) else before.copy(third = Receivers.either(before.third, on, psi?.containingClass, tests = false))
        }

        val caller = MethodCode(method)
        val written = LinkedHashMap<String, Pair<PsiMethod, LinkedHashMap<PsiElement, Condition?>>>() // called key -> its calls
        fun noteCall(key: String, target: PsiMethod, call: PsiElement, oneOf: Condition? = null) {
            written.getOrPut(key) { target to LinkedHashMap() }.second[call] = oneOf
        }

        fun addSource(target: PsiMethod, on: Receivers.Self?, call: PsiElement, oneOf: Condition? = null) {
            if (!wasThere(caller, MethodCode(target))) return
            val node = CallTargets.callee(target)
            add(node, target, on)
            noteCall(node.key, target, call, oneOf)
        }

        fun record(target: PsiMethod?, owner: PsiClass?, call: PsiElement) {
            if (target == null || CallTargets.isOnlyNoted(call)) return
            if (ProjectCode.isSource(target)) {
                if (ProjectCode.isTest(target)) return
                val versions = versions(call, target, caller.home, self)
                val oneOf = oneOf(target, versions, call)
                versions.forEach { (version, on) -> addSource(version, on, call, oneOf) }
            } else if (owner != null && ProjectCode.isSource(owner)) {
                val library = CallTargets.library(target, owner)
                val runs = Receivers.belowLibrary(call, target, caller.home, self, withTests)
                val oneOf = oneOf(CallTargets.names(library, runs))
                runs.versions.forEach { (version, on) -> addSource(version, on, call, oneOf) }
                if (!runs.library || CallTargets.isJdk(target)) return
                if (then == null || then.called(method, target.name)) {
                    add(library, null)
                    noteCall(library.key, target, call, oneOf)
                } else {
                    notThen += "${caller.node.key} → ${library.key}"
                }
            }
        }

        fun recordSent(sent: Sent) {
            val listeners = sent.listeners.filter { listener ->
                wasSent(sent, method, listener).also { if (!it) notThen += "${caller.node.key} → ${CallTargets.node(listener).key}" }
            }
            for (listener in listeners) {
                val node = CallTargets.node(listener)
                add(node, listener)
                sentBetween.merge(caller.node.key to node.key, sent.to(listener), MessageName::and)
                whenCalled.getOrPut(keyOn(caller.node.key, nameOf(self)) to node.key) { LinkedHashSet() } += Conditions.of(sent.call) + listOfNotNull(sent.conditions[listener])
                note(keyOn(caller.node.key, nameOf(self)), MethodCode(listener)) { listOf(CallWay.of(sent.to(listener), sent.call)) }
            }
            if (wasSent(sent, method, null)) sent.unlinked()?.let { sentToNobody.getOrPut(caller.node.key) { LinkedHashSet() } += it }
        }

        CallTargets.impliedConstructor(method)?.let { record(it, null, method) }
        // Finds every call (in the order the code reads); they are then put in the order they run, below
        body.accept(object : JavaRecursiveElementWalkingVisitor() {
            override fun visitMethodCallExpression(expression: PsiMethodCallExpression) {
                val target = expression.resolveMethod()
                record(target, target?.let { CallTargets.ownerOf(expression.methodExpression.qualifierExpression, it, expression) }, expression)
                messages.sent(expression)?.let(::recordSent)
                super.visitMethodCallExpression(expression)
            }

            override fun visitResourceList(list: PsiResourceList) {
                super.visitResourceList(list)
                for (resource in list) CallTargets.closer(resource)?.let { record(it, (resource.type as? PsiClassType)?.resolve(), resource) }
            }

            override fun visitPattern(pattern: PsiPattern) {
                CallTargets.takenApart(pattern).forEach { record(it, null, pattern) }
                super.visitPattern(pattern)
            }

            override fun visitNewExpression(expression: PsiNewExpression) {
                record(expression.resolveConstructor(), null, expression)
                super.visitNewExpression(expression)
            }

            override fun visitMethodReferenceExpression(expression: PsiMethodReferenceExpression) {
                val target = expression.resolve() as? PsiMethod
                record(target, target?.let { CallTargets.ownerOf(expression.qualifierExpression, it, expression) }, expression)
                messages.sent(expression)?.let(::recordSent)
                super.visitMethodReferenceExpression(expression)
            }
        })

        for ((key, call) in written) {
            val (target, calls) = call
            calledBetween += caller.node.key to key
            whenCalled.getOrPut(keyOn(caller.node.key, nameOf(self)) to key) { LinkedHashSet() } += conditions(caller, target, target.name, calls.keys.toList()) { calls[it] }
            if (then == null) waysIn.getOrPut(keyOn(caller.node.key, nameOf(self)) to key) { LinkedHashSet() } += calls.keys.map { if (it == method) CallWay.ITS_OWN else CallWay.of(it) }
            if (ProjectCode.isSource(target)) note(target, key)
        }

        val order = runOrders.getOrPut(CallTargets.node(method).key) { runOrder.of(method) }
        return RunOrder.sort(found.values.toList(), order) { it.first.key }.map { (node, psi, on) ->
            val last = level >= limits.calleeDepth
            val below = if (psi != null && !last) callees(psi, level + 1, onPath + (node.key to nameOf(on)), on) else emptyList()
            CalleeNode(node, below, more = psi != null && last && CallTargets.callsMore(psi), on = nameOf(on))
        }
    }

    companion object {
        /** Before an entry point's own method, in [entering]. */
        internal const val NOBODY = ""

        internal fun firstWay(code: Code): CallWay {
            val method = (code as? MethodCode)?.method ?: return CallWay(proxied = false)
            return CallWay(proxied = !Transactions.isTooEarly(method), if (Transactions.isAfterwards(method)) listOf(CallWay.Runner.AFTERWARDS) else emptyList())
        }

        /** [key], a method's, when it runs on the object named [on] (phase 7k). */
        internal fun keyOn(key: String, on: String): String = if (on.isEmpty()) key else "$key on $on"
    }
}

/**
 * What a call resolves to, shared by the walk down ([CallGraphBuilder.calleesDown]) and "Flow from here"
 * ([CallSequenceBuilder]), so both draw the same methods. Call inside a read action.
 */
internal object CallTargets {

    /**
     * The class a library method is called on, when that tells us something: `repository.save(..)` → OrderRepository.
     * An unqualified call counts only if the method is inherited, so a static-imported library method doesn't; in an inner class it
     * can be one of the class around it (phase 7o).
     */
    fun ownerOf(qualifier: PsiExpression?, target: PsiMethod, call: PsiElement): PsiClass? {
        if (qualifier == null) {
            val declaring = target.containingClass ?: return null
            return around(call) { it.isInheritor(declaring, true) }
        }
        (qualifier as? PsiReferenceExpression)?.resolve()?.let { if (it is PsiClass) return it }
        return (target.containingClass?.let { Receivers.classType(qualifier.type, it) } ?: qualifier.type as? PsiClassType)?.resolve()
    }

    /** The nearest class around [element] that is [what]: in an inner class a method without a name before it can be the outer one's. */
    fun around(element: PsiElement, what: (PsiClass) -> Boolean): PsiClass? =
        generateSequence(PsiTreeUtil.getParentOfType(element, PsiClass::class.java)) { PsiTreeUtil.getParentOfType(it, PsiClass::class.java) }.firstOrNull(what)

    /**
     * A reference that is a value written in an annotation: `@ShopGet("/x")` refers to `ShopGet.value()`, and IntelliJ's
     * usage search reports it, but it sets the attribute a framework reads; it doesn't call it. So it isn't a caller,
     * for the walk up or for the caller count (phase 4h-1, found in `runIde` on the demo). Java allows no calls inside
     * an annotation, so nothing real is lost.
     */
    fun isAnnotationValue(reference: PsiElement): Boolean = PsiTreeUtil.getNonStrictParentOfType(reference, PsiAnnotation::class.java) != null

    /**
     * The instance `main` Java starts [cls] with (Java 25, JEP 512), which first creates [cls]; null when Java runs a
     * static `main`, an inherited one, one in test code, or none. IntelliJ's own rule picks the one Java runs.
     */
    fun instanceMain(cls: PsiClass): PsiMethod? {
        val main = PsiMethodUtil.findMainMethod(cls) ?: return null
        if (main.containingClass != cls || main.hasModifierProperty(PsiModifier.STATIC) || ProjectCode.isTest(main)) return null
        return main
    }

    /** Methods [method] overrides or implements, as far up as they are this project's own (not a library's: every
     * `runnable.run()` in the project would otherwise be a call to each `run()` written in it). */
    fun projectSuperMethods(method: PsiMethod): List<PsiMethod> {
        val found = LinkedHashSet<PsiMethod>()
        val queue = ArrayDeque(method.findSuperMethods().toList() + declaredForAChild(method) + RepositoryParts.declared(method))
        while (queue.isNotEmpty()) {
            val superMethod = queue.removeFirst()
            if (ProjectCode.isSource(superMethod) && found.add(superMethod)) queue += superMethod.findSuperMethods()
        }
        return found.toList()
    }

    /** `class Book extends Item implements Named`: `Item.title` serves `Named.title`, though Item knows nothing of Named (phase 7j). */
    private fun declaredForAChild(method: PsiMethod): List<PsiMethod> {
        val cls = method.containingClass ?: return emptyList()
        if (cls.isInterface || !canBeOverridden(method) && !method.hasModifierProperty(PsiModifier.FINAL) || method.isConstructor || !method.hasModifierProperty(PsiModifier.PUBLIC)) return emptyList()
        return inheritorsOf(cls).flatMap { child ->
            // As the child sees them: Base's `update(T)` is what its `UserRepository.update(User)` runs (phase 7m)
            fun signature(one: PsiMethod) = one.getSignature(one.containingClass?.let { TypeConversionUtil.getClassSubstitutor(it, child, PsiSubstitutor.EMPTY) } ?: PsiSubstitutor.EMPTY)
            val mine = signature(method)
            InheritanceUtil.getSuperClasses(child).filter { it.isInterface && ProjectCode.isSource(it) && !cls.isInheritor(it, true) }
                .flatMap { it.findMethodsByName(method.name, false).toList() }
                .filter { !it.hasModifierProperty(PsiModifier.STATIC) && signature(it).let { its -> MethodSignatureUtil.areSignaturesEqual(its, mine) || MethodSignatureUtil.areSignaturesErasureEqual(its, mine) } }
        }.distinct()
    }

    /**
     * The versions of [target] that [call] can run (phase 7j), [target] itself first when it has code or a library reads it, then by name: those
     * of the classes the thing it is called on can be. Just [target] when there is none, or when it is no such call (`new`, `super.x()`).
     */
    fun runs(call: PsiElement, target: PsiMethod, includeTests: Boolean = false): List<PsiMethod> {
        if (!canBeOverridden(target)) return listOf(target)
        val versions = implementationsOf(target, includeTests)
        if (versions.size < MANY_VERSIONS) return runs(call, target, versions)
        // Every way through the call asks for them again, so they are kept (phase 7p)
        return CachedValuesManager.getCachedValue(call) {
            CachedValueProvider.Result.create(ConcurrentHashMap<Pair<PsiMethod, Boolean>, List<PsiMethod>>(), PsiModificationTracker.MODIFICATION_COUNT)
        }.getOrPut(target to includeTests) { runs(call, target, versions) }
    }

    private fun runs(call: PsiElement, target: PsiMethod, versions: List<PsiMethod>): List<PsiMethod> {
        val others = versions.filter { mayRun(call, target, it) }
        val itself = if (isAbstract(target)) others.isNotEmpty() && isLeftToALibrary(call, target) else mayRun(call, target, target)
        return (if (itself) listOf(target) + others else others).ifEmpty { listOf(target) }
    }

    /** The class names of the [versions] that [call], one of [called], can run; a lambda written for its interface is one more, without a name (phase 7k), unless the code itself makes the object ([NewObjects]) or has asked for its class ([AskedTypes]). */
    fun names(called: PsiMethod, versions: List<PsiMethod>, call: PsiElement): List<String> =
        apart(versions, versions.map(::className)) + listOfNotNull(A_LAMBDA.takeIf { versions != listOf(called) && isAbstract(called) && called.containingClass?.let { Receivers.canBeALambda(it) && (NewObjects.on(call)?.keys ?: Receivers.possible(it, tests = false))?.let(AskedTypes.before(call)::of)?.any(PsiClass::isInterface) != false } == true })

    /** The same for a call of a library's method, [library] as the step names it (phase 7o). */
    fun names(library: MethodNode, runs: Receivers.OfLibrary): List<String> =
        runs.versions.map { it.first }.let { versions -> apart(versions, versions.map(::className)) } + listOfNotNull(library.display.substringBefore('.').takeIf { runs.library })

    /** The [names] of the classes of [versions], those of one name told apart: by the class around them, the package, or the module. */
    private fun apart(versions: List<PsiMethod>, names: List<String>): List<String> {
        if (names.distinct().size == names.size) return names
        val longer = versions.mapIndexed { i, version ->
            val cls = version.containingClass
            listOf(
                names[i],
                generateSequence(cls?.containingClass) { it.containingClass }.fold(names[i]) { name, around -> "${around.name}.$name" },
                cls?.qualifiedName ?: names[i],
                "${names[i]} in ${ProjectCode.moduleOf(version)}",
            )
        }
        val counts = longer.first().indices.map { k -> longer.groupingBy { it[k] }.eachCount() }
        return longer.map { mine -> mine.indices.firstOrNull { k -> counts[k][mine[k]] == 1 }?.let(mine::get) ?: mine[0] }
    }

    /** The `close()` that `try (…)` ends with for [resource], as its type declares it (phase 7k). */
    fun closer(resource: PsiResourceListElement): PsiMethod? =
        (resource.type as? PsiClassType)?.resolve()?.findMethodsByName("close", true)?.firstOrNull { !it.hasParameters() }

    /** Whether `try (…)` can end [resource] with [method], a `close()`: by the rules of any other call ([callsOf]). `try (Closeable c = …)` closes nothing we know of (phase 7q). */
    fun closes(resource: PsiResourceListElement, method: PsiMethod): Boolean =
        closer(resource)?.let { own(it, listOf(method) + projectSuperMethods(method) + librarySuperMethods(method)) }
            ?.let { (ProjectCode.isSource(it) || isOnProjectType(resource, it, method)) && mayRun(resource, it, method) } == true

    /** What [pattern], `Range(var low, var high)`, runs: the record's methods for its values, where somebody wrote them (JLS 14.30.2, phase 7p). */
    fun takenApart(pattern: PsiPattern): List<PsiMethod> = (typeTakenApart(pattern)?.type as? PsiClassType)?.resolve()?.let(::writtenAccessors).orEmpty()

    /** The `Range` of a `Range(var low, var high)`; null for everything else. By the kind of its node: IntelliJ's interface for it is marked as one that can still change. */
    fun typeTakenApart(pattern: PsiElement?): PsiTypeElement? =
        pattern?.takeIf { PsiUtilCore.getElementType(it) == JavaElementType.DECONSTRUCTION_PATTERN }?.let { PsiTreeUtil.getChildOfType(it, PsiTypeElement::class.java) }

    /** The methods written in [record] that give one of its values, in the order of the values. */
    fun writtenAccessors(record: PsiClass): List<PsiMethod> =
        record.recordComponents.mapNotNull { value -> JavaMembers.methods(record).firstOrNull { it.name == value.name && !it.hasParameters() } }

    const val A_LAMBDA = "a lambda or method reference"

    /** The `super(…)` or `this(…)` in [constructor], one of its own statements; since Java 25 (JEP 513) others may stand before it (phase 7p). */
    fun constructorCall(constructor: PsiMethod): PsiMethodCallExpression? = constructor.body?.statements.orEmpty()
        .firstNotNullOfOrNull { ((it as? PsiExpressionStatement)?.expression as? PsiMethodCallExpression)?.takeIf(JavaPsiConstructorUtil::isConstructorCall) }

    /** The constructor of the parent class that Java runs first in [constructor], when that says neither `super(…)` nor `this(…)` (phase 7k). Null when nobody wrote it. */
    fun impliedConstructor(constructor: PsiMethod): PsiMethod? {
        if (!constructor.isConstructor || constructorCall(constructor) != null) return null
        return constructor.containingClass?.let(::parentsConstructor)
    }

    /**
     * The written constructor that `super()` means in [child]: the one without values, else the one that takes any number of them, `Parent(String... names)`
     * (phase 7p). Of several the one with the narrowest type; none that is out of reach.
     */
    fun parentsConstructor(child: PsiClass): PsiMethod? {
        val all = child.superClass?.takeIf(ProjectCode::isSource)?.constructors.orEmpty().filter { JavaPsiFacade.getInstance(child.project).resolveHelper.isAccessible(it, child, null) }
        val open = all.filter { it.isVarArgs && it.parameterList.parametersCount == 1 }
        fun type(of: PsiMethod) = of.parameterList.parameters.single().type
        return all.firstOrNull { !it.hasParameters() } ?: open.firstOrNull { one -> open.all { TypeConversionUtil.isAssignable(type(it), type(one)) } }
    }

    /** Whether [method] calls other code of the project than itself, simple calls ([TrivialCalls]) aside: what a walk that ends here leaves out. */
    fun callsMore(method: PsiMethod): Boolean = CachedValuesManager.getCachedValue(method) {
        val calls = PsiTreeUtil.findChildrenOfAnyType(method.body, PsiCallExpression::class.java, PsiMethodReferenceExpression::class.java)
        val found = calls.any { call ->
            val target = if (call is PsiCallExpression) call.resolveMethod() else (call as PsiMethodReferenceExpression).resolve() as? PsiMethod
            if (target == null || isOnlyNoted(call)) return@any false
            val run = if (ProjectCode.isSource(target) || !isOnProjectType((call as? PsiMethodCallExpression)?.methodExpression ?: call, target)) listOf(target)
            else Receivers.belowLibrary(call, target, method.containingClass, null, tests = false).versions.map { it.first }
            run.any { it != method && ProjectCode.isSource(it) && !ProjectCode.isTest(it) && !TrivialCalls.isTrivial(it) }
        }
        CachedValueProvider.Result.create(found, PsiModificationTracker.MODIFICATION_COUNT)
    }

    /**
     * Whether [call], written as a call of [target], can run [version], a method that overrides it. No for `super.x()`; no when
     * nothing can be both what it is called on and a [version]'s class (or hands over to it, [RepositoryParts]), or when what the code around
     * the call runs on has another version ([Receivers.canRunHere]); no when the types in angle brackets name classes that
     * have nothing to do with each other (what is held as `Listener<Master>` is no `Listener<Worker>`). What isn't sure counts.
     */
    fun mayRun(call: PsiElement, target: PsiMethod, version: PsiMethod): Boolean {
        if (version == target && (isAbstract(target) || !canBeOverridden(target))) return true
        if (isSuperCall(call)) return version == target
        Receivers.canRunHere(call, version)?.let { return it }
        Receivers.caught(typeOf(call)).ifEmpty { null }?.let { caught ->
            return if (caught.all { comesFromElsewhere(it, version, call) }) version == target else caught.any { canHave(it, null, version, call) }
        }
        val (held, substitutor) = heldAs(call, target) ?: return true
        val every = everyType(call).takeIf { it.size > 1 }.orEmpty()
        if (comesFromElsewhere(held, version, call, every)) return version == target
        return canHave(held, substitutor, version, call, every) || version != target && RepositoryParts.handsOver(held, substitutor, target, version)
    }

    /**
     * Whether no class of the project is both a [held] and each of [every], or passes what the code has asked with `instanceof`: then the object
     * comes from elsewhere and has the version written there (phases 7p and 7q). Of the project only the called method itself can still run. A
     * [version] of the tests can be handed to main code by a test, so then the tests' classes count too.
     */
    private fun comesFromElsewhere(held: PsiClass, version: PsiMethod, call: PsiElement, every: List<PsiClass> = emptyList()): Boolean {
        val asked = AskedTypes.before(call)
        return (NewObjects.on(call)?.keys ?: Receivers.possible(held, ProjectCode.isTest(call) || ProjectCode.isTest(version)))?.none { isAll(it, every) && asked.allows(it) } == true
    }

    /**
     * Every place in [scope] whose call can run [method]: of itself, or of a method of the project it overrides. IntelliJ's
     * search also reports calls of other versions, links in Javadoc, annotation values and names in strings
     * (`getMethod("save")`), and `import static` (phase 7p): those aren't calls of it. Where nobody writes the call it is added:
     * [closedIn], [takenApartIn] and an unwritten `super()`.
     *
     * @param viaImplementations a method without code counts the calls of what implements it too
     */
    fun callsOf(method: PsiMethod, scope: GlobalSearchScope, viaImplementations: Boolean, counts: (PsiElement) -> Boolean = { true }): Collection<PsiElement> {
        val calls = LinkedHashSet<PsiElement>()
        // A method without code isn't what a call on a wider type runs, unless a library reads it
        val targets = listOf(method) + if (isAbstract(method) && !isReadByALibrary(method)) emptyList() else projectSuperMethods(method) + librarySuperMethods(method)
        val implemented = viaImplementations && isAbstract(method)
        for (target in targets) {
            // findAll, not a for loop: iterating a Query directly uses Query.iterator(), which IntelliJ will remove
            for (reference in references(target, scope, implemented)) {
                val call = reference.element
                if (call in calls || call is PsiLiteral || call is PsiImportStaticReferenceElement || call.containingFile !is PsiJavaFile || !counts(call) || PsiTreeUtil.getParentOfType(call, PsiDocComment::class.java) != null || isAnnotationValue(call)) continue
                if (isOnlyNoted(call)) continue
                val called = reference.resolve() as? PsiMethod
                when {
                    // Nothing overrides a constructor. IntelliJ adds a `super()` too many where `this(…)` stands after other statements (phase 7p)
                    method.isConstructor -> if (call !is PsiMethod || constructorCall(call) == null) calls += call
                    called == null -> Unit // one of several, and it isn't known which: [unclearCalls]
                    implemented && MethodSignatureUtil.isSuperMethod(method, called) -> calls += call
                    else -> own(called, targets)?.let { if ((ProjectCode.isSource(it) || isOnProjectType(call, it, method)) && mayRun(call, it, method)) calls += call }
                }
            }
        }
        val unwritten = if (method.isConstructor) handedTo(method) + Searches.impliedElsewhere(method) else closedIn(method, scope) + takenApartIn(method, scope)
        return calls + unwritten.filter { it.containingFile.virtualFile in scope && counts(it) }
    }

    /** The resources of `try (…)` that end by running [method], a `close()`: no call is written, so they are looked for where they can stand (phase 7k). */
    private fun closedIn(method: PsiMethod, scope: GlobalSearchScope): List<PsiElement> = TryBlocks.filesClosing(method).filter { it in scope }
        .flatMap { file -> PsiTreeUtil.findChildrenOfType(PsiManager.getInstance(method.project).findFile(file), PsiResourceListElement::class.java) }
        .filter { closes(it, method) }

    /** Where a record is taken apart (`case Range(var low, var high)`) and so runs [method], its written `low()` (phase 7p). */
    private fun takenApartIn(method: PsiMethod, scope: GlobalSearchScope): List<PsiElement> {
        val record = method.containingClass?.takeIf { it.isRecord && method in writtenAccessors(it) } ?: return emptyList()
        return Searches.uses(record, scope).mapNotNull { it.element.parent?.parent }.filter { typeTakenApart(it) != null }
    }

    /** The `this(…)` and `super(…)` that run [constructor]. IntelliJ's search misses `outer.super(…)` and one that stands after other statements (phase 7p). */
    private fun handedTo(constructor: PsiMethod): List<PsiElement> {
        val cls = constructor.containingClass ?: return emptyList()
        return (listOf(cls) + inheritorsOf(cls).filter { it.isInheritor(cls, false) }).flatMap { it.constructors.asList() }
            .mapNotNull { constructorCall(it)?.methodExpression }.filter { it.resolve() == constructor }
    }

    /** Where main code may call [method] though no such call was found, to follow "may be called"; null when no such place is known. */
    fun perhapsCalled(method: PsiMethod, scope: GlobalSearchScope): String? = unclearCalls(method, scope) ?: NotRead.callsOf(method)

    /**
     * Where a call stands that means [method] or another one of its name, and IntelliJ can't tell which, because a class it needs is
     * missing: one that a build generates, or a library that isn't loaded (phase 7p). Such a call is no step, up or down.
     */
    private fun unclearCalls(method: PsiMethod, scope: GlobalSearchScope): String? {
        // IntelliJ's own search leaves some of them out, so by the name
        val calls = if (method.isConstructor) method.containingClass?.let { unclearlyCreated(it, scope) }.orEmpty()
            else unresolved(method.name, method.project).filter { call -> call.containingFile.virtualFile in scope && call.multiResolve(true).any { it.element == method } }
        val callers = calls.filter { !ProjectCode.isTest(it) && takesAsMany(method, it) }
            .mapNotNull { PsiTreeUtil.getParentOfType(it, PsiMember::class.java) }.mapNotNull { if (it is PsiMethod) node(it).display else it.containingClass?.name }.distinct().sorted()
        return if (callers.isEmpty()) null else "from ${listed(callers)}: IntelliJ can't tell which ${if (method.isConstructor) node(method).display else method.name} is meant"
    }

    /** Whether [method] takes as many values as [call] hands over. `Range::new` doesn't say how many. */
    private fun takesAsMany(method: PsiMethod, call: PsiElement): Boolean {
        val values = (call as? PsiCallExpression ?: call.parent as? PsiCallExpression)?.argumentList?.expressionCount ?: return true
        val wanted = method.parameterList.parametersCount
        return if (method.isVarArgs) values >= wanted - 1 else values == wanted
    }

    /** Every `new Range(…)`, `Range::new`, `this(…)` and `super(…)` that means one of several constructors of [cls], and it isn't known which. */
    private fun unclearlyCreated(cls: PsiClass, scope: GlobalSearchScope): List<PsiElement> {
        if (cls.constructors.size < 2) return emptyList()
        val created = creations(cls, scope).filter { (if (it is PsiNewExpression) it.resolveMethod() else (it as PsiMethodReferenceExpression).resolve()) == null }
        val handedOn = cls.constructors.mapNotNull(::constructorCall).filter(JavaPsiConstructorUtil::isChainedConstructorCall) +
            inheritorsOf(cls).filter { it.isInheritor(cls, false) }.flatMap { it.constructors.asList() }.mapNotNull(::constructorCall).filter(JavaPsiConstructorUtil::isSuperConstructorCall)
        return created + handedOn.filter { it.resolveMethod() == null }
    }

    private fun listed(names: List<String>): String = if (names.size <= 2) names.joinToString(" and ") else "${names[0]} and ${names.size - 1} others"

    /** Every `new Range(…)` and `Range::new` of [cls]. */
    fun creations(cls: PsiClass, scope: GlobalSearchScope): List<PsiElement> = Searches.uses(cls, scope).mapNotNull { named ->
        val place = named.element.parent.let { if (it is PsiAnonymousClass) it.parent else it }
        place.takeIf { it is PsiNewExpression && !it.isArrayCreation || it is PsiMethodReferenceExpression && it.isConstructor }
    }

    /**
     * The library's methods whose calls on a type of the project can run [method] (phase 7o): `IService.save` for `UserServiceImpl.save`, because
     * `UserService extends IService<User>` hands it on. None when no type of the project does, so that nothing is searched for each `run()`.
     */
    private fun librarySuperMethods(method: PsiMethod): List<PsiMethod> {
        val cls = method.containingClass ?: return emptyList()
        // Not "can it be overridden": the version of a final class or a record overrides the library's all the same
        if (method.isConstructor || method.hasModifierProperty(PsiModifier.STATIC) || method.hasModifierProperty(PsiModifier.PRIVATE)) return emptyList()
        return CachedValuesManager.getCachedValue(method) {
            val found = LinkedHashSet<PsiMethod>()
            for (child in inheritorsOf(cls) + cls) for (type in InheritanceUtil.getSuperClasses(child) + RepositoryParts.repositories(child).flatMap { InheritanceUtil.getSuperClasses(it) + it }) {
                if (type == cls || !ProjectCode.isSource(type) || type.isInheritor(cls, true)) continue
                type.findMethodsByName(method.name, true).filterTo(found) {
                    !ProjectCode.isSource(it) && isFollowed(it) && Receivers.version(type, it)?.let(ProjectCode::isSource) != true && Receivers.version(child, it) == method
                }
            }
            CachedValueProvider.Result.create(found.toList(), PsiModificationTracker.MODIFICATION_COUNT)
        }
    }

    /** Whether the versions the project has of a library's [method] are followed: not of what every object has, such as `equals` and `toString`. */
    fun isFollowed(method: PsiMethod): Boolean =
        canBeOverridden(method) && (method.findDeepestSuperMethods().toList() + method).none { it.containingClass?.qualifiedName == CommonClassNames.JAVA_LANG_OBJECT }

    /**
     * Whether [call], one of a library's [target], is made on a type of the project: as [ownerOf] says for the way down. A T is written in
     * the project, but [version] runs only if its bound or a child names one: `Range<T extends Comparable<T>>` compares no `Price` we know of.
     */
    private fun isOnProjectType(call: PsiElement, target: PsiMethod, version: PsiMethod? = null): Boolean {
        val name = nameOf(call)
        val on = if (call is PsiResourceListElement) (call.type as? PsiClassType)?.resolve() else if (name == null) null else ownerOf(name.qualifierExpression, target, call)
        if (on is PsiTypeParameter && version != null) return Receivers.belowLibrary(call, target, on.owner as? PsiClass, null, ProjectCode.isTest(call)).versions.any { it.first == version }
        return on != null && ProjectCode.isSource(on)
    }

    /** What the calls written as calls of [method] run when none of them can run it: every class that can be meant has its own version. */
    fun replacing(method: PsiMethod, scope: GlobalSearchScope): String? {
        if (isAbstract(method) || !canBeOverridden(method)) return null
        val calls = references(method, scope).filter { it.element is PsiReferenceExpression && !ProjectCode.isTest(it.element) && it.resolve() == method && !isOnlyNoted(it.element) }.map { it.element.parent as? PsiMethodCallExpression ?: it.element }
        val run = calls.flatMap { runs(it, method, includeTests = false) }.filter { it != method }.map { node(it).display }.distinct().sorted()
        return if (run.isEmpty()) null else if (run.size <= 2) run.joinToString(" or ") else "${run[0]} or ${run.size - 1} others"
    }

    /**
     * What IntelliJ's search finds for [target]. It goes through every file that has the name, for each method again: of a
     * `Command.execute` with hundreds of versions that took minutes (phase 7m, flowable). So for one with many, the places that have
     * the name are looked up once, grouped by the method they mean, and only IntelliJ's rule for one of each group is asked again.
     * [implemented]: the calls of what implements it too, which IntelliJ's search has by itself (phase 7q).
     */
    private fun references(target: PsiMethod, scope: GlobalSearchScope, implemented: Boolean = false): Collection<PsiReference> {
        val name = target.name
        val top = if (canBeOverridden(target)) (target.findDeepestSuperMethods().firstOrNull(ProjectCode::isSource) ?: target) else null
        if (top == null || replacedIn(top).size < MANY_VERSIONS) return Searches.uses(target, scope)
        val named = CachedValuesManager.getCachedValue(top) {
            val groups = named(name, top.project).groupBy { Triple(it.resolve() ?: it, it.parent is PsiMethodCallExpression, it is PsiMethodReferenceExpression) }.values.toList()
            CachedValueProvider.Result.create(groups, PsiModificationTracker.MODIFICATION_COUNT)
        }
        fun isOfTarget(one: PsiReferenceExpression) = one.isReferenceTo(target) || implemented && (one.resolve() as? PsiMethod)?.let { MethodSignatureUtil.isSuperMethod(target, it) } == true
        return named.filter { isOfTarget(it.first()) }.flatten().filter { it.containingFile.virtualFile in scope }
    }

    /** Every place of the project's code with the name of a method, a field or a variable called [name]. */
    private fun named(name: String, project: Project): List<PsiReferenceExpression> {
        val found = ConcurrentLinkedQueue<PsiReferenceExpression>()
        PsiSearchHelper.getInstance(project).processElementsWithWord({ element, _ ->
            if (element is PsiReferenceExpression && element.referenceName == name) found += element
            true
        }, Searches.java(GlobalSearchScope.projectScope(project)), name, UsageSearchContext.IN_CODE, true)
        // Several threads search: sorted, so that the same code always gives the same
        return found.distinct().sortedWith(compareBy({ it.containingFile.virtualFile.path }, { it.textOffset }))
    }

    /** The places with [name] of which IntelliJ can't tell what they mean. Looked up once for each name: hundreds of methods can share one. */
    private fun unresolved(name: String, project: Project): List<PsiReferenceExpression> = CachedValuesManager.getManager(project).getCachedValue(project) {
        CachedValueProvider.Result.create(ConcurrentHashMap<String, List<PsiReferenceExpression>>(), PsiModificationTracker.MODIFICATION_COUNT)
    }.getOrPut(name) { named(name, project).filter { it.resolve() == null } }

    private const val MANY_VERSIONS = 20

    /**
     * Whether something held as a [held], with these [types] in its brackets when they are known, can have [version] as it is written: a class
     * objects are made from has to be both and not have its own. Its brackets count, not those of the class that has the code: `Base<T>` fits
     * everything, but its only child is a `Base<Worker>` (phase 7o). A type no class of the project fills gets its objects from a library (a
     * Spring Data repository), which keeps it; an abstract class nobody extends does so only where nothing else can be there (phase 7p). In a test,
     * the tests' classes can be there too. What is held as `A & B` has to be [every] one of them, and what the code itself makes is one of
     * these ([NewObjects]). What it has asked with `instanceof` counts ([AskedTypes]).
     */
    private fun canHave(held: PsiClass, types: PsiSubstitutor?, version: PsiMethod, call: PsiElement, every: List<PsiClass> = emptyList()): Boolean {
        val cls = version.containingClass ?: return true
        val tests = ProjectCode.isTest(call)
        val cast = types != null && Receivers.isCast(nameOf(call)?.qualifierExpression)
        val brackets = types?.let { held.typeParameters.map(it::substitute) }
        val only = NewObjects.on(call)?.keys
        val asked = AskedTypes.before(call)
        return CachedValuesManager.getCachedValue(version) {
            CachedValueProvider.Result.create(ConcurrentHashMap<List<Any?>, Boolean>(), PsiModificationTracker.MODIFICATION_COUNT)
        }.getOrPut(listOf(held, brackets, tests, cast, only, asked, every)) {
            fun canBeThere(one: PsiClass) = asked.allows(one) && isAll(one, every + held) && (types == null || typesFit(held, types, one, cast = cast))
            fun has(one: PsiClass) = Receivers.isOne(Receivers.version(one, version), version) && canBeThere(one)
            val ones = only ?: Receivers.possible(if (InheritanceUtil.isInheritorOrSelf(held, cls, true)) held else cls, tests) ?: return@getOrPut true
            val (abstract, others) = ones.partition { !it.isInterface && it.hasModifierProperty(PsiModifier.ABSTRACT) }
            others.any(::has) || abstract.any(::has) && others.none(::canBeThere)
        }
    }

    /** The classes that have their own version of [method]. */
    private fun replacedIn(method: PsiMethod): List<PsiClass> = CachedValuesManager.getCachedValue(method) {
        val found = Searches.versions(method).mapNotNull { it.containingClass }
        CachedValueProvider.Result.create(found, PsiModificationTracker.MODIFICATION_COUNT)
    }

    /**
     * The one of [methods] that [called] is. By class name too: where a library's jar holds a copy of a class of this project, the
     * call resolves to the jar's, and IntelliJ reports it for the source.
     */
    private fun own(called: PsiMethod, methods: List<PsiMethod>): PsiMethod? = methods.firstOrNull { it == called }
        ?: called.containingClass?.qualifiedName?.let { name -> methods.firstOrNull { it.containingClass?.qualifiedName == name && MethodSignatureUtil.areSignaturesEqual(it, called) } }

    fun canBeOverridden(method: PsiMethod): Boolean = !method.isConstructor && PsiUtil.canBeOverridden(method)

    private fun isSuperCall(call: PsiElement): Boolean = PsiUtil.skipParenthesizedExprDown(nameOf(call)?.qualifierExpression) is PsiSuperExpression

    /** The name of the called method, with what stands before it: a call's, or a method reference. */
    private fun nameOf(call: PsiElement): PsiReferenceExpression? = (call as? PsiMethodCallExpression)?.methodExpression ?: call as? PsiReferenceExpression

    /**
     * Whether [call] is only noted down, not run (phase 7p): `linkTo(methodOn(OrderApi.class).find(id))`. What Spring gives out there
     * keeps which method was named, to write its address. So does what such a call gives: `methodOn(OrderApi.class).items().find(id)`.
     */
    fun isOnlyNoted(call: PsiElement): Boolean {
        if (call is PsiMethodReferenceExpression && namesAColumn(call)) return true
        val held = ArrayList<PsiLocalVariable>() // `OrderApi api = controller(OrderApi.class); api.find(id);`
        val chain = generateSequence(madeOn(call, held)) { madeOn(it, held) }.take(LONGEST_CHAIN)
        return chain.any(::givesANote) && held.all { MessageNames.unchanged(it) != null }
    }

    /** `eq(User::getName, name)`: MyBatis-Plus and its like read the column's name from the method reference, and never call it. */
    private fun namesAColumn(reference: PsiMethodReferenceExpression): Boolean =
        (reference.functionalInterfaceType as? PsiClassType)?.resolve()?.qualifiedName in COLUMN_NAMES &&
            PsiTreeUtil.getParentOfType(reference, PsiMethodCallExpression::class.java)?.resolveMethod()?.containingClass?.qualifiedName != "com.baomidou.mybatisplus.extension.toolkit.SimpleQuery"

    private val COLUMN_NAMES = setOf(
        "com.baomidou.mybatisplus.core.toolkit.support.SFunction", "com.mybatisflex.core.util.LambdaGetter", "tk.mybatis.mapper.weekend.Fn",
    )

    /** The call whose result [call] is made on, itself or kept in a local variable, which is then added to [held]. */
    private fun madeOn(call: PsiElement, held: MutableList<PsiLocalVariable>): PsiMethodCallExpression? {
        val on = PsiUtil.skipParenthesizedExprDown(nameOf(call)?.qualifierExpression)
        val variable = (on as? PsiReferenceExpression)?.resolve() as? PsiLocalVariable ?: return on as? PsiMethodCallExpression
        held += variable
        return PsiUtil.skipParenthesizedExprDown(variable.initializer) as? PsiMethodCallExpression
    }

    private fun givesANote(call: PsiMethodCallExpression): Boolean {
        val from = NOTE_GIVERS[call.methodExpression.referenceName] ?: return false
        return call.resolveMethod()?.containingClass?.qualifiedName?.startsWith(from) == true
    }

    /** Spring's methods whose result only notes what is called on it, and where they are declared. */
    private val NOTE_GIVERS = mapOf(
        "methodOn" to "org.springframework.hateoas.",
        "on" to "org.springframework.web.servlet.mvc.method.annotation.MvcUriComponentsBuilder",
        "controller" to "org.springframework.web.servlet.mvc.method.annotation.MvcUriComponentsBuilder",
    )

    private const val LONGEST_CHAIN = 100

    /** The class [call] is made on (a resource of `try (…)`: its own), with its types in angle brackets when they are known. Null: can't be told. */
    private fun heldAs(call: PsiElement, target: PsiMethod): Pair<PsiClass, PsiSubstitutor?>? {
        val declaring = target.containingClass ?: return null
        fun of(type: PsiType?) = Receivers.classType(type, declaring)?.resolveGenerics().let { it?.element to it?.substitutor }
        val name = nameOf(call)
        val qualifier = name?.qualifierExpression
        val (held, substitutor) = when {
            call is PsiResourceListElement -> of(call.type)
            name == null -> return null
            // The class around the call that has the method, itself or from a parent
            qualifier == null && name !is PsiMethodReferenceExpression ->
                around(call) { InheritanceUtil.isInheritorOrSelf(it, declaring, true) } to null
            qualifier is PsiReferenceExpression && qualifier.resolve() is PsiClass -> qualifier.resolve() as PsiClass to null
            else -> of(qualifier?.type ?: (name as? PsiMethodReferenceExpression)?.qualifierType?.type)
        }
        if (held is PsiTypeParameter) return classFor(held, target) to null
        return held?.let { it to substitutor }
    }

    /** Whether a [cls] is each of [all]: a record that is Startable is no `Task & Startable` (phase 7p). */
    fun isAll(cls: PsiClass, all: Collection<PsiClass>): Boolean = all.all { InheritanceUtil.isInheritorOrSelf(cls, it, true) }

    private fun everyType(call: PsiElement): List<PsiClass> {
        val parameter = (nameOf(call)?.qualifierExpression as? PsiReferenceExpression)?.resolve() as? PsiTypeParameter // `T::start`
        return parameter?.extendsListTypes?.flatMap(Receivers::allOf) ?: Receivers.allOf(typeOf(call))
    }

    /** The type of what stands before the dot of [call], or of a resource of `try (…)`. */
    private fun typeOf(call: PsiElement): PsiType? = if (call is PsiResourceListElement) call.type
        else nameOf(call).let { it?.qualifierExpression?.type ?: (it as? PsiMethodReferenceExpression)?.qualifierType?.type }

    /** Whether something can be a [held] and a [cls] at once: one extends the other, or a class of the project extends both. */
    private fun canBeBoth(held: PsiClass, cls: PsiClass): Boolean {
        if (InheritanceUtil.isInheritorOrSelf(cls, held, true) || InheritanceUtil.isInheritorOrSelf(held, cls, true)) return true
        if (!held.isInterface && !cls.isInterface) return false
        return inheritorsOf(cls).any { it.isInheritor(held, true) }
    }

    /**
     * Whether a [cls] can be held as a [held] with the types [substitutor] gives it. [exact]: they are the types it is, not only one it is
     * kept as. [cast]: the code casts it right there.
     */
    fun typesFit(held: PsiClass, substitutor: PsiSubstitutor, cls: PsiClass, exact: Boolean = false, cast: Boolean = false): Boolean {
        if (held.typeParameters.isEmpty() || !cls.isInheritor(held, true)) return true
        val own = TypeConversionUtil.getSuperClassSubstitutor(held, cls, PsiSubstitutor.EMPTY)
        return bracketsFit(held, substitutor, own, exact = true) || !exact && bracketsFit(held, substitutor, own, exact = false) && (cast || isKeptLoosely(cls, held))
    }

    /**
     * Whether the project's code somewhere keeps a [cls] as something without its brackets: as a [held], or as a type between the two. Only so
     * a `Handler<Sub>` can be where a `Handler<Base>` is written; Java itself demands the same type (phase 7o). Of a library's type it isn't known.
     */
    private fun isKeptLoosely(cls: PsiClass, held: PsiClass): Boolean =
        !ProjectCode.isSource(held) || (InheritanceUtil.getSuperClasses(cls) + cls).any { (it == held || it.isInheritor(held, true)) && it.hasTypeParameters() && isWrittenLoosely(it) }

    /** Whether main code leaves the brackets of a [cls] out, names its class (`Handler.class`) or casts to it. */
    private fun isWrittenLoosely(cls: PsiClass): Boolean = CachedValuesManager.getCachedValue(cls) {
        val found = Searches.uses(cls, GlobalSearchScope.projectScope(cls.project)).any { isLoose(it.element) }
        CachedValueProvider.Result.create(found, PsiModificationTracker.MODIFICATION_COUNT)
    }

    private fun isLoose(name: PsiElement): Boolean {
        val written = name.parent as? PsiTypeElement ?: return false
        val brackets = (name as? PsiJavaCodeReferenceElement)?.parameterList?.typeParameterElements
        return !ProjectCode.isTest(name) && (brackets.isNullOrEmpty() || PsiTreeUtil.getParentOfType(written, PsiTypeCastExpression::class.java)?.castType?.let { PsiTreeUtil.isAncestor(it, written, false) } == true)
    }

    /**
     * Whether main code makes or keeps a [cls] without its brackets (`new Machine()`, `Machine all`), so that it can be a `Machine` of anything.
     * Not for `Machine.class` and `x instanceof Machine`, which make none.
     */
    fun isUsedRaw(cls: PsiClass): Boolean = CachedValuesManager.getCachedValue(cls) {
        val found = Searches.uses(cls, GlobalSearchScope.projectScope(cls.project)).map { it.element }.any { name ->
            val place = name.parent
            name is PsiJavaCodeReferenceElement && !ProjectCode.isTest(name) && name.parameterList?.typeParameterElements.isNullOrEmpty() &&
                (place is PsiNewExpression || place is PsiTypeElement && place.parent !is PsiClassObjectAccessExpression && place.parent !is PsiInstanceOfExpression)
        }
        CachedValueProvider.Result.create(found, PsiModificationTracker.MODIFICATION_COUNT)
    }

    private fun bracketsFit(cls: PsiClass, here: PsiSubstitutor, there: PsiSubstitutor, exact: Boolean): Boolean =
        cls.typeParameters.all { fits(here.substitute(it), there.substitute(it), exact) }

    /**
     * Whether the types two pairs of angle brackets have can be the same, with what stands in brackets inside them (phase 7o). A
     * `Handler<Sub>` can be kept as a `Handler<Base>` with a cast, so one extending the other is enough, unless they have to be [exact]ly
     * the same. `?` and no type written fit everything; of `? extends User` and a type parameter their bounds count.
     */
    fun fits(here: PsiType?, there: PsiType?, exact: Boolean): Boolean {
        if (here is PsiPrimitiveType || there is PsiPrimitiveType) return here == there // what two arrays hold
        if (here is PsiArrayType && there is PsiArrayType) return fits(here.componentType, there.componentType, exact)
        // `byte[]` is an Object and Serializable, but no String and no Long
        if (here is PsiArrayType) named(there)?.let { return !exact && it.qualifiedName in ABOVE_ARRAYS }
        if (there is PsiArrayType) return fits(there, here, exact)
        val a = named(here)
        val b = named(there)
        if (a == null || b == null) return boundsFit(here, there, exact)
        val up = InheritanceUtil.isInheritorOrSelf(a, b, true)
        val down = InheritanceUtil.isInheritorOrSelf(b, a, true)
        if (if (exact) !up || !down else !up && !down) return false
        val wider = if (up) b else a
        return bracketsFit(wider, seenAs(wider, here), seenAs(wider, there), exact)
    }

    /** What [type], a [cls] or a class below it, has in the brackets of [cls]. */
    fun seenAs(cls: PsiClass, type: PsiType?): PsiSubstitutor =
        (type as PsiClassType).resolveGenerics().let { TypeConversionUtil.getSuperClassSubstitutor(cls, it.element!!, it.substitutor) }

    /** [fits] when one of the two only names limits: no `Builder<Order>` is an `ItemBuilder<T extends Item>`, and no `Sink<List<Host>>` a `Sink<? super List<Order>>` (phase 7o). */
    private fun boundsFit(here: PsiType?, there: PsiType?, exact: Boolean): Boolean {
        val a = Limits.of(here)
        val b = Limits.of(there)
        fun below(low: PsiType?, high: List<PsiType>) = low == null || high.all { if (exact) isBelow(low, it) else canMeet(low, it, false) }
        return below(a.low, b.high) && below(b.low, a.high) && a.high.all { one -> b.high.all { canMeet(one, it, exact) } }
    }

    /** Whether a [low] is a [high] too, with what stands in their brackets. What isn't known is. */
    private fun isBelow(low: PsiType, high: PsiType): Boolean {
        if (low is PsiPrimitiveType || high is PsiPrimitiveType) return low == high // what two arrays hold
        if (low is PsiArrayType && high is PsiArrayType) return isBelow(low.componentType, high.componentType)
        if (high is PsiArrayType) return named(low) == null
        val above = named(high) ?: return true
        if (low is PsiArrayType) return above.qualifiedName in ABOVE_ARRAYS
        val cls = named(low) ?: return true
        // Object by its name: modules with another JDK have an Object of their own
        if (above.qualifiedName == CommonClassNames.JAVA_LANG_OBJECT) return true
        return InheritanceUtil.isInheritorOrSelf(cls, above, true) && bracketsFit(above, seenAs(above, low), seenAs(above, high), exact = true)
    }

    /** Whether something can be a [one] and an [other]: a class below both, for all we know. Nothing is a `Crate<Order>` and a `Crate<Host>`. */
    private fun canMeet(one: PsiType, other: PsiType, exact: Boolean): Boolean {
        if (one is PsiArrayType && other is PsiArrayType) return canMeet(one.componentType, other.componentType, exact)
        if (one is PsiPrimitiveType || other is PsiPrimitiveType) return one == other
        if (other is PsiArrayType) return canMeet(other, one, exact)
        val cls = named(other) ?: return true
        if (one is PsiArrayType) return cls.qualifiedName in ABOVE_ARRAYS
        val mine = named(one) ?: return true
        val wider = if (InheritanceUtil.isInheritorOrSelf(mine, cls, true)) cls else if (InheritanceUtil.isInheritorOrSelf(cls, mine, true)) mine else return mine.isInterface || cls.isInterface
        return bracketsFit(wider, seenAs(wider, one), seenAs(wider, other), exact)
    }

    private val ABOVE_ARRAYS = setOf(CommonClassNames.JAVA_LANG_OBJECT, CommonClassNames.JAVA_LANG_CLONEABLE, CommonClassNames.JAVA_IO_SERIALIZABLE)

    /** What a type in angle brackets can be: one that is above [low] and below each of [high]. */
    private class Limits(val low: PsiType? = null, val high: List<PsiType> = emptyList()) {
        companion object {
            fun of(type: PsiType?): Limits = when (type) {
                is PsiCapturedWildcardType -> of(type.wildcard)
                is PsiWildcardType -> of(type.bound).let { if (type.isExtends) Limits(high = it.high) else Limits(low = it.low) }
                is PsiArrayType -> Limits(type, listOf(type))
                is PsiClassType -> when (val cls = type.resolve()) {
                    null -> Limits()
                    // `<T, J extends T>`: T is no class, only its own bounds say something; and of a `T extends Comparable<T>` that it is comparable
                    is PsiTypeParameter -> Limits(high = (InheritanceUtil.getSuperClasses(cls) + cls).filterIsInstance<PsiTypeParameter>().flatMap { it.extendsListTypes.toList() }
                        .filter { it.resolve() !is PsiTypeParameter }.mapNotNull(OwnBrackets::said))
                    else -> Limits(type, listOf(type))
                }
                else -> Limits()
            }
        }
    }

    /** The class [type] is; null for `?`, a type parameter, or no type written. */
    private fun named(type: PsiType?): PsiClass? = (type as? PsiClassType)?.resolve()?.takeIf { it !is PsiTypeParameter }

    fun inheritorsOf(cls: PsiClass): Collection<PsiClass> = CachedValuesManager.getCachedValue(cls) {
        CachedValueProvider.Result.create(Searches.children(cls, GlobalSearchScope.projectScope(cls.project)), PsiModificationTracker.MODIFICATION_COUNT)
    }

    /**
     * A method the JDK declares (`Enum.ordinal`, `Object.equals`, `Throwable.getMessage`), here inherited by a project
     * type. It isn't the boundary into a framework that "outside this project" is meant to show, so it is left out.
     */
    fun isJdk(method: PsiMethod): Boolean = method.containingClass?.qualifiedName?.startsWith("java.") == true

    fun isAbstract(method: PsiMethod): Boolean =
        method.body == null && (method.hasModifierProperty(PsiModifier.ABSTRACT) || method.containingClass?.isInterface == true)

    /**
     * Whether [method] has no code and still is what runs: a library makes the object while the application runs, from what is declared here,
     * a repository's `@Query`, a mapper's `@Select`, a client's address (phase 7o). So no class of the project fills its interface, no lambda
     * either, and something says that a library reads it: an annotation, or that it is a repository.
     */
    fun isReadByALibrary(method: PsiMethod): Boolean = isAbstract(method) && method.containingClass?.let { cls ->
        (isMadeByALibrary(cls) || cls.isInterface && method.annotations.any(::saysMore) && Receivers.isMadeOutside(cls)) && !RepositoryParts.replaces(cls, method)
    } == true

    /** Whether [cls] is a repository, a mapper or a client that no class of the project fills. */
    private fun isMadeByALibrary(cls: PsiClass): Boolean =
        cls.isInterface && (RepositoryParts.isRepository(cls) || cls.annotations.any { it.qualifiedName?.substringAfterLast('.') in MADE_BY_A_LIBRARY }) && Receivers.isMadeOutside(cls)

    /** Whether what [call] is made on can be something a library makes that has [target], a method without code, as it is declared there or in the library (`findById`). */
    private fun isLeftToALibrary(call: PsiElement, target: PsiMethod): Boolean {
        val types = CachedValuesManager.getCachedValue(target) {
            val declaring = target.containingClass
            val found = if (declaring == null) emptyList() else (inheritorsOf(declaring) + declaring).filter { cls ->
                isMadeByALibrary(cls) && !RepositoryParts.replaces(cls, target) && Receivers.version(cls, target)?.let { it == target || !ProjectCode.isSource(it) } == true
            }
            CachedValueProvider.Result.create(found, PsiModificationTracker.MODIFICATION_COUNT)
        }
        if (types.isEmpty()) return false
        val (held, substitutor) = heldAs(call, target) ?: return true
        return types.any { canBeBoth(held, it) && (substitutor == null || typesFit(held, substitutor, it)) }
    }

    private val MADE_BY_A_LIBRARY = setOf("Mapper", "FeignClient", "HttpExchange", "RegisterRestClient", "RepositoryDefinition")

    /** Not Java's own (`@Override`), nor one that only says whether something can be null. */
    private fun saysMore(annotation: PsiAnnotation): Boolean =
        annotation.qualifiedName?.let { !it.startsWith("java.lang.") && !it.substringAfterLast('.').contains("null", ignoreCase = true) } == true

    /**
     * The project's implementations of an abstract method, by name; test code only when [includeTests]. A declaration below it that a library
     * makes the object from is one too ([isReadByALibrary]).
     */
    fun implementationsOf(method: PsiMethod, includeTests: Boolean = false): List<PsiMethod> =
        CachedValuesManager.getCachedValue(method) {
            val found = (Searches.versions(method) + RepositoryParts.versions(method)).distinct()
                .filter { ProjectCode.isSource(it) && (!isAbstract(it) || isReadByALibrary(it)) }
                .map { it to node(it) }.sortedWith(compareBy({ it.second.display }, { it.second.key }, { it.second.filePath.orEmpty() })).map { it.first }
            CachedValueProvider.Result.create(found, PsiModificationTracker.MODIFICATION_COUNT)
        }.filter { includeTests || !ProjectCode.isTest(it) }

    /** A method found walking down, marked when it is a simple call ([TrivialCalls]) the Flows tab and diagrams hide. */
    fun callee(method: PsiMethod): MethodNode = node(method).copy(trivial = TrivialCalls.isTrivial(method))

    /**
     * A library method called on [owner], one of this project's types: the last step, with nowhere to open. A type
     * parameter (`M extends BaseMapper<E>`) isn't a class to name: the step takes the bound that has the method (4j-3).
     */
    fun library(method: PsiMethod, owner: PsiClass): MethodNode = node(method, classFor(owner, method), outsideProject = true).copy(trivial = TrivialCalls.isTrivial(method))

    private fun classFor(owner: PsiClass, method: PsiMethod): PsiClass {
        if (owner !is PsiTypeParameter) return owner
        val declaring = method.containingClass ?: return owner
        val bound = owner.extendsListTypes.mapNotNull { it.resolve() }.firstOrNull { InheritanceUtil.isInheritorOrSelf(it, declaring, true) }
        return bound?.let { classFor(it, method) } ?: declaring
    }

    /** Kept: its line is counted from the start of the file, and hundreds of methods can have the same callers (phase 7m). */
    fun node(method: PsiMethod): MethodNode = CachedValuesManager.getCachedValue(method) {
        CachedValueProvider.Result.create(node(method, method.containingClass, outsideProject = false), PsiModificationTracker.MODIFICATION_COUNT)
    }

    /** The class [method] is in, as a reader would say it: an anonymous one by what it is one of (phase 7j). */
    fun className(method: PsiMethod): String = method.containingClass?.let(::className) ?: "?"

    private fun className(cls: PsiClass): String = when (cls) {
        is PsiEnumConstantInitializer -> "${cls.enumConstant.containingClass?.name}.${cls.enumConstant.name}"
        is PsiAnonymousClass -> "anonymous ${cls.baseClassReference.referenceName}"
        else -> cls.name ?: "?"
    }

    /** The full name; a class inside a method has none, so it takes the one of the class around it and where it stands. */
    private fun classKey(cls: PsiClass): String =
        cls.qualifiedName ?: PsiTreeUtil.getParentOfType(cls, PsiClass::class.java)?.let { "${classKey(it)}$${cls.name.orEmpty()}@${cls.textOffset}" } ?: className(cls)

    /**
     * A field whose initializer makes a call (`OrderService.rules`, keyed as the change map keys fields), or an
     * initializer block (`OrderService initializer`, `OrderService static initializer`; one node per class and kind).
     */
    fun initializer(member: PsiMember, cls: PsiClass): MethodNode {
        val fqn = cls.qualifiedName ?: cls.name.orEmpty()
        val static = member.hasModifierProperty(PsiModifier.STATIC)
        val (key, display) = when (member) {
            is PsiField -> JavaMembers.fieldKey(fqn, member) to "${cls.name}.${member.name}"
            else -> "$fqn#${if (static) "static {}" else "{}"}" to "${cls.name} ${if (static) "static initializer" else "initializer"}"
        }
        val offset = (member as? PsiField)?.nameIdentifier?.textOffset ?: member.textOffset
        return MethodNode(key, display, member.containingFile?.virtualFile?.path, lineOf(member, offset))
    }

    /** The constructor Java writes for a class with none: `new OrderService`, keyed as a written `OrderService()` would be. */
    fun defaultConstructor(cls: PsiClass): MethodNode {
        val fqn = classKey(cls)
        return MethodNode("$fqn#${cls.name}()", "new ${cls.name}", cls.containingFile?.virtualFile?.path, lineOf(cls, JavaMembers.nameOffset(cls)))
    }

    private fun lineOf(element: PsiElement, offset: Int): Int? =
        element.containingFile?.let { Lines.at(it, offset) }

    private fun node(method: PsiMethod, owner: PsiClass?, outsideProject: Boolean): MethodNode {
        val className = owner?.let(::className) ?: "?"
        val display = if (method.isConstructor) "new $className" else "$className.${method.name}"
        val key = JavaMembers.methodKey(owner?.let(::classKey) ?: className, method)
        if (outsideProject) return MethodNode(key, display, null, null, outsideProject = true)
        val file = method.containingFile
        // One that Java or Lombok writes stands nowhere: it opens at what it is made from (a record's value, a field, a class)
        val written = method.navigationElement.takeIf { it !is PsiMethod && it.containingFile == file }
        val offset = if (written == null) JavaMembers.nameOffset(method) else (written as? PsiNameIdentifierOwner)?.nameIdentifier?.textOffset ?: written.textOffset
        val line = file?.let { Lines.at(it, offset) }
        return MethodNode(key, display, file?.virtualFile?.path, line, sql = isQueryMethod(method))
    }

    /** MyBatis's query annotations, by the name written (as the query rule reads them). */
    private val QUERY_ANNOTATIONS = setOf("Select", "Insert", "Update", "Delete")

    /**
     * A mapper interface method that carries its own SQL (`@Select("…")`): a flow shows it as an SQL step, as it shows a
     * statement of a mapper XML file (phase 4f-2).
     */
    fun isQueryMethod(method: PsiMethod): Boolean =
        method.containingClass?.isInterface == true && method.modifierList.annotations.any { it.nameReferenceElement?.referenceName in QUERY_ANNOTATIONS }
}
