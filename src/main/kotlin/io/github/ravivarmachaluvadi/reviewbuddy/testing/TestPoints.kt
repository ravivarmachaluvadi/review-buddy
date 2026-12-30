package io.github.ravivarmachaluvadi.reviewbuddy.testing

import com.intellij.psi.JavaTokenType
import com.intellij.psi.LambdaUtil
import com.intellij.psi.PsiBinaryExpression
import com.intellij.psi.PsiCatchSection
import com.intellij.psi.PsiConditionalExpression
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiForStatement
import com.intellij.psi.PsiIfStatement
import com.intellij.psi.PsiKeyword
import com.intellij.psi.PsiLambdaExpression
import com.intellij.psi.PsiLiteralExpression
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiMethodReferenceExpression
import com.intellij.psi.PsiNewExpression
import com.intellij.psi.PsiParenthesizedExpression
import com.intellij.psi.PsiPattern
import com.intellij.psi.PsiPrefixExpression
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiSwitchBlock
import com.intellij.psi.PsiSwitchExpression
import com.intellij.psi.PsiSwitchLabelStatementBase
import com.intellij.psi.PsiThrowStatement
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiUtil
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Conditions
import io.github.ravivarmachaluvadi.reviewbuddy.hints.rules.ChangedText
import io.github.ravivarmachaluvadi.reviewbuddy.hints.rules.Code
import io.github.ravivarmachaluvadi.reviewbuddy.hints.rules.RepositoryQueryRule
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers

/**
 * What a test of each changed method should try, read from what the change added, by fixed rules (phase 7a): a new branch, a
 * limit value with the numbers on both sides of it, a new exception, a new case, a changed query. Something the base version
 * of the method already had, written the same way, is not new. Text only, nothing is resolved. Call inside a read action.
 */
internal object TestPoints {

    private const val QUERY = "query: rows that match, rows that don't, and none at all"

    /** By member key; members without a point aren't in it. */
    fun of(file: ChangedText): Map<String, List<TestPoint>> {
        val found = LinkedHashMap<String, List<TestPoint>>()
        for (member in file.members) {
            if (member.kind == ChangeKind.DELETED) continue
            val points = when {
                member.isStatement -> listOf(query(member))
                member.isMethod -> {
                    val new = file.branchOf(member) as? PsiMethod ?: continue
                    of(file.baseOf(member) as? PsiMethod, new)
                }
                else -> emptyList()
            }
            if (points.isNotEmpty()) found[member.key] = points
        }
        return found
    }

    /** For a changed statement of a mapper XML file. */
    fun query(member: ChangedMember) = TestPoint(QUERY, member.line ?: 0)

    /**
     * @param key tells whether the base had it too, and two in the same method apart: the [text] can be cut
     * @param isConstant the case of an enum's constant, or of another one: whether there are more isn't known here
     */
    private class Found(val key: String, val text: String, val at: PsiElement, val isConstant: Boolean = false)

    private fun of(old: PsiMethod?, new: PsiMethod): List<TestPoint> {
        val before = old?.let(::all).orEmpty().groupingBy { it.key }.eachCount().toMutableMap()
        val added = all(new).filter { found ->
            val left = before[found.key] ?: 0
            if (left > 0) before[found.key] = left - 1
            left == 0
        }
        // The cases of one switch are one point
        val (cases, others) = added.partition { it.at is PsiSwitchLabelStatementBase }
        val switches = cases.groupBy { PsiTreeUtil.getParentOfType(it.at, PsiSwitchBlock::class.java) }.mapNotNull { (switch, labels) ->
            val wasThere = old != null && switch?.expression?.let { on -> switches(old).any { it.expression?.let { was -> Code.sameCode(was, on) } == true } } == true
            // An old switch had its values without a case before
            val rest = if (wasThere || switch != null && coversAll(switch)) "" else "${if (labels.size == 1) "" else ","} and a value with no case${if (labels.all { it.isConstant }) ", if there is one" else ""}"
            switch?.let { Found(labels.joinToString { label -> label.key }, "switch on ${quoted(it.expression)}: case ${labels.joinToString(", ") { label -> label.text }}$rest", it) }
        }
        return (others + switches).sortedBy { it.at.textOffset }.distinctBy { it.key to it.text }.map { TestPoint(it.text, Code.line(it.at)) }
    }

