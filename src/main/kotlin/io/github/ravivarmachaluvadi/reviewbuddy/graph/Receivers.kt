package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.lang.java.JavaLanguage
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.LambdaUtil
import com.intellij.psi.PsiAnonymousClass
import com.intellij.psi.PsiArrayType
import com.intellij.psi.PsiCapturedWildcardType
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiDisjunctionType
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiEnumConstant
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiIntersectionType
import com.intellij.psi.PsiJavaCodeReferenceElement
import com.intellij.psi.PsiMember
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
import com.intellij.psi.PsiTypeCastExpression
import com.intellij.psi.PsiTypeParameter
import com.intellij.psi.PsiVariable
import com.intellij.psi.PsiWildcardType
import com.intellij.psi.search.GlobalSearchScope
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
 * - the types in angle brackets belong to the object: in an `OrderService extends Base<Order, OrderDao>`, Base's `D dao` is an OrderDao, and the
 *   `List<Listener<V>>` of a `Machine<Order>` has only listeners to orders (phase 7o);
 * - an inner class's object belongs to the one it was made in: what its code calls there runs on that one, up and down (phase 7o).
 *
 * What isn't known leaves every class in, and the call says "one of these runs": so it is when the type in angle brackets is one that
 * nothing in the project is (`BaseService<Order, OrderRepository>`), whose object may hand over to any class of the parent's type. Call inside a read action, in smart mode.
 */
internal object Receivers {

    /**
     * The classes an object can be, when that is fewer than its method's class allows. Never empty. [brackets]: what is known of the types in the
     * object's own brackets, by class: V is an Order in a `Machine<Order>`, or one of several types (phase 7o). [around]: for an inner class, the object it was made in.
     */
    class Self(val classes: Set<PsiClass>, val brackets: Map<PsiClass, List<PsiSubstitutor>> = emptyMap(), val around: Self? = null) {
        val names: Set<String> = classes.map(::nameOf).toSortedSet()
        val id: String = classes.map { nameOf(it) + brackets[it].orEmpty().map(::written).sorted().joinToString("") }.toSortedSet().joinToString("|") + around?.let { "\n${it.id}" }.orEmpty()
        val isValid: Boolean get() = classes.all(PsiClass::isValid) && brackets.values.flatten().all(PsiSubstitutor::isValid) && around?.isValid != false

        private fun written(types: PsiSubstitutor) = types.substitutionMap.entries.map { (parameter, type) -> "${parameter.name}=${type.canonicalText}" }.sorted().joinToString(",", "<", ">")
    }

    /** A class by its name, or by its place when it has none. */
    fun nameOf(cls: PsiClass): String = cls.qualifiedName ?: "${cls.containingFile?.virtualFile?.path}@${cls.textOffset}"

    /** The classes that are created and run [method] as it is written: its own, and those below it that have no version of their own (phase 7o). */
    fun running(method: PsiMethod): List<PsiClass> =
        method.containingClass?.let { possible(it, tests = false) }.orEmpty().filter { canBeCreated(it) && version(it, method) == method }

    /**
     * Whether two objects (null = any) can be one: they have a class in common, whatever is in their brackets. A method that runs again on
     * another object isn't going round (phase 7m).
     */
    fun canBeSame(a: Self?, b: Self?): Boolean = a == null || b == null || a.classes.any(b.classes::contains)

    /** The classes of one object that is an [a] and a [b] (null = any); [canBeSame] asks for no more. */
    fun both(a: Self?, b: Self?): Self? = if (a == null || b == null) a ?: b else a.classes.filterTo(LinkedHashSet(), b.classes::contains).ifEmpty { null }?.let { Self(it) } ?: b

    /** [canBeSame] by their [Self.id] ("" = any). */
    private fun canBeSame(a: String, b: String): Boolean {
        fun classes(id: String) = id.substringBefore('\n').split('|').mapTo(HashSet()) { it.substringBefore('<') }
        return a.isEmpty() || b.isEmpty() || a == b || classes(a).any(classes(b)::contains)
    }

    /** Whether the method [key] on the object [on] goes round to one of [above]: methods being run, each with its object. */
    fun goesRound(above: List<Pair<String, String>>, key: String, on: String): Boolean = above.any { it.first == key && canBeSame(it.second, on) }

