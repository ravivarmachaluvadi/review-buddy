package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.LambdaUtil
import com.intellij.psi.PsiAnnotation
import com.intellij.psi.PsiAnnotationMemberValue
import com.intellij.psi.PsiCapturedWildcardType
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassObjectAccessExpression
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiIntersectionType
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiMethodReferenceExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiModifierList
import com.intellij.psi.PsiNewExpression
import com.intellij.psi.PsiParameter
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiType
import com.intellij.psi.PsiTypeParameter
import com.intellij.psi.PsiWildcardType
import com.intellij.psi.impl.java.stubs.index.JavaAnnotationIndex
import com.intellij.psi.impl.java.stubs.index.JavaSuperClassNameOccurenceIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.GlobalSearchScopesCore
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.MethodSignatureUtil
import com.intellij.psi.util.PsiUtil
import com.intellij.psi.util.TypeConversionUtil
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers

/**
 * From the code that publishes an event inside a Spring application to the methods that hear it (phase 8a).
 *
 * Spring goes by the event's class: whoever listens to it, or to a type above it, hears it. What stands in its brackets counts only where
 * the running program still knows it: for `class OrderChanged extends Changed<Order>`, and for an event that tells it itself
 * (`ResolvableTypeProvider`); never for `new Changed<>(order)`. A listener for a type below the one the code names hears it only
 * when the event is one, and that is said. Whoever listens to every event is named, not followed.
 *
 * Not seen: an event a listener gives back, a listener written as a lambda, and whether a listener is switched off by a profile. In which order they run isn't
 * claimed either.
 *
 * Inside a read action, in smart mode; what it found is kept, so make a new one after an edit ([MessageLinks] does).
 */
internal class EventLinks(private val project: Project, private val names: MessageNames) {

    private val main = GlobalSearchScopesCore.projectProductionScope(project)
    private val everywhere = GlobalSearchScope.allScope(project)

    /** A type as the code has it. [name] in full, also when the class isn't there; null when that can't be told. */
    private class Kind(val type: PsiClassType, at: PsiElement) {
        val cls: PsiClass? = type.resolve()
        val name: String? = if (cls != null) cls.qualifiedName else (at.containingFile as? PsiJavaFile)?.let(JavaMembers::importedNames)?.get(type.className)
        val shown: String = type.rawType().presentableText
    }

    /**
     * A method that hears events.
     *
     * @param kinds any one of them; empty: every event
     * @param decides by its own code which ones
     * @param how what is said of its way: ", after the commit, in another thread"
     * @param condition its own, as its annotation has it
     */
    private class Hearing(val method: PsiMethod, val kinds: List<Kind>, val decides: Boolean = false, val how: String = "", val condition: String? = null)

    private val hearing: List<Hearing> by lazy { annotated() + classes() }
    private val methods: Set<PsiMethod> by lazy { hearing.filter { it.kinds.isNotEmpty() }.map { it.method }.toSet() }

    fun isListener(method: PsiMethod): Boolean = method in methods

    // ---- the side that publishes ----

    /** The event of `publisher.publishEvent(…)` or `publisher::publishEvent`; null for a method of that name that isn't Spring's. */
    fun published(by: PsiExpression): Sent? {
        val on = (by as? PsiMethodCallExpression)?.methodExpression?.qualifierExpression ?: (by as? PsiMethodReferenceExpression)?.qualifierExpression ?: return null
        if (!isPublisher(on)) return null
        val given = (by as? PsiMethodCallExpression)?.argumentList?.expressions?.firstOrNull()?.let(names::followed)
        val type = if (by is PsiMethodReferenceExpression) handed(by) else given?.type
        val event = classType(type)?.let { Kind(it, by) }
        if (event == null || event.name in EVERY || event.cls == null && event.name == null) {
            val parameter = (given as? PsiReferenceExpression)?.resolve() as? PsiParameter
            val isHandedIn = parameter?.declarationScope is PsiMethod
            return Sent(by, MessageName("", event = true), emptyList(), if (isHandedIn) "the one its caller hands in" else "its type isn't known here")
        }
        // The class of `new OrderPlaced(…)` is known for sure; anything else can be a child of its type
        val isMade = given is PsiNewExpression
        val shown = event.type.presentableText
        val heard = LinkedHashMap<PsiMethod, Pair<Hearing, Set<String>>>()
        for (one in hearing) {
            if (one.kinds.isEmpty()) continue
            val only = when {
                one.kinds.any { hears(event, it) } -> emptySet()
                isMade -> continue
                else -> one.kinds.filter { isBelow(it, event) }.map { it.shown }.toSet().ifEmpty { continue }
            }
            heard.merge(one.method, one to only) { a, b -> a.first to if (a.second.isEmpty() || b.second.isEmpty()) emptySet() else a.second + b.second }
        }
        val listeners = heard.keys.sortedWith(compareBy({ CallTargets.node(it).display }, { CallTargets.node(it).key }, { CallTargets.node(it).filePath.orEmpty() }))
        return Sent(
            by,
            MessageName(shown, event = true),
            listeners,
            why(event, listeners.isEmpty()),
            conditions = heard.mapNotNull { (method, how) -> condition(how.first, how.second)?.let { method to it } }.toMap(),
            messages = heard.mapValues { (_, how) -> MessageName(shown, event = true, how = how.first.how) },
        )
    }

