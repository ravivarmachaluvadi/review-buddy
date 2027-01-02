package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBList
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Effort
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowMap
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingItem
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingSection
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import io.github.ravivarmachaluvadi.reviewbuddy.review.Tickable
import java.awt.Component
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.nio.file.Path
import javax.swing.JScrollBar
import javax.swing.SwingUtilities

/**
 * The first click of a double-click shows the step above the list, which takes more lines there and moves the list down: the second click met
 * another step, or the step's title, and a double-click on step 7 opened step 5 (phase 8). Here a mouse that stays where it is clicks as AWT
 * sends it: to whatever is under it by then.
 */
class TourDoubleClickTest : BasePlatformTestCase() {

    private lateinit var model: BranchReviewModel
    private lateinit var root: Path
    private lateinit var panel: TourPanel
    private val opened = ArrayList<String>()
    private var time = System.currentTimeMillis()

    /** Every second name needs several lines in a narrow window. */
    private val members = (1..STEPS).map {
        val long = if (it % 2 == 0) "getPlatformServiceIntegrationWithSyncOrDemandForEveryWarehouse$it(String, boolean, List)" else "pay$it()"
        ChangedMember(MemberType.METHOD, "shop.ProjectApplicationService", long.substringBefore('('), long, "shop.ProjectApplicationService#$long", ChangeKind.MODIFIED, 10, 9)
    }

    override fun setUp() {
        super.setUp()
        root = FileUtil.createTempDirectory("review-buddy-tour", null, true).toPath()
        model = BranchReviewModel(project)
        Disposer.register(testRootDisposable, model)
        model.ticks.track("feature/pay", members.map { Tickable.AtCommit(it.key) })
    }

    /** A Tour that hasn't started, connected as in a window of this size. */
    private fun tour(width: Int, height: Int = 700, steps: Int = STEPS) {
        opened.clear()
        model.ticks.untick(members.map { it.key })
        panel = TourPanel(project, model, go = { _, step, _ -> opened += step.key })
        Disposer.register(testRootDisposable, panel)
        show(members.take(steps))
        panel.setSize(width, height)
        panel.addNotify()
        panel.validate()
        panel.validate()
    }

    private fun show(steps: List<ChangedMember>) {
        val path = "src/main/java/shop/ProjectApplicationService.java"
        val file = FileReview(ChangedFile(path, null, FileChangeStatus.MODIFIED, 1, 1, false), members, false, ImportanceGroups.classify(path, emptySet(), mechanical = false))
        panel.show(
            ReviewSnapshot.Ready(
                root,
                ChangeMap(BranchDiff("feature/pay", "master", "1a2b3c4d", listOf(file.file)), listOf(file)),
                FlowMap(emptyList(), steps.map { ReadingItem(it, path, ReadingSection.FLOW, "POST /pay", null) }, Effort.score(1, 0, 0, 0)),
            ),
        )
    }

    private val list: JBList<*> get() = UIUtil.findComponentOfType(panel, JBList::class.java)!!

    /** Where step [step] is now, [x] from the row's left edge: on its text, not on its box. */
    private fun at(step: Int, x: Int = 120): Point {
        val row = list.getCellBounds(step - 1, step - 1)
        return SwingUtilities.convertPoint(list, row.x + x, row.y + row.height / 2, panel)
    }

    /** An event for the component under the mouse that wants them, as AWT finds it; a button that is down keeps its component. */
    private fun send(id: Int, p: Point, count: Int, to: Component? = null): Component {
        var target = to ?: SwingUtilities.getDeepestComponentAt(panel, p.x, p.y)
        // IntelliJ's scroll bar lies over the last row, unseen, and hands a click on to the list; that needs a window
        if (target is JScrollBar) target = list
        while (target.mouseListeners.isEmpty() && target !== panel) target = target.parent
        val there = SwingUtilities.convertPoint(panel, p, target)
        val down = if (id == MouseEvent.MOUSE_PRESSED || id == MouseEvent.MOUSE_DRAGGED) InputEvent.BUTTON1_DOWN_MASK else 0
        target.dispatchEvent(MouseEvent(target, id, time, down, there.x, there.y, p.x, p.y, count, false, if (id == MouseEvent.MOUSE_DRAGGED) 0 else MouseEvent.BUTTON1))
        panel.validate() // what Swing does next, before the next event
        return target
    }

