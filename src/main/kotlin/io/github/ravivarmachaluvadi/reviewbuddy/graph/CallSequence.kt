package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.JavaTokenType
import com.intellij.psi.PsiBinaryExpression
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassInitializer
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiConditionalExpression
import com.intellij.psi.PsiDoWhileStatement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiExpressionList
import com.intellij.psi.PsiField
import com.intellij.psi.PsiForStatement
import com.intellij.psi.PsiForeachStatement
import com.intellij.psi.PsiIfStatement
import com.intellij.psi.PsiLambdaExpression
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiMethodReferenceExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiNewExpression
import com.intellij.psi.PsiParenthesizedExpression
import com.intellij.psi.PsiPolyadicExpression
import com.intellij.psi.PsiPrefixExpression
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiSwitchBlock
import com.intellij.psi.PsiSwitchLabelStatement
import com.intellij.psi.PsiSwitchLabelStatementBase
import com.intellij.psi.PsiSwitchLabeledRuleStatement
import com.intellij.psi.PsiTryStatement
import com.intellij.psi.PsiWhileStatement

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
) : SeqEvent

enum class BlockKind { ALT, OPT, LOOP }

/** One branch of a block. [label] is e.g. "if discountCode != null", "case 1, 2", "on IOException"; empty for a plain `else`. */
data class SeqBranch(val label: String, val events: List<SeqEvent>)

/** Calls that run only in some cases ([BlockKind.ALT], [BlockKind.OPT]) or repeatedly ([BlockKind.LOOP]). */
data class SeqBlock(val kind: BlockKind, val branches: List<SeqBranch>) : SeqEvent