    /** Whether every value has a case (phase 7p): Java asks that of a switch that gives a value, and of one with a type or `null` in a `case`. */
    private fun coversAll(switch: PsiSwitchBlock): Boolean {
        val labels = switch.body?.statements.orEmpty().filterIsInstance<PsiSwitchLabelStatementBase>()
        if (labels.any(Conditions::isDefault)) return false
        return switch is PsiSwitchExpression || labels.any { label -> label.caseLabelElementList?.elements.orEmpty().any { it is PsiPattern || it.text == PsiKeyword.NULL } }
    }

    private fun switches(method: PsiMethod) = PsiTreeUtil.findChildrenOfType(method.body, PsiSwitchBlock::class.java)

    private fun all(method: PsiMethod): List<Found> {
        val found = ArrayList<Found>()
        fun add(kind: String, of: PsiElement?, text: String, at: PsiElement? = of) {
            if (of != null && at != null) found += Found("$kind ${key(of)}", text, at)
        }
        RepositoryQueryRule.query(method)?.let { found += Found("query ${it.joinToString(" ")}", QUERY, method.nameIdentifier ?: method) }

        for (element in PsiTreeUtil.findChildrenOfType(method.body, PsiElement::class.java)) when (element) {
            is PsiIfStatement -> branch(element.condition)?.let { add("branch", bare(element.condition), it) }
            is PsiConditionalExpression -> branch(element.condition)?.let { add("branch", bare(element.condition), it) }
            is PsiBinaryExpression -> if (!inLoopHeader(element)) limit(element)?.let { add("limit", element, it) }
            is PsiMethodCallExpression -> {
                val name = element.methodExpression.referenceName
                val on = element.methodExpression.qualifierExpression
                if (name in setOf("min", "max") && on?.text == "Math") add("limit", element, "limit ${quoted(element)}: try below, at and above the limit")
                if (name == "orElseThrow" && on != null) {
                    val supplier = element.argumentList.expressions.firstOrNull()
                    val thrown = if (supplier == null) "NoSuchElementException" else suppliedBy(supplier)
                    val exception = thrown?.let { "exception `${Code.oneLine(it, LONGEST)}`" } ?: "an exception"
                    found += Found("throw ${thrown?.filterNot(Char::isWhitespace)} ${key(on)}", "$exception when ${quoted(on)} finds nothing", element.methodExpression.referenceNameElement ?: element)
                }
            }
            is PsiThrowStatement -> thrownBy(element.exception)?.takeIf { it !in caughtAround(element) }?.let { thrown ->
                found += Found("throw ${thrown.filterNot(Char::isWhitespace)}${whenRun(element, method, ::key)}", "exception `${Code.oneLine(thrown, LONGEST)}`${whenRun(element, method, ::shown)}", element)
            }
            is PsiCatchSection -> element.parameter?.typeElement?.text?.let { type ->
                found += Found("catch ${type.filterNot(Char::isWhitespace)}", "a failure caught: make it throw `${Code.oneLine(type)}`", element)
            }
            is PsiSwitchLabelStatementBase -> element.caseLabelElementList?.elements.orEmpty().filterNot { it.text == PsiKeyword.DEFAULT || it.text == PsiKeyword.NULL }.forEach { label ->
                val guard = element.guardExpression?.let { " when ${it.text}" }.orEmpty()
                found += Found("case ${key(label)} ${element.guardExpression?.let(::key).orEmpty()}", "`${Code.oneLine(label.text + guard, LONGEST)}`", element, label is PsiReferenceExpression)
            }
        }
        return found
    }

    /** Null for a condition that is nothing but a comparison with a limit: [limit] says more. */
    private fun branch(condition: PsiExpression?): String? {
        val bare = bare(condition) ?: return null
        if (bare is PsiBinaryExpression) {
            if (limit(bare) != null) return null
            if (bare.operationTokenType in setOf(JavaTokenType.EQEQ, JavaTokenType.NE) && listOf(bare.lOperand, bare.rOperand).any { it?.text == PsiKeyword.NULL }) {
                return "branch ${quoted(bare)}: with null and with a value"
            }
        }
        return "branch ${quoted(bare)}: true and false"
    }

