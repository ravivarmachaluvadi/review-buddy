package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.Toggleable
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroup
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.diff.RemoteAhead
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EffortScore
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowMap
import io.github.ravivarmachaluvadi.reviewbuddy.settings.CompareSettings
import java.nio.file.Path

/**
 * The Overview's line about a base branch behind its remote (phase 4g-2), on the real panel in a headless IDE: it shows
 * only when the comparison found the stale base changing the diff, and its link switches "Compare with" to the remote.
 */
class OverviewPanelTest : BasePlatformTestCase() {

    private lateinit var model: BranchReviewModel
    private lateinit var panel: OverviewPanel
    private val root = Path.of("C:/review-buddy-test/shop")

    override fun setUp() {
        super.setUp()
        model = BranchReviewModel(project)
        Disposer.register(testRootDisposable, model)
        panel = OverviewPanel(project, model)
        Disposer.register(testRootDisposable, panel)
    }

    override fun tearDown() {
        try {
            CompareSettings.getInstance(project).setCompareWith(root, null)
        } finally {
            super.tearDown()
        }
    }

    private fun ready(remoteAhead: RemoteAhead?, base: String = "master") = ReviewSnapshot.Ready(
        root,
        ChangeMap(BranchDiff("feature/x", base, "1a2b3c4d", emptyList(), remoteAhead = remoteAhead), emptyList()),
        flows = null,
    )

    fun testTheLineShowsWhenTheStaleBaseChangesTheDiffAndItsLinkComparesWithTheRemote() {
        model.showForTests(ready(null))
        assertNull("nothing to warn about", panel.remoteAheadText())

        model.showForTests(ready(RemoteAhead("origin/master", ahead = 12, inBranch = 3)))
        assertEquals(
            "origin/master is 12 commits ahead of master, and 3 of those are in this branch: their changes show here as if the branch made them.",
            panel.remoteAheadText(),
        )
        val link = panel.remoteAheadLink()!!
        assertEquals("Compare with origin/master", link.text)

        link.doClick()
        assertEquals("origin/master", CompareSettings.getInstance(project).compareWith(root))

        model.showForTests(ready(null))
        assertNull("gone once the comparison no longer finds it", panel.remoteAheadText())
    }

    /** The line is drawn as HTML, and git allows `<` and `&` in a branch's name. */
    fun testABranchNameInTheLineIsShownAsWritten() {
        model.showForTests(ready(RemoteAhead("origin/<b>x</b>", ahead = 1, inBranch = 1), base = "<b>x"))
        assertTrue(panel.remoteAheadHtml(), panel.remoteAheadHtml()!!.startsWith("origin/&lt;b&gt;x&lt;/b&gt; is 1 commit ahead of &lt;b&gt;x"))
        assertTrue(panel.remoteAheadText()!!.startsWith("origin/<b>x</b> is"))
    }

    /** Phase 6a: on shenyu the Overview said "No entry point reaches these changes" while Maven was still importing. */
    fun testDuringAnImportTheHeaderDoesNotSayThatNothingReachesTheChanges() {
        val file = ChangedFile("src/main/java/shop/A.java", null, FileChangeStatus.MODIFIED, 1, 1, false)
        val map = ChangeMap(BranchDiff("feature/x", "master", "1a2b3c4d", listOf(file)), listOf(FileReview(file, emptyList(), false, ImportanceGroup.CORE_LOGIC)))
        val done = ReviewSnapshot.Ready(root, map, FlowMap(emptyList(), emptyList(), EffortScore(1, 0.0, "")))
        model.showForTests(done.copy(importing = true))
        assertTrue(panel.headerText, "No entry point found yet: the project is still being imported" in panel.headerText)
        assertFalse(panel.headerText, "No entry point reaches these changes" in panel.headerText)

        model.showForTests(done)
        assertTrue(panel.headerText, "No entry point reaches these changes" in panel.headerText)
    }

    /**
     * Found in runIde: picking "billing" in the Repository list compared billing but left the list open, still ticking the
     * old choice. IntelliJ keeps a list open after a toggle action is clicked, so an item must be a plain action, ticked by
     * its icon.
     */
    fun testAPickedItemClosesTheListAndTheChosenOneIsTicked() {
        var picked = 0
        val item = PickList.item("billing", selected = false) { picked++ }
        assertFalse("a toggle action keeps the list open after a click", item is Toggleable)
        item.actionPerformed(TestActionEvent.createTestEvent(item))
        assertEquals(1, picked)

        val ticked = PickList.item("demo-both", selected = true) { picked++ }
        assertSame(AllIcons.Actions.Checked, ticked.templatePresentation.icon)
        assertNotSame(AllIcons.Actions.Checked, item.templatePresentation.icon)
        ticked.actionPerformed(TestActionEvent.createTestEvent(ticked))
        assertEquals("picking the current choice again does nothing", 1, picked)
    }

    /**
     * Found in runIde: after "Automatic" was picked in the list, the header said "compared with master" but the toolbar
     * still said "Compare with: origin/master". IntelliJ refreshes a toolbar only after input in its window, and the click
     * was in the list's own popup, so each new comparison must refresh the toolbar itself.
     */
    fun testTheToolbarNamesTheBaseOfEachNewComparisonWithoutInput() {
        model.showForTests(ready(null))
        assertEquals("Compare with: master", panel.compareWithTextForTests())
        model.showForTests(ready(null, base = "origin/master"))
        assertEquals("Compare with: origin/master", panel.compareWithTextForTests())
    }

    /** The drop-down's text once the toolbar refresh the panel asked for (if any) is done. */
    private fun OverviewPanel.compareWithTextForTests(): String? {
        toolbarUpdateForTests?.let { update -> PlatformTestUtil.waitWithEventsDispatching("the toolbar refresh", { update.isDone }, 10) }
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        return compareWithText()
    }

    /** Found in runIde: the list offered the checked-out branch itself, and comparing a branch with itself shows nothing. */
    fun testOffersEveryBranchButTheCheckedOutOne() {
        assertEquals(
            listOf("develop", "master") to listOf("origin/develop", "origin/master"),
            PickList.branches(listOf("master", "feature/x", "develop"), listOf("origin/master", "origin/HEAD", "origin/develop"), current = "feature/x"),
        )
    }
}
