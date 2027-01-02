package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiArrayType
import com.intellij.psi.PsiCapturedWildcardType
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassObjectAccessExpression
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiLiteralExpression
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiNewExpression
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiType
import com.intellij.psi.PsiTypeParameter
import com.intellij.psi.PsiVariable
import com.intellij.psi.PsiWildcardType
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.search.PsiShortNamesCache
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiUtil
import com.intellij.psi.util.TypeConversionUtil
import com.intellij.util.CommonProcessors

/**
 * Finds the calls by reflection that name a method in quotes: `type.getMethod("verify", String.class)` (phase 8c). No step of a flow comes
 * from that, as mostly nothing says which class is meant; but a method that looks unused may be in use, and deleting it breaks no build.
 *
 * Inside a read action, in smart mode. Searches the index.
 */
internal object NamedMethods {

    /** Where [method] is named, "OrderService.java:14", at most [SHOWN]. Without the class only while few methods have this name. */
    fun places(method: PsiMethod): List<String> {
        val project = method.project
        val cls = method.containingClass ?: return emptyList()
        if (method.isConstructor) return emptyList()
        val alone by lazy { others(project, method.name, 0).size <= FEW }
        return named(project, method.name).filter { found ->
            found.fits(method.parameterList.parameters.map { it.type }) && if (found.cls == null) alone else found.means(cls)
        }.map { it.place }.distinct().take(SHOWN)
    }

    /**
     * The same for a method that is gone: [classFqn] had it, with so many [parameters]. A name that another method answers to says nothing: one
     * of the class meant, or, where that isn't known, any in the project.
     */
    fun placesOfDeleted(project: Project, classFqn: String, name: String, parameters: Int): List<String> {
        val cls = JavaPsiFacade.getInstance(project).findClass(classFqn, GlobalSearchScope.projectScope(project))
        return named(project, name).filter { found ->
            (found.types == null || found.types.size == parameters) && if (found.cls == null) others(project, name, parameters).isEmpty()
            else found.cls.findMethodsByName(name, true).none { it.parameterList.parametersCount == parameters } && (found.cls.qualifiedName == classFqn || cls != null && found.means(cls))
        }.map { it.place }.distinct().take(SHOWN)
    }

    /** Methods of the project called [name], with so many [parameters] (0: any number), one more than [FEW] at most. */
    private fun others(project: Project, name: String, parameters: Int): List<PsiMethod> {
        val found = CommonProcessors.CollectProcessor<PsiMethod>()
        val few = object : CommonProcessors.CollectProcessor<PsiMethod>() {
            override fun process(method: PsiMethod): Boolean {
                if (parameters == 0 || method.parameterList.parametersCount == parameters) found.process(method)
                return found.results.size <= FEW
            }
        }
        PsiShortNamesCache.getInstance(project).processMethodsWithName(name, GlobalSearchScope.projectScope(project), few)
        return found.results.toList()
    }

    /**
     * One call that names a method.
     *
     * @param cls the class it looks in; null when the code doesn't tell
     * @param exact that very class (`Orders.class`), not maybe one below it
     * @param types the types it asks for, when they are written there
     */
    private class Named(val place: String, val cls: PsiClass?, val exact: Boolean, val types: List<PsiType>?) {

        fun fits(parameters: List<PsiType>): Boolean = types == null ||
            types.size == parameters.size && types.indices.all { TypeConversionUtil.erasure(parameters[it])?.canonicalText == types[it].canonicalText }

        /** Whether a method written in [owner] can be found: `getMethod` finds those of the parents too. */
        fun means(owner: PsiClass): Boolean = InheritanceUtil.isInheritorOrSelf(cls, owner, true) || !exact && cls != null && InheritanceUtil.isInheritorOrSelf(owner, cls, true)
    }

    private fun named(project: Project, name: String): List<Named> = all(project)[name].orEmpty()

    /** Every such call of the main code by the name it asks for, found once and kept until the code changes: a large branch asks for hundreds of names. */
    private fun all(project: Project): Map<String, List<Named>> = CachedValuesManager.getManager(project).getCachedValue(project) {
        val files = LinkedHashSet<PsiJavaFile>()
        for (word in LOOKING_UP) PsiSearchHelper.getInstance(project).processAllFilesWithWord(word, Searches.java(GlobalSearchScope.projectScope(project)), { file -> if (file is PsiJavaFile) files += file; true }, true)
        val found = files.filter { WITH_VALUES.containsMatchIn(it.viewProvider.contents) && !ProjectCode.isTest(it) }.sortedBy { it.viewProvider.virtualFile.path }.flatMap(::inFile)
        CachedValueProvider.Result.create(found.groupBy({ it.first }, { it.second }), PsiModificationTracker.MODIFICATION_COUNT)
    }

