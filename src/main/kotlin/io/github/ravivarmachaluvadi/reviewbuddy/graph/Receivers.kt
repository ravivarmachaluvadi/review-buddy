package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.LambdaUtil
import com.intellij.psi.PsiAnonymousClass
import com.intellij.psi.PsiCapturedWildcardType
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiEnumConstant
import com.intellij.psi.PsiIntersectionType
import com.intellij.psi.PsiJavaCodeReferenceElement
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiMethodReferenceExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiNewExpression
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiResourceListElement
import com.intellij.psi.PsiSubstitutor
import com.intellij.psi.PsiSuperExpression
import com.intellij.psi.PsiThisExpression
import com.intellij.psi.PsiType
import com.intellij.psi.PsiTypeParameter
import com.intellij.psi.PsiWildcardType
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.searches.ClassInheritorsSearch
import com.intellij.psi.search.searches.FunctionalExpressionSearch
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.MethodSignatureUtil
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiTypesUtil
import com.intellij.psi.util.PsiUtil
import com.intellij.psi.util.TypeConversionUtil
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/**
 * Whose object a method runs on (phase 7k). Each call of a way can be right and the way still impossible: `csv.write()` runs
 * `Export.write`, and `Export.write` calls `row()`, which can run any export's version; but not XmlExport's, because the object is
 * still the CSV export. So the walks up and down take along which classes `this` can be:
 *
 * - a call on `this` (`row()`, `super.write()`, `this(…)`, and what a constructor runs) keeps the object and narrows its classes;
 * - a call on something else starts again, with the classes that can be held there; `new X()` and an enum's constant are exact;
 * - the types in angle brackets belong to the object: in an `OrderService extends Base<Order, OrderDao>`, Base's `D dao` is an OrderDao.
 *
 * What isn't known leaves every class in, and the call says "one of these runs": so it is when the type in angle brackets is one that
 * nothing in the project is (`BaseService<Order, OrderRepository>`), whose object may hand over to any class of the parent's type. Call inside a read action, in smart mode.
 */
internal object Receivers {

    /** The classes an object can be, when that is fewer than its method's class allows. Never empty. */
    class Self(val classes: Set<PsiClass>) {
        val id: String = classes.map { it.qualifiedName ?: "${it.containingFile?.virtualFile?.path}@${it.textOffset}" }.sorted().joinToString("|")
        val isValid: Boolean get() = classes.all(PsiClass::isValid)
    }

    /**
     * Whether two objects (null = any) can be one: they have a class in common. A method that runs again on another object isn't going
     * round (phase 7m).
     */
    fun canBeSame(a: Self?, b: Self?): Boolean = a == null || b == null || a.classes.any(b.classes::contains)

    /** One object that is an [a] and a [b] (null = any). */
    fun both(a: Self?, b: Self?): Self? = if (a == null || b == null) a ?: b else a.classes.filterTo(LinkedHashSet(), b.classes::contains).ifEmpty { null }?.let(::Self) ?: b

    /** [canBeSame] by their [Self.id] ("" = any). */
    private fun canBeSame(a: String, b: String): Boolean = a.isEmpty() || b.isEmpty() || a == b || a.split('|').any(b.split('|').toSet()::contains)

    /** Whether the method [key] on the object [on] goes round to one of [above]: methods being run, each with its object. */
    fun goesRound(above: List<Pair<String, String>>, key: String, on: String): Boolean = above.any { it.first == key && canBeSame(it.second, on) }

    /**
     * What a call is made on. [classes]: what that can be, null when it isn't the project's. [virtual]: the object's class decides which
     * version runs. [outside]: the types among them whose class a library makes while the application runs.
     */
    private class Receiver(val own: Boolean, val virtual: Boolean, val classes: Set<PsiClass>?, val type: PsiType? = null, val exact: Boolean = false, val outside: Set<PsiClass> = emptySet())

    /** A step up: whether the call can run the method on that object at all, and then what the caller's own object can be. */
    class Above(val possible: Boolean, val self: Self?)

    private val ANY = Above(true, null)
    private val NONE = Above(false, null)

