package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.project.Project
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiAnnotation
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiType
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import java.util.Optional

/** What a method's annotations ask of the transaction it runs in. */
enum class Asks {
    /** To run in one: the open one, or one it starts. */
    ONE,

    /** To run in one of its own; an open one waits. */
    ITS_OWN,

    /** To run outside one. */
    NONE,

    /** Nothing: it runs in the open one if there is one. */
    NOTHING,

    /** One that follows a reactive chain of calls and not the thread: what is open then isn't told. */
    REACTIVE,
}

/**
 * What Spring does around a method that is called on a bean (phase 8d).
 *
 * @param async it runs in another thread
 * @param why the annotation and where it stands: "@Transactional(readOnly = true) on the class OrderService"
 * @param acrossServices Seata's `@GlobalTransactional` stands there too: what other services did is taken back with it
 */
data class Around(val asks: Asks = Asks.NOTHING, val readOnly: Boolean = false, val async: Boolean = false, val why: String = "", val acrossServices: Boolean = false)

/**
 * Reads [Around] from the code, by Spring's own rules: the annotation on the method (or on the one it overrides) counts before the one on
 * its class, and the class is the one the method is written in. An annotation of the team's own that carries one counts too. Transactions set
 * up in XML or by a pointcut aren't seen.
 *
 * Inside a read action.
 */
internal object Transactions {

    private const val SPRING = "org.springframework.transaction.annotation.Transactional"
    private val transactional = arrayOf(SPRING, "jakarta.transaction.Transactional", "javax.transaction.Transactional")
    private const val ASYNC = "org.springframework.scheduling.annotation.Async"

    private val GLOBAL = arrayOf("io.seata.spring.annotation.GlobalTransactional", "org.apache.seata.spring.annotation.GlobalTransactional")

    /** Since Spring 6, the first version that starts a transaction for a method that isn't public. */
    private const val SINCE_6 = "org.springframework.aot.AotDetector"

    /** What a method returns that only describes the work: Reactor's, RxJava's, or their common parent. */
    private val reactive = listOf("reactor.core.publisher.", "org.reactivestreams.", "io.reactivex.")

    private const val MAX_WHY = 160

    /** Null when Spring does nothing around [method], whoever calls it. */
    fun around(method: PsiMethod): Around? = CachedValuesManager.getCachedValue(method) {
        CachedValueProvider.Result.create(Optional.ofNullable(read(method)), PsiModificationTracker.MODIFICATION_COUNT)
    }.orElse(null)

    fun isReactive(type: PsiType?): Boolean = (type as? PsiClassType)?.resolve()?.qualifiedName?.let { name -> reactive.any(name::startsWith) } == true

    /** Whether Spring calls it before there is anything around the object: `@PostConstruct` and `afterPropertiesSet` (phase 8d). */
    fun isTooEarly(method: PsiMethod): Boolean = EntryPointDetector.isPostConstruct(method) || method.name == "afterPropertiesSet" && !method.hasParameters()

    /** Whether Spring calls it only when a transaction is over: a `@TransactionalEventListener`, unless it wants events from outside one too. */
    fun isAfterwards(method: PsiMethod): Boolean {
        val way = EntryPointDetector.eventListener(method)?.takeIf { EntryPointDetector.isTransactional(it.last()) } ?: return false
        return phase(way) != Phase.BEFORE_COMMIT && !isForAll(way)
    }

    /** When the `@TransactionalEventListener` at the end of [way] runs. */
    fun phase(way: List<PsiAnnotation>): Phase =
        EntryPointDetector.said(way, "phase")?.text?.substringAfterLast('.').let { said -> Phase.entries.firstOrNull { it.name == said } } ?: Phase.AFTER_COMMIT

    /** Whether the `@TransactionalEventListener` at the end of [way] wants events from outside a transaction too. */
    fun isForAll(way: List<PsiAnnotation>): Boolean = EntryPointDetector.said(way, "fallbackExecution")?.text == "true"

