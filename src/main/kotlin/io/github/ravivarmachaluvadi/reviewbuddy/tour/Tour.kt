package io.github.ravivarmachaluvadi.reviewbuddy.tour

import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.EditGroup
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingItem
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ShortPath
import io.github.ravivarmachaluvadi.reviewbuddy.review.Tickable
import io.github.ravivarmachaluvadi.reviewbuddy.diff.CompareScope
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowMap
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowText
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingSection
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingSteps
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember

/**
 * One stop of the tour: a changed member from the reading order, a same-edit group read once (phase 4d), or a changed
 * file that has no member to stop at (a mapper XML, a config file).
 *
 * @param key the member's key, or `file:<path>` for a whole file; notes and the current step are kept by it. A group's
 *   step goes by its first member with the group's own edit ([member]), which it opens
 * @param path the file, relative to the repository
 * @param member null for a whole file
 * @param title "OrderService.placeOrder(Order, String)", the file's path, or the group's "Same edit in 20 methods…"
 * @param change "Modified", "Signature changed"…; for a whole file its git status
 * @param where "POST /orders" (its flow), "Not on any flow: …" with the reason, "Tests", "Other files: Config & migrations";
 *   for a group what its edit is ("removed `…`")
 * @param note the author's note on it (on a group's step, on [member]), if any
 * @param group set on a same-edit group's step
 * @param items a group's members, in the group's order, listed under its step
 * @param moreNotes notes the author left on a group's other members: shown on its step, kept as they are
 */
data class TourStep(
    val key: String,
    val path: String,
    val member: ChangedMember?,
    val title: String,
    val change: String,
    val where: String,
    val note: TourNote?,
    val group: EditGroup? = null,
    val items: List<ReadingItem> = emptyList(),
    val moreNotes: List<TourNote> = emptyList(),
    val place: ShortPath? = null,
) {
    /** A whole file's name and place, told apart from same-name files ([ChangeMap.shortPaths]) when the tour set it. */
    val short: ShortPath get() = place ?: ShortPath.of(path)

    /** What the step's Reviewed tick covers: the group's members, or the step itself. */
    val tickKeys: List<String> get() = if (group == null) listOf(key) else items.map { it.member.key }

    /** Every note on the step: its own, then those on a group's other members. */
    val notes: List<TourNote> get() = listOfNotNull(note) + moreNotes

    /** False for a group's member whose edit differs from the group's in names or literal values. */
    fun identical(item: ReadingItem): Boolean = group?.members?.firstOrNull { it.member.key == item.member.key }?.identical ?: true
}

/**
 * The branch's changes in the order to read them, with the author's notes.
 *
 * @param about the author's note on the whole branch ("" when none)
 * @param unmatched notes that match no step, e.g. on a method renamed since: kept and shown, never dropped
 * @param base the branch compared with, for "no changes compared with master"
 * @param part only a part of the branch is shown (phase 7b): then [unmatched] notes are on the rest of it, not lost
 */
data class Tour(val steps: List<TourStep>, val about: String, val unmatched: List<TourNote>, val base: String, val part: Boolean = false) {

    /** Notes on a step, a group's members' included (not counting [unmatched] or [about]). */
    val noteCount: Int get() = steps.sumOf { it.notes.size }

    /**
     * The notes to save after the author edits [step]'s note: every step's notes in step order, [text] in place of the
     * old one (an empty text removes it), then the notes that match no step, as they were. On a group's step the note is
     * its first member's ([TourStep.member]); notes on its other members stay as they were.
     */
    fun withNote(step: TourStep, text: String): TourNotes {
        val edited = text.trim()
        val notes = steps.flatMap { s ->
            val own = when {
                s.key != step.key -> s.note
                edited.isEmpty() -> null
                // A group's note is about its first member, so a reader of the file (or a step it lands on later) can tell
                else -> TourNote(s.path, s.member?.key, if (s.group != null && s.member != null) FlowText.describe(s.member) else s.title, edited)
            }
            listOfNotNull(own) + s.moreNotes
        }
        return TourNotes(about, notes + unmatched)
    }

    /** The notes to save after the author edits the note on the whole branch. */
    fun withAbout(text: String): TourNotes = TourNotes(text.trim(), steps.flatMap { it.notes } + unmatched)
}

/**
 * Builds the tour: the reading order the Flows tab numbers (flows first, then main-code changes on no flow, then tests),
 * then the changed files no step covers, most important group first (a mapper XML before a config file before a README).
 * Whitespace-only files and the tour files themselves are left out. Each note lands on the step with its member's key (a
 * note on a whole file, on that file's step).
 *
 * The members of a same-edit group (phase 4d) make one step, where the first of them is read ([ReadingSteps]); notes on
 * any of them land on it.
 */
object TourBuilder {