    /**
     * The versions of [called] that [call] runs, each with what the object it runs on can be. The call stands in code of the class [home],
     * which runs on [self]. [usual]: the versions for any object.
     */
    fun below(call: PsiElement?, called: PsiMethod, home: PsiClass?, self: Self?, usual: List<PsiMethod>, tests: Boolean): List<Pair<PsiMethod, Self?>> {
        if (called.hasModifierProperty(PsiModifier.STATIC)) return usual.map { it to null }
        val on = receiver(call, called, home, self, tests)
        val classes = on.classes ?: return usual.map { it to null }
        if (!on.virtual) return usual.map { it to narrow(classes, it.containingClass, tests) }
        val byVersion = classes.groupBy { version(it, called) }
        val known = self != null && (on.own || dependsOn(on.type, home)) || on.exact
        val versions = if (!known) usual else byVersion.keys.filterNotNull().filter { ProjectCode.isSource(it) }
            .let { found -> (found.filterNot(CallTargets::isAbstract) + on.outside.mapNotNull { version(it, called) }).distinct().ifEmpty { found } }
            .sortedWith(compareBy({ it != called }, { CallTargets.node(it).display }, { CallTargets.node(it).key }, { CallTargets.node(it).filePath.orEmpty() }))
        if (known && versions.isEmpty() && null in byVersion) return usual.map { it to null }
        return versions.map { version -> version to byVersion[version]?.let { narrow(it.toSet(), version.containingClass, tests) } }
    }

    /**
     * Whether [call], in code of the class [home], can run [version] on an object that is one of [self]; and what the caller's object can
     * be then. [target] is the class of the code that is run: [version]'s, or the one an initializer is in (then [version] is null).
     */
    fun above(call: PsiElement?, version: PsiMethod?, target: PsiClass?, self: Self?, home: PsiClass?, tests: Boolean): Above {
        if (target == null || home == null || version?.hasModifierProperty(PsiModifier.STATIC) == true) return ANY
        val called = resolved(call) ?: version
        val on = receiver(call, called, home, null, tests)
        val all = self?.classes ?: possible(target, tests) ?: return ANY
        fun runs(cls: PsiClass) = !on.virtual || version == null || called == null || CallTargets.isAbstract(version) || version(cls, called) == version
        if (on.own) {
            val next = all.filterTo(LinkedHashSet()) { InheritanceUtil.isInheritorOrSelf(it, home, true) && runs(it) }
            return if (next.isEmpty()) NONE else Above(true, narrow(next, home, tests))
        }
        val depends = dependsOn(on.type, home)
        // The usual rule has looked at a single call already
        if (self == null && !depends) return ANY
        if (!depends) return if (on.classes == null || on.classes.any { it in all && runs(it) }) ANY else NONE
        val homes = possible(home, tests) ?: return ANY
        val next = homes.filterTo(LinkedHashSet()) { mine -> classesOf(on.type, called?.containingClass, home, mine, tests)?.any { it in all && runs(it) } ?: true }
        return if (next.isEmpty()) NONE else Above(true, narrow(next, home, tests))
    }

    /** What the object can be on which [call], made in code of [home] on [self], runs [version] (or [target]'s initializers). */
    fun next(call: PsiElement?, version: PsiMethod?, target: PsiClass?, home: PsiClass?, self: Self?, tests: Boolean): Self? {
        if (target == null || version?.hasModifierProperty(PsiModifier.STATIC) == true) return null
        val called = resolved(call) ?: version
        val on = receiver(call, called, home, self, tests)
        val classes = on.classes?.filterTo(LinkedHashSet()) {
            InheritanceUtil.isInheritorOrSelf(it, target, true) && (!on.virtual || version == null || called == null || version(it, called) == version)
        }
        return if (classes.isNullOrEmpty()) null else narrow(classes, target, tests)
    }

    /** What two calls of the same method leave possible. */
    fun either(a: Self?, b: Self?, target: PsiClass?, tests: Boolean): Self? = if (a == null || b == null) null else if (a.id == b.id) a else narrow(a.classes + b.classes, target, tests)

    private fun narrow(classes: Set<PsiClass>, home: PsiClass?, tests: Boolean): Self? =
        if (classes.isEmpty() || home != null && classes == possible(home, tests)) null else Self(classes)

    /** The method [call] names, or the `close()` a resource ends with. */
    fun resolved(call: PsiElement?): PsiMethod? = when (call) {
        is PsiMethodCallExpression -> call.resolveMethod()
        is PsiReferenceExpression -> call.resolve() as? PsiMethod
        is PsiResourceListElement -> CallTargets.closer(call)
        else -> null
    }