    /** What to try around a `<`, `<=`, `>` or `>=`: the two numbers it tells apart, when it is a whole number. */
    private fun limit(comparison: PsiBinaryExpression): String? {
        val left = bare(comparison.lOperand) ?: return null
        val right = bare(comparison.rOperand) ?: return null
        val number = wholeNumber(right) ?: wholeNumber(left)
        val mirrored = wholeNumber(right) == null && number != null
        val above = when (comparison.operationTokenType) { // whether the limit itself is on the lower side
            JavaTokenType.GT, JavaTokenType.LE -> !mirrored
            JavaTokenType.LT, JavaTokenType.GE -> mirrored
            else -> return null
        }
        val compared = if (mirrored) right else left
        val tries = when {
            number == 0L && (compared as? PsiMethodCallExpression)?.methodExpression?.referenceName in setOf("compareTo", "compare") -> "equal, smaller and larger"
            number == null || number == Long.MAX_VALUE || number == Long.MIN_VALUE -> "exactly the limit, and the nearest value that changes the result"
            above -> "$number and ${number + 1}"
            else -> "${number - 1} and $number"
        }
        return "limit ${quoted(comparison)}: try $tries"
    }

    private fun wholeNumber(expression: PsiExpression): Long? = when (expression) {
        is PsiLiteralExpression -> (expression.value as? Number)?.takeIf { it is Int || it is Long }?.toLong()
        is PsiPrefixExpression -> expression.takeIf { it.operationTokenType == JavaTokenType.MINUS }?.operand?.let(::wholeNumber)?.let { -it }
        else -> null
    }

    /** `i < 10` between a `for`'s semicolons says how often it runs; it is no limit of the method. */
    private fun inLoopHeader(comparison: PsiBinaryExpression): Boolean {
        val loop = PsiTreeUtil.getParentOfType(comparison, PsiForStatement::class.java) ?: return false
        return PsiTreeUtil.isAncestor(loop.condition, comparison, false)
    }

    /**
     * " when `n <= 0`", " when not `ok`", " when `IOException` is caught", " in `case 1` of `switch (n)`", or nothing: the nearest of
     * these around [throws], in the same method. An `if` further out alone doesn't make it happen (phase 7p).
     *
     * @param code how code is written in it: cut for the screen, or whole
     */
    private fun whenRun(throws: PsiThrowStatement, method: PsiMethod, code: (PsiElement?) -> String): String {
        for ((inside, around) in generateSequence<PsiElement>(throws) { it.parent }.takeWhile { it != method }.zipWithNext()) when (around) {
            is PsiIfStatement -> if (inside != around.condition) return " when ${if (inside == around.elseBranch) "not " else ""}`${code(around.condition)}`"
            is PsiCatchSection -> return " when `${code(around.parameter?.typeElement)}` is caught"
            is PsiSwitchBlock -> Conditions.of(throws, around).firstOrNull()?.let { return " in `${it.label}` of `switch (${code(around.expression)})`" }
        }
        return ""
    }

    /** `X` of `() -> new X(…)` and of `X::new`, else the code that makes the exception; null when it can be more than one. */
    private fun suppliedBy(supplier: PsiExpression): String? = when (val bare = PsiUtil.deparenthesizeExpression(supplier)) {
        is PsiMethodReferenceExpression -> if (bare.isConstructor) bare.qualifier?.text?.substringAfterLast('.') else bare.text
        is PsiLambdaExpression -> LambdaUtil.getReturnExpressions(bare).singleOrNull()?.let(::thrownBy)
        else -> bare?.text
    }

    /** `X` of `new X(…)`, else the code the exception comes from: `notFound(id)` (phase 7p). */
    private fun thrownBy(exception: PsiExpression?): String? = when (val bare = PsiUtil.deparenthesizeExpression(exception)) {
        is PsiNewExpression -> bare.classOrAnonymousClassReference?.referenceName
        else -> bare?.text
    }

    /** The names of the failures caught around [throws]: thrown on, they are no new exception. */
    private fun caughtAround(throws: PsiThrowStatement): List<String?> =
        generateSequence(PsiTreeUtil.getParentOfType(throws, PsiCatchSection::class.java)) { PsiTreeUtil.getParentOfType(it, PsiCatchSection::class.java) }.map { it.parameter?.name }.toList()

    private fun bare(expression: PsiExpression?): PsiExpression? = if (expression is PsiParenthesizedExpression) bare(expression.expression) else expression

    private fun quoted(code: PsiElement?): String = "`${shown(code)}`"

    private fun shown(code: PsiElement?): String = code?.text?.let { Code.oneLine(it, LONGEST) }.orEmpty()

    private fun key(element: PsiElement?): String = element?.let(JavaMembers::tokens).orEmpty().joinToString(" ")

    /** A condition longer than this is cut off: the point's line shows the rest. */
    private const val LONGEST = 80
}
