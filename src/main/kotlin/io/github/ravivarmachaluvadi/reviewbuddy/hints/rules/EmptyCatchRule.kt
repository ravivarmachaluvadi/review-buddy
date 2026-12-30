package io.github.ravivarmachaluvadi.reviewbuddy.hints.rules

import com.intellij.psi.PsiCatchSection
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiMethod
import com.intellij.psi.util.PsiTreeUtil
import io.github.ravivarmachaluvadi.reviewbuddy.hints.Hint
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind

/**
 * A changed method with an empty catch block it didn't have before (counted by the exception type caught, so renaming
 * the variable doesn't make an old one new). Not empty: a block with any statement or comment. Deliberate: a variable
 * named `ignored`, `ignore` or `expected`, IntelliJ's own convention for "nothing to do here".
 */
internal object EmptyCatchRule : HintRule {

    private val deliberate = setOf("ignored", "ignore", "expected")

    override fun reads(path: String) = path.endsWith(".java")

    override fun check(file: ChangedText): List<Hint> {
        val hints = ArrayList<Hint>()
        for (member in file.compared) {
            if (!member.isMethod || member.kind == ChangeKind.DELETED) continue
            val new = file.branchOf(member) as? PsiMethod ?: continue
            val before = (file.baseOf(member) as? PsiMethod)?.let(::emptyCatches).orEmpty().groupingBy(::caught).eachCount().toMutableMap()
            for (catch in emptyCatches(new)) {
                val left = before[caught(catch)] ?: 0
                if (left > 0) {
                    before[caught(catch)] = left - 1
                    continue
                }
                val parameter = Code.oneLine(catch.parameter?.text.orEmpty())
                hints += file.hint(HintKind.EMPTY_CATCH, "${Code.describe(member)}: empty catch ($parameter) swallows the error", member, Code.line(catch))
            }
        }
        return hints
    }

    private fun emptyCatches(method: PsiMethod): List<PsiCatchSection> =
        PsiTreeUtil.findChildrenOfType(method.body, PsiCatchSection::class.java).filter { catch ->
            val block = catch.catchBlock ?: return@filter false
            block.statements.isEmpty() &&
                PsiTreeUtil.findChildOfType(block, PsiComment::class.java) == null &&
                catch.parameter?.name !in deliberate
        }

    private fun caught(catch: PsiCatchSection): String = catch.parameter?.typeElement?.text?.filterNot(Char::isWhitespace).orEmpty()
}