    private fun click(p: Point, count: Int = 1, after: Int = 120) {
        time += after
        val pressed = send(MouseEvent.MOUSE_PRESSED, p, count)
        time += 60
        send(MouseEvent.MOUSE_RELEASED, p, count, pressed)
        send(MouseEvent.MOUSE_CLICKED, p, count, pressed)
    }

    private fun doubleClick(p: Point) {
        click(p, 1, after = 5_000)
        click(p, 2)
    }

    private fun inSight(step: Int) = list.getCellBounds(step - 1, step - 1).let { it.y >= list.visibleRect.y && it.y + it.height <= list.visibleRect.let { seen -> seen.y + seen.height } }

    private fun key(step: Int) = members[step - 1].key

    /** The step box has the height it needs: no click can follow any more. */
    private fun settled() {
        val top = UIUtil.findComponentOfType(panel, SteadyTop::class.java)!!
        PlatformTestUtil.waitWithEventsDispatching("the box above the list may grow", { !top.isHeld }, 10)
        val title = WholeText.find(panel, panel.card.first())
        WholeText.assertDrawnInside(title)
        val end = SwingUtilities.convertRectangle(title.parent, title.bounds, panel).maxY
        assertTrue("the whole title is above the list", end <= SwingUtilities.convertPoint(list.parent, 0, 0, panel).y)
    }

    fun testADoubleClickOpensTheStepUnderTheMouse() {
        for (width in listOf(300, 900)) for (step in 1..STEPS) {
            tour(width)
            doubleClick(at(step))
            assertEquals("step $step at $width px", listOf(key(step)), opened)
            assertEquals(step - 1, panel.current)
        }
    }

    fun testFromStepToStepEachDoubleClickOpensItsOwn() {
        tour(300)
        val steps = listOf(7, 2, 3, 8, 1, 2, 5, 6, 5)
        for (step in steps) {
            doubleClick(at(step))
            settled()
        }
        assertEquals(steps.map(::key), opened)
    }

    /** The list is longer than the window, and the rows at its edges show only in part. */
    fun testInAListThatScrollsToo() {
        for (width in listOf(300, 900)) for (scrolled in listOf(0, 10, 37)) {
            tour(width, 330)
            list.scrollRectToVisible(Rectangle(0, scrolled, 1, list.visibleRect.height))
            panel.validate()
            val shown = list.visibleRect
            assertTrue("the test needs a list that scrolls", shown.height < list.height)
            for (step in 1..STEPS) {
                val row = list.getCellBounds(step - 1, step - 1).intersection(shown)
                if (row.height < 4 || row.isEmpty) continue
                tour(width, 330)
                list.scrollRectToVisible(Rectangle(0, scrolled, 1, shown.height))
                panel.validate()
                doubleClick(SwingUtilities.convertPoint(list, 120, row.y + row.height / 2, panel))
                assertEquals("step $step at $width px, scrolled by $scrolled", listOf(key(step)), opened)
                if (row.height == list.getCellBounds(step - 1, step - 1).height) continue
                settled()
                assertTrue("step $step, shown in part before, shows whole", inSight(step))
            }
        }
    }

    fun testADoubleClickOnABoxTicksOnlyItsStep() {
        for (width in listOf(300, 900)) for (step in 1..STEPS) {
            tour(width)
            doubleClick(at(step, x = JBUI.scale(8)))
            assertEquals("step $step at $width px", listOf(key(step)), members.map { it.key }.filter(model.ticks::isTicked))
            assertTrue("no other step opens: $opened", opened.all { it == key(step) })
        }
    }

