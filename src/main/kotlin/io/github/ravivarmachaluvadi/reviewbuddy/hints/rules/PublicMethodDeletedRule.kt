package io.github.ravivarmachaluvadi.reviewbuddy.hints.rules

import com.intellij.psi.PsiClass
import com.intellij.psi.PsiMethod
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ShortPath
import io.github.ravivarmachaluvadi.reviewbuddy.hints.Hint
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType

/**
 * A method, constructor or class code outside this project could use ([PublicApi]) that the branch deleted, with no
 * member of the same signature left in its class (the change map calls a member with a new signature "Signature
 * changed", never "Deleted"). The hint names the module it was in, the folder before `src`: what other projects build against.
 *
 * A deleted class is one hint, counting its public methods, not one per member; a class inside it is part of it. A
 * deleted method marked `@Override` is left out: callers through the parent type still compile.
 */
internal object PublicMethodDeletedRule : HintRule {

    override fun reads(path: String) = path.endsWith(".java")

    override fun check(file: ChangedText): List<Hint> {
        val deleted = file.members.filter { it.kind == ChangeKind.DELETED }
        val deletedClasses = deleted.filter { it.type == MemberType.CLASS }.map { it.classFqn }
        val module = ShortPath.module(file.input.basePath)?.let { " · module $it" }.orEmpty()
        val hints = ArrayList<Hint>()
        for (member in deleted) {
            when (member.type) {
                MemberType.CLASS -> {
                    if (deletedClasses.any { member.classFqn.startsWith("$it.") }) continue
                    val cls = file.baseOf(member) as? PsiClass ?: continue
                    if (!PublicApi.isApi(cls) || PublicApi.isInternal(cls)) continue
                    val methods = JavaMembers.methods(cls).count { !it.isConstructor && PublicApi.isApi(it) }
                    val with = when (methods) {
                        0 -> ""
                        1 -> ", with 1 public method"
                        else -> ", with $methods public methods"
                    }
                    hints += file.hint(HintKind.PUBLIC_METHOD_DELETED, "${kind(cls)} ${cls.name} deleted$with$module", member)
                }
                MemberType.METHOD, MemberType.CONSTRUCTOR -> {
                    if (insideDeletedClass(member, deletedClasses)) continue
                    val method = file.baseOf(member) as? PsiMethod ?: continue
                    if (!PublicApi.isApi(method) || PublicApi.isInternal(method) || PublicApi.isSpringBeanConstructor(method)) continue
                    if (Code.annotation(method, setOf("Override")) != null) continue
                    hints += file.hint(HintKind.PUBLIC_METHOD_DELETED, "${Code.describe(member)} deleted$module", member)
                }
                // A removed statement is the query rule's: its mapper method, if deleted too, gets this hint
                MemberType.FIELD, MemberType.STATEMENT -> Unit
            }
        }
        return hints
    }

    private fun insideDeletedClass(member: ChangedMember, deletedClasses: List<String>): Boolean =
        deletedClasses.any { member.classFqn == it || member.classFqn.startsWith("$it.") }

    private fun kind(cls: PsiClass): String = when {
        cls.isAnnotationType -> "annotation"
        cls.isInterface -> "interface"
        cls.isEnum -> "enum"
        cls.isRecord -> "record"
        else -> "class"
    }
}