    /** Kept for each file too: when somebody types, the search starts anew, and goes on from what is there. */
    private fun inFile(file: PsiJavaFile): List<Pair<String, Named>> = CachedValuesManager.getCachedValue(file) {
        ProgressManager.checkCanceled()
        val calls = PsiTreeUtil.findChildrenOfType(file, PsiMethodCallExpression::class.java).filter { it.methodExpression.referenceName in LOOKING_UP }
        CachedValueProvider.Result.create(
            calls.sortedBy { it.textOffset }.flatMap { call -> call.argumentList.expressions.indices.mapNotNull { at -> nameAt(call, at)?.let { name -> named(call, at)?.let { name to it } } } },
            PsiModificationTracker.MODIFICATION_COUNT,
        )
    }

    /** The text at [at] in [call]'s brackets: as it stands, by a constant, or by a variable that starts with it. */
    private fun nameAt(call: PsiMethodCallExpression, at: Int): String? {
        val given = PsiUtil.skipParenthesizedExprDown(call.argumentList.expressions[at]) ?: return null
        if (given is PsiLiteralExpression) return given.value as? String
        val variable = (given as? PsiReferenceExpression)?.resolve() as? PsiVariable ?: return null
        return variable.computeConstantValue() as? String ?: (PsiUtil.skipParenthesizedExprDown(variable.initializer) as? PsiLiteralExpression)?.value as? String
    }

    private fun named(call: PsiMethodCallExpression, at: Int): Named? {
        val arguments = call.argumentList
        val lookup = call.methodExpression.referenceName
        // `type.getMethod("x")`; or a helper's `invokeMethod(orders, "x")`, which has the class or the object before the name
        val on = if (at == 0) call.methodExpression.qualifierExpression else arguments.expressions[at - 1]
        val (cls, exact) = meant(on, isObject = at > 0) ?: return null
        val line = Lines.at(call.containingFile, arguments.expressions[at].textOffset) ?: return null
        val types = oneByOne(arguments.expressions.drop(at + 1)).map { (PsiUtil.skipParenthesizedExprDown(it) as? PsiClassObjectAccessExpression)?.operand?.type }
        // `invokeMethod` gets values after the name, and a type that isn't written there is not known
        val asked = types.filterNotNull().takeIf { it.size == types.size && (lookup in BY_TYPES || it.isNotEmpty()) }
        return Named("${call.containingFile.name}:${line + 1}", cls, exact, asked)
    }

    /** What follows the name, also when it is written as the array that Java makes of it: `new Class[] { String.class }`, `new Class[0]`. */
    private fun oneByOne(after: List<PsiExpression>): List<PsiExpression?> {
        val array = PsiUtil.skipParenthesizedExprDown(after.singleOrNull()) as? PsiNewExpression ?: return after
        if (PsiUtil.resolveClassInType((array.type as? PsiArrayType)?.componentType)?.qualifiedName != "java.lang.Class") return after
        val isEmpty = (array.arrayDimensions.singleOrNull() as? PsiLiteralExpression)?.value == 0
        return array.arrayInitializer?.initializers?.toList() ?: if (isEmpty) emptyList() else after
    }

    /** The class [on] stands for: `X.class`, a `Class<X>`, or, when it can be an object, that one's own. Null: one that isn't here. */
    private fun meant(on: PsiExpression?, isObject: Boolean): Pair<PsiClass?, Boolean>? {
        val bare = PsiUtil.skipParenthesizedExprDown(on)
        if (bare is PsiClassObjectAccessExpression) return PsiUtil.resolveClassInType(bare.operand.type)?.let { it to true }
        val type = bare?.type as? PsiClassType ?: return null to false
        val cls = type.resolve()
        val told = when {
            cls?.qualifiedName == "java.lang.Class" -> PsiUtil.resolveClassInType(upper(type.parameters.singleOrNull()))
            isObject -> cls
            else -> null
        }
        return told?.takeIf { it !is PsiTypeParameter && it.qualifiedName != "java.lang.Object" } to false
    }

    private fun upper(type: PsiType?): PsiType? = when (type) {
        is PsiCapturedWildcardType -> upper(type.wildcard)
        is PsiWildcardType -> type.bound.takeIf { type.isExtends }
        else -> type
    }

    const val SHOWN = 3

    /** With more methods of one name in the project, a call that doesn't tell its class says nothing about one of them. */
    private const val FEW = 5

    /** Methods of `Class`, of Spring's, Apache's and Hutool's helpers, and of the project's own, that look a method up by its name and types. */
    private val BY_TYPES = setOf("getMethod", "getDeclaredMethod", "findMethod", "findDeclaredMethod", "getMethodIfAvailable", "getAccessibleMethod")
    private val LOOKING_UP = BY_TYPES + setOf("getMatchingMethod", "getMatchingAccessibleMethod", "getMethodByName", "invokeMethod", "invokeExactMethod", "invokeStaticMethod", "findVirtual", "findStatic")

    /** With something in the brackets: the `getMethod()` of an aspect's join point looks up nothing. */
    private val WITH_VALUES = Regex("\\b(?:${LOOKING_UP.joinToString("|")})\\s*\\(\\s*[^)\\s]")
}
