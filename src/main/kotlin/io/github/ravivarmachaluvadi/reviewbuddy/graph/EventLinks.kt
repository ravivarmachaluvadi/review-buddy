package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.LambdaUtil
import com.intellij.psi.PsiArrayType
import com.intellij.psi.PsiCapturedWildcardType
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassObjectAccessExpression
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiIntersectionType
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiMethodReferenceExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiModifierList
import com.intellij.psi.PsiNewExpression
import com.intellij.psi.PsiParameter
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiSubstitutor
import com.intellij.psi.PsiType
import com.intellij.psi.PsiTypeParameter
import com.intellij.psi.PsiWildcardType
import com.intellij.psi.impl.java.stubs.index.JavaAnnotationIndex
import com.intellij.psi.impl.java.stubs.index.JavaSuperClassNameOccurenceIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.GlobalSearchScopesCore
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.MethodSignatureUtil
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiUtil
import com.intellij.psi.util.TypeConversionUtil
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers

/**
 * From the code that publishes an event inside a Spring application to the methods that hear it (phase 8a).
 *
 * Spring goes by the event's class: whoever listens to it, or to a type above it, hears it. What stands in its brackets has to fit as well, and
 * the running program knows it only for `class OrderChanged extends Changed<Order>`, and for an event that tells it itself
 * (`ResolvableTypeProvider`). With `new Changed<>(order)` a listener to `Changed<Order>` hears nothing, and that is said. A listener for a type
 * below the one the code names hears it only when the event is one, and that is said too. Whoever listens to every event is named, not followed.
 *
 * A method of the project's own that hands its parameter on to Spring ([handing]) publishes nothing by itself: who calls it does.
 *
 * Not seen: an event a listener gives back, a listener written as a lambda, and whether a listener is switched off by a profile. In which order they run isn't
 * claimed either.
 *
 * Inside a read action, in smart mode; what it found is kept, so make a new one after an edit ([MessageLinks] does). Who listens and who hands on is
 * found once for the project and kept until the code changes: "Flow from here" makes a new one of these for each method.
 */
internal class EventLinks(private val project: Project, private val names: MessageNames) {

    private val main = GlobalSearchScopesCore.projectProductionScope(project)
    private val everywhere = GlobalSearchScope.allScope(project)

    /**
     * A type as the code has it. [name] in full, also when the class isn't there; null when that can't be told. [isWrapped]: it is what a listener
     * to `PayloadApplicationEvent<Paid>` waits for: a Paid, and no child of it.
     */
    private class Kind(val type: PsiClassType, at: PsiElement, val isWrapped: Boolean = false) {
        val cls: PsiClass? = type.resolve()
        val name: String? = if (cls != null) cls.qualifiedName else (at.containingFile as? PsiJavaFile)?.let(JavaMembers::importedNames)?.get(type.className)
        val shown: String = type.rawType().presentableText
    }

    /**
     * A method that hears events.
     *
     * @param kinds any one of them; empty: every event
     * @param decides by its own code which ones; [isLibrarys]: by the code of a library's class that it extends
     * @param how what is said of its way: ", after the commit, in another thread"
     * @param condition its own, as its annotation has it
     * @param isAnnotated by `@EventListener`, not an `ApplicationListener`
     * @param waiting as in [MessageName]. What a method of the project's own does that hands the event on isn't looked at, so then nothing is said
     */
    private class Hearing(
        val method: PsiMethod, val kinds: List<Kind>, val decides: Boolean = false, val isLibrarys: Boolean = false, val how: String = "", val condition: String? = null, val isAnnotated: Boolean = false, val waiting: Waiting? = null,
    )

    /** Whether a listener hears an event. */
    private sealed interface Answer {
        data object Yes : Answer
        data object No : Answer

        /** Only when [what]. */
        data class If(val what: String) : Answer

        /** Its author means it to, but the object has forgotten what is in its brackets. */
        data object Forgotten : Answer
    }

    private val hearing: List<Hearing> get() = hearing(project)
    private val methods: Set<PsiMethod> by lazy { hearing.filter { it.kinds.isNotEmpty() }.map { it.method }.toSet() }

    fun isListener(method: PsiMethod): Boolean = method in methods

