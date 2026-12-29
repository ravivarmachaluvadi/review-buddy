package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.project.Project
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassInitializer
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiExpressionStatement
import com.intellij.psi.PsiField
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiStatement

/**
 * The order a piece of code runs what it calls, for the Flows tab (phase 4h-2): the keys of the methods, constructors
 * and initializers it runs, each once, at its first run. 3b-1's run-order walk ([CallSequenceBuilder]) reads the code one
 * level deep; a block's branches are read in order, so an `if`'s calls come before its `else`'s.
 *
 * What runs before the code's own body comes first:
 * - a constructor runs its parent class's constructor (the `super(…)` written first, or Java's own call to the no-argument
 *   one), then its class's field initializers and `{ }` blocks in the order they are written, then the rest of its body;
 *   one that starts with `this(…)` runs that constructor first, which runs those;
 * - an instance `main` that Java starts (Java 25) first creates its class with the no-argument constructor;
 * - the constructor Java writes for a class with none runs the parent's, then the initializers.
 *
 * Call inside a read action, in smart mode.
 */
internal class RunOrder(project: Project, messages: MessageLinks? = null) {

    private val builder = CallSequenceBuilder(project, depth = 1, javaWrittenConstructors = true, messages)

    /** A method's or a written constructor's run order. */
    fun of(method: PsiMethod): List<String> {
        val keys = LinkedHashSet<String>()
        val cls = method.containingClass
        val statements = method.body?.statements.orEmpty().toList()
        if (method.isConstructor && cls != null) {
            val first = statements.firstOrNull()?.takeIf { constructorCall(it) != null }
            if (first != null) keys += keysOf(first, method) else superConstructor(cls)?.let(keys::add)
            if (first == null || constructorCall(first) == "super") keys += initializers(cls)
            statements.filter { it !== first }.forEach { keys += keysOf(it, method) }
            return keys.toList()
        }
        if (cls != null && CallTargets.instanceMain(cls) == method) creation(cls)?.let(keys::add)
        keys += keysOf(method.body, method)
        return keys.toList()
    }

    /** A method, a field's initializer or an initializer block. */
    fun of(member: PsiMember): List<String> = when (member) {
        is PsiMethod -> of(member)
        is PsiField -> keysOf(member.initializer, member).toList()
        is PsiClassInitializer -> keysOf(member.body, member).toList()
        else -> emptyList()
    }

    /** The constructor Java writes for [cls], a class with none: the parent's constructor, then the initializers. */
    fun ofJavaWritten(cls: PsiClass): List<String> = (listOfNotNull(superConstructor(cls)) + initializers(cls)).distinct()

    private fun keysOf(code: PsiElement?, owner: PsiMember): LinkedHashSet<String> =
        LinkedHashSet<String>().also { flatten(builder.eventsOf(code, owner), it) }

    private fun flatten(events: List<SeqEvent>, into: MutableSet<String>) {
        for (event in events) {
            when (event) {
                is SeqCall -> into += event.method.key
                is SeqBlock -> event.branches.forEach { flatten(it.events, into) }
                is SeqSend -> Unit
            }
        }
    }

    /** "super" or "this" when [statement] is a constructor's call to another constructor, else null. */
    private fun constructorCall(statement: PsiStatement): String? {
        val text = ((statement as? PsiExpressionStatement)?.expression as? PsiMethodCallExpression)?.methodExpression?.text
        return text?.takeIf { it == "super" || it == "this" }
    }

    /** The parent constructor Java calls when none is written: the parent's no-argument one, written or Java's own. */
    private fun superConstructor(cls: PsiClass): String? {
        val parent = cls.superClass?.takeIf { !it.isInterface && ProjectCode.isSource(it) } ?: return null
        return creation(parent)
    }

    /** The key of the constructor that creates [cls] with no arguments: the written one, or the one Java writes. */
    private fun creation(cls: PsiClass): String? {
        if (cls.constructors.isEmpty()) return CallTargets.defaultConstructor(cls).key
        return cls.constructors.firstOrNull { !it.hasParameters() }?.let { CallTargets.node(it).key }
    }

    companion object {
        /**
         * [items] in the order [order] lists their keys. One it doesn't list (an interface method shown under the method
         * that calls its implementation, an SQL step under its mapper method) keeps its place among such, after the rest.
         */
        fun <T> sort(items: List<T>, order: List<String>, key: (T) -> String): List<T> {
            if (items.size < 2 || order.isEmpty()) return items
            val rank = HashMap<String, Int>(order.size * 2).apply { order.forEachIndexed { i, k -> putIfAbsent(k, i) } }
            return items.sortedBy { rank[key(it)] ?: Int.MAX_VALUE } // sortedBy is stable
        }
    }

    /** The keys of [cls]'s instance field initializers and `{ }` blocks, in the order they are written. */
    private fun initializers(cls: PsiClass): List<String> = cls.children.mapNotNull { member ->
        val instance = member is PsiMember && !member.hasModifierProperty(PsiModifier.STATIC)
        when {
            member is PsiField && instance && member.initializer != null -> CallTargets.initializer(member, cls).key
            member is PsiClassInitializer && instance -> CallTargets.initializer(member, cls).key
            else -> null
        }
    }.distinct()
}
