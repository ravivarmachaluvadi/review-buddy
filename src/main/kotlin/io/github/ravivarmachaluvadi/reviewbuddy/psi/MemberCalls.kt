package io.github.ravivarmachaluvadi.reviewbuddy.psi

import com.intellij.psi.JavaRecursiveElementWalkingVisitor
import com.intellij.psi.PsiArrayType
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiLocalVariable
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiMethodReferenceExpression
import com.intellij.psi.PsiNewExpression
import com.intellij.psi.PsiParameter
import com.intellij.psi.PsiParenthesizedExpression
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiSuperExpression
import com.intellij.psi.PsiThisExpression
import com.intellij.psi.PsiTypeElement
import com.intellij.psi.PsiVariable
import com.intellij.psi.util.PsiTreeUtil

/**
 * One call a method makes, by what its text says: the class it is made on ([owner], a simple name; null when the text
 * doesn't say, as in `find().first()`) and the method's name, [NEW] for a constructor. [ownerFqn] is the class's full
 * name when the file's imports or the method's own class give it.
 */
data class CallRef(val owner: String?, val name: String, val ownerFqn: String? = null) {

    val isConstructor: Boolean get() = name == NEW

    /** `ParameterUtils.handleEscapes`, `new Order`. */
    val display: String get() = if (isConstructor) "new $owner" else "$owner.$name"

    companion object {
        const val NEW = "new"
    }
}

/**
 * What a changed method calls now compared with its base version: the calls only the base made ([removed]) and the calls
 * only the branch makes ([added]), each once, in the order the code reads.
 */
data class CallChange(val removed: List<CallRef>, val added: List<CallRef>) {

    val isEmpty: Boolean get() = removed.isEmpty() && added.isEmpty()

    companion object {
        val NONE = CallChange(emptyList(), emptyList())
    }
}

/**
 * The calls in a method's two versions, compared (phase 4e-2). Text only, like [MemberEdits]: the versions are parsed on
 * their own, outside the project, so a call's class is what the code says it is made on:
 * - a class named in the call (`ParameterUtils.handleEscapes(x)`, `ParameterUtils::handleEscapes`, `new Order()`);
 * - the declared type of the variable it is made on: a local variable (a `var` set to `new X(..)` too), a parameter, or a
 *   field of the class (`audit.record(..)`, `this.audit.record(..)`);
 * - the method's own class for `foo()` and `this.foo()`, its parent class (as written after `extends`) for `super.foo()`.
 * Anything else (`find().first()`, a lambda parameter, an inherited field) has no class: such a call is never reported.
 *
 * A call is removed when the branch no longer calls that class's method of that name at all, nor a method of that name on
 * something whose class the text doesn't give (it may be the same call): a changed argument or another overload is not a
 * removed call. New calls the other way round.
 */
object MemberCalls {

    /** Call inside a read action. */
    fun of(before: PsiMethod, after: PsiMethod): CallChange {
        val old = calls(before)
        val new = calls(after)
        return CallChange(onlyIn(old, new), onlyIn(new, old))
    }

    /** The calls in [these], with a class, that [others] doesn't make. Each class and name once, first place kept. */
    private fun onlyIn(these: List<CallRef>, others: List<CallRef>): List<CallRef> =
        these
            .filter { call -> call.owner != null && others.none { it.name == call.name && (it.owner == call.owner || it.owner == null) } }
            .distinctBy { it.owner to it.name }

    /** Every call in [method]'s body, in the order the code reads (a call before the calls in its arguments). */
    fun calls(method: PsiMethod): List<CallRef> {
        val body = method.body ?: return emptyList()
        val owners = Owners(method)
        val out = ArrayList<CallRef>()
        body.accept(object : JavaRecursiveElementWalkingVisitor() {
            override fun visitMethodCallExpression(expression: PsiMethodCallExpression) {
                val reference = expression.methodExpression
                val name = reference.referenceName
                // this(..) and super(..) in a constructor are the class's own constructors, not calls to read
                if (name != null && name != "this" && name != "super") out += owners.of(reference.qualifierExpression, expression).call(name)
                super.visitMethodCallExpression(expression)
            }

            override fun visitNewExpression(expression: PsiNewExpression) {
                // An array makes none of its objects (phase 7p)
                expression.classReference?.takeUnless { expression.isArrayCreation }?.let { out += owners.named(it.referenceName, it.text).call(CallRef.NEW) }
                super.visitNewExpression(expression)
            }

            override fun visitMethodReferenceExpression(expression: PsiMethodReferenceExpression) {
                val name = if (!expression.isConstructor) expression.referenceName else CallRef.NEW.takeUnless { expression.qualifierType?.type is PsiArrayType }
                if (name != null) {
                    val qualifier = expression.qualifierExpression
                    val owner = if (qualifier != null) owners.of(qualifier, expression) else owners.ofType(expression.qualifierType)
                    out += owner.call(name)
                }
                super.visitMethodReferenceExpression(expression)
            }
        })
        return out
    }

