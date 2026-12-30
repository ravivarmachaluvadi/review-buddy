package io.github.ravivarmachaluvadi.reviewbuddy.ui

import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.EditGroup
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.hints.GuideItem
import io.github.ravivarmachaluvadi.reviewbuddy.hints.Hint
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintGroups
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintKind
import io.github.ravivarmachaluvadi.reviewbuddy.hints.ReviewGuide
import io.github.ravivarmachaluvadi.reviewbuddy.hints.ReviewGuides
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import java.nio.file.Path

/**
 * One row of the Hints tab's tree, as plain data (the panel turns it into Swing nodes; tests read it as text).
 *
 * @param label the main text: a rule's title, a hint's message, a guide point
 * @param detail grey text after it: a count, where a hint is ("OrderService.java:21"), the guide's file
 * @param kind set on a rule's group row
 * @param hint set on a finding: a double-click opens its code
 * @param guideItem set on a point of the review guide: the row has a tick box
 * @param note an explanation rather than something to open or tick ("Why it matters: …", "Finding the risk hints…")
 */
data class HintsRow(
    val label: String,
    val detail: String = "",
    val kind: HintKind? = null,
    val hint: Hint? = null,
    val guideItem: GuideItem? = null,
    val note: Boolean = false,
    val children: List<HintsRow> = emptyList(),
)

/** Where a double-click on a hint goes. */
sealed interface HintTarget {
    /**
     * A changed member: opened where it is now, found by its signature (a deleted one shows its diff instead), then
     * [lineOffset] lines further down: where the hint is inside it, e.g. an empty catch.
     */
    data class Member(val review: FileReview, val member: ChangedMember, val lineOffset: Int = 0) : HintTarget

    /** A line of a file (0-based); a hint on a whole file opens its top. */
    data class Line(val path: Path, val line: Int) : HintTarget

    /** Code or a file only the base has: there is nothing to open on the branch, so its diff is shown. */
    data class Diff(val review: FileReview) : HintTarget
}

/**
 * The Hints tab's tree: the risk hints grouped by rule, in the rules' order, each group with why it matters; a rule's
 * hints on methods that got the same edit ([groups]) as one row with them under it; then the team's review guide, its
 * points as tick boxes under their headings.
 */
object HintsTree {

    fun build(hints: List<Hint>?, hintError: String?, guide: ReviewGuide?, groups: List<EditGroup> = emptyList()): List<HintsRow> {
        val rows = ArrayList<HintsRow>()
        when {
            hintError != null -> rows += HintsRow("Couldn't find the risk hints", hintError, note = true)
            hints == null -> rows += HintsRow("Finding the risk hints…", "waits until IntelliJ has finished indexing, to count callers", note = true)
            hints.isEmpty() -> rows += HintsRow("No risk hints", "none of the ${HintKind.entries.size} rules found anything in the changed main code", note = true)
            else -> {
                val names = fileNames(hints.map(::file))
                for (kind in HintKind.entries) {
                    val found = hints.filter { it.kind == kind }
                    if (found.isEmpty()) continue
                    val why = HintsRow("Why it matters: ${kind.why}", note = true)
                    val findings = HintGroups.collapse(found, groups).map { row ->
                        val group = row.group ?: return@map hintRow(row.hints.single(), names)
                        HintsRow(sameEditTitle(row.hints, group), children = row.hints.map { hintRow(it, names) })
                    }
                    rows += HintsRow(kind.title, "${found.size}", kind = kind, children = listOf(why) + findings)
                }
            }
        }
        rows += guideRow(guide)
        return rows
    }

    private fun hintRow(hint: Hint, names: Map<String, String>) = HintsRow(hint.text, where(hint, names), hint = hint)

    /** "Same edit in 2 methods (1 with other names or values): removed `@Transactional`": the methods are the hints' own. */
    private fun sameEditTitle(hints: List<Hint>, group: EditGroup): String {
        val otherNames = hints.count { hint -> group.members.any { it.member.key == hint.member?.key && !it.identical } }
        return "${EditGroup.title(hints.size, otherNames, group.noun)}: ${group.summary}"
    }

    /** The tab's first line, e.g. "5 risk hints · checklist 2 of 7 ticked". */
    fun header(hints: List<Hint>?, hintError: String?, guide: ReviewGuide?, ticked: Int): String {
        val found = when {
            hintError != null -> "Couldn't find the risk hints"
            hints == null -> "Finding the risk hints…"
            hints.isEmpty() -> "No risk hints"
            else -> "${hints.size} ${if (hints.size == 1) "risk hint" else "risk hints"}"
        }
        val checklist = when {
            guide == null -> "no review guide"
            guide.items.isEmpty() -> "nothing to tick in ${guide.path}"
            else -> "checklist $ticked of ${guide.items.size} ticked"
        }
        return "$found · $checklist"
    }