    // ---- the side that publishes ----

    /**
     * Which parameter each of the project's own methods hands on to Spring as the event. Fineract's `publishEvent(Object event)` waits for
     * the end of the transaction, a `DomainEvents.publish(DomainEvent event)` only hides Spring: what is published, and to whom, only their
     * callers' code says. A method that nothing in the project calls isn't one: its parameter's type is all there is to know. Nor is one
     * that takes an event of a certain class, `place(OrderPlaced placed)`: it knows what it publishes, and when.
     */
    internal val handing: Map<PsiMethod, Int> get() = handing(project)

    private fun findHanding(): Map<PsiMethod, Int> {
        val files = LinkedHashSet<PsiJavaFile>()
        PsiSearchHelper.getInstance(project).processAllFilesWithWord(PUBLISHES, Searches.java(main), { file -> if (file is PsiJavaFile && HANDS_ON.containsMatchIn(file.viewProvider.contents)) files += file; true }, true)
        val open = ArrayDeque(
            files.sortedBy { it.virtualFile?.path }.flatMap { PsiTreeUtil.findChildrenOfType(it, PsiMethodCallExpression::class.java) }
                .filter { it.methodExpression.referenceName == PUBLISHES && isSprings(it) && isMain(it) }.mapNotNull { handedIn(it, 0) },
        )
        val found = LinkedHashMap<PsiMethod, Int>()
        while (open.isNotEmpty() && found.size < MOST_HANDING) {
            ProgressManager.checkCanceled()
            val (method, at) = open.removeFirst()
            if (method in found || !isOpen(method.parameterList.parameters[at].type, method)) continue
            val same = listOf(method) + EntryPointDetector.overridden(method).filter(ProjectCode::isSource)
            val calls = same.flatMap { Searches.uses(it, main) }.mapNotNull { use -> use.element.let { it as? PsiMethodReferenceExpression ?: it.parent as? PsiMethodCallExpression } }
                .filter { isMain(it) && PsiTreeUtil.getParentOfType(it, PsiMethod::class.java) != method }
            if (calls.isEmpty()) continue
            same.forEach { found.putIfAbsent(it, at) }
            calls.mapNotNullTo(open) { handedIn(it, at) }
        }
        return found
    }

    /** Whether an event of [type] is always of some other class than that: any object, an interface or an abstract class. */
    private fun isOpen(type: PsiType, at: PsiElement): Boolean {
        val kind = classType(type)?.let { Kind(it, at) } ?: return true
        return kind.name in EVERY || kind.cls?.hasModifierProperty(PsiModifier.ABSTRACT) == true
    }

    /** The names of the methods that [published] may know something of. */
    val publishing: Set<String> by lazy { handing.keys.mapTo(HashSet()) { it.name } + PUBLISHES }

    /** The method whose parameter is what [by] is given at [at], and which one it is. */
    private fun handedIn(by: PsiExpression, at: Int): Pair<PsiMethod, Int>? {
        val given = (by as? PsiMethodCallExpression)?.argumentList?.expressions?.getOrNull(at)?.let(names::followed) as? PsiReferenceExpression
        val parameter = given?.resolve() as? PsiParameter ?: return null
        val method = parameter.declarationScope as? PsiMethod ?: return null
        return if (parameter.isVarArgs) null else method to method.parameterList.getParameterIndex(parameter)
    }

    private fun isSprings(by: PsiExpression): Boolean =
        ((by as? PsiMethodCallExpression)?.methodExpression?.qualifierExpression ?: (by as? PsiMethodReferenceExpression)?.qualifierExpression)?.let(::isPublisher) == true

