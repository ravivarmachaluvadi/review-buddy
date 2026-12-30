package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.hints.CallerCount
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType

/**
 * How many places in the open project call a changed method, for the gutter markers and the Hints tab: every call site
 * (a method calling it twice counts twice), in main code and in tests apart. A call through an interface or superclass
 * method it overrides reaches it too, so it counts; a library method it overrides doesn't (every `runnable.run()` in the
 * project would otherwise count for each `run()` written in it). A Javadoc link isn't a call.
 */
class CallerCounterTest : LightJavaCodeInsightFixtureTestCase() {

    /** A mock JDK 21, so `Runnable` below is a real library type (the default set-up didn't resolve it). */
    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    fun testCallSitesInMainCodeAndInTestsAreCountedApart() {
        myFixture.addFileToProject("shop/OrderService.java", "package shop;\npublic class OrderService {\n    public void place(String code) { }\n}\n")
        myFixture.addFileToProject(
            "shop/Cart.java",
            """
            package shop;
            /** Uses {@link OrderService#place(String)}. */
            public class Cart {
                void twice(OrderService s) { s.place("a"); s.place("b"); }
                void later(OrderService s) { Runnable r = () -> s.place("c"); r.run(); }
            }
            """.trimIndent(),
        )
        myFixture.addFileToProject("shop/OrderServiceTest.java", "package shop;\npublic class OrderServiceTest {\n    void places() { new OrderService().place(\"t\"); }\n}\n")
        assertEquals(CallerCount(main = 3, tests = 1), count(method("shop.OrderService", "place(String)")))
    }

    /**
     * Phase 4g-3: a class in `src/main` named like a test (a load generator shipped with the app) is main code, so its
     * calls count as main-code callers. The folder wins over the name; outside `src/main` the name still says test.
     */
    fun testAMainCodeClassNamedLikeATestCountsAsMainCode() {
        // The called class sits in its package's folder so the calls resolve; the callers' paths are what the rule reads
        myFixture.addFileToProject("shop/OrderService.java", "package shop;\npublic class OrderService {\n    public void place(String code) { }\n}\n")
        myFixture.addFileToProject("src/main/java/shop/LoadTest.java", "package shop;\npublic class LoadTest {\n    void run(OrderService s) { s.place(\"load\"); }\n}\n")
        myFixture.addFileToProject("src/test/java/shop/OrderServiceTest.java", "package shop;\npublic class OrderServiceTest {\n    void places() { new OrderService().place(\"t\"); }\n}\n")
        myFixture.addFileToProject("tools/GenerateTest.java", "package shop;\npublic class GenerateTest {\n    void go() { new OrderService().place(\"g\"); }\n}\n")
        assertEquals(CallerCount(main = 1, tests = 2), count(method("shop.OrderService", "place(String)")))
    }

    /** Phase 7j: IntelliJ's search also reports calls to the other implementation, and to a child's version. */
    fun testACallOfAnotherVersionDoesNotCount() {
        myFixture.addFileToProject("shop/Orders.java", "package shop;\npublic interface Orders {\n    void place(String code);\n}\n")
        myFixture.addFileToProject("shop/OrderService.java", "package shop;\npublic class OrderService implements Orders {\n    public void place(String code) { }\n}\n")
        myFixture.addFileToProject("shop/FastOrders.java", "package shop;\npublic class FastOrders extends OrderService {\n    @Override public void place(String code) { }\n}\n")
        myFixture.addFileToProject("shop/QuickOrders.java", "package shop;\npublic interface QuickOrders extends Orders {\n}\n")
        myFixture.addFileToProject("shop/QuickService.java", "package shop;\npublic class QuickService implements QuickOrders {\n    public void place(String code) { }\n}\n")
        myFixture.addFileToProject("shop/SlowOrders.java", "package shop;\npublic class SlowOrders implements Orders {\n    public void place(String code) { }\n}\n")
        myFixture.addFileToProject(
            "shop/Cart.java",
            "package shop;\npublic class Cart {\n    void a(SlowOrders s) { s.place(\"a\"); }\n    void b(FastOrders f) { f.place(\"b\"); }\n    void c(Orders o) { o.place(\"c\"); }\n    void d(OrderService o) { o.place(\"d\"); }\n    void e(QuickOrders q) { q.place(\"e\"); }\n}\n",
        )
        assertEquals(CallerCount(main = 2, tests = 0), count(method("shop.OrderService", "place(String)")))
    }