    private fun condition(listener: Hearing, only: Set<String>): Condition? =
        listOfNotNull(only.sorted().joinToString(" or ").takeIf { only.isNotEmpty() }?.let { "the event is $it" }, listener.condition).joinToString(" and ").ifEmpty { null }?.let(Conditions::ofListener)

    /** What the listeners don't say; null when they say it all. */
    private fun why(event: Kind, isUnheard: Boolean): String? {
        val out = goesOut(event)
        val all = hearing.filter { it.kinds.isEmpty() && !it.decides }.display()
        val some = hearing.filter { it.decides }.display()
        val nobody = if (event.cls == null || ProjectCode.isSource(event.cls)) "no listener in this project" else "no listener in this project, but a library may have one"
        return listOfNotNull(
            nobody.takeIf { isUnheard && out == null },
            out,
            all?.let { (who, one) -> "$who ${if (one) "hears" else "hear"} every event" },
            some?.let { (who, one) -> "$who ${if (one) "decides in its" else "decide in their"} own code which events to hear" },
        ).joinToString("; ").ifEmpty { null }
    }

    /** The first few by name, and whether it is only one. */
    private fun List<Hearing>.display(): Pair<String, Boolean>? {
        val names = map { CallTargets.node(it.method).display }.distinct().sorted().ifEmpty { return null }
        return names.take(SHOWN).joinToString(", ") + (if (names.size > SHOWN) " and ${names.size - SHOWN} more" else "") to (names.size == 1)
    }

    /** Spring Modulith sends an event with `@Externalized("orders")` on its class to Kafka or RabbitMQ, without a line of code that says so. */
    private fun goesOut(event: Kind): String? {
        val annotation = generateSequence(event.cls) { it.superClass }.take(MOST_ABOVE).firstNotNullOfOrNull { cls -> EXTERNALIZED.firstNotNullOfOrNull { EntryPointDetector.annotation(cls, it) } } ?: return null
        val target = listOf("value", "target").firstNotNullOfOrNull { annotation.findDeclaredAttributeValue(it) }?.let(names::constant)?.toString()?.substringBefore("::").orEmpty()
        return "goes out of the application${if (target.isEmpty()) "" else " to $target"} (@Externalized)"
    }

    private fun isPublisher(on: PsiExpression): Boolean {
        val type = on.type as? PsiClassType ?: return false
        type.resolve()?.let { return InheritanceUtil.isInheritor(it, PUBLISHER) }
        return (on.containingFile as? PsiJavaFile)?.let(JavaMembers::importedNames)?.get(type.className) in PUBLISHERS
    }

    /** What `events.forEach(publisher::publishEvent)` hands over. */
    private fun handed(reference: PsiMethodReferenceExpression): PsiType? {
        val type = reference.functionalInterfaceType ?: return null
        val method = LambdaUtil.getFunctionalInterfaceMethod(type) ?: return null
        val parameter = method.parameterList.parameters.firstOrNull() ?: return null
        return LambdaUtil.getSubstitutor(method, PsiUtil.resolveGenericsClassInType(type)).substitute(parameter.type)
    }

    // ---- types ----

    /** The class type [type] stands for: `Consumer<? super Paid>` gets a `Paid`, a `List<? extends Paid>` gives one, a `T extends Paid` is one. Null: it says nothing. */
    private fun classType(type: PsiType?): PsiClassType? = when (type) {
        is PsiCapturedWildcardType -> classType(type.upperBound)
        is PsiWildcardType -> classType(type.bound)
        is PsiIntersectionType -> type.conjuncts.firstNotNullOfOrNull(::classType)
        is PsiClassType -> (type.resolve() as? PsiTypeParameter)?.let { it.extendsListTypes.firstNotNullOfOrNull(::classType) } ?: type.takeIf { it.resolve() !is PsiTypeParameter }
        else -> null
    }

