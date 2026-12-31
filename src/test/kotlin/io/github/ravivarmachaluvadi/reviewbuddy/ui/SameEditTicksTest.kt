package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import io.github.ravivarmachaluvadi.reviewbuddy.changes.SameEditFixture as F
import io.github.ravivarmachaluvadi.reviewbuddy.review.ReviewState
import java.awt.event.MouseEvent
import java.nio.file.Path
import javax.swing.JTree
import javax.swing.ToolTipManager

/**
 * Phase 4d-2: ticking a same-edit group ticks its members, in the Flows tab and the Tour alike, and a group counts as
 * reviewed only when all its members are. The real panels, on one model, in a headless IDE.
 */
class SameEditTicksTest : BasePlatformTestCase() {

    private lateinit var model: BranchReviewModel
    private lateinit var flowsPanel: FlowsPanel
    private lateinit var tourPanel: TourPanel
    private lateinit var root: Path
    private val opened = ArrayList<String>()

    private val group get() = F.map.sameEdits.first { !it.test }
    private val groupKeys = F.mainGroup.map { it.key }

    override fun setUp() {
        super.setUp()
        project.service<ReviewState>().loadState(ReviewState.Data()) // light tests share one project, and with it the saved ticks
        root = FileUtil.createTempDirectory("review-buddy-same-edit", null, true).toPath()
        model = BranchReviewModel(project)
        Disposer.register(testRootDisposable, model)
        flowsPanel = FlowsPanel(project, model)
        Disposer.register(testRootDisposable, flowsPanel)
        tourPanel = TourPanel(project, model, go = { _, step, _ -> opened += step.key }, ask = { _, _ -> null })
        Disposer.register(testRootDisposable, tourPanel)
        tourPanel.skipReviewed = false // remembered per project
    }

    private fun compared() {
        model.showForTests(ReviewSnapshot.Ready(root, F.map, F.flows))
        settle()
    }

    private fun tourLine(start: String): String = tourPanel.lines().first { it.trimStart(' ', '>').drop(4).startsWith(start) }

    fun testTickingTheGroupInTheTourTicksEveryMemberInFlows() {
        compared()
        assertEquals("one step per group, as the Tour counts them", "0 of 6 reviewed", flowsPanel.progress)

        tourPanel.toggleReviewed(1)
        settle()
        groupKeys.forEach { assertTrue(it, flowsPanel.isTicked(it)) }
        assertTrue(flowsPanel.isGroupTicked(group))
        assertFalse(flowsPanel.isTicked(F.search.key))
        assertEquals("1 of 6 reviewed", flowsPanel.progress)
        assertEquals("Tour of 7 steps · 1 reviewed · no notes from the author", tourPanel.title)
        assertEquals("  [x] 2. Same edit in 6 methods (1 with other names or values) · Modified · removed `${F.ESCAPE}`", tourLine("2. Same edit"))
        assertTrue(tourPanel.lines().joinToString("\n"), "      [x] AccessTokenController.list(String) · Modified · GET /access-tokens" in tourPanel.lines())

        tourPanel.toggleReviewed(1)
        settle()
        groupKeys.forEach { assertFalse(it, flowsPanel.isTicked(it)) }
        assertEquals("0 of 6 reviewed", flowsPanel.progress)
    }

    fun testTheGroupIsReviewedOnlyWhenEveryMemberIs() {
        compared()
        groupKeys.forEach { flowsPanel.setTicked(it, true) }
        settle()
        assertTrue(flowsPanel.isGroupTicked(group))
        assertTrue(tourLine("2. Same edit").startsWith("  [x] "))

        flowsPanel.setTicked(F.activateUser.key, false)
        settle()
        assertFalse(flowsPanel.isGroupTicked(group))
        assertTrue(tourLine("2. Same edit").startsWith("  [ ] "))
        assertTrue("      [ ] UsersController.activateUser(String) · Modified · other names or values · POST /users/activate" in tourPanel.lines())
        assertTrue("      [x] ClusterController.list(String) · Modified · GET /clusters" in tourPanel.lines())
        assertEquals("0 of 6 reviewed", flowsPanel.progress)
        assertEquals("Tour of 7 steps · 0 reviewed · no notes from the author", tourPanel.title)
    }

    fun testTheGroupsBoxInFlowsTicksItsMembers() {
        compared()
        flowsPanel.setGroupTicked(group, true)
        settle()
        groupKeys.forEach { assertTrue(it, flowsPanel.isTicked(it)) }
        assertTrue(tourLine("2. Same edit").startsWith("  [x] "))
        assertEquals("1 of 6 reviewed", flowsPanel.progress)

        flowsPanel.setGroupTicked(group, false)
        settle()
        groupKeys.forEach { assertFalse(it, flowsPanel.isTicked(it)) }
    }

    /** A member's row under the group's step ticks and opens that member alone; the step stays the group's. */
    fun testAMemberRowInTheTourTicksAndOpensJustThatMember() {
        compared()
        tourPanel.toggleMember(F.activateUser.key)
        settle()
        assertTrue(flowsPanel.isTicked(F.activateUser.key))
        assertFalse(flowsPanel.isTicked(F.accessList.key))
        assertTrue(tourLine("2. Same edit").startsWith("  [ ] "))

        tourPanel.openMember(F.activateUser.key)
        assertEquals(listOf(F.activateUser.key), opened)
        assertEquals("the current step is the group's", 1, tourPanel.current)
    }

