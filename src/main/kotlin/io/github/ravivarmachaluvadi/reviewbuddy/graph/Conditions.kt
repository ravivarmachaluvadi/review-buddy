package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.JavaTokenType
import com.intellij.psi.PsiAnonymousClass
import com.intellij.psi.PsiAssertStatement
import com.intellij.psi.PsiBinaryExpression
import com.intellij.psi.PsiBlockStatement
import com.intellij.psi.PsiBreakStatement
import com.intellij.psi.PsiCatchSection
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiCodeBlock
import com.intellij.psi.PsiConditionalExpression
import com.intellij.psi.PsiConditionalLoopStatement
import com.intellij.psi.PsiContinueStatement
import com.intellij.psi.PsiDefaultCaseLabelElement
import com.intellij.psi.PsiDoWhileStatement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiForStatement
import com.intellij.psi.PsiForeachStatement
import com.intellij.psi.PsiIfStatement
import com.intellij.psi.PsiInstanceOfExpression
import com.intellij.psi.PsiLabeledStatement
import com.intellij.psi.PsiLoopStatement
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiParenthesizedExpression
import com.intellij.psi.PsiPolyadicExpression
import com.intellij.psi.PsiPrefixExpression
import com.intellij.psi.PsiReturnStatement
import com.intellij.psi.PsiStatement
import com.intellij.psi.PsiSwitchBlock
import com.intellij.psi.PsiSwitchLabelStatement
import com.intellij.psi.PsiSwitchLabelStatementBase
import com.intellij.psi.PsiSwitchLabeledRuleStatement
import com.intellij.psi.PsiSwitchStatement
import com.intellij.psi.PsiSynchronizedStatement
import com.intellij.psi.PsiThrowStatement
import com.intellij.psi.PsiTryStatement
import com.intellij.psi.PsiWhileStatement
import com.intellij.psi.PsiYieldStatement
import com.intellij.psi.util.PsiTreeUtil

/**
 * One condition a call runs under (phase 7d), in the sequence diagram's words: "if discountCode != null", "case 1, 2",
 * "for each item in items", "on IOException".
 *
 * @param label for the arrow, cut at 48 characters as a block's label is
 * @param full for the hover, with what an arrow alone doesn't say (`case 1 of switch (n)`); cut at 1,000 characters
 * @param classes of "one of these runs", how many they are (phase 7m)
 */
data class Condition(val label: String, val full: String = label, val classes: Int = 0)

/**
 * Under which conditions a piece of code runs inside its method, read from the code's text alone: from the call upwards.
 *
 * The words are those of "Flow from here"'s sequence diagram ([CallSequenceBuilder]), with two differences, since an arrow
 * stands alone where a block shows its branches together: an `else` says what it skips ("unless a or b", as the sequence
 * diagram does when only the `else` has calls), and the call in an `else if`'s own condition runs under the conditions before it.
 *
 * A lambda or an anonymous class belongs to the code around it. Not seen as a condition: a `return` or `throw` further up in
 * the method, what a library does with a lambda (`Optional.map`, `Stream.filter`), and the `try` around a call.
 */
internal object Conditions {

    /** Between the conditions of one arrow, outer first; Flow Lens writes a message's blocks the same way. */
    private const val INSIDE = " › "

    /** The conditions around [call], the outermost first, up to [within] or else the method, field or initializer it is in. */
    fun of(call: PsiElement, within: PsiElement? = null): List<Condition> {
        val found = ArrayList<Condition>()
        var child = call
        while (child != within && !(child is PsiMember && isOwnCode(child))) {
            val parent = child.parent ?: break
            if (parent is PsiFile) break
            if (parent is PsiIfStatement) {
                // A chain is one block: its conditions are named together, and the walk goes on above its first `if`
                val before = generateSequence(parent) { it.parent.let { up -> if (up is PsiIfStatement && up.elseBranch == it) up else null } }.toList()
                branch(parent, child, before.drop(1).asReversed())?.let(found::add)
                child = before.last()
                continue
            }
            around(parent, child)?.let(found::add)
            child = parent
        }
        return found.asReversed()
    }

    /** All conditions in one short text; when that is too long, the nearest one, which says that there are more. */
    fun short(under: List<Condition>): String {
        if (under.isEmpty()) return ""
        val all = under.joinToString(INSIDE) { it.label }
        return if (under.size == 1 || all.length <= MAX_LABEL) all else "…$INSIDE${under.last().label}"
    }

    /** All conditions in full, each on its own line. */
    fun full(under: List<Condition>): String = under.joinToString("\n") { it.full }

    /** One condition that stands for all of these: "4 different conditions", which the hover lists. */
    fun together(different: List<List<Condition>>): List<Condition> =
        if (different.size < 2) different.firstOrNull().orEmpty() else listOf(Condition("${different.size} different conditions", different.joinToString("\n") { it.joinToString(INSIDE) { one -> one.full }.ifEmpty { "always" } }))

