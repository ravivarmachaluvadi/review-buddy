package io.github.ravivarmachaluvadi.reviewbuddy.ui

import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.sql.TableUse
import io.github.ravivarmachaluvadi.reviewbuddy.sql.TableUseKind
import io.github.ravivarmachaluvadi.reviewbuddy.sql.TableUseList

/**
 * One row of the "Table" tab's tree, as plain data (the panel turns it into Swing nodes; tests read it as text).
 *
 * @param detail grey text after the label: how the table is used there; on a group's row, how many
 * @param mark "modified in this branch"; empty when it isn't
 * @param use what the row opens; null on a group's row
 */
data class TableRow(
    val label: String, val detail: String = "", val mark: String = "", val change: ChangeKind? = null, val use: TableUse? = null, val children: List<TableRow> = emptyList(),
)

/** The "Table" tab's tree (phase 8e): who writes a table, who reads it, and the classes kept in it with their repositories. */
object TableTree {

    /** A group with more places than this has a row for each class first, closed. */
    const val BY_CLASS_FROM = 26

    private enum class Group(val title: String, val kinds: Set<TableUseKind>) {
        WRITES("Writes", setOf(TableUseKind.WRITES)),
        READS("Reads", setOf(TableUseKind.READS)),
        ENTITY("Through the entity", setOf(TableUseKind.ENTITY, TableUseKind.REPOSITORY)),
    }

    /** What the branch shown changes, by a use's key: methods, statements and constants, and each class with a change in it. */
    fun marks(snapshot: ReviewSnapshot?): Map<String, ChangeKind> {
        val ready = snapshot as? ReviewSnapshot.Ready ?: return emptyMap()
        val changed = ready.map.files.flatMap { it.members }.filter { it.kind != ChangeKind.MECHANICAL }
        val own = changed.filter { it.kind != ChangeKind.DELETED }.associate { it.key to it.kind }
        return changed.associate { it.classFqn to ChangeKind.MODIFIED } + own
    }

    fun build(list: TableUseList, marks: Map<String, ChangeKind> = emptyMap()): List<TableRow> = Group.entries.mapNotNull { group ->
        val rows = list.uses.filter { it.kind in group.kinds }.map { row(it, marks[it.key], list.table) }
        if (rows.isEmpty()) return@mapNotNull null
        TableRow(group.title, counted(rows), children = if (rows.size < BY_CLASS_FROM) rows else byClass(rows))
    }

    private fun counted(rows: List<TableRow>): String = "${rows.size}" + rows.count { it.mark.isNotEmpty() }.let { if (it > 0) ", $it changed in this branch" else "" }

    /** "OrderMapper: select find" and "OrderMapper.all" are both of OrderMapper. Two classes of one name stay two. */
    private fun byClass(rows: List<TableRow>): List<TableRow> =
        rows.groupBy { it.label.substringBefore(':').substringBefore('.') to it.use?.key?.substringBefore('#') }
            .map { (cls, places) -> TableRow(cls.first, counted(places), children = places) }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })

    private fun row(use: TableUse, change: ChangeKind?, asked: String) = TableRow(
        use.label,
        listOfNotNull(use.how, use.table.takeIf { !it.equals(asked, ignoreCase = true) && '.' in it }).joinToString(" · "),
        change?.let { "${it.label.lowercase()} in this branch" }.orEmpty(),
        change,
        use,
    )

    /** The tab's first line. */
    fun title(list: TableUseList): String {
        if (list.uses.isEmpty()) return "${list.table}: no use found in the code"
        fun said(kind: TableUseKind, one: String, many: String) = list.uses.filter { it.kind == kind }.distinctBy { it.label to it.filePath }.size.let { if (it == 0) null else "$it ${if (it == 1) one else many}" }
        return "${list.table}: " + listOfNotNull(
            said(TableUseKind.WRITES, "place that writes it", "places that write it"),
            said(TableUseKind.READS, "place that reads it", "places that read it"),
            said(TableUseKind.ENTITY, "entity", "entities"),
            said(TableUseKind.REPOSITORY, "repository", "repositories"),
        ).joinToString(", ") + " found in the code"
    }

    /** The tree as indented text. */
    fun lines(rows: List<TableRow>, depth: Int = 0): List<String> = rows.flatMap { listOf("  ".repeat(depth) + text(it)) + lines(it.children, depth + 1) }

    fun text(row: TableRow): String = listOf(row.label, row.mark, row.detail).filter(String::isNotEmpty).joinToString(" · ")
}
