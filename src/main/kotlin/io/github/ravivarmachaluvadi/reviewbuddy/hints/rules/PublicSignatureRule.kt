package io.github.ravivarmachaluvadi.reviewbuddy.hints.rules

import com.intellij.psi.PsiMethod
import io.github.ravivarmachaluvadi.reviewbuddy.hints.Hint
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers

/**
 * A method other code could call ([PublicApi]: public or protected, in a class that is itself public) whose signature
 * changed. The engine adds the number of call sites in the open project afterwards; code outside the project is what can
 * break unnoticed. A Spring bean's constructor and code in an `internal`/`impl` package are left out ([PublicApi]).
 */
internal object PublicSignatureRule : HintRule {

    /** The parts of [JavaMembers.methodHeader], in its order. */
    private val parts = listOf("visibility", "static", "type parameters", "return type", "parameters", "throws")

    override fun reads(path: String) = path.endsWith(".java")

    override fun check(file: ChangedText): List<Hint> = file.members
        .filter { it.isMethod && it.kind == ChangeKind.SIGNATURE_CHANGED }
        .mapNotNull { member ->
            val old = file.baseOf(member) as? PsiMethod ?: return@mapNotNull null
            val new = file.branchOf(member) as? PsiMethod ?: return@mapNotNull null
            if (!PublicApi.isApi(old) || PublicApi.isSpringBeanConstructor(old) || PublicApi.isInternal(old)) return@mapNotNull null
            val before = JavaMembers.methodHeader(old).split('|')
            val after = JavaMembers.methodHeader(new).split('|')
            val changed = parts.filterIndexed { i, _ -> before.getOrNull(i) != after.getOrNull(i) }.ifEmpty { listOf("signature") }
            val oldSignature = JavaMembers.methodSignature(old)
            val was = if (oldSignature != JavaMembers.methodSignature(new)) ", was $oldSignature" else ""
            file.hint(HintKind.PUBLIC_SIGNATURE, "${Code.describe(member)}: ${changed.joinToString(", ")} changed$was", member)
        }
}
