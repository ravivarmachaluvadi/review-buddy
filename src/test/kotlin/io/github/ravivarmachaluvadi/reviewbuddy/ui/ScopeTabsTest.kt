package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.diff.contents.DocumentContent
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.diff.util.DiffUserDataKeys
import com.intellij.diff.util.Side
import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Pair
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.GitFolder
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMapBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.changes.OverviewText
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiffService
import io.github.ravivarmachaluvadi.reviewbuddy.diff.CompareScope
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Effort
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowMap
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingItem
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingSection
import io.github.ravivarmachaluvadi.reviewbuddy.review.ReviewState
import io.github.ravivarmachaluvadi.reviewbuddy.settings.CompareSettings
import io.github.ravivarmachaluvadi.reviewbuddy.tour.TourFiles
import io.github.ravivarmachaluvadi.reviewbuddy.tour.TourNote
import io.github.ravivarmachaluvadi.reviewbuddy.tour.TourNotes

/**
 * What the tabs, the diffs and the gutter do while only a part of the branch is shown (phase 7b), on a real repository: its
 * older commit changed total() on line 3, and a later one moved it down and changed it again.
 */
class ScopeTabsTest : BasePlatformTestCase() {

    private lateinit var repo: GitFolder
    private lateinit var model: BranchReviewModel
    private lateinit var older: String
    private val path = "src/shop/Prices.java"

    private val base = "package shop;\n\nclass Prices {\n    int total() {\n        return 1;\n    }\n}\n"
    private val inCommit = base.replace("return 1", "return 2")
    private val today = inCommit.replace("    int total() {\n", "    int fee() {\n        return 9;\n    }\n\n    int total() {\n").replace("return 2", "return 3")

    override fun setUp() {
        super.setUp()
        project.service<ReviewState>().loadState(ReviewState.Data())
        repo = GitFolder()
        repo.write(path, base)
        repo.write("notes.txt", "one\n")
        repo.commit("base")
        repo.git("checkout", "-q", "-b", "feature/x")
        repo.write(path, inCommit)
        repo.write("notes.txt", "one\ntwo\n")
        older = repo.commit("Total <b>is</b> 2")
        repo.write(path, today)
        repo.commit("Add a fee")
        model = BranchReviewModel(project)
        Disposer.register(testRootDisposable, model)
    }

    override fun tearDown() {
        try {
            CompareSettings.getInstance(project).setScope(repo.root, CompareScope.Branch)
            repo.delete()
        } finally {
            super.tearDown()
        }
    }

    /** The comparison with the real git side; the flows are only the changed members, on no flow. */
    private fun ready(scope: CompareScope): ReviewSnapshot.Ready {
        val map = com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread<ChangeMap> {
            ChangeMapBuilder.build(project, repo.root, project.service<BranchDiffService>().compare(repo.root, null, scope) as BranchDiff)
        }.let { future ->
            PlatformTestUtil.waitWithEventsDispatching("the comparison", { future.isDone }, 60)
            future.get()
        }
        val order = map.files.flatMap { file -> file.members.map { ReadingItem(it, file.file.path, ReadingSection.NO_FLOW, null, null) } }
        return ReviewSnapshot.Ready(repo.root, map, FlowMap(emptyList(), order, Effort.score(1, 0, 0, 0)))
    }

    private fun <T : javax.swing.JComponent> T.kept(): T = also { Disposer.register(testRootDisposable, it as com.intellij.openapi.Disposable) }

    private fun settled(ready: ReviewSnapshot.Ready) {
        model.showForTests(ready)
        PlatformTestUtil.waitWithEventsDispatching("the fingerprints", { !model.ticks.isBusy }, 60)
    }

    // ---- ticks ----

    private val total = "shop.Prices#total()"

    /** The rule: looking at one commit neither ticks nor clears what is ticked in the whole branch. */
    fun testATickOfTheWholeBranchIsNotTouchedByOneCommitOrTheOtherWayRound() {
        val branch = ready(CompareScope.Branch)
        settled(branch)
        model.ticks.tick(total)
        model.ticks.tick(Tick.FILE)
        settled(branch)
        assertTrue(model.ticks.isTicked(total))

        val commit = ready(CompareScope.Commit(older))
        settled(commit)
        assertFalse("not ticked in the commit", model.ticks.isTicked(total))
        settled(ready(CompareScope.Uncommitted))
        settled(branch)
        assertTrue("still ticked in the branch", model.ticks.isTicked(total))
        assertTrue("a file too: a commit that doesn't change it doesn't drop it", model.ticks.isTicked(Tick.FILE))

        model.ticks.untick(total)
        settled(commit)
        model.ticks.tick(total)
        settled(commit)
        settled(branch)
        assertFalse("ticked in the commit only", model.ticks.isTicked(total))
        settled(commit)
        assertTrue(model.ticks.isTicked(total))
    }

