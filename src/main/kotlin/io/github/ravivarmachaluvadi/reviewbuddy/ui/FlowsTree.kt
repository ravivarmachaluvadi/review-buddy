package io.github.ravivarmachaluvadi.reviewbuddy.ui

import io.github.ravivarmachaluvadi.reviewbuddy.changes.EditGroup
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ShortPath
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EffortScore
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPoint
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowMap
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowStep
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowText
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MethodNode
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingItem
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingSection
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingStep
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingSteps
import io.github.ravivarmachaluvadi.reviewbuddy.graph.RemovedCall
import io.github.ravivarmachaluvadi.reviewbuddy.graph.UnlinkedSend
import io.github.ravivarmachaluvadi.reviewbuddy.graph.withoutSimpleCalls
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType

/**
 * One row of the Flows tab's tree, as plain data (the panel turns it into Swing nodes; tests read it as text).
 *
 * @param label the main text: "POST /orders", "OrderService.placeOrder(Order, String)", "Order.setTotal", "Tests", or a
 *   same-edit group's title
 * @param detail grey text after it: "5 changed", "Modified", "outside this project", why a change is on no flow, or what
 *   a same-edit group's edit is
 * @param item the changed member a Reviewed tick applies to; null means the row has no tick box of its own
 * @param order the row's step in the reading order, from 1 (a group's members carry the group's)
 * @param method the method the row opens (a flow opens its entry point's method); null for a section
 * @param entryPoint set on a flow's row
 * @param group set on a same-edit group's row: its tick box ticks the members under it
 * @param lead on a group's row, the member it opens: the first with the group's own edit
 * @param removed set on a "no longer calls" row: the call the changed member above it no longer makes (its [method] is
 *   the method called)
 * @param file set on a row that only holds a file's changes in "Not on any flow" or "Tests": its path. No tick box
 * @param send a message to no listener that is known (phase 7c)
 * @param boundary what changes on the way into the step, when a reason for it is known: "starts a transaction: @Transactional on the method"
 * @param changes on the row of "Not on any flow" or "Tests", how many changes are under it
 */
data class FlowsRow(
    val label: String,
    val detail: String,
    val item: ReadingItem? = null,
    val order: Int? = null,
    val method: MethodNode? = null,
    val entryPoint: EntryPoint? = null,
    val children: List<FlowsRow> = emptyList(),
    val group: EditGroup? = null,
    val lead: ReadingItem? = null,
    val removed: RemovedCall? = null,
    val file: String? = null,
    val changes: Int = 0,
    val send: UnlinkedSend? = null,
    val boundary: String? = null,
) {
    /** The members a tick box on this row ticks: its own, a group's members, or none (no tick box). */
    val tickKeys: List<String>
        get() = when {
            item != null -> listOf(item.member.key)
            group != null -> children.mapNotNull { it.item?.member?.key }
            else -> emptyList()
        }
}

/**
 * The Flows tab's tree: one node per flow (entry point → its method → steps → changed methods, with what they call),
 * then "Not on any flow" and "Tests". Every changed member gets a tick box and its step number in the reading order
 * ([ReadingSteps]). Simple calls (getters, setters, builder steps: see
 * [io.github.ravivarmachaluvadi.reviewbuddy.graph.TrivialCalls]) are left out unless [build] is asked to show them.
 *
 * Same-edit groups (phase 4d) are read once: a group gets a row of its own, with a tick box and every member under it
 * (each with the flow it's on). A flow whose only changes are members of groups (one group, or since phase 4f-2 several:
 * a controller method and its SQL statement, each changed like the others) folds into those rows, each standing where
 * the first such flow was, or right after the flow where the group's first member is read when that flow has
 * other changes too (it stays, its group member numbered as the group). Group members on no flow or in tests go under
 * the group's row; a group whose first member is in a section has its row there.
 *
 * Calls no longer made (phase 4e-2) come first under each changed member, wherever its row is: "no longer calls
 * ParameterUtils.handleEscapes · deleted on this branch". A method its Modified or Signature-changed caller didn't call
 * on the base says "new call".
 *
 * In "Not on any flow" and "Tests" the changes of one file are under a row with its name (phase 6a); a file's only change
 * there stands by itself, and a same-edit group, which can be in several files, comes after the file it is first met in.
 *
 * A step reached by a message says so (phase 7c), and a message sent to no listener that is known has a row of its own under
 * the step that sends it.
 *
 * An SQL step (phase 4f-2: a mapper XML statement, or a method written with `@Select`) says "SQL", and the panel draws
 * it with the statement icon ([isSql]).
 */
object FlowsTree {

    /** Marks a group's member whose edit differs from the group's in names or literal values only. */
    const val OTHER_NAMES = "other names or values"

