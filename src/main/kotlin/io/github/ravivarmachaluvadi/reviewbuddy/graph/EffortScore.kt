package io.github.ravivarmachaluvadi.reviewbuddy.graph

import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.EditGroup
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind

/** How much reviewing a branch takes, 1 (a few minutes) to 5 (set aside an afternoon), with how it was worked out. */
data class EffortScore(val score: Int, val points: Double, val breakdown: String)

/** A same-edit group as the score sees it: how many methods (or SQL statements), and whether they are test methods. */
data class SameEditCount(val methods: Int, val test: Boolean, val statements: Boolean = false)

/**
 * Plain arithmetic on counts, no AI. Each changed method in main code is a point. A test method is a quarter of one:
 * on real pull requests tests were two thirds of the changed methods but take far less reading. A signature change
 * counts again, because callers may break. Each multi-step flow adds 2: a path from an entry point through other methods
 * to a change is another thing to follow. A flow whose only change is its own entry method adds nothing, because that
 * method is already counted (apache/dolphinscheduler #18919: 23 such endpoints made a small change score 5 of 5). Each
 * risk hint adds 1: it is one more thing to check (a migration, a new outbound call, a public signature others call).
 *
 * The same edit made in many methods (phase 4d, [io.github.ravivarmachaluvadi.reviewbuddy.changes.SameEdits]) is read once:
 * the group counts as its first method plus a tenth of one for each other method (#18919: 21 controller methods lost the
 * same line). A rule's hints on one such group count as one hint.
 *
 * A changed SQL statement of a mapper XML file (phase 4f-1) is a point, like a main-code method, on a line of its own so
 * the working says what it counted; one in a test folder counts as a test method. Statements with the same edit are a
 * group like methods.
 *
 * Multi-step flows whose changes are all members of the same same-edit groups (phase 4f-2: #18919's endpoints, each
 * reaching a controller method and a query changed like the others) count as one flow.
 */
object Effort {

    private const val MAIN = 1.0
    private const val TEST = 0.25
    private const val STATEMENT = 1.0
    private const val SIGNATURE = 1.0
    private const val FLOW = 2.0
    private const val HINT = 1.0

    /** What each method of a same-edit group after the first adds, as a share of a method of its kind. */
    private const val SAME_EDIT_OTHER = 0.1

    /** The Flows tab's header has room for about this many. */
    private const val GROUPS_LISTED = 10

    /** Upper bound of points for scores 1 to 4; anything above the last is a 5. */
    private val bands = listOf(5.0, 15.0, 35.0, 70.0)

    /**
     * [mainMethods] and [testMethods] leave out the methods in [groups]. [hints] null means the risk hints couldn't be
     * found: the working says so rather than counting none. [hintsFound] is how many were found before a rule's hints on
     * one same edit were counted as one; the working names it when it differs from [hints]. [statements] are the changed
     * SQL statements in main code, outside [groups]: their line shows only when there are some. [flowsFound] is how many
     * multi-step flows there were before flows made of the same edits were counted as one (phase 4f rule 4); the working
     * names it when it differs from [flows].
     */
    fun score(
        mainMethods: Int,
        testMethods: Int,
        signatureChanges: Int,
        flows: Int,
        hints: Int? = 0,
        groups: List<SameEditCount> = emptyList(),
        hintsFound: Int? = hints,
        statements: Int = 0,
        flowsFound: Int = flows,
    ): EffortScore {
        val sum = mainMethods * MAIN + testMethods * TEST + statements * STATEMENT + groups.sumOf(::groupPoints) + signatureChanges * SIGNATURE + flows * FLOW + (hints ?: 0) * HINT
        // Tenths and quarters: rounded, so 1 + 20 × 0.1 shows as 3, not 3.0000000000000004
        val points = Math.round(sum * 1000) / 1000.0
        val index = bands.indexOfFirst { points <= it }.let { if (it < 0) bands.size else it }
        val band = when (index) {
            0 -> "up to ${number(bands[0])} points"
            bands.size -> "over ${number(bands.last())} points"
            else -> "over ${number(bands[index - 1])}, up to ${number(bands[index])} points"
        }
        val hintText = when {
            hints == null -> "risk hints not counted"
            hintsFound != null && hintsFound != hints -> "${count(hints, "risk hint")} × ${number(HINT)} ($hintsFound found; a rule's hints on one same edit count once)"
            else -> "${count(hints, "risk hint")} × ${number(HINT)}"
        }
        val flowText = "${count(flows, "multi-step flow")} × ${number(FLOW)}" +
            if (flowsFound != flows) " ($flowsFound found; flows with the same edits count once)" else ""
        val breakdown = "${count(mainMethods, "main-code method")} × ${number(MAIN)} + ${count(testMethods, "test method")} × ${number(TEST)} + " +
            (if (statements > 0) "${count(statements, "SQL statement")} × ${number(STATEMENT)} + " else "") +
            groupText(groups) +
            "${count(signatureChanges, "signature change")} × ${number(SIGNATURE)} + $flowText + " +
            hintText + " = " +
            "${number(points)} ${if (points == 1.0) "point" else "points"} → ${index + 1} of 5 ($band)"
        return EffortScore(index + 1, points, breakdown)
    }

