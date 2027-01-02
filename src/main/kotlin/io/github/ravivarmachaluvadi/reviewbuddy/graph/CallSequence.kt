package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.psi.JavaTokenType
import com.intellij.psi.PsiAssertStatement
import com.intellij.psi.PsiBreakStatement
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassInitializer
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiConditionalExpression
import com.intellij.psi.PsiContinueStatement
import com.intellij.psi.PsiDoWhileStatement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiExpressionList
import com.intellij.psi.PsiField
import com.intellij.psi.PsiForStatement
import com.intellij.psi.PsiForeachStatement
import com.intellij.psi.PsiIfStatement
import com.intellij.psi.PsiInstanceOfExpression
import com.intellij.psi.PsiLabeledStatement
import com.intellij.psi.PsiLambdaExpression
import com.intellij.psi.PsiLoopStatement
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiMethodReferenceExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiNewExpression
import com.intellij.psi.PsiPattern
import com.intellij.psi.PsiPolyadicExpression
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiReturnStatement
import com.intellij.psi.PsiStatement
import com.intellij.psi.PsiSwitchBlock
import com.intellij.psi.PsiSwitchLabelStatement
import com.intellij.psi.PsiSwitchLabelStatementBase
import com.intellij.psi.PsiSwitchLabeledRuleStatement
import com.intellij.psi.PsiThrowStatement
import com.intellij.psi.PsiTryStatement
import com.intellij.psi.PsiWhileStatement
import com.intellij.psi.PsiYieldStatement
import com.intellij.psi.util.PsiTreeUtil

/** One thing a method does, in the order it runs: a call, or a block of calls that only sometimes run. */
sealed interface SeqEvent

/**
 * Where a call is written: the file's full path, the 0-based line (of the method's name, for a chained call) and the
 * 0-based column of the called method's name on that line, in characters (phase 4i-2: two calls on one line).
 */
data class CallSite(val filePath: String?, val line: Int?, val column: Int? = null)

/**
 * A call.
 *
 * @param callerClass the full name of the class making the call, e.g. `shop.order.OrderService`
 * @param isPrivate the called method is private (the "private methods" filter hides it, keeping the calls it makes)
 * @param recursive the called method is already being run further up: drawn, but not expanded again
 * @param inner what the called method does in turn, as deep as the depth setting goes
 * @param setup a setup step of a client chain ([ClientChains.isSetupStep]): "Flow from here" draws it only with simple
 *   calls shown (phase 4i-1)
 * @param remote the call crosses the network ([ClientChains.isRemote]): drawn as a dashed "RPC" arrow (phase 4i-1)
 * @param under the conditions it runs under inside the calling method, outer first ([Conditions]), for the flowchart's arrows (phase 7d)
 * @param message not a call: a message is sent, and [method] listens to it (phase 7c)
 * @param more [method] calls more of the project's code, below the depth setting (phase 7k)
 * @param entering how the call gets there and what Spring does around [method] (phase 8d); [boundary], what follows from that, is worked out
 *   when the call is drawn ([Boundaries.mark]), since it depends on who calls the first method
 * @param path which call this is, for going into it step by step ([CallSequenceBuilder.steps]); empty in a walk of the whole
 */
data class SeqCall(
    val method: MethodNode,
    val callerClass: String,
    val site: CallSite,
    val isPrivate: Boolean,
    val recursive: Boolean,
    val inner: List<SeqEvent>,
    val setup: Boolean = false,
    val remote: Boolean = false,
    val under: List<Condition> = emptyList(),
    val message: MessageName? = null,
    val more: Boolean = false,
    val entering: Entering? = null,
    val boundary: Boundary = Boundary.NOTHING,
    val path: CallPath = emptyList(),
) : SeqEvent

/** A message to no listener that is known (phase 7c). [path] as a call's. */
data class SeqSend(val callerClass: String, val site: CallSite, val send: UnlinkedSend, val path: CallPath = emptyList()) : SeqEvent

/**
 * One call among all below the method a walk starts at (phase 9a): for each call on the way to it, the method's key and the how-manieth
 * call of that method it is in its caller. So it is still the same one after an edit elsewhere in the method.
 */
typealias CallPath = List<String>

