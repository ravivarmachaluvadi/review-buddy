package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.pom.java.LanguageLevel
import com.intellij.testFramework.IdeaTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/**
 * From a branch's change map to flows and a reading order, on [DemoShop]'s demo-shaped branch and small cases.
 */
class FlowBuilderTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun build(changed: List<DemoShop.Changed>, unchanged: Map<String, String> = emptyMap()): FlowMap =
        DemoShop.flowMap(myFixture, changed, unchanged)

    fun testTheDemoShapedRepoGivesPostOrdersToOrderRepositorySave() {
        val flows = build(DemoShop.DEMO, DemoShop.DEMO_UNCHANGED)
        assertEquals(listOf("POST /orders", "GET /orders/{id}/total"), flows.flows.map { it.entryPoint.label })
        // In the order they run (phase 4h-2): `order.setTotal(calculateTotal(order))` runs calculateTotal first, and
        // `order.setTotal(discountPolicy.apply(order.getTotal(), code))` runs getTotal, then apply, then setTotal
        assertEquals(
            listOf(
                "POST /orders → OrderService.placeOrder → OrderService.calculateTotal → Order.getTotal",
                "POST /orders → OrderService.placeOrder → Order.setTotal",
                "POST /orders → OrderService.placeOrder → OrderService.applyDiscount → Order.getTotal",
                "POST /orders → OrderService.placeOrder → OrderService.applyDiscount → DiscountPolicy.apply",
                "POST /orders → OrderService.placeOrder → OrderService.applyDiscount → Order.setTotal",
                "POST /orders → OrderService.placeOrder → OrderRepository.save [outside this project]",
            ),
            FlowText.paths(flows.flows[0]),
        )
        assertEquals(
            listOf(
                "GET /orders/{id}/total → OrderService.findById → OrderRepository.findById [outside this project]",
                "GET /orders/{id}/total → Order.getTotal",
            ),
            FlowText.paths(flows.flows[1]),
        )
    }

    fun testTheReadingOrder() {
        // Flows first, callers before callees; then changed members on no flow, with the reason; tests last.
        // OrderMapper.toDto only changed whitespace, so it isn't listed at all.
        assertEquals(
            listOf(
                "On a flow · POST /orders · OrderController.create(Order, String)",
                "On a flow · POST /orders · OrderService.placeOrder(Order, String)",
                "On a flow · POST /orders · OrderService.calculateTotal(Order)",
                "On a flow · POST /orders · OrderService.applyDiscount(Order, String)",
                "On a flow · POST /orders · DiscountPolicy.apply(long, String)",
                "On a flow · GET /orders/{id}/total · OrderController.total(Long)",
                "Not on any flow · class DiscountPolicy · class declarations aren't traced",
                "Not on any flow · DiscountPolicy.maxPercent · fields aren't traced",
                "Not on any flow · new DiscountPolicy(int) · may be created by a framework (nothing in the code creates DiscountPolicy)",
                "Not on any flow · OrderService.discountPolicy · fields aren't traced",
                "Not on any flow · new OrderService(OrderRepository, DiscountPolicy) · may be created by a framework (nothing in the code creates OrderService)",
                "Not on any flow · OrderService.cancel(Order) · deleted on this branch",
                "Tests · OrderServiceTest.addsUp()",
                "Tests · OrderServiceTest.appliesVipDiscount()",
            ),
            FlowText.readingOrder(build(DemoShop.DEMO, DemoShop.DEMO_UNCHANGED)),
        )
    }

    fun testTheEffortScoreCountsMainCodeTestsSignaturesAndFlows() {
        val effort = build(DemoShop.DEMO, DemoShop.DEMO_UNCHANGED).effort
        // Main code: create, total, OrderService(..), placeOrder, calculateTotal, applyDiscount, cancel, DiscountPolicy(int), apply.
        // Flows: POST /orders reaches placeOrder and more through create, so it counts; GET /orders/{id}/total changes only
        // its own entry method (total), so there is no path to follow and it adds nothing.
        assertTrue(effort.breakdown, effort.breakdown.startsWith("9 main-code methods × 1 + 2 test methods × 0.25 + 3 signature changes × 1 + 1 multi-step flow × 2 + 0 risk hints × 1 = 14.5 points"))
    }

    /** The tool window finds the risk hints first and passes their number in (phase 4a-2). */
    fun testTheEffortScoreCountsTheRiskHintsItIsGiven() {
        val map = DemoShop.changeMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED)
        val effort = FlowBuilder(project).build(map, hints = 3).effort
        assertTrue(effort.breakdown, effort.breakdown.startsWith("9 main-code methods × 1 + 2 test methods × 0.25 + 3 signature changes × 1 + 1 multi-step flow × 2 + 3 risk hints × 1 = 17.5 points → 3 of 5"))
    }

    /** Seen on apache/dolphinscheduler #18919: 23 endpoints, each changing only itself, made a small PR score 5 of 5. */
    fun testFlowsWhoseOnlyChangeIsTheEntryMethodAddNoEffort() {
        val flows = build(DemoShop.DEMO, DemoShop.DEMO_UNCHANGED)
        assertEquals(2, flows.flows.size)
        assertEquals(1, FlowBuilder.multiStepFlows(flows.flows))
    }

    fun testFlowsReachingMoreChangedMethodsComeFirstAndEachMethodIsReadOnce() {
        val service = """
            package shop;
            public class Stock {
                public void shared() { int a = 1; }
                public void onlyA() { int a = 1; }
            }
        """
        val controller = """
            package shop;
            import org.springframework.web.bind.annotation.*;
            @RestController
            public class StockController {
                private Stock stock;
                @GetMapping("/b") public void b() { stock.shared(); }
                @GetMapping("/a") public void a() { stock.shared(); stock.onlyA(); }
            }
        """
        val flows = build(
            listOf(DemoShop.Changed("src/main/java/shop/Stock.java", service, service.replace("int a = 1;", "int a = 2;"))),
            mapOf("src/main/java/shop/StockController.java" to controller),
        )
        assertEquals(listOf("GET /a", "GET /b"), flows.flows.map { it.entryPoint.label })
        assertEquals(
            listOf("On a flow · GET /a · Stock.shared()", "On a flow · GET /a · Stock.onlyA()"),
            FlowText.readingOrder(flows),
        )
    }

    /** A file of package `shop` whose `int a = 1;` lines become `int a = 2;` on the branch: each method holding one is Modified. */
    private fun changed(name: String, code: String) = DemoShop.Changed("src/main/java/shop/$name.java", code, code.replace("int a = 1;", "int a = 2;"))

    private fun unchanged(vararg files: Pair<String, String>) = files.associate { (name, code) -> "src/main/java/shop/$name.java" to code }

    /**
     * Phase 4h-2: the steps under one parent are listed in the order the parent runs them, not the order the walks up
     * found them. Alpha.java comes first in the change map, so its methods were walked first and listed first, though
     * `x()` runs `beta.run()` first, and `y()` runs `beta.give()` before the `alpha.take(…)` it is the argument of. The
     * reading order follows the tree.
     */
    fun testStepsUnderOneParentAreInTheOrderTheyRun() {
        val alpha = """
            package shop;
            public class Alpha {
                public void run() { int a = 1; }
                public void take(int value) { int a = 1; }
            }
        """
        val beta = """
            package shop;
            public class Beta {
                public void run() { int a = 1; }
                public int give() { int a = 1; return a; }
            }
        """
        val api = """
            package shop;
            import org.springframework.web.bind.annotation.*;
            @RestController
            public class Api {
                private Alpha alpha;
                private Beta beta;
                @GetMapping("/x") public void x() { beta.run(); alpha.run(); }
                @GetMapping("/y") public void y() { alpha.take(beta.give()); }
            }
        """
        val flows = build(listOf(changed("Alpha", alpha), changed("Beta", beta)), unchanged("Api" to api))
        assertEquals(listOf("GET /x", "GET /y"), flows.flows.map { it.entryPoint.label })
        assertEquals(listOf("GET /x → Beta.run", "GET /x → Alpha.run"), FlowText.paths(flows.flows[0]))
        assertEquals(listOf("GET /y → Beta.give", "GET /y → Alpha.take"), FlowText.paths(flows.flows[1]))
        assertEquals(
            listOf(
                "On a flow · GET /x · Beta.run()",
                "On a flow · GET /x · Alpha.run()",
                "On a flow · GET /y · Beta.give()",
                "On a flow · GET /y · Alpha.take(int)",
            ),
            FlowText.readingOrder(flows),
        )
    }

    /** Rules' methods are written third, second, first, so the walks up find them in that order. */
    private val rules = """
        package shop;
        public class Rules {
            public static void third() { int a = 1; }
            public static Rules second() { int a = 1; return null; }
            public static void first() { int a = 1; }
        }
    """

    /**
     * A constructor runs its parent class's constructor first, then its class's field initializers in the order they
     * are written, then its own body (here no `super()` is written: Java's implicit one runs).
     */
    fun testAConstructorRunsItsParentsConstructorAndItsFieldsBeforeItsBody() {
        val flows = build(
            listOf(changed("Rules", rules)),
            unchanged(
                "Base" to "package shop; public class Base { public Base() { Rules.first(); } }",
                "Job" to "package shop; public class Job extends Base { private final Rules rules = Rules.second(); public Job() { Rules.third(); } }",
                "Api" to "package shop; import org.springframework.web.bind.annotation.*; @RestController public class Api { @PostMapping(\"/jobs\") public void create() { new Job(); } }",
            ),
        )
        assertEquals(
            listOf("POST /jobs → new Job → new Base → Rules.first", "POST /jobs → new Job → Job.rules → Rules.second", "POST /jobs → new Job → Rules.third"),
            FlowText.paths(flows.flows.single()),
        )
    }

    /** Java 25 creates the class of an instance `main` before it runs `main`, so that creation is listed first. */
    fun testAnInstanceMainCreatesItsClassBeforeItsBodyRuns() {
        IdeaTestUtil.withLevel(module, LanguageLevel.JDK_25) {
            val flows = build(
                listOf(changed("Rules", rules)),
                unchanged("Reprice" to "package shop; public class Reprice { private final Rules rules = Rules.second(); void main() { Rules.third(); } }"),
            )
            assertEquals(
                listOf("main Reprice → new Reprice → Reprice.rules → Rules.second", "main Reprice → Rules.third"),
                FlowText.paths(flows.flows.single()),
            )
        }
    }

    /**
     * `new Cart()` of a class with no constructor written runs Java's own constructor there, where it is written. That
     * constructor runs Cart's fields in the order they are written, and a field lists the calls its initializer makes in
     * the order they run (here a lambda's: first, then third).
     */
    fun testANewOfAClassWithNoConstructorIsListedWhereItRuns() {
        // Written last to first, so the walks up find them in that order
        val calls = """
            package shop;
            public class Calls {
                public static void fourth() { int a = 1; }
                public static void third() { int a = 1; }
                public static void second() { int a = 1; }
                public static Object first() { int a = 1; return null; }
            }
        """
        val flows = build(
            listOf(changed("Calls", calls)),
            unchanged(
                "Cart" to "package shop; public class Cart { private final Object one = Calls.first(); private final Runnable two = () -> { Calls.second(); Calls.third(); }; }",
                "Api" to "package shop; import org.springframework.web.bind.annotation.*; @RestController public class Api { @PostMapping(\"/carts\") public void create() { new Cart(); Calls.fourth(); } }",
            ),
        )
        assertEquals(
            listOf(
                "POST /carts → new Cart → Cart.one → Calls.first",
                "POST /carts → new Cart → Cart.two → Calls.second",
                "POST /carts → new Cart → Cart.two → Calls.third",
                "POST /carts → Calls.fourth",
            ),
            FlowText.paths(flows.flows.single()),
        )
    }

    /**
     * Seen on dolphinscheduler #18830: an interface method added on the branch shows under the method that calls its
     * implementation, which doesn't call the interface method by that name. Not found in the parent's run order, it keeps
     * its place after the steps that are.
     */
    fun testAStepTheParentDoesNotCallByNameComesAfterTheOnesItDoes() {
        val members = "package shop; public interface Members { }"
        val impl = """
            package shop;
            public class MembersImpl implements Members {
                public void list() { int a = 1; }
                public void page() { list(); other(); }
                void other() { int a = 1; }
            }
        """
        val api = """
            package shop;
            import org.springframework.web.bind.annotation.*;
            @RestController
            public class Api {
                private MembersImpl members;
                @GetMapping("/members") public void page() { members.page(); }
            }
        """
        val flows = build(
            listOf(DemoShop.Changed("src/main/java/shop/Members.java", members, members.replace("{ }", "{ void list(); }")), changed("MembersImpl", impl)),
            unchanged("Api" to api),
        )
        assertEquals(
            listOf("GET /members → MembersImpl.page → MembersImpl.list", "GET /members → MembersImpl.page → MembersImpl.other", "GET /members → MembersImpl.page → Members.list"),
            FlowText.paths(flows.flows.single()),
        )
    }

    // ---- phase 4i-3: an interface method and its only implementation, for the diagrams ----

    private val membersApi = """
        package shop;
        import org.springframework.web.bind.annotation.*;
        @RestController
        public class Api {
            private MembersImpl members;
            @GetMapping("/members") public void page() { members.page(); }
        }
    """

    private val membersImpl = """
        package shop;
        public class MembersImpl implements Members {
            public void list() { int a = 1; }
            public void page() { list(); }
        }
    """

    /** `Members` gains `list()`, and `MembersImpl.list` changes: both are on GET /members, side by side. */
    private fun membersFlow(members: String, vararg more: Pair<String, String>): Flow = build(
        listOf(DemoShop.Changed("src/main/java/shop/Members.java", members, members.replace("{ }", "{ void list(); }")), changed("MembersImpl", membersImpl)),
        unchanged("Api" to membersApi) + more.associate { (path, code) -> path to code },
    ).flows.single()

    /**
     * Seen on #18830: `WorkerGroupService.queryWorkerGroupMemberships` beside `WorkerGroupServiceImpl`'s. The flow records
     * the pair, so the diagrams can draw one box; the tree itself keeps both, for the Flows tab and the ticks.
     */
    fun testAnInterfaceMethodWithOneImplementationIsRecordedWithIt() {
        val flow = membersFlow("package shop; public interface Members { }")
        assertEquals(mapOf("shop.Members#list()" to "shop.MembersImpl#list()"), flow.implementations)
        assertEquals(
            listOf("GET /members → MembersImpl.page → MembersImpl.list", "GET /members → MembersImpl.page → Members.list"),
            FlowText.paths(flow),
        )
    }

    /** The same for an abstract method of an abstract class. */
    fun testAnAbstractMethodWithOneImplementationIsRecordedWithIt() {
        val base = "package shop; public abstract class Members { }"
        val impl = membersImpl.replace("implements Members", "extends Members")
        val flow = build(
            listOf(DemoShop.Changed("src/main/java/shop/Members.java", base, base.replace("{ }", "{ public abstract void list(); }")), changed("MembersImpl", impl)),
            unchanged("Api" to membersApi),
        ).flows.single()
        assertEquals(mapOf("shop.Members#list()" to "shop.MembersImpl#list()"), flow.implementations)
    }

    /** Quiet case: with a second implementation in main code, which one runs isn't known, so nothing is recorded. */
    fun testTwoImplementationsRecordNothing() {
        val other = "src/main/java/shop/OtherMembers.java" to "package shop; public class OtherMembers implements Members { public void list() { } }"
        assertEquals(emptyMap<String, String>(), membersFlow("package shop; public interface Members { }", other).implementations)
    }

    /** An implementation in test code (a fake) doesn't count against the only main-code one. */
    fun testATestImplementationDoesNotCount() {
        val fake = "src/test/java/shop/FakeMembers.java" to "package shop; public class FakeMembers implements Members { public void list() { } }"
        assertEquals(mapOf("shop.Members#list()" to "shop.MembersImpl#list()"), membersFlow("package shop; public interface Members { }", fake).implementations)
    }

    /** Quiet case: a default method has a body of its own, which is code to read, so it is never merged away. */
    fun testADefaultMethodRecordsNothing() {
        val base = "package shop; public interface Members { }"
        val flows = build(
            listOf(DemoShop.Changed("src/main/java/shop/Members.java", base, base.replace("{ }", "{ default void list() { int b = 0; } }")), changed("MembersImpl", membersImpl)),
            unchanged("Api" to membersApi),
        )
        assertEquals(emptyMap<String, String>(), flows.flows.single().implementations)
    }

    fun testAnEmptyBranchHasNoFlowsAndNothingToRead() {
        val flows = build(emptyList())
        assertEquals(emptyList<Flow>(), flows.flows)
        assertEquals(emptyList<String>(), FlowText.readingOrder(flows))
        assertEquals(1, flows.effort.score)
    }

    // ---- phase 6b ----

    /**
     * apache/shenyu #9237 in small: the changed parser methods were all "Not on any flow", because only the Kubernetes
     * client calls `HTTPRouteReconciler.reconcile`. Now it starts their flow.
     */
    fun testAReconcilerStartsTheFlowOfTheParserItCalls() {
        val parser = """
            package shop;
            public class RouteParser {
                public void parse() { int a = 1; filters(); selectors(); }
                private void filters() { int a = 1; }
                private void selectors() { int a = 1; }
            }
        """
        val reconciler = """
            package shop;
            import io.kubernetes.client.extended.controller.reconciler.*;
            public class RouteReconciler implements Reconciler {
                private RouteParser parser;
                @Override public Result reconcile(Request request) { parser.parse(); return null; }
            }
        """
        val flows = build(listOf(changed("RouteParser", parser)), unchanged("RouteReconciler" to reconciler))
        assertEquals(
            listOf("Reconciler RouteReconciler.reconcile → RouteParser.parse → RouteParser.filters", "Reconciler RouteReconciler.reconcile → RouteParser.parse → RouteParser.selectors"),
            FlowText.paths(flows.flows.single()),
        )
        assertEquals(
            listOf("RouteParser.parse()", "RouteParser.filters()", "RouteParser.selectors()").map { "On a flow · Reconciler RouteReconciler.reconcile · $it" },
            FlowText.readingOrder(flows),
        )
        assertEquals("Reached from 1 entry point: Reconciler RouteReconciler.reconcile", FlowText.entryPoints(flows))
    }

    /**
     * An endpoint added to an API interface and to the controller that implements it is one flow, "GET /orders", with the
     * pair recorded for the diagrams. It leads nowhere else, so it adds no multi-step flow to the effort.
     */
    fun testAnEndpointWrittenOnAnInterfaceIsOneFlow() {
        val api = "package shop; import org.springframework.web.bind.annotation.*; public interface OrderApi { @GetMapping(\"/orders\") String list(); }"
        val controller = "package shop; @org.springframework.web.bind.annotation.RestController public class OrderController implements OrderApi { public String list() { return \"\"; } }"
        val flows = build(listOf(DemoShop.Changed("src/main/java/shop/OrderApi.java", null, api), DemoShop.Changed("src/main/java/shop/OrderController.java", null, controller)))
        assertEquals(listOf("GET /orders → OrderApi.list"), flows.flows.flatMap(FlowText::paths))
        assertEquals("OrderController.list", flows.flows.single().root.method.display)
        assertEquals(mapOf("shop.OrderApi#list()" to "shop.OrderController#list()"), flows.flows.single().implementations)
        assertEquals(0, FlowBuilder.multiStepFlows(flows.flows))
        assertEquals(
            listOf("OrderController.list()", "OrderApi.list()").map { "On a flow · GET /orders · $it" },
            FlowText.readingOrder(flows).filter { it.startsWith("On a flow") },
        )
    }
}
