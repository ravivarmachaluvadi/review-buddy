package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.PsiAnonymousClass
import com.intellij.psi.PsiCallExpression
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassInitializer
import com.intellij.psi.PsiConditionalExpression
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiExpressionList
import com.intellij.psi.PsiField
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiFunctionalExpression
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiMethodReferenceExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiNewExpression
import com.intellij.psi.PsiParenthesizedExpression
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiSuperExpression
import com.intellij.psi.PsiThisExpression
import com.intellij.psi.PsiTypeCastExpression
import com.intellij.psi.PsiVariable
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiUtil

/**
 * How a call gets to the method it calls (phase 8d).
 *
 * @param proxied it goes through another object, a bean as far as the code tells, so what Spring does around that one's methods happens
 *   ([Around]). Not on the own object (`save(x)`, `this.save(x)`), nor on one the code has just made
 * @param through who runs it instead of the code around it, the outermost first; empty: that code does
 * @param waiting it is an event's, whose listener waits for the end of the transaction
 */
data class CallWay(val proxied: Boolean, val through: List<Runner> = emptyList(), val waiting: Waiting? = null) {

    enum class Runner {
        /** Another thread: `executor.submit(() -> …)`. */
        THREAD,

        /** Spring's `TransactionTemplate`, inside a transaction. */
        TRANSACTION,

        /** Spring, when all is saved, and before it tells the listeners: `afterCommit() { … }`. */
        AFTER_COMMIT,

        /** Spring, when all is told: `afterCompletion() { … }`, and a listener to events after the commit where a flow begins. */
        AFTERWARDS,

        /** Who gets a message, or an event in another thread. */
        LISTENER,

        /** Who gets an event when the sender's transaction is over, still in its thread. */
        LATE_LISTENER,

        /** Not known: the function is kept, or given to code that isn't known for running it right there. */
        SOMEBODY,
    }

    /** The way of a call in the code that [outer] leads to, as that one's own. */
    fun inside(outer: CallWay): CallWay = if (outer.through.isEmpty()) this else copy(through = outer.through + through)

