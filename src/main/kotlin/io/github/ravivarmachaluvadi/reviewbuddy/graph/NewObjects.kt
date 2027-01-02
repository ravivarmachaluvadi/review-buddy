package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.PsiAssignmentExpression
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassObjectAccessExpression
import com.intellij.psi.PsiConditionalExpression
import com.intellij.psi.PsiDiamondType
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiEnumConstant
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiField
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiFunctionalExpression
import com.intellij.psi.PsiLiteralExpression
import com.intellij.psi.PsiLocalVariable
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiNewExpression
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiResourceExpression
import com.intellij.psi.PsiType
import com.intellij.psi.PsiTypeCastExpression
import com.intellij.psi.PsiVariable
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiUtil
import java.util.Optional

/**
 * An object the code makes itself, whatever type holds it (phase 7o): after `Resource it = new DhcpResource()`, `it.configure()` configures no other resource.
 * Only what the code shows for sure counts: a variable that gets nothing but new objects, and what a method nobody can replace always returns
 * (`static Tool saw() { return new Saw(); }`). One value from elsewhere, and nothing is known; and a field can be set by others: by any class
 * when it is neither private nor final, by a library that reads its annotation, by the methods Lombok writes. In a test, Mockito's spies are known as well (phase 8h).
 */
internal object NewObjects {

    /**
     * The classes of the objects [call], a method's or the `close()` of `try (…)`, can be made on, when the code makes them itself; an interface stands for a lambda.
     * Each with the types it is made as, `Machine<Order>`, null where the code doesn't write one (`new Machine<>()`, a lambda). Null: not known.
     */
    fun on(call: PsiElement?): Map<PsiClass, List<PsiType?>>? {
        if (call == null) return null
        return CachedValuesManager.getCachedValue(call) {
            val found = LinkedHashMap<PsiClass, List<PsiType?>>()
            val known = when (call) {
                is PsiLocalVariable -> addFrom(call, found, HashSet())
                is PsiMethodCallExpression -> addNamed(call.methodExpression.qualifierExpression, found)
                is PsiReferenceExpression -> addNamed(call.qualifierExpression, found)
                is PsiResourceExpression -> add(call.expression, found, HashSet())
                else -> false
            }
            CachedValueProvider.Result.create(Optional.ofNullable(found.takeIf { known && it.isNotEmpty() }), PsiModificationTracker.MODIFICATION_COUNT)
        }.orElse(null)
    }

    /** [add] for what stands before the dot: there an enum's constant names its object too, `Op.ADD.run()` (phase 7p). A variable that got one can get another from a library. */
    private fun addNamed(value: PsiExpression?, found: MutableMap<PsiClass, List<PsiType?>>): Boolean =
        ((PsiUtil.skipParenthesizedExprDown(value) as? PsiReferenceExpression)?.resolve() as? PsiEnumConstant)?.let { addClass(it.initializingClass ?: it.containingClass, null, found) }
            ?: add(value, found, HashSet())

    /** Adds to [found] what [value] can be, nothing for `null`. False: it comes from elsewhere. */
    private fun add(value: PsiExpression?, found: MutableMap<PsiClass, List<PsiType?>>, seen: MutableSet<PsiElement>): Boolean = when (val it = PsiUtil.skipParenthesizedExprDown(value)) {
        is PsiNewExpression -> addClass(it.anonymousClass ?: it.classReference?.resolve() as? PsiClass, it.type.takeUnless { _ -> PsiDiamondType.hasDiamond(it) }, found)
        is PsiFunctionalExpression -> addClass(PsiUtil.resolveClassInType(it.functionalInterfaceType), null, found)
        is PsiConditionalExpression -> add(it.thenExpression, found, seen) && add(it.elseExpression, found, seen)
        is PsiTypeCastExpression -> add(it.operand, found, seen)
        is PsiLiteralExpression -> it.textMatches("null")
        is PsiMethodCallExpression -> if (isSpy(it)) addSpied(it.argumentList.expressions.singleOrNull(), found, seen) else it.resolveMethod()?.let { method -> !CallTargets.canBeOverridden(method) && addFrom(method, found, seen) } == true
        is PsiReferenceExpression -> (it.resolve() as? PsiVariable)?.let { variable -> isSetHereOnly(variable) && addFrom(variable, found, seen) } == true
        else -> false
    }

