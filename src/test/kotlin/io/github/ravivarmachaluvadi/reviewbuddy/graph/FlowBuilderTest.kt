package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.pom.java.LanguageLevel
import com.intellij.testFramework.IdeaTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.FlowFromHere
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.ui.FlowsTree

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

    /**
     * A class moved to another module (hawkbit #2833: `AuditContextProvider`) is deleted in one file and added in another,
     * under the same name. The one that is there now is followed and coloured; the deleted one keeps its own row.
     */
    fun testAClassMovedToAnotherModuleIsFollowedWhereItIsNow() {
        val rules = "package shop;\npublic class Rules { public int first() { return 1; } }"
        val controller = """
            package shop;
            import org.springframework.web.bind.annotation.*;
            @RestController
            public class WeighController {
                private final Rules rules = new Rules();
                @GetMapping("/w") public int weigh() { return rules.first(); }
            }
        """
        val map = DemoShop.changeMap(
            myFixture,
            listOf(
                DemoShop.Changed("src/main/java/shop/Rules.java", null, rules),
                DemoShop.Changed("web/src/main/java/shop/Rules.java", rules, null),
            ),
            mapOf("src/main/java/shop/WeighController.java" to controller),
        )
        val flows = FlowBuilder(project).build(map)
        assertEquals(listOf("GET /w → Rules.first"), flows.flows.flatMap(FlowText::paths))
        assertEquals(
            listOf(
                "On a flow · GET /w · Rules.first()",
                "Not on any flow · class Rules · class declarations aren't traced",
                "Not on any flow · class Rules · class declarations aren't traced",
                "Not on any flow · Rules.first() · deleted on this branch",
            ),
            FlowText.readingOrder(flows),
        )
        assertEquals(ChangeKind.ADDED, FlowFromHere.changesOf(map).getValue("shop.Rules#first()"))
        val step = FlowsTree.build(flows).first().children.single().children.single()
        assertEquals("Added", step.detail)
        assertEquals("src/main/java/shop/Rules.java", step.item!!.path)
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

    /** Phase 7p: of two methods that only differ by a type's package, the changed one is followed, not the first of them. */
    fun testTheSecondOfTwoMethodsThatAreCalledAlike() =
        assertEquals(listOf("GET /theirs → Mapper.of"), flowsToMapper("return 1;", "int a = 1; return a;"))

    fun testTheFirstOfTwoMethodsThatAreCalledAlike() =
        assertEquals(listOf("GET /mine → Mapper.of"), flowsToMapper("int a = 1; return a;", "return 1;"))

    fun testBothOfTwoMethodsThatAreCalledAlike() =
        assertEquals(listOf("GET /mine → Mapper.of", "GET /theirs → Mapper.of"), flowsToMapper("int a = 1; return a;", "int a = 1; return a;"))

    private fun flowsToMapper(mine: String, theirs: String): List<String> {
        val mapper = "package shop; public class Mapper { public int of(Order o) { $mine } public int of(stock.Order o) { $theirs } }"
        val api = """
            package shop;
            import org.springframework.web.bind.annotation.*;
            @RestController
            public class Api {
                @GetMapping("/mine") public int mine() { return new Mapper().of(new Order()); }
                @GetMapping("/theirs") public int theirs() { return new Mapper().of(new stock.Order()); }
            }
        """
        val others = unchanged("Api" to api, "Order" to "package shop; public class Order { }") + ("src/main/java/stock/Order.java" to "package stock; public class Order { }")
        return build(listOf(changed("Mapper", mapper)), others).flows.flatMap(FlowText::paths).sorted()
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

    /** Phase 7j: an entry point farther than the limit is left out of the flows, so the Overview and the Flows tab say so. */
    fun testCallersFartherThanTheLimitAreSaid() {
        val rules = "package shop; public class Rules { public static void first() { int a = 1; } }"
        val near = "package shop; import org.springframework.web.bind.annotation.*; @RestController public class Near { @GetMapping(\"/near\") public void near() { Rules.first(); } }"
        fun chain(length: Int) = (1..length).map { i -> "S$i" to "package shop; public class S$i { public static void go() { ${if (i == 1) "Rules.first()" else "S${i - 1}.go()"}; } }" }
        fun far(length: Int) = "Far" to "package shop; import org.springframework.web.bind.annotation.*; @RestController public class Far { @GetMapping(\"/far\") public void far() { S$length.go(); } }"

        val cut = build(listOf(changed("Rules", rules)), unchanged("Near" to near, far(8), *chain(8).toTypedArray()))
        assertEquals(listOf("GET /near"), cut.flows.map { it.entryPoint.label })
        assertEquals(1, cut.farther)
        assertEquals("Reached from 1 entry point: GET /near. More may reach 1 method: its callers more than 8 calls away aren't followed", FlowText.entryPoints(cut))
    }

    /** Quiet case: with the last entry point just within the limit nothing is left out. */
    fun testAnEntryPointAtTheLimitIsFoundAndNothingIsSaid() {
        val rules = "package shop; public class Rules { public static void first() { int a = 1; } }"
        val chain = (1..7).map { i -> "S$i" to "package shop; public class S$i { public static void go() { ${if (i == 1) "Rules.first()" else "S${i - 1}.go()"}; } }" }
        val far = "Far" to "package shop; import org.springframework.web.bind.annotation.*; @RestController public class Far { @GetMapping(\"/far\") public void far() { S7.go(); } }"
        val whole = build(listOf(changed("Rules", rules)), unchanged(far, *chain.toTypedArray()))
        assertEquals(0, whole.farther)
        assertEquals("Reached from 1 entry point: GET /far", FlowText.entryPoints(whole))
    }

    /**
     * Phase 7m, flowable: an application that hands every action as an object to one `run(Command)`. Each way in then leads to every
     * change, as far as the types say, so the Overview and the Flows tab say for how many that is all there is.
     */
    fun testEntryPointsThatOnlyACallOfManyClassesConnectsAreSaid() {
        assertEquals(
            "Reached from 2 entry points: GET /direct, GET /other. 1 of them only through a call that can run any of 20 or more classes (Executor.run): which one it runs isn't known, so it may not reach a change",
            FlowText.entryPoints(commands(20)),
        )
    }

    /** Quiet case: so few that the arrow's "one of these runs" lists them. */
    fun testACallOfFewClassesIsSaidOnItsArrowOnly() = assertEquals("Reached from 2 entry points: GET /direct, GET /other", FlowText.entryPoints(commands(19)))

    private fun commands(versions: Int): FlowMap {
        val commands = (1..versions).map { i -> "Command$i" to "package shop; public class Command$i implements Command { public void execute() { ${if (i == 1) "Rules.first()" else ""}; } }" }
        val api = """
            package shop; import org.springframework.web.bind.annotation.*;
            @RestController public class Api {
                @GetMapping("/direct") public void direct() { Rules.first(); new Executor().run(new Command2()); }
                @GetMapping("/other") public void other() { new Executor().run(new Command2()); }
            }
        """
        return build(
            listOf(changed("Rules", "package shop; public class Rules { public static void first() { int a = 1; } }")),
            unchanged("Api" to api, "Command" to "package shop; public interface Command { void execute(); }", "Executor" to "package shop; public class Executor { public void run(Command c) { c.execute(); } }", *commands.toTypedArray()),
        )
    }

    /** Phase 7j: calls are followed two levels below a change; a method there that calls more is counted, one that calls nothing isn't. */
    fun testCallsBelowTheLastLevelAreSaid() {
        val web = "package shop; import org.springframework.web.bind.annotation.*; @RestController public class Web { @GetMapping(\"/w\") public void run() { int a = 1; S1.go(); } }"
        fun step(i: Int, body: String) = "S$i" to "package shop; public class S$i { public static void go() { $body } }"
        val cut = build(listOf(changed("Web", web)), unchanged(step(1, "S2.go(); S4.go();"), step(2, "S3.go();"), step(3, "int a = 1; a++;"), step(4, "int b = 1; b++;")))
        assertEquals("The calls of 1 method aren't shown: calls are followed 2 levels below a change", FlowText.deeper(cut.flows))
    }

    /** Phase 7m: an engine that sets up another one by the method both inherit. The second time that method runs on the other engine. */
    fun testAFlowGoesOnThroughTheSameMethodOfAnotherObject() {
        val config = "Config" to "package shop; public abstract class Config { public void build() { init(); } abstract void init(); }"
        val inner = "Inner" to "package shop; public class Inner extends Config { void init() { work(); } void work() { int a = 1; a++; } }"
        val outer = "Outer" to "package shop; public class Outer extends Config { Inner inner; void init() { inner.build(); } }"
        val api = "Api" to "package shop; import org.springframework.web.bind.annotation.*; @RestController public class Api { Outer outer; @GetMapping(\"/outer\") public void a() { outer.build(); } }"
        val way = listOf("GET /outer → Config.build → Outer.init → Config.build → Inner.init → Inner.work")
        val flows = build(listOf(changed(inner.first, inner.second)), unchanged(config, outer, api)).flows
        assertEquals(listOf(way), flows.map { FlowText.paths(it) })
    }

    /** The same when the method both inherit is the change: what it calls is shown for each of the two. */
    fun testAChangedMethodBringsItsCallsOnEachObject() {
        val config = "Config" to "package shop; public abstract class Config { public void build() { int a = 1; init(); } abstract void init(); }"
        val inner = "Inner" to "package shop; public class Inner extends Config { void init() { int b = 1; b++; } }"
        val outer = "Outer" to "package shop; public class Outer extends Config { Inner inner; void init() { inner.build(); } }"
        val api = "Api" to "package shop; import org.springframework.web.bind.annotation.*; @RestController public class Api { Outer outer; @GetMapping(\"/outer\") public void a() { outer.build(); } }"
        val flow = build(listOf(changed(config.first, config.second)), unchanged(inner, outer, api)).flows.single()
        assertEquals(listOf("GET /outer → Config.build → Outer.init → Config.build → Inner.init"), FlowText.paths(flow))
    }

    private fun engines(config: String, outer: String, api: String): List<String> {
        val files = listOf("Config" to "abstract class Config { $config }", "Inner" to "class Inner extends Config { }", "Outer" to "class Outer extends Config { $outer }")
            .map { it.first to "package shop; public ${it.second}" }
        val web = "Api" to "package shop; import org.springframework.web.bind.annotation.*; @RestController public class Api { Outer outer; @GetMapping(\"/outer\") public void a() { $api outer.build(); } }"
        val (edited, same) = (files + web).partition { "int a = 1;" in it.second }
        return FlowText.paths(build(edited.map { changed(it.first, it.second) }, unchanged(*same.toTypedArray())).flows.single())
    }

    /** Below a change too: what the outer one's changed step calls … */
    fun testAChangedStepCallsTheMethodAboveItOnAnotherObject() = assertEquals(
        listOf("GET /outer → Config.build → Outer.init → Config.build → Config.init"),
        engines("public void build() { init(); } void init() { int b = 1; b++; }", "Inner inner; void init() { int a = 1; inner.build(); }", ""),
    )

    /** … and what the calls of a changed entry point call. */
    fun testACallBelowAChangeCallsItselfOnAnotherObject() =
        assertEquals(listOf("GET /outer → Config.build → Config.build"), engines("Inner inner; public void build() { inner.build(); }", "", "int a = 1;"))

    /** Phase 7n: the first method of a way has its object too. A job both engines inherit, begun by the outer one, runs again on the inner one. */
    fun testTheFirstMethodOfAWayRunsAgainOnAnotherObject() {
        val job = "@org.springframework.scheduling.annotation.Scheduled(cron = \"0 0 * * * *\") public void build()"
        assertEquals(listOf("Scheduled cron 0 0 * * * * → Outer.init → Config.build → Inner.init"), inherited("$job { init(); } abstract void init();", "build"))
    }

    /** … and so has one further down the way: that it goes on to the outer engine's `init` tells whose it is. */
    fun testAMethodOnTheWayRunsAgainOnAnotherObject() {
        val job = "@org.springframework.scheduling.annotation.Scheduled(cron = \"0 0 * * * *\") public void start() { build(); } void build()"
        assertEquals(listOf("Scheduled cron 0 0 * * * * → Config.build → Outer.init → Config.build → Inner.init"), inherited("$job { init(); } abstract void init();", "build"))
    }

    /** Quiet case: on an object that can be the outer one again it does go round, and ends there. */
    fun testTheFirstMethodOfAWayOnTheSameObjectEndsTheWay() {
        val job = "@org.springframework.scheduling.annotation.Scheduled(cron = \"0 0 * * * *\") public void build()"
        assertEquals(listOf("Scheduled cron 0 0 * * * * → Outer.init"), inherited("$job { init(); } abstract void init();", "build", inner = "Outer"))
    }

    private fun inherited(config: String, call: String, inner: String = "Inner"): List<String> {
        val outer = "package shop; public class Outer extends Config { $inner other; void init() { int a = 1; other.$call(); } }"
        val same = unchanged("Config" to "package shop; public abstract class Config { $config }", "Inner" to "package shop; public class Inner extends Config { void init() { int b = 1; b++; } }")
        return FlowText.paths(build(listOf(changed("Outer", outer)), same).flows.single())
    }

    /** Here only the caller tells whose method it is: the step below it is the same for every engine. */
    fun testAMethodCalledOnAKnownObjectRunsAgainOnAnotherOne() {
        val others = unchanged(
            "Config" to "package shop; public abstract class Config { Helper helper; public void build() { helper.run(); } }",
            "Inner" to "package shop; public class Inner extends Config { }",
            "Outer" to "package shop; public class Outer extends Config { }",
            "Api" to "package shop; import org.springframework.web.bind.annotation.*; @RestController public class Api { Outer outer; @GetMapping(\"/outer\") public void a() { outer.build(); } }",
        )
        val flow = build(listOf(changed("Helper", "package shop; public class Helper { Inner inner; public void run() { int a = 1; inner.build(); } }")), others).flows.single()
        assertEquals(listOf("GET /outer → Config.build → Helper.run → Config.build"), FlowText.paths(flow))
    }

    /** Quiet case: whose method runs first nobody knows. It may be the inner one's already, so its call to itself ends there. */
    fun testAMethodOnAnUnknownObjectMayCallItself() {
        val config = "package shop; public abstract class Config { Inner inner; @org.springframework.scheduling.annotation.Scheduled(cron = \"0 0 * * * *\") public void build() { int a = 1; inner.build(); } }"
        val others = unchanged("Inner" to "package shop; public class Inner extends Config { }", "Outer" to "package shop; public class Outer extends Config { }")
        assertEquals(listOf("Scheduled cron 0 0 * * * *"), FlowText.paths(build(listOf(changed("Config", config)), others).flows.single()))
    }

    fun testNothingIsSaidWhenEveryCallIsShown() {
        val web = "package shop; import org.springframework.web.bind.annotation.*; @RestController public class Web { @GetMapping(\"/w\") public void run() { int a = 1; S1.go(); } }"
        fun step(i: Int, body: String) = "S$i" to "package shop; public class S$i { public static void go() { $body } }"
        val whole = build(listOf(changed("Web", web)), unchanged(step(1, "S2.go();"), step(2, "int a = 1; a++;")))
        assertEquals(listOf("GET /w → S1.go → S2.go"), FlowText.paths(whole.flows.single()))
        assertNull(FlowText.deeper(whole.flows))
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

    /**
     * Phase 7k: `write()` of the parent runs `row()` of the object it was called on. Each flow holds one kind of object
     * only, so below the same changed `write()` stand two different steps, and never the other class's.
     */
    fun testAChangedMethodOfAParentLeadsOnToTheObjectOfItsFlow() {
        val flows = build(
            listOf(changed("Export", "package shop; public abstract class Export {\n public void write() {\n int a = 1;\n row(); }\n abstract void row(); }")),
            unchanged(
                "CsvExport" to "package shop; public class CsvExport extends Export { void row() { } }",
                "XmlExport" to "package shop; public class XmlExport extends Export { void row() { } }",
                "ExportController" to """
                    package shop;
                    import org.springframework.web.bind.annotation.*;
                    @RestController
                    public class ExportController {
                        @GetMapping("/csv") public void csv() { new CsvExport().write(); }
                        @GetMapping("/xml") public void xml() { new XmlExport().write(); }
                    }
                """,
            ),
        )
        assertEquals(
            listOf("GET /csv → Export.write → CsvExport.row", "GET /xml → Export.write → XmlExport.row"),
            flows.flows.flatMap(FlowText::paths),
        )
    }
}
