package io.github.ravivarmachaluvadi.reviewbuddy.hints.rules

import com.intellij.psi.JavaRecursiveElementWalkingVisitor
import com.intellij.psi.PsiAnnotation
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiModifierListOwner
import com.intellij.psi.PsiThisExpression
import io.github.ravivarmachaluvadi.reviewbuddy.hints.Hint
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType

/**
 * `@Transactional` (Spring's or Jakarta's) added, removed or with other settings on a method or class that exists on
 * both sides (a brand-new transactional class is ordinary new code). Also a changed method that newly calls a
 * `@Transactional` method of its own class directly: the call doesn't go through Spring's proxy, so the callee's settings
 * don't apply. That is harmless only when the caller already runs with exactly the same settings.
 */
internal object TransactionalRule : HintRule {

    private val names = setOf("Transactional")

    override fun reads(path: String) = path.endsWith(".java")

    override fun check(file: ChangedText): List<Hint> {
        val hints = ArrayList<Hint>()
        for (member in file.members) {
            if (member.type != MemberType.METHOD && member.type != MemberType.CLASS && member.type != MemberType.CONSTRUCTOR) continue
            val old = file.baseOf(member) as? PsiModifierListOwner
            val new = file.branchOf(member) as? PsiModifierListOwner
            if (old != null && new != null) annotationChange(member, Code.annotation(old, names), Code.annotation(new, names))?.let { hints += file.hint(HintKind.TRANSACTIONAL, it, member) }
            if (new is PsiMethod && member.kind != ChangeKind.DELETED) hints += selfCalls(file, member, old as? PsiMethod, new)
        }
        return hints
    }

    private fun annotationChange(member: ChangedMember, before: PsiAnnotation?, after: PsiAnnotation?): String? = when {
        before == null && after != null -> "${Code.describe(member)}: @Transactional added"
        before != null && after == null -> "${Code.describe(member)}: @Transactional removed"
        before != null && after != null && !Code.sameCode(before, after) -> "${Code.describe(member)}: ${Code.oneLine(before.text)} → ${Code.oneLine(after.text)}"
        else -> null
    }

    private fun selfCalls(file: ChangedText, member: ChangedMember, old: PsiMethod?, new: PsiMethod): List<Hint> {
        val cls = new.containingClass ?: return emptyList()
        val callerSettings = Code.annotation(new, names) ?: Code.annotation(cls, names)
        val before = old?.let { selfCalled(it, cls) }.orEmpty().map { it.second }.toSet()
        return selfCalled(new, cls)
            .filter { (_, callee) -> callee != new && callee !in before.mapNotNull { sameIn(cls, it) } }
            .filter { (_, callee) -> callerSettings == null || !Code.sameCode(callerSettings, Code.annotation(callee, names)!!) }
            .distinctBy { it.second }
            .map { (call, callee) ->
                file.hint(
                    HintKind.TRANSACTIONAL,
                    "${Code.describe(member)} calls ${JavaMembers.methodSignature(callee)} on its own class: Spring's proxy is skipped, so its @Transactional doesn't apply",
                    member,
                    Code.line(call),
                )
            }
    }

    /** Calls in [method] to a `@Transactional` method of [cls] without going through another object (`save(x)`, `this.save(x)`). */
    private fun selfCalled(method: PsiMethod, cls: PsiClass): List<Pair<PsiMethodCallExpression, PsiMethod>> {
        val transactional = JavaMembers.methods(cls).filter { Code.annotation(it, names) != null }
        if (transactional.isEmpty()) return emptyList()
        val found = ArrayList<Pair<PsiMethodCallExpression, PsiMethod>>()
        method.body?.accept(object : JavaRecursiveElementWalkingVisitor() {
            override fun visitClass(aClass: PsiClass) = Unit // an anonymous or local class's own methods aren't this class's

            override fun visitMethodCallExpression(expression: PsiMethodCallExpression) {
                super.visitMethodCallExpression(expression)
                val qualifier = expression.methodExpression.qualifierExpression
                if (qualifier != null && !(qualifier is PsiThisExpression && qualifier.qualifier == null)) return
                val name = expression.methodExpression.referenceName
                val arguments = expression.argumentList.expressionCount
                transactional.firstOrNull { it.name == name && takes(it, arguments) }?.let { found += expression to it }
            }
        })
        return found
    }

    private fun takes(method: PsiMethod, arguments: Int): Boolean {
        val count = method.parameterList.parametersCount
        return count == arguments || (method.isVarArgs && arguments >= count - 1)
    }

    /** The base version's callee, matched to this side by name and parameter types. */
    private fun sameIn(cls: PsiClass, method: PsiMethod): PsiMethod? {
        val signature = JavaMembers.methodSignature(method)
        return JavaMembers.methods(cls).firstOrNull { JavaMembers.methodSignature(it) == signature }
    }
}