    /**
     * What a call is made on. [classes]: what that can be, null when it isn't the project's. [virtual]: the object's class decides which
     * version runs. [known]: which object it is, and not only of which type. [outside]: the types among them whose class a library makes while
     * the application runs. [cast]: the code says what it is with a cast, so its types in angle brackets may be wider than what it was made
     * with. [brackets] and [around]: as in [Self]. [names]: the class around the call whose type parameters [type] names, so that this one's
     * object says what it is. [outer]: the call is on the object around, one of this class. [made]: the class it creates there and then.
     * [only]: the classes of the objects it can be, when the code itself makes them, each with the types it is made as ([NewObjects]).
     * [every]: what is held as `A & B` is each of these.
     */
    private class Receiver(
        val own: Boolean, val virtual: Boolean, classes: Set<PsiClass>?, val type: PsiType? = null, val known: Boolean = false, val outside: Set<PsiClass> = emptySet(), val cast: Boolean = false,
        val brackets: Map<PsiClass, List<PsiSubstitutor>> = emptyMap(), val around: Self? = null, val names: PsiClass? = null, val outer: PsiClass? = null, val made: PsiClass? = null, val only: Map<PsiClass, List<PsiType?>>? = null, val every: List<PsiClass> = emptyList(),
    ) {
        /** With the parts of those that are repositories ([RepositoryParts]). */
        val classes: Set<PsiClass>? = if (virtual) classes?.let(RepositoryParts::with) else classes
    }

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
        val on = receiver(call, called, home, self ?: anyOf(call, home, tests), tests, below = true)
        val classes = on.classes ?: return usual.map { it to null }
        if (!on.virtual) return usual.map { it to narrow(classes, it.containingClass, tests, on.brackets, on.around) }
        val byVersion = classes.groupBy { version(it, called) }
        val known = on.known || on.names != null
        val versions = if (!known) usual else byVersion.keys.filterNotNull().filter { ProjectCode.isSource(it) }
            .let { found -> (found.filterNot(CallTargets::isAbstract) + on.outside.filterNot { RepositoryParts.replaces(it, called) }.mapNotNull { version(it, called) }).distinct().ifEmpty { found } }
            .let { sorted(it, called) }
        if (known && versions.isEmpty()) return if (null in byVersion) usual.map { it to null } else listOf(called to null) // nothing the project has fits
        return versions.map { version -> version to byVersion[version]?.let { narrow(it.toSet(), version.containingClass, tests, on.brackets, on.around) } }
    }

    /** What a call of a library's method runs on a type of the project: the project's own [versions] of it, each with its object, and whether the [library]'s can run too. */
    class OfLibrary(val versions: List<Pair<PsiMethod, Self?>>, val library: Boolean)

    /**
     * `users.save(user)` with `interface UserService extends IService<User>`: the library declares `save`, and `UserServiceImpl` can have written
     * it anew (phase 7o). [call], [home] and [self] as in [below]. On an object that isn't known, each that can be there says what its brackets name.
     */
    fun belowLibrary(call: PsiElement, called: PsiMethod, home: PsiClass?, self: Self?, tests: Boolean): OfLibrary {
        if (!CallTargets.isFollowed(called)) return OfLibrary(emptyList(), true)
        val here = self ?: anyOf(call, home, tests)
        val any = receiver(call, called, home, here, tests)
        val byVersion = LinkedHashMap<PsiMethod?, LinkedHashSet<PsiClass>>()
        val each = any.names?.let { cls ->
            val mine = objectOf(cls, home, here, tests)
            (mine?.classes ?: running(call, cls, tests))?.map { one -> receiver(call, called, home, inside(home, cls, Self(setOf(one), mine?.brackets.orEmpty().filterKeys(one::equals), mine?.around), tests, here), tests) }
        }
        for (on in each ?: listOf(any)) {
            if (!on.virtual || on.classes == null) byVersion.getOrPut(null) { LinkedHashSet() }
            else on.classes.filterNot { RepositoryParts.replaces(it, called) }.forEach { byVersion.getOrPut(version(it, called)) { LinkedHashSet() } += it }
        }
        val own = sorted(byVersion.keys.filterNotNull().filter { ProjectCode.isSource(it) && (!CallTargets.isAbstract(it) || CallTargets.isReadByALibrary(it)) }, called)
        val on = receiver(call, called, home, here, tests, below = true)
        return OfLibrary(own.map { it to narrow(byVersion.getValue(it), it.containingClass, tests, on.brackets, on.around) }, own.isEmpty() || byVersion.keys.any { it !in own })
    }

    private fun sorted(versions: List<PsiMethod>, called: PsiMethod): List<PsiMethod> =
        versions.sortedWith(compareBy({ it != called }, { CallTargets.node(it).display }, { CallTargets.node(it).key }, { CallTargets.node(it).filePath.orEmpty() }))

    /**
     * Whether [call], in code of the class [home], can run [version] on an object that is one of [self]; and what the caller's object can
     * be then. [target] is the class of the code that is run: [version]'s, or the one an initializer is in (then [version] is null).
     */
    fun above(call: PsiElement?, version: PsiMethod?, target: PsiClass?, self: Self?, home: PsiClass?, tests: Boolean): Above {
        if (target == null || home == null || version?.hasModifierProperty(PsiModifier.STATIC) == true) return ANY
        val called = resolved(call) ?: version
        val on = onAny(call, called, home, tests)
        // The usual rule has looked at a single call already
        if (self == null && !on.own && on.outer == null && on.names == null) return ANY
        val here = running(call, on.outer ?: on.names ?: home, tests)
        val all = self?.classes ?: possible(target, tests)?.plus(here.orEmpty().filter { InheritanceUtil.isInheritorOrSelf(it, target, true) }) ?: return ANY
        fun runs(cls: PsiClass) = !on.virtual || version == null || called == null || CallTargets.isAbstract(version) && !CallTargets.isReadByALibrary(version) || isOne(version(cls, called), version)
        if (on.own) {
            val next = all.filterTo(LinkedHashSet()) { InheritanceUtil.isInheritorOrSelf(it, home, true) && runs(it) && (here == null || it in here) }
            if (next.isNotEmpty()) return Above(true, narrow(next, home, tests, self?.brackets.orEmpty(), self?.around))
            // A repository's own method calls one of its hand-written part: another object
            return if (on.classes?.any { it in all && !InheritanceUtil.isInheritorOrSelf(it, home, true) && runs(it) } == true) ANY else NONE
        }
        if (on.outer != null) {
            val fitting = all.filter { InheritanceUtil.isInheritorOrSelf(it, on.outer, true) && runs(it) }
            val next = if (here == null) fitting.toSet() else fitting.filterTo(LinkedHashSet(), here::contains)
            val it = narrow(next, on.outer, tests, self?.brackets.orEmpty(), self?.around)
            if (next.isNotEmpty()) return if (on.outer in outwards(home)) Above(true, inside(home, on.outer, it, tests)) else maker(call, on.outer, it, home, tests)
            if (fitting.isNotEmpty()) return NONE
        }
        if (on.names == null) return if (on.classes?.any { it in all && runs(it) && OwnBrackets.agree(self?.brackets?.get(it), on.brackets[it]) } == false) NONE
            // What it is made in can be further out than the class around it: it may extend an inner class of that one
            else outwards(on.made?.let(::outer)).firstNotNullOfOrNull { around -> further(self, around)?.let { maker(call, around, it, home, tests) } } ?: ANY
        val brackets = HashMap<PsiClass, List<PsiSubstitutor>>()
        val next = (here ?: return ANY).filterTo(LinkedHashSet()) { mine ->
            val held = allAtOnce(classesOf(on.type, called?.containingClass, on.names, mine, tests, on.cast)?.let { AskedTypes.before(call).of(on.only?.keys ?: RepositoryParts.with(it)) }, on.every)
                // What it names isn't the project's: a call of the library's method on it isn't followed, as in [belowLibrary]
                ?: return@filterTo called == null || ProjectCode.isSource(called)
            val seen = seen(on.type, on.names, mine)
            // An OrderService says itself which machine its `Machine<T>` is
            fun agrees(cls: PsiClass) = OwnBrackets.agree(self?.brackets?.get(cls), OwnBrackets.of(setOf(cls), if (on.cast) emptyList() else listOf(seen), on.only.orEmpty())[cls])
            val ones = held.filter { it in all && runs(it) && agrees(it) }
            if (on.cast || !OwnBrackets.matter(mine)) return@filterTo ones.isNotEmpty()
            val needed = ones.flatMap { one -> each(self?.brackets?.get(one)).map { OwnBrackets.needed(seen, called?.containingClass, mine, one, it) } }.filter(OwnBrackets::isPossible)
            brackets[mine] = OwnBrackets.oneOf(needed)
            needed.isNotEmpty()
        }
        return if (next.isEmpty()) NONE else Above(true, inside(home, on.names, narrow(next, on.names, tests, brackets), tests))
    }

    /** The object that code of [home] runs on when it makes one of an inner class of [cls], and [on] is the one around that. */
    private fun maker(call: PsiElement?, cls: PsiClass, on: Self?, home: PsiClass, tests: Boolean): Above {
        if (on == null) return ANY
        val at = outwards(home).firstOrNull { InheritanceUtil.isInheritorOrSelf(it, cls, true) }
        // [cls] is written inside a method of [home]: that one's object is further out
            ?: return outer(cls)?.takeIf { PsiTreeUtil.isAncestor(home, cls, true) }?.let { maker(call, it, further(on, it), home, tests) } ?: ANY
        val here = running(call, at, tests)
        val classes = on.classes.filterTo(LinkedHashSet()) { InheritanceUtil.isInheritorOrSelf(it, at, true) && (here == null || it in here) }.ifEmpty { return NONE }
        return Above(true, inside(home, at, narrow(classes, at, tests, on.brackets, on.around), tests))
    }

    /** What the object can be on which [call], made in code of [home] on [self], runs [version] (or [target]'s initializers). */
    fun next(call: PsiElement?, version: PsiMethod?, target: PsiClass?, home: PsiClass?, self: Self?, tests: Boolean): Self? {
        if (target == null || version?.hasModifierProperty(PsiModifier.STATIC) == true) return null
        val called = resolved(call) ?: version
        val on = receiver(call, called, home, self ?: anyOf(call, home, tests), tests, below = true)
        val classes = on.classes?.filterTo(LinkedHashSet()) {
            InheritanceUtil.isInheritorOrSelf(it, target, true) && (!on.virtual || version == null || called == null || isOne(version(it, called), version))
        }
        return if (classes.isNullOrEmpty()) null else narrow(classes, target, tests, on.brackets, on.around)
    }

    /** What two calls of the same method leave possible. */
    fun either(a: Self?, b: Self?, target: PsiClass?, tests: Boolean): Self? =
        if (a == null || b == null) null else if (a.id == b.id) a else narrow(a.classes + b.classes, target, tests, (a.classes + b.classes).associateWith { cls ->
            OwnBrackets.oneOf(listOf(a, b).filter { cls in it.classes }.flatMap { one -> each(one.brackets[cls]).map { it ?: PsiSubstitutor.EMPTY } })
        }, either(a.around, b.around, null, tests))

    /** Each of the [brackets] an object can have, or that they aren't known. */
    private fun each(brackets: List<PsiSubstitutor>?): List<PsiSubstitutor?> = brackets.orEmpty().ifEmpty { listOf(null) }

    private fun narrow(classes: Set<PsiClass>, home: PsiClass?, tests: Boolean, brackets: Map<PsiClass, List<PsiSubstitutor>>, around: Self? = null): Self? {
        val known = brackets.filter { (cls, types) -> cls in classes && types.isNotEmpty() }
        return if (classes.isEmpty() || known.isEmpty() && around == null && home != null && classes == possible(home, tests)) null else Self(classes, known, around)
    }

    /** The class around [cls] whose object one of [cls] needs: none for a static class, and none for one that static code makes. */
    private fun outer(cls: PsiClass): PsiClass? {
        if (cls.hasModifierProperty(PsiModifier.STATIC)) return null
        val member = PsiTreeUtil.getParentOfType(cls, PsiMember::class.java)
        return member as? PsiClass ?: member?.containingClass?.takeIf { !member.hasModifierProperty(PsiModifier.STATIC) }
    }

    private fun outwards(home: PsiClass?): Sequence<PsiClass> = generateSequence(home, ::outer)

    /** What is known of the object of the class [cls] around [self]. */
    private fun further(self: Self?, cls: PsiClass): Self? =
        generateSequence(self?.around) { it.around }.firstOrNull { at -> at.classes.all { InheritanceUtil.isInheritorOrSelf(it, cls, true) } }

    /** What is known of the object of the class [cls]: one that the code is in, which belongs to [home] and runs on [self], or one that it makes on the way to a call. */
    private fun objectOf(cls: PsiClass, home: PsiClass?, self: Self?, tests: Boolean): Self? {
        var on = self
        for (at in outwards(home)) {
            if (at != home) on = further(on, at)
            if (at == cls) return on
        }
        return if (home == null || !PsiTreeUtil.isAncestor(home, cls, true)) null else aroundMade(cls, home, self, tests)?.let { Self(setOf(cls), around = it) }
    }

    /** The object around one of the class [made], which code of [home], running on [self], creates. In a child's code it is at least one of that child. */
    private fun aroundMade(made: PsiClass, home: PsiClass?, self: Self?, tests: Boolean): Self? {
        val cls = outer(made) ?: return null
        val at = outwards(home).firstOrNull { InheritanceUtil.isInheritorOrSelf(it, cls, true) } ?: cls
        return objectOf(at, home, self, tests) ?: possible(at, tests)?.let { narrow(it, cls, tests, emptyMap()) }
    }

    /** An object of [home] when the one of [cls], itself or around it, is [on]; what is between is as in [self]. */
    private fun inside(home: PsiClass?, cls: PsiClass, on: Self?, tests: Boolean, self: Self? = null): Self? {
        if (home == null || home == cls || on == null) return on
        val outer = outer(home) ?: return null
        return Self(self?.classes ?: possible(home, tests) ?: setOf(home), self?.brackets.orEmpty(), inside(outer, cls, on, tests, further(self, outer)))
    }

    /** The method [call] names, or the `close()` a resource ends with. */
    fun resolved(call: PsiElement?): PsiMethod? = when (call) {
        is PsiMethodCallExpression -> call.resolveMethod()
        is PsiReferenceExpression -> call.resolve() as? PsiMethod
        is PsiResourceListElement -> CallTargets.closer(call)
        else -> null
    }

    /**
     * [receiver] on any object of [home]. Going up, the same call is asked about again for every object that can run what it calls; with the hundreds
     * of commands of some projects that took a third of the time of all flows (phase 7o).
     */
    private fun onAny(call: PsiElement?, called: PsiMethod?, home: PsiClass, tests: Boolean): Receiver =
        if (call == null) receiver(null, called, home, null, tests)
        else CachedValuesManager.getCachedValue(call) {
            CachedValueProvider.Result.create(ConcurrentHashMap<List<Any?>, Receiver>(), PsiModificationTracker.MODIFICATION_COUNT)
        }.getOrPut(listOf(called, home, tests)) { receiver(call, called, home, null, tests) }

    /**
     * What [call] is made on, in code of [home] that runs on [self]. [below]: going down. When the caller's object isn't known then, it is one
     * of those that can be there, and each says what its brackets name: in an abstract `Base<T>` with an OrderBase and a UserBase, a
     * `Handler<T>` is no handler of hosts (phase 7o).
     */
    private fun receiver(call: PsiElement?, called: PsiMethod?, home: PsiClass?, self: Self?, tests: Boolean, below: Boolean = false): Receiver {
        fun own(virtual: Boolean) = Receiver(true, virtual, self?.classes ?: home?.let { possible(it, tests) }, known = self != null, brackets = self?.brackets.orEmpty(), around = self?.around)
        fun other(written: PsiType?, virtual: Boolean = true, cast: Boolean = false): Receiver {
            val declaring = called?.containingClass
            // `capture of ? extends Service<T>`: its bound names the T, and only in it another type can stand for that (phase 7o)
            val type = written as? PsiDisjunctionType ?: asWritten(classType(written, declaring) ?: written).let { limitOfAMethod(it, declaring) ?: it }
            val names = outwards(home).firstOrNull { dependsOn(type, it) }
            val mine = names?.let { cls -> objectOf(cls, home, self, tests) ?: if (below) running(call, cls, tests)?.let { Self(it) } else null }
            val seen = if (mine == null) listOf(type) else mine.classes.flatMap { one -> each(mine.brackets[one]).map { seen(type, names, one, it) } }
            val only = NewObjects.on(call)
            val every = allOf(written)
            val classes = allAtOnce((if (mine == null) classesOf(type, declaring, null, null, tests, cast) else ofEach(type, declaring, names, mine, tests, cast))?.let { AskedTypes.before(call).of(only?.keys ?: it) }, every)
            val outside = if (virtual && mine != null) seen.flatMapTo(LinkedHashSet()) { madeOutside(it, declaring, tests) } else emptySet()
            return Receiver(false, virtual, classes, type, outside = outside, cast = cast, brackets = OwnBrackets.of(classes.orEmpty(), if (cast) emptyList() else seen, only.orEmpty()), names = names, only = only, every = every)
        }
        fun exactly(cls: PsiClass?, type: PsiType? = null, on: PsiExpression? = null) = Receiver(
            false, false, cls?.takeIf { ProjectCode.isSource(it) }?.let(::setOf), known = true, brackets = OwnBrackets.of(setOfNotNull(cls), listOf(asWritten(type))),
            around = if (cls == null || on != null) null else aroundMade(cls, home, self, tests), made = cls.takeIf { on == null },
        )
        when (call) {
            // Nobody writes it: a constructor runs its class's initializers, a child's its parent's
            null, is PsiMethod, is PsiClass -> return own(virtual = false)
            is PsiResourceListElement -> return other(call.type)
            is PsiEnumConstant -> return exactly(call.initializingClass ?: call.containingClass)
            is PsiNewExpression -> return exactly(call.anonymousClass ?: call.classReference?.resolve() as? PsiClass, call.type, call.qualifier)
        }
        // The search for a constructor's callers gives the class name in `Order::new`, not the whole of it
        (call?.parent as? PsiMethodReferenceExpression)?.takeIf { it.isConstructor && it.qualifier == call }?.let { return exactly((call as? PsiJavaCodeReferenceElement)?.resolve() as? PsiClass) }
        val name = (call as? PsiMethodCallExpression)?.methodExpression ?: call as? PsiReferenceExpression
        if (name == null) {
            val created = call.parent as? PsiNewExpression ?: call.parent.parent as? PsiNewExpression
            return exactly((call.parent as? PsiAnonymousClass) ?: (call as? PsiJavaCodeReferenceElement)?.resolve() as? PsiClass, created?.type, created?.qualifier)
        }
        if (name is PsiMethodReferenceExpression && name.isConstructor) return exactly((name.qualifier as? PsiJavaCodeReferenceElement)?.resolve() as? PsiClass)
        if (called?.isConstructor == true || called == null && name.referenceName in setOf("this", "super")) return own(virtual = false) // this(…), super(…)
        val virtual = called == null || CallTargets.canBeOverridden(called)
        val qualifier = PsiUtil.skipParenthesizedExprDown(name.qualifierExpression)
        fun around() = PsiTreeUtil.getParentOfType(call, PsiClass::class.java)
        fun on(cls: PsiClass?, virtual: Boolean): Receiver {
            if (cls == null || cls == home) return own(virtual)
            val it = objectOf(cls, home, self, tests)
            return Receiver(false, virtual, it?.classes ?: running(call, cls, tests), known = it != null, brackets = it?.brackets.orEmpty(), around = it?.around, outer = cls)
        }
        return when {
            qualifier is PsiSuperExpression -> on((qualifier.qualifier?.resolve() as? PsiClass)?.takeIf { PsiTreeUtil.isAncestor(it, call, true) } ?: around(), false)
            qualifier is PsiThisExpression -> on(qualifier.qualifier?.resolve() as? PsiClass ?: around(), virtual)
            qualifier == null && name !is PsiMethodReferenceExpression -> {
                val declaring = called?.containingClass
                on(CallTargets.around(call) { declaring == null || InheritanceUtil.isInheritorOrSelf(it, declaring, true) }, virtual)
            }
            qualifier is PsiNewExpression -> exactly(qualifier.anonymousClass ?: qualifier.classReference?.resolve() as? PsiClass, qualifier.type, qualifier.qualifier)
                .let { Receiver(false, virtual, it.classes, known = true, brackets = it.brackets, around = it.around, made = it.made) }
            else -> {
                val what = (qualifier as? PsiReferenceExpression)?.resolve()
                when {
                    what is PsiEnumConstant -> Receiver(false, virtual, exactly(what.initializingClass ?: what.containingClass).classes, known = true)
                    what is PsiClass -> Receiver(false, virtual, possible(what, tests))
                    else -> other(qualifier?.type ?: (name as? PsiMethodReferenceExpression)?.qualifierType?.type, virtual, isCast(qualifier))
                }
            }
        }
    }

    /**
     * What `this` of the class [home] can be where [call] stands (phase 7p). `go()` doesn't run on an object of a child that has a `go()` of
     * its own, unless some code of it hands over with `super.go()`. When every child has its own, no code of the project runs this one: then
     * it is read as a [home] would run it, whose class nobody has written yet.
     */
    private fun running(call: PsiElement?, home: PsiClass, tests: Boolean): Set<PsiClass>? {
        val all = possible(home, tests) ?: return null
        val method = methodsAround(call).firstOrNull { it.containingClass == home }
        if (method == null || !CallTargets.canBeOverridden(method)) return all
        return CachedValuesManager.getCachedValue(method) {
            CachedValueProvider.Result.create(ConcurrentHashMap<Boolean, Set<PsiClass>>(), PsiModificationTracker.MODIFICATION_COUNT)
        }.getOrPut(tests) { all.filterTo(LinkedHashSet()) { runsCode(it, method) }.ifEmpty { setOf(home) } }
    }

    private fun runsCode(cls: PsiClass, method: PsiMethod): Boolean {
        if (!CallTargets.canBeOverridden(method) || version(cls, method).let { it == null || isOne(it, method) }) return true
        val home = method.containingClass ?: return true
        return (listOf(cls) + InheritanceUtil.getSuperClasses(cls)).filter { it.isInheritor(home, true) }.any { child -> handsOver(cls, child, home, method) }
    }

    /** Whether code of [child] that runs on a [cls] calls the [method] of its parent [home] with `super`. */
    private fun handsOver(cls: PsiClass, child: PsiClass, home: PsiClass, method: PsiMethod): Boolean {
        val text = child.containingFile?.viewProvider?.contents
        if (child.language != JavaLanguage.INSTANCE) return text?.contains("super") == true // Kotlin's code isn't read, so it counts
        val bySuper = Regex("\\bsuper\\b[^;{}]*\\b${Regex.escape(method.name)}\\b") // looked for before the code is parsed: a child seldom does
        // Lombok's `@EqualsAndHashCode(callSuper = true)` writes such a call too, but not into the file
        val unwritten = child.superClass?.let { version(it, method) } == method &&
            child.findMethodsByName(method.name, false).any { !it.isPhysical && it.body?.text?.let(bySuper::containsMatchIn) == true && runsCode(cls, it) }
        return unwritten || text?.let(bySuper::containsMatchIn) == true && PsiTreeUtil.findChildrenOfType(child, PsiReferenceExpression::class.java).any { name ->
            name.referenceName == method.name && PsiUtil.skipParenthesizedExprDown(name.qualifierExpression) is PsiSuperExpression && name.resolve().let { it == null || isOne(it as? PsiMethod, method) } &&
                PsiTreeUtil.getParentOfType(name, PsiMethod::class.java).let { it == null || it.containingClass?.isInheritor(home, true) != true || runsCode(cls, it) }
        }
    }

    private fun methodsAround(call: PsiElement?) = generateSequence(PsiTreeUtil.getParentOfType(call, PsiMethod::class.java)) { PsiTreeUtil.getParentOfType(it, PsiMethod::class.java) }

    /** What [running] leaves, when that is fewer than every object of the class [home]. */
    private fun anyOf(call: PsiElement?, home: PsiClass?, tests: Boolean): Self? = home?.let { cls -> running(call, cls, tests)?.takeIf { it != possible(cls, tests) } }?.let(::Self)

    /** Whether [call] can run [version] on some object its own code runs on (phase 7p). Null: that alone doesn't decide it. */
    fun canRunHere(call: PsiElement, version: PsiMethod): Boolean? {
        val tests = ProjectCode.isTest(version) || ProjectCode.isTest(call)
        for (home in methodsAround(call).mapNotNull { it.containingClass }) {
            val self = anyOf(call, home, tests) ?: continue
            if (!above(call, version, version.containingClass, null, home, tests).possible) return false
            if (receiver(call, resolved(call), home, self, tests).own) return true
        }
        return null
    }

    /** Whether [on] is what the code casts: here, where the variable gets its value, or in the project's method that returns it. */
    fun isCast(on: PsiExpression?): Boolean {
        val from = PsiUtil.skipParenthesizedExprDown(((on as? PsiReferenceExpression)?.resolve() as? PsiVariable)?.initializer ?: on)
        val returned = (from as? PsiMethodCallExpression)?.resolveMethod()?.takeIf(ProjectCode::isSource)?.let(PsiUtil::findReturnStatements).orEmpty().map { it.returnValue }
        return from is PsiTypeCastExpression || returned.any { PsiUtil.skipParenthesizedExprDown(it) is PsiTypeCastExpression }
    }

    /**
     * [type] as the code writes it. Where a field `Sink<? super T>` is used, it has a type of its own, a `Sink<capture of ? super T>`, and IntelliJ
     * puts nothing in for the T of that one: what a child or an object says of T was lost there (phase 7o).
     */
    private fun asWritten(type: PsiType?): PsiType? = when (type) {
        is PsiCapturedWildcardType -> asWritten(type.wildcard)
        is PsiWildcardType -> when (val bound = asWritten(type.bound)) {
            type.bound -> type
            is PsiWildcardType -> if (bound.isExtends == type.isExtends) bound else PsiWildcardType.createUnbounded(type.manager)
            else -> if (type.isExtends) PsiWildcardType.createExtends(type.manager, bound!!) else PsiWildcardType.createSuper(type.manager, bound!!)
        }
        is PsiArrayType -> asWritten(type.componentType)!!.createArrayType()
        is PsiClassType -> type.resolveGenerics().let { held ->
            val there = held.substitutor.substitutionMap
            val written = there.mapValues { asWritten(it.value) }
            if (held.element == null || written == there) type
            else JavaPsiFacade.getElementFactory(held.element!!.project).createType(held.element!!, written.entries.fold(PsiSubstitutor.EMPTY) { found, (parameter, one) -> found.put(parameter, one) })
        }
        else -> type
    }

    /** Whether [type] names a type parameter of [home]: what it is, the object's own class says. */
    private fun dependsOn(type: PsiType?, home: PsiClass?): Boolean =
        type != null && home != null && home.typeParameters.isNotEmpty() && PsiTypesUtil.mentionsTypeParameters(type, home.typeParameters.toSet())

    private fun ofEach(type: PsiType?, declaring: PsiClass?, home: PsiClass, self: Self, tests: Boolean, cast: Boolean): Set<PsiClass>? {
        val found = LinkedHashSet<PsiClass>()
        for (cls in self.classes) for (brackets in each(self.brackets[cls])) {
            val ones = classesOf(type, declaring, home, cls, tests, cast, brackets) ?: return null
            val seen = seen(type, home, cls)
            fun canHold(one: PsiClass) = OwnBrackets.needed(seen, declaring, cls, one, null).let { OwnBrackets.isPossible(it) && (brackets == null || OwnBrackets.agree(brackets, it)) }
            found += if (cast || !OwnBrackets.isLimited(cls, brackets)) ones else ones.filter(::canHold)
        }
        return found
    }

    /**
     * What something of [type] can be; written in [home] and read as a [mine], one of its children, sees it. Then the child says which type
     * it is, and Java lets it hold no other (a panel of `Serializable` no builder of users), unless the code has a [cast]. Null: not a class
     * of the project. Empty: the project has nothing that fits.
     */
    private fun classesOf(type: PsiType?, declaring: PsiClass?, home: PsiClass?, mine: PsiClass?, tests: Boolean, cast: Boolean = false, brackets: PsiSubstitutor? = null): Set<PsiClass>? {
        if (type is PsiDisjunctionType) return caught(type).flatMapTo(LinkedHashSet()) { possible(it, tests) ?: return null }
        val seen = seen(type, home, mine, brackets)
        // A library can hand over to a class of the project, but not to another type it makes the objects of: a UserRepository is no OrderRepository
        if (seen != type) madeOutside(seen, declaring, tests).takeIf { it.isNotEmpty() }?.let { outside ->
            return outside + bound(type, declaring)?.let { classesOf(seen(it, home, mine, brackets), declaring, null, null, tests) }.orEmpty().filterNot { isMadeOutside(it, tests) }
        }
        val heldType = classType(seen, declaring) ?: return null
        val held = heldType.resolveGenerics()
        val cls = held.element ?: return null
        // What the object says of the V in a `J extends Listener<V>` counts too
        if (cls is PsiTypeParameter) return allAtOnce(bound(seen, declaring)?.let { classesOf(it, declaring, cls.owner as? PsiClass, mine, tests, cast, brackets) }, allOf(seen))
        val all = possible(cls, tests) ?: return null
        // The same type is asked about again and again: of a `Command<T>` with hundreds of versions that took minutes (phase 7m)
        val exact = seen != type && !cast
        val rule = if (exact) "exact" else if (cast) "cast" else ""
        return CachedValuesManager.getCachedValue(cls) {
            CachedValueProvider.Result.create(ConcurrentHashMap<Triple<PsiType, Boolean, String>, Set<PsiClass>>(), PsiModificationTracker.MODIFICATION_COUNT)
        }.getOrPut(Triple(heldType, tests, rule)) { all.filterTo(LinkedHashSet()) { CallTargets.typesFit(cls, held.substitutor, it, exact, cast) } }.takeIf { exact || it.isNotEmpty() }
    }

    /** Those of [classes] that are each of [all] at once. Null when none is: then the object comes from elsewhere (phase 7p). */
    private fun allAtOnce(classes: Set<PsiClass>?, all: List<PsiClass>): Set<PsiClass>? =
        if (classes.isNullOrEmpty() || all.size < 2) classes else classes.filterTo(LinkedHashSet()) { CallTargets.isAll(it, all) }.ifEmpty { null }

    /** For a type parameter, what it has to be at least: the one of its bounds that has [declaring]'s methods. */
    private fun bound(type: PsiType?, declaring: PsiClass?): PsiClassType? = (classType(type, declaring)?.resolve() as? PsiTypeParameter)?.extendsListTypes
        ?.firstOrNull { bound -> declaring == null || bound.resolve()?.let { InheritanceUtil.isInheritorOrSelf(it, declaring, true) } == true }

    /** The `Listener<V>` that something of a method's own type `<L extends Listener<V>>` is: only that names what the object's class can fill in. */
    private fun limitOfAMethod(type: PsiType?, declaring: PsiClass?): PsiType? = bound(type, declaring)?.takeIf { ((type as? PsiClassType)?.resolve() as? PsiTypeParameter)?.owner is PsiMethod }

    /** [type], written in [home], as a [mine] with these [brackets] has it: Base's `D` is an OrderDao in an OrderService. */
    private fun seen(type: PsiType?, home: PsiClass?, mine: PsiClass?, brackets: PsiSubstitutor? = null): PsiType? = when {
        home == null || mine == null -> type
        mine == home -> OwnBrackets.put(type, brackets)
        !mine.isInheritor(home, true) -> type
        else -> OwnBrackets.put(TypeConversionUtil.getSuperClassSubstitutor(home, mine, PsiSubstitutor.EMPTY).substitute(type), brackets)
    }

    /** The class of [type], and those below it, when nothing in the project is one, not even a lambda: a library makes it (a Spring Data repository). Empty for every other type. */
    private fun madeOutside(type: PsiType?, declaring: PsiClass?, tests: Boolean): Set<PsiClass> =
        classType(type, declaring)?.resolve()?.takeIf { it !is PsiTypeParameter && isMadeOutside(it, tests) }?.let { possible(it, tests) }.orEmpty()

    /** Whether the project neither has a class that is a [cls] nor writes a lambda for it. */
    fun isMadeOutside(cls: PsiClass, tests: Boolean = false): Boolean = !canBeALambda(cls) && possible(cls, tests)?.none(::canBeCreated) == true

    /**
     * The class type of [type] that has [declaring]'s methods: `? extends Master` is a Master, `A & B` the one of the two that has them,
     * and `catch (A | B e)` is what the two have in common.
     */
    fun classType(type: PsiType?, declaring: PsiClass?): PsiClassType? = when (type) {
        is PsiClassType -> type
        is PsiDisjunctionType -> classType(type.leastUpperBound, declaring)
        is PsiCapturedWildcardType -> classType(type.upperBound, declaring)
        is PsiWildcardType -> classType(type.extendsBound, declaring)
        is PsiIntersectionType -> type.conjuncts.mapNotNull { classType(it, declaring) }.firstOrNull { one -> declaring == null || one.resolve()?.let { InheritanceUtil.isInheritorOrSelf(it, declaring, true) } == true }
        else -> null
    }

    /** Every class something of [type] is at once: `A & B` is both, and so is a `T extends A & B` (phase 7p). */
    fun allOf(type: PsiType?): List<PsiClass> = when (type) {
        is PsiClassType -> type.resolve().let { cls -> if (cls is PsiTypeParameter) cls.extendsListTypes.flatMap(::allOf) else listOfNotNull(cls) }
        is PsiCapturedWildcardType -> allOf(type.upperBound)
        is PsiWildcardType -> allOf(type.extendsBound)
        is PsiIntersectionType -> type.conjuncts.flatMap(::allOf)
        else -> emptyList()
    }

    /** What a [type] of several exceptions, `catch (A | B e)`, can only be: one of these; none for every other type (phase 7o). */
    fun caught(type: PsiType?): List<PsiClass> = (type as? PsiDisjunctionType)?.disjunctions.orEmpty().mapNotNull { (it as? PsiClassType)?.resolve() }

    /**
     * What an object held as [cls] can be: the project's classes below it that can be created. A type without one gets its objects from
     * elsewhere (a Spring Data repository, a mapper, a test) and stands for them itself; so does an interface a lambda is written for.
     */
    fun possible(cls: PsiClass, tests: Boolean): Set<PsiClass>? {
        if (cls is PsiTypeParameter || !ProjectCode.isSource(cls)) return null
        return CachedValuesManager.getCachedValue(cls) {
            CachedValueProvider.Result.create(ConcurrentHashMap<Boolean, Set<PsiClass>>(), PsiModificationTracker.MODIFICATION_COUNT)
        }.getOrPut(tests) {
            val types = listOf(cls) + CallTargets.inheritorsOf(cls).filter { ProjectCode.isSource(it) && (tests || !ProjectCode.isTest(it)) }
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
        val found = Searches.lambdas(cls).any { !ProjectCode.isTest(it) }
        CachedValueProvider.Result.create(found, PsiModificationTracker.MODIFICATION_COUNT)
    }

    /** The version of [called] that a [cls] runs: its own, or the nearest above it; a class's goes before an interface's (JLS 8.4.8). Null: it has none. */
    fun version(cls: PsiClass, called: PsiMethod): PsiMethod? {
        if (!CallTargets.canBeOverridden(called)) return called.takeIf { InheritanceUtil.isInheritorOrSelf(cls, it.containingClass, true) }
        return CachedValuesManager.getCachedValue(called) {
            CachedValueProvider.Result.create(ConcurrentHashMap<PsiClass, Optional<PsiMethod>>(), PsiModificationTracker.MODIFICATION_COUNT)
        }.getOrPut(cls) { Optional.ofNullable(findVersion(cls, called)?.let(::written)) }.orElse(null)
    }

    /**
     * Whether [a] and [b] are the same method. Two modules can both have its class (hawkbit: one for EclipseLink, one for Hibernate), and IntelliJ takes
     * either of them for the parent of a child: what calls the child's `save()` calls it in both.
     */
    fun isOne(a: PsiMethod?, b: PsiMethod?): Boolean = a == b || a != null && b != null && a.manager.areElementsEquivalent(a, b)

    /** [home], the class of a caller, or the one of its name that [call] stands in: a caller that two modules have ([isOne]) is found as one, with the calls of both. */
    fun homeOf(call: PsiElement?, home: PsiClass?): PsiClass? {
        val name = home?.qualifiedName ?: return home
        return generateSequence(PsiTreeUtil.getParentOfType(call, PsiClass::class.java, false)) { PsiTreeUtil.getParentOfType(it, PsiClass::class.java) }.firstOrNull { it.qualifiedName == name } ?: home
    }

    /** [method], or the project's own when a jar holds a copy of its class: IntelliJ may find the jar's above a class of the project. */
    private fun written(method: PsiMethod): PsiMethod {
        val name = method.containingClass?.takeIf { !ProjectCode.isSource(it) }?.qualifiedName ?: return method
        return JavaPsiFacade.getInstance(method.project).findClasses(name, GlobalSearchScope.projectScope(method.project)).filter(ProjectCode::isSource)
            .sortedBy { it.containingFile?.virtualFile?.path }.firstNotNullOfOrNull { it.findMethodBySignature(method, false) } ?: method
    }

    private fun findVersion(cls: PsiClass, called: PsiMethod): PsiMethod? {
        val declaring = called.containingClass ?: return null
        // The hand-written part of a repository may know nothing of the interface the call names: the repository has both, and hands public methods over
        val both = if (InheritanceUtil.isInheritorOrSelf(cls, declaring, true)) cls else RepositoryParts.repository(cls, called) ?: return null
        val same = same(cls, called, both).filter { both == cls || it.hasModifierProperty(PsiModifier.PUBLIC) }
        return same.filter { one -> same.none { it != one && goesBefore(it.containingClass, one.containingClass) } }.sortedBy(CallTargets::isAbstract).firstOrNull()
            // Its parent, as IntelliJ sees it, is the other copy of the class, from another module ([isOne]) or an older one in a jar, and that one hasn't the method
            ?: called.takeIf { both == cls }
    }

    /** The methods of [cls] that are [called], as [seenFrom] has it (which is a [cls], or hands calls over to it), by their name and parameters. */
    fun same(cls: PsiClass, called: PsiMethod, seenFrom: PsiClass): List<PsiMethod> {
        fun signature(method: PsiMethod, seenFrom: PsiClass) = method.getSignature(method.containingClass?.let { TypeConversionUtil.getClassSubstitutor(it, seenFrom, PsiSubstitutor.EMPTY) } ?: PsiSubstitutor.EMPTY)
        val wanted = signature(called, seenFrom)
        // One without a modifier is replaced only from its own package (JLS 8.4.8.1, phase 7p)
        val packages = called.hasModifierProperty(PsiModifier.PACKAGE_LOCAL)
        return cls.findMethodsByName(called.name, true).filter { method ->
            method == called || (!packages || MethodSignatureUtil.isSuperMethod(called, method)) && !method.hasModifierProperty(PsiModifier.STATIC) && !method.hasModifierProperty(PsiModifier.PRIVATE) &&
                method.parameterList.parametersCount == called.parameterList.parametersCount &&
                signature(method, cls).let { MethodSignatureUtil.areSignaturesEqual(it, wanted) || MethodSignatureUtil.areSignaturesErasureEqual(it, wanted) }
        }
    }

    private fun goesBefore(a: PsiClass?, b: PsiClass?): Boolean = when {
        a == null || b == null -> false
        a.isInheritor(b, true) -> true
        b.isInheritor(a, true) -> false
        else -> !a.isInterface && b.isInterface
    }
}
