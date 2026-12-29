package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.RuntimeExceptionWithAttachments
import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.settings.CompareSettings
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import io.github.ravivarmachaluvadi.reviewbuddy.hints.CallerCount
import io.github.ravivarmachaluvadi.reviewbuddy.hints.Hint
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintKind
import java.io.File
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * What one refresh of the tool window does, in order, on a real git repository: the change map first (the Overview shows
 * it at once), then the risk hints, then the flows, whose effort score counts the hints, then the callers of each changed
 * method for the gutter markers. Runs off the UI thread, as the tool window does.
 */
class ReviewStepsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    override fun runInDispatchThread() = false

    private lateinit var repo: File

    override fun setUp() {
        super.setUp()
        repo = FileUtil.createTempDirectory("review-buddy-steps", null, false)
        git("init", "-q", "-b", "master")
        git("config", "user.name", "Review Buddy Test")
        git("config", "user.email", "test@example.invalid")
        git("config", "core.autocrlf", "false")
        git("config", "commit.gpgsign", "false")
        write("src/main/java/shop/Prices.java", "package shop;\npublic class Prices {\n    long price() { return 1; }\n}\n")
        write("src/main/resources/application.yml", "server:\n  port: 8080\n")
        commitAll("base")
        git("checkout", "-q", "-b", "feature/prices")
        write("src/main/java/shop/Prices.java", "package shop;\npublic class Prices {\n    long price() { return 2; }\n}\n")
        write("src/main/resources/application.yml", "server:\n  port: 8080\nprices:\n  currency: EUR\n")
        commitAll("prices")
    }

    override fun tearDown() {
        try {
            FileUtil.delete(repo)
        } finally {
            super.tearDown()
        }
    }

    fun testTheChangeMapComesFirstThenTheHintsThenFlowsThatCountThemThenTheCallersThenTheTests() {
        val shown = ArrayList<ReviewSnapshot>()
        ReviewSteps(project).run(repo.toPath(), null) { shown += it }

        val steps = shown.map { it as ReviewSnapshot.Ready }
        assertEquals("map, then hints, then flows, then callers, then tests", 5, steps.size)
        assertEquals(listOf(null, null, null, null, null), steps.map { it.hintError })

        assertNull("the Overview doesn't wait for the hints", steps[0].hints)
        assertNull(steps[0].flows)

        assertEquals(listOf(HintKind.CONFIG_KEY), steps[1].hints?.map { it.kind })
        assertNull("the flows come last: they wait for indexing", steps[1].flows)

        val effort = steps[2].flows!!.effort
        assertSame(steps[1].hints, steps[2].hints)
        assertTrue(effort.breakdown, "+ 1 risk hint × 1 =" in effort.breakdown)
        assertNull("callers are counted last", steps[2].callers)

        // The repository isn't the open test project, so Prices.price() can't be counted there: it says so, it isn't 0
        assertEquals(mapOf("shop.Prices#price()" to null as CallerCount?), steps[3].callers)
        assertNull(steps[3].callerError)
        assertSame(steps[2].flows, steps[3].flows)
        assertSame(steps[2].hints, steps[3].hints)

        // The same for its tests: "not found in the open project", never "no test"
        assertEquals(listOf(null, null, null, null), steps.take(4).map { it.tests })
        assertEquals(mapOf("shop.Prices#price()" to null), steps[4].tests?.methods)
        assertSame(steps[3].callers, steps[4].callers)
    }

    /** Phase 7a: failing to find the tests leaves every other tab its data, and that tab says why. */
    fun testWhenFindingTheTestsFailsEverythingElseStillComes() {
        val shown = ArrayList<ReviewSnapshot>()
        ReviewSteps(project, findTests = { _, _ -> throw IllegalStateException("tests") }).run(repo.toPath(), null) { shown += it }

        val last = shown.last() as ReviewSnapshot.Ready
        assertEquals("IllegalStateException: tests", last.testsError)
        assertNull(last.tests)
        assertNotNull(last.flows)
        assertNotNull(last.callers)
    }

    /** Phase 4g-2: the repository's "Compare with" setting reaches the comparison, and a missing branch says what to do. */
    fun testComparesWithTheBranchTheRepositorysSettingNames() {
        val settings = project.service<CompareSettings>()
        git("branch", "develop", "master")
        try {
            settings.setCompareWith(repo.toPath(), "develop")
            val shown = ArrayList<ReviewSnapshot>()
            ReviewSteps(project).run(repo.toPath(), null) { shown += it }
            assertEquals("develop", (shown.first() as ReviewSnapshot.Ready).map.diff.base)

            settings.setCompareWith(repo.toPath(), "release")
            val missing = ArrayList<ReviewSnapshot>()
            ReviewSteps(project).run(repo.toPath(), null) { missing += it }
            assertEquals(
                listOf(ReviewSnapshot.Message("No branch release found (the \"Compare with\" setting)", "Pick another branch in \"Compare with\", or Automatic.")),
                missing,
            )
        } finally {
            settings.setCompareWith(repo.toPath(), null)
        }
    }

    /** The counts only feed the gutter markers: failing to count them leaves every tab its data, and the markers say why. */
    fun testWhenCountingTheCallersFailsEverythingElseStillComes() {
        val shown = ArrayList<ReviewSnapshot>()
        ReviewSteps(project, countCallers = { throw IllegalStateException("callers") }).run(repo.toPath(), null) { shown += it }

        val last = shown.last() as ReviewSnapshot.Ready
        assertEquals(5, shown.size)
        assertEquals("IllegalStateException: callers", last.callerError)
        assertNull(last.callers)
        assertNotNull(last.flows)
        assertEquals(listOf(HintKind.CONFIG_KEY), last.hints?.map { it.kind })
    }

    /** A rule that fails doesn't take the flows down with it, and the score doesn't claim there were no hints. */
    fun testWhenFindingTheHintsFailsTheFlowsStillCome() {
        val shown = ArrayList<ReviewSnapshot>()
        ReviewSteps(project) { _, _ -> throw IllegalStateException("boom") }.run(repo.toPath(), null) { shown += it }

        val last = shown.last() as ReviewSnapshot.Ready
        assertEquals("the reason only: the Hints tab says what failed", "IllegalStateException: boom", last.hintError)
        assertNull(last.hints)
        assertTrue(last.flows!!.effort.breakdown, "+ risk hints not counted =" in last.flows.effort.breakdown)
    }

    /** The tour file is extra: failing to read it leaves the tour without notes, and every tab still gets its data. */
    fun testWhenReadingTheTourFileFailsEverythingElseStillComes() {
        val shown = ArrayList<ReviewSnapshot>()
        ReviewSteps(project, readTour = { _, _ -> throw IllegalStateException("tour") }).run(repo.toPath(), null) { shown += it }

        val last = shown.last() as ReviewSnapshot.Ready
        assertEquals(5, shown.size)
        assertNull(last.tour)
        assertEquals(listOf(HintKind.CONFIG_KEY), last.hints?.map { it.kind })
        assertNotNull(last.flows)
    }

    // ---- IntelliJ's index still stale after an outside checkout (phase 4g-4) ----

    /** Files IntelliJ never indexed are indexed before the first search. Hints that search nothing don't wait for that. */
    fun testMissingFilesAreIndexedBeforeTheFirstSearch() {
        fun order(): String {
            val order = ArrayList<String>()
            ReviewSteps(project, indexMissing = { assertEquals(repo.toPath(), it); order += "index" }).run(repo.toPath(), null) { shown ->
                val ready = shown as ReviewSnapshot.Ready
                order += if (ready.tests != null) "tests" else if (ready.callers != null) "callers" else if (ready.flows != null) "flows" else if (ready.hints != null) "hints" else "map"
            }
            return order.joinToString(" ")
        }
        assertEquals("map hints index flows callers tests", order())
        write("src/main/java/shop/Labels.java", "package shop;\npublic class Labels {\n    public String a(String q) { return q; }\n}\n")
        commitAll("labels")
        git("checkout", "-q", "-b", "feature/signature")
        CompareSettings.getInstance(project).setCompareWith(repo.toPath(), "feature/prices")
        write("src/main/java/shop/Labels.java", "package shop;\npublic class Labels {\n    public String a(String q, int n) { return q; }\n}\n")
        commitAll("a number")
        assertEquals("map index hints index flows callers tests", order())
        CompareSettings.getInstance(project).setCompareWith(repo.toPath(), null)
    }

    /** What IntelliJ threw in 4h-1's `runIde` when the index still held a file's old version. */
    private fun staleIndex() = RuntimeExceptionWithAttachments("PSI and index do not match.\nPlease report the problem to JetBrains with the files attached")

    /** The flows step hits a stale index once: the repository is read again, the flows are found on the second try. */
    fun testAStaleIndexWhileFindingTheFlowsIsReadAgainAndTriedOnceMore() {
        val tries = AtomicInteger()
        val rereads = ArrayList<Path>()
        val shown = ArrayList<ReviewSnapshot>()
        ReviewSteps(
            project,
            rereadAll = { rereads.add(it) },
            findFlows = { map, counted, total, root ->
                if (tries.incrementAndGet() == 1) throw staleIndex()
                FlowBuilder(project).build(map, counted, total, root)
            },
        ).run(repo.toPath(), null) { shown += it }

        val last = shown.last() as ReviewSnapshot.Ready
        assertNull(last.flowError)
        assertNotNull(last.flows)
        assertEquals("tries", 2, tries.get())
        assertEquals("read again before the second try", listOf(repo.toPath()), rereads)
    }

    /** Stale on the second try too: the error shows, as before, after exactly 2 tries. */
    fun testAStaleIndexTwiceIsShown() {
        val tries = AtomicInteger()
        val shown = ArrayList<ReviewSnapshot>()
        ReviewSteps(project, rereadAll = {}, findFlows = { _, _, _, _ -> tries.incrementAndGet(); throw staleIndex() })
            .run(repo.toPath(), null) { shown += it }

        val last = shown.last() as ReviewSnapshot.Ready
        assertEquals("Couldn't find the flows: PSI and index do not match.\nPlease report the problem to JetBrains with the files attached", last.flowError)
        assertEquals("tries", 2, tries.get())
    }

    /** The falsifying check: any other failure is shown at once, with nothing read again. */
    fun testOtherFailuresAreNotTriedAgain() {
        val tries = AtomicInteger()
        val rereads = ArrayList<Path>()
        val shown = ArrayList<ReviewSnapshot>()
        ReviewSteps(project, rereadAll = { rereads.add(it) }, findFlows = { _, _, _, _ -> tries.incrementAndGet(); throw IllegalStateException("boom") })
            .run(repo.toPath(), null) { shown += it }

        assertEquals("Couldn't find the flows: boom", (shown.last() as ReviewSnapshot.Ready).flowError)
        assertEquals("tries", 1, tries.get())
        assertEquals(emptyList<Path>(), rereads)
    }

    /**
     * The caller count read the same stale files in 4h-1 ("counting the callers failed"): tried once more too. Here the
     * error comes wrapped in another, as code between the search and IntelliJ may wrap it: the cause counts too.
     */
    fun testAStaleIndexWhileCountingTheCallersIsReadAgainAndTriedOnceMore() {
        val tries = AtomicInteger()
        val rereads = ArrayList<Path>()
        val shown = ArrayList<ReviewSnapshot>()
        ReviewSteps(
            project,
            countCallers = {
                if (tries.incrementAndGet() == 1) throw IllegalStateException("counting failed", staleIndex())
                mapOf("shop.Prices#price()" to null)
            },
            rereadAll = { rereads.add(it) },
        ).run(repo.toPath(), null) { shown += it }

        val last = shown.last() as ReviewSnapshot.Ready
        assertNull(last.callerError)
        assertEquals(mapOf("shop.Prices#price()" to null as CallerCount?), last.callers)
        assertEquals(listOf(repo.toPath()), rereads)
    }

    /** The hint rules read the same files: tried once more too. */
    fun testAStaleIndexWhileFindingTheHintsIsReadAgainAndTriedOnceMore() {
        val tries = AtomicInteger()
        val rereads = ArrayList<Path>()
        val shown = ArrayList<ReviewSnapshot>()
        ReviewSteps(project, rereadAll = { rereads.add(it) }) { _, _ -> if (tries.incrementAndGet() == 1) throw staleIndex() else emptyList() }
            .run(repo.toPath(), null) { shown += it }

        val last = shown.last() as ReviewSnapshot.Ready
        assertNull(last.hintError)
        assertEquals(emptyList<Hint>(), last.hints)
        assertEquals(listOf(repo.toPath()), rereads)
    }

    private fun write(path: String, text: String) {
        val file = File(repo, path)
        file.parentFile.mkdirs()
        file.writeText(text)
    }

    private fun commitAll(message: String) {
        git("add", "-A")
        git("commit", "-q", "-m", message)
    }

    private fun git(vararg args: String) {
        val process = ProcessBuilder(listOf("git") + args).directory(repo).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue("git ${args.joinToString(" ")} timed out", process.waitFor(30, TimeUnit.SECONDS))
        assertEquals("git ${args.joinToString(" ")} failed: $output", 0, process.exitValue())
    }

    /**
     * Phase 4f-2a: the query hints are found before the flows, so they can only name their endpoints once the flows are
     * found: the snapshot after the flows carries hints that do.
     */
    fun testQueryHintsNameTheirEndpointsOnceTheFlowsAreFound() {
        // The Java code is in the open project (the flows search it); the mapper XML is added on the branch
        myFixture.addFileToProject("shop/OrderMapper.java", "package shop;\npublic interface OrderMapper {\n    int markPaid(long id);\n}\n")
        myFixture.addFileToProject(
            "shop/OrderController.java",
            "package shop;\nimport org.springframework.web.bind.annotation.*;\n@RestController\npublic class OrderController {\n" +
                "    private OrderMapper mapper;\n    @PostMapping(\"/orders/{id}/pay\") public void pay(long id) { mapper.markPaid(id); }\n}\n",
        )
        write("src/main/resources/mapper/OrderMapper.xml", "<mapper namespace=\"shop.OrderMapper\">\n    <update id=\"markPaid\">update orders set paid = 1</update>\n</mapper>\n")
        commitAll("mapper")

        val shown = ArrayList<ReviewSnapshot>()
        ReviewSteps(project).run(repo.toPath(), null) { shown += it }
        val steps = shown.map { it as ReviewSnapshot.Ready }

        fun query(ready: ReviewSnapshot.Ready) = ready.hints!!.single { it.kind == HintKind.REPOSITORY_QUERY }.text
        assertEquals("OrderMapper.xml: update markPaid added", query(steps[1]))
        assertEquals("OrderMapper.xml: update markPaid added · used by POST /orders/{id}/pay", query(steps[2]))
        assertSame("the callers step keeps them", steps[2].hints, steps[3].hints)
    }

    /** Phase 4d: a rule's hints on two methods that got the same edit count once in the effort, which says so. */
    fun testTheEffortCountsARulesHintsOnOneSameEditOnce() {
        git("checkout", "-q", "master")
        fun labels(trim: String) = "package shop;\npublic class Labels {\n    String a(String q) {\n$trim        return q;\n    }\n" +
            "    String b(String q) {\n$trim        return q;\n    }\n}\n"
        write("src/main/java/shop/Labels.java", labels("        q = q.trim();\n"))
        commitAll("labels")
        git("checkout", "-q", "-b", "feature/labels")
        write("src/main/java/shop/Labels.java", labels(""))
        commitAll("stop trimming")

        val shown = ArrayList<ReviewSnapshot>()
        ReviewSteps(project) { _, map ->
            map.files.flatMap { file -> file.members.map { Hint(HintKind.TRANSACTIONAL, "${it.signature}: @Transactional removed", file.file.path, it.line, member = it) } }
        }.run(repo.toPath(), null) { shown += it }

        val ready = shown.last() as ReviewSnapshot.Ready
        assertEquals(listOf(2), ready.map.sameEdits.map { it.members.size })
        val breakdown = ready.flows!!.effort.breakdown
        assertTrue(breakdown, "0 main-code methods × 1 + 0 test methods × 0.25 + 1 same-edit group of 2 methods (1 + 1 × 0.1) +" in breakdown)
        assertTrue(breakdown, "+ 1 risk hint × 1 (2 found; a rule's hints on one same edit count once) =" in breakdown)
    }
}
