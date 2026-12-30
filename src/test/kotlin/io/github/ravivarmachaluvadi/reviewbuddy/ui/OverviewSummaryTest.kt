package io.github.ravivarmachaluvadi.reviewbuddy.ui

import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchCommit
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.CompareScope
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EffortScore
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPoint
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPointKind
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Flow
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowMap
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowStep
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MethodNode
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.file.Path

/** Phase 7f: the Overview's summary, as short labelled rows, and as the one line that stays when the section is closed. */
class OverviewSummaryTest {

    private fun method(classFqn: String, name: String, kind: ChangeKind = ChangeKind.MODIFIED, type: MemberType = MemberType.METHOD) =
        ChangedMember(type, classFqn, name, "$name()", "$classFqn#$name()", kind, 3, 3)

    private fun file(path: String, vararg members: ChangedMember, insertions: Int = 1, deletions: Int = 1, mapper: Boolean = false) = FileReview(
        ChangedFile(path, null, FileChangeStatus.MODIFIED, insertions, deletions, false), members.toList(), false,
        ImportanceGroups.classify(path, emptySet(), false), mapper = mapper,
    )

    private val main = file("src/main/java/shop/A.java", method("shop.A", "a"), method("shop.A", "b"), method("shop.A", "c", ChangeKind.MECHANICAL), insertions = 1200, deletions = 30)
    private val test = file("src/test/java/shop/ATest.java", method("shop.ATest", "a"), deletions = 0)
    private val mapper = file("src/main/resources/mapper/AMapper.xml", method("shop.AMapper", "find", type = MemberType.STATEMENT), mapper = true)

    private fun diff(vararg files: FileReview) = BranchDiff("feature/x", "master", "1a2b3c4d5e", files.map { it.file })

    private fun ready(diff: BranchDiff, vararg files: FileReview, flows: FlowMap? = FlowMap(emptyList(), emptyList(), EffortScore(1, 0.0, "")), error: String? = null) =
        ReviewSnapshot.Ready(Path.of("C:/x"), ChangeMap(diff, files.toList()), flows, flowError = error)

    private fun text(ready: ReviewSnapshot.Ready) = OverviewSummary.rows(ready).joinToString("\n") { "${it.label}: ${it.lines.joinToString(" | ")}" }

    @Test
    fun eachFactHasALabelOfItsOwn() {
        val commits = listOf(BranchCommit("aaa1111", "Escape LIKE"), BranchCommit("bbb2222", "Remove <b>dead</b> code"))
        assertEquals(
            """
            Branch: feature/x compared with master (branched at 1a2b3c4)
            Size: 3 files changed, 1202 insertions(+), 31 deletions(-)
            Methods: 3 changed in 2 classes: 2 in main code, 1 in tests | 1 more only reformatted
            SQL statements: 1 changed
            Reached from: No entry point reaches these changes
            Commits: 2 on this branch, newest first: | · Escape LIKE | · Remove <b>dead</b> code
            """.trimIndent(),
            text(ready(diff(main, test, mapper).copy(commits = commits), main, test, mapper)),
        )
    }

    /** Phase 7m: after what was found, what wasn't looked at. */
    @Test
    fun codeThatIsNotReadHasARow() {
        val flows = FlowMap(emptyList(), emptyList(), EffortScore(1, 0.0, ""), notRead = listOf("1 Kotlin file: calls and tests in it aren't found", "A.java has syntax errors"))
        assertEquals("Not read: 1 Kotlin file: calls and tests in it aren't found | A.java has syntax errors", text(ready(diff(main), main, flows = flows)).lines().last())
    }

    private fun flow(path: String?) = Flow(EntryPoint(EntryPointKind.HTTP, "GET /a"), FlowStep(MethodNode("shop.A#a()", "A.a", path, 3), null, emptyList()))

    private fun modules(files: List<String>, starts: List<String?>?): String {
        val changed = files.map { file(it) }.toTypedArray()
        val flows = starts?.let { all -> FlowMap(all.map(::flow), emptyList(), EffortScore(1, 0.0, "")) }
        return OverviewSummary.rows(ready(diff(*changed), *changed, flows = flows)).filter { it.label == "Modules" }.joinToString("\n") { it.lines.joinToString("\n") }
    }

    /** Phase 8g: a change in a shared module is met in modules its files don't name. */
    @Test
    fun theModulesTouchedAndTheOnesItsFlowsStartIn() {
        assertEquals(
            "Touches 2: shop-core, shop-rest\nIts flows start in 1 other: shop-app",
            modules(listOf("shop-rest/src/main/java/A.java", "shop-core/src/main/java/B.java", "shop-core/src/main/resources/b.yml"), listOf("c:/X/shop-app/src/main/java/C.java", "C:/x/shop-rest/src/main/java/A.java", "C:/x/shop-app/src/main/java/D.java")),
        )
        assertEquals("Touches 1: a\nIts flows start in 2 others: b, c", modules(listOf("a/src/A.java"), listOf("c:/X/c/src/C.java", "C:/x/b/src/B.java")))
        assertEquals("before the flows are there", "Touches 2: a, b", modules(listOf("b/src/B.java", "a/src/A.java"), null))
    }