    /** Mockito's `spy(new Shop())`, which runs that object's code. */
    private fun isSpy(call: PsiMethodCallExpression): Boolean =
        call.methodExpression.referenceName == "spy" && ProjectCode.isTest(call) && call.resolveMethod()?.let(ProjectCode::isSource) != true

    /** `spy(Shop.class)` makes the Shop itself. */
    private fun addSpied(value: PsiExpression?, found: MutableMap<PsiClass, List<PsiType?>>, seen: MutableSet<PsiElement>): Boolean =
        if (value is PsiClassObjectAccessExpression) addClass(PsiUtil.resolveClassInType(value.operand.type), null, found) else add(value, found, seen)

    /** Not a library's: a jar can hold a copy of the project's own class, and the versions are those of the project. */
    private fun addClass(cls: PsiClass?, type: PsiType?, found: MutableMap<PsiClass, List<PsiType?>>): Boolean =
        cls?.takeIf(ProjectCode::isSource)?.let { found.merge(it, listOf(type), { a, b -> a + b }) } != null

    /** The same for every value the code gives a variable, or lets a method return. What it gets from itself adds nothing. */
    private fun addFrom(to: PsiElement, found: MutableMap<PsiClass, List<PsiType?>>, seen: MutableSet<PsiElement>): Boolean {
        if (!seen.add(to)) return true
        val written = if (to is PsiVariable) writes(to.containingFile)[to.name].orEmpty().filter { it.isReferenceTo(to) }.map { (it.parent as? PsiAssignmentExpression)?.rExpression } else emptyList()
        val values = if (to is PsiMethod) PsiUtil.findReturnStatements(to).map { it.returnValue } else listOfNotNull((to as PsiVariable).initializer) + written
        // Mockito makes the object an `@InjectMocks` or `@Spy` field doesn't set itself, of the field's own class
        val isMade = to is PsiField && !to.hasInitializer() && to.annotations.isNotEmpty() && addClass(PsiUtil.resolveClassInType(to.type), to.type, found)
        return (isMade || values.isNotEmpty()) && values.all { add(it, found, seen) }
    }

    private fun isSetHereOnly(variable: PsiVariable): Boolean = when (variable) {
        is PsiLocalVariable -> true
        is PsiField -> ProjectCode.isSource(variable) && variable.annotations.all { it.nameReferenceElement?.referenceName in BY_MOCKITO && ProjectCode.isTest(variable) } && when {
            variable.hasModifierProperty(PsiModifier.FINAL) -> variable.hasInitializer() || !hasOneOf(variable, SETS_FINAL)
            else -> variable.hasModifierProperty(PsiModifier.PRIVATE) && !hasOneOf(variable, SETS_PRIVATE)
        }
        else -> false
    }

    private fun hasOneOf(field: PsiField, names: Set<String>): Boolean = field.containingClass?.annotations.orEmpty().any { it.nameReferenceElement?.referenceName in names }

    /** Where [file] gives a variable a value after its declaration, by the variable's name. */
    fun writes(file: PsiFile): Map<String?, List<PsiReferenceExpression>> = CachedValuesManager.getCachedValue(file) {
        val found = PsiTreeUtil.findChildrenOfType(file, PsiReferenceExpression::class.java).filter(PsiUtil::isAccessedForWriting).groupBy { it.referenceName }
        CachedValueProvider.Result.create(found, PsiModificationTracker.MODIFICATION_COUNT)
    }

    /** What Mockito makes an object for, of exactly the field's class. Spring's `@MockitoSpyBean` stands for a bean, which can be a child's. */
    private val BY_MOCKITO = setOf("Spy", "InjectMocks")

    /** What makes Lombok write code that sets a private field, and a constructor beside a written one, which sets a final field without a value. */
    private val SETS_PRIVATE = setOf("Data", "Setter", "Builder", "SuperBuilder", "AllArgsConstructor")
    private val SETS_FINAL = setOf("AllArgsConstructor", "RequiredArgsConstructor", "SuperBuilder")
}
