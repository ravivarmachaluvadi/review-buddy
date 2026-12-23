package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.graph.DemoShop
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs

/** What the Flows tab shows, as text: on the demo-shaped branch the tree reads POST /orders → … → OrderRepository.save. */
class FlowsTreeTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    /** Simple calls (here the getter and setter of Order) are hidden unless asked for. */
    fun testTheDemoShapedBranch() {
        val rows = FlowsTree.build(DemoShop.flowMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED))
        assertEquals(
            """
            POST /orders · 5 changed
              [ ] 1. OrderController.create(Order, String) · Signature changed
                [ ] 2. OrderService.placeOrder(Order, String) · Signature changed
                  [ ] 3. OrderService.calculateTotal(Order) · Modified
                  [ ] 4. OrderService.applyDiscount(Order, String) · Added
                    [ ] 5. DiscountPolicy.apply(long, String) · Added
                  OrderRepository.save · outside this project
            GET /orders/{id}/total · 1 changed
              [ ] 6. OrderController.total(Long) · Added
                OrderService.findById
                  OrderRepository.findById · outside this project
            Not on any flow · 6 changed
              DiscountPolicy · 3 changed
                [ ] 7. class DiscountPolicy · Added · class declarations aren't traced
                [ ] 8. DiscountPolicy.maxPercent · Added · fields aren't traced
                [ ] 9. new DiscountPolicy(int) · Added · may be created by a framework (nothing in the code creates DiscountPolicy)
              OrderService · 3 changed
                [ ] 10. OrderService.discountPolicy · Added · fields aren't traced
                [ ] 11. new OrderService(OrderRepository, DiscountPolicy) · Signature changed · may be created by a framework (nothing in the code creates OrderService)
                [ ] 12. OrderService.cancel(Order) · Deleted
            Tests · 2 changed
              OrderServiceTest · 2 changed
                [ ] 13. OrderServiceTest.addsUp() · Modified
                [ ] 14. OrderServiceTest.appliesVipDiscount() · Added
            """.trimIndent(),
            FlowsTree.lines(rows).joinToString("\n"),
        )
    }

    /**
     * A tick whose code changed says so in front of the signature: at the end of the row, a long signature pushed it out
     * of a narrow tool window (2b's run on #18919). The pieces are drawn left to right in this order.
     */
    fun testChangedSinceTickedComesBeforeTheSignature() {
        val member = io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember(
            io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType.METHOD, "shop.OrderService", "placeOrder", "placeOrder(Order, String)",
            "shop.OrderService#placeOrder(Order, String)", io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind.SIGNATURE_CHANGED, 3, 3,
        )
        val item = io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingItem(member, "src/shop/OrderService.java", io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingSection.FLOW, "POST /orders", null)
        val row = FlowsRow("OrderService.placeOrder(Order, String)", "Signature changed", item, 2)
        assertEquals(
            listOf("2. ", "changed since you ticked it · ", "OrderService.placeOrder(Order, String)", "  Signature changed"),
            FlowsTree.pieces(row, outdated = true).map { it.text },
        )
        assertEquals(listOf("2. ", "OrderService.placeOrder(Order, String)", "  Signature changed"), FlowsTree.pieces(row, outdated = false).map { it.text })
        assertEquals(FlowsTree.PieceKind.OUTDATED, FlowsTree.pieces(row, outdated = true)[1].kind)
    }

    /** "Show simple calls" brings back every call the walk found, in the order they run (phase 4h-2). */
    fun testSimpleCallsShowWhenAsked() {
        val rows = FlowsTree.build(DemoShop.flowMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED), showSimpleCalls = true)
        assertEquals(
            """
            POST /orders · 5 changed
              [ ] 1. OrderController.create(Order, String) · Signature changed
                [ ] 2. OrderService.placeOrder(Order, String) · Signature changed
                  [ ] 3. OrderService.calculateTotal(Order) · Modified
                    Order.getTotal
                  Order.setTotal
                  [ ] 4. OrderService.applyDiscount(Order, String) · Added
                    Order.getTotal
                    [ ] 5. DiscountPolicy.apply(long, String) · Added
                    Order.setTotal
                  OrderRepository.save · outside this project
            GET /orders/{id}/total · 1 changed
              [ ] 6. OrderController.total(Long) · Added
                OrderService.findById
                  OrderRepository.findById · outside this project
                Order.getTotal
            Not on any flow · 6 changed
              DiscountPolicy · 3 changed
                [ ] 7. class DiscountPolicy · Added · class declarations aren't traced
                [ ] 8. DiscountPolicy.maxPercent · Added · fields aren't traced
                [ ] 9. new DiscountPolicy(int) · Added · may be created by a framework (nothing in the code creates DiscountPolicy)
              OrderService · 3 changed
                [ ] 10. OrderService.discountPolicy · Added · fields aren't traced
                [ ] 11. new OrderService(OrderRepository, DiscountPolicy) · Signature changed · may be created by a framework (nothing in the code creates OrderService)
                [ ] 12. OrderService.cancel(Order) · Deleted
            Tests · 2 changed
              OrderServiceTest · 2 changed
                [ ] 13. OrderServiceTest.addsUp() · Modified
                [ ] 14. OrderServiceTest.appliesVipDiscount() · Added
            """.trimIndent(),
            FlowsTree.lines(rows).joinToString("\n"),
        )
    }

    fun testEveryChangedMemberHasOneTickBoxKeyAndTheTicksShow() {
        val map = DemoShop.flowMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED)
        val rows = FlowsTree.build(map)

        // A tick box on exactly the reading order's members, each numbered by its place in it
        val ticked = HashSet<String>()
        fun visit(row: FlowsRow) {
            row.item?.let {
                ticked += it.member.key
                assertEquals(row.label, map.readingOrder.indexOf(it) + 1, row.order)
            }
            row.children.forEach(::visit)
        }
        rows.forEach(::visit)
        assertEquals(map.readingOrder.map { it.member.key }.toSet(), ticked)

        // The same key ticked shows on every row that has it
        val lines = FlowsTree.lines(rows) { it == "shop.order.OrderService#placeOrder(Order,String)" }
        assertEquals(lines.joinToString("\n"), 1, lines.count { it.contains("[x]") })
        assertTrue(lines.single { it.contains("[x]") }.trim().startsWith("[x] 2. OrderService.placeOrder"))
    }

    fun testAFlowOpensItsEntryPointsMethodAndStepsOpenTheirs() {
        val rows = FlowsTree.build(DemoShop.flowMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED))
        val post = rows.first()
        assertEquals("OrderController.create", post.method?.display)
        assertEquals("POST /orders", post.entryPoint?.label)
        val save = post.children.single().children.single().children.last()
        assertEquals("OrderRepository.save", save.label)
        assertTrue("library code has nowhere to open", save.method!!.outsideProject)
    }

    /** "Copy as Text": what the tab shows, header first, so it can be pasted into a pull request comment. */
    fun testCopyAsTextHasTheHeaderTicksAndChangedSinceTicked() {
        val map = DemoShop.flowMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED)
        val placeOrder = "shop.order.OrderService#placeOrder(Order,String)"
        val calculateTotal = "shop.order.OrderService#calculateTotal(Order)"
        val text = FlowsTree.text(
            branch = "feature/order-discount",
            base = "master",
            effort = map.effort,
            progress = "1 of 14 reviewed",
            rows = FlowsTree.build(map),
            ticked = { it == placeOrder },
            outdated = { it == calculateTotal },
        )
        val lines = text.lines()
        assertEquals("Review Buddy: feature/order-discount compared with master", lines[0])
        assertEquals("Effort ${map.effort.score} of 5 · 1 of 14 reviewed", lines[1])
        assertEquals(map.effort.breakdown, lines[2])
        assertEquals("", lines[3])
        assertEquals("POST /orders · 5 changed", lines[4])
        assertTrue(text, "    [x] 2. OrderService.placeOrder(Order, String) · Signature changed" in lines)
        assertTrue(text, "      [ ] 3. OrderService.calculateTotal(Order) · Modified · changed since you ticked it" in lines)
        assertEquals(text, 1, lines.count { it.endsWith("changed since you ticked it") })
        assertTrue("ends with the last test", lines.last().endsWith("14. OrderServiceTest.appliesVipDiscount() · Added"))
    }

    /** A getter this branch changed is a change to review, not a simple call: it stays, tick box and all. */
    fun testAChangedGetterIsNeverHidden() {
        val order = "src/main/java/shop/order/Order.java"
        val base = DemoShop.DEMO_UNCHANGED.getValue(order)
        val changed = DemoShop.DEMO + DemoShop.Changed(order, base, base.replace("{ return total; }", "{ return this.total; }"))
        val rows = FlowsTree.build(DemoShop.flowMap(myFixture, changed, DemoShop.DEMO_UNCHANGED - order))
        val lines = FlowsTree.lines(rows)
        assertTrue(lines.joinToString("\n"), lines.any { it.trim().matches(Regex("""\[ ] \d+\. Order\.getTotal\(\) · Modified""")) })
        assertFalse("the unchanged setter is still hidden", lines.any { "Order.setTotal" in it })
    }

    fun testAnEmptyBranchHasNoRows() {
        assertEquals(emptyList<FlowsRow>(), FlowsTree.build(DemoShop.flowMap(myFixture, emptyList())))
    }
}