    /**
     * Counts the changed methods and constructors in [map], and the changed SQL statements (whitespace-only changes left
     * out; a same-edit group's members as their group), and scores them with [flows] and [hints] ([hintsFound]: see
     * [score]).
     */
    fun of(map: ChangeMap, flows: Int, hints: Int? = 0, hintsFound: Int? = hints, flowsFound: Int = flows): EffortScore {
        val grouped = map.sameEdits.flatMap { group -> group.members.map { it.member.key } }.toSet()
        val counted = map.files.flatMap { file -> file.members.map { ImportanceGroups.isTestPath(file.file.path) to it } }
            .filter { (_, member) -> (member.isMethod || member.isStatement) && member.kind != ChangeKind.MECHANICAL }
        val (tests, main) = counted.partition { (isTest, _) -> isTest }
        return score(
            mainMethods = main.count { (_, member) -> member.isMethod && member.key !in grouped },
            testMethods = tests.count { (_, member) -> member.key !in grouped },
            signatureChanges = main.count { (_, member) -> member.kind == ChangeKind.SIGNATURE_CHANGED },
            flows = flows,
            hints = hints,
            groups = map.sameEdits.map { SameEditCount(it.members.size, it.test, it.statements) },
            hintsFound = hintsFound,
            statements = main.count { (_, member) -> member.isStatement && member.key !in grouped },
            flowsFound = flowsFound,
        )
    }

    private fun groupPoints(group: SameEditCount): Double = (if (group.test) TEST else MAIN) * (1 + (group.methods - 1) * SAME_EDIT_OTHER)

    /**
     * "1 same-edit group of 21 methods (1 + 20 × 0.1) + ", "2 same-edit groups of 21 and 5 methods (…, …) + ", with
     * statements "of 20 methods and 13 statements", or nothing. Past [GROUPS_LISTED] (phase 7j) their sizes and sum stand for the list.
     */
    private fun groupText(groups: List<SameEditCount>): String {
        if (groups.isEmpty()) return ""
        val nouns = groups.map { EditGroup.noun(it.statements) }
        val oneNoun = nouns.distinct().size == 1
        if (groups.size > GROUPS_LISTED) {
            val sizes = groups.map { it.methods }.let { if (it.min() == it.max()) "${it.min()}" else "${it.min()} to ${it.max()}" }
            val points = number(Math.round(groups.sumOf(::groupPoints) * 1000) / 1000.0)
            return "${groups.size} same-edit groups of $sizes ${nouns.distinct().joinToString(" or ")} ($points together: 1 for a group's first ${if (oneNoun) nouns[0].removeSuffix("s") else "one"}, " +
                "${number(SAME_EDIT_OTHER)} for each other one, a quarter of that in tests) + "
        }
        val sizes = groups.mapIndexed { i, group -> if (oneNoun) group.methods.toString() else "${group.methods} ${nouns[i]}" }
        val listed = (if (sizes.size == 1) sizes[0] else sizes.dropLast(1).joinToString(", ") + " and " + sizes.last()) + if (oneNoun) " ${nouns[0]}" else ""
        val working = groups.joinToString(", ") { group ->
            val tenths = "1 + ${group.methods - 1} × ${number(SAME_EDIT_OTHER)}"
            if (group.test) "${number(TEST)} × ($tenths)" else tenths
        }
        return "${count(groups.size, "same-edit group")} of $listed ($working) + "
    }

    private fun count(n: Int, word: String) = "$n ${if (n == 1) word else "${word}s"}"

    private fun number(value: Double): String = if (value % 1.0 == 0.0) value.toLong().toString() else value.toString()
}
