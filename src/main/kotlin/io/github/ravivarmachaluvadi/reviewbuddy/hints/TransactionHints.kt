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

    /** "DashboardService.save calls RestTemplate.postForEntity inside a transaction started by MonitorService.add". */
    fun words(call: CallInTransaction): String {
        val others = call.startedBy.filter { it.key != call.caller.key }.map { it.display }.distinct()
        val itself = call.startedBy.any { it.key == call.caller.key }
        val started = if (call.joins) "started or joined by" else "started by"
        val named = (if (itself) listOf("itself") else emptyList()) + others
        val left = named.size - SHOWN
        val shown = when {
            named == listOf("itself") -> "the transaction it ${if (call.joins) "starts or joins" else "starts"}"
            left > 0 -> "a transaction $started ${named.take(SHOWN).joinToString(", ")} or $left more ${if (left == 1) "method" else "methods"}"
            else -> "a transaction $started ${named.joinToString(" or ")}"
        }
        val oneOf = if (call.classes > 1) ", if it is the one that runs (one of ${call.classes} classes)" else ""
        return "${call.caller.display} ${call.what} inside $shown$oneOf" + if (call.more > 0) " · and ${call.more} more such calls in the other classes" else ""
    }
}