    /** A commit never changes, so an edit of the file on disk doesn't take a tick on it back. */
    fun testAnEditOnDiskDoesNotTouchATickInACommit() {
        val commit = ready(CompareScope.Commit(older))
        settled(commit)
        model.ticks.tick(Tick.FILE)
        settled(commit)
        repo.write("notes.txt", "something else\n")
        com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByIoFile(java.io.File(repo.dir, "notes.txt"))!!.refresh(false, false)
        settled(ready(CompareScope.Commit(older))) // a new comparison: every fingerprint is taken again
        assertTrue(model.ticks.isTicked(Tick.FILE))
        assertFalse(model.ticks.isOutdated(Tick.FILE))
    }

    private object Tick {
        const val FILE = "file:notes.txt"
    }

    fun testTheReviewGuidesTicksAreTheScopesOwnToo() {
        repo.write("REVIEW_GUIDE.md", "# Guide\n- Says why\n")
        val panel = HintsPanel(project, model) { _, _ -> }.kept()
        val key = io.github.ravivarmachaluvadi.reviewbuddy.hints.ReviewGuides.find(repo.root)!!.items.single().key
        model.showForTests(ready(CompareScope.Branch))
        panel.setTicked(key, true)
        model.showForTests(ready(CompareScope.Commit(older)))
        assertTrue(panel.title, "0 of 1 ticked" in panel.title)
        val header = com.intellij.util.ui.UIUtil.findComponentsOfType(panel, com.intellij.ui.components.JBLabel::class.java).joinToString { it.text.orEmpty() }
        assertTrue(header, "kept for feature/x (commit ${older.take(7)}) only" in header)
        model.showForTests(ready(CompareScope.Branch))
        assertTrue(panel.title, "1 of 1 ticked" in panel.title)
    }

    // ---- diff and editor ----

    private fun diffOf(ready: ReviewSnapshot.Ready, file: String = path, member: Boolean = true): SimpleDiffRequest {
        val review = ready.map.files.single { it.file.path == file }
        var shown: SimpleDiffRequest? = null
        CodeNavigator(project).diffRequest(ready, review, if (member) review.members.single { it.name == "total" } else null) { shown = it }
        PlatformTestUtil.waitWithEventsDispatching("the diff", { shown != null }, 60)
        return shown!!
    }

    private fun SimpleDiffRequest.texts() = contents.map { (it as DocumentContent).document.text }

    /** Both sides are the commit's own, at its own line: today's file has total() four lines further down, with another body. */
    fun testTheDiffOfACommitHasTheCommitsTextAndLine() {
        val request = diffOf(ready(CompareScope.Commit(older)))
        assertEquals(listOf(base, inCommit), request.texts())
        assertEquals(Pair.create(Side.RIGHT, 3), request.getUserData(DiffUserDataKeys.SCROLL_TO_LINE))
        val parent = repo.git("rev-parse", "$older^").take(7)
        assertEquals("Prices.java: $parent → ${older.take(7)}", request.title)
        assertEquals(listOf("before the commit ($parent)", "commit ${older.take(7)}"), request.contentTitles)
    }

    fun testTheDiffOfUncommittedWorkIsAgainstTheLastCommit() {
        repo.write(path, today.replace("return 3", "return 4"))
        val request = diffOf(ready(CompareScope.Uncommitted))
        assertEquals(listOf(today, today.replace("return 3", "return 4")), request.texts())
        assertEquals("Prices.java: last commit → your files", request.title)
        assertEquals(listOf("the last commit (${repo.git("rev-parse", "HEAD").take(7)})", "your file, not committed yet"), request.contentTitles)
    }

