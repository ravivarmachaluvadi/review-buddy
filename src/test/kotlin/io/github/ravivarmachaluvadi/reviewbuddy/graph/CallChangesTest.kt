package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/**
 * Phase 4e-2 in the flows: each changed method's removed and new calls, matched to the project. A deleted method is kept
 * by its class and name; a method that still exists carries its file and line; a library method called on a project type
 * is outside the project; JDK calls are dropped. A new call marks the row it made, through an interface its
 * implementation's, but not an Added method's.
 */
class CallChangesTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun flows(): FlowMap = DemoShop.flowMap(myFixture, CHANGED, UNCHANGED)

    private fun flow(map: FlowMap, label: String): Flow = map.flows.single { it.entryPoint.label == label }

    /** "ParameterUtils.handleEscapes · deleted", "Audit.record · Audit.java:3", "Audit.getName · simple", "OrderRepository.save · outside". */
    private fun describe(call: RemovedCall): String {
        val target = call.target
        val where = when {
            call.deleted -> "deleted".also { assertNull("a deleted method has no file", target.filePath) }
            target.outsideProject -> "outside"
            else -> "${target.filePath!!.substringAfterLast('/')}:${target.line}"
        }
        return listOfNotNull(target.display, where, "simple".takeIf { target.trivial }).joinToString(" · ")
    }

    fun testRemovedCallsAreMatchedToTheProject() {
        val map = flows()
        val list = flow(map, "GET /users").root
        assertEquals(
            listOf(
                "ParameterUtils.handleEscapes · deleted",
                "Audit.record · Audit.java:2",
                "Audit.getName · Audit.java:3 · simple",
                "OrderRepository.save · outside",
            ),
            list.removed.map(::describe),
        )
        assertEquals("the deleted member's own key", "shop.util.ParameterUtils#handleEscapes(String)", list.removed[0].target.key)
        assertEquals(list.removed, map.removedCalls.getValue(LIST))
    }

    /** `names.stream().map(ParameterUtils::handleEscapes)`: the method reference is a removed call, the JDK's stream isn't. */
    fun testAMethodReferenceCountsAndTheJdkIsDropped() {
        assertEquals(listOf("ParameterUtils.handleEscapes · deleted"), flow(flows(), "GET /users/names").root.removed.map(::describe))
    }

    /** A deleted class: its constructor is kept by class and name too. */
    fun testACallIntoADeletedClassIsKept() {
        val check = flow(flows(), "POST /users/check").root
        assertEquals(listOf("new LegacyCoupon · deleted"), check.removed.map(::describe))
    }

    /** New calls mark their rows; through an interface, the implementation's. An Added method's row isn't marked. */
    fun testNewCallsMarkTheirRows() {
        val check = flow(flows(), "POST /users/check").root
        assertEquals(
            listOf("Audit.record new", "DbUserLookup.find new", "UserController.log Added", "ParameterUtils.trim"),
            check.children.map { child -> listOfNotNull(child.method.display, "new".takeIf { child.newCall }, child.change?.label).joinToString(" ") },
        )
        val log = check.children.single { it.method.display == "UserController.log" }
        assertFalse("an Added method's calls are all new: none is marked", log.children.any { it.newCall })
    }

    /** A changed member on no flow has its removed calls in the flow map too. */
    fun testAMemberOnNoFlowHasItsRemovedCalls() {
        val map = flows()
        assertTrue(map.readingOrder.any { it.member.key == CLEANUP && it.section == ReadingSection.NO_FLOW })
        assertEquals(listOf("Audit.record · Audit.java:2"), map.removedCalls.getValue(CLEANUP).map(::describe))
        assertEquals("the added log and the deleted handleEscapes have none", setOf(LIST, NAMES, CHECK, CLEANUP), map.removedCalls.keys)
    }

    /**
     * `import org.thirdparty.Audit`: a class from elsewhere is never taken for the project's own `Audit`, which has a
     * `record` too. (On #18919, commons-lang3's StringUtils must not become a project StringUtils.)
     */
    fun testAnImportedClassFromElsewhereIsNotTheProjectsClassOfThatName() {
        val map = flows()
        assertTrue(map.readingOrder.any { it.member.key == REPORT })
        assertNull(map.removedCalls[REPORT])
    }

    /** Hidden with the simple calls: a removed getter. */
    fun testRemovedSimpleCallsHideWithTheSimpleCalls() {
        val shown = flow(flows(), "GET /users").root.withoutSimpleCalls().removed.map { it.target.display }
        assertEquals(listOf("ParameterUtils.handleEscapes", "Audit.record", "OrderRepository.save"), shown)
    }

    companion object {
        const val LIST = "shop.api.UserController#list(String)"
        const val NAMES = "shop.api.UserController#names(List)"
        const val CHECK = "shop.api.UserController#check(String)"
        const val CLEANUP = "shop.service.Cleanup#run()"
        const val REPORT = "shop.service.Report#send()"

        private val REPORT_BASE = """
            package shop.service;
            import org.thirdparty.Audit;
            public class Report {
                public void send() {
                    Audit.record("sent");
                    int done = 1;
                }
            }
        """

        private val UTILS_BASE = """
            package shop.util;
            public class ParameterUtils {
                public static String handleEscapes(String s) { return s.replace("%", "/%"); }
                public static String trim(String s) { return s.trim(); }
            }
        """

        private val UTILS_BRANCH = """
            package shop.util;
            public class ParameterUtils {
                public static String trim(String s) { return s.trim(); }
            }
        """

        private val COUPON = """
            package shop.coupon;
            public class LegacyCoupon {
                public LegacyCoupon(String code) { }
            }
        """

        private val CONTROLLER_BASE = """
            package shop.api;
            import java.util.List;
            import org.springframework.web.bind.annotation.*;
            import shop.audit.Audit;
            import shop.coupon.LegacyCoupon;
            import shop.order.OrderRepository;
            import shop.user.UserLookup;
            import shop.util.ParameterUtils;
            @RestController
            public class UserController {
                private final UserLookup lookup;
                private final Audit audit;
                private final OrderRepository repository;
                public UserController(UserLookup lookup, Audit audit, OrderRepository repository) { this.lookup = lookup; this.audit = audit; this.repository = repository; }
                @GetMapping("/users")
                public List<String> list(String searchVal) {
                    searchVal = ParameterUtils.handleEscapes(searchVal);
                    audit.record(searchVal);
                    audit.getName();
                    repository.save(null);
                    Math.max(1, 2);
                    return lookup.find(searchVal);
                }
                @GetMapping("/users/names")
                public List<String> names(List<String> names) {
                    return names.stream().map(ParameterUtils::handleEscapes).toList();
                }
                @PostMapping("/users/check")
                public String check(String s) {
                    new LegacyCoupon(s);
                    return ParameterUtils.trim(s);
                }
            }
        """

        private val CONTROLLER_BRANCH = """
            package shop.api;
            import java.util.List;
            import org.springframework.web.bind.annotation.*;
            import shop.audit.Audit;
            import shop.order.OrderRepository;
            import shop.user.UserLookup;
            import shop.util.ParameterUtils;
            @RestController
            public class UserController {
                private final UserLookup lookup;
                private final Audit audit;
                private final OrderRepository repository;
                public UserController(UserLookup lookup, Audit audit, OrderRepository repository) { this.lookup = lookup; this.audit = audit; this.repository = repository; }
                @GetMapping("/users")
                public List<String> list(String searchVal) {
                    return lookup.find(searchVal);
                }
                @GetMapping("/users/names")
                public List<String> names(List<String> names) {
                    return names;
                }
                @PostMapping("/users/check")
                public String check(String s) {
                    audit.record(s);
                    String first = lookup.find(s).get(0);
                    log(first);
                    return ParameterUtils.trim(s);
                }
                private void log(String s) {
                    audit.record(s);
                }
            }
        """

        private val CLEANUP_BASE = """
            package shop.service;
            import shop.audit.Audit;
            public class Cleanup {
                private final Audit audit;
                public Cleanup(Audit audit) { this.audit = audit; }
                public void run() {
                    audit.record("cleanup");
                    int done = 1;
                }
            }
        """

        val CHANGED = listOf(
            DemoShop.Changed("src/main/java/shop/api/UserController.java", CONTROLLER_BASE, CONTROLLER_BRANCH),
            DemoShop.Changed("src/main/java/shop/coupon/LegacyCoupon.java", COUPON, null),
            DemoShop.Changed("src/main/java/shop/service/Cleanup.java", CLEANUP_BASE, CLEANUP_BASE.replace("        audit.record(\"cleanup\");\n", "").replace("int done = 1;", "int done = 2;")),
            DemoShop.Changed("src/main/java/shop/util/ParameterUtils.java", UTILS_BASE, UTILS_BRANCH),
            DemoShop.Changed("src/main/java/shop/service/Report.java", REPORT_BASE, REPORT_BASE.replace("        Audit.record(\"sent\");\n", "").replace("int done = 1;", "int done = 2;")),
        )

        val UNCHANGED = mapOf(
            "src/main/java/shop/audit/Audit.java" to """
                package shop.audit;
                public class Audit {
                    public void record(String what) { }
                    public String getName() { return name; }
                    private String name;
                }
            """,
            "src/main/java/shop/order/Order.java" to "package shop.order;\npublic class Order { }",
            "src/main/java/shop/order/OrderRepository.java" to """
                package shop.order;
                public interface OrderRepository extends org.springframework.data.jpa.repository.JpaRepository<Order, Long> {}
            """,
            "src/main/java/shop/user/UserLookup.java" to """
                package shop.user;
                import java.util.List;
                public interface UserLookup { List<String> find(String s); }
            """,
            "src/main/java/shop/user/DbUserLookup.java" to """
                package shop.user;
                import java.util.List;
                public class DbUserLookup implements UserLookup {
                    public List<String> find(String s) { return List.of(s); }
                }
            """,
        )
    }
}
