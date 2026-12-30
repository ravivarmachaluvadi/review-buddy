package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiArrayType
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiPrimitiveType
import com.intellij.psi.PsiSubstitutor
import com.intellij.psi.PsiType
import com.intellij.psi.PsiTypeElement
import com.intellij.psi.PsiTypeParameter
import com.intellij.psi.PsiWildcardType
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.TypeConversionUtil

/**
 * What stands in the angle brackets of one object (phase 7o). `class Machine<V>` has a `List<Listener<V>>`: which listeners a machine calls, its
 * class doesn't say, but `Machine<Order> orders` does. [Receivers] takes that along the way, like the object's class:
 *
 * - going down, V is what the caller's code writes ([of]);
 * - going up from `OrderListener.changed`, the machine has to be one whose V is Order ([needed]), and a caller with a `Machine<Host>` can't be
 *   on the way ([agree]).
 *
 * Only what the code says for sure counts: of a `Machine<? extends Order>` that it is an order, nothing of `Machine<?>`, and nothing of a class
 * that main code uses without brackets, because that can be kept as anything. And only what changes which method runs is kept ([asked]), so
 * that a `Pair<A, B>` isn't another object for each pair of types. An object that can have one or the other has a list of them ([oneOf]); an
 * empty list says that nothing is known.
 */
internal object OwnBrackets {

    /**
     * What is in the brackets of each of [classes], when something held as one of these [types] is one: V is an Order for a Machine held as a `Mover<Order>`.
     * [made]: the types the code itself makes them as ([NewObjects]), because a `Task it = new Machine<Order>()` doesn't say it by its own type.
     */
    fun of(classes: Set<PsiClass>, types: List<PsiType?>, made: Map<PsiClass, List<PsiType?>> = emptyMap()): Map<PsiClass, List<PsiSubstitutor>> {
        fun says(type: PsiType?) = (type as? PsiClassType)?.hasParameters() == true
        val held = types.takeIf { it.all(::says) }.orEmpty()
        return classes.filter { (held.isNotEmpty() || made[it].orEmpty().any(::says)) && matter(it) }
            .associateWith { cls -> both(held.map { of(cls, it) }, made[cls].orEmpty().map { of(cls, it) }) }
    }

    /** What the type an object is [held] as and the one it is [made] as say together: a type that is known counts more than a limit. */
    private fun both(held: List<PsiSubstitutor>, made: List<PsiSubstitutor>): List<PsiSubstitutor> {
        fun both(one: PsiSubstitutor, own: PsiSubstitutor) = own.substitutionMap.entries.fold(one) { all, (parameter, type) ->
            val there = all.substitutionMap[parameter]
            if (there == null || there is PsiWildcardType && type !is PsiWildcardType) all.put(parameter, type) else all
        }
        return oneOf(if (held.isEmpty() || made.isEmpty()) held + made else held.flatMap { one -> made.map { own -> both(one, own) } })
    }

    private fun of(cls: PsiClass, type: PsiType?): PsiSubstitutor {
        val held = (type as? PsiClassType)?.resolveGenerics() ?: return PsiSubstitutor.EMPTY
        val top = held.element?.takeIf { InheritanceUtil.isInheritorOrSelf(cls, it, true) } ?: return PsiSubstitutor.EMPTY
        val own = TypeConversionUtil.getSuperClassSubstitutor(top, cls, PsiSubstitutor.EMPTY)
        return top.typeParameters.fold(PsiSubstitutor.EMPTY) { found, parameter ->
            said(held.substitutor.substitute(parameter))?.let { found.putAll(meant(own.substitute(parameter), it, cls)) } ?: found
        }
    }

    /**
     * What the type parameters of [cls] in [written] are when it is [there]: V is an Order when a `V`, a `V[]` or a `List<V>` is an `Order`, an `Order[]`
     * or a `List<Order>`; and it is an Order or wider when a `? extends V` is an `Order`, or a type above that.
     */
    private fun meant(written: PsiType?, there: PsiType, cls: PsiClass): PsiSubstitutor {
        val mine = written as? PsiWildcardType
        val its = there as? PsiWildcardType
        // Something below a `Page<V>` and a `Page<Order>` is a page of orders; of what is above both nothing is known, nor of a V and an Order it is below
        if (mine != null && its != null && mine.isExtends == its.isExtends) return if (mine.isExtends) inBrackets(mine.bound, its.bound, cls) else PsiSubstitutor.EMPTY
        return meant(if (mine == null) written else mine.bound, if (its == null) there else its.bound, cls, below = its?.isExtends ?: mine?.let { !it.isExtends })
    }