    /** Some systems count clicks by time alone: two quick ones on two steps come as 1 and 2. */
    fun testTwoQuickClicksOnTwoStepsOpenNothing() {
        for (width in listOf(300, 900)) {
            tour(width)
            click(at(2), 1, after = 5_000)
            click(at(5), 2)
            assertEquals(emptyList<String>(), opened)
            assertEquals("the second is shown", 4, panel.current)
            // A third one right after is the second click on step 5
            click(at(5), 3)
            assertEquals(listOf(key(5)), opened)

            tour(width)
            click(at(2, x = JBUI.scale(8)), 1, after = 5_000)
            click(at(3, x = JBUI.scale(8)), 2)
            assertEquals("each box is ticked", listOf(key(2), key(3)), members.map { it.key }.filter(model.ticks::isTicked))
            assertEquals(emptyList<String>(), opened)
        }
    }

    /** After a pause a click at the same place is a new one, for the step that is there by then. */
    fun testSlowClicksAtOnePlaceAreSingleClicks() {
        tour(300)
        val box = at(4, x = JBUI.scale(8))
        click(box, after = 5_000)
        assertTrue(model.ticks.isTicked(key(4)))
        click(box, after = 5_000)
        assertFalse("the second takes the tick back", model.ticks.isTicked(key(4)))

        tour(300)
        val p = at(8)
        click(p, after = 5_000)
        settled()
        val now = list.locationToIndex(SwingUtilities.convertPoint(panel, p, list)) + 1
        assertTrue("the test needs a list that moved", now < 8)
        click(p, after = 5_000)
        assertEquals(emptyList<String>(), opened)
        doubleClick(at(now))
        assertEquals(listOf(key(now)), opened)
    }

    fun testADoubleClickOnEmptySpaceOpensNothing() {
        for (width in listOf(300, 900)) {
            tour(width, steps = 3)
            val last = list.getCellBounds(2, 2)
            assertTrue("the test needs empty space", list.height > last.y + last.height + 150)
            for (below in listOf(5, 30, 60, 100)) doubleClick(SwingUtilities.convertPoint(list, 120, last.y + last.height + below, panel))
            assertEquals(emptyList<String>(), opened)
        }
    }

    /** A hand that isn't still moves the mouse by a pixel while the button is down. */
    fun testAClickWithAShakyHandStaysOnItsStep() {
        for (step in 1..STEPS) {
            tour(300)
            time += 5_000
            val p = at(step)
            val pressed = send(MouseEvent.MOUSE_PRESSED, p, 1)
            send(MouseEvent.MOUSE_DRAGGED, Point(p.x + 1, p.y), 1, pressed)
            send(MouseEvent.MOUSE_RELEASED, Point(p.x + 1, p.y), 1, pressed)
            assertEquals(step - 1, panel.current)
            assertEquals(emptyList<String>(), opened)
        }
    }

    /** One click: the step's name shows at once as far as it has room, whole a moment later, and the step stays in sight. */
    fun testAfterOneClickTheStepShowsAndEnterOpensIt() {
        tour(300, 330)
        val last = (1..STEPS).last(::inSight)
        val p = at(last)
        click(p, after = 5_000)
        assertEquals(last - 1, panel.current)
        assertEquals("the list hasn't moved yet", p, at(last))
        settled()
        assertTrue("the list moves later", p != at(last))
        assertTrue(inSight(last))
        assertEquals(emptyList<String>(), opened)
        list.keyListeners.forEach { it.keyPressed(KeyEvent(list, KeyEvent.KEY_PRESSED, time, 0, KeyEvent.VK_ENTER, '\n')) }
        assertEquals(key(last), opened.distinct().single())
    }

    /** Between the two clicks the branch is compared again, and its steps are others. */
    fun testStepsThatChangeBetweenTheClicks() {
        for ((left, expected) in listOf(members.drop(2) to listOf(key(5)), members.take(3) to emptyList(), members.drop(5) to emptyList())) {
            tour(300)
            val p = at(5)
            click(p, after = 5_000)
            show(left)
            panel.validate()
            click(p, 2)
            assertEquals("the step that was clicked, or none", expected, opened)
        }
    }

    private companion object {
        const val STEPS = 14
    }
}