    companion object {
        /** No call is written: a constructor runs its fields' initializers. */
        val ITS_OWN = CallWay(proxied = false)

        /**
         * To a listener, which is called on its bean, of what is sent at [site]; null: that isn't known. An event it hears while the sender waits
         * belongs to the sender's transaction.
         */
        internal fun of(message: MessageName, site: PsiElement?): CallWay {
            val own = CallWay(proxied = true, if (message.waits) emptyList() else listOf(if (message.inAnotherThread) Runner.LISTENER else Runner.LATE_LISTENER), message.waiting)
            return if (site == null) own else own.inside(of(site))
        }

        /** Of a [call], or of the name in one. Inside a read action. */
        internal fun of(call: PsiElement): CallWay = written(call).let { CallWay(isProxied(it), runners(it)) }

        private fun written(name: PsiElement): PsiElement {
            var at = name
            while (at !is PsiCallExpression && at !is PsiMethodReferenceExpression) {
                val up = at.parent
                at = if (up is PsiReferenceExpression && up.referenceNameElement == at || up is PsiMethodCallExpression && up.methodExpression == at) up else return name
            }
            return at
        }

        private fun isProxied(call: PsiElement): Boolean = when (call) {
            is PsiMethodCallExpression -> call.methodExpression.qualifierExpression?.let(::isAnother) ?: false
            is PsiMethodReferenceExpression -> call.qualifierExpression?.let(::isAnother) ?: true
            else -> false
        }

        private fun isAnother(on: PsiExpression): Boolean = when (val bare = PsiUtil.skipParenthesizedExprDown(on)) {
            is PsiThisExpression, is PsiSuperExpression, is PsiNewExpression -> false
            is PsiTypeCastExpression -> bare.operand?.let(::isAnother) != false
            is PsiReferenceExpression -> PsiUtil.skipParenthesizedExprDown((bare.resolve() as? PsiVariable)?.initializer).let { it !is PsiNewExpression && it !is PsiThisExpression }
            else -> true
        }

        /** Every lambda, method reference and anonymous class around [call], up to the method it counts for ([CallGraphBuilder.enclosingCode]). */
        private fun runners(call: PsiElement): List<Runner> {
            val found = ArrayList<Runner>()
            var member: PsiMember? = null
            var at: PsiElement? = call
            while (at != null && at !is PsiFile) {
                if (at is PsiFunctionalExpression) runner(at, null)?.let(found::add)
                if (at is PsiMethod || at is PsiField || at is PsiClassInitializer) {
                    val cls = (at as PsiMember).containingClass
                    when {
                        cls is PsiAnonymousClass -> if (at is PsiMethod && isInStaticCode(cls)) break
                        // A class inside a method: who calls it isn't looked up
                        cls != null && PsiUtil.isLocalClass(cls) -> found += Runner.SOMEBODY
                        else -> break
                    }
                    member = at
                } else if (at is PsiAnonymousClass && member?.containingClass == at) {
                    // A field's initializer runs with the `new` itself
                    if (member is PsiMethod) runner(at.parent as? PsiExpression, member, at)?.let(found::add)
                }
                at = at.parent
            }
            return found.asReversed()
        }

        private fun isInStaticCode(cls: PsiClass): Boolean =
            PsiTreeUtil.getParentOfType<PsiMember>(cls, PsiMethod::class.java, PsiField::class.java, PsiClassInitializer::class.java).let { it !is PsiMethod && it?.hasModifierProperty(PsiModifier.STATIC) == true }

        /** Who runs the function [given], or this [method] of an anonymous class [cls]. Null: the code around it, right there. */
        private fun runner(given: PsiExpression?, method: PsiMethod?, cls: PsiClass? = null): Runner? {
            if (cls != null && InheritanceUtil.isInheritor(cls, SYNCHRONIZATION)) AFTERWARDS[method?.name]?.let { return it }
            if (cls != null && InheritanceUtil.isInheritor(cls, THREAD)) return Runner.THREAD
            var at: PsiElement = given ?: return Runner.SOMEBODY
            while (at.parent.let { it is PsiParenthesizedExpression || it is PsiTypeCastExpression || it is PsiConditionalExpression && it.condition != at }) at = at.parent
            // `new Task() { … }.run()`
            if (cls != null && at.parent is PsiReferenceExpression) return null
            val call = (at.parent as? PsiExpressionList)?.parent.let { if (it is PsiAnonymousClass) it.parent else it } as? PsiCallExpression ?: return Runner.SOMEBODY
            // Which of the two `submit` it is doesn't matter
            val target = call.resolveMethod() ?: (call as? PsiMethodCallExpression)?.methodExpression?.multiResolve(true)?.firstNotNullOfOrNull { it.element as? PsiMethod }
            return runner(target ?: return Runner.SOMEBODY, call)
        }

        /** Who runs a function that [target] is given. */
        private fun runner(target: PsiMethod, call: PsiCallExpression): Runner? {
            val cls = target.containingClass ?: return Runner.SOMEBODY
            val type = cls.qualifiedName ?: return Runner.SOMEBODY
            return when {
                InheritanceUtil.isInheritor(cls, TEMPLATE) -> Runner.TRANSACTION
                OTHER_THREADS.any { InheritanceUtil.isInheritor(cls, it) } -> Runner.THREAD
                type in FUTURES -> if (target.name.endsWith("Async")) Runner.THREAD else Runner.SOMEBODY
                RIGHT_THERE.none { if (it.endsWith('.')) type.startsWith(it) && (it != JAVA_UTIL || type.count { c -> c == '.' } == 2) else type == it } -> Runner.SOMEBODY
                isParallel(call) -> Runner.SOMEBODY
                else -> null
            }
        }

        /** `orders.parallelStream().map(…).forEach(…)`: some of it runs in other threads. */
        private fun isParallel(call: PsiCallExpression): Boolean =
            generateSequence(call as? PsiMethodCallExpression) { PsiUtil.skipParenthesizedExprDown(it.methodExpression.qualifierExpression) as? PsiMethodCallExpression }.any { it.methodExpression.referenceName in PARALLEL }

        private const val TEMPLATE = "org.springframework.transaction.support.TransactionOperations"
        private const val SYNCHRONIZATION = "org.springframework.transaction.support.TransactionSynchronization"
        private val AFTERWARDS = mapOf("afterCommit" to Runner.AFTER_COMMIT, "afterCompletion" to Runner.AFTERWARDS)
        private const val THREAD = "java.lang.Thread"
        private val OTHER_THREADS = listOf(
            "java.util.concurrent.Executor", THREAD, "java.lang.Thread.Builder", "java.util.Timer", "java.util.concurrent.StructuredTaskScope", "org.springframework.scheduling.TaskScheduler",
        )
        private val FUTURES = setOf("java.util.concurrent.CompletableFuture", "java.util.concurrent.CompletionStage")
        private const val JAVA_UTIL = "java.util."

        /** Packages (of `java.util.` without those below it) and classes that run a function they are given before they return. */
        private val RIGHT_THERE = listOf(
            JAVA_UTIL, "java.util.stream.", "java.lang.Iterable", "java.util.concurrent.ConcurrentMap", "java.util.concurrent.ConcurrentHashMap", "java.security.AccessController",
            "org.springframework.jdbc.", "org.springframework.retry.", "org.springframework.core.retry.", "org.springframework.data.", "org.springframework.util.",
            "com.google.common.collect.", "org.apache.commons.", "cn.hutool.core.", "com.baomidou.mybatisplus.",
        )
        private val PARALLEL = setOf("parallelStream", "parallel")
    }
}