    /** Seen on a Mac: what a group's row says is longer than the window, and pointing at it showed nothing. */
    fun testPointingAtARowInFlowsShowsTheWholeGroupOrPath() {
        compared()
        val tree = UIUtil.findComponentOfType(flowsPanel, JTree::class.java)!!
        assertTrue("Swing asks only trees that are registered", tree.mouseListeners.any { it === ToolTipManager.sharedInstance() })
        PlatformTestUtil.expandAll(tree)
        tree.size = tree.preferredSize
        val tips = (0 until tree.rowCount).associate { row ->
            val at = tree.getRowBounds(row)
            tree.getPathForRow(row).lastPathComponent.toString() to tree.getToolTipText(MouseEvent(tree, MouseEvent.MOUSE_MOVED, 0, 0, at.x + 3, at.y + 3, 0, false))
        }
        val same = tips.filterKeys { it.startsWith("Same edit in 6 methods") }
        assertEquals("$tips", listOf(plainTooltip("Same edit in 6 methods (1 with other names or values): removed `${F.ESCAPE}`")), same.values.toList())
        assertEquals("a row that is short has none, also after one that has", setOf(null), tips.filterKeys { "(String)" in it }.values.toSet())
    }

    fun testReviewedNextOnAGroupTicksItAllAndSkipReviewedPassesIt() {
        compared()
        tourPanel.next()
        tourPanel.next()
        assertEquals("the group opens at its first member with the group's own edit", listOf(F.search.key, F.accessList.key), opened)

        tourPanel.reviewedNext()
        settle()
        assertEquals(2, tourPanel.current)
        groupKeys.forEach { assertTrue(it, flowsPanel.isTicked(it)) }

        tourPanel.previous()
        tourPanel.previous()
        assertEquals(0, tourPanel.current)
        tourPanel.skipReviewed = true
        tourPanel.next()
        assertEquals("the ticked group is passed over", 2, tourPanel.current)
    }

    /**
     * One member of a ticked group edited afterwards (4d-2 listed it as never checked; phase 4j-1): the group is no longer
     * reviewed, and its row says why in Flows and in the Tour, as does the edited member's own row. The other members keep
     * their ticks. Read from what each tab draws, not only from its text copy. Real code for the members, because a tick
     * holds as long as the code has the fingerprint it was ticked with.
     */
    fun testEditingOneMemberOfATickedGroupSaysTheGroupChanged() {
        val edited = F.accessList
        F.mainGroup.groupBy { it.classFqn }.forEach { (fqn, members) ->
            val methods = members.joinToString("\n") { "    public String ${it.name}(String searchVal) { return searchVal; }" }
            myFixture.addFileToProject(
                "${fqn.replace('.', '/')}.java",
                "package ${fqn.substringBeforeLast('.')};\npublic class ${fqn.substringAfterLast('.')} {\n$methods\n}\n",
            )
        }
        compared()
        flowsPanel.setGroupTicked(group, true)
        settle()
        assertEquals("1 of 6 reviewed", flowsPanel.progress)
        val mark = FlowsTree.OUTDATED_MARK
        assertEquals("nothing changed yet", emptyList<String>(), (flowsPanel.drawnRows() + tourPanel.drawnRows()).map { it.text }.filter { mark in it })

        val file = myFixture.findFileInTempDir("shop/api/AccessTokenController.java")!!
        val document = FileDocumentManager.getInstance().getDocument(file)!!
        WriteCommandAction.runWriteCommandAction(project) {
            document.setText(document.text.replace("return searchVal;", "return searchVal.trim();"))
            PsiDocumentManager.getInstance(project).commitAllDocuments()
        }
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue() // the edit's event starts the re-check timer
        assertTrue("the edit started a re-check", model.ticks.isBusy)
        settle()

        assertFalse(flowsPanel.isGroupTicked(group))
        assertEquals("only the edited member lost its tick", groupKeys - edited.key, groupKeys.filter(flowsPanel::isTicked))
        assertEquals("0 of 6 reviewed", flowsPanel.progress)

        fun marked(rows: List<DrawnRow>) = rows.map { it.text }.filter { mark in it }
        val inFlows = marked(flowsPanel.drawnRows())
        assertEquals(inFlows.joinToString("\n"), 1, inFlows.count { "Same edit in 6 methods" in it })
        assertTrue(inFlows.joinToString("\n"), inFlows.any { "AccessTokenController.list(String)" in it })
        assertTrue("no other row is marked: $inFlows", inFlows.all { "Same edit in 6 methods" in it || "AccessTokenController.list(String)" in it })
        val inTour = marked(tourPanel.drawnRows())
        assertEquals("the group's step and the member's row: $inTour", 2, inTour.size)
        assertTrue(inTour[0], "Same edit in 6 methods" in inTour[0])
        assertTrue(inTour[1], "AccessTokenController.list(String)" in inTour[1])
        assertTrue(tourLine("2. Same edit").startsWith("  [ ] "))

        // Read again and ticked again: the mark goes
        flowsPanel.setGroupTicked(group, true)
        settle()
        assertTrue(flowsPanel.isGroupTicked(group))
        assertEquals(emptyList<String>(), marked(flowsPanel.drawnRows() + tourPanel.drawnRows()))
    }

    /** Waits for the fingerprints being taken in the background and the UI updates that follow. */
    private fun settle() {
        PlatformTestUtil.waitWithEventsDispatching("the ticks never settled", { !model.ticks.isBusy }, 10)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
    }
}
