package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.project.Project
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiShortNamesCache
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.psi.CallChange
import io.github.ravivarmachaluvadi.reviewbuddy.psi.CallRef
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberLocator
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType

/**
 * A call a changed method's base version made that the branch's no longer makes. [deleted]: the branch deleted the
 * method called, so [target] has no file to open (its key is the deleted member's, whose diff shows what it was).
 */
data class RemovedCall(val target: MethodNode, val deleted: Boolean)

/**
 * Matches a changed method's call changes, found in its text ([CallChange]), to this project's methods (phase 4e-2): the
 * class by the name the code gives it, then a method of that name in it, as the walk down would have found it. A method
 * the branch deleted is kept by its class and name. Calls into the JDK or a library class are dropped, as the flows drop
 * them. Call inside a read action, in smart mode.
 *
 * Which class: the full name when the file's imports gave one (a library's full name matches nothing here, never a
 * project class of the same simple name); else an inner class of the caller's class, a class in the caller's package,
 * or the only main-code class in the project with that simple name.
 */
internal class CallMatcher(private val project: Project, map: ChangeMap) {

    private val scope = GlobalSearchScope.projectScope(project)
    private val deleted: List<ChangedMember> = map.files.flatMap { it.members }.filter { it.isMethod && it.kind == ChangeKind.DELETED }

    /** The calls [member] no longer makes, matched; those that match nothing in the project left out. */
    fun removed(member: ChangedMember, change: CallChange): List<RemovedCall> =
        change.removed.mapNotNull { match(member, it) }.distinctBy { it.target.key }

    /**
     * The keys of the methods [member]'s new calls reach, as the walk down names them: a call through an interface
     * reaches each implementation, one of a method with code its children's versions too, a library method called on a project type is keyed by that type.
     */
    fun added(member: ChangedMember, change: CallChange): Set<String> =
        change.added.flatMap { ref -> classOf(member, ref)?.let { keys(it, ref) }.orEmpty() }.toSet()

    private fun match(from: ChangedMember, ref: CallRef): RemovedCall? {
        val cls = classOf(from, ref)
        cls?.let { target(it, ref) }?.let { return RemovedCall(it, deleted = false) }
        return deletedTarget(cls?.qualifiedName ?: ref.ownerFqn, ref)?.let { RemovedCall(it, deleted = true) }
    }

    /** The method called, as the walk down shows it; null when [cls] has none of that name (or only the JDK's). */
    private fun target(cls: PsiClass, ref: CallRef): MethodNode? {
        if (ref.isConstructor) return cls.constructors.firstOrNull()?.let(CallTargets::callee)
        val methods = cls.findMethodsByName(ref.name, true).filterNot(CallTargets::isJdk)
        methods.firstOrNull(::isMain)?.let { return CallTargets.callee(it) }
        return methods.firstOrNull { !ProjectCode.isSource(it) }?.let { CallTargets.library(it, cls) }
    }

    private fun keys(cls: PsiClass, ref: CallRef): List<String> {
        if (ref.isConstructor) return cls.constructors.map { CallTargets.node(it).key }
        return cls.findMethodsByName(ref.name, true).flatMap { method ->
            when {
                isMain(method) -> listOf(CallTargets.node(method).key) + CallTargets.implementationsOf(method).map { CallTargets.node(it).key }
                !ProjectCode.isSource(method) -> listOfNotNull(CallTargets.library(method, cls).takeUnless { CallTargets.isJdk(method) }?.key) + ownVersions(cls, method)
                else -> emptyList()
            }
        }
    }

    /** The project's own versions of a library's [method], in the classes a [cls] can be (phase 7o). */
    private fun ownVersions(cls: PsiClass, method: PsiMethod): List<String> =
        if (!CallTargets.isFollowed(method)) emptyList()
        else CallTargets.inheritorsOf(cls).mapNotNull { Receivers.version(it, method) }
            .filter { isMain(it) && (!CallTargets.isAbstract(it) || CallTargets.isReadByALibrary(it)) }.distinct().map { CallTargets.node(it).key }

    /** A method of that class and name (a constructor for `new`) the branch deleted, kept by class and name. */
    private fun deletedTarget(fqn: String?, ref: CallRef): MethodNode? {
        val member = deleted.firstOrNull { member ->
            val sameClass = if (fqn != null) member.classFqn == fqn else member.classFqn.substringAfterLast('.') == ref.owner
            sameClass && if (ref.isConstructor) member.type == MemberType.CONSTRUCTOR else member.type == MemberType.METHOD && member.name == ref.name
        } ?: return null
        val simple = member.classFqn.substringAfterLast('.')
        return MethodNode(member.key, if (ref.isConstructor) "new $simple" else "$simple.${member.name}", null, null)
    }

    /** The main-code class of this project the call is made on, or null (a library's, the JDK's, deleted, or unclear). */
    private fun classOf(from: ChangedMember, ref: CallRef): PsiClass? {
        val owner = ref.owner ?: return null
        ref.ownerFqn?.let { fqn -> return MemberLocator.classes(project, fqn, scope).firstOrNull(::isMain) }
        val own = MemberLocator.classes(project, from.classFqn, scope).firstOrNull()
        own?.findInnerClassByName(owner, true)?.takeIf(::isMain)?.let { return it }
        val pkg = (own?.containingFile as? PsiJavaFile)?.packageName
        if (!pkg.isNullOrEmpty()) MemberLocator.classes(project, "$pkg.$owner", scope).firstOrNull(::isMain)?.let { return it }
        return PsiShortNamesCache.getInstance(project).getClassesByName(owner, scope).filter(::isMain).singleOrNull()
    }

    private fun isMain(element: PsiElement): Boolean = ProjectCode.isSource(element) && !ProjectCode.isTest(element)
}