    private fun receiver(call: PsiElement?, called: PsiMethod?, home: PsiClass?, self: Self?, tests: Boolean): Receiver {
        fun own(virtual: Boolean) = Receiver(true, virtual, self?.classes ?: home?.let { possible(it, tests) })
        fun other(type: PsiType?): Receiver {
            val declaring = called?.containingClass
            if (self == null || !dependsOn(type, home)) return Receiver(false, true, classesOf(type, declaring, null, null, tests), type)
            return Receiver(false, true, ofEach(type, declaring, home!!, self, tests), type, outside = self.classes.mapNotNullTo(LinkedHashSet()) { madeOutside(seen(type, home, it), declaring, tests) })
        }
        fun exactly(cls: PsiClass?) = Receiver(false, false, cls?.takeIf { ProjectCode.isSource(it) }?.let(::setOf), exact = true)
        when (call) {
            // Nobody writes it: a constructor runs its class's initializers, a child's its parent's
            null, is PsiMethod, is PsiClass -> return own(virtual = false)
            is PsiResourceListElement -> return other(call.type)
            is PsiEnumConstant -> return exactly(call.initializingClass ?: call.containingClass)
            is PsiNewExpression -> return exactly(call.anonymousClass ?: call.classReference?.resolve() as? PsiClass)
        }
        // The search for a constructor's callers gives the class name in `Order::new`, not the whole of it
        (call?.parent as? PsiMethodReferenceExpression)?.takeIf { it.isConstructor && it.qualifier == call }?.let { return exactly((call as? PsiJavaCodeReferenceElement)?.resolve() as? PsiClass) }
        val name = (call as? PsiMethodCallExpression)?.methodExpression ?: call as? PsiReferenceExpression
        if (name == null) return exactly((call.parent as? PsiAnonymousClass) ?: (call as? PsiJavaCodeReferenceElement)?.resolve() as? PsiClass)
        if (name is PsiMethodReferenceExpression && name.isConstructor) return exactly((name.qualifier as? PsiJavaCodeReferenceElement)?.resolve() as? PsiClass)
        if (called?.isConstructor == true || called == null && name.referenceName in setOf("this", "super")) return own(virtual = false) // this(…), super(…)
        val virtual = called == null || CallTargets.canBeOverridden(called)
        val qualifier = PsiUtil.skipParenthesizedExprDown(name.qualifierExpression)
        fun around() = PsiTreeUtil.getParentOfType(call, PsiClass::class.java)
        fun on(cls: PsiClass?, virtual: Boolean) = if (cls == null || cls == home) own(virtual) else Receiver(false, virtual, possible(cls, tests))
        return when {
            qualifier is PsiSuperExpression -> on((qualifier.qualifier?.resolve() as? PsiClass)?.takeIf { PsiTreeUtil.isAncestor(it, call, true) } ?: around(), false)
            qualifier is PsiThisExpression -> on(qualifier.qualifier?.resolve() as? PsiClass ?: around(), virtual)
            qualifier == null && name !is PsiMethodReferenceExpression -> {
                val declaring = called?.containingClass
                on(generateSequence(around()) { PsiTreeUtil.getParentOfType(it, PsiClass::class.java) }.firstOrNull { declaring == null || InheritanceUtil.isInheritorOrSelf(it, declaring, true) }, virtual)
            }
            qualifier is PsiNewExpression -> Receiver(false, virtual, exactly(qualifier.anonymousClass ?: qualifier.classReference?.resolve() as? PsiClass).classes, exact = true)
            else -> {
                val what = (qualifier as? PsiReferenceExpression)?.resolve()
                when {
                    what is PsiEnumConstant -> Receiver(false, virtual, exactly(what.initializingClass ?: what.containingClass).classes, exact = true)
                    what is PsiClass -> Receiver(false, virtual, possible(what, tests))
                    else -> other(qualifier?.type ?: (name as? PsiMethodReferenceExpression)?.qualifierType?.type).let { if (virtual) it else Receiver(false, false, it.classes, it.type) }
                }
            }
        }
    }

