package io.github.ravivarmachaluvadi.reviewbuddy.hints.rules

import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifierListOwner
import io.github.ravivarmachaluvadi.reviewbuddy.hints.Hint
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType

/**
 * Kafka changes a consumer or producer on the other side must match: `@KafkaListener` added, removed or with other
 * topics or settings; a listener's payload type changed; a changed method that newly sends with a KafkaTemplate. A
 * `@KafkaHandler` is a listener too. A listener whose body alone changed is ordinary code.
 */
internal object KafkaRule : HintRule {

    private val listeners = setOf("KafkaListener", "KafkaListeners", "KafkaHandler")
    private val producers = setOf("KafkaTemplate", "KafkaOperations", "ReactiveKafkaProducerTemplate", "KafkaProducer")

    /** What Spring hands to a listener by itself, beside the message (phase 7p). */
    private val notSent = setOf("Acknowledgment", "Consumer", "ConsumerRecordMetadata", "MessageHeaders")

    override fun reads(path: String) = path.endsWith(".java")

    override fun check(file: ChangedText): List<Hint> {
        val hints = ArrayList<Hint>()
        for (member in file.compared) {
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
                after != null && old is PsiMethod && new is PsiMethod && payload(old) != payload(new) ->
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

    /** The types of what the producer sends: not the headers, nor what Spring adds. */
    private fun payload(listener: PsiMethod): List<String> = listener.parameterList.parameters
        .filter { Code.simpleType(it) !in notSent && Code.annotation(it, setOf("Header", "Headers")) == null }
        .map { parameter -> parameter.typeElement?.text.orEmpty().filterNot(Char::isWhitespace) }
}