/**
 * [TRY], [SCOPE] and [EXIT] are only in a walk for going through it step by step ([CallSequenceBuilder.steps]), and are never drawn:
 * - [TRY]: the branches are what it tries, each `catch`, and last the `finally`;
 * - [SCOPE]: a lambda or a labelled block, which a `return` or `break` in it leaves;
 * - [EXIT]: a statement that leaves something ([BlockSteps.exit]). It has no branches.
 */
enum class BlockKind { ALT, OPT, LOOP, TRY, SCOPE, EXIT }

/**
 * One branch of a block. [label] is e.g. "if discountCode != null", "case 1, 2", "on IOException"; empty for a plain `else`.
 *
 * @param full the label uncut, for a hover
 * @param runsOn a `case` that ends with no `break`: the next one runs after it
 */
data class SeqBranch(val label: String, val events: List<SeqEvent>, val full: String = label, val runsOn: Boolean = false)

/** Calls that run only in some cases ([BlockKind.ALT], [BlockKind.OPT]) or repeatedly ([BlockKind.LOOP]). [steps]: null in a walk of the whole. */
data class SeqBlock(val kind: BlockKind, val branches: List<SeqBranch>, val steps: BlockSteps? = null) : SeqEvent

/** How a [SeqBlock.steps] leaves the code around it. [THROW] goes on through the callers, to the first `try` with a `catch`. */
enum class Exit(val words: String?) {
    RETURN("returns"), THROW("throws"), BREAK("leaves the loop"), CONTINUE("goes on with the next round"),

    /** The `break` of a `switch`, a `yield`. */
    QUIET(null),
}

/**
 * What only going through a walk step by step asks of a block (phase 9a).
 *
 * @param id what an [Exit] names as the one it leaves ([to]); 0 is the method
 * @param key which block this is, to remember the way chosen in it
 * @param asks the reader says which branch runs; a loop and the second half of `a && b()` don't ask
 * @param complete one of the branches runs in any case, so "none of these" is no way
 * @param site where it is written
 */
data class BlockSteps(
    val id: Int = -1,
    val key: String = "",
    val asks: Boolean = false,
    val complete: Boolean = false,
    val site: CallSite = CallSite(null, null),
    val exit: Exit? = null,
    val to: Int = METHOD,
) {
    companion object {
        const val METHOD = 0
    }
}

/** Everything [start] does, in run order. [truncated]: the walk stopped at [CallSequenceBuilder.MAX_CALLS] calls. [entering]: when nobody known calls it. */
data class CallSequence(val start: MethodNode, val events: List<SeqEvent>, val truncated: Boolean, val entering: Entering? = null)

/**
 * Walks a method's calls in the order they run, for "Flow from here". It reads the code as it is now, unsaved edits
 * included (IntelliJ's parsed code follows the editor once the document is committed).
 *
 * - **Order:** a qualifier runs before the call on it, and arguments before the call that takes them, so
 *   `format(load(id).total(), header())` gives load, total, header, format.
 * - **Blocks:** `if`/`else if`/`else`, `switch` and `?:` give an `alt` (an `if` with no `else`: `opt`); `for`, for-each,
 *   `while` and `do` a `loop`; `catch` blocks an `opt` (several: an `alt`, at most one runs). Code that decides (a
 *   condition, a switch's value, a for-each's collection) runs before the block or, for a loop's condition, inside it.
 *   A block with no calls in it isn't kept. `a || b()` and `a && b()` put `b()` in an `opt` "only when …" (phase 4i-1).
 * - **Client chains** (phase 4i-1, [ClientChains]): each call says whether it is a setup step of a chain and whether it
 *   crosses the network. Only "Flow from here" draws differently for them; the Flows tab's order reads every call.
 * - **Which method:** resolved as the walk down does ([CallTargets.runs]): a call through an interface goes to the project's
 *   implementation, one of a method with code to it or a child's version; with two or more it is an `alt` "one of these runs"; a library method called on a project type is a
 *   last step; the JDK's own methods aren't drawn.
 * - **Lambdas:** a lambda, method reference or anonymous class handed to a call runs when that call runs it, so its
 *   calls come right after that call. One handed off for later (an executor) is still drawn there.
 * - **Messages** (phase 7c, [MessageLinks]): a listener of the project comes right after the call that sends to it, as a call
 *   with [SeqCall.message]; when none is known a [SeqSend] stands there.
 * - **Limits:** [depth] levels of calls (1 = only the calls the method itself makes); a method already being run further
 *   up is drawn once, not expanded; the walk stops after [MAX_CALLS] calls.
 * - Started in main code, test code is never walked into; started in a test, the test's helpers are.
 * - [javaWrittenConstructors] (for the Flows tab's run order, phase 4h-2; off for "Flow from here"): `new X()`, `new X()
 *   { … }` and `X::new` of a project class with no constructor written are calls to the constructor Java writes for it
 *   ([CallTargets.defaultConstructor]), which runs X's field initializers. Off, they resolve to nothing and aren't drawn.
 *
 * - [messages]: null follows none; nor does a walk that starts in a test, which has no broker.
 *
 * - [opened] (phase 9a, null for a walk of the whole): only these calls are walked into, whatever the depth, and the walk tells in
 *   [SeqBlock.steps] what going through it step by step needs to know: which way ends the method, and what a `catch` belongs to.
 *
 * Call [build] inside a read action, in smart mode. One builder walks one method at a time.
 */