    /** Whether [type] names a type parameter of [home]: what it is, the object's own class says. */
    private fun dependsOn(type: PsiType?, home: PsiClass?): Boolean =
        type != null && home != null && home.typeParameters.isNotEmpty() && PsiTypesUtil.mentionsTypeParameters(type, home.typeParameters.toSet())

    private fun ofEach(type: PsiType?, declaring: PsiClass?, home: PsiClass, self: Self, tests: Boolean): Set<PsiClass>? {
        val found = LinkedHashSet<PsiClass>()
        for (cls in self.classes) found += classesOf(type, declaring, home, cls, tests) ?: return null
        return found
    }

    /** What something of [type] can be; written in [home] and read as a [mine], one of its children, sees it. Null: not a class of the project. */
    private fun classesOf(type: PsiType?, declaring: PsiClass?, home: PsiClass?, mine: PsiClass?, tests: Boolean): Set<PsiClass>? {
        val seen = seen(type, home, mine)
        if (seen != type) madeOutside(seen, declaring, tests)?.let { outside -> return bound(type, declaring)?.let { classesOf(seen(it, home, mine), declaring, null, null, tests) }.orEmpty() + outside }
        val heldType = classType(seen, declaring) ?: return null
        val held = heldType.resolveGenerics()
        val cls = held.element ?: return null
        if (cls is PsiTypeParameter) return bound(seen, declaring)?.let { classesOf(it, declaring, null, null, tests) }
        val all = possible(cls, tests) ?: return null
        // The same type is asked about again and again: of a `Command<T>` with hundreds of versions that took minutes (phase 7m)
        return CachedValuesManager.getCachedValue(cls) {
            CachedValueProvider.Result.create(ConcurrentHashMap<Pair<PsiType, Boolean>, Set<PsiClass>>(), PsiModificationTracker.MODIFICATION_COUNT)
        }.getOrPut(heldType to tests) { all.filterTo(LinkedHashSet()) { CallTargets.typesFit(cls, held.substitutor, it) } }.ifEmpty { null }
    }

    /** For a type parameter, what it has to be at least: the one of its bounds that has [declaring]'s methods. */
    private fun bound(type: PsiType?, declaring: PsiClass?): PsiClassType? = (classType(type, declaring)?.resolve() as? PsiTypeParameter)?.extendsListTypes
        ?.firstOrNull { bound -> declaring == null || bound.resolve()?.let { InheritanceUtil.isInheritorOrSelf(it, declaring, true) } == true }

    /** [type], written in [home], as a [mine] has it: Base's `D` is an OrderDao in an OrderService. */
    private fun seen(type: PsiType?, home: PsiClass?, mine: PsiClass?): PsiType? =
        if (home == null || mine == null || mine == home || !mine.isInheritor(home, true)) type else TypeConversionUtil.getSuperClassSubstitutor(home, mine, PsiSubstitutor.EMPTY).substitute(type)

    /** The class of [type] when nothing in the project is one, not even a lambda: a library makes it (a Spring Data repository). */
    private fun madeOutside(type: PsiType?, declaring: PsiClass?, tests: Boolean): PsiClass? =
        classType(type, declaring)?.resolve()?.takeIf { it !is PsiTypeParameter && !canBeALambda(it) && possible(it, tests)?.none(::canBeCreated) == true }

    /** The class type of [type] that has [declaring]'s methods: `? extends Master` is a Master, `A & B` the one of the two that has them. */
    fun classType(type: PsiType?, declaring: PsiClass?): PsiClassType? = when (type) {
        is PsiClassType -> type
        is PsiCapturedWildcardType -> classType(type.upperBound, declaring)
        is PsiWildcardType -> classType(type.extendsBound, declaring)
        is PsiIntersectionType -> type.conjuncts.mapNotNull { classType(it, declaring) }.firstOrNull { one -> declaring == null || one.resolve()?.let { InheritanceUtil.isInheritorOrSelf(it, declaring, true) } == true }
        else -> null
    }