    /** Spring's own rule (`ApplicationListenerMethodAdapter.supportsEventType`). */
    private fun hears(event: Kind, wanted: Kind): Boolean {
        val above = wanted.cls
        val cls = event.cls
        if (cls == null || above == null) return event.name != null && event.name == wanted.name
        if (wanted.name == PAYLOAD) return !InheritanceUtil.isInheritor(cls, EVENT)
        if (!InheritanceUtil.isInheritorOrSelf(cls, above, true)) return false
        if (wanted.type.parameters.isEmpty()) return true
        val isTold = InheritanceUtil.isInheritor(cls, TELLS_ITS_TYPE)
        if (cls.hasTypeParameters() && !isTold) return true
        val given = TypeConversionUtil.getSuperClassSubstitutor(above, cls, event.type.resolveGenerics().substitutor)
        return above.typeParameters.zip(wanted.type.parameters).all { (parameter, type) -> mayBe(given.substitute(parameter), type, isTold) }
    }

    /** Whether [given] in the event's brackets can be the [wanted] of the listener's. [isLoose]: the object says what it is, which can be a child of what the code says. */
    private fun mayBe(given: PsiType?, wanted: PsiType, isLoose: Boolean): Boolean {
        val here = classType(given)?.resolve() ?: return true
        val there = classType(wanted)?.resolve() ?: return true
        if (here == there) return true
        if (wanted is PsiWildcardType) return if (wanted.isSuper) InheritanceUtil.isInheritorOrSelf(there, here, true) else InheritanceUtil.isInheritorOrSelf(here, there, true)
        return isLoose && InheritanceUtil.isInheritorOrSelf(there, here, true)
    }

    private fun isBelow(wanted: Kind, event: Kind): Boolean = wanted.cls != null && event.cls != null && InheritanceUtil.isInheritorOrSelf(wanted.cls, event.cls, true)

    // ---- the side that listens ----

    /** Methods with `@EventListener`, `@TransactionalEventListener`, Modulith's, or a team's own annotation that carries one. */
    private fun annotated(): List<Hearing> {
        val index = JavaAnnotationIndex.getInstance()
        val found = LinkedHashSet<PsiMethod>()
        closure(EntryPointDetector.eventAnnotations) { name, _ ->
            ProgressManager.checkCanceled()
            index.getAnnotations(name, project, everywhere).mapNotNull { annotation ->
                val owner = (annotation.owner as? PsiModifierList)?.parent
                if (owner is PsiMethod && isMain(owner)) found += owner
                (owner as? PsiClass)?.takeIf { it.isAnnotationType }?.name
            }
        }
        return found.flatMap { method ->
            ProgressManager.checkCanceled()
            val way = EntryPointDetector.eventListener(method) ?: return@flatMap emptyList()
            val named = EntryPointDetector.said(way, "classes", "value")?.let(EntryPointDetector::values).orEmpty().mapNotNull { (it as? PsiClassObjectAccessExpression)?.operand?.type }
            val wanted = named.ifEmpty { listOfNotNull(method.parameterList.parameters.firstOrNull()?.type) }.filterIsInstance<PsiClassType>().map { kindOf(it, method) }
            if (wanted.isEmpty()) return@flatMap emptyList()
            val phase = if (EntryPointDetector.isTransactional(way.last())) phase(EntryPointDetector.said(way, "phase")) else ""
            val condition = EntryPointDetector.said(way, "condition")?.let(names::constant)?.toString()?.trim()?.ifEmpty { null }
            // An interface's or a parent's: what runs is the method that replaces it, as Spring finds the annotation from there too
            (listOf(method) + CallTargets.implementationsOf(method)).filterNot(CallTargets::isAbstract).ifEmpty { listOf(method) }.distinct().map { runs ->
                val thread = if (way.any(EntryPointDetector::isModuleListener) || isAsync(runs) || isAsync(method)) ", in another thread" else ""
                Hearing(runs, if (null in wanted) emptyList() else wanted.filterNotNull(), how = phase + thread, condition = condition)
            }
        }
    }

    private fun phase(value: PsiAnnotationMemberValue?): String = when (value?.text?.substringAfterLast('.')) {
        "BEFORE_COMMIT" -> ", before the commit"
        "AFTER_ROLLBACK" -> ", after a rollback"
        "AFTER_COMPLETION" -> ", after the transaction"
        else -> ", after the commit"
    }

