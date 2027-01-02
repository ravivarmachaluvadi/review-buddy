package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.actionSystem.impl.ActionToolbarImpl
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramAction
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramBridge
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramHit
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramKind
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramSelection
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.MermaidGenerator
import io.github.ravivarmachaluvadi.reviewbuddy.graph.DemoShop
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import com.intellij.util.ui.UIUtil
import java.awt.datatransfer.DataFlavor
import java.nio.file.Path
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * What the Diagram tab asks of the IDE's built-in browser, and does with what the browser reports, with a stand-in for
 * it (a headless IDE has no JCEF). Phase 4j-1: 3a-2's tests, which only had the text fallback, missed every bug put into
 * this half on purpose. What happens inside [FlowLensBrowser] itself still needs `runIde`.
 */
class DiagramPanelBrowserTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private class StandIn(val report: (DiagramHit) -> Unit) : DiagramView {
        override val component: JComponent = JPanel()

        /** Each drawing asked for, and whether it was to keep the zoom and position. */
        val loads = ArrayList<Pair<String, Boolean>>()
        val lit = ArrayList<DiagramSelection?>()
        var tips: Map<String, String> = emptyMap()

        override fun load(source: String, keepView: Boolean, tips: Map<String, String>, step: io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramStep?) {
            this.tips = tips
            loads += source to keepView
        }