    private fun read(method: PsiMethod): Around? {
        val cls = method.containingClass ?: return null
        // A child class made at run time, or one beside it, stands around the object: these it can't replace
        if (method.isConstructor || listOf(PsiModifier.PRIVATE, PsiModifier.STATIC, PsiModifier.FINAL).any(method::hasModifierProperty)) return null
        // No code to run, unless a library makes it
        if (CallTargets.isAbstract(method) && !CallTargets.isReadByALibrary(method)) return null
        val async = isAsync(method)
        val asked = if (method.hasModifierProperty(PsiModifier.PUBLIC) || isSince6(method.project)) asked(method, cls) else null
        return if (asked == null) Around(async = true).takeIf { async } else asked.copy(async = async || asked.async, acrossServices = sequenceOf(method, cls).any { EntryPointDetector.way(it, *GLOBAL) != null })
    }

    /** `@Async` on the method, on one it overrides, on its class or above that. */
    fun isAsync(method: PsiMethod): Boolean =
        ((sequenceOf(method) + EntryPointDetector.overridden(method)) + method.containingClass?.let(EntryPointDetector::withParents).orEmpty()).any { EntryPointDetector.way(it, ASYNC) != null }

    private fun asked(method: PsiMethod, cls: PsiClass): Around? {
        for (one in sequenceOf(method) + EntryPointDetector.overridden(method)) {
            // Spring Modulith's own carries both
            one.modifierList.annotations.map { annotation -> EntryPointDetector.carried(annotation, EntryPointDetector::isModuleListener) }.firstOrNull { it.isNotEmpty() }
                ?.let { return Around(Asks.ITS_OWN, async = true, why = why(it, on(one, method))) }
            EntryPointDetector.way(one, *transactional)?.let { return asked(it, method, on(one, method)) }
        }
        return EntryPointDetector.withParents(cls).firstNotNullOfOrNull { type -> EntryPointDetector.way(type, *transactional)?.let { it to type } }
            ?.let { (way, type) -> asked(way, method, "the ${if (type.isInterface) "interface" else "class"} ${type.name}") }
    }

    private fun on(annotated: PsiMethod, method: PsiMethod): String = if (annotated == method) "the method" else CallTargets.node(annotated).display

    private fun asked(way: List<PsiAnnotation>, method: PsiMethod, on: String): Around {
        // Spring's says it with `propagation`; Jakarta's has no other setting, and Spring's `value` is something else
        val setting = EntryPointDetector.said(way, if (EntryPointDetector.isAnnotation(way.last(), SPRING)) "propagation" else "value")?.text?.substringAfterLast('.')
        val asks = when {
            isReactive(method.returnType) -> Asks.REACTIVE
            setting == "REQUIRES_NEW" -> Asks.ITS_OWN
            setting == "NOT_SUPPORTED" || setting == "NEVER" -> Asks.NONE
            // These two only join one
            setting == "SUPPORTS" || setting == "MANDATORY" -> Asks.NOTHING
            else -> Asks.ONE
        }
        return Around(asks, readOnly = EntryPointDetector.said(way, "readOnly")?.text == "true", why = why(way, on))
    }

    private fun why(way: List<PsiAnnotation>, on: String): String {
        fun written(annotation: PsiAnnotation) = annotation.text.replace(Regex("\\s+"), " ").let { if (it.length > MAX_WHY) it.take(MAX_WHY) + "…" else it }
        return "${written(way.first())} on $on" + if (way.size > 1) ", which stands for ${written(way.last())}" else ""
    }

    private fun isSince6(project: Project): Boolean = CachedValuesManager.getManager(project).getCachedValue(project) {
        CachedValueProvider.Result.create(JavaPsiFacade.getInstance(project).findClass(SINCE_6, GlobalSearchScope.allScope(project)) != null, PsiModificationTracker.MODIFICATION_COUNT)
    }
}