    fun testACallThroughAnInterfaceCountsForTheImplementation() {
        myFixture.addFileToProject("shop/Orders.java", "package shop;\npublic interface Orders {\n    void place(String code);\n}\n")
        myFixture.addFileToProject("shop/OrderService.java", "package shop;\npublic class OrderService implements Orders {\n    public void place(String code) { }\n}\n")
        myFixture.addFileToProject(
            "shop/OrderController.java",
            """
            package shop;
            public class OrderController {
                void post(Orders orders) { orders.place("x"); }
                void direct(OrderService service) { service.place("y"); }
            }
            """.trimIndent(),
        )
        assertEquals(CallerCount(main = 2, tests = 0), count(method("shop.OrderService", "place(String)")))
    }

    fun testALibraryMethodItOverridesDoesNotBringItsCalls() {
        myFixture.addFileToProject("shop/Job.java", "package shop;\npublic class Job implements Runnable {\n    public void run() { }\n}\n")
        myFixture.addFileToProject(
            "shop/Runner.java",
            "package shop;\npublic class Runner {\n    void any(Runnable r) { r.run(); }\n    void job(Job j) { j.run(); }\n}\n",
        )
        val run = myFixture.findClass("shop.Job").findMethodsByName("run", false).single()
        assertEquals("the test needs Runnable.run to resolve, or it proves nothing", listOf("java.lang.Runnable"), run.findSuperMethods().map { it.containingClass?.qualifiedName })
        assertEquals(CallerCount(main = 1, tests = 0), count(method("shop.Job", "run()")))
    }

    fun testAConstructorsCallersAreItsNewExpressions() {
        myFixture.addFileToProject("shop/Order.java", "package shop;\npublic class Order {\n    public Order(String id) { }\n}\n")
        myFixture.addFileToProject("shop/Shop.java", "package shop;\npublic class Shop {\n    Order one() { return new Order(\"1\"); }\n}\n")
        assertEquals(CallerCount(main = 1, tests = 0), count(method("shop.Order", "Order(String)", MemberType.CONSTRUCTOR)))
    }

    /**
     * Phase 4h-1 (found in `runIde`): a value written in an annotation sets an attribute, it doesn't call it, so the
     * gutter would have said "1 caller" for the demo's `ShopGet.value()`. Only the real `audit.value()` counts.
     */
    fun testAValueWrittenInAnAnnotationIsNotACall() {
        myFixture.addFileToProject("shop/Audit.java", "package shop;\npublic @interface Audit {\n    String value() default \"\";\n}\n")
        myFixture.addFileToProject(
            "shop/Shop.java",
            """
            package shop;
            @Audit("shop")
            public class Shop {
                @Audit(value = "field") private int count;
                @Audit("list") void list(@Audit("p") String p) { }
                String read(Audit audit) { return audit.value(); }
            }
            """.trimIndent(),
        )
        assertEquals(CallerCount(main = 1, tests = 0), count(method("shop.Audit", "value()")))
    }

    /** Phase 7p: `import static shop.Rules.only` counted as one more place, and one of a name that two methods have for both. */
    fun testAStaticImportIsNotACall() {
        myFixture.addFileToProject("shop/Rules.java", "package shop;\npublic class Rules {\n    public static int only(int n) { return n; }\n    public static int check(int n) { return n; }\n    public static int check(String s) { return 0; }\n}\n")
        myFixture.addFileToProject("web/Uses.java", "package web;\nimport static shop.Rules.only;\nimport static shop.Rules.check;\nclass Uses {\n    int one() { return only(1) + check(2); }\n}\n")
        val found = listOf("only(int)", "check(int)", "check(String)").map { count(method("shop.Rules", it)) }
        assertEquals(listOf(CallerCount(main = 1, tests = 0), CallerCount(main = 1, tests = 0), CallerCount(main = 0, tests = 0)), found)
    }

    /** Phase 7p: a `try (…)` ends with a `close()`, and a pattern reads a record's values with its methods. The gutter said "no callers in this project". */
    fun testACallThatNobodyWritesCounts() {
        myFixture.addFileToProject("shop/Desk.java", "package shop;\npublic class Desk implements AutoCloseable {\n    public void close() { }\n}\n")
        myFixture.addFileToProject("shop/Size.java", "package shop;\npublic record Size(int width) {\n    public int width() { return Math.max(width, 0); }\n}\n")
        myFixture.addFileToProject("shop/Shop.java", "package shop;\nclass Shop {\n    void a() { try (Desk desk = new Desk()) { } }\n    boolean b(Object o) { return o instanceof Size(var width); }\n}\n")
        myFixture.addFileToProject("src/test/java/shop/ShopTest.java", "package shop;\nclass ShopTest {\n    void a(Desk desk) { try (desk) { } desk.close(); }\n    boolean b(Object o) { return o instanceof Size(int width); }\n}\n")
        val found = listOf(count(method("shop.Desk", "close()")), count(method("shop.Size", "width()")))
        assertEquals(listOf(CallerCount(main = 1, tests = 2), CallerCount(main = 1, tests = 1)), found)
    }