    /** A call through an interface with these [implementations] reaches each of them only sometimes. */
    fun oneOf(implementations: List<String>): Condition {
        val label = CallSequenceBuilder.ONE_OF.removeSuffix(": ")
        return Condition(label, CallSequenceBuilder.ONE_OF + implementations.joinToString(", "), implementations.size)
    }

    /** What an event has to be, or has to say, for its listener to run (phase 8a). */
    fun ofListener(text: String): Condition = condition("if $text")

    private fun isOwnCode(member: PsiMember): Boolean = if (member is PsiClass) member !is PsiAnonymousClass else member.containingClass !is PsiAnonymousClass

    private fun condition(full: String) = Condition(label(full), hover(full))

    /** [child] in the `if` [statement], after the ones [before] it in its chain weren't true. Null: in the first condition. */
    private fun branch(statement: PsiIfStatement, child: PsiElement, before: List<PsiIfStatement>): Condition? {
        val not = before.map { text(it.condition) }
        val own = text(statement.condition)
        return when (child) {
            statement.thenBranch ->
                if (not.isEmpty()) condition("if $own") else Condition(label("else if $own"), hover("else if $own (${not.joinToString(", ") { "not $it" }})"))
            statement.elseBranch -> condition(unless(not + own))
            else -> if (not.isEmpty()) null else condition(unless(not))
        }
    }

    private fun unless(skipped: List<String>) = "unless " + skipped.joinToString(" or ")

    /** What [parent] (no `if` statement) says about when its part [child] runs. */
    private fun around(parent: PsiElement, child: PsiElement): Condition? = when (parent) {
        is PsiConditionalExpression -> when (child) {
            parent.thenExpression -> condition("if ${text(parent.condition)}")
            parent.elseExpression -> condition(unless(listOf(text(parent.condition))))
            else -> null
        }
        is PsiLoopStatement -> if (child == (parent as? PsiForStatement)?.initialization || child == (parent as? PsiForeachStatement)?.iteratedValue) null else condition(loop(parent))
        is PsiCatchSection -> if (child == parent.catchBlock) condition(caught(parent)) else null
        is PsiPolyadicExpression -> shortCircuit(parent, child)
        is PsiSwitchLabelStatementBase -> when (child) {
            parent.caseLabelElementList, parent.guardExpression -> case(listOf(parent), parent.enclosingSwitchBlock, guard = false)
            (parent as? PsiSwitchLabeledRuleStatement)?.body -> case(listOf(parent), parent.enclosingSwitchBlock)
            else -> null
        }
        is PsiInstanceOfExpression -> if (child == parent.pattern) condition(fits(parent)) else null
        is PsiAssertStatement -> condition(asserted(parent.assertCondition.takeIf { child == parent.assertDescription }))
        is PsiCodeBlock -> (parent.parent as? PsiSwitchBlock)?.let { switch -> if (child is PsiStatement) caseOf(child, parent, switch) else null }
        else -> null
    }

    /** `a && b()`: `b()` runs only when `a` is true; `a || b()`: only when it isn't. */
    private fun shortCircuit(expression: PsiPolyadicExpression, child: PsiElement): Condition? {
        val or = expression.operationTokenType == JavaTokenType.OROR
        if (!or && expression.operationTokenType != JavaTokenType.ANDAND) return null
        val before = expression.operands.takeWhile { it != child }
        if (before.isEmpty() || before.size == expression.operands.size) return null
        return condition(onlyWhen(before.map { if (or) negated(it) else text(unwrap(it)) }))
    }

    /** The labels above [statement], a statement written in a `switch` with `case 1:` labels. */
    private fun caseOf(statement: PsiStatement, block: PsiCodeBlock, switch: PsiSwitchBlock): Condition? {
        if (statement is PsiSwitchLabelStatementBase) return null
        val above = block.statements.takeWhile { it != statement }
        val last = above.indexOfLast { it is PsiSwitchLabelStatement }
        if (last < 0) return null
        val first = above.take(last).indexOfLast { it !is PsiSwitchLabelStatement } + 1
        val fromAbove = first > 0 && !leaves(above[first - 1])
        return case(above.subList(first, last + 1).filterIsInstance<PsiSwitchLabelStatement>(), switch, if (fromAbove) ", or on from the case above" else "")
    }

    private fun case(labels: List<PsiSwitchLabelStatementBase>, switch: PsiSwitchBlock?, more: String = "", guard: Boolean = true): Condition {
        val cases = cases(labels, guard)
        return Condition(label(cases), hover("$cases of switch (${text(switch?.expression)})$more"))
    }

    /** Whether the code after [statement] is never reached from it (JLS 14.22). */
    fun leaves(statement: PsiStatement?): Boolean = when (statement) {
        is PsiBreakStatement, is PsiReturnStatement, is PsiThrowStatement, is PsiContinueStatement, is PsiYieldStatement -> true
        is PsiBlockStatement -> leaves(statement.codeBlock)
        is PsiIfStatement -> leaves(statement.thenBranch) && leaves(statement.elseBranch)
        is PsiSynchronizedStatement -> leaves(statement.body)
        is PsiTryStatement -> leaves(statement.finallyBlock) || leaves(statement.tryBlock) && statement.catchBlocks.all(::leaves)
        is PsiLabeledStatement -> leaves(statement.statement) && !isLeft(statement.statement)
        is PsiConditionalLoopStatement -> isAlwaysTrue(statement.condition) && !isLeft(statement)
        is PsiSwitchStatement -> isDecided(statement) && !isLeft(statement)
        else -> false
    }

