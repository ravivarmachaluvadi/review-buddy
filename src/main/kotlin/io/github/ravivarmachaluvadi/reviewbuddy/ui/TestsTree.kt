package io.github.ravivarmachaluvadi.reviewbuddy.ui

import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowMap
import io.github.ravivarmachaluvadi.reviewbuddy.graph.changedKeys
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowText
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MethodNode
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingSection
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.byKey
import io.github.ravivarmachaluvadi.reviewbuddy.testing.MethodTests
import io.github.ravivarmachaluvadi.reviewbuddy.testing.TestMap

/**
 * One row of the "What to test" tab's tree, as plain data (the panel turns it into Swing nodes; tests read it as text).
 *
 * @param detail grey text after the label: what was found for a method, how many of a flow's have no test
 * @param review the changed file a method's or a point's row opens, with its [member]
 * @param line on a point's row, the 0-based line it is about
 * @param test on a test's row, what it opens
 * @param again on a method's row, it already stands under a flow above: its details start folded, and aren't copied again
 * @param untested on a method's row, no test was found that reaches it: drawn so that it stands out
 */
data class TestsRow(
    val label: String,
    val detail: String = "",
    val kind: Kind,
    val review: FileReview? = null,
    val member: ChangedMember? = null,
    val line: Int? = null,
    val test: MethodNode? = null,
    val untested: Boolean = false,
    val again: Boolean = false,
    val children: List<TestsRow> = emptyList(),
) {
    /** [NOTE]: nothing to open ("and 2 more"). */
    enum class Kind { FLOW, METHOD, POINT, TEST, NOTE }
}

/**
 * The "What to test" tab's tree (phase 7a): per flow its changed methods, those no test was found for first and else in the
 * order of the flow, each with what a test should try and the nearest tests that reach it. A method on several flows is
 * under each of them, as in the Flows tab, with its details open only under the first. Then the changed methods on no flow.
 */
object TestsTree {

    private const val TESTS_SHOWN = 5

    /** [flows] is null when finding them failed: the methods then stand in one list. */
    fun build(map: ChangeMap, flows: FlowMap?, tests: TestMap): List<TestsRow> {
        val shown = HashSet<String>()
        val members = map.files.flatMap { file -> file.members.map { file to it } }.byKey { it.second }

        fun group(title: String, keys: Collection<String>): TestsRow? {
            val here = keys.filter { it in tests.methods && it in members }
            if (here.isEmpty()) return null
            val rows = here.map { key -> members.getValue(key).let { (file, member) -> method(file, member, tests, again = !shown.add(key)) } }
            val known = here.mapNotNull { tests.methods[it] }
            val detail = if (known.isEmpty()) "" else "${known.count { !it.found }} of ${known.size} without a test found"
            return TestsRow(title, detail, TestsRow.Kind.FLOW, children = rows.sortedBy { !it.untested })
        }

        if (flows == null) return listOfNotNull(group("Changed methods", tests.methods.keys))
        val onFlows = flows.flows.map { it to it.root.changedKeys() }
        val placed = onFlows.flatMap { it.second }.toSet()
        return onFlows.mapNotNull { (flow, keys) -> group(flow.entryPoint.label, keys) } +
            listOfNotNull(group(ReadingSection.NO_FLOW.title, tests.methods.keys - placed))
    }

    private fun method(file: FileReview, member: ChangedMember, tests: TestMap, again: Boolean): TestsRow {
        val found = tests.methods[member.key]
        val points = tests.points[member.key].orEmpty().map { TestsRow(it.text, kind = TestsRow.Kind.POINT, review = file, member = member, line = it.line) }
        val all = found?.tests.orEmpty()
        // One left over is shown rather than counted
        val shown = if (all.size <= TESTS_SHOWN + 1) all else all.take(TESTS_SHOWN)
        val testRows = shown.map { TestsRow(it.display, kind = TestsRow.Kind.TEST, test = it) }
        val more = if (all.size > shown.size) listOf(TestsRow("and ${all.size - shown.size} more", kind = TestsRow.Kind.NOTE)) else emptyList()
        return TestsRow(
            FlowText.describe(member), words(found), TestsRow.Kind.METHOD, file, member,
            untested = found != null && !found.found, again = again, children = points + testRows + more,
        )
    }

    /** What the reviewer reads after a method's name. Never "not tested": the search can't see everything. */
    private fun words(found: MethodTests?): String = when {
        found == null -> "not found in the open project"
        !found.found -> "no test found that reaches it" + if (found.cut) " (the search stopped at its limit)" else ""
        else -> {
            val one = found.tests.size == 1
            val tests = if (one) "1 test" else "${found.tests.size} tests"
            val between = found.steps - 1
            if (between == 0) "$tests ${if (one) "calls" else "call"} it"
            else "$tests ${if (one) "reaches" else "reach"} it, through $between other ${if (between == 1) "method" else "methods"}"
        }
    }

    /** The tab's first line, each method counted once. */
    fun title(map: ChangeMap, tests: TestMap): String {
        val known = tests.methods.values.filterNotNull()
        val without = known.count { !it.found }
        val queries = map.files.any { file -> file.members.any { it.isStatement && it.key in tests.methods } }
        val what = "changed ${if (known.size == 1) "method" else "methods"}" + if (queries) " and queries" else ""
        val missing = tests.methods.size - known.size
        return listOfNotNull(
            when {
                tests.methods.isEmpty() -> "No changed method to test"
                known.isEmpty() -> null
                without == 0 -> "A test was found for the ${known.size} $what"
                else -> "$without of ${known.size} $what: no test found that reaches ${if (without == 1) "it" else "them"}"
            },
            "$missing not found in the open project".takeIf { missing > 0 },
        ).joinToString(" · ")
    }

    /** The tree as indented text, " · detail" after a row that has one; the details of a method that stands [TestsRow.again] left out. */
    fun lines(rows: List<TestsRow>): List<String> {
        val out = ArrayList<String>()
        fun visit(row: TestsRow, depth: Int) {
            out += "  ".repeat(depth) + row.label + row.detail.takeIf(String::isNotEmpty)?.let { " · $it" }.orEmpty()
            if (!row.again) row.children.forEach { visit(it, depth + 1) }
        }
        rows.forEach { visit(it, 0) }
        return out
    }
}