    fun build(map: FlowMap, showSimpleCalls: Boolean = false, groups: List<EditGroup> = emptyList()): List<FlowsRow> {
        val steps = ReadingSteps.of(map, groups)
        val order = ReadingSteps.numbers(steps)
        val stepOf = steps.filter { it.group != null }.flatMap { step -> step.keys.map { it to step } }.toMap()

        /** "no longer calls" rows, first under a changed member; getters and setters only with the simple calls. */
        fun removedRows(calls: List<RemovedCall>?): List<FlowsRow> = calls.orEmpty()
            .filter { showSimpleCalls || !it.target.trivial }
            .map { call ->
                val detail = when {
                    call.deleted -> "deleted on this branch"
                    call.target.outsideProject -> "outside this project"
                    else -> ""
                }
                FlowsRow(call.target.display, detail, method = call.target, removed = call)
            }

        fun step(step: FlowStep): FlowsRow {
            val children = step.sends.map { FlowsRow(it.message.sends(), it.why, send = it) } + step.children.map(::step)
            val message = listOfNotNull(step.byMessage?.by(), step.boundary.shown).joinToString(" · ").ifEmpty { null }
            val item = step.change?.let { map.itemByKey[step.method.key] }
            val newCall = NEW_CALL.takeIf { step.newCall }
            val sql = SQL.takeIf { step.method.sql }
            return if (item != null) {
                val detail = listOfNotNull(item.member.kind.label, message, newCall, sql).joinToString(" · ")
                FlowsRow(FlowText.describe(item.member), detail, item, order[item.member.key], step.method, children = removedRows(step.removed) + children, boundary = step.boundary.full.takeIf { step.boundary.why.isNotEmpty() })
            } else {
                val detail = listOfNotNull(message, newCall, "outside this project".takeIf { step.method.outsideProject }, sql).joinToString(" · ")
                FlowsRow(step.method.display, detail, method = step.method, children = children, boundary = step.boundary.full.takeIf { step.boundary.why.isNotEmpty() })
            }
        }

        fun changedKeys(row: FlowsRow): Set<String> = setOfNotNull(row.item?.member?.key) + row.children.flatMap(::changedKeys)

        fun groupRow(step: ReadingStep): FlowsRow {
            val group = step.group!!
            val members = step.items.map { item ->
                val where = when (item.section) {
                    ReadingSection.FLOW -> item.flow
                    ReadingSection.NO_FLOW -> listOfNotNull(item.section.title, item.note).joinToString(": ")
                    ReadingSection.TESTS -> null
                }
                val detail = listOfNotNull(item.member.kind.label, OTHER_NAMES.takeUnless { step.identical(item) }, where).joinToString(" · ")
                FlowsRow(FlowText.describe(item.member), detail, item, children = removedRows(map.removedCalls[item.member.key]))
            }
            return FlowsRow(group.title, group.summary, order = order[step.lead.member.key], children = members, group = group, lead = step.lead)
        }

        val placed = HashSet<ReadingStep>()
        val rows = ArrayList<FlowsRow>()
        for (flow in map.flows) {
            val root = step(if (showSimpleCalls) flow.root else flow.root.withoutSimpleCalls())
            val keys = changedKeys(root)
            // Every change on it is a group's member (phase 4f-2: a controller method and its query): it folds into the rows
            // of those groups, in the order the flow reaches them
            val covering = keys.map { stepOf[it] }
            if (keys.isNotEmpty() && covering.all { it != null }) {
                covering.filterNotNull().distinct().forEach { if (placed.add(it)) rows += groupRow(it) }
                continue
            }
            rows += FlowsRow(flow.entryPoint.label, "${keys.size} changed", method = flow.root.method, entryPoint = flow.entryPoint, children = listOf(root))
            // A group first read on this flow, which has other changes too: its row comes right after it
            steps.filter { it.group != null && it !in placed && it.keys.any(keys::contains) }.forEach {
                placed += it
                rows += groupRow(it)
            }
        }
        for (section in listOf(ReadingSection.NO_FLOW, ReadingSection.TESTS)) {
            val children = ArrayList<FlowsRow>()
            var changed = 0
            val byFile = map.readingOrder.filter { it.section == section }.groupBy { it.path }
            val sameName = byFile.keys.groupBy(::fileName).filterValues { it.size > 1 }.values.flatten().let(ShortPath::all)
            for ((path, items) in byFile) {
                val own = ArrayList<FlowsRow>()
                val groupRows = ArrayList<FlowsRow>()
                for (item in items) {
                    val group = stepOf[item.member.key]
                    if (group == null) {
                        // "Deleted" already says why a deleted member is on no flow
                        val note = item.note?.takeUnless { item.member.kind == ChangeKind.DELETED }
                        own += FlowsRow(
                            FlowText.describe(item.member),
                            listOfNotNull(item.member.kind.label, note).joinToString(" · "),
                            item,
                            order[item.member.key],
                            children = removedRows(map.removedCalls[item.member.key]),
                        )
                    } else if (placed.add(group)) {
                        groupRows += groupRow(group)
                        changed += group.items.size
                    }
                }
                changed += own.size
                if (own.size > 1) {
                    val detail = listOfNotNull("${own.size} changed", sameName[path]?.place).joinToString(" · ")
                    children += FlowsRow(fileName(path), detail, children = own, file = path)
                } else {
                    children += own
                }
                children += groupRows
            }
            if (children.isNotEmpty()) rows += FlowsRow(section.title, "$changed changed", children = children, changes = changed)
        }
        return rows
    }