    /** The same for two types without a `?`, when [written] is [there] or, by [below], a type below or above it: a `List<V>` below a `Collection<Order>` is one of orders too. */
    private fun meant(written: PsiType?, there: PsiType?, cls: PsiClass, below: Boolean?): PsiSubstitutor {
        if (written == null || there == null || there is PsiPrimitiveType) return PsiSubstitutor.EMPTY
        parameterOf(written, cls)?.let {
            return PsiSubstitutor.EMPTY.put(it, if (below == null) there else if (below) PsiWildcardType.createExtends(cls.manager, there) else PsiWildcardType.createSuper(cls.manager, there))
        }
        // `(? extends V)[]`: the limit can be in the array too
        if (written is PsiArrayType && there is PsiArrayType) return if (below == null) meant(written.componentType, there.componentType, cls) else meant(written.componentType, there.componentType, cls, below)
        return if (below == null && classOf(written) != classOf(there)) PsiSubstitutor.EMPTY else inBrackets(written, there, cls)
    }

    /** The same for what stands in the brackets of two classes, seen as the one above: `class Sheet<A> extends Page<Host>` makes a `Sheet<Order>` below a `Page<V>` say that V is a Host. */
    private fun inBrackets(written: PsiType?, there: PsiType?, cls: PsiClass): PsiSubstitutor {
        val a = classOf(written) ?: return PsiSubstitutor.EMPTY
        val b = classOf(there) ?: return PsiSubstitutor.EMPTY
        val top = if (InheritanceUtil.isInheritorOrSelf(b, a, true)) a else if (InheritanceUtil.isInheritorOrSelf(a, b, true)) b else return PsiSubstitutor.EMPTY
        val mine = CallTargets.seenAs(top, written)
        val its = CallTargets.seenAs(top, there)
        return top.typeParameters.fold(PsiSubstitutor.EMPTY) { found, parameter ->
            its.substitute(parameter)?.takeIf { isKnown(it) || isLimit(it) }?.let { found.putAll(meant(mine.substitute(parameter), it, cls)) } ?: found
        }
    }

    /**
     * What [type] says for sure: the type it is, with a `?` for what isn't known in it (a `List<T>` is a `List<?>`); or a `? extends Order` it has to be, which
     * a method's own `M extends Order` is too. Null: nothing.
     */
    fun said(type: PsiType?): PsiType? = said(type, inside = false)

    /** [inside] another type a parameter's limit has to be known in full, so that an `N extends List<N>` comes to an end. */
    private fun said(type: PsiType?, inside: Boolean): PsiType? = when {
        isKnown(type) || isLimit(type) -> type
        // A `? super List<T>` is above some list; above a T that is an Order can be anything
        type is PsiWildcardType -> said(type.bound, inside)?.let { if (it is PsiWildcardType) it.takeIf { type.isExtends } else if (type.isExtends) PsiWildcardType.createExtends(type.manager, it) else PsiWildcardType.createSuper(type.manager, it) }
        type is PsiClassType -> when (val cls = type.resolve()) {
            null -> null
            is PsiTypeParameter -> cls.extendsListTypes.firstOrNull { if (inside) isKnown(it) else classOf(it) != null }?.let { PsiWildcardType.createExtends(cls.manager, said(it)!!) }
            else -> {
                val known = type.parameters.map { said(it, inside = true) ?: PsiWildcardType.createUnbounded(cls.manager) }
                JavaPsiFacade.getElementFactory(cls.project).createType(cls, *known.toTypedArray())
            }
        }
        else -> null
    }

    /**
     * [type] with what is known of an object's [brackets] put in. A V that is only known as `? extends Order` stays a V where the code turns
     * it round: a `Sink<? super V>` can be a sink of any order, not only one of all of them. So does a V by itself that is a `? super Order`.
     */
    fun put(type: PsiType?, brackets: PsiSubstitutor?): PsiType? {
        if (brackets == null || type == null) return type
        fun fits(parameter: PsiTypeParameter, there: PsiType?) = there !is PsiWildcardType || !turnsRound(type, parameter, there) && (there.isExtends || classTypeOf(type)?.resolve() != parameter)
        return brackets.substitutionMap.entries.fold(PsiSubstitutor.EMPTY) { found, (parameter, there) -> if (fits(parameter, there)) found.put(parameter, there) else found }.substitute(type)
    }

