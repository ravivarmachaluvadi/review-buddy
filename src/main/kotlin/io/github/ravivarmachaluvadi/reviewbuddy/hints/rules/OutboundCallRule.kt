package io.github.ravivarmachaluvadi.reviewbuddy.hints.rules

import com.intellij.psi.PsiClass
import com.intellij.psi.PsiMethod
import io.github.ravivarmachaluvadi.reviewbuddy.hints.Hint
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType

/**
 * Calls to other services the branch adds: a changed method that newly calls an HTTP client (RestTemplate, RestClient,
 * WebClient, an HttpClient), and changes to a declarative client (`@FeignClient`, `@HttpExchange`) interface. A new client
 * interface is one hint for the whole interface, not one per method.
 */
internal object OutboundCallRule : HintRule {

    val httpClients = setOf("RestTemplate", "RestOperations", "RestClient", "WebClient", "HttpClient", "OkHttpClient", "CloseableHttpClient")
    private val declarativeClients = setOf("FeignClient", "HttpExchange")

    override fun reads(path: String) = path.endsWith(".java")

    override fun check(file: ChangedText): List<Hint> {
        val hints = ArrayList<Hint>()
        val wholeClasses = file.compared.filter { it.type == MemberType.CLASS && (it.kind == ChangeKind.ADDED || it.kind == ChangeKind.DELETED) }.map { it.classFqn }.toSet()
        for (member in file.compared) {
            val element = file.branchOf(member) ?: file.baseOf(member)
            val cls = element as? PsiClass ?: element?.containingClass
            val client = cls?.let { Code.annotation(it, declarativeClients) }
            if (client != null) {
                val label = "@${client.nameReferenceElement?.referenceName}"
                when {
                    member.type == MemberType.CLASS && member.classFqn in wholeClasses ->
                        hints += file.hint(HintKind.OUTBOUND_CALL, "${Code.describe(member)} ${Code.verb(member)}: a $label interface", member)
                    member.type == MemberType.CLASS -> hints += file.hint(HintKind.OUTBOUND_CALL, "${Code.describe(member)} changed: ${Code.oneLine(client.text)}", member)
                    member.classFqn !in wholeClasses -> hints += file.hint(HintKind.OUTBOUND_CALL, "${Code.describe(member)} ${Code.verb(member)} in a $label interface", member)
                }
                continue
            }
            val new = file.branchOf(member) as? PsiMethod ?: continue
            for (call in ClientCalls.added(file.baseOf(member) as? PsiMethod, new, httpClients, file.parents)) {
                hints += file.hint(HintKind.OUTBOUND_CALL, "${Code.describe(member)} calls ${call.type}: ${call.text}", member, call.line)
            }
        }
        return hints
    }
}
