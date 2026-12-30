package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiAnonymousClass
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFunctionalExpression
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiReference
import com.intellij.psi.search.DelegatingGlobalSearchScope
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.LocalSearchScope
import com.intellij.psi.search.searches.ClassInheritorsSearch
import com.intellij.psi.search.searches.FunctionalExpressionSearch
import com.intellij.psi.search.searches.MethodReferencesSearch
import com.intellij.psi.search.searches.OverridingMethodsSearch
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.MethodSignatureUtil
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiUtil
import java.util.concurrent.ConcurrentHashMap

/**
 * IntelliJ's searches, with what they leave out (phase 7p). What is neither public nor private they look for in the folders of its package
 * only. Java doesn't ask where a file lies: hertzbeat's `LogService.java` says `package …mcp.server.service` in the folder
 * `…/mcp/log/server/service`, and the search for the uses of its `buildQuery` didn't even look into that file. So the files of the package
 * that lie elsewhere are looked at here too. Nearly always there is none, and then these are IntelliJ's answers as they are.
 * Call inside a read action, in smart mode.
 */
internal object Searches {

    /** Where the Java code of the project uses [method]. */
    fun uses(method: PsiMethod, scope: GlobalSearchScope): Collection<PsiReference> = MethodReferencesSearch.search(method, java(scope), true).findAll() + usesElsewhere(method, scope)

    /** Where the Java code of the project uses [cls]. */
    fun uses(cls: PsiClass, scope: GlobalSearchScope): Collection<PsiReference> = ReferencesSearch.search(cls, java(scope)).findAll() + usesElsewhere(cls, scope)

    /**
     * The Java files of [scope]. IntelliJ goes through every file that has the word, and only calls and types in Java count here. In a project
     * that keeps its test data beside the code, `read` or `status` stands in hundreds of megabytes of XML and JSON: hapi-fhir's "How work gets
     * here" took up to 105 seconds for one method, and nearly all of it went there.
     */
    fun java(scope: GlobalSearchScope): GlobalSearchScope = JavaFiles(scope)

    /**
     * By the end of the name, before [files] is asked. IntelliJ's own scope for a file type asks [files] first and then tries patterns on the
     * name, and with millions of questions that took a twentieth of the time on flowable.
     */
    private class JavaFiles(files: GlobalSearchScope) : DelegatingGlobalSearchScope(files) {
        override fun contains(file: VirtualFile): Boolean = file.nameSequence.endsWith(".java", ignoreCase = true) && super.contains(file)
    }

    private fun usesElsewhere(member: PsiMember, scope: GlobalSearchScope): List<PsiReference> {
        val files = elsewhere(member).filter { it.virtualFile in scope }
        return if (files.isEmpty()) emptyList() else ReferencesSearch.search(member, LocalSearchScope(files.toTypedArray<PsiElement>()), true).findAll().toList()
    }

    /** The constructors, and the classes without one, that lie elsewhere and run [constructor] by the `super()` nobody writes. */
    fun impliedElsewhere(constructor: PsiMethod): List<PsiMember> {
        val cls = constructor.containingClass ?: return emptyList()
        return (elsewhere(cls) + elsewhere(constructor)).distinct().flatMap { PsiTreeUtil.findChildrenOfType(it, PsiClass::class.java) }
            .filter { it !is PsiAnonymousClass && it.isInheritor(cls, false) && CallTargets.parentsConstructor(it) == constructor }
            .flatMap { child -> if (child.constructors.isEmpty()) listOf(child) else child.constructors.filter { CallTargets.constructorCall(it) == null } }
    }

    /** The classes below [cls], or only its [direct] children. */
    fun children(cls: PsiClass, scope: GlobalSearchScope, direct: Boolean = false): Collection<PsiClass> {
        val found = LinkedHashSet(ClassInheritorsSearch.search(cls, scope, !direct).findAll())
        val open = ArrayDeque(listOf(cls) + if (direct) emptyList() else found)
        while (open.isNotEmpty()) {
            val parent = open.removeFirst()
            for (file in elsewhere(parent)) for (child in PsiTreeUtil.findChildrenOfType(file, PsiClass::class.java)) {
                if (file.virtualFile !in scope || !child.isInheritor(parent, false) || !found.add(child) || direct) continue
                open += child
                ClassInheritorsSearch.search(child, scope, true).findAll().filterTo(open, found::add)
            }
        }
        return found
    }

    /** The methods that replace [method], in every class below its own. */
    fun versions(method: PsiMethod): Collection<PsiMethod> {
        val scope = GlobalSearchScope.projectScope(method.project)
        val found = LinkedHashSet(OverridingMethodsSearch.search(method, scope, true).findAll())
        val cls = method.containingClass ?: return found
        val children = CallTargets.inheritorsOf(cls)
        if (elsewhere(cls).isEmpty() && children.none { elsewhere(it).isNotEmpty() }) return found
        return children.flatMapTo(found) { child -> child.findMethodsByName(method.name, false).filter { MethodSignatureUtil.isSuperMethod(method, it) } }
    }

    /** The lambdas and method references written as a [cls]. */
    fun lambdas(cls: PsiClass): Collection<PsiFunctionalExpression> = FunctionalExpressionSearch.search(cls, GlobalSearchScope.projectScope(cls.project)).findAll() +
        elsewhere(cls).flatMap { file -> PsiTreeUtil.findChildrenOfType(file, PsiFunctionalExpression::class.java).filter { PsiUtil.resolveClassInType(it.functionalInterfaceType) == cls } }

    /** The files of [member]'s package that IntelliJ doesn't search for it. */
    private fun elsewhere(member: PsiMember): List<PsiJavaFile> {
        val limited = if (member is PsiMethod) member.isOfItsPackage() else generateSequence(member) { it.containingClass }.any { it.isOfItsPackage() }
        val file = member.containingFile as? PsiJavaFile
        if (!limited || file == null) return emptyList()
        val moved = moved(member.project, file.packageName).ifEmpty { return emptyList() }
        val searched = member.useScope as? GlobalSearchScope ?: return emptyList()
        return moved.filter { it.virtualFile !in searched }
    }

    private fun PsiMember.isOfItsPackage(): Boolean = hasModifierProperty(PsiModifier.PACKAGE_LOCAL)

    /** The Java files that say they are of the package [name] and lie in none of its folders. By the index of words, so few are opened. */
    private fun moved(project: Project, name: String): List<PsiJavaFile> = CachedValuesManager.getManager(project).getCachedValue(project) {
        CachedValueProvider.Result.create(ConcurrentHashMap<String, List<PsiJavaFile>>(), PsiModificationTracker.MODIFICATION_COUNT)
    }.getOrPut(name) {
        val folders = JavaPsiFacade.getInstance(project).findPackage(name)?.directories.orEmpty().mapTo(HashSet()) { it.virtualFile }
        val named = if (name.isEmpty()) emptySet() else NotRead.filesWith(project, name.replace('.', ' '))
        named.filter { it.extension == "java" && it.parent !in folders }.sortedBy { it.path }.mapNotNull { file -> (PsiManager.getInstance(project).findFile(file) as? PsiJavaFile)?.takeIf { it.packageName == name } }
    }
}