    /**
     * The event of `publisher.publishEvent(…)` or `publisher::publishEvent`, or of a call of the project's own method that hands it on to that
     * ([handing]); null for any other method, also of that name.
     */
    fun published(by: PsiExpression): Sent? {
        val through = if (isSprings(by)) null else ((by as? PsiMethodCallExpression)?.resolveMethod() ?: (by as? PsiMethodReferenceExpression)?.resolve() as? PsiMethod)?.takeIf { it in handing } ?: return null
        val at = through?.let(handing::getValue) ?: 0
        val given = (by as? PsiMethodCallExpression)?.argumentList?.expressions?.getOrNull(at)?.let(names::followed)
        val type = if (by is PsiMethodReferenceExpression) handed(by, at) else given?.type
        val written = classType(type)?.let { Kind(it, by) }
        // Wrapped by hand, as Spring does it by itself: `new PayloadApplicationEvent<>(this, paid)`, or a class that extends that
        val inside = written?.cls?.takeIf { InheritanceUtil.isInheritor(it, PAYLOAD) }?.let { classType(PsiUtil.substituteTypeParameter(written.type, PAYLOAD, 0, false)) }?.let { Kind(it, by) }
        val event = inside?.takeIf { written.name == PAYLOAD } ?: written
        val from = handedIn(by, at)
        val isKnown = event != null && event.name !in EVERY && (event.cls != null || event.name != null)
        if (from != null && handing[from.first] == from.second) {
            return if (through != null) null else Sent(by, MessageName(if (isKnown) event.type.presentableText else "", event = true), emptyList(), HANDED_IN)
        }
        if (event == null || !isKnown) return Sent(by, MessageName("", event = true), emptyList(), if (from != null) HANDED_IN else "its type isn't known here", through = through)
        // The class of `new OrderPlaced(…)` is known for sure; anything else can be a child of its type
        val isMade = given is PsiNewExpression && event === written
        val shown = shown(event.type)
        // With each, when it does; empty: always
        val heard = LinkedHashMap<PsiMethod, Pair<Hearing, Set<String>>>()
        val deaf = LinkedHashSet<PsiMethod>()
        for (one in hearing) {
            val answers = one.kinds.map { hears(event, one, it, isMade) } + if (inside == null || inside === event) emptyList() else one.kinds.map { hears(inside, one, it, isMade = false) }
            val only = if (Answer.Yes in answers) emptySet() else answers.filterIsInstance<Answer.If>().map { it.what }.toSet().ifEmpty {
                if (Answer.Forgotten in answers) deaf += one.method
                continue
            }
            heard.merge(one.method, one to only) { a, b -> a.first to if (a.second.isEmpty() || b.second.isEmpty()) emptySet() else a.second + b.second }
        }
        deaf -= heard.keys
        val listeners = heard.keys.sortedWith(compareBy({ CallTargets.node(it).display }, { CallTargets.node(it).key }, { CallTargets.node(it).filePath.orEmpty() }))
        return Sent(
            by,
            MessageName(shown, event = true),
            listeners,
            why(event, listeners.isEmpty(), deaf),
            conditions = heard.mapNotNull { (method, how) -> condition(how.first, how.second)?.let { method to it } }.toMap(),
            messages = heard.mapValues { (_, how) -> MessageName(shown, event = true, how = how.first.how, waiting = how.first.waiting.takeIf { through == null }) },
            through = through,
        )
    }

    private fun condition(listener: Hearing, only: Set<String>): Condition? =
        listOfNotNull(
            // "the event is Online or Phoned"
            only.sorted().joinToString(" or ").replace(" or $IS", " or ").ifEmpty { null }, listener.condition,
        ).joinToString(" and ").ifEmpty { null }?.let(Conditions::ofListener)

    /** What the listeners don't say; null when they say it all. [deaf]: those that seem to hear it, and don't. */
    private fun why(event: Kind, isUnheard: Boolean, deaf: Set<PsiMethod>): String? {
        val out = goesOut(event)
        val all = hearing.filter { it.kinds.isEmpty() && !it.decides }.map { it.method }.display()
        // Spring's `DefaultSimpUserRegistry` waits for events of its own library, and can't know the project's
        val some = hearing.filter { it.decides && !(it.isLibrarys && event.cls?.let(ProjectCode::isSource) == true) }.map { it.method }.display()
        val nobody = if (event.cls == null || ProjectCode.isSource(event.cls)) "no listener in this project" else "no listener in this project, but a library may have one"
        return listOfNotNull(
            nobody.takeIf { isUnheard && out == null },
            out,
            deaf.display()?.let { (who, _) ->
                val type = shown(event.type)
                "$who won't hear it: Java forgets the <${type.substringAfter('<')} of new $type(…). A class that extends $type keeps it"
            },
            all?.let { (who, one) -> "$who ${if (one) "hears" else "hear"} every event" },
            some?.let { (who, one) -> "$who ${if (one) "decides in its" else "decide in their"} own code which events to hear" },
        ).joinToString("; ").ifEmpty { null }
    }