    /** Null: any event at all. */
    private fun kindOf(type: PsiType, at: PsiElement): Kind? {
        val kind = classType(type)?.let { Kind(it, at) } ?: return null
        // `PayloadApplicationEvent<Paid>` is what Spring wraps a Paid in that isn't one of its own events
        if (kind.name == PAYLOAD) kind.type.parameters.firstOrNull()?.let { return kindOf(it, at) }
        return kind.takeIf { it.name !in EVERY }
    }

    /** Classes that are an `ApplicationListener<OrderPlaced>`. */
    private fun classes(): List<Hearing> {
        val library = JavaPsiFacade.getInstance(project).findClass(LISTENER, everywhere)
        if (library == null) return withoutLibrary()
        val declared = library.findMethodsByName(ON_EVENT, false).firstOrNull() ?: return emptyList()
        val factory = JavaPsiFacade.getElementFactory(project)
        return Searches.children(library, everywhere).filter { !it.isInterface && !it.hasModifierProperty(PsiModifier.ABSTRACT) && isMain(it) }.mapNotNull { cls ->
            ProgressManager.checkCanceled()
            val runs = MethodSignatureUtil.findMethodBySuperMethod(cls, declared, true)?.takeIf { ProjectCode.isSource(it) && !CallTargets.isAbstract(it) } ?: return@mapNotNull null
            val decides = DECIDING.any { InheritanceUtil.isInheritor(cls, it) }
            val type = PsiUtil.substituteTypeParameter(factory.createType(cls), LISTENER, 0, false)
            Hearing(runs, if (decides || type == null) emptyList() else listOfNotNull(kindOf(type, cls)), decides, if (isAsync(runs)) ", in another thread" else "")
        }
    }

    /** Spring's own classes aren't there: what the project's classes say themselves. */
    private fun withoutLibrary(): List<Hearing> =
        JavaSuperClassNameOccurenceIndex.getInstance().getOccurrences(LISTENER.substringAfterLast('.'), project, main).mapNotNull { list ->
            val cls = list.parent as? PsiClass ?: return@mapNotNull null
            val type = list.referencedTypes.firstOrNull { Kind(it, cls).name == LISTENER } ?: return@mapNotNull null
            val runs = cls.findMethodsByName(ON_EVENT, false).firstOrNull { it.parameterList.parametersCount == 1 && !CallTargets.isAbstract(it) } ?: return@mapNotNull null
            if (ProjectCode.isTest(cls)) null else Hearing(runs, listOfNotNull(type.parameters.firstOrNull()?.let { kindOf(it, cls) }), how = if (isAsync(runs)) ", in another thread" else "")
        }

    private fun isAsync(method: PsiMethod): Boolean = listOfNotNull(method, method.containingClass).any { owner ->
        owner.modifierList?.annotations.orEmpty().any { annotation -> EntryPointDetector.carried(annotation) { one: PsiAnnotation -> EntryPointDetector.isAnnotation(one, ASYNC) }.isNotEmpty() }
    }

    private fun isMain(element: PsiElement): Boolean = element.containingFile?.virtualFile?.let(main::contains) == true && !ProjectCode.isTest(element)

    companion object {
        const val PUBLISHES = "publishEvent"

        private const val SHOWN = 3
        private const val MOST_ABOVE = 20
        private const val ON_EVENT = "onApplicationEvent"

        private const val CONTEXT = "org.springframework.context."
        private const val PUBLISHER = CONTEXT + "ApplicationEventPublisher"
        private val PUBLISHERS = setOf(PUBLISHER, CONTEXT + "ApplicationContext", CONTEXT + "ConfigurableApplicationContext")
        private const val LISTENER = CONTEXT + "ApplicationListener"
        private const val EVENT = CONTEXT + "ApplicationEvent"
        private const val PAYLOAD = CONTEXT + "PayloadApplicationEvent"
        private val DECIDING = listOf(CONTEXT + "event.GenericApplicationListener", CONTEXT + "event.SmartApplicationListener")
        private const val TELLS_ITS_TYPE = "org.springframework.core.ResolvableTypeProvider"
        private const val ASYNC = "org.springframework.scheduling.annotation.Async"
        private val EXTERNALIZED = listOf("org.springframework.modulith.events.Externalized", "org.jmolecules.event.annotation.Externalized")

        /** Whoever listens to one of these hears every event: Spring makes an event of its own of anything else that is published. */
        private val EVERY = setOf("java.lang.Object", EVENT, "java.util.EventObject")
    }
}
