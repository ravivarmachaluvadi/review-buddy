package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.JavaTokenType
import com.intellij.psi.PsiAssignmentExpression
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiExpressionStatement
import com.intellij.psi.PsiField
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiParameter
import com.intellij.psi.PsiParenthesizedExpression
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiReturnStatement
import com.intellij.psi.PsiStatement
import com.intellij.psi.PsiThisExpression
import com.intellij.psi.PsiTypes
import com.intellij.psi.util.InheritanceUtil

/**
 * Calls that add nothing to reading a flow, so the Flows tab and the diagrams leave them out unless asked ("Show simple
 * calls"). On a real Spring application one endpoint had about 45 call rows, most of them these.
 *
 * A call is simple when its target is:
 * - a **getter** (`getX()` / `isX()` / a record accessor, no parameters) that only returns a field, or has no body to
 *   read (Lombok-generated, a library's, or abstract);
 * - a **setter** (`setX(x)`) that only stores its parameter in a field (and may `return this`), or has no body;
 * - a **builder step**: `builder()` / `toBuilder()`, or anything in a nested class named `<Outer>Builder` (Lombok's
 *   `@Builder` and the usual hand-written shape). A top-level `QueryBuilder` is ordinary code;
 * - an **exception's constructor**;
 * - a **constructor nobody wrote**: a record's implicit one, or one Lombok makes up (`@Data`, `@NoArgsConstructor`,
 *   `@AllArgsConstructor`). A written constructor is shown, even an empty one, and so is a record's compact constructor;
 * - anything in a **result holder**: a class named `Result` or ending in `Result`, `Response`, `Dto` or `DTO`.
 *
 * This only decides the shape of the call's target. A method the branch changed is shown whatever its shape: that is
 * left to the callers of [FlowStep.withoutSimpleCalls].
 */
object TrivialCalls {

    private val RESULT_HOLDER = Regex("""(?:.*Result|.*Response|.*Dto|.*DTO)""")

    /** Call inside a read action. */
    fun isTrivial(method: PsiMethod): Boolean {
        val cls = method.containingClass ?: return false
        return when {
            method.isConstructor && InheritanceUtil.isInheritor(cls, "java.lang.Throwable") -> true
            method.isConstructor && isMadeUp(method) -> true
            isResultHolder(cls) -> true
            isBuilderStep(method, cls) -> true
            isGetter(method, cls) -> true
            isSetter(method) -> true
            else -> false
        }
    }

    private fun isResultHolder(cls: PsiClass): Boolean = cls.name?.let(RESULT_HOLDER::matches) == true

    /**
     * Not in the file's text: a light method the IDE or a plugin made up. Lombok gives its made-up methods a body text, so
     * "has no body" can't tell them apart. A light method standing in for a written one (a record's compact constructor)
     * points at it, and counts as written.
     */
    private fun isMadeUp(method: PsiMethod): Boolean {
        if (method.isPhysical) return false
        val written = method.navigationElement
        return !(written is PsiMethod && written !== method && written.isPhysical)
    }

    private fun isBuilderStep(method: PsiMethod, cls: PsiClass): Boolean {
        if (isBuilderClass(cls)) return true
        if (method.name != "builder" && method.name != "toBuilder") return false
        val returned = (method.returnType as? PsiClassType)?.resolve()
        return returned != null && isBuilderClass(returned)
    }

    /** `Invoice.InvoiceBuilder`: nested, and named after the class it builds. */
    private fun isBuilderClass(cls: PsiClass): Boolean {
        val outer = cls.containingClass ?: return false
        return cls.name == "${outer.name}Builder"
    }

    private fun isGetter(method: PsiMethod, cls: PsiClass): Boolean {
        if (method.parameterList.parametersCount != 0 || method.returnType == null || method.returnType == PsiTypes.voidType()) return false
        val named = hasPrefix(method.name, "get") ||
            (hasPrefix(method.name, "is") && method.returnType == PsiTypes.booleanType()) ||
            (cls.isRecord && cls.recordComponents.any { it.name == method.name })
        if (!named) return false
        val statements = method.body?.statements ?: return true
        val returned = (statements.singleOrNull() as? PsiReturnStatement)?.returnValue ?: return false
        return fieldOf(returned) != null
    }

    private fun isSetter(method: PsiMethod): Boolean {
        val parameter = method.parameterList.parameters.singleOrNull() ?: return false
        if (!hasPrefix(method.name, "set")) return false
        val statements = method.body?.statements ?: return true
        val stores = statements.firstOrNull()?.let { storesParameter(it, parameter) } == true
        return when (statements.size) {
            1 -> stores
            2 -> stores && (statements[1] as? PsiReturnStatement)?.returnValue.let { it is PsiThisExpression && it.qualifier == null }
            else -> false
        }
    }

    /** `this.total = total;` or `total = total2;`: a field set to the parameter, nothing else. */
    private fun storesParameter(statement: PsiStatement, parameter: PsiParameter): Boolean {
        val assignment = (statement as? PsiExpressionStatement)?.expression as? PsiAssignmentExpression ?: return false
        if (assignment.operationTokenType != JavaTokenType.EQ) return false
        val value = unwrap(assignment.rExpression) as? PsiReferenceExpression ?: return false
        return fieldOf(assignment.lExpression) != null && value.resolve() == parameter
    }

    /** The field a bare `total` or `this.total` names, else null. */
    private fun fieldOf(expression: PsiExpression?): PsiField? {
        val reference = unwrap(expression) as? PsiReferenceExpression ?: return null
        val qualifier = reference.qualifierExpression
        if (qualifier != null && !(qualifier is PsiThisExpression && qualifier.qualifier == null)) return null
        return reference.resolve() as? PsiField
    }

    private fun unwrap(expression: PsiExpression?): PsiExpression? {
        var current = expression
        while (current is PsiParenthesizedExpression) current = current.expression
        return current
    }

    /** `getTotal`, not `get` or `getaway`. */
    private fun hasPrefix(name: String, prefix: String): Boolean = name.length > prefix.length && name.startsWith(prefix) && name[prefix.length].isUpperCase()
}

/**
 * The step with its simple calls left out. A simple call stays when it, or anything under it, is a change: a changed
 * getter is a change to review, and hiding it would also hide the path to what is under it. A getter or setter the step
 * no longer calls is left out too.
 */
fun FlowStep.withoutSimpleCalls(): FlowStep = copy(
    children = children.filter { it.keep() }.map { it.withoutSimpleCalls() },
    removed = removed.filterNot { it.target.trivial },
)

private fun FlowStep.keep(): Boolean = !method.trivial || hasChange()

/** The branch changed this step or one below it. */
internal fun FlowStep.hasChange(): Boolean = change != null || children.any { it.hasChange() }
