package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroup
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.graph.DemoShop.Changed
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperStatements

/** The old and new code of each changed method on one flow (phase 5a), and of nothing else. */
class FlowCodeTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private val asked = ArrayList<Pair<String, String>>()

    private fun code(entryPoint: String, changed: List<Changed> = DemoShop.DEMO, unchanged: Map<String, String> = DemoShop.DEMO_UNCHANGED): List<MemberCode> {
        val map = DemoShop.changeMap(myFixture, changed, unchanged)
        val flow = FlowBuilder(project).build(map).flows.single { it.entryPoint.label == entryPoint }
        return FlowCode.of(project, map, flow, DemoShop.texts(changed) { asked += it })
    }

    fun testTheChangedMethodsOfTheFlowInTheOrderTheyRun() {
        assertEquals(
            listOf(
                "OrderController.create(Order, String) Signature changed src/main/java/shop/order/OrderController.java",
                "OrderService.placeOrder(Order, String) Signature changed src/main/java/shop/order/OrderService.java",
                "OrderService.calculateTotal(Order) Modified src/main/java/shop/order/OrderService.java",
                "OrderService.applyDiscount(Order, String) Added src/main/java/shop/order/OrderService.java",
                "DiscountPolicy.apply(long, String) Added src/main/java/shop/discount/DiscountPolicy.java",
            ),
            code("POST /orders").map { "${FlowText.describe(it.member)} ${it.member.kind.label} ${it.path}" },
        )
    }

    /** The old version is the method it was, though its key (its parameters) is another one now. */
    fun testASignatureChangeHasBothVersions() {
        val create = code("POST /orders").first()
        assertEquals(
            """
            @PostMapping("/orders")
            public Order create(Order order) {
                return orderService.placeOrder(order);
            }
            """.trimIndent(),
            create.before,
        )
        assertEquals(
            """
            @PostMapping("/orders")
            public Order create(Order order, @RequestParam(required = false) String discountCode) {
                return orderService.placeOrder(order, discountCode);
            }
            """.trimIndent(),
            create.after,
        )
    }

    fun testAnAddedMethodHasNoOldVersionAndAModifiedOneHasBoth() {
        val byName = code("POST /orders").associateBy { it.member.name }
        assertNull(byName.getValue("applyDiscount").before)
        assertEquals("void applyDiscount(Order order, String code) {\n    order.setTotal(discountPolicy.apply(order.getTotal(), code));\n}", byName.getValue("applyDiscount").after)
        assertEquals("long calculateTotal(Order order) {\n    return order.getTotal();\n}", byName.getValue("calculateTotal").before)
        assertEquals("long calculateTotal(Order order) {\n    return Math.max(order.getTotal(), 0);\n}", byName.getValue("calculateTotal").after)
    }

    /** Only the flow's own files, each side at its own commit, and a new file isn't asked for on the base. */
    fun testReadsOnlyTheFlowsFiles() {
        code("POST /orders")
        val service = "src/main/java/shop/order/OrderService.java"
        val controller = "src/main/java/shop/order/OrderController.java"
        val policy = "src/main/java/shop/discount/DiscountPolicy.java"
        assertEquals(
            setOf("1a2b3c4d" to service, "HEAD" to service, "1a2b3c4d" to controller, "HEAD" to controller, "HEAD" to policy),
            asked.toSet(),
        )
        assertEquals("each once", asked.size, asked.toSet().size)
    }

    /** Overloads: the version that changed, not the first one with the name. */
    fun testAnOverloadIsFoundByItsParameters() {
        val path = "src/main/java/shop/A.java"
        fun source(second: String) = """
            package shop;
            import org.springframework.web.bind.annotation.*;
            @RestController
            public class A {
                @GetMapping("/a")
                public int get() { return find("x"); }
                int find(int id) { return 1; }
                /** By name. */
                int find(String name) { return $second; }
            }
        """
        val find = code("GET /a", listOf(Changed(path, source("2"), source("3"))), emptyMap()).single()
        assertEquals("/** By name. */\nint find(String name) { return 2; }", find.before)
        assertEquals("/** By name. */\nint find(String name) { return 3; }", find.after)
    }

    /** A changed SQL statement of a mapper XML file is a step too: the whole element, from both sides. */
    fun testAStatementsTwoVersions() {
        val path = "src/main/resources/mapper/OrderMapper.xml"
        val base = "<mapper namespace=\"shop.OrderMapper\">\n    <update id=\"markPaid\">\n        update orders set paid = 1\n    </update>\n</mapper>"
        val branch = base.replace("paid = 1", "paid = 2")
        val mapping = MapperStatements.map(base, branch)!!
        val file = ChangedFile(path, "old/OrderMapper.xml", FileChangeStatus.RENAMED, 1, 1, false)
        val map = ChangeMap(BranchDiff("b", "master", "base", listOf(file), head = "head"), listOf(FileReview(file, mapping.members, false, ImportanceGroup.entries.first(), mapper = true)))
        val step = FlowStep(MethodNode("shop.OrderMapper#sql:markPaid", "OrderMapper: update markPaid", "C:/repo/$path", 1, sql = true), ChangeKind.MODIFIED, emptyList())
        val flow = Flow(EntryPoint(EntryPointKind.HTTP, "POST /pay"), FlowStep(MethodNode("shop.C#pay()", "C.pay", null, null), null, listOf(step, step)))

        val code = FlowCode.of(project, map, flow) { requests -> requests.map { mapOf(("base" to "old/OrderMapper.xml") to base, ("head" to path) to branch)[it] } }

        val statement = code.single() // on the flow twice, listed once
        assertEquals("<update id=\"markPaid\">\n    update orders set paid = 1\n</update>", statement.before)
        assertEquals("<update id=\"markPaid\">\n    update orders set paid = 2\n</update>", statement.after)
    }

    /** The statement had no database before: its old text is the one it was made from. */
    fun testAStatementThatGotADatabase() {
        val path = "src/main/resources/mapper/OrderMapper.xml"
        val base = "<mapper namespace=\"shop.OrderMapper\">\n<select id=\"a\">select 1</select>\n<select id=\"open\">select 2</select>\n</mapper>"
        val branch = base.replace("id=\"open\"", "id=\"open\" databaseId=\"mysql\"")
        val mapping = MapperStatements.map(base, branch)!!
        val file = ChangedFile(path, null, FileChangeStatus.MODIFIED, 1, 1, false)
        val map = ChangeMap(BranchDiff("b", "master", "base", listOf(file), head = "head"), listOf(FileReview(file, mapping.members, false, ImportanceGroup.entries.first(), mapper = true)))
        val step = FlowStep(MethodNode("shop.OrderMapper#sql:open (mysql)", "OrderMapper: select open (mysql)", "C:/repo/$path", 2, sql = true), ChangeKind.MODIFIED, emptyList())

        val code = FlowCode.of(project, map, Flow(EntryPoint(EntryPointKind.HTTP, "GET /open"), step)) { requests -> requests.map { mapOf(("base" to path) to base, ("head" to path) to branch)[it] } }.single()

        assertEquals("<select id=\"open\">select 2</select>", code.before)
        assertEquals("<select id=\"open\" databaseId=\"mysql\">select 2</select>", code.after)
    }

    /** A method that was only laid out differently is on the flow, but not a change to explain. */
    fun testAReformattedMethodOnTheFlowIsNotListed() {
        val path = "src/main/java/shop/A.java"
        fun source(one: String, two: String) = """
            package shop;
            import org.springframework.web.bind.annotation.*;
            @RestController
            public class A {
                @GetMapping("/a")
                public int get() { return two(); }
                int one() { $one }
                int two() { $two }
            }
        """
        val changed = listOf(Changed(path, source("return 1;", "return one() + 2;"), source("return  1;", "return one() + 3;")))
        val map = DemoShop.changeMap(myFixture, changed)
        val flow = FlowBuilder(project).build(map).flows.single()
        assertEquals("both are on the flow", listOf("GET /a → A.two → A.one"), FlowText.paths(flow))
        assertEquals("both are in the change map", setOf("one", "two"), map.files.flatMap { it.members }.map { it.name }.toSet())
        assertEquals(listOf("two"), FlowCode.of(project, map, flow, DemoShop.texts(changed)).map { it.member.name })
    }

    /** Only the old version is missing: shown as it is, a changed method would look like a new one. */
    fun testAnUnreadableOldVersionIsNotAnAddedMethod() {
        val map = DemoShop.changeMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED)
        val flow = FlowBuilder(project).build(map).flows.single { it.entryPoint.label == "POST /orders" }
        val texts = DemoShop.texts(DemoShop.DEMO)
        val code = FlowCode.of(project, map, flow) { requests -> texts(requests).mapIndexed { i, text -> text.takeIf { requests[i].first == "HEAD" } } }
        assertEquals(
            mapOf("create" to false, "placeOrder" to false, "calculateTotal" to false, "applyDiscount" to true, "apply" to true),
            code.associate { it.member.name to it.complete },
        )
    }

    /** Git can't read a file: no code, and nobody is told the method was added. */
    fun testAFileThatCantBeReadLeavesTheCodeOut() {
        val map = DemoShop.changeMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED)
        val flow = FlowBuilder(project).build(map).flows.single { it.entryPoint.label == "POST /orders" }
        val code = FlowCode.of(project, map, flow) { requests -> requests.map { null } }
        assertEquals(5, code.size)
        assertTrue(code.all { it.before == null && it.after == null && !it.complete })
    }

    // ---- the unchanged methods between two changed ones (phase 6d) ----

    private fun shop(top: String, deep: String) = """
        package shop;
        import org.springframework.web.bind.annotation.*;
        @RestController
        public class A {
            private final B b = new B();
            @GetMapping("/a")
            public int get() { return top(); }
            int top() { $top }
            int mid() { return 0; }
            /** Picks the kind. */
            int mid(int kind) {
                return b.deep(kind, false);
            }
            int side() { return 7; }
            int deep() { $deep }
        }
    """

    private val other = """
        package shop;
        public class B {
            int deep(int kind, boolean strict) { return new A().deep() + leaf(); }
            int leaf() { return 3; }
        }
    """

    private val pathA = "src/main/java/shop/A.java"

    private fun between(root: String = "/src", unchanged: Map<String, String> = mapOf("src/main/java/shop/B.java" to other), missing: Boolean = false): List<UnchangedCode> {
        val changed = listOf(Changed(pathA, shop("return mid(1);", "return 1;"), shop("return mid(2) + side() + mid(3);", "return 2;")))
        val map = DemoShop.changeMap(myFixture, changed, unchanged)
        val flow = FlowBuilder(project).build(map).flows.single { it.entryPoint.label == "GET /a" }
        // The fixture's source root is /src, so a file's path in its "repository" is shop/A.java
        val texts = mapOf("shop/A.java" to changed.single().branch!!.trimIndent(), "shop/B.java" to other.trimIndent())
        return FlowCode.between(project, java.nio.file.Path.of(root), map, flow) { requests ->
            asked += requests
            requests.map { (revision, path) -> texts[path].takeIf { revision == "HEAD" && !missing } }
        }
    }

    /** Not A.get above the first change, not B.leaf below the last one, not the changed ones, and mid only once. */
    fun testTheUnchangedMethodsBetweenTwoChangedOnesCallersFirst() {
        val found = between()
        assertEquals(listOf("A.mid", "B.deep"), found.map { it.method.display })
        assertEquals(listOf("shop/A.java", "shop/B.java"), found.map { it.path })
        assertEquals("/** Picks the kind. */\nint mid(int kind) {\n    return b.deep(kind, false);\n}", found[0].code)
        assertEquals("int deep(int kind, boolean strict) { return new A().deep() + leaf(); }", found[1].code)
        assertEquals("only the branch, each file once", listOf("HEAD" to "shop/A.java", "HEAD" to "shop/B.java"), asked)
    }

    fun testAnUnchangedMethodThatCantBeReadIsStillNamed() {
        assertEquals(listOf("A.mid" to null, "B.deep" to null), between(missing = true).map { it.method.display to it.code })
    }

    fun testAFileOutsideTheRepositoryIsNotRead() {
        val found = between(root = "/elsewhere")
        assertEquals(listOf<String?>(null, null), found.map { it.path })
        assertEquals(listOf<String?>(null, null), found.map { it.code })
        assertEquals(emptyList<Pair<String, String>>(), asked)
    }

    /** A statement around a changed fragment, a field that makes a call, and a constructor nobody wrote. */
    fun testWhatIsNoMethodCanBeInBetweenToo() {
        val xml = "<mapper namespace=\"shop.OrderMapper\">\n    <sql id=\"open\">paid = 0</sql>\n    <select id=\"findOpen\">\n        select * from orders where <include refid=\"open\"/>\n    </select>\n</mapper>"
        val texts = mapOf("m/OrderMapper.xml" to xml, "shop/A.java" to "package shop;\nclass A {\n    private final B b = new B();\n}\n")
        fun node(key: String, path: String) = MethodNode(key, key.substringAfter('.'), "C:/repo/$path", 1)
        val changed = FlowStep(node("shop.C#low()", "shop/C.java"), ChangeKind.MODIFIED, emptyList())
        fun step(key: String, path: String, vararg children: FlowStep) = FlowStep(node(key, path), null, children.toList())
        val statement = step("shop.OrderMapper#sql:findOpen", "m/OrderMapper.xml", changed)
        val root = FlowStep(
            node("shop.C#top()", "shop/C.java"), ChangeKind.MODIFIED,
            // The statement twice: it is listed once
            listOf(statement, step("shop.A#b", "shop/A.java", step("shop.A#A()", "shop/A.java", changed)), statement),
        )
        val map = ChangeMap(BranchDiff("b", "master", "base", emptyList(), head = "head"), emptyList())
        val found = FlowCode.between(project, java.nio.file.Path.of("C:/repo"), map, Flow(EntryPoint(EntryPointKind.HTTP, "GET /x"), root)) { requests -> requests.map { (_, path) -> texts[path] } }
        assertEquals(
            listOf("<select id=\"findOpen\">\n    select * from orders where <include refid=\"open\"/>\n</select>", "private final B b = new B();", null),
            found.map { it.code },
        )
    }

    fun testAFlowWithoutOneInBetweenHasNone() {
        val map = DemoShop.changeMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED)
        val flow = FlowBuilder(project).build(map).flows.single { it.entryPoint.label == "POST /orders" }
        assertEquals(emptyList<UnchangedCode>(), FlowCode.between(project, java.nio.file.Path.of("/src"), map, flow) { fail("nothing to read"); emptyList() })
    }
}