    /** `OrderService`, but `OrderMapper.xml`. */
    private fun fileName(path: String): String = path.substringAfterLast('/').removeSuffix(".java")

    /** What a piece of a changed member's row is, so the panel can draw each in its own style. */
    enum class PieceKind { ORDER, OUTDATED, LABEL, DETAIL }

    data class Piece(val text: String, val kind: PieceKind)

    /**
     * A changed member's row, left to right: its number, "changed since you ticked it" when the tick no longer holds, the
     * name and the change. The mark goes in front of the name: after it, a long signature pushed it out of a narrow tool
     * window.
     */
    fun pieces(row: FlowsRow, outdated: Boolean): List<Piece> = listOfNotNull(
        row.order?.let { Piece("$it. ", PieceKind.ORDER) },
        Piece("$OUTDATED_MARK · ", PieceKind.OUTDATED).takeIf { outdated },
        Piece(row.label, PieceKind.LABEL),
        Piece("  ${row.detail}", PieceKind.DETAIL).takeIf { row.detail.isNotEmpty() },
    )

    const val OUTDATED_MARK = "changed since you ticked it"

    /** Before the method on a row for a call the changed member above it no longer makes (phase 4e-2). */
    const val NO_LONGER_CALLS = "no longer calls"

    /** After a method its Modified or Signature-changed caller didn't call on the base. */
    const val NEW_CALL = "new call"

    /** After an SQL step: a statement of a mapper XML file, or a mapper method written with `@Select` and its siblings. */
    const val SQL = "SQL"

    /**
     * Whether the panel draws a step's or a changed member's [row] as SQL (the statement icon, phase 4f-2b): an SQL step
     * on a flow, changed or not, or a changed statement wherever its row is. A flow's row and a "no longer calls" row
     * have icons of their own.
     */
    fun isSql(row: FlowsRow): Boolean = row.method?.sql == true || row.item?.member?.type == MemberType.STATEMENT

    /**
     * The whole tab as plain text for "Copy as Text": which branch against which base, the effort and progress, the
     * score's working, a blank line, then the tree, with "changed since you ticked it" where a tick no longer holds.
     */
    fun text(
        what: String,
        effort: EffortScore,
        progress: String,
        rows: List<FlowsRow>,
        ticked: (String) -> Boolean,
        outdated: (String) -> Boolean,
    ): String {
        val header = listOf("Review Buddy: $what", "Effort ${effort.score} of 5 · $progress", effort.breakdown, "")
        return (header + lines(rows, outdated, ticked)).joinToString("\n")
    }

    /**
     * The tree as indented text, "[x] " / "[ ] " before a row with a tick box, and " · changed since you ticked it"
     * after one whose tick no longer holds. A same-edit group's box is ticked when all its members are; its edit follows
     * its title after a colon. [ticked] comes last, so `lines(rows) { key -> … }` means the ticks.
     */
    fun lines(rows: List<FlowsRow>, outdated: (String) -> Boolean = { false }, ticked: (String) -> Boolean = { false }): List<String> {
        val out = ArrayList<String>()
        fun visit(row: FlowsRow, depth: Int) {
            val keys = row.tickKeys
            val box = if (keys.isEmpty()) "" else if (keys.all(ticked)) "[x] " else "[ ] "
            val number = row.order?.let { "$it. " }.orEmpty()
            val detail = row.detail.takeIf(String::isNotEmpty)?.let { if (row.group != null) ": $it" else " · $it" }.orEmpty()
            val stale = if (keys.any(outdated)) " · changed since you ticked it" else ""
            val removed = if (row.removed != null) "$NO_LONGER_CALLS " else ""
            out += "  ".repeat(depth) + box + number + removed + row.label + detail + stale
            row.children.forEach { visit(it, depth + 1) }
        }
        rows.forEach { visit(it, 0) }
        return out
    }
}