/** Everything [start] does, in run order. [truncated]: the walk stopped at [CallSequenceBuilder.MAX_CALLS] calls. */
data class CallSequence(val start: MethodNode, val events: List<SeqEvent>, val truncated: Boolean)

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
 * - **Which method:** resolved as the walk down does ([CallTargets]): a call through an interface goes to the project's
 *   implementation; with two or more it is an `alt` "one of these runs"; a library method called on a project type is a
 *   last step; the JDK's own methods aren't drawn.
 * - **Lambdas:** a lambda, method reference or anonymous class handed to a call runs when that call runs it, so its
 *   calls come right after that call. One handed off for later (an executor) is still drawn there.
 * - **Limits:** [depth] levels of calls (1 = only the calls the method itself makes); a method already being run further
 *   up is drawn once, not expanded; the walk stops after [MAX_CALLS] calls.
 * - Started in main code, test code is never walked into; started in a test, the test's helpers are.
 * - [javaWrittenConstructors] (for the Flows tab's run order, phase 4h-2; off for "Flow from here"): `new X()`, `new X()
 *   { … }` and `X::new` of a project class with no constructor written are calls to the constructor Java writes for it
 *   ([CallTargets.defaultConstructor]), which runs X's field initializers. Off, they resolve to nothing and aren't drawn.
 *
 * Call [build] inside a read action, in smart mode. One builder walks one method at a time.
 */
class CallSequenceBuilder(
    private val project: Project,
    private val depth: Int = DEFAULT_DEPTH,
    private val javaWrittenConstructors: Boolean = false,
) {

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
        val events = Walk(level = 1, stack = setOf(start.key), callerClass = classOf(start)).events(method.body)
        return CallSequence(start, events, truncated)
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
        return Walk(level = 1, stack = setOfNotNull(ownerKey), callerClass = cls).events(code)
    }

    /** The calls one method makes, at [level] (1 = the method drawn from), with [stack] the methods being run above. */
    private inner class Walk(private val level: Int, private val stack: Set<String>, private val callerClass: String) {

        fun events(element: PsiElement?): List<SeqEvent> = ArrayList<SeqEvent>().also { visit(element, it) }

        private fun visit(element: PsiElement?, out: MutableList<SeqEvent>) {
            if (element == null) return
            ProgressManager.checkCanceled()
            when (element) {
                is PsiIfStatement -> ifChain(element, out)
                is PsiSwitchBlock -> switch(element, out)
                is PsiForeachStatement -> {
                    visit(element.iteratedValue, out)
                    loop("for each ${element.iterationParameter.name} in ${text(element.iteratedValue)}", out) { visit(element.body, it) }
                }
                is PsiForStatement -> {
                    visit(element.initialization, out)
                    loop("for ${element.condition?.let(::text) ?: "ever"}", out) {
                        visit(element.condition, it)
                        visit(element.body, it)
                        visit(element.update, it)
                    }
                }
                is PsiWhileStatement -> loop("while ${text(element.condition)}", out) {
                    visit(element.condition, it)
                    visit(element.body, it)
                }
                is PsiDoWhileStatement -> loop("do … while ${text(element.condition)}", out) {
                    visit(element.body, it)
                    visit(element.condition, it)
                }
                is PsiTryStatement -> tryStatement(element, out)
                is PsiConditionalExpression -> {
                    visit(element.condition, out)
                    block(
                        BlockKind.ALT,
                        listOf(SeqBranch(label("if ${text(element.condition)}"), events(element.thenExpression)), SeqBranch("", events(element.elseExpression))),
                        out,
                    )
                }
                is PsiMethodCallExpression -> {
                    val qualifier = element.methodExpression.qualifierExpression
                    visit(qualifier, out)
                    val later = arguments(element.argumentList, out)
                    val target = element.resolveMethod()
                    val marks = if (target == null) Marks() else Marks(setup = ClientChains.isSetupStep(element), remote = ClientChains.isRemote(target))
                    record(target, target?.let { CallTargets.ownerOf(qualifier, it, element) }, element.methodExpression.referenceNameElement ?: element, out, marks)
                    later.forEach { visit(it, out) }
                }
                is PsiNewExpression -> {
                    visit(element.qualifier, out)
                    element.arrayDimensions.forEach { visit(it, out) }
                    visit(element.arrayInitializer, out)
                    val later = element.argumentList?.let { arguments(it, out) }.orEmpty()
                    val constructor = element.resolveConstructor()
                    if (constructor != null) {
                        record(constructor, null, element, out)
                    } else {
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
                        record(target, target?.let { CallTargets.ownerOf(qualifier, it, element) }, element.referenceNameElement ?: element, out)
                    }
                }
                is PsiLambdaExpression -> visit(element.body, out)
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

        /**
         * `a || b()` runs `b()` only when `a` is false, `a && b()` only when `a` is true (phase 4i-1): the first operand
         * always runs; a later one with calls goes in an `opt` "only when …" naming the operands before it since the last
         * such block (an operand with no calls just adds its condition), and the operands after it go inside that block,
         * since they run only when it ran.
         */
        private fun shortCircuit(expression: PsiPolyadicExpression, out: MutableList<SeqEvent>) {
            val operands = expression.operands
            val or = expression.operationTokenType == JavaTokenType.OROR
            fun condition(operand: PsiExpression) = if (or) negated(operand) else text(unwrap(operand))
            fun rest(index: Int, conditions: List<String>, into: MutableList<SeqEvent>) {
                if (index >= operands.size) return
                val found = events(operands[index])
                if (found.isEmpty()) {
                    rest(index + 1, conditions + condition(operands[index]), into)
                    return
                }
                val inside = ArrayList(found)
                rest(index + 1, listOf(condition(operands[index])), inside)
                block(BlockKind.OPT, listOf(SeqBranch(label("only when " + conditions.joinToString(" and ")), inside)), into)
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
                    is PsiMethod -> visit(member.body, out)
                }
            }
        }

        /** `if / else if / else` as one block: the first condition runs before it, each later one at the start of its branch. */
        private fun ifChain(statement: PsiIfStatement, out: MutableList<SeqEvent>) {
            visit(statement.condition, out)
            val branches = ArrayList<SeqBranch>()
            var current: PsiIfStatement? = statement
            while (current != null) {
                val found = ArrayList<SeqEvent>()
                if (current !== statement) visit(current.condition, found)
                visit(current.thenBranch, found)
                branches += SeqBranch(label("if ${text(current.condition)}"), found)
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
            fun close() {
                if (labels.isNotEmpty()) branches += SeqBranch(caseLabel(labels), found)
                labels.clear()
                found = ArrayList()
                hasCode = false
            }
            for (statement in switch.body?.statements.orEmpty()) {
                when (statement) {
                    is PsiSwitchLabeledRuleStatement -> {
                        close()
                        branches += SeqBranch(caseLabel(listOf(statement)), events(statement.body))
                    }
                    is PsiSwitchLabelStatement -> {
                        if (hasCode) close()
                        labels += statement
                    }
                    else -> {
                        visit(statement, found)
                        hasCode = true
                    }
                }
            }
            close()
            block(BlockKind.ALT, branches, out)
        }

        private fun tryStatement(statement: PsiTryStatement, out: MutableList<SeqEvent>) {
            visit(statement.resourceList, out)
            visit(statement.tryBlock, out)
            val catches = statement.catchSections.map { section ->
                SeqBranch(label("on ${squash(section.parameter?.typeElement?.text ?: "an error")}"), events(section.catchBlock))
            }
            if (catches.isNotEmpty()) block(if (catches.size == 1) BlockKind.OPT else BlockKind.ALT, catches, out)
            visit(statement.finallyBlock, out)
        }

        private fun loop(header: String, out: MutableList<SeqEvent>, body: (MutableList<SeqEvent>) -> Unit) {
            val events = ArrayList<SeqEvent>().also(body)
            block(BlockKind.LOOP, listOf(SeqBranch(label(header), events)), out)
        }

        private fun block(kind: BlockKind, branches: List<SeqBranch>, out: MutableList<SeqEvent>) {
            if (branches.any { it.events.isNotEmpty() }) out += SeqBlock(kind, branches)
        }

        /**
         * A call to [target]: a project method, one of its implementations, or a library method on a project type [owner].
         * [marks] are the call's, so every implementation it may reach carries them.
         */
        private fun record(target: PsiMethod?, owner: PsiClass?, site: PsiElement, out: MutableList<SeqEvent>, marks: Marks = Marks()) {
            if (target == null) return
            if (ProjectCode.isSource(target)) {
                if (!includeTests && ProjectCode.isTest(target)) return
                val implementations = if (CallTargets.isAbstract(target)) CallTargets.implementationsOf(target, includeTests) else emptyList()
                if (implementations.size < 2) {
                    call(implementations.singleOrNull() ?: target, CallTargets.callee(implementations.singleOrNull() ?: target), site, marks)?.let(out::add)
                    return
                }
                val branches = implementations.mapIndexed { i, implementation ->
                    val name = implementation.containingClass?.name ?: "?"
                    SeqBranch(if (i == 0) "$ONE_OF$name" else name, listOfNotNull(call(implementation, CallTargets.callee(implementation), site, marks)))
                }
                block(BlockKind.ALT, branches, out)
            } else if (owner != null && ProjectCode.isSource(owner) && !CallTargets.isJdk(target)) {
                call(null, CallTargets.library(target, owner), site, marks)?.let(out::add)
            }
        }

        /** With [javaWrittenConstructors] on: creating [cls], a project class with no constructor written, runs Java's own. */
        private fun javaWritten(cls: PsiClass?, site: PsiElement, out: MutableList<SeqEvent>) {
            if (!javaWrittenConstructors || cls == null || cls.isInterface || cls.constructors.isNotEmpty() || !ProjectCode.isSource(cls)) return
            if (!includeTests && ProjectCode.isTest(cls)) return
            call(null, CallTargets.defaultConstructor(cls), site)?.let(out::add)
        }

        /** [psi] is the project method to walk into, null for a library method. Null once the walk has hit its limit. */
        private fun call(psi: PsiMethod?, node: MethodNode, site: PsiElement, marks: Marks = Marks()): SeqCall? {
            if (calls >= MAX_CALLS) {
                truncated = true
                return null
            }
            calls++
            val recursive = node.key in stack
            val inner = if (psi != null && !recursive && level < depth) Walk(level + 1, stack + node.key, classOf(node)).events(psi.body) else emptyList()
            return SeqCall(node, callerClass, siteOf(site), psi?.hasModifierProperty(PsiModifier.PRIVATE) == true, recursive, inner, marks.setup, marks.remote)
        }
    }

    /** What [ClientChains] says about one call (phase 4i-1). */
    private data class Marks(val setup: Boolean = false, val remote: Boolean = false)

    /**
     * [operand] negated, as written for "only when …": `!x` is `x`, `a == b` is `a != b` and the other way round; anything
     * else is `not (…)`.
     */
    private fun negated(operand: PsiExpression): String {
        val bare = unwrap(operand)
        if (bare is PsiPrefixExpression && bare.operationTokenType == JavaTokenType.EXCL) bare.operand?.let { return text(unwrap(it)) }
        if (bare is PsiBinaryExpression) {
            val right = bare.rOperand
            val flipped = when (bare.operationTokenType) {
                JavaTokenType.EQEQ -> "!="
                JavaTokenType.NE -> "=="
                else -> null
            }
            if (flipped != null && right != null) return "${text(bare.lOperand)} $flipped ${text(right)}"
        }
        return "not (${text(bare)})"
    }

    private fun siteOf(element: PsiElement): CallSite {
        val file = element.containingFile ?: return CallSite(null, null)
        val text = file.viewProvider.contents
        val offset = element.textOffset
        val line = StringUtil.offsetToLineNumber(text, offset)
        return CallSite(file.virtualFile?.path, line, offset - StringUtil.lineColToOffset(text, line, 0))
    }

    companion object {
        const val DEFAULT_DEPTH = 3
        const val MAX_CALLS = 500

        /** Starts the first branch's label of a call through an interface with 2+ implementations. */
        const val ONE_OF = "one of these runs: "

        /** Longest block label; a longer condition is cut and ends in "…". */
        private const val MAX_LABEL = 48

        /** The class a method belongs to, by full name, from its key (`shop.order.OrderService#placeOrder(Order)`). */
        fun classOf(method: MethodNode): String = method.key.substringBefore('#')

        /** A block label, cut at 48 characters. */
        internal fun label(text: String): String = if (text.length <= MAX_LABEL) text else text.take(MAX_LABEL).trimEnd() + "…"

        private fun text(element: PsiElement?): String = squash(element?.text.orEmpty())

        private fun squash(text: String): String = text.replace(Regex("\\s+"), " ").trim()

        /** "case 1, 2", "default", or "case null, default" when a case and the default share their code. */
        private fun caseLabel(labels: List<PsiSwitchLabelStatementBase>): String {
            val cases = labels.filterNot { it.isDefaultCase }.flatMap { label -> label.caseLabelElementList?.elements.orEmpty().map { squash(it.text) } }
            val parts = listOfNotNull(cases.takeIf { it.isNotEmpty() }?.let { "case " + it.joinToString(", ") }, "default".takeIf { labels.any { it.isDefaultCase } })
            return label(parts.joinToString(", "))
        }

        private fun unwrap(expression: PsiExpression): PsiExpression {
            var current = expression
            while (current is PsiParenthesizedExpression) current = current.expression ?: break
            return current
        }
    }
}
