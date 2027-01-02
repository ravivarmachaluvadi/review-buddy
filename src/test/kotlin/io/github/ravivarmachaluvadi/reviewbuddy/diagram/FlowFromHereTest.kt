package io.github.ravivarmachaluvadi.reviewbuddy.diagram

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallSequenceBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.DemoShop
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowStep
import io.github.ravivarmachaluvadi.reviewbuddy.graph.RpcShop
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import io.github.ravivarmachaluvadi.reviewbuddy.graph.WayFinder
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind

/**
 * "Flow from here", the drawing: the numbered sequence diagram Flow Lens is handed, its filters, the merge above 5
 * participants, the map back to the code, and the two lines shown above it (size, and where the method is reached from).
 */
class FlowFromHereTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun add(path: String, code: String) {
        myFixture.addFileToProject(path, code.trimIndent())
    }

    /** "pkg.Class.method" (the only method with that name in the class). */
    private fun method(name: String): PsiMethod {
        val cls = JavaPsiFacade.getInstance(project).findClass(name.substringBeforeLast('.'), GlobalSearchScope.projectScope(project))
        assertNotNull("no class for $name", cls)
        return cls!!.methods.single { it.name == name.substringAfterLast('.') }
    }

    /** The demo branch (feature/order-discount) in the project, and its changes by method key. */
    private fun demoChanges(): Map<String, ChangeKind> = FlowFromHere.changesOf(DemoShop.changeMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED))

    private fun draw(name: String, options: FromHereOptions = FromHereOptions(), changes: Map<String, ChangeKind> = emptyMap()) =
        FlowFromHere.draw(project, method(name), options, changes)

    private fun messages(source: String) = source.lines().map(String::trim).filter { "->>" in it }

    fun testTheDemoMethodIsANumberedDiagramInRunOrder() {
        val changes = demoChanges()
        val drawn = draw("shop.order.OrderService.placeOrder", changes = changes)
        assertEquals("OrderService.placeOrder", drawn.diagram.title)
        assertEquals(DiagramKind.SEQUENCE, drawn.diagram.kind)
        assertEquals(
            """
            sequenceDiagram
              autonumber
              participant p1 as OrderService
              participant p2 as DiscountPolicy
              participant p3 as OrderRepository
              rect rgba(201, 133, 0, 0.18)
                p1->>p1: calculateTotal · Modified
              end
              opt if discountCode<br>!= null
                rect rgba(46, 158, 79, 0.16)
                  p1->>p1: applyDiscount · Added
                end
                activate p1
                rect rgba(46, 158, 79, 0.16)
                  p1->>p2: apply · Added
                end
                deactivate p1
              end
              p1->>p3: save · outside this project
            """.trimIndent(),
            drawn.diagram.source,
        )
        assertEquals("4 calls across 3 classes", drawn.size)
    }

    /** p1 opens the method drawn from; each other participant its first call; each message the method it calls. */
    fun testEachMessageMapsToItsMethodAndToWhereTheCallIsWritten() {
        val drawn = draw("shop.order.OrderService.placeOrder", changes = demoChanges())
        assertEquals(
            listOf(
                "p1 → OrderService.placeOrder",
                "p2 → DiscountPolicy.apply",
                "p3 → OrderRepository.save",
                "m1 → OrderService.calculateTotal",
                "m2 → OrderService.applyDiscount",
                "m3 → DiscountPolicy.apply",
                "m4 → OrderRepository.save",
            ),
            drawn.diagram.targets.map { (id, method) -> "$id → ${method.display}" },
        )
        // Lines of DemoShop.ORDER_SERVICE_BRANCH, 0-based: placeOrder's calls on 10, 12 and 14, applyDiscount's on 20
        assertEquals(listOf("m1" to 10, "m2" to 12, "m3" to 20, "m4" to 14), drawn.callSites.map { (id, site) -> id to site.line })
        assertTrue(drawn.callSites.values.all { it.filePath!!.endsWith("shop/order/OrderService.java") })
    }

    // ---- step by step (phase 9a) ----

    private val demo by lazy { demoChanges() }

    private fun steps(vararg presses: StepPress, kind: DiagramKind = DiagramKind.SEQUENCE): FromHere {
        val changes = demo // writes the demo's code, which the trees are read from
        fun tree(opened: Set<List<String>>) = StepTree(CallSequenceBuilder.steps(project, opened).build(method("shop.order.OrderService.placeOrder")), opened)
        var run = StepRun.start(tree(emptySet()), FromHereOptions(), changes)
        for (press in presses) {
            run.opens(press)?.let { run = run.with(tree(it), FromHereOptions(), changes) }
            run = run.press(press)
        }
        return FlowFromHere.diagram(run, FromHereOptions(), changes, kind)
    }

    fun testStepByStepDrawsOnlyWhatWasGoneThrough() {
        assertEquals("sequenceDiagram\n  autonumber\n  participant p1 as OrderService", steps().diagram.source)
        val asked = steps(StepPress.Next, StepPress.Choose(0))
        assertEquals(
            """
            sequenceDiagram
              autonumber
              participant p1 as OrderService
              rect rgba(201, 133, 0, 0.18)
                p1->>p1: calculateTotal · Modified
              end
              opt if<br>discountCode<br>!= null
                rect rgba(46, 158, 79, 0.16)
                  p1->>p1: applyDiscount · Added · more inside
                end
              end
            """.trimIndent(),
            asked.diagram.source,
        )
        assertEquals("2 calls across 1 class", asked.size)
        assertEquals(listOf("m1" to 10, "m2" to 12), asked.callSites.map { (id, site) -> id to site.line })
        assertFalse("more inside" in steps(StepPress.Next, StepPress.Choose(0), StepPress.Into).diagram.source)
    }

    fun testStepByStepAsAFlowchart() {
        val source = steps(StepPress.Next, StepPress.Choose(0), kind = DiagramKind.FLOWCHART).diagram.source
        assertTrue(source, "applyDiscount<br>Added<br>more inside" in source)
        assertFalse(source, "calculateTotal<br>Modified<br>more inside" in source)
        assertFalse("more inside" in draw("shop.order.OrderService.placeOrder", FromHereOptions(depth = 1)).diagram.source)
    }

    // ---- what a click opens, and what the caret lights (phase 3b-2) ----

    private fun message(action: DiagramAction, index: Int) = DiagramHit(action, message = index, from = "p1", to = "p1")

    /** A double-click opens the method a step calls; a walk step (← →) the line where the call is written. */
    fun testADoubleClickOpensTheCalledMethodAndAWalkStepTheLineOfTheCall() {
        val drawn = draw("shop.order.OrderService.placeOrder", changes = demoChanges())
        val opened = FlowFromHere.place(drawn, message(DiagramAction.OPEN, 2)) as FromHerePlace.Method
        assertEquals("OrderService.applyDiscount", opened.method.display)

        val walked = FlowFromHere.place(drawn, message(DiagramAction.WALK, 2)) as FromHerePlace.Line
        assertTrue(walked.filePath, walked.filePath.endsWith("shop/order/OrderService.java"))
        assertEquals(12, walked.line) // applyDiscount(order, discountCode); inside placeOrder

        // A library method has no code to open, but walking to it still shows where it is called
        assertEquals(14, (FlowFromHere.place(drawn, message(DiagramAction.WALK, 4)) as FromHerePlace.Line).line)
        // A participant opens the first method called on it
        assertEquals("DiscountPolicy.apply", (FlowFromHere.place(drawn, DiagramHit(DiagramAction.OPEN, node = "p2")) as FromHerePlace.Method).method.display)
        assertNull(FlowFromHere.place(drawn, message(DiagramAction.OPEN, 9)))
    }

    /** The caret on a line that makes a drawn call lights that step; elsewhere in a called method, the first step calling it. */
    fun testTheCaretLightsTheCallOnItsLineElseTheFirstCallOfItsMethod() {
        val drawn = draw("shop.order.OrderService.placeOrder", changes = demoChanges())
        val path = drawn.callSites.getValue("m1").filePath!!
        val placeOrder = "shop.order.OrderService#placeOrder(Order,String)"
        assertEquals(DiagramSelection.Message(2), FlowFromHere.selection(drawn, path, 12, placeOrder))
        assertEquals(DiagramSelection.Message(3), FlowFromHere.selection(drawn, path, 20, "shop.order.OrderService#applyDiscount(Order,String)"))
        // Line 17 is calculateTotal's body: Math.max is the JDK's, so nothing is drawn there; its method is step 1
        assertEquals(DiagramSelection.Message(1), FlowFromHere.selection(drawn, path, 17, "shop.order.OrderService#calculateTotal(Order)"))
        // placeOrder's own first line: nothing on the diagram calls placeOrder
        assertNull(FlowFromHere.selection(drawn, path, 9, placeOrder))
        // The same line number in another file is not the call
        assertNull(FlowFromHere.selection(drawn, "/src/shop/Other.java", 12, null))
    }

    // ---- two calls on one line (phase 4i-2) ----

    /** DemoShop's OrderService as the tests add it: its lines, 0-based. */
    private val orderService = DemoShop.ORDER_SERVICE_BRANCH.trimIndent().lines()

    /**
     * Two calls on one line keep their column, so a walk step lands on its own call (3b-2 on apache/dolphinscheduler
     * #18830: walking to steps 3 and 4 opened the same spot, the start of line 87). With simple calls shown, placeOrder's
     * line 10 is `order.setTotal(calculateTotal(order));` (steps 1 and 3) and applyDiscount's line 20 makes steps 5, 6, 7.
     */
    fun testAWalkStepLandsOnItsCallNotTheLineStart() {
        val drawn = draw("shop.order.OrderService.placeOrder", FromHereOptions(simpleCalls = true), demoChanges())
        fun walk(step: Int) = (FlowFromHere.place(drawn, message(DiagramAction.WALK, step)) as FromHerePlace.Line).let { it.line to it.column }
        assertEquals(10 to orderService[10].indexOf("calculateTotal"), walk(1))
        assertEquals(10 to orderService[10].indexOf("setTotal"), walk(3))
        assertEquals(20 to orderService[20].indexOf("getTotal"), walk(5))
        assertEquals(20 to orderService[20].indexOf("apply("), walk(6))
        assertEquals(20 to orderService[20].indexOf("setTotal"), walk(7))
        // A double-click still opens the method the step calls
        assertEquals("Order.setTotal", (FlowFromHere.place(drawn, message(DiagramAction.OPEN, 7)) as FromHerePlace.Method).method.display)
    }

    /**
     * On a line with several drawn calls the caret lights the call whose name is at or before it; before every call on the
     * line, the first step written there, as before (that is also what a caret with no column gets).
     */
    fun testTheCaretLightsTheCallItIsOnWhenALineHasTwo() {
        val drawn = draw("shop.order.OrderService.placeOrder", FromHereOptions(simpleCalls = true), demoChanges())
        val path = drawn.callSites.getValue("m1").filePath!!
        val applyDiscount = "shop.order.OrderService#applyDiscount(Order,String)"
        val line = orderService[20] // order.setTotal(discountPolicy.apply(order.getTotal(), code));
        fun at(column: Int?) = FlowFromHere.selection(drawn, path, 20, applyDiscount, column)
        assertEquals(DiagramSelection.Message(7), at(line.indexOf("setTotal")))
        assertEquals(DiagramSelection.Message(7), at(line.indexOf("discountPolicy")))
        assertEquals(DiagramSelection.Message(6), at(line.indexOf("apply(") + 2))
        assertEquals(DiagramSelection.Message(5), at(line.indexOf("getTotal")))
        assertEquals(DiagramSelection.Message(5), at(line.indexOf(", code")))
        assertEquals(DiagramSelection.Message(5), at(0))
        assertEquals(DiagramSelection.Message(5), at(null))
        assertEquals(DiagramSelection.Message(3), FlowFromHere.selection(drawn, path, 10, null, orderService[10].indexOf("setTotal") + 3))
        assertEquals(DiagramSelection.Message(1), FlowFromHere.selection(drawn, path, 10, null, orderService[10].indexOf("calculateTotal")))
    }

    // ---- activation bars (phase 4i-2) ----

    private fun addStore() {
        add(
            "shop/Stock.java",
            """
            package shop;
            public class Stock {
                boolean ok;
                int size;
                public void load() { while (ok) { add(); } }
                void add() {}
                public int count() { return 1; }
                public int peek() { return getSize(); }
                public int getSize() { return size; }
            }
            """,
        )
        add(
            "shop/Store.java",
            """
            package shop;
            public class Store {
                Stock stock;
                public void restock() {
                    stock.load();
                    stock.count();
                    stock.peek();
                    audit();
                }
                void audit() { stock.count(); }
            }
            """,
        )
    }

    /**
     * The calls a step makes sit in an activation bar on the class it calls, so a block under a call reads as that call's
     * (3b-2: listServer's loops belong to queryServerHeartbeats but sat at the top level). A call with nothing drawn under
     * it has no bar: count calls nothing, and peek only a getter while simple calls are hidden.
     */
    fun testNestedCallsSitInsideTheirCallersBar() {
        addStore()
        assertEquals(
            """
            sequenceDiagram
              autonumber
              participant p1 as Store
              participant p2 as Stock
              p1->>p2: load
              activate p2
              loop while ok
                p2->>p2: add
              end
              deactivate p2
              p1->>p2: count
              p1->>p2: peek
              p1->>p1: audit
              activate p1
              p1->>p2: count
              deactivate p1
            """.trimIndent(),
            draw("shop.Store.restock").diagram.source,
        )
        assertEquals(
            listOf("p1->>p2: peek", "activate p2", "p2->>p2: getSize", "deactivate p2"),
            draw("shop.Store.restock", FromHereOptions(simpleCalls = true)).diagram.source.lines().map(String::trim).dropWhile { it != "p1->>p2: peek" }.take(4),
        )
        assertEquals("depth 1 draws nothing under a call", false, "activate" in draw("shop.Store.restock", FromHereOptions(depth = 1)).diagram.source)
    }

    /**
     * A class without a full name of its own stands at the top as the rest of the window names it, never by its key (`Rules$@380`): an enum
     * constant's, an anonymous one, one inside a method. Two of one name say where they stand (phase 7p).
     */
    fun testAPartWithoutAClassNameSaysWhatItIs() {
        add("shop/Rule.java", "package shop; public interface Rule { boolean ok(); }")
        add("shop/Size.java", "package shop; public enum Size implements Rule { SMALL { public boolean ok() { return hashCode() > 3; } } }")
        add(
            "shop/Rules.java",
            """
            package shop;
            public class Rules {
                void one() { Size.SMALL.ok(); }
                void all(Rule rule) { rule.ok(); }
                Rule first() { return new Rule() { public boolean ok() { return a(); } }; }
                Rule second() { return new Rule() { public boolean ok() { return a(); } }; }
                Rule third() { class Late implements Rule { public boolean ok() { return a(); } } return new Late(); }
                boolean a() { return hashCode() > 1; }
            }
            """,
        )
        fun parts(name: String) = draw(name).diagram.source.lines().map(String::trim).filter { it.startsWith("participant") }.map { it.substringAfter(" as ") }
        assertEquals(listOf("Rules", "Size.SMALL"), parts("shop.Rules.one"))
        assertEquals(
            listOf("Late", "Rules", "Size.SMALL", "anonymous Rule (Rules, line 5)", "anonymous Rule (Rules, line 6)"),
            parts("shop.Rules.all").sorted(),
        )
    }

    fun testSimpleCallsShowWhenAsked() {
        val drawn = draw("shop.order.OrderService.placeOrder", FromHereOptions(simpleCalls = true), demoChanges())
        assertEquals(
            listOf(
                "p1->>p1: calculateTotal · Modified",
                "p1->>p2: getTotal",
                "p1->>p2: setTotal",
                "p1->>p1: applyDiscount · Added",
                "p1->>p2: getTotal",
                "p1->>p3: apply · Added",
                "p1->>p2: setTotal",
                "p1->>p4: save · outside this project",
            ),
            messages(drawn.diagram.source),
        )
        assertTrue(drawn.diagram.source, "  participant p2 as Order" in drawn.diagram.source.lines())
        assertEquals("8 calls across 4 classes", drawn.size)
    }

    /** A simple call the branch changed is a change to review: it stays, in its colour. */
    fun testAChangedSimpleCallStaysVisible() {
        val changes = demoChanges() + ("shop.order.Order#getTotal()" to ChangeKind.MODIFIED)
        val shown = messages(draw("shop.order.OrderService.placeOrder", changes = changes).diagram.source)
        assertEquals(listOf("p1->>p1: calculateTotal · Modified", "p1->>p2: getTotal · Modified"), shown.take(2))
        assertFalse(shown.toString(), shown.any { "setTotal" in it })
    }

    fun testLibraryCallsCanBeLeftOut() {
        val drawn = draw("shop.order.OrderService.placeOrder", FromHereOptions(libraryCalls = false), demoChanges())
        assertEquals(listOf("p1->>p1: calculateTotal · Modified", "p1->>p1: applyDiscount · Added", "p1->>p2: apply · Added"), messages(drawn.diagram.source))
        assertFalse(drawn.diagram.source, "OrderRepository" in drawn.diagram.source)
        assertEquals("3 calls across 2 classes", drawn.size)
    }

    fun testTheDepthSettingCutsTheWalk() {
        val drawn = draw("shop.order.OrderService.placeOrder", FromHereOptions(depth = 1), demoChanges())
        assertEquals(
            listOf("p1->>p1: calculateTotal · Modified", "p1->>p1: applyDiscount · Added", "p1->>p2: save · outside this project"),
            messages(drawn.diagram.source),
        )
    }

    private fun addInvoice() {
        add("shop/Mailer.java", "package shop; public class Mailer { public void mail() {} public void check() {} }")
        add(
            "shop/Invoice.java",
            """
            package shop;
            public class Invoice {
                private final Mailer mailer;
                public Invoice(Mailer mailer) { this.mailer = mailer; }
                public void send() {
                    prepare();
                    mailer.mail();
                }
                private void prepare() {
                    mailer.check();
                    total();
                }
                long total() { return 1; }
            }
            """,
        )
    }

    /** A private method is in the caller's own class, so its calls still start from the right participant without it. */
    fun testLeavingOutPrivateMethodsKeepsTheCallsTheyMake() {
        addInvoice()
        assertEquals(
            listOf("p1->>p1: prepare", "p1->>p2: check", "p1->>p1: total", "p1->>p2: mail"),
            messages(draw("shop.Invoice.send").diagram.source),
        )
        assertEquals(
            listOf("p1->>p2: check", "p1->>p1: total", "p1->>p2: mail"),
            messages(draw("shop.Invoice.send", FromHereOptions(privateMethods = false)).diagram.source),
        )
        val changed = draw("shop.Invoice.send", FromHereOptions(privateMethods = false), mapOf("shop.Invoice#prepare()" to ChangeKind.MODIFIED))
        assertEquals(listOf("p1->>p1: prepare · Modified", "p1->>p2: check", "p1->>p1: total", "p1->>p2: mail"), messages(changed.diagram.source))
    }

    /** Six classes: the three most-called stay, the rest share one "Others" participant and the message names the class. */
    fun testMoreThanFiveParticipantsMergeTheLeastUsedClasses() {
        listOf("A", "B", "C", "D", "E").forEach { add("shop/$it.java", "package shop; public class $it { public void go() {} }") }
        add(
            "shop/Hub.java",
            """
            package shop;
            public class Hub {
                A a; B b; C c; D d; E e;
                public void run() {
                    a.go(); d.go(); a.go(); b.go(); b.go(); c.go(); c.go(); e.go();
                }
            }
            """,
        )
        val drawn = draw("shop.Hub.run")
        assertEquals(
            """
            sequenceDiagram
              autonumber
              participant p1 as Hub
              participant p2 as A
              participant p3 as Others
              participant p4 as B
              participant p5 as C
              p1->>p2: go
              p1->>p3: D.go
              p1->>p2: go
              p1->>p4: go
              p1->>p4: go
              p1->>p5: go
              p1->>p5: go
              p1->>p3: E.go
            """.trimIndent(),
            drawn.diagram.source,
        )
        assertEquals("8 calls across 6 classes · D and E drawn as Others", drawn.size)
        assertEquals("D.go", drawn.diagram.targets.getValue("p3").display)
        assertEquals("E.go", drawn.diagram.targets.getValue("m8").display)
    }

    /** A block whose calls are all left out isn't drawn; asked for, the calls bring it back. */
    fun testABlockWithNothingLeftInItIsNotDrawn() {
        add("shop/Item.java", "package shop; public class Item { private long price; public long getPrice() { return price; } }")
        add(
            "shop/Cart.java",
            """
            package shop;
            public class Cart {
                public long sum(java.util.List<Item> items) {
                    long total = 0;
                    for (Item item : items) { total += item.getPrice(); }
                    return round(total);
                }
                long round(long total) { return total; }
            }
            """,
        )
        assertEquals(listOf("sequenceDiagram", "  autonumber", "  participant p1 as Cart", "  p1->>p1: round"), draw("shop.Cart.sum").diagram.source.lines())
        assertEquals(
            // The label is broken in two: it is wider than Mermaid keeps on one line across two participants (phase 4i-2)
            listOf("loop for each<br>item in items", "p1->>p2: getPrice", "end", "p1->>p1: round"),
            draw("shop.Cart.sum", FromHereOptions(simpleCalls = true)).diagram.source.lines().drop(4).map(String::trim),
        )
    }

    fun testAMethodThatCallsNothingSaysSo() {
        add("shop/Quiet.java", "package shop; public class Quiet { public void rest() { int x = 1; } }")
        val drawn = draw("shop.Quiet.rest")
        assertEquals("sequenceDiagram\n  autonumber\n  participant p1 as Quiet", drawn.diagram.source)
        assertEquals("No calls", drawn.size)
        assertEquals(listOf("p1 → Quiet.rest"), drawn.diagram.targets.map { (id, m) -> "$id → ${m.display}" })
    }

    fun testARecursiveCallSaysItIsNotExpanded() {
        add("shop/Echo.java", "package shop; public class Echo { public void ping(int n) { if (n > 0) ping(n - 1); } }")
        assertEquals(listOf("p1->>p1: ping · recursive, not expanded"), messages(draw("shop.Echo.ping").diagram.source))
    }

    /** Phase 7k: past the chosen level nothing is drawn, and the line says how many methods that is; not for one with only simple calls. */
    fun testTheChosenLevelSaysWhatIsLeftOutBelowIt() {
        add("shop/Deep.java", "package shop; public class Deep { int n; void a() { b(); b(); c(); d(); e(1); } void b() { e(2); } void c() { d(); } void d() { getN(); } int getN() { return n; } void e(int i) { if (i > 0) e(i - 1); } }")
        assertEquals("5 calls across 1 class · 2 methods call more below level 1", draw("shop.Deep.a", FromHereOptions(depth = 1)).size)
        assertEquals("9 calls across 1 class", draw("shop.Deep.a", FromHereOptions(depth = 2)).size)
        add("shop/One.java", "package shop; public class One { void a() { b(); } void b() { c(); } void c() { int x = 1; } }")
        assertEquals("1 call across 1 class · 1 method calls more below level 1", draw("shop.One.a", FromHereOptions(depth = 1)).size)
    }

    fun testAWalkThatHitTheCallLimitSaysSo() {
        val names = (0 until 8)
        val body = StringBuilder("package shop;\npublic class Fan {\n")
        body.append("    public void top() { ${names.joinToString(" ") { "a$it();" }} }\n")
        names.forEach { body.append("    void a$it() { ${names.joinToString(" ") { j -> "b$j();" }} }\n") }
        names.forEach { body.append("    void b$it() { ${names.joinToString(" ") { j -> "c$j();" }} }\n") }
        names.forEach { body.append("    void c$it() {}\n") }
        body.append("}\n")
        add("shop/Fan.java", body.toString())
        assertEquals("${CallSequenceBuilder.MAX_CALLS} calls across 1 class · stopped at ${CallSequenceBuilder.MAX_CALLS} calls", draw("shop.Fan.top").size)
    }

    /**
     * Conditions are code, drawn in narrow blocks whose labels Mermaid wraps, hyphenating long words. Drawn in Flow Lens,
     * a Mermaid code inside a word (`size()#gt;MAX`, `#quot;a#quot;`) was split by the hyphen and came out as garbage. So
     * block labels use no code inside a word:
     * - `"` stays as it is (only flowchart labels need it coded);
     * - `->`, `>=` and `<=` become → ≥ ≤;
     * - any other `<` or `>` is a code standing as a word of its own;
     * - `;` and `#` become look-alikes that need no code (Greek question mark U+037E, full-width number sign U+FF03).
     * A long label is cut.
     */
    fun testBlockLabelsHaveNoCodesInsideWordsAndAreShortened() {
        add(
            "shop/Gate.java",
            """
            package shop;
            public class Gate {
                public void open(int a, int b, String s, java.util.List<Integer> items) {
                    if (a < b && s.equals("x;#")) { pass(); }
                    if (a > 1000000 && b > 2000000 && s.length() > 3000000 && a + b > 4000000) { pass(); }
                    if (a<b || a>=b || a<=b) { pass(); }
                    while (items.removeIf(x -> x > a)) { pass(); }
                    switch (s) { case "a", "b" -> pass(); default -> {} }
                }
                void pass() {}
            }
            """,
        )
        val blocks = draw("shop.Gate.open").diagram.source.lines().map(String::trim).filter { it.startsWith("opt ") || it.startsWith("loop ") || it.startsWith("alt ") }
        assertEquals(
            listOf(
                // Each block holds only calls to its own class, so its label is broken into lines (phase 4i-2)
                "opt if a #lt; b && s.<br>equals(\"x\u037E\uFF03\")",
                "opt if a #gt;<br>1000000 &&<br>b #gt; 2000000<br>&& s.length()<br>#gt; 30…",
                "opt if a #lt; b ||<br>a≥b || a≤b",
                "loop while items.<br>removeIf(x<br>→ x #gt; a)",
                // The empty default is left out (phase 4i-1), so one branch is left: an opt
                "opt case<br>\"a\", \"b\"",
            ),
            blocks,
        )
    }

    /**
     * Mermaid split a word too wide for its block with a hyphen (3b-1: `items.remov-eIf`). A label is now broken into lines
     * here, only where the block is too narrow: the same condition around a call to the method's own class (a narrow block)
     * and around a call to a class two participants away (a wide one).
     */
    fun testLongBlockLabelsBreakBetweenWordsNeverInsideOne() {
        add("shop/Mid.java", "package shop; public class Mid { public void touch() {} }")
        add("shop/Far.java", "package shop; public class Far { public void go() {} }")
        add(
            "shop/Sweep.java",
            """
            package shop;
            public class Sweep {
                Mid mid;
                Far far;
                public void run(java.util.List<Integer> items, int a) {
                    mid.touch();
                    while (items.removeIf(x -> x > a)) { pass(); }
                    while (items.removeIf(x -> x > a)) { far.go(); }
                }
                void pass() {}
            }
            """,
        )
        assertEquals(
            listOf(
                "p1->>p2: touch",
                "loop while items.<br>removeIf(x<br>→ x #gt; a)",
                "p1->>p1: pass",
                "end",
                "loop while items.removeIf(x → x #gt; a)",
                "p1->>p3: go",
                "end",
            ),
            draw("shop.Sweep.run").diagram.source.lines().drop(5).map(String::trim),
        )
    }

    // ---- phase 4i-1: client chains, calls across the network, empty branches ----

    /** dolphinscheduler's chain is one arrow: the setup steps are left out, and the call across the network is dashed. */
    fun testAClientChainIsOneDashedRpcArrow() {
        RpcShop.add(myFixture)
        val drawn = draw(RpcShop.MONITOR_FETCH)
        assertEquals(
            """
            sequenceDiagram
              autonumber
              participant p1 as Monitor
              participant p2 as MetadataServiceImpl
              p1-->>p2: getServerMetadata · RPC
              activate p2
              p2->>p2: beat
              deactivate p2
            """.trimIndent(),
            drawn.diagram.source,
        )
        assertEquals("2 calls across 2 classes", drawn.size)
        assertEquals(listOf("m1 → MetadataServiceImpl.getServerMetadata", "m2 → MetadataServiceImpl.beat"), drawn.diagram.targets.filterKeys { it.startsWith("m") }.map { (id, m) -> "$id → ${m.display}" })
    }

    /** "Show simple calls" brings the setup steps back, as ordinary arrows; the remote call stays dashed. */
    fun testSetupStepsShowWithSimpleCalls() {
        RpcShop.add(myFixture)
        assertEquals(
            listOf(
                "p1->>p2: withService",
                "p2->>p3: new ProxyBuilder",
                "p1->>p3: withHost",
                "p3->>p4: make",
                "p1-->>p5: getServerMetadata · RPC",
                "p5->>p5: beat",
            ),
            messages(draw(RpcShop.MONITOR_FETCH, FromHereOptions(simpleCalls = true)).diagram.source),
        )
    }

    /** A setup step the branch changed is a change to review: it stays. A changed remote call says both. */
    fun testAChangedSetupStepStaysAndAChangedRemoteCallSaysBoth() {
        RpcShop.add(myFixture)
        val changes = mapOf(RpcShop.WITH_HOST to ChangeKind.MODIFIED, RpcShop.SERVER_METADATA to ChangeKind.ADDED)
        val source = draw(RpcShop.MONITOR_FETCH, changes = changes).diagram.source
        assertEquals(
            listOf("p1->>p2: withHost · Modified", "p2->>p3: make", "p1-->>p4: getServerMetadata · Added · RPC", "p4->>p4: beat"),
            messages(source),
        )
        assertTrue(source, "    p1-->>p4: getServerMetadata · Added · RPC" in source.lines())
    }

    /**
     * A branch with no calls isn't drawn: one branch left is an `opt`, and a bare `else` (or `default`) left alone says
     * what it skips. An `if` chain keeps its other conditions; a `?:`, a switch and catch blocks follow the same rule.
     */
    fun testBranchesWithNoCallsAreLeftOut() {
        add(
            "shop/Waiter.java",
            """
            package shop;
            public class Waiter {
                public Object poll(long deadline, int kind) {
                    Object r = deadline <= 0 ? null : query();
                    if (deadline < 0) { int x = 1; } else { query(); }
                    if (kind == 1) { } else if (kind == 2) { query(); } else { report(); }
                    if (kind == 3) { } else if (kind == 4) { } else { report(); }
                    switch (kind) { case 1 -> {} case 2 -> query(); default -> {} }
                    switch (kind) { case 1 -> {} default -> report(); }
                    try { query(); } catch (IllegalStateException e) { } catch (RuntimeException e) { report(); }
                    return r;
                }
                Object query() { return null; }
                void report() {}
            }
            """,
        )
        assertEquals(
            // Every block holds calls to the method's own class only, so a label Mermaid would wrap is broken into lines
            // here (phase 4i-2)
            listOf(
                "opt unless<br>deadline ≤ 0",
                "p1->>p1: query",
                "end",
                "opt unless<br>deadline #lt; 0",
                "p1->>p1: query",
                "end",
                "alt if kind<br>== 2",
                "p1->>p1: query",
                "else",
                "p1->>p1: report",
                "end",
                "opt unless kind<br>== 3 or<br>kind == 4",
                "p1->>p1: report",
                "end",
                "opt case 2",
                "p1->>p1: query",
                "end",
                "opt unless<br>case 1",
                "p1->>p1: report",
                "end",
                "p1->>p1: query",
                "opt on Runtime<br>Exception",
                "p1->>p1: report",
                "end",
            ),
            draw("shop.Waiter.poll").diagram.source.lines().drop(3).map(String::trim),
        )
    }

    /**
     * A branch the filters empty is left out too: a getter hidden by "Show simple calls" off, and an implementation whose
     * call is a getter. The first branch of "one of these runs" keeps saying so.
     */
    fun testBranchesEmptiedByAFilterAreLeftOut() {
        add("shop/Item.java", "package shop; public class Item { private long price; public long getPrice() { return price; } }")
        add("shop/Priced.java", "package shop; public interface Priced { long getCost(); }")
        add("shop/Cached.java", "package shop; public class Cached implements Priced { private long cost; public long getCost() { return cost; } }")
        add("shop/Live.java", "package shop; public class Live implements Priced { public long getCost() { return compute(); } long compute() { return 1; } }")
        add(
            "shop/Shelf.java",
            """
            package shop;
            public class Shelf {
                Item item;
                Priced priced;
                public long show(boolean a) {
                    if (a) { item.getPrice(); } else { tally(); }
                    return priced.getCost();
                }
                void tally() {}
            }
            """,
        )
        assertEquals(
            listOf("opt unless a", "p1->>p1: tally", "end", "opt one of these<br>runs: Live", "p1->>p2: getCost", "activate p2", "p2->>p2: compute", "deactivate p2", "end"),
            draw("shop.Shelf.show").diagram.source.lines().filterNot { it.trim().startsWith("participant") }.drop(2).map(String::trim),
        )
        assertEquals(
            listOf(
                "alt if a", "p1->>p2: getPrice", "else", "p1->>p1: tally", "end",
                "alt one of these runs: Cached", "p1->>p3: getCost", "else Live", "p1->>p4: getCost", "activate p4", "p4->>p4: compute", "deactivate p4", "end",
            ),
            draw("shop.Shelf.show", FromHereOptions(simpleCalls = true)).diagram.source.lines().filterNot { it.trim().startsWith("participant") }.drop(2).map(String::trim),
        )
    }

    /** The diagram reads the code as it is now: an unsaved edit gives new text. */
    fun testEditingTheMethodGivesNewDiagramText() {
        addInvoice()
        val before = draw("shop.Invoice.send").diagram.source
        val file = method("shop.Invoice.send").containingFile
        val document = PsiDocumentManager.getInstance(project).getDocument(file)!!
        WriteCommandAction.runWriteCommandAction(project) {
            val at = document.text.indexOf("mailer.mail();")
            document.insertString(at, "mailer.check();\n        ")
        }
        PsiDocumentManager.getInstance(project).commitAllDocuments()
        assertTrue("the edit isn't saved", FileDocumentManager.getInstance().isDocumentUnsaved(document))
        val after = draw("shop.Invoice.send").diagram.source
        assertFalse(before == after)
        assertEquals(listOf("p1->>p1: prepare", "p1->>p2: check", "p1->>p1: total", "p1->>p2: check", "p1->>p2: mail"), messages(after))
    }

    // ---- the line above the diagram ----

    private fun reachedFrom(name: String, isTest: Boolean = false) = FlowFromHere.reachedFrom(WayFinder(project).find(method(name)), isTest)

    fun testTheLineAboveSaysWhereTheMethodIsReachedFrom() {
        demoChanges()
        assertEquals("Reached from POST /orders", reachedFrom("shop.order.OrderService.placeOrder"))
        assertEquals("Reached from GET /orders/{id}, GET /orders/{id}/total", reachedFrom("shop.order.OrderService.findById"))
        assertEquals("Entry point: POST /orders", reachedFrom("shop.order.OrderController.create"))
        assertEquals(
            "Not reached from an entry point: may be called dynamically (nothing in the code calls OrderMapper.toDto)",
            reachedFrom("shop.order.OrderMapper.toDto"),
        )
        assertEquals("Test code, run by the test runner", reachedFrom("shop.order.OrderService.placeOrder", isTest = true))
    }

    fun testManyEntryPointsAreCounted() {
        add("shop/Core.java", "package shop; public class Core { public void work() {} }")
        add(
            "shop/Api.java",
            """
            package shop;
            import org.springframework.web.bind.annotation.*;
            @RestController
            public class Api {
                Core core;
                @GetMapping("/a") public void a() { core.work(); }
                @GetMapping("/b") public void b() { core.work(); }
                @GetMapping("/c") public void c() { core.work(); }
                @GetMapping("/d") public void d() { core.work(); }
                @GetMapping("/e") public void e() { core.work(); }
            }
            """,
        )
        assertEquals("Reached from GET /a, GET /b, GET /c and 2 more", reachedFrom("shop.Core.work"))
    }

    fun testTheBranchChangesAreKeyedByMethod() {
        val changes = demoChanges()
        assertEquals(ChangeKind.SIGNATURE_CHANGED, changes["shop.order.OrderService#placeOrder(Order,String)"])
        assertEquals(ChangeKind.ADDED, changes["shop.order.OrderService#applyDiscount(Order,String)"])
        assertFalse("whitespace-only changes aren't coloured", changes.containsValue(ChangeKind.MECHANICAL))
    }

    // ---- the calls drawn, as a flow's steps (phase 5d) ----

    private fun steps(step: FlowStep, indent: String = ""): List<String> =
        listOf(indent + step.method.display + (step.change?.let { " · ${it.label}" } ?: "")) + step.children.flatMap { steps(it, "$indent  ") }

    fun testTheDrawnCallsAreAlsoSteps() {
        val changes = demoChanges()
        assertEquals(
            listOf(
                "OrderService.placeOrder · Signature changed",
                "  OrderService.calculateTotal · Modified",
                "  OrderService.applyDiscount · Added",
                "    DiscountPolicy.apply · Added",
                "  OrderRepository.save",
            ),
            steps(draw("shop.order.OrderService.placeOrder", changes = changes).root),
        )
        assertEquals("the filters apply", 4, steps(draw("shop.order.OrderService.placeOrder", FromHereOptions(libraryCalls = false), changes).root).size)
        assertTrue("nothing compared, nothing changed", steps(draw("shop.order.OrderService.placeOrder").root).none { "·" in it })
    }

    /** A call made twice is one step with what either does under it; a call back up isn't a step again. */
    fun testStepsNameACallOnceUnderEachCaller() {
        add(
            "shop/Twice.java",
            """
            package shop;
            public class Twice {
                void start(boolean b) {
                    if (b) { load(); } else { store(); }
                    load();
                    store();
                }
                void load() { check(); }
                void store() { check(); start(false); }
                void check() {}
            }
            """,
        )
        assertEquals(
            listOf("Twice.start", "  Twice.load", "    Twice.check", "  Twice.store", "    Twice.check"),
            steps(draw("shop.Twice.start").root),
        )
    }

    /** Phase 6b: a method a library calls is an entry point here too, for itself and for what it calls. */
    fun testTheLineAboveNamesTheLibraryThatCallsIt() {
        add(
            "shop/RouteReconciler.java",
            """
            package shop;
            import io.kubernetes.client.extended.controller.reconciler.*;
            public class RouteReconciler implements Reconciler {
                @Override public Result reconcile(Request request) { sync(); return null; }
                private void sync() { }
            }
            """,
        )
        assertEquals("Entry point: Reconciler RouteReconciler.reconcile", reachedFrom("shop.RouteReconciler.reconcile"))
        assertEquals("Reached from Reconciler RouteReconciler.reconcile", reachedFrom("shop.RouteReconciler.sync"))
    }
}