    /** Where a double-click goes: "editor <file>:<line>" or "diff <right line>". */
    private fun opened(ready: ReviewSnapshot.Ready, open: (CodeNavigator) -> Unit): String {
        val places = ArrayList<String>()
        project.service<ReviewDiffTab>().replaceTabsForTests(testRootDisposable, open = { file, _ -> places += "diff ${file.name}" }, close = {})
        val navigator = CodeNavigator(project) { descriptor, _ -> places += "editor ${descriptor.file.name}@${descriptor.offset}" }
        open(navigator)
        PlatformTestUtil.waitWithEventsDispatching("nothing opened for ${ready.map.diff.scope}", { places.isNotEmpty() && !navigator.isOpening }, 60)
        return places.single()
    }

    /** A hint's or a test point's line is the commit's; in today's file another line would light up. So the commit's diff opens. */
    fun testADoubleClickOpensTheCommitsDiffWhenTheFileIsDifferentToday() {
        val ready = ready(CompareScope.Commit(older))
        val review = ready.map.files.single { it.file.path == path }
        val member = review.members.single()
        val diff = "diff Prices.java: ${repo.git("rev-parse", "$older^").take(7)} → ${older.take(7)}"
        assertEquals(diff, opened(ready) { it.open(ready, review, member, lineOffset = 1) })
        assertEquals("a line without a method", diff, opened(ready) { it.openLine(ready, repo.root.resolve(path), 4) })
        val notes = ready.map.files.single { it.file.path == "notes.txt" }
        assertEquals("the file is as it was in the commit", "editor notes.txt@4", opened(ready) { it.openLine(ready, repo.root.resolve(notes.file.path), 1) })
        val newest = ready(CompareScope.Branch)
        assertEquals("the whole branch opens the editor, as before", "editor Prices.java@${today.indexOf("total()")}", opened(newest) { nav ->
            newest.map.files.single { it.file.path == path }.let { nav.open(newest, it, it.members.single { m -> m.name == "total" }) }
        })
    }

    /** The line inside the method: the diff is scrolled there, as the editor would be. */
    fun testTheDiffOpensAtTheLineAskedFor() {
        val ready = ready(CompareScope.Commit(older))
        val review = ready.map.files.single { it.file.path == path }
        var shown: SimpleDiffRequest? = null
        CodeNavigator(project).diffRequest(ready, review, review.members.single(), line = 4) { shown = it }
        PlatformTestUtil.waitWithEventsDispatching("the diff", { shown != null }, 60)
        assertEquals(Pair.create(Side.RIGHT, 4), shown!!.getUserData(DiffUserDataKeys.SCROLL_TO_LINE))
    }

    // ---- what the tabs say ----

    private fun bar(): ScopeBar = ScopeBar(javax.swing.JLabel("tab"), model, testRootDisposable)

    fun testEveryTabSaysWhatIsShownAndWhatCannotBe() {
        val bar = bar()
        model.showForTests(ready(CompareScope.Branch))
        assertEquals("the whole branch needs no line", emptyList<String>(), bar.lines)

        val commit = ready(CompareScope.Commit(older))
        model.showForTests(commit)
        assertEquals(
            listOf(
                "Only commit ${older.take(7)}: Total <b>is</b> 2",
                "1 file is different today, and IntelliJ knows only today's code. So callers and tests are today's, and flows can be missing: calls that are gone today " +
                    "aren't found, calls this commit didn't have aren't followed. Changes, hints and diffs are the commit's own.",
            ),
            bar.lines,
        )
        assertTrue("a subject from the repository is shown as text: ${bar.shownHtml}", "Total &lt;b&gt;is&lt;/b&gt; 2" in bar.shownHtml)
        model.showForTests(commit.copy(flows = commit.flows!!.copy(leftOut = 3)))
        assertTrue(bar.lines[1], "calls this commit didn't have aren't followed (3)." in bar.lines[1])

        val uncommitted = ready(CompareScope.Uncommitted)
        model.showForTests(uncommitted)
        val head = repo.git("rev-parse", "HEAD").take(7)
        assertEquals(listOf("Only what isn't committed yet: your files compared with the last commit ($head)"), bar.lines)
        model.showForTests(uncommitted.copy(editedSince = true))
        assertEquals("Files were edited since this comparison. Refresh shows them.", bar.lines[1])

        CompareSettings.getInstance(project).setScope(repo.root, CompareScope.Uncommitted)
        bar.wholeBranch()
        assertEquals(CompareScope.Branch, CompareSettings.getInstance(project).scope(repo.root))
    }

