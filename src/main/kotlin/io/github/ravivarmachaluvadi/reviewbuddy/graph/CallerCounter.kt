package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMethod
import com.intellij.psi.javadoc.PsiDocComment
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.searches.MethodReferencesSearch
import com.intellij.psi.util.PsiTreeUtil
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.hints.CallerCount
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberLocator
import io.github.ravivarmachaluvadi.reviewbuddy.psi.readPsiInSmartMode

/**
 * How many places in the open project call a method, for the gutter markers and the Hints tab, so the two always show the
 * same number. Every call site counts (a method calling it twice counts twice), in main code and in tests apart.
 *
 * A call through an interface or superclass method it overrides reaches it too, so it counts, as it does for the flows'
 * walk up ([CallGraphBuilder]); only the project's own super methods, not a library's. A Javadoc link isn't a call, and
 * neither is a value written in an annotation ([CallTargets.isAnnotationValue]).
 * Searches the indexes: off the UI thread, or in a test.
 */
class CallerCounter(private val project: Project) {

    /** The call sites of the branch's version of [member]; null when it isn't in the open project. */
    fun count(member: ChangedMember): CallerCount? = readPsiInSmartMode(project) {
        val method = MemberLocator.findInProject(project, member) as? PsiMethod ?: return@readPsiInSmartMode null
        val scope = GlobalSearchScope.projectScope(project)
        val calls = LinkedHashSet<PsiElement>()
        for (target in listOf(method) + CallTargets.projectSuperMethods(method)) {
            MethodReferencesSearch.search(target, scope, true).findAll()
                .map { it.element }
                .filterTo(calls) {
                    it.containingFile is PsiJavaFile && PsiTreeUtil.getParentOfType(it, PsiDocComment::class.java) == null &&
                        !CallTargets.isAnnotationValue(it)
                }
        }
        val tests = calls.count(ProjectCode::isTest)
        CallerCount(main = calls.size - tests, tests = tests)
    }

    /**
     * The callers of each method and constructor the branch added or changed in main code, by member key: what the gutter
     * marks. Deleted code isn't there to count, whitespace-only changes aren't marked, and nothing calls a test.
     * One read action per method, so typing only restarts the one being counted.
     */
    fun countAll(map: ChangeMap): Map<String, CallerCount?> {
        val counts = LinkedHashMap<String, CallerCount?>()
        for (file in map.files) {
            if (ImportanceGroups.isTestPath(file.file.path)) continue
            for (member in file.members) {
                if (!member.isMethod || member.kind == ChangeKind.DELETED || member.kind == ChangeKind.MECHANICAL) continue
                ProgressManager.checkCanceled()
                counts[member.key] = count(member)
            }
        }
        return counts
    }
}