        override fun select(selection: DiagramSelection?) {
            lit += selection
        }
    }

    private lateinit var model: BranchReviewModel
    private lateinit var panel: DiagramPanel
    private lateinit var view: StandIn
    private lateinit var ready: ReviewSnapshot.Ready

    /** Where the clicks went: the method, and whether the keyboard went with it. */
    private val went = ArrayList<Pair<String, Boolean>>()

    private val flows get() = ready.flows!!.flows

    override fun setUp() {
        super.setUp()
        model = BranchReviewModel(project)
        Disposer.register(testRootDisposable, model)
        model.showSimpleCalls = false // remembered per project, and light tests share one project
        model.showConditions = true
        panel = DiagramPanel(
            project, model, jcefSupported = true,
            go = { method, focus -> went += method.display to focus },
            createView = { _, onHit -> StandIn(onHit).also { view = it } },
        )
        Disposer.register(testRootDisposable, panel)
        panel.changedPathsOnly = false // remembered per project too
        val map = DemoShop.changeMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED)
        ready = ReviewSnapshot.Ready(Path.of("/demo"), map, FlowBuilder(project).build(map))
        panel.show(ready)
    }

    fun testADoubleClickMovesTheKeyboardToTheMethodAWalkStepLeavesIt() {
        assertFalse(panel.isFallback)
        val targets = MermaidGenerator.flowchart(flows[0]).targets
        view.report(DiagramHit(DiagramAction.WALK, node = "n1"))
        view.report(DiagramHit(DiagramAction.WALK, edge = "e", from = "n1", to = "n2"))
        view.report(DiagramHit(DiagramAction.OPEN, node = "n2"))
        view.report(DiagramHit(DiagramAction.OPEN, node = "nothing like it"))
        assertEquals(listOf(targets["n1"]!!.display to false, targets["n2"]!!.display to false, targets["n2"]!!.display to true), went)
    }

    /** The zoom and position stay for the same diagram drawn again; another flow, kind or filter starts fitted to the tab. */
    fun testOnlyARedrawOfTheSameDiagramKeepsTheView() {
        val first = MermaidGenerator.flowchart(flows[0])
        assertEquals(listOf(first.source to false), view.loads)

        model.showSimpleCalls = true
        assertEquals("the same diagram with more in it", MermaidGenerator.flowchart(flows[0], showSimpleCalls = true).source to true, view.loads.last())
        panel.kind = DiagramKind.SEQUENCE
        assertEquals(MermaidGenerator.sequence(flows[0], showSimpleCalls = true).first().source to false, view.loads.last())
        panel.flowIndex = 1
        assertEquals("another flow", false, view.loads.last().second)
        assertEquals(4, view.loads.size)
    }

    /** Phase 7d: one click takes the conditions off the arrows, and the picture stays where it is. */
    fun testConditionsAreOffWithOneClickAndRemembered() {
        assertEquals("if discountCode != null", view.tips.values.single())
        model.showConditions = false
        assertEquals(MermaidGenerator.flowchart(flows[0], conditions = false).source to true, view.loads.last())
        assertEquals(emptyMap<String, String>(), view.tips)
        assertFalse(BranchReviewModel(project).also { Disposer.register(testRootDisposable, it) }.showConditions)
        val action = actions(panel).single { it.templatePresentation.text == "Show Conditions" } as ToggleAction
        val event = TestActionEvent.createTestEvent(action)
        assertFalse(action.isSelected(event))
        action.setSelected(event, true)
        assertEquals(MermaidGenerator.flowchart(flows[0]).source to true, view.loads.last())
    }

    private fun actions(panel: JComponent) = UIUtil.findComponentsOfType(panel, ActionToolbarImpl::class.java).flatMap { it.actionGroup.getChildren(null).toList() }

    /** A refresh that finds the same diagram leaves the browser alone: no flicker, and the zoom and highlight stay. */
    fun testARefreshWithTheSameDiagramDrawsNothing() {
        panel.show(ready.copy())
        panel.show(ReviewSnapshot.Comparing)
        panel.show(ready.copy())
        assertEquals(1, view.loads.size)
        assertEquals(MermaidGenerator.flowchart(flows[0]).source, panel.shownSource)
    }

    /**
     * The caret moving into a method on the diagram lights its box, once: not again while it moves inside the method, and
     * not when a click on the diagram put it there.
     */
    fun testTheCaretLightsTheMethodsBoxOnce() {
        val diagram = MermaidGenerator.flowchart(flows[0])
        val placeOrder = diagram.targets.entries.first { (id, method) -> id.startsWith("n") && method.display == "OrderService.placeOrder" }
        val controller = diagram.targets.entries.first { (id, method) -> id.startsWith("n") && method.display == "OrderController.create" }

        caretIn("shop/order/OrderService.java", "placeOrder(")
        await("the caret in placeOrder lit nothing") { view.lit.isNotEmpty() }
        assertEquals(listOf<DiagramSelection?>(DiagramSelection.Box(placeOrder.key)), view.lit)
        assertEquals("the same box the bridge finds", DiagramBridge.selection(diagram, placeOrder.value.key), view.lit.single())

        caretIn("shop/order/OrderService.java", "placeOrder(", offset = 3) // still in placeOrder
        caretIn("shop/order/OrderController.java", "create(")
        await("the caret in the controller lit nothing") { view.lit.size > 1 }
        assertEquals(listOf<DiagramSelection?>(DiagramSelection.Box(placeOrder.key), DiagramSelection.Box(controller.key)), view.lit)

        view.report(DiagramHit(DiagramAction.OPEN, node = placeOrder.key))
        caretIn("shop/order/OrderService.java", "placeOrder(") // where the click goes
        caretIn("shop/order/OrderController.java", "create(")
        await("the caret back in the controller lit nothing") { view.lit.size > 2 }
        assertEquals("nothing lit for the click's own caret", DiagramSelection.Box(controller.key), view.lit[2])
        assertEquals(3, view.lit.size)
    }

    /** Puts the caret on [text] in [path] and lets the panel's caret timer and its background read finish. */
    private fun caretIn(path: String, text: String, offset: Int = 0) {
        myFixture.openFileInEditor(myFixture.findFileInTempDir(path)!!)
        val at = myFixture.editor.document.text.indexOf(text)
        assertTrue("$text not in $path", at >= 0)
        val read = panel.caretsRead
        myFixture.editor.caretModel.moveToOffset(0)
        myFixture.editor.caretModel.moveToOffset(at + offset)
        await("the caret on $text was never read") { panel.caretsRead > read }
    }

    private fun await(message: String, done: () -> Boolean) = PlatformTestUtil.waitWithEventsDispatching(message, done, 20)

    /** Holding the arrow key passes many flows: only the one the choice rests on is drawn (phase 7l). */
    fun testOnlyTheFlowTheChoiceRestsOnIsDrawn() {
        val three = flows + flows[0].copy(entryPoint = flows[0].entryPoint.copy(label = "POST /last"))
        panel.show(ready.copy(flows = ready.flows!!.copy(flows = three)))
        view.loads.clear()
        repeat(5) { round -> pick(1 + round % 2) }
        pick(2)
        assertEquals("nothing is drawn while the choice moves", emptyList<Pair<String, Boolean>>(), view.loads)
        await("the flow the choice rests on was never drawn") { view.loads.isNotEmpty() }
        rest()
        assertEquals(listOf(MermaidGenerator.flowchart(three[2]).source to false), view.loads)
    }

    fun testAFlowPassedInTheFlowsTabIsNotDrawnEither() {
        view.loads.clear()
        model.selectedFlow = flows[1]
        model.selectedFlow = flows[0]
        model.selectedFlow = flows[1]
        assertEquals(emptyList<Pair<String, Boolean>>(), view.loads)
        await("the flow picked in the Flows tab was never drawn") { view.loads.isNotEmpty() }
        rest()
        assertEquals(listOf(MermaidGenerator.flowchart(flows[1]).source to false), view.loads)
    }

    /** Going back to where it was draws nothing: that picture is still there. */
    fun testAChoiceThatComesBackDrawsNothing() {
        pick(1)
        pick(0)
        rest()
        assertEquals(1, view.loads.size)
    }

    /** What else asks for a drawing doesn't wait, and draws the flow just picked, as a new diagram: from its part 1. */
    fun testAnotherWishDrawsTheFlowJustPickedAtOnce() {
        view.loads.clear()
        pick(1)
        panel.kind = DiagramKind.SEQUENCE
        val drawn = MermaidGenerator.sequence(flows[1]).first().source to false
        assertEquals(listOf(drawn), view.loads)
        rest()
        assertEquals("not once more when the choice has rested", listOf(drawn), view.loads)
    }

    /** "Copy as Mermaid" right after a pick copies the flow whose name is shown. */
    fun testCopyRightAfterAPickCopiesTheFlowPicked() {
        pick(1)
        panel.copyMermaid()
        assertEquals(MermaidGenerator.flowchart(flows[1]).source, CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor))
    }

    /** A new comparison that begins right after a pick isn't covered by the diagram when the choice has rested. */
    fun testAComparisonThatBeginsRightAfterAPickKeepsItsMessage() {
        pick(1)
        panel.show(ReviewSnapshot.Comparing)
        rest()
        assertNull(panel.shownSource)
        assertFalse(panel.legendVisible)
        panel.show(ready.copy())
        assertEquals(MermaidGenerator.flowchart(flows[1]).source, panel.shownSource)
    }

    /** As one press of an arrow key in the closed picker does. */
    private fun pick(index: Int) {
        (panel.pickers.first() as JComboBox<*>).selectedIndex = index
    }

    /** Longer than a choice needs to have rested. */
    private fun rest() {
        val end = System.nanoTime() + 600_000_000
        await("the clock stands still") { System.nanoTime() > end }
    }
}
