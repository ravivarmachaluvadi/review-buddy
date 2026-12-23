package io.github.ravivarmachaluvadi.reviewbuddy.eval

import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.EditGroup
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMapBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.changes.OverviewText
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ShortPath
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiffService
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Effort
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EffortScore
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintGroups
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintEngine
import io.github.ravivarmachaluvadi.reviewbuddy.psi.CallRef
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import java.io.File
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * A check on real code: runs the Overview's own code on public pull requests downloaded with
 * `scripts/fetch-public-pr.ps1`, and writes what the Overview would show, and the risk hints, to `<folder>-report.txt`
 * beside each one.
 *
 * Not a regular test: it does nothing unless given the folders, so the normal `./gradlew test` doesn't need them.
 * `./gradlew test --tests '*PublicPrReport*' --rerun -PevalRepos="<folder>;<folder>"`
 *
 * The one thing it asserts is the header's counts against git's own `--stat` line, the check that matters most.
 * Everything else (Mechanical labels, groups, hand counts) is judged by a person from the report.
 */
class PublicPrReportTest : LightJavaCodeInsightFixtureTestCase() {

    override fun runInDispatchThread() = false

    fun testWriteReports() {
        val folders = System.getProperty("reviewbuddy.evalRepos").orEmpty().split(';').map(String::trim).filter(String::isNotEmpty)
        if (folders.isEmpty()) {
            println("PublicPrReportTest: no -PevalRepos given, nothing to report")
            return
        }
        val mismatches = folders.mapNotNull { report(File(it)) }
        assertEquals("the header's counts must equal git diff --stat", emptyList<String>(), mismatches)
    }

    /** The score as phase 4c worked it out, every changed method (and, since 4f-1, SQL statement) on its own. */
    private fun ungroupedEffort(map: ChangeMap, hints: Int): EffortScore {
        val counted = map.files.flatMap { f -> f.members.filter { (it.isMethod || it.isStatement) && it.kind != ChangeKind.MECHANICAL }.map { ImportanceGroups.isTestPath(f.file.path) to it } }
        val (tests, main) = counted.partition { it.first }
        return Effort.score(
            main.count { it.second.isMethod }, tests.size, main.count { it.second.kind == ChangeKind.SIGNATURE_CHANGED }, 0, hints,
            statements = main.count { it.second.isStatement },
        )
    }

    /** Writes the report; returns a description of the mismatch if the counts differ from git's. */
    private fun report(repo: File): String? {
        val root = repo.toPath()
        val (first, firstTimes) = timedRun(root)
        val (_, warmTimes) = timedRun(root)
        val diff = first.diff
        val gitStat = git(repo, "diff", "--stat", "${diff.mergeBase}...${diff.head}").trim().lines().last().trim()
        val ours = OverviewText.counts(first)
        val hintsStarted = System.nanoTime()
        val hints = HintEngine(project).build(root, first)
        val hintsMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - hintsStarted)