    /** Every tab of the tool window has the line, and "Flow from here" in the editor's menu still finds its panel in there. */
    fun testEachTabOfTheToolWindowHasTheLine() {
        val window = com.intellij.toolWindow.ToolWindowHeadlessManagerImpl.MockToolWindow(project)
        val service = project.service<BranchReviewModel>()
        service.showForTests(ready(CompareScope.Uncommitted))
        ReviewBuddyToolWindowFactory().createToolWindowContent(project, window)
        try {
            val tabs = window.contentManager.contents.toList()
            assertEquals(listOf("Overview", "Flows", "Diagram", "Hints", "What to test", "Tour", "Flow from here", "Entry points"), tabs.map { it.displayName })
            tabs.forEach { assertTrue(it.displayName, (it.component as ScopeBar).lines.first().startsWith("Only what isn't committed yet")) }
            assertNotNull(com.intellij.util.ui.UIUtil.findComponentOfType(tabs.single { it.displayName == ReviewBuddyToolWindowFactory.FROM_HERE_TAB }.component, FromHerePanel::class.java))
        } finally {
            window.contentManager.removeAllContents(true)
            service.showForTests(ReviewSnapshot.Comparing)
        }
    }

    /** The first commit and a merge: compared with what? */
    fun testTheFirstCommitAndAMergeSayWhatTheyAreComparedWith() {
        val first = repo.git("rev-list", "--max-parents=0", "HEAD")
        val diff = ready(CompareScope.Commit(first)).map.diff
        assertEquals("Only commit ${first.take(7)}: base (the first commit, everything in it is new)", OverviewText.scope(diff)[0])
        val merge = diff.copy(commit = diff.commit!!.copy(parents = 2), since = emptyMap())
        assertEquals(listOf("Only commit ${first.take(7)}: base (a merge, compared with the branch before it)"), OverviewText.scope(merge))
        // Seen on the demo in the real IDE: only the author's notes came later, and the line warned of missing flows
        val notes = mapOf("README.md" to null, ".reviewbuddy/tours/x.json" to null)
        assertEquals("notes have no callers", 1, OverviewText.scope(merge.copy(since = notes)).size)
        listOf("a/A.java", "a/AMapper.xml", "a/application.yml", "a/application.yaml", "a/application.properties").forEach {
            assertTrue(it, OverviewText.scope(merge.copy(since = notes + (it to null))).last().startsWith("1 file is different today"))
        }
    }

    fun testTheOverviewNamesTheCommitAndNotTheBranchsCommits() {
        val panel = OverviewPanel(project, model).kept()
        model.showForTests(ready(CompareScope.Commit(older)))
        assertTrue(panel.headerText, "Commit ${older.take(7)} on feature/x" in panel.headerText)
        assertTrue(panel.headerText, "2 files changed, 2 insertions(+), 1 deletion(-)" in panel.headerText)
        assertFalse(panel.headerText, "on this branch" in panel.headerText)
        model.showForTests(ready(CompareScope.Uncommitted))
        assertTrue(panel.headerText, "Not committed yet on feature/x" in panel.headerText)
        assertTrue("never like \"everything reviewed\": ${panel.headerText}", "Nothing to commit: your files are as in the last commit" in panel.headerText)
    }

    /** For an older commit "no entry point" is only what today's code says. */
    fun testNoEntryPointIsSaidOfTodaysCodeOnly() {
        val panel = OverviewPanel(project, model).kept()
        model.showForTests(ready(CompareScope.Commit(older)))
        assertTrue(panel.headerText, "No entry point in today's code reaches these changes" in panel.headerText)
        model.showForTests(ready(CompareScope.Uncommitted))
        assertFalse(panel.headerText, "in today" in panel.headerText)
    }

    /** The list under "Compare with": the two new choices, then the branches. The one shown is ticked. */
    fun testCompareWithOffersUncommittedWorkAndEachCommit() {
        val panel = OverviewPanel(project, model).kept()
        model.showForTests(ready(CompareScope.Branch))
        assertEquals(listOf("Not committed yet", "One commit: Add a fee, Total <b>is</b> 2"), panel.scopeChoices().map { it.replace(Regex("[0-9a-f]{7}  "), "") })
        assertEquals("Compare with: master", panel.compareWithNow())

        model.showForTests(ready(CompareScope.Commit(older)))
        assertEquals("Only commit ${older.take(7)}", panel.compareWithNow())
        assertTrue("${panel.scopeChoices()}", panel.scopeChoices()[1].endsWith("[${older.take(7)}  Total <b>is</b> 2]"))
        model.showForTests(ready(CompareScope.Uncommitted))
        assertEquals("Only what isn't committed", panel.compareWithNow())
        assertEquals("[Not committed yet]", panel.scopeChoices()[0])
    }