    /**
     * The tree as indented text, "[x] " / "[ ] " before a guide point, " · detail" after a row that has one. [ticked]
     * tells whether a point (by its key) is ticked.
     */
    fun lines(rows: List<HintsRow>, ticked: (String) -> Boolean = { false }): List<String> {
        val out = ArrayList<String>()
        fun visit(row: HintsRow, depth: Int) {
            val box = row.guideItem?.let { if (ticked(it.key)) "[x] " else "[ ] " }.orEmpty()
            val detail = row.detail.takeIf(String::isNotEmpty)?.let { " · $it" }.orEmpty()
            out += "  ".repeat(depth) + box + row.label + detail
            row.children.forEach { visit(it, depth + 1) }
        }
        rows.forEach { visit(it, 0) }
        return out
    }

    /** Where a double-click on [hint] goes, given the repository's top folder [root] and the branch's [map]. */
    fun target(hint: Hint, root: Path, map: ChangeMap): HintTarget {
        val review = map.files.firstOrNull { it.file.path == hint.path }
        return when {
            review != null && hint.member != null -> {
                val offset = if (hint.line != null && hint.member.line != null) hint.line - hint.member.line else 0
                HintTarget.Member(review, hint.member, offset)
            }
            review != null && (review.file.status == FileChangeStatus.DELETED || (hint.line == null && hint.baseLine != null)) -> HintTarget.Diff(review)
            else -> HintTarget.Line(root.resolve(hint.path), hint.line ?: 0)
        }
    }

    /**
     * How each path is named in the tree: its file name, unless another path has the same one (two modules'
     * application.yaml). Then its folders up to the first one that differs, e.g. "dolphinscheduler-master/…/application.yaml".
     */
    private fun fileNames(paths: List<String>): Map<String, String> {
        val names = HashMap<String, String>()
        for (same in paths.distinct().groupBy { it.substringAfterLast('/') }.values) {
            val folders = same.associateWith { it.split('/').dropLast(1) }
            for (path in same) {
                val mine = folders.getValue(path)
                val firstDifferent = same.filter { it != path }.minOfOrNull { other -> commonStart(mine, folders.getValue(other)) }
                val shown = if (firstDifferent == null) 0 else minOf(firstDifferent + 1, mine.size)
                names[path] = (mine.take(shown) + listOfNotNull("…".takeIf { shown < mine.size && shown > 0 }) + path.substringAfterLast('/')).joinToString("/")
            }
        }
        return names
    }

    /** How many leading folders [a] and [b] share. */
    private fun commonStart(a: List<String>, b: List<String>): Int {
        var i = 0
        while (i < a.size && i < b.size && a[i] == b[i]) i++
        return i
    }

    /** The file [hint] gives a line of: for code only the base has, the one it was in there. Git calls a file renamed when half of it is the same. */
    private fun file(hint: Hint): String = if (hint.line == null && hint.baseLine != null) hint.basePath else hint.path

    /** "OrderService.java:21"; for code only the base has, "OrderService.java, line 12 on the base"; else the file name. */
    private fun where(hint: Hint, names: Map<String, String>): String {
        val name = names[file(hint)] ?: file(hint).substringAfterLast('/')
        return when {
            hint.line != null -> "$name:${hint.line + 1}"
            hint.baseLine != null -> "$name, line ${hint.baseLine + 1} on the base"
            else -> name
        }
    }

    private fun guideRow(guide: ReviewGuide?): HintsRow {
        if (guide == null) {
            return HintsRow("No review guide", "add ${ReviewGuides.PATHS.joinToString(" or ")} to the repository to get a checklist here", note = true)
        }
        val items = guide.items
        if (items.isEmpty()) return HintsRow("Review guide", "${guide.path} · no list items to tick")
        fun point(item: GuideItem): HintsRow = HintsRow(item.text, guideItem = item, children = item.children.map(::point))
        val children = guide.sections.flatMap { section ->
            val points = section.items.map(::point)
            if (section.heading == null) points else listOf(HintsRow(section.heading, children = points))
        }
        return HintsRow("Review guide", "${guide.path} · ${items.size} to tick", children = children)
    }
}
