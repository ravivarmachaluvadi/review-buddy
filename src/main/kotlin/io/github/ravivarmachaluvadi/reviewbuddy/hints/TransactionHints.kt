package io.github.ravivarmachaluvadi.reviewbuddy.hints

import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallInTransaction
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowMap
import java.nio.file.Path

/**
 * Hints that only the flows can give (phase 8d): a call to another service inside a transaction that a method elsewhere starts. The file texts
 * the other rules read show the one or the other.
 */
object TransactionHints {

    /** Methods that start the transaction a hint names; the others are counted. */
    private const val SHOWN = 2

    /** [hints] with one more for each of [flows]' calls in a transaction; the same list when there is none. */
    fun add(hints: List<Hint>, flows: FlowMap, map: ChangeMap, root: Path): List<Hint> =
        if (flows.callsInTransactions.isEmpty()) hints else hints + flows.callsInTransactions.mapNotNull { hint(it, map, root) }

    private fun hint(call: CallInTransaction, map: ChangeMap, root: Path): Hint? {
        val file = call.caller.filePath ?: return null
        val top = root.toString().replace('\\', '/').trimEnd('/') + "/"
        val path = if (file.startsWith(top, ignoreCase = true)) file.substring(top.length) else file
        val member = map.files.filter { it.file.path == path }.flatMap { it.members }.firstOrNull { it.key == call.caller.key }
        return Hint(HintKind.CALL_IN_TRANSACTION, words(call), path, call.line, member = member)
    }

    /** "DashboardService.save calls RestTemplate.postForEntity inside the transaction that MonitorService.add starts". */
    fun words(call: CallInTransaction): String {
        val starts = if (call.joins) "starts or joins" else "starts"
        val others = call.startedBy.filter { it.key != call.caller.key }.map { it.display }
        val named = (if (others.size < call.startedBy.size) listOf("it") else emptyList()) + others
        val shown = named.take(SHOWN).joinToString(" or ") + if (named.size > SHOWN) " or one of ${named.size - SHOWN} more methods" else ""
        return "${call.caller.display} ${call.what} inside the transaction that $shown $starts" + if (call.classes > 1) ", if it is the one that runs (one of ${call.classes} classes)" else ""
    }
}