    /** Only the latest 30 are looked up when none is the branch's own: the list says that it ends there (phase 7k). */
    fun testTheLatestCommitsSayThatThereAreOlderOnes() {
        val panel = OverviewPanel(project, model).kept()
        fun offer(n: Int): String {
            val shown = ready(CompareScope.Branch)
            val commits = List(n) { shown.map!!.diff.commits.first() }
            model.showForTests(shown.copy(map = shown.map.copy(diff = shown.map.diff.copy(offered = commits))))
            return panel.scopeChoices()[1]
        }
        assertTrue(offer(30), offer(30).endsWith(", older ones aren't listed"))
        assertFalse(offer(29), "older" in offer(29))
        assertTrue(offer(230), offer(230).endsWith(", and 30 older ones"))
    }

    private fun OverviewPanel.compareWithNow(): String? {
        toolbarUpdateForTests?.let { update -> PlatformTestUtil.waitWithEventsDispatching("the toolbar refresh", { update.isDone }, 10) }
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        return compareWithText()
    }

    /** The icon stands beside today's code, so it says which commit changed the method. */
    fun testTheGutterNamesTheCommit() {
        val inCommit = ChangeMarks.of(ready(CompareScope.Commit(older))).find(path, total)!!
        assertTrue(inCommit.text, inCommit.text.startsWith("Modified in commit ${older.take(7)} · "))
        assertEquals("This file is different today than in that commit", inCommit.details.first())
        repo.write(path, today.replace("return 3", "return 4"))
        val now = ChangeMarks.of(ready(CompareScope.Uncommitted)).find(path, total)!!
        assertTrue(now.text, now.text.startsWith("Modified, not committed yet · "))
        val branch = ChangeMarks.of(ready(CompareScope.Branch)).find(path, total)!!
        assertTrue(branch.text, branch.text.startsWith("Modified · "))
    }

    // ---- the author's notes ----

    /** A note on another change of the branch isn't lost or misplaced: it belongs to what isn't shown. */
    fun testNotesOnTheRestOfTheBranchAreNotCalledLost() {
        val file = TourFiles.pathFor("feature/x")
        val notes = TourNotes("Why", listOf(TourNote(path, total, "Prices.total()", "two now"), TourNote(path, "shop.Prices#fee()", "Prices.fee()", "a fee")))
        repo.write(file, TourFiles.write(notes))
        val head = repo.commit("Notes")
        val panel = TourPanel(project, model, go = { _, _, _ -> }, ask = { _, _ -> null }).kept()
        val commit = ready(CompareScope.Commit(older))
        val tour = com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread<io.github.ravivarmachaluvadi.reviewbuddy.tour.TourFileAtHead?> { TourFiles.atHead(project, repo.root, commit.map) }
            .let { PlatformTestUtil.waitWithEventsDispatching("the notes", { it.isDone }, 60); it.get() }
        assertEquals("the branch's last commit has them, the older one doesn't", head, commit.map.diff.checkedOut)
        model.showForTests(commit.copy(tour = tour))
        assertNull("they are committed", panel.banner)
        assertTrue(panel.title, "1 note on other changes" in panel.title)
        assertTrue("${panel.lines()}", "Notes on other changes of the branch" in panel.lines())
        assertFalse("${panel.lines()}", panel.lines().any { "match" in it })
    }

    /** "Copy as Text" says what it is of. */
    fun testCopiedTextSaysWhatItIsOf() {
        assertEquals("feature/x compared with master", OverviewText.what(ready(CompareScope.Branch).map.diff))
        assertEquals("commit ${older.take(7)} (Total <b>is</b> 2) on feature/x", OverviewText.what(ready(CompareScope.Commit(older)).map.diff))
        assertEquals("what isn't committed yet on feature/x", OverviewText.what(ready(CompareScope.Uncommitted).map.diff))
    }
}
