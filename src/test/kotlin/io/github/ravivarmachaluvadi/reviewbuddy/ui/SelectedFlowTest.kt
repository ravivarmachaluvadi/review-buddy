package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.ActivityTracker
import com.intellij.ide.DataManager
import com.intellij.ide.impl.HeadlessDataManager
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.util.Disposer
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import com.intellij.util.ui.UIUtil
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.graph.DemoShop
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPoint
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPointKind
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowMap
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowStep
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import java.nio.file.Path
import javax.swing.JComponent

/** The slot for another plugin's actions in the Diagram and Flow from here tabs, and the flow each tells them (phase 5d). */
class SelectedFlowTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private val repo = Path.of("C:/repo")
    private lateinit var model: BranchReviewModel
    private lateinit var diagram: DiagramPanel
    private lateinit var fromHere: FromHerePanel
    private lateinit var map: ChangeMap
    private lateinit var flows: FlowMap

    override fun setUp() {
        super.setUp()
        // The headless stand-in never asks the panel
        HeadlessDataManager.fallbackToProductionDataManager(testRootDisposable)
        model = BranchReviewModel(project).also { Disposer.register(testRootDisposable, it) }
        model.showSimpleCalls = false // remembered per project, and light tests share one project
        diagram = DiagramPanel(project, model, jcefSupported = false).also { Disposer.register(testRootDisposable, it) }
        diagram.changedPathsOnly = false
        fromHere = FromHerePanel(project, model, jcefSupported = false, redrawDelayMs = 50, showing = { true }).also { Disposer.register(testRootDisposable, it) }
        fromHere.depth = 3
        fromHere.libraryCalls = true
        fromHere.privateMethods = true
        map = DemoShop.changeMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED)
        flows = FlowBuilder(project).build(map)
    }

    override fun tearDown() {
        try {
            model.showSimpleCalls = false
            diagram.changedPathsOnly = false
        } finally {
            super.tearDown()
        }
    }

    private fun show(snapshot: ReviewSnapshot) {
        model.showForTests(snapshot)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
    }

    private fun selected(panel: JComponent): SelectedFlow? = SelectedFlow.KEY.getData(DataManager.getInstance().getDataContext(panel))

    private fun names(step: FlowStep, indent: String = ""): List<String> =
        listOf(indent + step.method.display + (step.change?.let { " · ${it.label}" } ?: "")) + step.children.flatMap { names(it, "$indent  ") }

    private fun drawFrom(name: String) {
        val cls = JavaPsiFacade.getInstance(project).findClass(name.substringBeforeLast('.'), GlobalSearchScope.projectScope(project))!!
        fromHere.drawFrom(cls.methods.single { it.name == name.substringAfterLast('.') })
        val title = "From ${name.substringBeforeLast('.').substringAfterLast('.')}.${name.substringAfterLast('.')}"
        PlatformTestUtil.waitWithEventsDispatching("$title never drawn", { fromHere.shownSource != null && fromHere.titleLine == title }, 20)
    }

    // ---- the slot ----

    private fun buttons(toolbar: ActionToolbar): List<String> {
        PlatformTestUtil.waitForFuture(toolbar.updateActionsAsync(), 10_000)
        return toolbar.actions.map { if (it is Separator) "|" else it.templateText.orEmpty() }
    }

    private fun toolbar(panel: JComponent) = UIUtil.uiTraverser(panel).filter(ActionToolbar::class.java).single()!!

    fun testBothToolbarsAreAsTheyWereWithoutAnotherPluginAndHaveItsActionLast() {
        val today = mapOf(
            diagram to listOf("Refresh", "Copy as Mermaid", "Open in Browser", "Changed Paths Only", "Show Conditions"),
            fromHere to listOf("Show Simple Calls", "Show Library Calls", "Show Private Methods", "Show Conditions", "Refresh", "Copy as Mermaid", "Open in Browser"),
        )
        today.forEach { (panel, names) -> assertEquals(names, buttons(toolbar(panel))) }
        val slot = ActionManager.getInstance().getAction(SelectedFlow.ACTIONS) as DefaultActionGroup
        val action = object : DumbAwareAction("Other plugin's action", null, AllIcons.Actions.Help) {
            override fun actionPerformed(e: AnActionEvent) = Unit
        }
        slot.add(action)
        try {
            today.forEach { (panel, names) -> assertEquals(names + "Other plugin's action", buttons(toolbar(panel))) }
        } finally {
            slot.remove(action)
        }
    }

    // ---- Diagram ----

    fun testTheDiagramTabTellsTheFlowInItsPicker() {
        assertNull("nothing compared yet", selected(diagram))
        show(ReviewSnapshot.Ready(repo, map, flows))
        val first = selected(diagram)!!
        assertEquals("POST /orders", first.flow.entryPoint.label)
        assertSame(map, first.map)
        assertEquals(repo, first.root)
        assertNull("its entry point says it", first.reachedFrom)
        diagram.flowIndex = 1
        assertEquals("GET /orders/{id}/total", selected(diagram)!!.flow.entryPoint.label)
    }

    /** While it compares again, the flows are of what was there before. */
    fun testTheDiagramTabTellsNoneWhileItShowsNone() {
        show(ReviewSnapshot.Ready(repo, map, flows))
        assertNotNull(selected(diagram))
        show(ReviewSnapshot.Comparing)
        assertNull(selected(diagram))
        show(ReviewSnapshot.Ready(repo, map, flows))
        show(ReviewSnapshot.Message("On master", ""))
        assertNull(selected(diagram))
        show(ReviewSnapshot.Ready(repo, map, null))
        assertNull("flows not found yet", selected(diagram))
    }

    fun testTheDiagramTabTellsTheStepsItsFiltersLeave() {
        show(ReviewSnapshot.Ready(repo, map, flows))
        fun steps() = names(selected(diagram)!!.flow.root).map(String::trim)
        assertTrue("OrderRepository.save" in steps())
        assertFalse("Order.setTotal" in steps())
        model.showSimpleCalls = true
        assertTrue("Order.setTotal" in steps())
        model.showSimpleCalls = false
        diagram.changedPathsOnly = true
        assertFalse("not on a path to a change", "OrderRepository.save" in steps())
        assertTrue("DiscountPolicy.apply · Added" in steps())
    }

    /**
     * IntelliJ asks a toolbar's buttons again only after a key or a mouse move. A drawing that came later left another
     * plugin's button grey until then (seen in the sandbox).
     */
    fun testTheToolbarsAreAskedAgainWhenADrawingArrives() {
        fun asksAgain(what: String, change: () -> Unit) {
            val before = ActivityTracker.getInstance().count
            change()
            assertTrue(what, ActivityTracker.getInstance().count > before)
        }
        asksAgain("a flow is shown in the Diagram tab") { diagram.show(ReviewSnapshot.Ready(repo, map, flows)) }
        asksAgain("the Diagram tab is comparing") { diagram.show(ReviewSnapshot.Comparing) }
        asksAgain("Flow from here has a branch") { fromHere.show(ReviewSnapshot.Ready(repo, map, flows)) }
        asksAgain("Flow from here is comparing") { fromHere.show(ReviewSnapshot.Comparing) }
        asksAgain("Flow from here is drawn") { drawFrom("shop.order.OrderService.placeOrder") }
    }

    // ---- Flow from here ----

    fun testFlowFromHereTellsTheMethodPickedAndTheCallsDrawn() {
        show(ReviewSnapshot.Ready(repo, map, flows))
        assertNull("nothing drawn yet", selected(fromHere))
        drawFrom("shop.order.OrderService.placeOrder")
        val found = selected(fromHere)!!
        assertEquals(EntryPoint(EntryPointKind.METHOD, "OrderService.placeOrder"), found.flow.entryPoint)
        assertEquals("Reached from POST /orders", found.reachedFrom)
        assertSame(map, found.map)
        assertEquals(repo, found.root)
        assertEquals(
            listOf(
                "OrderService.placeOrder · Signature changed",
                "  OrderService.calculateTotal · Modified",
                "  OrderService.applyDiscount · Added",
                "    DiscountPolicy.apply · Added",
                "  OrderRepository.save",
            ),
            names(found.flow.root),
        )
    }

    fun testFlowFromHereTellsTheCallsItsFiltersLeave() {
        show(ReviewSnapshot.Ready(repo, map, flows))
        drawFrom("shop.order.OrderService.placeOrder")
        fromHere.libraryCalls = false
        PlatformTestUtil.waitWithEventsDispatching("the filter never applied", { "save" !in fromHere.shownSource!! }, 20)
        assertFalse(names(selected(fromHere)!!.flow.root).any { "OrderRepository.save" in it })
    }

    /** Without a change there is no diff, so nothing another plugin could explain. */
    fun testFlowFromHereTellsNoneWhenNothingDrawnChanged() {
        show(ReviewSnapshot.Ready(repo, map, flows))
        drawFrom("shop.order.OrderService.findById")
        assertNull(selected(fromHere))
        drawFrom("shop.order.OrderService.applyDiscount")
        assertNotNull(selected(fromHere))
    }

    fun testFlowFromHereTellsNoneWithoutAComparedBranch() {
        drawFrom("shop.order.OrderService.placeOrder")
        assertNull("nothing compared yet", selected(fromHere))
        show(ReviewSnapshot.Ready(repo, map, null)) // it needs the changes, not the flows
        PlatformTestUtil.waitWithEventsDispatching("the changes were never drawn", { "Added" in fromHere.shownSource!! }, 20)
        assertNotNull(selected(fromHere))
        show(ReviewSnapshot.Comparing)
        assertNull("what is drawn may be another branch's by now", selected(fromHere))
        show(ReviewSnapshot.Ready(repo, map, null))
        assertNotNull("the same branch again", selected(fromHere))
        show(ReviewSnapshot.Message("On master", ""))
        PlatformTestUtil.waitWithEventsDispatching("the colours never went", { "Added" !in fromHere.shownSource!! }, 20)
        assertNull(selected(fromHere))
    }
}
