package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiCapturedWildcardType
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassObjectAccessExpression
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiExpressionList
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiLiteralExpression
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiParenthesizedExpression
import com.intellij.psi.PsiType
import com.intellij.psi.PsiTypeParameter
import com.intellij.psi.PsiVariable
import com.intellij.psi.PsiWildcardType
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.LocalSearchScope
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.search.PsiShortNamesCache
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.InheritanceUtil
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

    private fun named(project: Project, name: String): List<Named> {
        val files = LinkedHashSet<VirtualFile>()
        PsiSearchHelper.getInstance(project).processAllFilesWithWordInLiterals(name, GlobalSearchScope.projectScope(project)) { file -> file.virtualFile?.let(files::add); files.size <= MOST_FILES }
        if (files.size > MOST_FILES) return emptyList()
        return files.sortedBy { it.path }.mapNotNull { PsiManager.getInstance(project).findFile(it) as? PsiJavaFile }
            .filter { file -> LOOKING_UP.any { StringUtil.contains(file.viewProvider.contents, it) } && !ProjectCode.isTest(file) }
            .flatMap { file -> PsiTreeUtil.findChildrenOfType(file, PsiLiteralExpression::class.java).filter { it.value == name }.flatMap(::uses).mapNotNull(::named) }
    }

    /** [text] where it is used: as it stands, or by the constant it is the value of, in the same file. */
    private fun uses(text: PsiLiteralExpression): List<PsiExpression> {
        val constant = text.parent as? PsiVariable ?: return listOf(text)
        return ReferencesSearch.search(constant, LocalSearchScope(text.containingFile)).findAll().map { it.element }.filterIsInstance<PsiExpression>().sortedBy { it.textOffset }
    }

    private fun named(text: PsiExpression): Named? {
        val arguments = generateSequence<PsiElement>(text.parent) { it.parent }.first { it !is PsiParenthesizedExpression } as? PsiExpressionList ?: return null
        val call = arguments.parent as? PsiMethodCallExpression ?: return null
        val lookup = call.methodExpression.referenceName
        if (lookup !in LOOKING_UP) return null
        val at = arguments.expressions.indexOfFirst { PsiTreeUtil.isAncestor(it, text, false) }
        // `type.getMethod("x")`; or a helper's `invokeMethod(orders, "x")`, which has the class or the object before the name
        val on = if (at == 0) call.methodExpression.qualifierExpression else arguments.expressions[at - 1]
        val (cls, exact) = meant(on, isObject = at > 0) ?: return null
        val line = Lines.at(call.containingFile, text.textOffset) ?: return null
        val after = arguments.expressions.drop(at + 1)
        val types = after.map { (PsiUtil.skipParenthesizedExprDown(it) as? PsiClassObjectAccessExpression)?.operand?.type }
        // `invokeMethod` gets values after the name, and a type that isn't written there is not known
        val asked = types.filterNotNull().takeIf { it.size == types.size && (lookup in BY_TYPES || it.isNotEmpty()) }
        return Named("${call.containingFile.name}:${line + 1}", cls, exact, asked)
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
    private const val MOST_FILES = 50

    /** Methods of `Class`, of Spring's, Apache's and Hutool's helpers, and of the project's own, that look a method up by its name and types. */
    private val BY_TYPES = setOf("getMethod", "getDeclaredMethod", "findMethod", "findDeclaredMethod", "getMethodIfAvailable", "getAccessibleMethod")
    private val LOOKING_UP = BY_TYPES + setOf("getMatchingMethod", "getMatchingAccessibleMethod", "getMethodByName", "invokeMethod", "invokeExactMethod", "invokeStaticMethod", "findVirtual", "findStatic")
}