    private fun leaves(block: PsiCodeBlock?): Boolean = leaves(block?.statements?.lastOrNull())

    /** Whether a `break` in [statement] goes on behind it. */
    private fun isLeft(statement: PsiStatement?): Boolean = PsiTreeUtil.findChildrenOfType(statement, PsiBreakStatement::class.java).any { it.findExitedStatement() == statement }

    /** `while (true)` and `for (;;)`. */
    private fun isAlwaysTrue(condition: PsiExpression?): Boolean =
        condition == null || JavaPsiFacade.getInstance(condition.project).constantEvaluationHelper.computeConstantExpression(condition) == true

    /** Whether every case of [switch] leaves, and there is one for every value. */
    private fun isDecided(switch: PsiSwitchStatement): Boolean {
        val statements = switch.body?.statements.orEmpty()
        val labels = statements.filterIsInstance<PsiSwitchLabelStatementBase>()
        return labels.any(::isDefault) && labels.filterIsInstance<PsiSwitchLabeledRuleStatement>().ifEmpty { null }?.all { leaves(it.body) } ?: leaves(statements.last())
    }

    fun isDefault(label: PsiSwitchLabelStatementBase): Boolean = label.isDefaultCase || label.caseLabelElementList?.elements.orEmpty().any { it is PsiDefaultCaseLabelElement }

    // ---- the words, shared with the sequence diagram's blocks ----

    /** Longest label; a longer one is cut and ends in "…". */
    private const val MAX_LABEL = 48

    /** Longest text of a hover: a page with hundreds of arrows holds one for each. */
    private const val MAX_HOVER = 1_000

    private fun hover(text: String): String = if (text.length <= MAX_HOVER) text else text.take(MAX_HOVER) + "…"

    /** A block's or an arrow's label, cut at 48 characters. */
    fun label(text: String): String = if (text.length <= MAX_LABEL) text else text.take(MAX_LABEL).trimEnd() + "…"

    fun text(element: PsiElement?): String = squash(element?.text.orEmpty())

    fun squash(text: String): String = text.replace(SPACES, " ").trim()

    private val SPACES = Regex("\\s+")

    fun loop(loop: PsiLoopStatement): String = when (loop) {
        is PsiForeachStatement -> "for each ${loop.iterationParameter.name} in ${text(loop.iteratedValue)}"
        is PsiForStatement -> "for ${loop.condition?.let(::text) ?: "ever"}"
        is PsiWhileStatement -> "while ${text(loop.condition)}"
        is PsiDoWhileStatement -> "do … while ${text(loop.condition)}"
        else -> "for each"
    }

    fun caught(section: PsiCatchSection): String = "on ${squash(section.parameter?.typeElement?.text ?: "an error")}"

    fun onlyWhen(conditions: List<String>): String = "only when " + conditions.joinToString(" and ")

    /** When `o instanceof Range(var low, var high)` reads the record's values. */
    fun fits(test: PsiInstanceOfExpression): String = onlyWhen(listOf("${text(test.operand)} instanceof ${text(CallTargets.typeTakenApart(test.pattern) ?: test.checkType)}"))

    /** When an `assert` runs: Java leaves it out unless started with -ea. Its text is made when what it says, [failed], isn't true. */
    fun asserted(failed: PsiExpression? = null): String = onlyWhen(listOfNotNull("assertions are on", failed?.let(::negated)))

    /**
     * "case 1, 2", "case String t when t.isEmpty()", "default", or "case null, default" when a case and the default share their code.
     * Without its [guard]: when the case asks that at all, "case String t".
     */
    fun cases(labels: List<PsiSwitchLabelStatementBase>, guard: Boolean = true): String {
        val (defaults, elements) = labels.flatMap { it.caseLabelElementList?.elements.orEmpty().toList() }.partition { it is PsiDefaultCaseLabelElement }
        val cases = elements.map(::text)
        val asks = labels.takeIf { guard }?.firstNotNullOfOrNull { it.guardExpression }?.let { " when ${text(unwrap(it))}" }.orEmpty()
        return listOfNotNull(cases.takeIf { it.isNotEmpty() }?.let { "case " + it.joinToString(", ") + asks }, "default".takeIf { defaults.isNotEmpty() || labels.any { it.isDefaultCase } }).joinToString(", ")
    }

    /**
     * [operand] negated, as written for "only when …": `!x` is `x`, `a == b` is `a != b` and the other way round; anything
     * else is `not (…)`.
     */
    fun negated(operand: PsiExpression): String {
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

    fun unwrap(expression: PsiExpression): PsiExpression {
        var current = expression
        while (current is PsiParenthesizedExpression) current = current.expression ?: break
        return current
    }
}
