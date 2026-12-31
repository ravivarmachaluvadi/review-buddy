package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.DataManager
import com.intellij.ide.impl.HeadlessDataManager
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Condition
import io.github.ravivarmachaluvadi.reviewbuddy.graph.DemoShop
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPoint
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPointKind
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowStep
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import java.nio.file.Path

/** The Flows toolbar, and the slot in it for another plugin's actions (phase 5a). */
class FlowsToolbarTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private lateinit var model: BranchReviewModel
    private lateinit var panel: FlowsPanel

    private val today = listOf(
        "Refresh", "Show Diff Against Base", "Open in Editor", "Expand All", "Collapse All", "Show Simple Calls", "Copy as Mermaid", "Copy as Text",
    )

    override fun setUp() {
        super.setUp()
        model = BranchReviewModel(project).also { Disposer.register(testRootDisposable, it) }
        panel = FlowsPanel(project, model).also { Disposer.register(testRootDisposable, it) }
    }

    private fun buttons(): List<String> {
        val toolbar = panel.toolbar as ActionToolbar
        PlatformTestUtil.waitForFuture(toolbar.updateActionsAsync(), 10_000)
        return toolbar.actions.map { if (it is Separator) "|" else it.templateText.orEmpty() }
    }

    fun testWithoutAnotherPluginTheToolbarIsAsItWas() {
        assertEquals(today, buttons())
    }

    fun testAnotherPluginsActionComesLast() {
        val slot = ActionManager.getInstance().getAction(SelectedFlow.ACTIONS) as? DefaultActionGroup
        assertNotNull("plugin.xml must register the group ${SelectedFlow.ACTIONS}", slot)
        assertEquals("it is empty until another plugin fills it", 0, slot!!.childrenCount)
        val action = object : DumbAwareAction("Other plugin's action", null, AllIcons.Actions.Help) {
            override fun actionPerformed(e: AnActionEvent) = Unit
        }
        slot.add(action)
        try {
            assertEquals(today + "Other plugin's action", buttons())
        } finally {
            slot.remove(action)
        }
        assertEquals("gone when the other plugin is", today, buttons())
    }

    private fun selected(): SelectedFlow? = SelectedFlow.KEY.getData(DataManager.getInstance().getDataContext(panel))

    fun testTellsActionsWhichFlowIsSelected() {
        // The headless stand-in never asks the panel
        HeadlessDataManager.fallbackToProductionDataManager(testRootDisposable)
        assertNull("nothing compared yet", selected())
        val map = DemoShop.changeMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED)
        val flows = FlowBuilder(project).build(map)
        val root = Path.of("C:/repo")
        model.showSimpleCalls = false
        model.showForTests(ReviewSnapshot.Ready(root, map, flows))
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertNull("no row selected", selected())

        panel.select("OrderService.applyDiscount(Order, String)")
        val found = selected()!!
        assertEquals("POST /orders", found.flow.entryPoint.label)
        assertSame(map, found.map)
        assertEquals(root, found.root)
        assertFalse("as the tab shows it: without simple calls", "Order.setTotal" in names(found.flow.root))

        model.showSimpleCalls = true
        try {
            assertTrue("Order.setTotal" in names(selected()!!.flow.root))
        } finally {
            model.showSimpleCalls = false
        }

        panel.select("OrderService.cancel(Order)")
        assertNull("on no flow, and deleted: there is no method to follow", selected())
        panel.select("OrderService.discountPolicy")
        assertNull("a field calls nothing", selected())
        panel.select("class DiscountPolicy")
        assertNull("nor does a class", selected())
        panel.select("OrderServiceTest.addsUp()")
        assertNull("test code isn't traced", selected())
    }

    /** A job class no annotation starts: what a framework calls through an interface looks like this (shenyu's reconcilers). */
    private val sweeper = DemoShop.Changed(
        "src/main/java/shop/order/OrderSweeper.java",
        null,
        """
        package shop.order;
        public class OrderSweeper {
            private final OrderService orderService;
            public OrderSweeper(OrderService orderService) { this.orderService = orderService; }
            public void sweep(Order order) {
                order.setTotal(0);
                orderService.findById(1L);
                tidy();
            }
            void tidy() { }
        }
        """,
    )

    /**
     * Phase 6a: the changes "Not on any flow" are where a reviewer has least to go on. A changed method there is told as a
     * flow of its own, from the method on, as Flow from here does.
     */
    fun testTellsAChangedMethodOnNoFlowWithTheCallsItMakes() {
        HeadlessDataManager.fallbackToProductionDataManager(testRootDisposable)
        val map = DemoShop.changeMap(myFixture, DemoShop.DEMO + sweeper, DemoShop.DEMO_UNCHANGED)
        val flows = FlowBuilder(project).build(map)
        model.showSimpleCalls = false
        model.showForTests(ReviewSnapshot.Ready(Path.of("C:/repo"), map, flows))
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

        panel.select("OrderSweeper.sweep(Order)")
        val found = selected()!!
        assertEquals(EntryPoint(EntryPointKind.METHOD, "OrderSweeper.sweep"), found.flow.entryPoint)
        assertEquals("Not reached from an entry point: may be called dynamically (nothing in the code calls OrderSweeper.sweep)", found.reachedFrom)
        assertEquals(listOf("OrderSweeper.sweep", "OrderService.findById", "OrderRepository.findById", "OrderSweeper.tidy"), names(found.flow.root))
        assertEquals(listOf(ChangeKind.ADDED, ChangeKind.ADDED), listOf(found.flow.root, found.flow.root.children.last()).map { it.change })

        model.showSimpleCalls = true
        try {
            assertTrue("with the simple calls when they show: ${names(selected()!!.flow.root)}", "Order.setTotal" in names(selected()!!.flow.root))
        } finally {
            model.showSimpleCalls = false
        }
        panel.select("OrderSweeper.tidy()")
        assertEquals("Not reached from an entry point: may be called dynamically (nothing in the code calls OrderSweeper.sweep)", selected()!!.reachedFrom)
        panel.select("OrderSweeper")
        assertNull("a class's row is only a heading", selected())
        panel.select("OrderService.applyDiscount(Order, String)")
        assertEquals("one on a flow still tells that flow", "POST /orders", selected()!!.flow.entryPoint.label)
        assertNull(selected()!!.reachedFrom)
        assertNull("the Diagram tab still draws flows only", flows.flows.firstOrNull { it.entryPoint.kind == EntryPointKind.METHOD })
    }

    /** Phase 6a: the header says so while the project is imported, also when only that changed; the tree isn't built again. */
    fun testDuringAnImportTheHeaderSaysFlowsMayBeMissing() {
        HeadlessDataManager.fallbackToProductionDataManager(testRootDisposable)
        val map = DemoShop.changeMap(myFixture, DemoShop.DEMO + sweeper, DemoShop.DEMO_UNCHANGED)
        val done = ReviewSnapshot.Ready(Path.of("C:/repo"), map, FlowBuilder(project).build(map))
        val note = "The project is still being imported, so flows may be missing."
        model.showForTests(done.copy(importing = true))
        assertTrue(panel.headerText, note in panel.headerText)
        assertTrue("the rest stays: ${panel.headerText}", "Effort" in panel.headerText)
        panel.select("OrderSweeper.sweep(Order)")
        assertEquals("No entry point found yet: the project is still being imported", selected()!!.reachedFrom)

        model.showForTests(done)
        assertFalse(panel.headerText, note in panel.headerText)
        assertEquals("the selected row stays", "Not reached from an entry point: may be called dynamically (nothing in the code calls OrderSweeper.sweep)", selected()!!.reachedFrom)
    }

    /** Phase 7m: entry points that may not reach a change are said above the list as well, each with the word that fits there. */
    fun testTheHeaderSaysWhichEntryPointsOnlyACallOfManyClassesConnects() {
        val map = DemoShop.changeMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED)
        val flows = FlowBuilder(project).build(map)
        val ready = ReviewSnapshot.Ready(Path.of("C:/repo"), map, flows)
        model.showForTests(ready)
        assertFalse(panel.headerText, "20 or more classes" in panel.headerText)

        fun through(classes: Int, step: FlowStep) = step.copy(children = step.children.map { it.copy(under = listOf(listOf(Condition("one of these runs", classes = classes)))) })
        val orders = flows.flows.first { it.entryPoint.label == "POST /orders" }
        val root = through(20, orders.root).copy(change = null)
        model.showForTests(ready.copy(flows = flows.copy(flows = listOf(orders.copy(root = root)))))
        val said = "1 of the entry points only through a call that can run any of 20 or more classes (OrderController.create): which one it runs isn't known, so it may not reach a change."
        assertTrue(panel.headerText, said in panel.headerText)
        WholeText.withEachKindOfMetrics { WholeText.assertShown(panel, said, 150, 300, 900, 300) }
        WholeText.assertShown(panel, said, 900)
        // One pixel too narrow for the method's name: it goes on after the dot, not between two letters
        val text = WholeText.find(panel, said)
        val width = text.widthOf("(OrderController.create):") - 1 + 900 - text.width
        assertTrue(WholeText.assertShown(panel, said, width).any { it.endsWith("(OrderController.") })
    }

    /** Phase 6a: a long section starts with its classes folded, a short one open. A click on a class's row opens it. */
    fun testALongSectionStartsWithItsClassesFolded() {
        fun shown(name: String, classes: Int): List<String> {
            val files = (1..classes).map { n ->
                val body = (1..5).joinToString("\n") { "    void m$it() { }" }
                DemoShop.Changed("src/main/java/shop/$name$n.java", "package shop;\npublic class $name$n {\n}\n", "package shop;\npublic class $name$n {\n$body\n}\n")
            }
            val map = DemoShop.changeMap(myFixture, files)
            model.showForTests(ReviewSnapshot.Ready(Path.of("C:/repo"), map, FlowBuilder(project).build(map)))
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            return panel.visibleLabels()
        }
        assertEquals(listOf("Not on any flow", "A1", "A1.m1()", "A1.m2()", "A1.m3()", "A1.m4()", "A1.m5()"), shown("A", 1))
        assertEquals("20 changes are still open", 1 + 4 + 20, shown("B", 4).size)
        assertEquals(listOf("Not on any flow", "C1", "C2", "C3", "C4", "C5"), shown("C", 5))
        panel.select("C2.m3()")
        assertTrue("a folded change can still be gone to", "C2.m3()" in panel.visibleLabels())
        assertEquals("a big branch starts with its flows and sections only (phase 7r)", listOf("Not on any flow"), shown("D", 50))
    }

    private fun names(step: FlowStep): List<String> = listOf(step.method.display) + step.children.flatMap(::names)
}