    private fun turnsRound(type: PsiType?, parameter: PsiTypeParameter, there: PsiWildcardType): Boolean = when (type) {
        is PsiWildcardType -> type.isExtends != there.isExtends && classTypeOf(type.bound)?.resolve() == parameter || turnsRound(type.bound, parameter, there)
        is PsiArrayType -> turnsRound(type.componentType, parameter, there)
        is PsiClassType -> type.parameters.any { turnsRound(it, parameter, there) }
        else -> false
    }

    private fun classTypeOf(type: PsiType?): PsiClassType? = type as? PsiClassType

    /** Whether only a limit is known of something in the [brackets] of a [cls]: the object says `? extends Order`, or no more than the class does, `T extends Item`. [put] can't always fill that in. */
    fun isLimited(cls: PsiClass, brackets: PsiSubstitutor?): Boolean =
        asked(cls).any { val there = brackets?.substitutionMap?.get(it); if (there == null) it.extendsListTypes.isNotEmpty() else there is PsiWildcardType }

    /** Whether what stands in the brackets of a [cls] changes which methods its code runs. */
    fun matter(cls: PsiClass): Boolean = asked(cls).isNotEmpty()

    /**
     * What has to be in the brackets of a [mine] so that something its code holds as [type] can be a [one] whose own brackets are [its].
     * [declaring]: the class whose method is called on it.
     */
    fun needed(type: PsiType?, declaring: PsiClass?, mine: PsiClass, one: PsiClass, its: PsiSubstitutor?): PsiSubstitutor {
        // `V it; it.run()`: V is what [one] is, or wider; and of a `V extends Handler<T>` that says what T is
        parameterOf(type, mine)?.let { own ->
            val wider = PsiWildcardType.createSuper(one.manager, JavaPsiFacade.getElementFactory(one.project).createType(one))
            return own.extendsListTypes.fold(PsiSubstitutor.EMPTY.put(own, wider)) { found, limit -> found.putAll(needed(limit, declaring, mine, one, its)) }
        }
        val held = Receivers.classType(type, declaring)?.resolveGenerics() ?: return PsiSubstitutor.EMPTY
        val top = held.element?.takeIf { it !is PsiTypeParameter && InheritanceUtil.isInheritorOrSelf(one, it, true) } ?: return PsiSubstitutor.EMPTY
        val own = TypeConversionUtil.getSuperClassSubstitutor(top, one, PsiSubstitutor.EMPTY)
        return top.typeParameters.fold(PsiSubstitutor.EMPTY) { found, parameter ->
            val type = own.substitute(parameter)
            said(parameterOf(type, one)?.let { its?.substitutionMap?.get(it) } ?: put(type, its))?.let { found.putAll(meant(held.substitutor.substitute(parameter), it, mine)) } ?: found
        }
    }

    /** Whether a class with these type parameters can have that in its [brackets]: a `T extends Item` is no host. */
    fun isPossible(brackets: PsiSubstitutor): Boolean =
        brackets.substitutionMap.all { (parameter, type) -> CallTargets.fits(type, JavaPsiFacade.getElementFactory(parameter.project).createType(parameter), exact = true) }

    /** Whether one object can have one of [a] and one of [b] in its brackets. What isn't known fits. */
    fun agree(a: List<PsiSubstitutor>?, b: List<PsiSubstitutor>?): Boolean = a.isNullOrEmpty() || b.isNullOrEmpty() || a.any { one -> b.any { agree(one, it) } }

    fun agree(a: PsiSubstitutor, b: PsiSubstitutor): Boolean =
        a.substitutionMap.all { (parameter, type) -> b.substitutionMap[parameter]?.let { CallTargets.fits(type, it, exact = true) } ?: true }

    /**
     * What is known of an object that has one of [brackets]: each of them, because a `Keeper` that is one of users or of orders is none of hosts. Of
     * very many only what they have in common, and nothing when one of them says nothing.
     */
    fun oneOf(brackets: List<PsiSubstitutor>): List<PsiSubstitutor> {
        val each = brackets.distinct()
        val same = each.reduceOrNull(::common) ?: return emptyList()
        return if (each.size <= MOST && each.none { it.substitutionMap.isEmpty() }) each else listOf(same).filter { it.substitutionMap.isNotEmpty() }
    }

    private const val MOST = 20

    private fun common(a: PsiSubstitutor, b: PsiSubstitutor): PsiSubstitutor =
        a.substitutionMap.entries.fold(PsiSubstitutor.EMPTY) { found, (parameter, type) -> if (b.substitutionMap[parameter] == type) found.put(parameter, type) else found }

