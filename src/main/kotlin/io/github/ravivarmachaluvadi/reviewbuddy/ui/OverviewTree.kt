package io.github.ravivarmachaluvadi.reviewbuddy.ui

import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.EditGroup
import io.github.ravivarmachaluvadi.reviewbuddy.changes.EditMember
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroup
import io.github.ravivarmachaluvadi.reviewbuddy.changes.OverviewText
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ShortPath
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowText
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType

/** What one row of the Overview's tree is. */
sealed interface OverviewNode {

    /** An importance group, with how many changed files it has. */
    data class Group(val group: ImportanceGroup, val files: Int) : OverviewNode

    /** A same-edit group (phase 4d): its members are listed under it. */
    data class SameEdit(val group: EditGroup, val lead: EditMember) : OverviewNode

    /**
     * A changed file; [short] its name and place, told apart from same-name files ([ChangeMap.shortPaths]); [methods] how many
     * methods or statements it changed, and how many of them are in a same edit ([OverviewText.methodsInWords]).
     */
    data class File(
        val review: FileReview,
        val short: ShortPath = ShortPath.of(review.file.path),
        val methods: String = OverviewText.methodsInWords(review, emptySet()),
    ) : OverviewNode

    data class Type(val review: FileReview, val classFqn: String, val classMember: ChangedMember?) : OverviewNode

    /** A changed member under its class; [sameEdit] is the group it belongs to, if any, listed elsewhere. */
    data class Member(val review: FileReview, val member: ChangedMember, val sameEdit: EditGroup? = null) : OverviewNode

    /** A member of a same-edit group, under the group's row or its file's row there. */
    data class GroupMember(val review: FileReview, val member: EditMember) : OverviewNode

    data class Info(val text: String) : OverviewNode
}

data class OverviewRow(val node: OverviewNode, val children: List<OverviewRow> = emptyList())

/**
 * The Overview's tree, as plain data (the panel turns it into Swing nodes; tests read it as text): importance group →
 * file → class → changed member, most important group first.
 *
 * A same-edit group (phase 4d) gets a row of its own, with all its members under it, in the importance group that holds
 * most of them (on a tie, the one shown first), before the first file there that has one of them. A file there whose
 * every changed member is in the group stands under that row, with these members under it: since phase 7f the tree is the
 * only list of files, so each changed file has exactly one row. A grouped member that stays under its file (the file has other
 * changes too, or is in another importance group) says which group it's in.
 */
object OverviewTree {

    fun build(map: ChangeMap): List<OverviewRow> {
        val ordered = map.files.sortedWith(compareBy({ it.group.ordinal }, { it.file.path }))
        val byPath = map.files.associateBy { it.file.path }
        val groups = map.sameEdits
        val groupOf = HashMap<String, EditGroup>()
        groups.forEach { group -> group.members.forEach { groupOf.putIfAbsent(it.member.key, group) } }
        val home = groups.associateWith { group ->
            group.members.groupingBy { byPath.getValue(it.path).group }.eachCount().entries
                .sortedWith(compareBy({ -it.value }, { it.key.ordinal }))
                .first().key
        }

        fun folds(review: FileReview): Boolean {
            val group = review.members.firstOrNull()?.let { groupOf[it.key] } ?: return false
            return home[group] == review.group && review.members.all { groupOf[it.key] === group }
        }

        fun fileNode(review: FileReview) =
            OverviewNode.File(review, map.shortPaths[review.file.path] ?: ShortPath.of(review.file.path), OverviewText.methodsInWords(review, groupOf.keys))

        fun groupRow(group: EditGroup): OverviewRow {
            val lead = group.members.firstOrNull { it.identical } ?: group.members.first()
            val children = ArrayList<OverviewRow>()
            for ((path, members) in group.members.groupBy { it.path }) {
                val review = byPath.getValue(path)
                val rows = members.map { OverviewRow(OverviewNode.GroupMember(review, it)) }
                if (folds(review)) children += OverviewRow(fileNode(review), rows) else children += rows
            }
            return OverviewRow(OverviewNode.SameEdit(group, lead), children)
        }

        val rows = ArrayList<OverviewRow>()
        for ((importance, files) in ordered.groupBy { it.group }) {
            val placed = HashSet<EditGroup>()
            val children = ArrayList<OverviewRow>()
            for (file in files) {
                groups.filter { home[it] == importance && it !in placed && file.members.any { member -> groupOf[member.key] === it } }.forEach {
                    placed += it
                    children += groupRow(it)
                }
                if (!folds(file)) children += fileRow(fileNode(file), groupOf)
            }
            rows += OverviewRow(OverviewNode.Group(importance, files.size), children)
        }
        return rows
    }