        val text = buildString {
            appendLine("== ${repo.name}: ${diff.branch} vs ${diff.base}")
            appendLine("Header:")
            listOf(OverviewText.title(diff), ours, OverviewText.methodCounts(first)).forEach { appendLine("  $it") }
            appendLine("git diff --stat: $gitStat   ${if (gitStat == ours) "EQUAL" else "DIFFERENT"}")
            appendLine("Refresh time: first ${firstTimes.describe()}; again ${warmTimes.describe()}")
            appendLine("Java files compared: ${first.files.count { it.isJava }} of ${first.files.size}")
            // Flows need the project imported with its build, which these folders aren't, so they count 0 here
            val counted = HintGroups.collapse(hints, first.sameEdits).size
            appendLine("Effort, without flows: ${Effort.of(first, flows = 0, hints = counted, hintsFound = hints.size).breakdown}")
            appendLine("Effort, without flows, same edits not grouped (before 4d): ${ungroupedEffort(first, hints.size).breakdown}")
            appendLine()
            appendLine("Same edits: ${first.sameEdits.size} ${if (first.sameEdits.size == 1) "group" else "groups"} (+ identical, ~ other names)")
            first.sameEdits.forEach { group ->
                appendLine("  ${group.title}${if (group.test) " [tests]" else ""}: ${group.summary}")
                group.members.forEach { appendLine("    ${if (it.identical) "+" else "~"} ${it.path.substringAfterLast('/')} ${it.member.signature}") }
            }
            appendLine()
            callChanges(repo, first).forEach(::appendLine)
            appendLine()
            appendLine("Groups: " + first.files.groupingBy { it.group.title }.eachCount().entries.joinToString(", ") { "${it.key} ${it.value}" })
            appendLine()
            // Phase 4g-3: only when two changed files would otherwise look alike, so other reports stay as they were
            val alike = first.files.map { it.file.path }.groupBy { ShortPath.of(it) }.values.filter { it.size > 1 }
            if (alike.isNotEmpty()) {
                appendLine("Same-name files, told apart (as rows show them):")
                alike.flatten().forEach { path -> appendLine("  ${first.shortPaths.getValue(path).text}   ($path)") }
                appendLine()
            }
            appendLine("Members by kind: " + first.files.flatMap { it.members }.groupingBy { "${it.type}/${it.kind}" }.eachCount().toSortedMap())
            appendLine()
            appendLine("Mechanical members (check each by eye):")
            first.files.forEach { f ->
                f.members.filter { it.kind == ChangeKind.MECHANICAL }.forEach { appendLine("  ${f.file.path}  ${it.signature}  base line ${it.baseLine?.plus(1)} -> ${it.line?.plus(1)}") }
            }
            appendLine("Mechanical files: " + first.files.filter { it.mechanical }.joinToString(", ") { it.file.path }.ifEmpty { "none" })
            appendLine()
            // The clone isn't the test's project, so caller counts read "not counted" here; runIde shows them
            appendLine("Hints: ${hints.size} in $hintsMs ms (check each by eye)")
            hints.groupBy { it.kind }.forEach { (kind, found) ->
                appendLine("  ${kind.title} (${found.size}):")
                found.forEach { appendLine("    ${it.path}${(it.line ?: it.baseLine)?.let { line -> ":${line + 1}" } ?: ""}  ${it.text}") }
            }
            val rows = HintGroups.collapse(hints, first.sameEdits)
            appendLine("Hint rows, a rule's hints on one same edit as one (as the Hints tab shows them): ${rows.size}")
            rows.forEach { row ->
                appendLine("  ${row.hints.first().kind.title}: " + (row.group?.let { "${EditGroup.title(row.hints.size, row.hints.count { h -> it.members.any { m -> m.member.key == h.member?.key && !m.identical } }, it.noun)} (${row.hints.size} hints)" } ?: row.hints.single().text))
            }
            appendLine()
            appendLine("Files, in Overview order (then the Methods column):")
            val grouped = first.sameEdits.flatMap { group -> group.members.map { it.member.key } }.toSet()
            first.files.sortedWith(compareBy({ it.group.ordinal }, { it.file.path })).forEach { f ->
                val change = if (f.mechanical) "Mechanical" else f.file.status.label
                appendLine("[${f.group.title}] ${f.file.path}  $change +${f.file.insertions} -${f.file.deletions}  · ${OverviewText.methods(f, grouped)}")
                f.members.forEach { m ->
                    val owner = m.classFqn.substringAfterLast('.')
                    val name = if (m.type == MemberType.CLASS) "class $owner" else "$owner.${m.signature}"
                    appendLine("    ${m.kind.label.padEnd(17)} $name   (line ${(m.line ?: m.baseLine)?.plus(1)}${if (m.line == null) " on base" else ""})")
                }
            }
        }
        val out = File(repo.parentFile, "${repo.name}-report.txt")
        out.writeText(text)
        println(text.lines().take(10).joinToString("\n") + "\n  ... full report: $out\n")
        return if (gitStat == ours) null else "${repo.name}: ours '$ours', git '$gitStat'"
    }

    /**
     * Phase 4e-2's calls no longer made ("-") and new ones ("+"), per changed method, as the text gives them. The IDE
     * matches each to the project's methods; here a call counts only when its class is named like one of the repository's
     * main-code .java files on either side (the clone isn't this test's project), and "(deleted)" when the branch deleted
     * a method of that class and name.
     */
    private fun callChanges(repo: File, map: ChangeMap): List<String> {
        val diff = map.diff
        val classes = listOf(diff.mergeBase, diff.head).flatMap { git(repo, "ls-tree", "-r", "--name-only", it).lines() }
            .filter { it.endsWith(".java") && !ImportanceGroups.isTestPath(it) }
            .map { it.substringAfterLast('/').removeSuffix(".java") }
            .toSet()
        val deleted = map.files.flatMap { it.members }.filter { it.isMethod && it.kind == ChangeKind.DELETED }
            .map { "${it.classFqn.substringAfterLast('.')}.${if (it.type == MemberType.CONSTRUCTOR) CallRef.NEW else it.name}" }
            .toSet()
        fun shown(calls: List<CallRef>) = calls.filter { it.owner in classes }
        fun label(call: CallRef) = call.display + if ("${call.owner}.${call.name}" in deleted) " (deleted)" else ""

        val lines = ArrayList<String>()
        map.files.forEach { file ->
            file.calls.forEach { (key, change) ->
                val removed = shown(change.removed)
                val added = shown(change.added)
                if (removed.isEmpty() && added.isEmpty()) return@forEach
                val member = file.members.first { it.key == key }
                val tests = if (ImportanceGroups.isTestPath(file.file.path)) " [tests]" else ""
                lines += "  ${member.classFqn.substringAfterLast('.')}.${member.signature}$tests  " +
                    (removed.map { "- ${label(it)}" } + added.map { "+ ${it.display}" }).joinToString(", ")
            }
        }
        val losing = lines.count { "  - " in it || ", - " in it }
        return listOf("Call changes (classes named like the repository's main .java files): ${lines.size} methods, $losing losing a call") + lines
    }

    private data class Times(val compareMs: Long, val buildMs: Long) {
        fun describe() = "${compareMs + buildMs} ms (git file list $compareMs ms, reading and comparing the files $buildMs ms)"
    }

    private fun timedRun(root: Path): Pair<ChangeMap, Times> {
        val t0 = System.nanoTime()
        val diff = project.service<BranchDiffService>().compare(root) as BranchDiff
        val t1 = System.nanoTime()
        val map = ChangeMapBuilder.build(project, root, diff)
        val t2 = System.nanoTime()
        return map to Times(TimeUnit.NANOSECONDS.toMillis(t1 - t0), TimeUnit.NANOSECONDS.toMillis(t2 - t1))
    }

    private fun git(repo: File, vararg args: String): String {
        val process = ProcessBuilder(listOf("git") + args).directory(repo).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(60, TimeUnit.SECONDS))
        return output
    }
}