    /** The first few by name, and whether it is only one. */
    private fun Collection<PsiMethod>.display(): Pair<String, Boolean>? {
        val names = map { CallTargets.node(it).display }.distinct().sorted().ifEmpty { return null }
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

    /** What `events.forEach(publisher::publishEvent)` hands over; [at]: which of several. `Events::publish` gets the object to call it on before them. */
    private fun handed(reference: PsiMethodReferenceExpression, at: Int): PsiType? {
        val type = reference.functionalInterfaceType ?: return null
        val method = LambdaUtil.getFunctionalInterfaceMethod(type) ?: return null
        val isOnGiven = (reference.qualifierExpression as? PsiReferenceExpression)?.resolve() is PsiClass && (reference.resolve() as? PsiMethod)?.hasModifierProperty(PsiModifier.STATIC) == false
        val parameter = method.parameterList.parameters.getOrNull(if (isOnGiven) at + 1 else at) ?: return null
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

    /** Without "capture of", which is IntelliJ's word for what a `?` stands for. */
    private fun shown(type: PsiClassType): String = type.presentableText.replace("capture of ", "")

    /**
     * Whether [one] hears [event] with the [wanted] of its kinds, by the rules of Spring, tried with 5.3, 6.0, 6.1, 6.2 and 7.0. [isMade]: the
     * code makes the object right there, so its class is known; else it can be a child's.
     *
     * Left out: since 6.2 whoever listens to a `PayloadApplicationEvent` of anything hears an object that has forgotten its brackets.
     */
    private fun hears(event: Kind, one: Hearing, wanted: Kind, isMade: Boolean): Answer {
        val cls = event.cls
        val above = wanted.cls
        val below = if (!isMade && cls != null && above != null && above != cls && InheritanceUtil.isInheritorOrSelf(above, cls, true)) Answer.If(IS + wanted.type.rawType().presentableText) else Answer.No
        return when {
            cls == null || above == null -> if (event.name != null && event.name == wanted.name) Answer.Yes else Answer.No
            wanted.name == PAYLOAD -> if (InheritanceUtil.isInheritor(cls, EVENT)) Answer.No else Answer.Yes
            // Nothing is of an interface's class and no other
            wanted.isWrapped && (cls != above || !isMade && cls.hasModifierProperty(PsiModifier.ABSTRACT)) -> below
            !InheritanceUtil.isInheritorOrSelf(cls, above, true) -> below
            else -> inBrackets(event, cls, one, wanted, isMade)
        }
    }

    /** The same for an event of a [cls] that fits, by what stands in its brackets. */
    private fun inBrackets(event: Kind, cls: PsiClass, one: Hearing, wanted: Kind, isMade: Boolean): Answer {
        val isWritten = isBelow(event.type, wanted.type, isOpen = !isMade)
        if (!cls.hasTypeParameters()) return if (isWritten) Answer.Yes else Answer.No
        if (InheritanceUtil.isInheritor(cls, TELLS_ITS_TYPE)) {
            return if (isWritten) Answer.Yes else if (isBelow(event.type, wanted.type, isLoose = true, isOpen = !isMade)) Answer.If(IS + shown(wanted.type)) else Answer.No
        }
        // By the class alone, whatever is in the brackets
        if (isMade && one.isAnnotated && InheritanceUtil.isInheritor(cls, EVENT)) return Answer.Yes
        val factory = JavaPsiFacade.getElementFactory(project)
        val limits = cls.typeParameters.fold(PsiSubstitutor.EMPTY) { all, parameter -> all.put(parameter, parameter.extendsListTypes.firstOrNull() ?: PsiType.getJavaLangObject(PsiManager.getInstance(project), everywhere)) }
        return when {
            isBelow(factory.createType(cls, limits), wanted.type) -> Answer.Yes
            !isWritten -> Answer.No
            isMade -> Answer.Forgotten
            else -> Answer.If("the event's class extends ${shown(wanted.type)}")
        }
    }

    /**
     * Whether a [given] is a [wanted], with all that is in the brackets. [isLoose]: the object says what is in them, and that can be a child of what
     * the code says. [isOpen]: a variable's `?` can stand for anything.
     */
    private fun isBelow(given: PsiType, wanted: PsiType, isLoose: Boolean = false, isOpen: Boolean = false): Boolean {
        if (given is PsiArrayType || wanted is PsiArrayType) return given is PsiArrayType && wanted is PsiArrayType && fits(given.componentType, wanted.componentType)
        val from = PsiUtil.resolveGenericsClassInType(given)
        val cls = from.element ?: return true
        val above = PsiUtil.resolveClassInType(wanted) ?: return true
        if (!InheritanceUtil.isInheritorOrSelf(cls, above, true)) return false
        val inBrackets = (wanted as PsiClassType).parameters.ifEmpty { return true }
        val seen = TypeConversionUtil.getSuperClassSubstitutor(above, cls, from.substitutor)
        return above.typeParameters.zip(inBrackets).all { (parameter, type) -> fits(seen.substitute(parameter), type, isLoose, isOpen && cls.hasTypeParameters()) }
    }

    /** Whether the [given] of some brackets is the [wanted]: the same class, unless a `?` or a T stands there. */
    private fun fits(given: PsiType?, wanted: PsiType, isLoose: Boolean = false, isOpen: Boolean = false): Boolean {
        val limit = when (wanted) {
            is PsiWildcardType -> if (wanted.isExtends) wanted.extendsBound else if (wanted.isSuper) return given == null || isBelow(wanted.superBound, given) else return true
            // Without its brackets: `T extends Comparable<T>` names itself
            is PsiClassType -> (wanted.resolve() as? PsiTypeParameter)?.let { it.extendsListTypes.firstOrNull()?.rawType() ?: return true }
            else -> null
        }
        if (given == null || given is PsiWildcardType || given is PsiCapturedWildcardType) {
            if (isOpen) return true
            // `Changed<List<?>>`, or a class that extends `Changed` without any: an Object is all that is sure
            val most = ((given as? PsiCapturedWildcardType)?.wildcard ?: given as? PsiWildcardType)?.takeIf { it.isExtends }?.extendsBound
            return if (limit != null) (most ?: PsiType.getJavaLangObject(PsiManager.getInstance(project), everywhere)).let { isBelow(it, limit) } else given == null && wanted.equalsToText(OBJECT)
        }
        if (limit != null) return isBelow(given, limit)
        if (given is PsiArrayType || wanted is PsiArrayType) return isBelow(given, wanted)
        val here = PsiUtil.resolveClassInType(given) ?: return true
        val there = PsiUtil.resolveClassInType(wanted) ?: return true
        if (here != there) return isLoose && InheritanceUtil.isInheritorOrSelf(there, here, true)
        // `List` is no `List<Order>`, but it is a `List<?>`
        val own = (given as? PsiClassType)?.parameters.orEmpty()
        return (wanted as? PsiClassType)?.parameters.orEmpty().withIndex().all { (at, type) -> own.getOrNull(at)?.let { fits(it, type) } ?: (type is PsiWildcardType && !type.isBounded) }
    }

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
            val waiting = if (EntryPointDetector.isTransactional(way.last())) Waiting(Transactions.phase(way), Transactions.isForAll(way)) else null
            val condition = EntryPointDetector.said(way, "condition")?.let(names::constant)?.toString()?.trim()?.ifEmpty { null }
            // An interface's or a parent's: what runs is the method that replaces it, as Spring finds the annotation from there too
            (listOf(method) + CallTargets.implementationsOf(method)).filterNot(CallTargets::isAbstract).ifEmpty { listOf(method) }.distinct().map { runs ->
                val thread = if (way.any(EntryPointDetector::isModuleListener) || Transactions.isAsync(runs)) MessageName.ANOTHER_THREAD else ""
                Hearing(runs, if (null in wanted) emptyList() else wanted.filterNotNull(), how = waiting?.phase?.how.orEmpty() + thread, condition = condition, isAnnotated = true, waiting = waiting)
            }
        }
    }