    /** A class as the text names it: simple name, and full name when known. Both null when the text doesn't say. */
    private data class Owner(val simple: String?, val fqn: String?) {
        fun call(name: String) = CallRef(simple, name, fqn)
    }

    private val UNKNOWN = Owner(null, null)

    /** Works out the class a call is made on, inside one method, by the names written in its file. */
    private class Owners(private val method: PsiMethod) {

        private val imports: Map<String, String> = (method.containingFile as? PsiJavaFile)?.let(JavaMembers::importedNames).orEmpty()
        private val own: PsiClass? = method.containingClass

        fun of(qualifier: PsiExpression?, at: PsiElement): Owner = when (qualifier) {
            null -> ownClass()
            is PsiParenthesizedExpression -> of(qualifier.expression, at)
            is PsiThisExpression -> qualifier.qualifier?.let { named(it.referenceName, it.text) } ?: ownClass()
            is PsiSuperExpression -> own?.extendsList?.referenceElements?.firstOrNull()?.let { named(it.referenceName, it.text) } ?: UNKNOWN
            is PsiNewExpression -> qualifier.classReference?.let { named(it.referenceName, it.text) } ?: UNKNOWN
            is PsiReferenceExpression -> ofReference(qualifier, at)
            else -> UNKNOWN
        }

        fun ofType(type: PsiTypeElement?): Owner = type?.let { named(JavaMembers.typeKey(it), it.text) } ?: UNKNOWN

        /**
         * `x` (a variable, else a class if it starts with a capital), `this.x` (a field), `a.b.Thing` (a class written
         * with its package). Anything else, such as `order.lines`, has no class the text gives.
         */
        private fun ofReference(reference: PsiReferenceExpression, at: PsiElement): Owner {
            val name = reference.referenceName ?: return UNKNOWN
            val qualifier = reference.qualifierExpression
            return when {
                qualifier == null -> variable(name, at, fieldsOnly = false)?.let(::typeOf)
                    ?: if (name.first().isUpperCase()) named(name, name) else UNKNOWN
                qualifier is PsiThisExpression && qualifier.qualifier == null -> variable(name, at, fieldsOnly = true)?.let(::typeOf) ?: UNKNOWN
                name.first().isUpperCase() && isPackage(qualifier, at) -> named(name, reference.text)
                else -> UNKNOWN
            }
        }

        /** `a.b` in `a.b.Thing`: lower-case names, none of them a variable. */
        private fun isPackage(expression: PsiExpression, at: PsiElement): Boolean {
            val reference = expression as? PsiReferenceExpression ?: return false
            val name = reference.referenceName ?: return false
            if (!name.first().isLowerCase()) return false
            val qualifier = reference.qualifierExpression ?: return variable(name, at, fieldsOnly = false) == null
            return isPackage(qualifier, at)
        }

        fun named(simple: String?, written: String?): Owner {
            if (simple.isNullOrEmpty()) return UNKNOWN
            val plain = written?.substringBefore('<')?.filterNot(Char::isWhitespace)
            val fqn = imports[simple]
                ?: plain?.takeIf { '.' in it && it.first().isLowerCase() }
                ?: own?.takeIf { it.name == simple }?.qualifiedName
            return Owner(simple, fqn)
        }

        private fun ownClass(): Owner = own?.let { Owner(it.name, it.qualifiedName) } ?: UNKNOWN

        /** The variable [name] means at [at], by name: the method's own locals and parameters, then fields of the classes around it. */
        private fun variable(name: String, at: PsiElement, fieldsOnly: Boolean): PsiVariable? {
            if (!fieldsOnly) {
                PsiTreeUtil.findChildrenOfType(method, PsiVariable::class.java)
                    .firstOrNull { (it is PsiLocalVariable || it is PsiParameter) && it.name == name }
                    ?.let { return it }
            }
            return generateSequence(PsiTreeUtil.getParentOfType(at, PsiClass::class.java)) { PsiTreeUtil.getParentOfType(it, PsiClass::class.java) }
                .firstNotNullOfOrNull { cls -> cls.fields.firstOrNull { it.name == name } }
        }

        /** The class a variable is declared with; for `var x = new Thing(..)`, Thing. A lambda parameter has none. */
        private fun typeOf(variable: PsiVariable): Owner {
            val type = variable.typeElement ?: return UNKNOWN
            if (type.isInferredType) {
                val created = (variable as? PsiLocalVariable)?.initializer as? PsiNewExpression ?: return UNKNOWN
                return created.classReference?.let { named(it.referenceName, it.text) } ?: UNKNOWN
            }
            return ofType(type)
        }
    }
}