    fun build(map: ChangeMap, flows: FlowMap, notes: TourNotes): Tour {
        // Keys are written without spaces (`placeOrder(Order,String)`); a hand-written file may have them
        val memberNotes = notes.notes.filter { it.member != null }.associateBy { sameKey(it.member!!) }
        val fileNotes = notes.notes.filter { it.member == null }.associateBy { it.file }

        val steps = ArrayList<TourStep>()
        for (step in ReadingSteps.of(flows, map.sameEdits)) {
            val lead = step.lead
            val note = memberNotes[sameKey(lead.member.key)]
            val group = step.group
            steps += if (group == null) {
                TourStep(lead.member.key, lead.path, lead.member, FlowText.describe(lead.member), lead.member.kind.label, TourText.where(lead), note)
            } else {
                val others = step.items.filter { it !== lead }.mapNotNull { memberNotes[sameKey(it.member.key)] }
                TourStep(lead.member.key, lead.path, lead.member, group.title, lead.member.kind.label, group.summary, note, group, step.items, others)
            }
        }

        otherFiles(map, flows).forEach { review ->
            val path = review.file.path
            steps += TourStep(
                Tickable.fileKey(path), path, null, path, review.file.status.label, "Other files: ${review.group.title}", fileNotes[path],
                place = map.shortPaths[path],
            )
        }

        val used = steps.flatMap { it.notes }.toSet()
        return Tour(steps, notes.about, notes.notes.filter { it !in used }, map.diff.base, part = map.diff.scope != CompareScope.Branch)
    }

    /**
     * The changed files no reading-order step covers, most important group first: each is a step of its own. Whitespace-
     * only files and the tour files themselves are left out.
     */
    fun otherFiles(map: ChangeMap, flows: FlowMap): List<FileReview> {
        val covered = flows.readingOrder.map { it.path }.toSet()
        return map.files
            .filter { it.file.path !in covered && !it.mechanical && !TourFiles.isTourFile(it.file.path) }
            .sortedWith(compareBy({ it.group.ordinal }, { it.file.path }))
    }

    /** A member key without its spaces: `a.B#c(Order, String)` and `a.B#c(Order,String)` are the same member. */
    private fun sameKey(key: String): String = key.filterNot(Char::isWhitespace)
}

/** The Tour tab's texts, kept apart from Swing so tests can read them. */
object TourText {

    /**
     * "Tour of 15 steps · 2 reviewed · 4 notes from the author" before starting, "Step 3 of 15 · …" on a step. [reviewed]
     * is how many steps are ticked; null leaves it out.
     */
    fun header(tour: Tour, current: Int?, reviewed: Int? = null): String {
        if (tour.steps.isEmpty()) return "Nothing to tour: no changes compared with ${tour.base}"
        val steps = if (current == null) "Tour of ${tour.steps.size} ${if (tour.steps.size == 1) "step" else "steps"}" else "Step ${current + 1} of ${tour.steps.size}"
        val position = if (reviewed == null) steps else "$steps · $reviewed reviewed"
        val notes = when (tour.noteCount) {
            0 -> "no notes from the author"
            1 -> "1 note from the author"
            else -> "${tour.noteCount} notes from the author"
        }
        val lost = when {
            tour.unmatched.isEmpty() -> ""
            tour.part -> " · ${tour.unmatched.size} ${if (tour.unmatched.size == 1) "note" else "notes"} on other changes"
            tour.unmatched.size == 1 -> " · 1 note matches no step"
            else -> " · ${tour.unmatched.size} notes match no step"
        }
        return "$position · $notes$lost"
    }

    /** "3. OrderService.placeOrder(Order, String) · Modified · POST /orders": one line of the step list. */
    fun row(step: TourStep, number: Int): String = "$number. ${step.title} · ${step.change} · ${step.where}"

    /** Where a member is read: "POST /orders", "Not on any flow: …" with the reason, "Tests". */
    fun where(item: ReadingItem): String = when (item.section) {
        ReadingSection.FLOW -> item.flow ?: item.section.title
        ReadingSection.NO_FLOW -> listOfNotNull(item.section.title, item.note).joinToString(": ")
        ReadingSection.TESTS -> item.section.title
    }

    /** A group's member, listed under its step: "UsersController.activateUser(String) · Modified · other names or values · POST /users/activate". */
    fun memberRow(step: TourStep, item: ReadingItem): String =
        listOfNotNull(FlowText.describe(item.member), item.member.kind.label, OTHER_NAMES.takeUnless { step.identical(item) }, where(item)).joinToString(" · ")

    /** Marks a group's member whose edit has other names or literal values than the group's. */
    const val OTHER_NAMES = "other names or values"

    /** What the box above the list says about the step at [current]; before starting, how to start. */
    fun card(tour: Tour, current: Int?): List<String> {
        if (tour.steps.isEmpty()) return emptyList()
        val step = current?.let(tour.steps::getOrNull) ?: return listOf("Press Next to start, or double-click a step.")
        return listOf("${current + 1}. ${shortTitle(step)}", "${step.change} · ${step.where}", notes(step))
    }

    /** The step's note, then on a group's step the notes on its other members, each on a line of its own. */
    fun notes(step: TourStep): String {
        val lines = listOfNotNull(step.note?.let { "Author's note: ${it.text}" }) + step.moreNotes.map { "Author's note on ${it.label}: ${it.text}" }
        return lines.joinToString("\n").ifEmpty { "No note from the author on this step." }
    }

    /** What a step's row and box show: a member's title, a whole file by its short path (the full one is in the tooltip). */
    fun shortTitle(step: TourStep): String = if (step.member == null) step.short.text else step.title

    /** The heading over the notes no step has. */
    fun unmatched(tour: Tour): String = if (tour.part) "Notes on other changes of the branch" else "Notes that match no step"

    fun about(tour: Tour): String? = tour.about.takeIf(String::isNotBlank)?.let { "About this branch: $it" }

    fun uncommitted(path: String) = "Not committed yet: the reviewer sees the notes in the branch's last commit until you commit $path"

    fun unreadable(path: String, error: String) = "Couldn't read $path: $error"
}