    private fun fileRow(file: OverviewNode.File, groupOf: Map<String, EditGroup>): OverviewRow {
        val review = file.review
        val children = ArrayList<OverviewRow>()
        for ((classFqn, members) in review.members.groupBy { it.classFqn }) {
            val type = OverviewNode.Type(review, classFqn, members.firstOrNull { it.type == MemberType.CLASS })
            children += OverviewRow(type, members.filter { it.type != MemberType.CLASS }.map { OverviewRow(OverviewNode.Member(review, it, groupOf[it.key])) })
        }
        val pureRename = review.file.status == FileChangeStatus.RENAMED && review.file.insertions + review.file.deletions == 0
        if (review.isJava && review.members.isEmpty() && !review.mechanical && !pureRename) {
            children += OverviewRow(OverviewNode.Info("No method or field changed: imports or comments only. Use Diff to see it."))
        }
        if (review.mapper && review.members.isEmpty() && !review.mechanical && !pureRename) {
            children += OverviewRow(OverviewNode.Info("No statement changed: result maps or other parts only. Use Diff to see it."))
        }
        return OverviewRow(file, children)
    }

    /** "+12 −3", or "binary". */
    fun lines(review: FileReview): String = if (review.file.binary) "binary" else "+${review.file.insertions} −${review.file.deletions}"

    /** What happened to the file: "Modified", "Renamed", or "Mechanical" when only whitespace or imports changed. */
    fun change(review: FileReview): String = if (review.mechanical) "Mechanical" else review.file.status.label

    /** Where a renamed file was: "was src/main/java/shop/Old.java"; "" for any other. */
    fun was(review: FileReview): String = review.file.oldPath?.let { "was $it" }.orEmpty()

    /** Marks a grouped member listed under its file: "same edit in 20 methods", "same edit in 15 statements". */
    fun sameEditMark(group: EditGroup): String = "same edit in ${group.members.size} ${group.noun}"

    /** The tree as indented text, one line per row. */
    fun lines(rows: List<OverviewRow>): List<String> {
        val out = ArrayList<String>()
        fun visit(row: OverviewRow, depth: Int) {
            out += "  ".repeat(depth) + text(row.node)
            row.children.forEach { visit(it, depth + 1) }
        }
        rows.forEach { visit(it, 0) }
        return out
    }

    fun text(node: OverviewNode): String = when (node) {
        is OverviewNode.Group -> "${node.group.title} · ${node.files} ${if (node.files == 1) "file" else "files"}"
        is OverviewNode.SameEdit -> "${node.group.title}: ${node.group.summary}"
        is OverviewNode.File -> listOf(node.short.name, node.short.place, change(node.review), lines(node.review), node.methods, was(node.review)).filter(String::isNotEmpty).joinToString(" · ")
        is OverviewNode.Type -> node.classFqn.substringAfterLast('.') + node.classMember?.let { " · ${it.kind.label}" }.orEmpty()
        is OverviewNode.Member -> listOfNotNull(node.member.signature, node.member.kind.label, node.sameEdit?.let(::sameEditMark)).joinToString(" · ")
        is OverviewNode.GroupMember -> {
            val member = node.member.member
            listOfNotNull(FlowText.describe(member), member.kind.label, FlowsTree.OTHER_NAMES.takeUnless { node.member.identical }).joinToString(" · ")
        }
        is OverviewNode.Info -> node.text
    }
}
