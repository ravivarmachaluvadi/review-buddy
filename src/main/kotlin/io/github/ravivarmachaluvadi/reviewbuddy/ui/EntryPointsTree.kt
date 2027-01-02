package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.util.text.StringUtil
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPointKind
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPointList
import io.github.ravivarmachaluvadi.reviewbuddy.graph.changedKeys
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FoundEntryPoint
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MethodNode
import io.github.ravivarmachaluvadi.reviewbuddy.graph.sentBy
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind

/**
 * One row of the "Entry points" tab's tree, as plain data (the panel turns it into Swing nodes; tests read it as text).
 *
 * @param detail grey text after the label: the method, for a listener who sends to it (phase 7c), and which module or repository it is in; on a group's row, how many
 * @param mark what the branch shown does to it: "modified, reaches 2 other changed methods"; empty when nothing
 * @param change how the branch changed the method itself, for the colour; null when it didn't
 * @param entry what the row opens; null on a group's row
 */
data class EntryPointsRow(
    val label: String,
    val detail: String = "",
    val mark: String = "",
    val change: ChangeKind? = null,
    val kind: EntryPointKind,
    val entry: FoundEntryPoint? = null,
    val children: List<EntryPointsRow> = emptyList(),
)

/** The "Entry points" tab's tree (phase 7h): a group for each kind that was found, in [EntryPointKind]'s order. */
object EntryPointsTree {

    /** Not work that comes in: Spring calls them when it starts, when something failed, or around other methods. Closed at first, and counted apart. */
    val ASIDE = setOf(EntryPointKind.EXCEPTION_HANDLER, EntryPointKind.BEAN, EntryPointKind.ASPECT)

    /**
     * @param change how the branch changed the entry point's own method; [reaches]: how many other changed methods its flow has
     * @param files where that method is, from the repository's folder or whole: another module can have a class of the same name.
     *   Empty: wherever it is
     */
    data class Mark(val change: ChangeKind?, val reaches: Int, val files: Set<String> = emptySet()) {
        fun isOf(method: MethodNode) = files.isEmpty() || files.any { "/${method.filePath}".endsWith("/${it.removePrefix("/")}") }
    }

    /** What the branch shown changes or reaches, by the entry point's method key. The flows come some time after the changes. */
    fun marks(snapshot: ReviewSnapshot?): Map<String, Mark> {
        val ready = snapshot as? ReviewSnapshot.Ready ?: return emptyMap()
        val changed = HashMap<String, ChangeKind>()
        val files = HashMap<String, MutableSet<String>>()
        for (file in ready.map.files) for (member in file.members) {
            if (!member.isMethod || member.kind == ChangeKind.MECHANICAL || member.kind == ChangeKind.DELETED) continue
            changed[member.key] = member.kind
            files.getOrPut(member.key) { HashSet() } += file.file.path
        }
        val reached = HashMap<String, MutableSet<String>>()
        for (flow in ready.flows?.flows.orEmpty()) {
            reached.getOrPut(flow.root.method.key) { HashSet() } += flow.root.changedKeys() - flow.root.method.key
            if (flow.root.method.key !in changed) flow.root.method.filePath?.let { files.getOrPut(flow.root.method.key) { HashSet() } += it }
        }
        return (changed.keys + reached.keys).associateWith { Mark(changed[it], reached[it]?.size ?: 0, files[it].orEmpty()) }.filterValues { it.change != null || it.reaches > 0 }
    }

    /**
     * @param filter words that all have to be in a row's path or topic, class, method, module or repository
     * @param repositoryOf which repository a file is in, by its path; null when the project has only one
     */
    fun build(list: EntryPointList, marks: Map<String, Mark> = emptyMap(), filter: String = "", repositoryOf: (String) -> String? = { null }): List<EntryPointsRow> {
        val words = filter.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
        return list.found.groupBy { it.entryPoint.kind }.toSortedMap().mapNotNull { (kind, entries) ->
            val rows = entries.map { row(it, marks[it.method.key]?.takeIf { mark -> mark.isOf(it.method) }, place(it, list.modules, repositoryOf)) }
                .filter { row -> searched(row).let { text -> words.all { text.contains(it, ignoreCase = true) } } }
                .sortedWith(compareBy({ if (kind == EntryPointKind.HTTP) it.label.substringAfter(' ') else "" }, { it.label }, { it.detail }))
            if (rows.isEmpty()) return@mapNotNull null
            val marked = rows.count { it.mark.isNotEmpty() }
            EntryPointsRow(title(kind), "${rows.size}" + if (marked > 0) ", $marked marked" else "", kind = kind, children = rows)
        }
    }

    private fun title(kind: EntryPointKind) = StringUtil.capitalize(kind.many).replace("GRPC", "gRPC")

    private fun row(found: FoundEntryPoint, mark: Mark?, place: String) = EntryPointsRow(
        found.entryPoint.whole,
        listOfNotNull(found.method.display, sentBy(found.senders, found.entryPoint.kind == EntryPointKind.EVENT), place.ifEmpty { null }).joinToString(" · "),
        mark?.let(::words).orEmpty(),
        mark?.change,
        found.entryPoint.kind,
        found,
    )

    private fun words(mark: Mark): String {
        val other = if (mark.change != null) "other " else ""
        return listOfNotNull(
            mark.change?.label?.lowercase(),
            "reaches ${mark.reaches} ${other}changed ${if (mark.reaches == 1) "method" else "methods"}".takeIf { mark.reaches > 0 },
        ).joinToString(", ")
    }

    private fun place(found: FoundEntryPoint, modules: Int, repositoryOf: (String) -> String?): String =
        listOfNotNull(found.method.filePath?.let(repositoryOf), found.module.takeIf { modules > 1 && it.isNotEmpty() }).joinToString(" › ")

    /** What the filter looks at: also the package, but no parameter's type, which the row doesn't show. */
    private fun searched(row: EntryPointsRow): String = "${row.label} ${row.detail} ${row.entry?.method?.key?.substringBefore('(').orEmpty()} ${row.entry?.senders.orEmpty().joinToString(" ")}"

    /** The tab's first line. */
    fun title(list: EntryPointList, rows: List<EntryPointsRow>, filter: String = ""): String {
        if (filter.isNotBlank()) return "${rows.sumOf { it.children.size }} of ${list.found.size} match \"${filter.trim()}\""
        val counts = list.found.groupingBy { it.entryPoint.kind }.eachCount().toSortedMap()
        val (aside, incoming) = counts.entries.partition { it.key in ASIDE }
        fun said(counts: List<Map.Entry<EntryPointKind, Int>>) = counts.joinToString(", ") { (kind, n) -> "$n ${if (n == 1) kind.one else kind.many}" }
        val total = incoming.sumOf { it.value }
        val marked = rows.sumOf { group -> group.children.count { it.mark.isNotEmpty() } }
        return listOfNotNull(
            if (total == 0) "No place found where work comes in" else "$total ${if (total == 1) "place" else "places"} where work comes in: ${said(incoming)}",
            "also ${said(aside)}".takeIf { aside.isNotEmpty() },
            "$marked marked: changed by the branch, or reaching a change".takeIf { marked > 0 },
        ).joinToString(" · ")
    }

    /** The tree as indented text. */
    fun lines(rows: List<EntryPointsRow>): List<String> = rows.flatMap { group ->
        listOf(line(group)) + group.children.map { "  ${line(it)}" }
    }

    private fun line(row: EntryPointsRow) = listOf(row.label, row.mark, row.detail).filter(String::isNotEmpty).joinToString(" · ")
}