class CallSequenceBuilder internal constructor(
    private val project: Project,
    private val depth: Int,
    private val javaWrittenConstructors: Boolean,
    private val messages: MessageLinks?,
    private val opened: Opened? = null,
) {

    /** The calls walked into. [privates]: also every private method, since the filter that hides them shows the calls they make. */
    internal class Opened(val calls: Set<CallPath>, val privates: Boolean)

    constructor(project: Project, depth: Int = DEFAULT_DEPTH, javaWrittenConstructors: Boolean = false) : this(project, depth, javaWrittenConstructors, MessageLinks(project))

    private var calls = 0
    private var truncated = false
    private var includeTests = false

    init {
        require(depth >= 1) { "depth must be at least 1" }
    }

    fun build(method: PsiMethod): CallSequence {
        calls = 0
        truncated = false
        includeTests = ProjectCode.isTest(method)
        val start = CallTargets.node(method)
        val events = Walk(level = 1, stack = listOf(start.key to ""), callerClass = classOf(start), within = method).all(method)
        return CallSequence(start, events, truncated, if (javaWrittenConstructors) null else Entering(setOf(CallGraphBuilder.firstWay(CallGraphBuilder.MethodCode(method))), Transactions.around(method)))
    }

    /**
     * What a piece of [owner]'s code runs, in run order: a field's initializer, an initializer block, or one statement
     * of a constructor (phase 4h-2). The same walk as [build], starting at [code] instead of a method's body.
     */
    fun eventsOf(code: PsiElement?, owner: PsiMember): List<SeqEvent> {
        calls = 0
        truncated = false
        includeTests = ProjectCode.isTest(owner)
        val ownerKey = (owner as? PsiMethod)?.let { CallTargets.node(it).key }
        val cls = owner.containingClass?.let { it.qualifiedName ?: it.name }.orEmpty()
        return Walk(level = 1, stack = listOfNotNull(ownerKey?.let { it to "" }), callerClass = cls, within = owner).events(code)
    }

    /** The calls one method makes ([within]), at [level] (1 = the method drawn from), with [stack] the methods being run above and their objects, on [self]. */
    private inner class Walk(private val level: Int, private val stack: List<Pair<String, String>>, private val callerClass: String, private val within: PsiMember, private val self: Receivers.Self? = null, private val path: CallPath = emptyList()) {

        /** How often each call, message and block came up in this method so far (phase 9a). */
        private val seen = HashMap<String, Int>()

        private fun numbered(name: String): String = "$name@${seen.merge(name, 1, Int::plus)}"

        /** All of a method: a constructor's parent's first, when Java runs that by itself (phase 7k). */
        fun all(method: PsiMethod): List<SeqEvent> = ArrayList<SeqEvent>().also { out ->
            CallTargets.impliedConstructor(method)?.let { record(it, null, method, method, out) }
            visit(method.body, out)
        }

        fun events(element: PsiElement?): List<SeqEvent> = ArrayList<SeqEvent>().also { visit(element, it) }

        private fun visit(element: PsiElement?, out: MutableList<SeqEvent>) {
            if (element == null) return
            ProgressManager.checkCanceled()
            when (element) {
                is PsiIfStatement -> ifChain(element, out)
                is PsiSwitchBlock -> switch(element, out)
                is PsiForeachStatement -> {
                    visit(element.iteratedValue, out)
                    loop(element, out) { visit(element.body, it) }
                }
                is PsiForStatement -> {
                    visit(element.initialization, out)
                    loop(element, out) {
                        visit(element.condition, it)
                        visit(element.body, it)
                        visit(element.update, it)
                    }
                }
                is PsiWhileStatement -> loop(element, out) {
                    visit(element.condition, it)
                    visit(element.body, it)
                }
                is PsiDoWhileStatement -> loop(element, out) {
                    visit(element.body, it)
                    visit(element.condition, it)
                }
                is PsiTryStatement -> tryStatement(element, out)
                is PsiConditionalExpression -> {
                    visit(element.condition, out)
                    block(
                        BlockKind.ALT,
                        listOf(branch("if ${text(element.condition)}", events(element.thenExpression)), SeqBranch("", events(element.elseExpression))),
                        out,
                        element,
                        complete = true,
                    )
                }
                is PsiMethodCallExpression -> {
                    val qualifier = element.methodExpression.qualifierExpression
                    visit(qualifier, out)
                    val later = arguments(element.argumentList, out)
                    val target = element.resolveMethod()
                    val marks = if (target == null) Marks() else Marks(setup = ClientChains.isSetupStep(element), remote = ClientChains.isRemote(target))
                    record(target, target?.let { CallTargets.ownerOf(qualifier, it, element) }, element, element.methodExpression.referenceNameElement ?: element, out, marks)
                    if (!includeTests) messages?.sent(element)?.let { sent(it, element.methodExpression.referenceNameElement ?: element, out) }
                    later.forEach { visit(it, out) }
                }
                is PsiNewExpression -> {
                    visit(element.qualifier, out)
                    element.arrayDimensions.forEach { visit(it, out) }
                    visit(element.arrayInitializer, out)
                    val later = element.argumentList?.let { arguments(it, out) }.orEmpty()
                    val constructor = element.resolveConstructor()
                    if (constructor != null) {
                        record(constructor, null, element, element, out)
                    } else if (!element.isArrayCreation) {
                        javaWritten(element.anonymousClass?.baseClassType?.resolve() ?: element.classReference?.resolve() as? PsiClass, element, out)
                    }
                    later.forEach { visit(it, out) }
                    element.anonymousClass?.let { classBody(it, out) }
                }
                is PsiMethodReferenceExpression -> {
                    val qualifier = element.qualifierExpression
                    visit(qualifier, out)
                    val target = element.resolve() as? PsiMethod
                    if (target == null && element.isConstructor) {
                        javaWritten((qualifier as? PsiReferenceExpression)?.resolve() as? PsiClass ?: (element.qualifierType?.type as? PsiClassType)?.resolve(), element, out)
                    } else {
                        record(target, target?.let { CallTargets.ownerOf(qualifier, it, element) }, element, element.referenceNameElement ?: element, out)
                        if (!includeTests) messages?.sent(element)?.let { sent(it, element.referenceNameElement ?: element, out) }
                    }
                }
                is PsiLambdaExpression -> scope(element, out) { visit(element.body, it) }
                is PsiInstanceOfExpression -> {
                    visit(element.operand, out)
                    block(BlockKind.OPT, listOf(branch(Conditions.fits(element), events(element.pattern))), out)
                }
                is PsiPattern -> {
                    CallTargets.takenApart(element).forEach { record(it, null, element, element, out) }
                    children(element, out)
                }
                is PsiAssertStatement -> {
                    val inside = ArrayList(events(element.assertCondition))
                    block(BlockKind.OPT, listOf(branch(Conditions.asserted(element.assertCondition), events(element.assertDescription))), inside)
                    block(BlockKind.OPT, listOf(branch(Conditions.asserted(), inside)), out)
                }
                is PsiReturnStatement, is PsiThrowStatement, is PsiBreakStatement, is PsiContinueStatement, is PsiYieldStatement -> {
                    children(element, out)
                    exit(element, out)
                }
                is PsiLabeledStatement -> scope(element.statement ?: element, out) { children(element, it) }
                is PsiClass -> Unit // a local class: its code runs when it is called, and is walked then
                is PsiPolyadicExpression ->
                    if (element.operationTokenType == JavaTokenType.OROR || element.operationTokenType == JavaTokenType.ANDAND) shortCircuit(element, out) else children(element, out)
                else -> children(element, out)
            }
        }

        private fun children(element: PsiElement, out: MutableList<SeqEvent>) {
            var child = element.firstChild
            while (child != null) {
                visit(child, out)
                child = child.nextSibling
            }
        }

        /** Only for going through step by step: what comes after [element] in the code that it leaves doesn't run. */
        private fun exit(element: PsiElement, out: MutableList<SeqEvent>) {
            if (opened == null) return
            val (exit, to) = when (element) {
                is PsiReturnStatement -> Exit.RETURN to PsiTreeUtil.getParentOfType(element, PsiLambdaExpression::class.java, PsiMethod::class.java, PsiClassInitializer::class.java)
                is PsiThrowStatement -> Exit.THROW to null
                is PsiContinueStatement -> Exit.CONTINUE to (element.findContinuedStatement() ?: return)
                is PsiBreakStatement -> (element.findExitedStatement() ?: return).let { (if (it is PsiSwitchBlock) Exit.QUIET else Exit.BREAK) to it }
                else -> Exit.QUIET to PsiTreeUtil.getParentOfType(element, PsiSwitchBlock::class.java)
            }
            out += SeqBlock(BlockKind.EXIT, emptyList(), BlockSteps(exit = exit, to = if (to == null || to == within) BlockSteps.METHOD else idOf(to)))
        }

        private fun idOf(element: PsiElement): Int = element.textRange.startOffset + 1

        /** Code that a `return` or `break` in it leaves. */
        private fun scope(element: PsiElement, out: MutableList<SeqEvent>, body: (MutableList<SeqEvent>) -> Unit) {
            if (opened == null) return body(out)
            val events = ArrayList<SeqEvent>().also(body)
            if (events.isNotEmpty()) out += SeqBlock(BlockKind.SCOPE, listOf(SeqBranch("", events)), BlockSteps(idOf(element)))
        }

        /**
         * `a || b()` runs `b()` only when `a` is false, `a && b()` only when `a` is true (phase 4i-1): the first operand
         * always runs; a later one with calls goes in an `opt` "only when …" naming the operands before it since the last
         * such block (an operand with no calls just adds its condition), and the operands after it go inside that block,
         * since they run only when it ran.
         */
        private fun shortCircuit(expression: PsiPolyadicExpression, out: MutableList<SeqEvent>) {
            val operands = expression.operands
            val or = expression.operationTokenType == JavaTokenType.OROR
            fun condition(operand: PsiExpression) = if (or) Conditions.negated(operand) else text(unwrap(operand))
            fun rest(index: Int, conditions: List<String>, into: MutableList<SeqEvent>) {
                if (index >= operands.size) return
                val found = events(operands[index])
                if (found.isEmpty()) {
                    rest(index + 1, conditions + condition(operands[index]), into)
                    return
                }
                val inside = ArrayList(found)
                rest(index + 1, listOf(condition(operands[index])), inside)
                block(BlockKind.OPT, listOf(branch(Conditions.onlyWhen(conditions), inside)), into)
            }
            visit(operands[0], out)
            rest(1, listOf(condition(operands[0])), out)
        }

        /** Walks the arguments that run now; returns the lambdas, method references and anonymous classes, which run later. */
        private fun arguments(list: PsiExpressionList, out: MutableList<SeqEvent>): List<PsiExpression> {
            val later = ArrayList<PsiExpression>()
            for (argument in list.expressions) {
                val bare = unwrap(argument)
                if (bare is PsiLambdaExpression || bare is PsiMethodReferenceExpression || (bare is PsiNewExpression && bare.anonymousClass != null)) {
                    later += bare
                } else {
                    visit(argument, out)
                }
            }
            return later
        }

        private fun classBody(cls: PsiClass, out: MutableList<SeqEvent>) {
            for (member in cls.children) {
                when (member) {
                    is PsiField -> visit(member.initializer, out)
                    is PsiClassInitializer -> visit(member.body, out)
                    is PsiMethod -> scope(member, out) { visit(member.body, it) }
                }
            }
        }

        /** `if / else if / else` as one block: the first condition runs before it, each later one at the start of its branch. */
        private fun ifChain(statement: PsiIfStatement, out: MutableList<SeqEvent>) {
            visit(statement.condition, out)
            if (opened == null) chain(statement, out) else ways(statement, out)
        }

        /** Step by step: an `else if` whose condition makes calls is a question of its own, asked after they ran. */
        private fun ways(statement: PsiIfStatement, out: MutableList<SeqEvent>) {
            val branches = ArrayList<SeqBranch>()
            var current = statement
            while (true) {
                branches += branch("if ${text(current.condition)}", events(current.thenBranch))
                val otherwise = current.elseBranch ?: return block(if (branches.size == 1) BlockKind.OPT else BlockKind.ALT, branches, out, statement)
                val asked = if (otherwise is PsiIfStatement) events(otherwise.condition) else null
                if (asked != null && asked.isEmpty()) {
                    current = otherwise as PsiIfStatement
                    continue
                }
                branches += SeqBranch("", if (asked == null) events(otherwise) else ArrayList(asked).also { ways(otherwise as PsiIfStatement, it) })
                return block(BlockKind.ALT, branches, out, statement, complete = true)
            }
        }

        private fun chain(statement: PsiIfStatement, out: MutableList<SeqEvent>) {
            val branches = ArrayList<SeqBranch>()
            var current: PsiIfStatement? = statement
            while (current != null) {
                val found = ArrayList<SeqEvent>()
                if (current !== statement) visit(current.condition, found)
                visit(current.thenBranch, found)
                branches += branch("if ${text(current.condition)}", found)
                val otherwise = current.elseBranch
                current = when (otherwise) {
                    is PsiIfStatement -> otherwise
                    null -> null
                    else -> {
                        branches += SeqBranch("", events(otherwise))
                        null
                    }
                }
            }
            block(if (branches.size == 1) BlockKind.OPT else BlockKind.ALT, branches, out)
        }

        /** A switch statement or expression: its value first, then one branch per case (labels falling through share one). */
        private fun switch(switch: PsiSwitchBlock, out: MutableList<SeqEvent>) {
            visit(switch.expression, out)
            val branches = ArrayList<SeqBranch>()
            val labels = ArrayList<PsiSwitchLabelStatementBase>()
            var found = ArrayList<SeqEvent>()
            var hasCode = false
            var last: PsiStatement? = null
            fun close() {
                if (labels.isNotEmpty()) branches += branch(Conditions.cases(labels), found).copy(runsOn = opened != null && labels.last() is PsiSwitchLabelStatement && !Conditions.leaves(last))
                last = null
                labels.clear()
                found = ArrayList()
                hasCode = false
            }
            // What a label runs to find out whether it fits: `case Order o when paid(o)` (phase 7p)
            fun tested(label: PsiSwitchLabelStatementBase, into: MutableList<SeqEvent>) {
                visit(label.caseLabelElementList, into)
                visit(label.guardExpression, into)
            }
            for (statement in switch.body?.statements.orEmpty()) {
                when (statement) {
                    is PsiSwitchLabeledRuleStatement -> {
                        close()
                        tested(statement, found)
                        visit(statement.body, found)
                        labels += statement
                        close()
                    }
                    is PsiSwitchLabelStatement -> {
                        if (hasCode) close()
                        tested(statement, found)
                        labels += statement
                    }
                    else -> {
                        visit(statement, found)
                        last = statement
                        hasCode = true
                    }
                }
            }
            val decided = switch is PsiExpression || switch.body?.statements.orEmpty().any { it is PsiSwitchLabelStatementBase && Conditions.isDefault(it) }
            close()
            block(BlockKind.ALT, branches, out, switch, complete = decided)
        }

        private fun tryStatement(statement: PsiTryStatement, into: MutableList<SeqEvent>) {
            val out = if (opened == null) into else ArrayList()
            visit(statement.resourceList, out)
            visit(statement.tryBlock, out)
            // Closed in the other order, before a `catch` runs
            for (resource in statement.resourceList?.toList().orEmpty().asReversed()) {
                CallTargets.closer(resource)?.let { record(it, (resource.type as? PsiClassType)?.resolve(), resource, resource, out) }
            }
            val catches = statement.catchSections.map { section ->
                branch(Conditions.caught(section), events(section.catchBlock))
            }
            if (opened != null) {
                val branches = listOf(SeqBranch("", out)) + catches + SeqBranch("", events(statement.finallyBlock))
                if (branches.any { it.events.isNotEmpty() }) into += SeqBlock(BlockKind.TRY, branches, stepsOf(BlockKind.TRY, branches, statement, asks = true, complete = false))
                return
            }
            if (catches.isNotEmpty()) block(if (catches.size == 1) BlockKind.OPT else BlockKind.ALT, catches, out)
            visit(statement.finallyBlock, out)
        }

        private fun loop(loop: PsiLoopStatement, out: MutableList<SeqEvent>, body: (MutableList<SeqEvent>) -> Unit) {
            val events = ArrayList<SeqEvent>().also(body)
            block(BlockKind.LOOP, listOf(branch(Conditions.loop(loop), events)), out, loop)
        }

        private fun branch(full: String, events: List<SeqEvent>) = SeqBranch(label(full), events, full)

        /** [at]: the statement or call that the reader decides on, or null when there is nothing to ask. */
        private fun block(kind: BlockKind, branches: List<SeqBranch>, out: MutableList<SeqEvent>, at: PsiElement? = null, complete: Boolean = false) {
            if (branches.none { it.events.isNotEmpty() }) return
            out += SeqBlock(kind, branches, if (opened == null) null else stepsOf(kind, branches, at, asks = at != null && kind != BlockKind.LOOP, complete))
        }

        private fun stepsOf(kind: BlockKind, branches: List<SeqBranch>, at: PsiElement?, asks: Boolean, complete: Boolean) =
            BlockSteps(at?.let(::idOf) ?: -1, (path + numbered("$kind " + branches.joinToString(" | ") { it.full })).joinToString("\n"), asks, complete, at?.let(::siteOf) ?: CallSite(null, null))

        /**
         * A call to [target], as [written]: a project method, one of its versions, or a library method on a project type [owner].
         * [marks] are the call's, so every implementation it may reach carries them.
         */
        private fun record(target: PsiMethod?, owner: PsiClass?, written: PsiElement, site: PsiElement, out: MutableList<SeqEvent>, marks: Marks = Marks()) {
            if (target == null || CallTargets.isOnlyNoted(written)) return
            if (ProjectCode.isSource(target)) {
                if (!includeTests && ProjectCode.isTest(target)) return
                val usual = CallTargets.runs(written, target, includeTests)
                val versions = Receivers.below(written, target, within.containingClass, self, usual, includeTests)
                record(versions, null, CallTargets.names(target, versions.map { it.first }, written), site, out, marks)
            } else if (owner != null && ProjectCode.isSource(owner)) {
                val library = CallTargets.library(target, owner)
                val runs = Receivers.belowLibrary(written, target, within.containingClass, self, includeTests)
                record(runs.versions, library.takeIf { runs.library && !CallTargets.isJdk(target) }, CallTargets.names(library, runs), site, out, marks)
            }
        }

        /** The versions one of which runs, and after them the [library]'s, as the branches [names]; one alone stands by itself. */
        private fun record(versions: List<Pair<PsiMethod, Receivers.Self?>>, library: MethodNode?, names: List<String>, site: PsiElement, out: MutableList<SeqEvent>, marks: Marks) {
            val oneOf = if (names.size < 2) null else Conditions.oneOf(names)
            fun step(i: Int): SeqCall? {
                val (version, on) = versions.getOrNull(i) ?: return library?.takeIf { i == versions.size }?.let { call(null, it, site, marks, oneOf) }
                return call(version, CallTargets.callee(version), site, marks, oneOf, on)
            }
            if (oneOf == null) step(0)?.let(out::add)
            else block(BlockKind.ALT, names.mapIndexed { i, name -> SeqBranch(if (i == 0) "$ONE_OF$name" else name, listOfNotNull(step(i))) }, out, site, complete = true)
        }

        /**
         * Who gets a message, in place of what the library does with it; several handlers of one class are "one of these runs", and a listener
         * that hears only some events stands in a block that says which.
         */
        private fun sent(sent: Sent, site: PsiElement, out: MutableList<SeqEvent>) {
            sent.unlinked()?.let { out += SeqSend(callerClass, siteOf(site), it, if (opened == null) emptyList() else path + numbered("sends ${it.message.text}")) }
            fun call(listener: PsiMethod) = call(listener, CallTargets.node(listener), site, Marks(message = sent.to(listener)), sent.conditions[listener])
            for (listeners in sent.listeners.groupBy { sent.conditions[it]?.takeIf { only -> only.classes > 1 } ?: it }.values) {
                if (listeners.size == 1) {
                    val only = sent.conditions[listeners.single()]
                    val step = call(listeners.single()) ?: continue
                    if (only == null) out += step else block(BlockKind.OPT, listOf(SeqBranch(only.label, listOf(step), only.full)), out, site)
                    continue
                }
                block(BlockKind.ALT, listeners.mapIndexed { i, it -> SeqBranch((if (i == 0) ONE_OF else "") + CallTargets.node(it).display, listOfNotNull(call(it))) }, out, site, complete = true)
            }
        }

        /** With [javaWrittenConstructors] on: creating [cls], a project class with no constructor written, runs Java's own. */
        private fun javaWritten(cls: PsiClass?, site: PsiElement, out: MutableList<SeqEvent>) {
            if (!javaWrittenConstructors || cls == null || cls.isInterface || cls.constructors.isNotEmpty() || !ProjectCode.isSource(cls)) return
            if (!includeTests && ProjectCode.isTest(cls)) return
            call(null, CallTargets.defaultConstructor(cls), site)?.let(out::add)
        }

        /** [psi] is the project method to walk into, null for a library method. Null once the walk has hit its limit. */
        private fun call(psi: PsiMethod?, node: MethodNode, site: PsiElement, marks: Marks = Marks(), oneOf: Condition? = null, on: Receivers.Self? = null): SeqCall? {
            if (calls >= MAX_CALLS) {
                truncated = true
                return null
            }
            calls++
            val recursive = Receivers.goesRound(stack, node.key, on?.id.orEmpty())
            val isPrivate = psi?.hasModifierProperty(PsiModifier.PRIVATE) == true
            val here = if (opened == null) emptyList() else path + numbered(node.key)
            val goesIn = if (opened == null) level < depth else here in opened.calls || isPrivate && opened.privates
            val inner = if (psi != null && !recursive && goesIn) Walk(level + 1, stack + (node.key to on?.id.orEmpty()), classOf(node), psi, on, here).all(psi) else emptyList()
            // The run order asks for none of it
            val entering = if (javaWrittenConstructors) null else Entering(setOf(marks.message?.let { CallWay.of(it, site) } ?: CallWay.of(site)), psi?.let(Transactions::around))
            return SeqCall(node, callerClass, siteOf(site), isPrivate, recursive, inner, marks.setup, marks.remote, Conditions.of(site, within) + listOfNotNull(oneOf), marks.message, more = (opened != null || level == depth) && psi != null && !recursive && CallTargets.callsMore(psi), entering = entering, path = here)
        }
    }

    /** What [ClientChains] says about one call (phase 4i-1), or the message that is sent instead of one (phase 7c). */
    private data class Marks(val setup: Boolean = false, val remote: Boolean = false, val message: MessageName? = null)

    companion object {
        /** For going through a method step by step (phase 9a): only the calls [opened] are walked into, and with [privates] every private method. */
        fun steps(project: Project, opened: Set<CallPath>, privates: Boolean = false): CallSequenceBuilder =
            CallSequenceBuilder(project, 1, false, MessageLinks(project), Opened(opened, privates))

        const val DEFAULT_DEPTH = 3
        const val MAX_CALLS = 500

        /** Starts the first branch's label of a call through an interface with 2+ implementations. */
        const val ONE_OF = "one of these runs: "

        /** The class a method belongs to, by full name, from its key (`shop.order.OrderService#placeOrder(Order)`). */
        fun classOf(method: MethodNode): String = method.key.substringBefore('#')

        /** Where [element], the name of a called method, is written. Inside a read action. */
        internal fun siteOf(element: PsiElement): CallSite {
            val file = element.containingFile ?: return CallSite(null, null)
            val offset = element.textOffset
            return CallSite(file.virtualFile?.path, Lines.at(file, offset), Lines.column(file, offset))
        }

        internal fun label(text: String): String = Conditions.label(text)

        private fun text(element: PsiElement?): String = Conditions.text(element)

        private fun unwrap(expression: PsiExpression): PsiExpression = Conditions.unwrap(expression)
    }
}
