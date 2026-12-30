package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.JavaTokenType
import com.intellij.psi.PsiCodeBlock
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiConditionalExpression
import com.intellij.psi.PsiConditionalLoopStatement
import com.intellij.psi.PsiDoWhileStatement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiIfStatement
import com.intellij.psi.PsiInstanceOfExpression
import com.intellij.psi.PsiLocalVariable
import com.intellij.psi.PsiLoopStatement
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiParameter
import com.intellij.psi.PsiPolyadicExpression
import com.intellij.psi.PsiPrefixExpression
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiSwitchLabelStatement
import com.intellij.psi.PsiTypeTestPattern
import com.intellij.psi.PsiVariable
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiUtil

/**
 * What the code has asked with `instanceof` before it calls (phase 7o): inside `if (one instanceof Order)`, `one.id()` is an order's, and behind
 * `if (one instanceof Order) return;` it is no order's. Only for a local variable or a parameter: a field, and what a method returns, can be another
 * object the next time; and only when the variable gets no other value between the question and the call.
 */
internal object AskedTypes {

    /** The object is an [isOne], of each, and an [isNone] of none. */
    data class Asked(private val isOne: Set<PsiClass>, private val isNone: Set<PsiClass>) {

        /** Whether an object of the class [cls] passes. One that a library makes can have more types than the code shows. */
        fun allows(cls: PsiClass): Boolean = isNone.none { InheritanceUtil.isInheritorOrSelf(cls, it, true) } &&
            isOne.all { InheritanceUtil.isInheritorOrSelf(cls, it, true) || it.isInterface && Receivers.isMadeOutside(cls) }

        /** Those of [classes] that pass; null when none does: then the object comes from elsewhere (phase 7q). */
        fun of(classes: Set<PsiClass>): Set<PsiClass>? = if (this == NOTHING) classes else classes.filterTo(LinkedHashSet(), ::allows).ifEmpty { null }
    }

    private val NOTHING = Asked(emptySet(), emptySet())
    private const val INSTANCEOF = "instanceof"

    /** What is sure of the object that [call] is made on. */
    fun before(call: PsiElement?): Asked {
        val name = (call as? PsiMethodCallExpression)?.methodExpression ?: call as? PsiReferenceExpression
        val on = PsiUtil.skipParenthesizedExprDown(name?.qualifierExpression) as? PsiReferenceExpression ?: return NOTHING
        if (on.referenceName !in asked(on.containingFile)) return NOTHING
        val variable = on.resolve().takeIf { it is PsiLocalVariable || it is PsiParameter } as? PsiVariable ?: return NOTHING
        val isOne = LinkedHashSet<PsiClass>()
        val isNone = LinkedHashSet<PsiClass>()

        fun say(condition: PsiExpression?, holds: Boolean) {
            when (val it = PsiUtil.skipParenthesizedExprDown(condition)) {
                is PsiPrefixExpression -> if (it.operationTokenType == JavaTokenType.EXCL) say(it.operand, !holds)
                is PsiPolyadicExpression -> if (it.operationTokenType == if (holds) JavaTokenType.ANDAND else JavaTokenType.OROR) it.operands.forEach { one -> say(one, holds) }
                is PsiInstanceOfExpression -> if (operand(it)?.isReferenceTo(variable) == true && !isSetBetween(variable, it, on)) typeOf(it)?.let { type -> (if (holds) isOne else isNone) += type }
            }
        }
        /** What holds behind [statement]: the code went on from there. */
        fun passed(statement: PsiIfStatement) {
            if (Conditions.leaves(statement.thenBranch)) {
                say(statement.condition, false)
                (statement.elseBranch as? PsiIfStatement)?.let(::passed)
            } else if (Conditions.leaves(statement.elseBranch)) say(statement.condition, true)
        }
        generateSequence<PsiElement>(on) { it.parent }.takeWhile { it !is PsiMember }.zipWithNext().forEach { (child, parent) ->
            when (parent) {
                is PsiIfStatement -> if (child != parent.condition) say(parent.condition, child == parent.thenBranch)
                is PsiConditionalExpression -> if (child != parent.condition) say(parent.condition, child == parent.thenExpression)
                is PsiConditionalLoopStatement -> if (child == parent.body && parent !is PsiDoWhileStatement) say(parent.condition, true)
                is PsiPolyadicExpression -> parent.operationTokenType.takeIf { it == JavaTokenType.ANDAND || it == JavaTokenType.OROR }
                    ?.let { and -> parent.operands.takeWhile { it != child }.forEach { say(it, and == JavaTokenType.ANDAND) } }
                // A `case` can be jumped to, past what stands above it
                is PsiCodeBlock -> generateSequence(child.prevSibling) { it.prevSibling }.takeWhile { it !is PsiSwitchLabelStatement }.filterIsInstance<PsiIfStatement>().forEach(::passed)
            }
        }
        return if (isOne.isEmpty() && isNone.isEmpty()) NOTHING else Asked(isOne, isNone)
    }

    /** The names of what [file] asks about at all: hardly a call stands behind such a question. Found by the word, because walking through each file took long. */
    private fun asked(file: PsiFile): Set<String> = CachedValuesManager.getCachedValue(file) {
        val text = file.viewProvider.contents
        val questions = generateSequence(text.indexOf(INSTANCEOF)) { text.indexOf(INSTANCEOF, it + 1) }.takeWhile { it >= 0 }.map { file.findElementAt(it)?.parent }
        CachedValueProvider.Result.create(questions.filterIsInstance<PsiInstanceOfExpression>().mapNotNullTo(HashSet()) { operand(it)?.referenceName }, PsiModificationTracker.MODIFICATION_COUNT)
    }

    private fun operand(question: PsiInstanceOfExpression): PsiReferenceExpression? = PsiUtil.skipParenthesizedExprDown(question.operand) as? PsiReferenceExpression

    /** Null for a pattern that asks for more than the class: `one instanceof Point(int x, Circle c)`. */
    private fun typeOf(question: PsiInstanceOfExpression): PsiClass? =
        PsiUtil.resolveClassInClassTypeOnly((question.checkType ?: (question.pattern as? PsiTypeTestPattern)?.checkType)?.type)

    /** Whether [variable] can get another value after [question] and before [call]: between the two, or in a loop that only the call is in. */
    private fun isSetBetween(variable: PsiVariable, question: PsiElement, call: PsiElement): Boolean {
        val loops = generateSequence(call.parent) { it.parent }.takeWhile { !PsiTreeUtil.isAncestor(it, question, true) }.filterIsInstance<PsiLoopStatement>().toList()
        return NewObjects.writes(call.containingFile)[variable.name].orEmpty().filter { it.isReferenceTo(variable) }.any { write ->
            write.parent.textRange.endOffset in question.textOffset..call.textOffset || loops.any { PsiTreeUtil.isAncestor(it, write, true) }
        }
    }
}
