package io.github.ravivarmachaluvadi.reviewbuddy.psi

import com.intellij.openapi.project.Project
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMember
import com.intellij.psi.search.GlobalSearchScope

/**
 * Finds a changed member in the real file by its key (class + name + parameter types), not by line number, so
 * double-click still lands on the right method when the local file has moved lines or has overloads.
 */
object MemberLocator {

    /** Null when the member isn't in [file] any more (deleted, or renamed by local edits). Call inside a read action. */
    fun find(file: PsiJavaFile, member: ChangedMember): PsiElement? {
        val cls = JavaMembers.classes(file).firstOrNull { it.qualifiedName == member.classFqn } ?: return null
        return findIn(cls, member)
    }

    /** The same, anywhere in the project's own code, found through its class's full name. Call inside a read action. */
    fun findInProject(project: Project, member: ChangedMember): PsiMember? =
        classes(project, member.classFqn, GlobalSearchScope.projectScope(project)).firstNotNullOfOrNull { findIn(it, member) }

    /** The classes of a full name, by path: two modules can both have it, and IntelliJ's index gives them in any order. */
    fun classes(project: Project, fqn: String, scope: GlobalSearchScope): List<PsiClass> =
        JavaPsiFacade.getInstance(project).findClasses(fqn, scope).sortedBy { it.containingFile?.virtualFile?.path.orEmpty() }

    private fun findIn(cls: PsiClass, member: ChangedMember): PsiMember? = when (member.type) {
        MemberType.CLASS -> cls
        MemberType.FIELD -> JavaMembers.fields(cls).firstOrNull { JavaMembers.fieldKey(member.classFqn, it) == member.key }
        MemberType.METHOD, MemberType.CONSTRUCTOR ->
            JavaMembers.methods(cls).firstOrNull { JavaMembers.methodKey(member.classFqn, it) == member.key }
        MemberType.STATEMENT -> null // an SQL statement is in its mapper XML file, not in the Java class its namespace names
    }
}
