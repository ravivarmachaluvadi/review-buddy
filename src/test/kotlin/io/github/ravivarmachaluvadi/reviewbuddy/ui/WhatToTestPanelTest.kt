package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.graph.DemoShop
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowMap
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MethodNode
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import io.github.ravivarmachaluvadi.reviewbuddy.testing.MethodTests
import io.github.ravivarmachaluvadi.reviewbuddy.testing.TestMap
import io.github.ravivarmachaluvadi.reviewbuddy.testing.TestPoint
import java.nio.file.Path

/** The "What to test" tab (phase 7a), the real panel in a headless IDE, on the demo's branch. */
class WhatToTestPanelTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private lateinit var model: BranchReviewModel
    private lateinit var panel: WhatToTestPanel
    private lateinit var map: ChangeMap
    private lateinit var flows: FlowMap
    private val opened = ArrayList<TestsRow>()

    private fun test(name: String) = MethodNode("shop.$name()", name, "/x/$name.java", 3)
    private val placeOrder = "shop.order.OrderService#placeOrder(Order,String)"
    private val apply = "shop.discount.DiscountPolicy#apply(long,String)"
    private val calculate = "shop.order.OrderService#calculateTotal(Order)"
    private val create = "shop.order.OrderController#create(Order,String)"
    private val constructor = "shop.order.OrderService#OrderService(OrderRepository,DiscountPolicy)"
    private val tests by lazy {
        TestMap(
            linkedMapOf(
                create to MethodTests(cut = true),
                placeOrder to MethodTests(),
                calculate to MethodTests(listOf(test("OrderServiceTest.addsUp")), 1),
                apply to MethodTests((1..7).map { test("PolicyTest.t$it") }, 3),
                constructor to null,
            ),
            mapOf(placeOrder to listOf(TestPoint("branch `discountCode != null`: with null and with a value", 12))),
        )
    }

    override fun setUp() {
        super.setUp()
        map = DemoShop.changeMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED)
        flows = FlowBuilder(project).build(map)
        model = BranchReviewModel(project)
        Disposer.register(testRootDisposable, model)
        panel = WhatToTestPanel(project, model) { _, row -> opened += row }
        Disposer.register(testRootDisposable, panel)
    }

    private fun show(tests: TestMap? = this.tests, error: String? = null, flows: FlowMap? = this.flows, importing: Boolean = false) =
        model.showForTests(ReviewSnapshot.Ready(Path.of("."), map, flows, tests = tests, testsError = error, importing = importing))

    fun testEachFlowWithTheMethodsNoTestReachesFirst() {
        show()
        assertEquals("2 of 4 changed methods: no test found that reaches them · 1 not found in the open project", panel.title)
        assertEquals(
            """
            POST /orders · 2 of 4 without a test found
              OrderController.create(Order, String) · no test found that reaches it (the search stopped at its limit)
              OrderService.placeOrder(Order, String) · no test found that reaches it
                branch `discountCode != null`: with null and with a value
              OrderService.calculateTotal(Order) · 1 test calls it
                OrderServiceTest.addsUp
              DiscountPolicy.apply(long, String) · 7 tests reach it, through 2 other methods
                PolicyTest.t1
                PolicyTest.t2
                PolicyTest.t3
                PolicyTest.t4
                PolicyTest.t5
                and 2 more
            Not on any flow
              new OrderService(OrderRepository, DiscountPolicy) · not found in the open project
            """.trimIndent(),
            TestsTree.lines(panel.rows).joinToString("\n"),
        )
    }

    /** Also when the flow comes to the tested ones first. */
    fun testAMethodWithoutATestMovesUp() {
        show(TestMap(linkedMapOf(create to MethodTests(listOf(test("ATest.a")), 1), placeOrder to MethodTests(listOf(test("ATest.b")), 1), calculate to MethodTests()), emptyMap()))
        assertEquals(
            listOf("OrderService.calculateTotal(Order)", "OrderController.create(Order, String)", "OrderService.placeOrder(Order, String)"),
            panel.rows.single().children.map { it.label },
        )
    }

    /** On a second flow the method stands again with what was found, its details folded, and copied only once. */
    fun testAMethodOnSeveralFlowsHasItsDetailsOnce() {
        val flow = flows.flows.first { it.entryPoint.label == "POST /orders" }
        val second = flow.copy(entryPoint = flow.entryPoint.copy(label = "PUT /orders"))
        show(TestMap(tests.methods.filterKeys { it == placeOrder }, tests.points), flows = flows.copy(flows = listOf(flow, second)))
        val row = "OrderService.placeOrder(Order, String)"
        val point = "branch `discountCode != null`: with null and with a value"
        assertEquals(listOf("POST /orders", row, point, "PUT /orders", row), panel.openRows())
        assertEquals(listOf("POST /orders · 1 of 1 without a test found", "  $row · no test found that reaches it", "    $point", "PUT /orders · 1 of 1 without a test found", "  $row · no test found that reaches it"), TestsTree.lines(panel.rows))
        assertEquals("still there to unfold", point, panel.rows[1].children.single().children.single().label)
    }

    /** Above 300 rows only the flows show. A tree opens the parents of a row it is told to fold, so on metersphere 631 of 725 flows stood open, and the first one closed (phase 7r). */
    fun testALargeBranchStartsWithItsFlowsFolded() {
        val flow = flows.flows.first { it.entryPoint.label == "POST /orders" }
        val both = flows.copy(flows = listOf(flow, flow.copy(entryPoint = flow.entryPoint.copy(label = "PUT /orders"))))
        fun open(points: Int): List<String> {
            show(TestMap(tests.methods.filterKeys { it == placeOrder }, mapOf(placeOrder to (1..points).map { TestPoint("point $it", 12) })), flows = both)
            return panel.openRows()
        }
        val row = "OrderService.placeOrder(Order, String)"
        assertEquals("300 rows are all open, but for what stands again", listOf("POST /orders", row) + (1..148).map { "point $it" } + listOf("PUT /orders", row), open(148))
        assertEquals("302 rows", listOf("POST /orders", "PUT /orders"), open(149))
    }

    fun testItIsDrawnAsItIsCopied() {
        show()
        assertEquals(TestsTree.lines(panel.rows).map { it.trim().replace(" · ", "  ") }, panel.drawnRows().map { it.text })
        val copied = panel.copyText()!!.lines()
        assertEquals("Review Buddy: what to test on feature/order-discount compared with master", copied[0])
        assertEquals(panel.title, copied[1])
        assertEquals(TestsTree.lines(panel.rows), copied.drop(4))
    }

    /** "No test found" isn't "not tested", and the tab says what it can't see. */
    fun testItSaysWhatItCannotSee() {
        show()
        assertEquals("Not seen: calls by reflection or to a URL (MockMvc), calls IntelliJ can't work out, and tests in other repositories. A call to a mock doesn't count. A test that reaches a method may still skip some of its branches.", panel.detail)
        show(TestMap(mapOf(placeOrder to MethodTests()), emptyMap(), testCode = false))
        assertTrue(panel.detail, panel.detail.startsWith("This project has no Java test code that IntelliJ sees. "))
        show(importing = true)
        assertTrue(panel.detail, panel.detail.startsWith("The project is still being imported, so tests may be missing. "))
    }

    fun testWhileItLooksWhenItFailsAndWhenThereIsNothing() {
        show(tests = null)
        assertEquals("Finding the tests…", panel.title)
        assertEquals(emptyList<TestsRow>(), panel.rows)
        assertNull(panel.copyText())
        show(tests = null, error = "IllegalStateException: boom")
        assertEquals("Couldn't find the tests: IllegalStateException: boom", panel.title)
        show(TestMap(emptyMap(), emptyMap()))
        assertEquals("No changed method to test", panel.title)
        show(TestMap(mapOf(calculate to tests.methods[calculate]), emptyMap()))
        assertEquals("A test was found for the 1 changed method", panel.title)
        model.showForTests(ReviewSnapshot.Message("No branch", "Check out one"))
        assertEquals("No branch", panel.title)
        assertEquals(emptyList<TestsRow>(), panel.rows)
    }

    /** Without the flows the methods are still there, in one list. */
    fun testWhenTheFlowsFailed() {
        show(flows = null)
        assertEquals("Changed methods · 2 of 4 without a test found", TestsTree.lines(panel.rows).first())
        assertEquals(1, panel.rows.size)
    }

    fun testADoubleClickOpensTheMethodThePointAndTheTest() {
        show()
        val flow = panel.rows.first()
        val place = flow.children[1]
        listOf(flow, place, place.children.single(), flow.children[2].children.single(), flow.children[3].children.last()).forEach(panel::activate)
        assertEquals("a flow and \"and 2 more\" open nothing", 3, opened.size)
        assertEquals(placeOrder, opened[0].member?.key)
        assertEquals(12, opened[1].line)
        assertEquals("OrderServiceTest.addsUp", opened[2].test?.display)
    }
}
