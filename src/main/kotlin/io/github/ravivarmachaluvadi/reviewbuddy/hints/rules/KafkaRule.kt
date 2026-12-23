package io.github.ravivarmachaluvadi.reviewbuddy.hints.rules

import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifierListOwner
import io.github.ravivarmachaluvadi.reviewbuddy.hints.Hint
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType

/**
 * Kafka changes a consumer or producer on the other side must match: `@KafkaListener` added, removed or with other
 * topics or settings; a listener's payload (parameter) type changed; a changed method that newly sends with a
 * KafkaTemplate. A listener whose body alone changed is ordinary code.
 */
internal object KafkaRule : HintRule {

    private val listeners = setOf("KafkaListener", "KafkaListeners")
    private val producers = setOf("KafkaTemplate", "KafkaOperations", "ReactiveKafkaProducerTemplate", "KafkaProducer")

    /** Position of the parameter types in [JavaMembers.methodHeader]. */
    private const val PARAMETERS = 4

    override fun reads(path: String) = path.endsWith(".java")

    override fun check(file: ChangedText): List<Hint> {
        val hints = ArrayList<Hint>()
        for (member in file.members) {
            if (member.type != MemberType.METHOD && member.type != MemberType.CLASS) continue
            val old = file.baseOf(member) as? PsiModifierListOwner
            val new = file.branchOf(member) as? PsiModifierListOwner
            val before = Code.annotation(old, listeners)
            val after = Code.annotation(new, listeners)
            val name = Code.describe(member)
            val message = when {
                before == null && after != null -> "$name listens on Kafka: ${Code.oneLine(after.text)}"
                before != null && after == null -> "$name no longer listens: ${Code.oneLine(before.text)} removed"
                before != null && after != null && !Code.sameCode(before, after) -> "$name: ${Code.oneLine(before.text)} → ${Code.oneLine(after.text)}"
                after != null && member.kind == ChangeKind.SIGNATURE_CHANGED && old is PsiMethod && new is PsiMethod &&
                    JavaMembers.methodHeader(old).split('|')[PARAMETERS] != JavaMembers.methodHeader(new).split('|')[PARAMETERS] ->
                    "$name: the listener's payload type changed, was ${JavaMembers.methodSignature(old)}"
                else -> null
            }
            message?.let { hints += file.hint(HintKind.KAFKA, it, member) }

            if (new is PsiMethod) {
                for (call in ClientCalls.added(old as? PsiMethod, new, producers, file.parents)) {
                    hints += file.hint(HintKind.KAFKA, "$name sends to Kafka: ${call.text}", member, call.line)
                }
            }
        }
        return hints
    }
}
