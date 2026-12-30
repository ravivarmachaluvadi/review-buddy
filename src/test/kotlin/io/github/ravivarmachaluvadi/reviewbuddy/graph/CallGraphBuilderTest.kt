package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.pom.java.LanguageLevel
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.IdeaTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/**
 * The walk up from a changed method to the entry points that reach it, and down to what it calls. Each test builds a
 * small project and checks the exact paths, so a wrong extra path shows up as clearly as a missing one.
 */
class CallGraphBuilderTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun add(path: String, code: String) {
        myFixture.addFileToProject(path, code.trimIndent())
    }

    /** "Class.method" in package `shop` (the only method with that name in the class). */
    private fun method(name: String): PsiMethod {
        val cls = JavaPsiFacade.getInstance(project).findClass("shop." + name.substringBefore('.'), GlobalSearchScope.projectScope(project))
        assertNotNull("no class for $name", cls)
        return cls!!.methods.single { it.name == name.substringAfter('.') }
    }

    private fun walk(name: String, limits: GraphLimits = GraphLimits()): CallerWalk = CallGraphBuilder(project, limits).callersUp(method(name))

    private fun CallerWalk.paths(): List<String> =
        entryPaths.map { path -> "${path.entryPoint.label}: " + path.methods.joinToString(" → ") { it.display } }.sorted()

    private fun CallerWalk.tops(): List<String> = dynamicTops.map { it.display }.sorted()

    private fun addOrder() = add(
        "shop/Order.java",
        """
        package shop;
        public class Order {
            private long total;
            public long getTotal() { return total; }
            public void setTotal(long total) { this.total = total; }
        }
        """,
    )

    /** Java writes `values()` and `valueOf()` itself: they stand nowhere, and open at the top of the enum's file. */
    fun testWhatJavaWritesForAnEnumOpensAtTheTopOfItsFile() {
        add("shop/Status.java", "package shop;\n\npublic enum Status { NEW, PAID }")
        add("shop/Orders.java", "package shop;\n\npublic class Orders { Object all() { return new Object[] { Status.values(), Status.valueOf(\"NEW\") }; } }")
        val steps = CallGraphBuilder(project).calleesDown(method("Orders.all")).map { it.method }
        assertEquals(listOf("Status.values" to 0, "Status.valueOf" to 0), steps.map { it.display to it.line })
        assertTrue(steps.all { it.filePath!!.endsWith("shop/Status.java") })
    }

    fun testADirectChainReachesTheEndpoint() {
        addOrder()
        add(
            "shop/OrderService.java",
            """
            package shop;
            public class OrderService {
                public Order placeOrder(Order order) { order.setTotal(calculateTotal(order)); return order; }
                long calculateTotal(Order order) { return 1; }
            }
            """,
        )
        add(
            "shop/OrderController.java",
            """
            package shop;
            import org.springframework.web.bind.annotation.*;
            @RestController
            public class OrderController {
                private final OrderService service;
                public OrderController(OrderService service) { this.service = service; }
                @PostMapping("/orders") public Order create(Order order) { return service.placeOrder(order); }
                @GetMapping("/orders") public void list() {}
            }
            """,
        )
        val walk = walk("OrderService.calculateTotal")
        assertEquals(listOf("POST /orders: OrderController.create → OrderService.placeOrder → OrderService.calculateTotal"), walk.paths())
        assertEquals(emptyList<String>(), walk.tops())
        assertFalse(walk.cutAtDepth)
    }

    fun testACallThroughAnInterfaceReachesTheImplementation() {
        addOrder()
        add("shop/OrderApi.java", "package shop; public interface OrderApi { Order place(Order order); }")
        add("shop/OrderServiceImpl.java", "package shop; public class OrderServiceImpl implements OrderApi { public Order place(Order order) { return order; } }")
        add(
            "shop/OrderController.java",
            """
            package shop;
            import org.springframework.web.bind.annotation.*;
            @RestController
            public class OrderController {
                private OrderApi api;
                @PostMapping("/orders") public Order create(Order order) { return api.place(order); }
            }
            """,
        )
        assertEquals(listOf("POST /orders: OrderController.create → OrderServiceImpl.place"), walk("OrderServiceImpl.place").paths())
    }

    /** As in dolphinscheduler: each operation's delegate implements the same interface, for its own type (phase 7e). */
    private fun addDelegates() {
        add("shop/Delegate.java", "package shop; public interface Delegate<T> { void execute(T t); }")
        add("shop/Pause.java", "package shop; public class Pause {}")
        add("shop/Recover.java", "package shop; public class Recover {}")
        add("shop/PauseDelegate.java", "package shop; public class PauseDelegate implements Delegate<Pause> { public void execute(Pause p) {} }")
        add("shop/RecoverDelegate.java", "package shop; public class RecoverDelegate implements Delegate<Recover> { public void execute(Recover r) {} }")
        add(
            "shop/Api.java",
            """
            package shop;
            import org.springframework.web.bind.annotation.*;
            @RestController
            public class Api {
                private PauseDelegate pauses;
                private RecoverDelegate recovers;
                private Delegate<Pause> anyPause;
                private Delegate<?> any;
                @PostMapping("/pause") public void pause() { pauses.execute(new Pause()); }
                @PostMapping("/recover") public void recover() { recovers.execute(new Recover()); }
                @PostMapping("/held") public void held() { anyPause.execute(null); }
                @PostMapping("/any") public void any() { any.execute(null); }
            }
            """,
        )
    }

    /** `pauses.execute(..)` never runs RecoverDelegate, nor does a call on a `Delegate<Pause>`; one on a `Delegate<?>` may. */
    fun testACallToAnotherImplementationIsNoWay() {
        addDelegates()
        assertEquals(listOf("POST /any: Api.any → RecoverDelegate.execute", "POST /recover: Api.recover → RecoverDelegate.execute"), walk("RecoverDelegate.execute").paths())
        assertEquals(
            listOf("POST /any: Api.any → PauseDelegate.execute", "POST /held: Api.held → PauseDelegate.execute", "POST /pause: Api.pause → PauseDelegate.execute"),
            walk("PauseDelegate.execute").paths(),
        )
        // The interface's own method has no code: it is read with what implements it, so calls to those count (phase 4i-3)
        assertEquals(
            listOf("any", "held", "pause", "recover").map { "POST /$it: Api.$it → Delegate.execute" },
            walk("Delegate.execute").paths(),
        )
    }

    /** Seen on spring-framework #37277: a jar in the project holds the same class, and the call resolves to that copy (phase 7e). */
    fun testACallThatResolvesToAJarsCopyOfTheClassCounts() {
        val copy = "package org.springframework.kafka.core; public class KafkaTemplate<K, V> { public Object sendDefault(V data) { return null; } }"
        val method = (myFixture.addFileToProject("org/springframework/kafka/core/KafkaTemplate.java", copy) as PsiJavaFile).classes.single().methods.single()
        add("shop/Run.java", "package shop; public class Run { static org.springframework.kafka.core.KafkaTemplate<String, String> t; public static void main(String[] a) { if (a.length > 0) t.sendDefault(a[0]); } }")
        val graph = CallGraphBuilder(project)
        assertEquals(listOf("main Run: Run.main → KafkaTemplate.sendDefault"), graph.callersUp(method).paths())
        assertEquals(listOf("if a.length > 0"), graph.conditions.values.single().flatten().map { it.label })
        assertEquals(listOf("main Run > Run.main > sendDefault"), WayFinder(project).find(method).rows())
    }

    /** The same on the way down: what a call may run, and "one of these runs" only names those. */
    fun testACallRunsOnlyTheImplementationsOfItsType() {
        addDelegates()
        val graph = CallGraphBuilder(project)
        fun down(name: String) = graph.calleesDown(method(name)).map { it.method.display }.sorted()
        assertEquals(listOf("PauseDelegate.execute"), down("Api.held"))
        assertEquals(listOf("PauseDelegate.execute", "RecoverDelegate.execute"), down("Api.any"))
        fun under(from: String, to: String) = graph.conditions.entries.single { from in it.key.first && to in it.key.second }.value.flatten().map { it.full }
        assertEquals(emptyList<String>(), under("#held", "PauseDelegate#"))
        assertEquals(listOf("one of these runs: PauseDelegate, RecoverDelegate"), under("#any", "PauseDelegate#"))
        // Read from below, the same call says the same
        val up = CallGraphBuilder(project).also { it.callersUp(method("PauseDelegate.execute")) }
        assertEquals(emptyList<Condition>(), up.conditions.entries.single { "#held" in it.key.first }.value.flatten())
        assertEquals("another type, other names", listOf("one of these runs: PauseDelegate, RecoverDelegate"), up.conditions.entries.single { "#any" in it.key.first }.value.flatten().map { it.full })
    }

    fun testCallsOnALibraryInterfaceAreNotCallers() {
        // Every runnable.run() in the project would otherwise count as a call to CleanupTask.run
        add("shop/CleanupTask.java", "package shop; public class CleanupTask implements Runnable { public void run() {} }")
        add(
            "shop/Jobs.java",
            """
            package shop;
            import org.springframework.scheduling.annotation.Scheduled;
            public class Jobs {
                private Runnable other;
                @Scheduled(fixedRate = 1000) public void tick() { other.run(); }
            }
            """,
        )
        val walk = walk("CleanupTask.run")
        assertEquals(emptyList<String>(), walk.paths())
        assertEquals(listOf("CleanupTask.run"), walk.tops())
    }

    fun testALambdaOrMethodReferenceCountsAsItsEnclosingMethod() {
        addOrder()
        add("shop/OrderService.java", "package shop; public class OrderService { public void expire(Order o) {} public void archive(Order o) {} }")
        add(
            "shop/Jobs.java",
            """
            package shop;
            import java.util.List;
            import org.springframework.scheduling.annotation.Scheduled;
            public class Jobs {
                private OrderService service;
                private List<Order> orders;
                @Scheduled(fixedRate = 1000) public void sweep() {
                    orders.forEach(o -> service.expire(o));
                    orders.forEach(service::archive);
                }
            }
            """,
        )
        assertEquals(listOf("Scheduled every 1000 ms: Jobs.sweep → OrderService.expire"), walk("OrderService.expire").paths())
        assertEquals(listOf("Scheduled every 1000 ms: Jobs.sweep → OrderService.archive"), walk("OrderService.archive").paths())
    }

    fun testAnAnonymousClassCountsAsItsEnclosingMethod() {
        add("shop/OrderService.java", "package shop; public class OrderService { public void handle(String message) {} }")
        add(
            "shop/OrderListener.java",
            """
            package shop;
            import org.springframework.kafka.annotation.KafkaListener;
            public class OrderListener {
                private OrderService service;
                @KafkaListener(topics = "orders") public void on(String message) {
                    Runnable later = new Runnable() {
                        public void run() { service.handle(message); }
                    };
                    later.run();
                }
            }
            """,
        )
        assertEquals(listOf("Kafka orders: OrderListener.on → OrderService.handle"), walk("OrderService.handle").paths())
    }

    fun testACycleStopsAndStillFindsTheEntry() {
        add(
            "shop/Walker.java",
            """
            package shop;
            import org.springframework.scheduling.annotation.Scheduled;
            public class Walker {
                @Scheduled(fixedRate = 1000) public void tick() { a(3); }
                void a(int n) { if (n > 0) b(n); }
                void b(int n) { a(n - 1); }
                void x() { y(); }
                void y() { x(); }
            }
            """,
        )
        val reached = walk("Walker.b")
        assertEquals(listOf("Scheduled every 1000 ms: Walker.tick → Walker.a → Walker.b"), reached.paths())
        assertEquals(emptyList<String>(), reached.tops())

        // A loop nothing else calls: no entry point, no top, and the walk still ends
        val loop = walk("Walker.y")
        assertEquals(emptyList<String>(), loop.paths())
        assertEquals(emptyList<String>(), loop.tops())
        assertFalse(loop.cutAtDepth)
    }

    fun testTheDepthLimit() {
        add(
            "shop/Chain.java",
            """
            package shop;
            import org.springframework.scheduling.annotation.Scheduled;
            public class Chain {
                @Scheduled(fixedRate = 1000) public void tick() { m1(); }
                void m1() { m2(); }
                void m2() { m3(); }
                void m3() { m4(); }
                void m4() { m5(); }
                void m5() {}
            }
            """,
        )
        // tick is 5 calls above m5
        val reached = walk("Chain.m5", GraphLimits(callerDepth = 5))
        assertEquals(listOf("Scheduled every 1000 ms: Chain.tick → Chain.m1 → Chain.m2 → Chain.m3 → Chain.m4 → Chain.m5"), reached.paths())
        assertFalse(reached.cutAtDepth)

        val cut = walk("Chain.m5", GraphLimits(callerDepth = 4))
        assertEquals(emptyList<String>(), cut.paths())
        assertEquals(emptyList<String>(), cut.tops())
        assertTrue(cut.cutAtDepth)
    }

    fun testAChainWithNoEntryPointEndsInAMethodThatMayBeCalledDynamically() {
        add("shop/OrderService.java", "package shop; public class OrderService { public void update() {} }")
        add("shop/OrderEventHandler.java", "package shop; public class OrderEventHandler { private OrderService service; public void handle() { service.update(); } }")
        val walk = walk("OrderService.update")
        assertEquals(emptyList<String>(), walk.paths())
        assertEquals(listOf("OrderEventHandler.handle"), walk.tops())
        assertEquals(listOf("OrderEventHandler.handle"), walk("OrderEventHandler.handle").tops())
    }

    fun testTestsAndJavadocLinksAreNotCallers() {
        add("shop/OrderService.java", "package shop; public class OrderService { public void update() {} }")
        add(
            "src/test/java/shop/OrderServiceTest.java",
            """
            package shop;
            import org.springframework.scheduling.annotation.Scheduled;
            public class OrderServiceTest {
                private OrderService service;
                @Scheduled(fixedRate = 1) public void updates() { service.update(); }
            }
            """,
        )
        add(
            "shop/OrderController.java",
            """
            package shop;
            import org.springframework.web.bind.annotation.*;
            @RestController
            public class OrderController {
                /** Read-only; see {@link OrderService#update()} for changes. */
                @GetMapping("/orders") public void list() {}
            }
            """,
        )
        val walk = walk("OrderService.update")
        assertEquals(emptyList<String>(), walk.paths())
        assertEquals(listOf("OrderService.update"), walk.tops())
    }

    /**
     * Phase 4h-1 (found in `runIde` on the demo's `@ShopGet("/orders/{id}/subtotal")`): a value written in an annotation
     * sets one of its attributes, which a framework reads; it doesn't call the attribute's method. IntelliJ's usage
     * search reports it as a reference all the same, so `subtotal` became a "caller" of `ShopGet.value()`. On a method,
     * a field, a parameter or a class, named or not; a real call (`audit.value()`) still counts.
     */
    fun testAValueWrittenInAnAnnotationIsNotACall() {
        add("shop/Audit.java", "package shop; public @interface Audit { String value() default \"\"; String level() default \"info\"; }")
        add(
            "shop/OrderController.java",
            """
            package shop;
            import org.springframework.web.bind.annotation.*;
            @RestController
            @Audit("orders")
            public class OrderController {
                @Audit(value = "field", level = "low") private int count;
                @GetMapping("/orders") @Audit("list") public void list() {}
                @PostMapping("/orders") @Audit(value = "create", level = "high") public void create(@Audit("body") String body) {}
                @GetMapping("/audit") public String show(Audit audit) { return audit.value(); }
            }
            """,
        )
        val value = walk("Audit.value")
        assertEquals(listOf("GET /audit: OrderController.show → Audit.value"), value.paths())
        assertEquals(emptyList<String>(), value.tops())
        // The field's annotation would have made the field a step, going up to "nothing creates OrderController"
        assertEquals(emptyList<String>(), value.uncreated)
        val level = walk("Audit.level")
        assertEquals(emptyList<String>(), level.paths())
        assertEquals(listOf("Audit.level"), level.tops())
    }

    // ---- Phase 4h-1: calls from field initializers ----

    private fun addRules() = add(
        "shop/Rules.java",
        """
        package shop;
        public class Rules {
            public static Rules load() { return null; }
            public static void check() {}
            public static int weight() { return 1; }
        }
        """,
    )

    /**
     * A field's initializer runs inside each constructor that doesn't hand over to another with `this(…)`, so the walk
     * goes field → constructor → whoever writes `new`. Before 4h-1, `Rules.load` read "nothing in the code calls it".
     */
    fun testACallInAFieldInitializerGoesUpThroughTheConstructors() {
        addRules()
        add(
            "shop/OrderService.java",
            """
            package shop;
            public class OrderService {
                private final Rules rules = Rules.load();
                public OrderService() {}
                public OrderService(int size) { this(); }
            }
            """,
        )
        add(
            "shop/OrderController.java",
            """
            package shop;
            import org.springframework.web.bind.annotation.*;
            @RestController
            public class OrderController {
                @PostMapping("/orders") public void create() { new OrderService(); }
                @PostMapping("/bulk") public void bulk() { new OrderService(5); }
            }
            """,
        )
        val walk = walk("Rules.load")
        // OrderService(int) hands over to OrderService(), which runs the initializer: so /bulk goes through both
        assertEquals(
            listOf(
                "POST /bulk: OrderController.bulk → new OrderService → new OrderService → OrderService.rules → Rules.load",
                "POST /orders: OrderController.create → new OrderService → OrderService.rules → Rules.load",
            ),
            walk.paths(),
        )
        assertEquals(emptyList<String>(), walk.tops())
        assertEquals(emptyList<String>(), walk.uncreated)
        assertEquals(emptyList<String>(), walk.loadedClasses)
    }

    /** A method reference or lambda in a field runs from the field; a class with no constructor is made by `new` itself. */
    fun testALambdaOrMethodReferenceInAFieldOfAClassWithNoConstructor() {
        addOrder()
        addRules()
        add("shop/Scorer.java", "package shop; public interface Scorer { long score(Order order); }")
        add(
            "shop/OrderService.java",
            """
            package shop;
            public class OrderService {
                private final Scorer byTotal = this::total;
                private final Runnable refresh = () -> Rules.load();
                long total(Order order) { return 1; }
            }
            """,
        )
        add(
            "shop/Jobs.java",
            """
            package shop;
            import org.springframework.scheduling.annotation.Scheduled;
            public class Jobs {
                @Scheduled(fixedRate = 1000) public void sweep() { new OrderService(); }
            }
            """,
        )
        assertEquals(listOf("Scheduled every 1000 ms: Jobs.sweep → new OrderService → OrderService.byTotal → OrderService.total"), walk("OrderService.total").paths())
        assertEquals(listOf("Scheduled every 1000 ms: Jobs.sweep → new OrderService → OrderService.refresh → Rules.load"), walk("Rules.load").paths())
    }

    /** `OrderService::new` and an anonymous subclass `new OrderService() { }` create one too. */
    fun testAConstructorReferenceOrAnAnonymousSubclassCreatesTheClass() {
        addRules()
        add("shop/OrderService.java", "package shop; public class OrderService { private final Rules rules = Rules.load(); }")
        add("shop/Factory.java", "package shop; public interface Factory { OrderService make(); }")
        add(
            "shop/Jobs.java",
            """
            package shop;
            import org.springframework.scheduling.annotation.Scheduled;
            public class Jobs {
                @Scheduled(fixedRate = 1000) public void byReference() { Factory factory = OrderService::new; factory.make(); }
                @Scheduled(fixedRate = 2000) public void bySubclass() { new OrderService() { }; }
            }
            """,
        )
        assertEquals(
            listOf(
                "Scheduled every 1000 ms: Jobs.byReference → new OrderService → OrderService.rules → Rules.load",
                "Scheduled every 2000 ms: Jobs.bySubclass → new OrderService → OrderService.rules → Rules.load",
            ),
            walk("Rules.load").paths(),
        )
    }

    fun testAnInitializerBlockAndAnAnonymousClassInAFieldAreSteps() {
        addRules()
        add(
            "shop/OrderService.java",
            """
            package shop;
            public class OrderService {
                { Rules.load(); }
                private final Runnable task = new Runnable() { public void run() { Rules.check(); } };
                public OrderService() {}
            }
            """,
        )
        add(
            "shop/OrderController.java",
            """
            package shop;
            import org.springframework.web.bind.annotation.*;
            @RestController
            public class OrderController {
                @PostMapping("/orders") public void create() { new OrderService(); }
            }
            """,
        )
        assertEquals(listOf("POST /orders: OrderController.create → new OrderService → OrderService initializer → Rules.load"), walk("Rules.load").paths())
        assertEquals(listOf("POST /orders: OrderController.create → new OrderService → OrderService.task → Rules.check"), walk("Rules.check").paths())
    }

    /** A static field, a `static { }` block or an enum constant runs once, when Java loads the class: no entry point. */
    fun testAStaticFieldEndsTheWalkWhenItsClassIsFirstUsed() {
        addRules()
        add(
            "shop/Prices.java",
            """
            package shop;
            public class Prices {
                static final Rules RULES = Rules.load();
                static { Rules.check(); }
            }
            """,
        )
        add("shop/Level.java", "package shop; public enum Level { LOW(Rules.weight()); Level(int weight) {} }")
        for (name in listOf("Rules.load", "Rules.check")) {
            val walk = walk(name)
            assertEquals(name, emptyList<String>(), walk.paths())
            assertEquals(name, emptyList<String>(), walk.tops())
            assertEquals(name, listOf("Prices"), walk.loadedClasses)
        }
        assertEquals(listOf("Level"), walk("Rules.weight").loadedClasses)
        assertEquals("runs when Prices is first used", NoEntryPoint.why(listOf(walk("Rules.load")), callerDepth = 8))
    }

    /**
     * A class that nothing in the code creates, with or without a constructor written: Spring makes its beans. Its
     * constructor isn't "called dynamically", it is created by a framework.
     */
    fun testAClassNothingCreatesMayBeCreatedByAFramework() {
        addRules()
        add(
            "shop/OrderService.java",
            """
            package shop;
            import org.springframework.stereotype.Service;
            @Service
            public class OrderService { private final Rules rules = Rules.load(); }
            """,
        )
        add(
            "shop/PaymentService.java",
            """
            package shop;
            import org.springframework.stereotype.Service;
            @Service
            public class PaymentService { public PaymentService(Rules rules) { Rules.check(); } }
            """,
        )
        val load = walk("Rules.load")
        val check = walk("Rules.check")
        assertEquals(emptyList<String>(), load.tops())
        assertEquals(listOf("OrderService"), load.uncreated)
        assertEquals(emptyList<String>(), check.tops())
        assertEquals(listOf("PaymentService"), check.uncreated)
        assertEquals(
            "may be created by a framework (nothing in the code creates OrderService, PaymentService)",
            NoEntryPoint.why(listOf(load, check), callerDepth = 8),
        )
    }

    /**
     * A utility class's private constructor exists so that nothing creates it: not "created by a framework". Found by
     * the #18919 prediction (`LikeUtils`).
     */
    fun testAPrivateConstructorNothingCallsIsNotMeantToBeCreated() {
        add("shop/LikeUtils.java", "package shop; public final class LikeUtils { private LikeUtils() {} public static String pattern(String k) { return k; } }")
        val walk = walk("LikeUtils.LikeUtils")
        assertEquals(emptyList<String>(), walk.uncreated)
        assertEquals(listOf("LikeUtils"), walk.neverCreated)
        assertEquals("not meant to be created (nothing in the code calls the private constructor of LikeUtils)", NoEntryPoint.why(listOf(walk), callerDepth = 8))
    }

    /**
     * Java 25 creates the class of an instance `main` (with its no-argument constructor) and then runs `main`, so a call
     * in that class's field initializer is reached from "main Reprice". Found writing the demo's `tools/Reprice`.
     */
    fun testAnInstanceMainCreatesItsOwnClass() {
        addRules()
        add("shop/Reprice.java", "package shop; public class Reprice { private final Rules rules = Rules.load(); void main() {} }")
        add("shop/Audit.java", "package shop; public class Audit { { Rules.check(); } Audit() {} Audit(int days) {} void main() {} }")
        // A static main runs without creating its class
        add("shop/Tool.java", "package shop; public class Tool { { Rules.weight(); } public static void main(String[] args) {} }")
        assertEquals("Java 21 has no instance main", listOf("Reprice"), walk("Rules.load").uncreated)

        // withLevel puts Java 21 back before the test's files go: the test classes share one project
        IdeaTestUtil.withLevel(module, LanguageLevel.JDK_25) {
            assertEquals(listOf("main Reprice: Reprice.main → new Reprice → Reprice.rules → Rules.load"), walk("Rules.load").paths())
            val audit = walk("Rules.check")
            assertEquals(listOf("main Audit: Audit.main → new Audit → Audit initializer → Rules.check"), audit.paths())
            // Java runs main through Audit() only: nothing creates Audit with Audit(int)
            assertEquals(listOf("Audit"), audit.uncreated)
            assertEquals(listOf("Tool"), walk("Rules.weight").uncreated)
        }
    }

    /** A subclass's constructor runs its parent's field initializers first, written `super()` or not. */
    fun testASubclassCreatesTheFieldsOfTheClassItExtends() {
        addRules()
        add("shop/BaseJob.java", "package shop; public abstract class BaseJob { protected final Rules rules = Rules.load(); }")
        add("shop/NightlyJob.java", "package shop; public class NightlyJob extends BaseJob { }")
        add(
            "shop/Scheduler.java",
            """
            package shop;
            import org.springframework.scheduling.annotation.Scheduled;
            public class Scheduler {
                @Scheduled(fixedRate = 1000) public void tick() { new NightlyJob(); }
            }
            """,
        )
        assertEquals(listOf("Scheduled every 1000 ms: Scheduler.tick → new NightlyJob → new BaseJob → BaseJob.rules → Rules.load"), walk("Rules.load").paths())

        // The parent's constructor written out, the subclass's not: Java's implicit super() still runs it
        add("shop/BaseTask.java", "package shop; public abstract class BaseTask { { Rules.check(); } public BaseTask() {} }")
        add("shop/ReportTask.java", "package shop; public class ReportTask extends BaseTask { }")
        add(
            "shop/Reports.java",
            """
            package shop;
            import org.springframework.scheduling.annotation.Scheduled;
            public class Reports {
                @Scheduled(fixedRate = 2000) public void tick() { new ReportTask(); }
            }
            """,
        )
        assertEquals(listOf("Scheduled every 2000 ms: Reports.tick → new ReportTask → new BaseTask → BaseTask initializer → Rules.check"), walk("Rules.check").paths())
    }

    /** The reasons together, as the Flows tab and "Flow from here" show them. */
    fun testTheReasonsForNoEntryPoint() {
        add("shop/OrderService.java", "package shop; public class OrderService { public void update() {} }")
        assertEquals("may be called dynamically (nothing in the code calls OrderService.update)", NoEntryPoint.why(listOf(walk("OrderService.update")), callerDepth = 8))
        assertEquals("may be called dynamically (no entry point found)", NoEntryPoint.why(emptyList(), callerDepth = 8))
    }

    fun testCalleesGoTwoLevelsDownToImplementationsAndStopOutsideTheProject() {
        addOrder()
        add("shop/DiscountPolicy.java", "package shop; public interface DiscountPolicy { long apply(long total); }")
        add("shop/VipPolicy.java", "package shop; public class VipPolicy implements DiscountPolicy { public long apply(long total) { return total - 15; } }")
        add("shop/BasicPolicy.java", "package shop; public class BasicPolicy implements DiscountPolicy { public long apply(long total) { return total - 5; } }")
        add("shop/OrderRepository.java", "package shop; public interface OrderRepository extends org.springframework.data.jpa.repository.JpaRepository<Order, Long> {}")
        add(
            "shop/OrderService.java",
            """
            package shop;
            public class OrderService {
                private OrderRepository repository;
                private DiscountPolicy policy;
                public Order placeOrder(Order order) {
                    order.setTotal(calculateTotal(order));
                    order.setTotal(policy.apply(order.getTotal()));
                    String text = String.valueOf(order.getTotal());
                    return repository.save(order);
                }
                long calculateTotal(Order order) { return sum(order); }
                long sum(Order order) { return round(order.getTotal()); }
                long round(long value) { return value; }
            }
            """,
        )
        val tree = CallGraphBuilder(project).calleesDown(method("OrderService.placeOrder"))
        fun lines(nodes: List<CalleeNode>, indent: String = ""): List<String> = nodes.flatMap { node ->
            val outside = if (node.method.outsideProject) " [outside this project]" else ""
            listOf("$indent${node.method.display}$outside") + lines(node.callees, "$indent  ")
        }
        // In the order they run (phase 4h-2): an argument before the call that takes it, so calculateTotal before
        // setTotal and getTotal before the implementations of apply; a method called twice is listed at its first run
        assertEquals(
            listOf(
                "OrderService.calculateTotal",
                "  OrderService.sum",
                "Order.setTotal",
                "Order.getTotal",
                "BasicPolicy.apply",
                "VipPolicy.apply",
                "OrderRepository.save [outside this project]",
            ),
            lines(tree),
        )
    }

    /** The walk down ends where it comes back to a method it is in, also to the one it began at; beside that way the method stands again (phase 7q). */
    fun testTheWalkDownDoesNotGoRound() {
        add("shop/Echo.java", "package shop; class Echo { void ping() { pong(); wait(1); } void pong() { ping(); pong(); wait(2); } void wait(int n) { } }")
        fun lines(nodes: List<CalleeNode>): List<String> = nodes.map { it.method.display + lines(it.callees).joinToString(prefix = "(", postfix = ")") }
        assertEquals(listOf("Echo.pong(Echo.wait())", "Echo.wait()"), lines(CallGraphBuilder(project, GraphLimits(calleeDepth = 4)).calleesDown(method("Echo.ping"))))
    }

    /**
     * Phase 4h-2: the walk down lists calls in the order they run (3b-1's rule), not the order the code reads. Before,
     * `format(load(id).getTotal(), header())` listed format first; dolphinscheduler's `Result.success(service.x())` listed
     * `Result.success` before the service call. A lambda's calls come after the call that runs it.
     */
    fun testCalleesAreListedInTheOrderTheyRun() {
        addOrder()
        add(
            "shop/Report.java",
            """
            package shop;
            import java.util.List;
            public class Report {
                public String build(long id) {
                    String text = format(load(id).getTotal(), header());
                    items(id).forEach(item -> audit(item));
                    return text;
                }
                Order load(long id) { return new Order(); }
                String header() { return ""; }
                String format(long total, String header) { return header; }
                List<Long> items(long id) { return List.of(); }
                void audit(Long item) { }
            }
            """,
        )
        val tree = CallGraphBuilder(project, GraphLimits(calleeDepth = 1)).calleesDown(method("Report.build"))
        assertEquals(
            listOf("Report.load", "Order.getTotal", "Report.header", "Report.format", "Report.items", "Report.audit"),
            tree.map { it.method.display },
        )
    }

    /**
     * Seen on apache/dolphinscheduler #18919: `userType.equals(..)`, `flag.ordinal()` and `e.getMessage()` were listed as
     * steps "outside this project". JDK methods are never the boundary a reviewer wants to see; a framework call is.
     */
    fun testJdkMethodsCalledOnProjectTypesAreNotSteps() {
        addOrder()
        add("shop/Status.java", "package shop; public enum Status { NEW, PAID }")
        add("shop/OrderFailed.java", "package shop; public class OrderFailed extends RuntimeException { }")
        add("shop/OrderRepository.java", "package shop; public interface OrderRepository extends org.springframework.data.jpa.repository.JpaRepository<Order, Long> {}")
        add(
            "shop/Checker.java",
            """
            package shop;
            public class Checker {
                private OrderRepository repository;
                public String check(Status status, OrderFailed failure, Order order) {
                    if (status.equals(Status.PAID) || status.ordinal() > 0) repository.save(order);
                    return failure.getMessage() + status.name() + order.toString() + order.hashCode();
                }
            }
            """,
        )
        val tree = CallGraphBuilder(project).calleesDown(method("Checker.check"))
        assertEquals(
            listOf("OrderRepository.save [outside this project]"),
            tree.map { it.method.display + if (it.method.outsideProject) " [outside this project]" else "" },
        )
    }

    // ---- phase 6b: methods a library calls ----

    private val reconcilerImports = "import io.kubernetes.client.extended.controller.reconciler.*;"

    /** Seen on apache/shenyu #9237: the Kubernetes client calls `HTTPRouteReconciler.reconcile`; no project code does. */
    fun testAMethodALibraryCallsThroughItsInterfaceIsAnEntryPoint() {
        add("shop/RouteParser.java", "package shop; public class RouteParser { public void parse() { rule(); } private void rule() { } }")
        add(
            "shop/RouteReconciler.java",
            """
            package shop;
            $reconcilerImports
            public class RouteReconciler implements Reconciler {
                private RouteParser parser;
                @Override public Result reconcile(Request request) { parser.parse(); return null; }
            }
            """,
        )
        val walk = walk("RouteParser.rule")
        assertEquals(listOf("Reconciler RouteReconciler.reconcile: RouteReconciler.reconcile → RouteParser.parse → RouteParser.rule"), walk.paths())
        assertEquals(EntryPointKind.LIBRARY, walk.entryPaths.single().entryPoint.kind)
        assertEquals(emptyList<String>(), walk.tops())
    }

    /** A library's parent class counts like its interface; a project class in between is stepped over. */
    fun testALibrarysParentClassAndAProjectClassInBetween() {
        add(
            "shop/JwtFilter.java",
            """
            package shop;
            public class JwtFilter extends org.springframework.web.filter.OncePerRequestFilter {
                @Override protected void doFilterInternal(Object request, Object response) { check(); }
                private void check() { }
            }
            """,
        )
        assertEquals(listOf("OncePerRequestFilter JwtFilter.doFilterInternal: JwtFilter.doFilterInternal → JwtFilter.check"), walk("JwtFilter.check").paths())

        add(
            "shop/BaseReconciler.java",
            """
            package shop;
            $reconcilerImports
            public abstract class BaseReconciler implements Reconciler {
                @Override public Result reconcile(Request request) { sync(); return null; }
                protected abstract void sync();
            }
            """,
        )
        add("shop/PodReconciler.java", "package shop; public class PodReconciler extends BaseReconciler { @Override protected void sync() { } }")
        assertEquals(listOf("Reconciler BaseReconciler.reconcile: BaseReconciler.reconcile → PodReconciler.sync"), walk("PodReconciler.sync").paths())

        // A project interface that only hands the library's on
        add("shop/ShopReconciler.java", "package shop; $reconcilerImports public interface ShopReconciler extends Reconciler { @Override Result reconcile(Request request); }")
        add("shop/JobReconciler.java", "package shop; $reconcilerImports public class JobReconciler implements ShopReconciler { public Result reconcile(Request request) { return null; } }")
        assertEquals(listOf("Reconciler JobReconciler.reconcile: JobReconciler.reconcile"), walk("JobReconciler.reconcile").paths())
        // The interface's own method has no code to run, so nothing enters there
        assertEquals(listOf("ShopReconciler.reconcile"), walk("ShopReconciler.reconcile").tops())
    }

    /** When the project calls the method too, the flow goes on up to that caller, as before: no flow is lost to this rule. */
    fun testAMethodTheProjectCallsItselfIsNotTheLibrarysEntryPoint() {
        add(
            "shop/RouteReconciler.java",
            """
            package shop;
            $reconcilerImports
            public class RouteReconciler implements Reconciler {
                @Override public Result reconcile(Request request) { return null; }
            }
            """,
        )
        add(
            "shop/SyncController.java",
            """
            package shop;
            import org.springframework.web.bind.annotation.*;
            @RestController
            public class SyncController {
                private RouteReconciler reconciler;
                @PostMapping("/sync") public void sync() { reconciler.reconcile(null); }
            }
            """,
        )
        assertEquals(listOf("POST /sync: SyncController.sync → RouteReconciler.reconcile"), walk("RouteReconciler.reconcile").paths())
    }

    /** A call to itself, one handed on to another reconciler, and one from a test aren't the project calling it. */
    fun testCallingItselfOrAnotherOneOrFromATestIsNotACaller() {
        add(
            "shop/RetryReconciler.java",
            """
            package shop;
            $reconcilerImports
            public class RetryReconciler implements Reconciler {
                private Reconciler other;
                @Override public Result reconcile(Request request) { return request == null ? reconcile(new Request()) : other.reconcile(request); }
            }
            """,
        )
        add("src/test/java/shop/RetryReconcilerTest.java", "package shop; class RetryReconcilerTest { void retries() { new RetryReconciler().reconcile(null); } }")
        assertEquals(listOf("Reconciler RetryReconciler.reconcile: RetryReconciler.reconcile"), walk("RetryReconciler.reconcile").paths())

        add("src/test/java/shop/FakeReconciler.java", "package shop; $reconcilerImports public class FakeReconciler implements Reconciler { public Result reconcile(Request request) { return null; } }")
        assertEquals("a test's own", emptyList<String>(), walk("FakeReconciler.reconcile").paths())
    }

    /** A class only a test creates counts as created by nothing, as a method only a test calls counts as called by nothing. */
    fun testAClassOnlyATestCreates() {
        add("shop/Rules.java", "package shop; public class Rules { static int load() { return 1; } }")
        add("shop/Basket.java", "package shop; public class Basket { int size = Rules.load(); }")
        add("src/test/java/shop/BasketTest.java", "package shop; class BasketTest { void fills() { new Basket(); } }")
        val walk = walk("Rules.load")
        assertEquals(emptyList<String>(), walk.tops())
        assertEquals(listOf("Basket"), walk.uncreated)
    }

    /** Java's own interfaces and what every object has say nothing about where work enters: "may be called dynamically". */
    fun testJavasOwnMethodsAreNotALibrarysEntryPoints() {
        add(
            "shop/Price.java",
            """
            package shop;
            public class Price implements Comparable<Price>, Runnable, com.acme.contract.Named {
                @Override public int compareTo(Price other) { return 0; }
                @Override public void run() { }
                @Override public String toString() { return ""; }
                @Override public String label() { return ""; }
                public void unused() { }
            }
            """,
        )
        fun why(name: String) = NoEntryPoint.why(listOf(walk("Price.$name")), callerDepth = 8)
        for ((name, declared) in listOf("compareTo" to "Comparable", "run" to "Runnable", "toString" to "Object", "unused" to null)) {
            val walk = walk("Price.$name")
            assertEquals(emptyList<String>(), walk.paths())
            assertEquals(listOf("Price.$name"), walk.tops())
            // Phase 7m: `comparable.compareTo(x)` may stand in the code and run it, so "nothing calls it" isn't known
            assertEquals(
                if (declared == null) "may be called dynamically (nothing in the code calls Price.$name)"
                else "may be called through $declared.$name, whose calls aren't followed (Price.$name)",
                why(name),
            )
        }
        assertEquals(listOf("Named Price.label: Price.label"), walk("Price.label").paths())
    }

    /** The project's own interface or parent class isn't a library: with no call in the code, nothing says who calls it. */
    fun testAProjectInterfaceNobodyCallsIsNotALibrary() {
        add("shop/PriceRule.java", "package shop; public interface PriceRule { int apply(int price); }")
        add("shop/BaseRule.java", "package shop; public abstract class BaseRule { protected void audit() { } }")
        add(
            "shop/Discount.java",
            "package shop; public class Discount extends BaseRule implements PriceRule { @Override public int apply(int price) { return price; } @Override protected void audit() { } }",
        )
        for (name in listOf("apply", "audit")) {
            val walk = walk("Discount.$name")
            assertEquals(emptyList<String>(), walk.paths())
            assertEquals(listOf("Discount.$name"), walk.tops())
        }
    }

    /**
     * A mapping written on an interface: the request enters at the controller that implements it, so the interface's method
     * is on that controller's flow instead of starting a second one with the same name.
     */
    fun testAMappedInterfaceMethodIsOnItsControllersFlow() {
        add("shop/OrderApi.java", "package shop; import org.springframework.web.bind.annotation.*; public interface OrderApi { @GetMapping(\"/orders\") String list(); }")
        assertEquals("nothing implements it: as before", listOf("GET /orders: OrderApi.list"), walk("OrderApi.list").paths())

        add("shop/OrderFallback.java", "package shop; public class OrderFallback implements OrderApi { public String list() { return \"\"; } }")
        assertEquals("a fallback isn't a controller", listOf("GET /orders: OrderApi.list"), walk("OrderApi.list").paths())

        add(
            "shop/OrderController.java",
            "package shop; @org.springframework.web.bind.annotation.RestController public class OrderController implements OrderApi { public String list() { return load(); } private String load() { return \"\"; } }",
        )
        assertEquals(listOf("GET /orders: OrderController.list → OrderController.load"), walk("OrderController.load").paths())
        assertEquals(listOf("GET /orders: OrderController.list → OrderApi.list"), walk("OrderApi.list").paths())
    }

    /** The same for JAX-RS, where the interface's own method never is an entry point. */
    fun testAJaxRsInterfaceMethodIsOnItsResourcesFlow() {
        add("shop/PetApi.java", "package shop; import jakarta.ws.rs.*; @Path(\"/pets\") public interface PetApi { @GET String list(); }")
        assertEquals(listOf("PetApi.list"), walk("PetApi.list").tops())
        add("shop/PetResource.java", "package shop; public class PetResource implements PetApi { public String list() { return \"\"; } }")
        assertEquals(listOf("GET /pets: PetResource.list → PetApi.list"), walk("PetApi.list").paths())
    }
}