    /**
     * What an object held as [cls] can be: the project's classes below it that can be created. A type without one gets its objects from
     * elsewhere (a Spring Data repository, a mapper, a test) and stands for them itself; so does an interface a lambda is written for.
     */
    private fun possible(cls: PsiClass, tests: Boolean): Set<PsiClass>? {
        if (cls is PsiTypeParameter || !ProjectCode.isSource(cls)) return null
        return CachedValuesManager.getCachedValue(cls) {
            CachedValueProvider.Result.create(ConcurrentHashMap<Boolean, Set<PsiClass>>(), PsiModificationTracker.MODIFICATION_COUNT)
        }.getOrPut(tests) {
            val types = listOf(cls) + ClassInheritorsSearch.search(cls, GlobalSearchScope.projectScope(cls.project), true).findAll().filter { ProjectCode.isSource(it) && (tests || !ProjectCode.isTest(it)) }
            val (created, open) = types.distinct().partition(::canBeCreated)
            LinkedHashSet<PsiClass>(created).apply { open.filterTo(this) { type -> created.none { it.isInheritor(type, true) } || canBeALambda(type) } }
        }
    }

    private fun canBeCreated(cls: PsiClass): Boolean = when {
        cls.isInterface -> false
        cls.isEnum -> cls.fields.any { it is PsiEnumConstant && it.initializingClass == null }
        else -> !cls.hasModifierProperty(PsiModifier.ABSTRACT)
    }

    /** Whether the project's code writes a lambda or a method reference as a [cls], which then has every `default` method as it is. */
    fun canBeALambda(cls: PsiClass): Boolean = LambdaUtil.isFunctionalClass(cls) && CachedValuesManager.getCachedValue(cls) {
        val found = FunctionalExpressionSearch.search(cls, GlobalSearchScope.projectScope(cls.project)).findAll().any { !ProjectCode.isTest(it) }
        CachedValueProvider.Result.create(found, PsiModificationTracker.MODIFICATION_COUNT)
    }

    /** The version of [called] that a [cls] runs: its own, or the nearest above it; a class's goes before an interface's (JLS 8.4.8). Null: it has none. */
    private fun version(cls: PsiClass, called: PsiMethod): PsiMethod? {
        if (!CallTargets.canBeOverridden(called)) return called
        return CachedValuesManager.getCachedValue(called) {
            CachedValueProvider.Result.create(ConcurrentHashMap<PsiClass, Optional<PsiMethod>>(), PsiModificationTracker.MODIFICATION_COUNT)
        }.getOrPut(cls) { Optional.ofNullable(findVersion(cls, called)?.let(::written)) }.orElse(null)
    }

    /** [method], or the project's own when a jar holds a copy of its class: IntelliJ may find the jar's above a class of the project. */
    private fun written(method: PsiMethod): PsiMethod {
        val name = method.containingClass?.takeIf { !ProjectCode.isSource(it) }?.qualifiedName ?: return method
        return JavaPsiFacade.getInstance(method.project).findClasses(name, GlobalSearchScope.projectScope(method.project)).filter(ProjectCode::isSource)
            .sortedBy { it.containingFile?.virtualFile?.path }.firstNotNullOfOrNull { it.findMethodBySignature(method, false) } ?: method
    }

    private fun findVersion(cls: PsiClass, called: PsiMethod): PsiMethod? {
        val declaring = called.containingClass ?: return null
        if (!InheritanceUtil.isInheritorOrSelf(cls, declaring, true)) return null
        fun signature(method: PsiMethod) = method.getSignature(method.containingClass?.let { TypeConversionUtil.getClassSubstitutor(it, cls, PsiSubstitutor.EMPTY) } ?: PsiSubstitutor.EMPTY)
        val wanted = signature(called)
        val same = cls.findMethodsByName(called.name, true).filter { method ->
            method == called || !method.hasModifierProperty(PsiModifier.STATIC) && !method.hasModifierProperty(PsiModifier.PRIVATE) &&
                method.parameterList.parametersCount == called.parameterList.parametersCount &&
                signature(method).let { MethodSignatureUtil.areSignaturesEqual(it, wanted) || MethodSignatureUtil.areSignaturesErasureEqual(it, wanted) }
        }
        return same.filter { one -> same.none { it != one && goesBefore(it.containingClass, one.containingClass) } }.sortedBy(CallTargets::isAbstract).firstOrNull()
    }

    private fun goesBefore(a: PsiClass?, b: PsiClass?): Boolean = when {
        a == null || b == null -> false
        a.isInheritor(b, true) -> true
        b.isInheritor(a, true) -> false
        else -> !a.isInterface && b.isInterface
    }
}