    /** Null: any event at all. */
    private fun kindOf(type: PsiType, at: PsiElement): Kind? {
        val kind = classType(type)?.let { Kind(it, at) } ?: return null
        // `PayloadApplicationEvent<Paid>` is what Spring wraps a Paid in that isn't one of its own events; without anything certain in the brackets it stays that
        if (kind.name == PAYLOAD) return kind.type.parameters.firstOrNull()?.let { inside -> classType(inside)?.let { Kind(it, at, isWrapped = inside is PsiClassType && inside.resolve() !is PsiTypeParameter) } } ?: kind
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
            val isLibrarys = decides && cls.findMethodsByName(FILTER, true).none { ProjectCode.isSource(it) }
            Hearing(runs, if (decides || type == null) emptyList() else listOfNotNull(kindOf(type, cls)), decides, isLibrarys, if (Transactions.isAsync(runs)) ", in another thread" else "")
        }
    }

    /** Spring's own classes aren't there: what the project's classes say themselves. */
    private fun withoutLibrary(): List<Hearing> =
        JavaSuperClassNameOccurenceIndex.getInstance().getOccurrences(LISTENER.substringAfterLast('.'), project, main).mapNotNull { list ->
            val cls = list.parent as? PsiClass ?: return@mapNotNull null
            val type = list.referencedTypes.firstOrNull { Kind(it, cls).name == LISTENER } ?: return@mapNotNull null
            val runs = cls.findMethodsByName(ON_EVENT, false).firstOrNull { it.parameterList.parametersCount == 1 && !CallTargets.isAbstract(it) } ?: return@mapNotNull null
            if (ProjectCode.isTest(cls)) null else Hearing(runs, listOfNotNull(type.parameters.firstOrNull()?.let { kindOf(it, cls) }), how = if (Transactions.isAsync(runs)) ", in another thread" else "")
        }

    private fun isMain(element: PsiElement): Boolean = element.containingFile?.virtualFile?.let(main::contains) == true && !ProjectCode.isTest(element)

    companion object {
        const val PUBLISHES = "publishEvent"

        private fun hearing(project: Project): List<Hearing> = CachedValuesManager.getManager(project).getCachedValue(project) {
            val links = EventLinks(project, MessageNames(project))
            CachedValueProvider.Result.create(links.annotated() + links.classes(), PsiModificationTracker.MODIFICATION_COUNT)
        }

        private fun handing(project: Project): Map<PsiMethod, Int> = CachedValuesManager.getManager(project).getCachedValue(project) {
            CachedValueProvider.Result.create(EventLinks(project, MessageNames(project)).findHanding(), PsiModificationTracker.MODIFICATION_COUNT)
        }

        private const val SHOWN = 3
        private const val MOST_ABOVE = 20
        private const val MOST_HANDING = 100
        private const val HANDED_IN = "the one its caller hands in"
        private const val IS = "the event is "

        /** `publishEvent(event)`: only a name is given. Most files have none, and needn't be read for [handing]. */
        private val HANDS_ON = Regex("$PUBLISHES\\s*\\(\\s*\\(*\\w+\\s*\\)")
        private const val ON_EVENT = "onApplicationEvent"
        private const val FILTER = "supportsEventType"

        private const val CONTEXT = "org.springframework.context."
        private const val PUBLISHER = CONTEXT + "ApplicationEventPublisher"
        private val PUBLISHERS = setOf(PUBLISHER, CONTEXT + "ApplicationContext", CONTEXT + "ConfigurableApplicationContext")
        private const val LISTENER = CONTEXT + "ApplicationListener"
        private const val EVENT = CONTEXT + "ApplicationEvent"
        private const val PAYLOAD = CONTEXT + "PayloadApplicationEvent"
        private val DECIDING = listOf(CONTEXT + "event.GenericApplicationListener", CONTEXT + "event.SmartApplicationListener")
        private const val TELLS_ITS_TYPE = "org.springframework.core.ResolvableTypeProvider"
        private val EXTERNALIZED = listOf("org.springframework.modulith.events.Externalized", "org.jmolecules.event.annotation.Externalized")

        /** Whoever listens to one of these hears every event: Spring makes an event of its own of anything else that is published. */
        private const val OBJECT = "java.lang.Object"
        private val EVERY = setOf(OBJECT, EVENT, "java.util.EventObject")
    }
}
