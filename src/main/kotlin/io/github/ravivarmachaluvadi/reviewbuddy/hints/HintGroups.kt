package io.github.ravivarmachaluvadi.reviewbuddy.hints

import io.github.ravivarmachaluvadi.reviewbuddy.changes.EditGroup

/**
 * One row of a rule's hints: a single hint, or the hints the rule found on several methods of one same-edit [group] (one
 * finding, read once).
 */
data class HintRow(val hints: List<Hint>, val group: EditGroup? = null)

/**
 * Puts together what one rule found on methods that got the same edit (phase 4d): the Hints tab lists them as one row with
 * the methods under it, and the effort score counts that row once.
 */
object HintGroups {

    /**
     * [hints] as rows, in their order: two or more hints of one rule on members of one group become one row, standing
     * where the first of them was. A hint on code in no group, or alone in its group for its rule, is a row of its own.
     */
    fun collapse(hints: List<Hint>, groups: List<EditGroup>): List<HintRow> {
        if (groups.isEmpty()) return hints.map { HintRow(listOf(it)) }
        val groupOf = hints.associateWith { hint -> hint.member?.key?.let { key -> groups.firstOrNull { key in it } } }
        val together = hints
            .filter { groupOf[it] != null }
            .groupBy { it.kind to groupOf.getValue(it)!! }
            .filterValues { it.size >= 2 }
        val placed = HashSet<Pair<HintKind, EditGroup>>()
        val rows = ArrayList<HintRow>()
        for (hint in hints) {
            val group = groupOf[hint]
            val key = group?.let { hint.kind to it }
            val bunch = key?.let(together::get)
            when {
                bunch == null -> rows += HintRow(listOf(hint))
                placed.add(key) -> rows += HintRow(bunch, group)
            }
        }
        return rows
    }
}