    private fun classOf(type: PsiType?): PsiClass? = (type as? PsiClassType)?.resolve()?.takeIf { it !is PsiTypeParameter }

    private fun isLimit(type: PsiType?): Boolean = type is PsiWildcardType && isKnown(type.bound)

    /** The type parameter of [cls] that [type] is, when [asked] has it. */
    private fun parameterOf(type: PsiType?, cls: PsiClass): PsiTypeParameter? = ((type as? PsiClassType)?.resolve() as? PsiTypeParameter)?.takeIf { it in asked(cls) }

    /** Whether [type] says which type it is: no `?`, and no type parameter anywhere in it. */
    private fun isKnown(type: PsiType?): Boolean = when (type) {
        is PsiPrimitiveType -> true
        is PsiArrayType -> isKnown(type.componentType)
        is PsiClassType -> classOf(type) != null && type.parameters.all { if (it is PsiWildcardType) !it.isBounded || isKnown(it.bound) else isKnown(it) }
        else -> false
    }

    /**
     * The type parameters of [cls] that say which of several classes its code calls: the V of a `Listener<V>` it has, when the project has
     * listeners, and a `J extends Job` itself. None when main code leaves the brackets of [cls] out.
     */
    private fun asked(cls: PsiClass, around: Set<PsiClass> = emptySet()): Set<PsiTypeParameter> {
        if (cls.typeParameters.isEmpty() || !ProjectCode.isSource(cls) || cls in around) return emptySet()
        if (around.isNotEmpty()) return findAsked(cls, around)
        return CachedValuesManager.getCachedValue(cls) { CachedValueProvider.Result.create(findAsked(cls, around), PsiModificationTracker.MODIFICATION_COUNT) }
    }

    private fun findAsked(cls: PsiClass, around: Set<PsiClass>): Set<PsiTypeParameter> {
        if (CallTargets.isUsedRaw(cls)) return emptySet()
        val found = LinkedHashSet<PsiTypeParameter>()
        val askedIn = HashMap<PsiClass, Set<PsiTypeParameter>>()
        for (code in (listOf(cls) + InheritanceUtil.getSuperClasses(cls)).filter(ProjectCode::isSource)) {
            val seen = TypeConversionUtil.getSuperClassSubstitutor(code, cls, PsiSubstitutor.EMPTY)
            fun mine(type: PsiType?): Set<PsiTypeParameter> = parametersIn(seen.substitute(type)).filterTo(LinkedHashSet()) { it.owner == cls && it !in found }
            // The limits too: a `<L extends Listener<V>> void tell(L one)` can be all that names V
            val limits = PsiTreeUtil.findChildrenOfType(code, PsiTypeParameter::class.java).flatMap { it.extendsListTypes.toList() }
            for (written in PsiTreeUtil.findChildrenOfType(code, PsiTypeElement::class.java).map { it.type } + limits) {
                val held = (written as? PsiClassType)?.resolveGenerics() ?: continue
                val type = held.element ?: continue
                if (type is PsiTypeParameter) {
                    val own = mine(written).ifEmpty { continue }
                    if (type.extendsListTypes.any { bound -> bound.resolve()?.let(::hasSeveral) == true }) found += own
                    continue
                }
                // the brackets first: most say nothing about a parameter of [cls], and what [type] asks for takes long to find out
                val said = type.typeParameters.map { it to mine(held.substitutor.substitute(it)) }.filter { it.second.isNotEmpty() }
                if (said.isEmpty() || !ProjectCode.isSource(type)) continue
                val asks = askedIn.getOrPut(type) { if (hasSeveral(type)) type.typeParameters.toSet() else asked(type, around + cls) }
                said.filter { it.first in asks }.flatMapTo(found) { it.second }
            }
        }
        return found
    }

    /** The type parameters [type] names, also deeper in it: V in a `Map<String, List<V>>`. */
    private fun parametersIn(type: PsiType?): List<PsiTypeParameter> = when (type) {
        is PsiWildcardType -> parametersIn(type.bound)
        is PsiArrayType -> parametersIn(type.componentType)
        is PsiClassType -> listOfNotNull(type.resolve() as? PsiTypeParameter) + type.parameters.flatMap(::parametersIn)
        else -> emptyList()
    }

    /** Whether something held as a [cls] can be another class of the project too. */
    private fun hasSeveral(cls: PsiClass): Boolean = Receivers.possible(cls, tests = true)?.any { it != cls } == true
}