    /** Phase 7p, kestra's `fromByteString`: "no callers in this project" was untrue where IntelliJ can't tell what a call means, or the JDK calls it. */
    fun testNoCallersFoundThoughThereMayBeSome() {
        myFixture.addFileToProject("shop/Mapper.java", "package shop;\npublic class Mapper {\n    int map(gen.Order o) { return 1; }\n    int map(api.Order o) { return 2; }\n    int alone(int n) { return n; }\n}\n")
        myFixture.addFileToProject("shop/Web.java", "package shop;\nclass Web {\n    int a(Mapper m, gen.Source s) { return m.map(s.order()); }\n}\n")
        myFixture.addFileToProject("shop/Job.java", "package shop;\npublic class Job implements Runnable {\n    public void run() { }\n}\n")
        myFixture.addFileToProject("src/test/java/shop/JobTest.java", "package shop;\nclass JobTest {\n    void runs() { new Job().run(); }\n}\n")
        val found = listOf("shop.Mapper" to "map(gen.Order)", "shop.Mapper" to "alone(int)", "shop.Job" to "run()").map { (cls, name) ->
            count(method(cls, name)).let { "$name: ${CallerCount.words(it)} / ${CallerCount.words(it, reason = false)}" }
        }
        assertEquals(
            """
            map(gen.Order): no callers found, may be called from Web.a: IntelliJ can't tell which map is meant / no callers found
            alone(int): no callers in this project / no callers in this project
            run(): 1 caller (1 in tests), may be called through Runnable.run, whose calls aren't followed / 1 caller (1 in tests)
            """.trimIndent(),
            found.joinToString("\n"),
        )
    }

    fun testAMethodNotInTheOpenProjectIsNotCounted() {
        assertNull(count(method("shop.Missing", "gone()")))
    }

    /** The gutter marks changed main-code methods with their callers; deleted code isn't there to count, tests aren't called. */
    fun testCountAllCountsTheChangedMainCodeMethodsOnly() {
        myFixture.addFileToProject(
            "shop/OrderService.java",
            "package shop;\npublic class OrderService {\n    int discount;\n    public OrderService() { }\n    public void place(String code) { log(code); }\n    void log(String s) { }\n}\n",
        )
        myFixture.addFileToProject("shop/Cart.java", "package shop;\npublic class Cart {\n    void buy() { new OrderService().place(\"a\"); }\n}\n")
        val service = "src/main/java/shop/OrderService.java"
        val test = "src/test/java/shop/OrderServiceTest.java"
        val place = method("shop.OrderService", "place(String)")
        val constructor = method("shop.OrderService", "OrderService()", MemberType.CONSTRUCTOR, ChangeKind.ADDED)
        val files = listOf(
            review(
                service, place, constructor,
                method("shop.OrderService", "cancel()", kind = ChangeKind.DELETED),
                method("shop.OrderService", "log(String)", kind = ChangeKind.MECHANICAL),
                ChangedMember(MemberType.FIELD, "shop.OrderService", "discount", "discount", "shop.OrderService#discount", ChangeKind.MODIFIED, 2, 2),
                ChangedMember(MemberType.CLASS, "shop.OrderService", "OrderService", "OrderService", "shop.OrderService", ChangeKind.MODIFIED, 1, 1),
            ),
            review(test, method("shop.OrderServiceTest", "places()", kind = ChangeKind.ADDED)),
        )
        val map = ChangeMap(BranchDiff("feature/x", "master", "1a2b3c4d", files.map { it.file }), files)
        assertEquals(
            mapOf(place.key to CallerCount(main = 1, tests = 0), constructor.key to CallerCount(main = 1, tests = 0)),
            CallerCounter(project).countAll(map),
        )
    }

    private fun count(member: ChangedMember): CallerCount? = CallerCounter(project).count(member)

    private fun method(classFqn: String, signature: String, type: MemberType = MemberType.METHOD, kind: ChangeKind = ChangeKind.MODIFIED) =
        ChangedMember(type, classFqn, signature.substringBefore('('), signature, "$classFqn#$signature", kind, 2, 2)

    private fun review(path: String, vararg members: ChangedMember) = FileReview(
        ChangedFile(path, null, FileChangeStatus.MODIFIED, 1, 1, false), members.toList(), false,
        ImportanceGroups.classify(path, emptySet(), mechanical = false),
    )
}