    /** Tests, documents and scripts touch no module; what lies outside the repository isn't one of its. */
    @Test
    fun whatIsNoModule() {
        assertEquals("", modules(listOf("a/src/main/java/A.java", "a/src/main/java/B.java"), listOf("C:/x/a/src/main/java/A.java")))
        assertEquals("", modules(listOf("a/src/main/java/A.java", "b/src/test/java/BTest.java", "docs/read.md"), listOf(null, "C:/xy/b/src/main/java/B.java")))
        assertEquals("", modules(listOf("docs/read.md"), listOf("C:/x/a/src/main/java/A.java", "C:/x/b/src/main/java/B.java")))
    }

    @Test
    fun modulesOfOneName() {
        assertEquals("Touches 3: api/impl, core, web/impl", modules(listOf("api/impl/src/A.java", "web/impl/src/B.java", "core/src/C.java"), emptyList()))
        assertEquals("one is inside the other's folder", "Touches 2: a/impl, impl", modules(listOf("impl/src/A.java", "a/impl/src/B.java"), emptyList()))
        assertEquals("the repository's own code beside a module's", "Touches 2: tools, x", modules(listOf("src/main/java/A.java", "tools/src/B.java"), emptyList()))
    }

    @Test
    fun manyModulesAreCounted() = assertEquals(
        "Touches 6: m1, m2, m3, m4, m5 and 1 more\nIts flows start in 5 others: n1, n2, n3, n4, n5",
        modules((1..6).map { "m$it/src/A.java" }, (1..5).map { "C:/x/n$it/src/A.java" }),
    )

    /** One of each reads as one, and what isn't there has no row. */
    @Test
    fun oneMethodAndOneCommit() {
        val one = file("src/main/java/shop/B.java", method("shop.B", "b"))
        assertEquals(
            """
            Branch: feature/x compared with master (branched at 1a2b3c4)
            Size: 1 file changed, 1 insertion(+), 1 deletion(-)
            Methods: 1 changed in 1 class: 1 in main code, 0 in tests
            Reached from: Finding entry points…
            Commits: 1 on this branch: | · Escape LIKE
            """.trimIndent(),
            text(ready(diff(one).copy(commits = listOf(BranchCommit("aaa1111", "Escape LIKE"))), one, flows = null)),
        )
    }

    @Test
    fun noMethodAndOnlyReformattedOnes() {
        val yml = file("src/main/resources/application.yml")
        assertEquals("No Java methods changed", OverviewSummary.rows(ready(diff(yml), yml)).single { it.label == "Methods" }.lines.single())
        val spaces = file("src/main/java/shop/C.java", method("shop.C", "c", ChangeKind.MECHANICAL))
        assertEquals("None changed, 1 only reformatted", OverviewSummary.rows(ready(diff(spaces), spaces)).single { it.label == "Methods" }.lines.single())
    }

    /** More than ten commits are counted, and a shallow clone says that some may not be the branch's. */
    @Test
    fun manyCommitsAreCounted() {
        val commits = (1..12).map { BranchCommit("c$it", "Change $it") }
        val lines = OverviewSummary.rows(ready(diff(main).copy(commits = commits, shallow = true), main)).single { it.label == "Commits" }.lines
        assertEquals(listOf("12 on this branch, newest first:", "· Change 1"), lines.take(2))
        assertEquals(listOf("· Change 10", "and 2 more", "This clone is shallow: commits from before it was cut off may be listed too."), lines.takeLast(3))
    }

    /** Only a part of the branch (phase 7b): never labelled as the branch. */
    @Test
    fun aPartOfTheBranchIsNotCalledTheBranch() {
        val rows = OverviewSummary.rows(ready(diff(main).copy(scope = CompareScope.Uncommitted), main))
        assertEquals(SummaryRow("Shown", listOf("Not committed yet on feature/x, compared with the last commit (1a2b3c4)")), rows.first())
    }

    @Test
    fun anEmptyDiffSaysSoAndNothingElse() {
        assertEquals(
            "Branch: feature/x compared with master (branched at 1a2b3c4)\nSize: No changes compared with master",
            text(ready(diff())),
        )
        assertEquals("No changes compared with master", OverviewSummary.closed(ready(diff())))
    }

    @Test
    fun closedItStillShowsTheMostImportantNumbers() {
        assertEquals("3 files, +1202 −31 · 3 methods in 2 classes · 1 SQL statement · no entry point", OverviewSummary.closed(ready(diff(main, test, mapper), main, test, mapper)))
        val yml = file("src/main/resources/application.yml")
        assertEquals("1 file, +1 −1 · no Java methods · finding entry points…", OverviewSummary.closed(ready(diff(yml), yml, flows = null)))
        assertEquals("1 file, +1 −1 · no Java methods · Couldn't find the flows", OverviewSummary.closed(ready(diff(yml), yml, flows = null, error = "Couldn't find the flows")))
        val importing = ready(diff(yml), yml).copy(importing = true)
        assertEquals("during an import none is found yet", "1 file, +1 −1 · no Java methods · no entry point found yet", OverviewSummary.closed(importing))
    }
}
