package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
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
import java.nio.file.Path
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

        override fun load(source: String, keepView: Boolean) {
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
}
