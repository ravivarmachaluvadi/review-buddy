package io.github.ravivarmachaluvadi.reviewbuddy.diagram

import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallSequenceBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.DemoShop
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Way
import io.github.ravivarmachaluvadi.reviewbuddy.graph.WayFinder
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind

/** Phase 7g: "Flow from here" as a flowchart, and with one way to the method in front of it. */
class FlowFromHereWayTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun add(name: String, code: String) {
        myFixture.addFileToProject("shop/$name.java", "package shop;\nimport org.springframework.web.bind.annotation.*;\n" + code.trimIndent())
    }

    private fun method(name: String): PsiMethod =
        JavaPsiFacade.getInstance(project).findClass(name.substringBeforeLast('.'), GlobalSearchScope.projectScope(project))!!.methods.single { it.name == name.substringAfterLast('.') }

    private fun demoChanges() = FlowFromHere.changesOf(DemoShop.changeMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED))

    private fun draw(name: String, kind: DiagramKind, way: Way? = null, changes: Map<String, ChangeKind> = emptyMap(), options: FromHereOptions = FromHereOptions()) =
        FlowFromHere.diagram(CallSequenceBuilder(project, options.depth).build(method(name)), options, changes, kind = kind, way = way)

    private fun ways(name: String) = WayFinder(project).find(method(name)).ways

    /** The calls of a drawing in order, as "caller class → called method", read from its own text and its targets. */
    private fun calls(drawn: FromHere): List<String> {
        val targets = drawn.diagram.targets
        fun cls(key: String) = key.substringBefore('#').substringAfterLast('.')
        return if (drawn.diagram.kind == DiagramKind.SEQUENCE) {
            val names = Regex("participant (p\\d+) as (\\S+)").findAll(drawn.diagram.source).associate { it.groupValues[1] to it.groupValues[2] } + ("c" to "Client")
            Regex("(?m)^ *(\\w+)-?->>\\w+:").findAll(drawn.diagram.source).mapIndexed { i, m -> names.getValue(m.groupValues[1]) + " → " + targets.getValue("m${i + 1}").display }.toList()
        } else {
            Regex("(?m)^  (\\w+) -(?:\\.-|-)> ?(?:\\|.*\\| ?)?(\\w+)$").findAll(drawn.diagram.source)
                .map { m -> (if (m.groupValues[1] == "ep") "Client" else cls(targets.getValue(m.groupValues[1]).key)) + " → " + targets.getValue(m.groupValues[2]).display }.toList()
        }
    }

    private fun bothSame(name: String, way: Way? = null, options: FromHereOptions = FromHereOptions()): List<String> {
        val flowchart = calls(draw(name, DiagramKind.FLOWCHART, way, options = options))
        assertEquals(calls(draw(name, DiagramKind.SEQUENCE, way, options = options)), flowchart)
        return flowchart
    }

    fun testTheFlowchartHasABoxForEachMethodAndAnArrowForEachCall() {
        val drawn = draw("shop.order.OrderService.placeOrder", DiagramKind.FLOWCHART, changes = demoChanges())
        assertEquals(DiagramKind.FLOWCHART, drawn.diagram.kind)
        assertEquals(
            """
            flowchart TD
              n1["OrderService.placeOrder<br>Signature changed"]
              n2["OrderService.calculateTotal<br>Modified"]
              n3["OrderService.applyDiscount<br>Added"]
              n4["DiscountPolicy.apply<br>Added"]
              n5["OrderRepository.save<br>outside this project"]
              n1 --> n2
              n1 -->|"if discountCode != null"| n3
              n3 --> n4
              n1 --> n5
              classDef added fill:#DCF3E2,stroke:#2E9E4F,color:#12361E
              classDef modified fill:#FFEFD1,stroke:#C98500,color:#3D2A00
              classDef signature fill:#FCE1DE,stroke:#CF4338,color:#3F0F0B
              classDef outside fill:#ECEFF3,stroke:#8A93A0,color:#454D59,stroke-dasharray:4 3
              class n3,n4 added
              class n2 modified
              class n1 signature
              class n5 outside
            """.trimIndent(),
            drawn.diagram.source,
        )
        assertEquals("4 calls across 3 classes", drawn.size)
        assertEquals("OrderService.placeOrder", drawn.diagram.title)
    }

    /** Phase 7d: every call has its own arrow here, and each says when it runs; so do the calls of the way in front. */
    fun testTheArrowsSayWhenTheirCallsRun() {
        add("Store", "public class Store { public void put() {} }")
        add("Service", "public class Service { Store store; public void save(int n) { if (n > 1) store.put(); else store.put(); store.put(); } }")
        add("Api", "@RestController public class Api { Service service; @PostMapping(\"/a\") public void a(int n) { while (n > 5) service.save(n); } }")
        val way = ways("shop.Service.save").single()
        val drawn = draw("shop.Service.save", DiagramKind.FLOWCHART, way)
        assertEquals(
            listOf("ep --> n1", "n1 -->|\"while n #gt; 5\"| n2", "n2 -->|\"if n #gt; 1\"| n3", "n2 -->|\"unless n #gt; 1\"| n3", "n2 --> n3"),
            drawn.diagram.source.lines().map(String::trim).filter { "->" in it },
        )
        assertEquals(mapOf("L_n1_n2_0" to "while n > 5", "L_n2_n3_0" to "if n > 1", "L_n2_n3_2" to "unless n > 1"), drawn.diagram.tips)
        val off = FlowFromHere.diagram(CallSequenceBuilder(project, 3).build(method("shop.Service.save")), kind = DiagramKind.FLOWCHART, way = way, conditions = false)
        assertFalse(off.diagram.source, "|" in off.diagram.source)
        assertEquals(emptyMap<String, String>(), off.diagram.tips)
        assertEquals("the sequence diagram has its blocks, and no hover texts", emptyMap<String, String>(), draw("shop.Service.save", DiagramKind.SEQUENCE).diagram.tips)
    }

    fun testAWayIsDrawnInFrontOfTheMethodInTheSequenceDiagram() {
        demoChanges()
        val drawn = draw("shop.order.OrderService.applyDiscount", DiagramKind.SEQUENCE, ways("shop.order.OrderService.applyDiscount").single())
        assertEquals(
            """
            sequenceDiagram
              autonumber
              actor c as Client
              participant p1 as OrderController
              participant p2 as OrderService
              participant p3 as DiscountPolicy
              c->>p1: POST /orders → create
              p1->>p2: placeOrder
              activate p2
              p2->>p2: applyDiscount · picked method
              activate p2
              p2->>p3: apply
              deactivate p2
              deactivate p2
            """.trimIndent(),
            drawn.diagram.source,
        )
        assertEquals("the method's own size, as without the way", "1 call across 2 classes", drawn.size)
        assertEquals("OrderController.create", drawn.diagram.targets.getValue("c").display)
        assertEquals("OrderService.applyDiscount", drawn.diagram.targets.getValue("m3").display)
        assertEquals("what other plugins get is unchanged", "OrderService.applyDiscount", drawn.root.method.display)
        // A walk step opens the line of the call: placeOrder's call of applyDiscount
        val place = FlowFromHere.place(drawn, DiagramHit(DiagramAction.WALK, message = 3, from = "p2", to = "p2")) as FromHerePlace.Line
        assertEquals(12, place.line)
    }

    fun testAWayInTheFlowchartStartsAtTheEntryPointAndThePickedMethodIsMarked() {
        demoChanges()
        val drawn = draw("shop.order.OrderService.applyDiscount", DiagramKind.FLOWCHART, ways("shop.order.OrderService.applyDiscount").single())
        val lines = drawn.diagram.source.lines().map(String::trim)
        assertEquals(
            listOf(
                "flowchart TD",
                "ep([\"POST /orders\"])",
                "n1[\"OrderController.create\"]",
                "n2[\"OrderService.placeOrder\"]",
                "n3[\"OrderService.applyDiscount<br>picked method\"]",
                "n4[\"DiscountPolicy.apply\"]",
                "ep --> n1",
                "n1 --> n2",
                "n2 -->|\"if discountCode != null\"| n3",
                "n3 --> n4",
            ),
            lines.take(10),
        )
        assertEquals("style n3 stroke-width:4px", lines.last())
    }

    fun testAWayWithoutAnEntryPointHasNoClient() {
        add("Service", "public class Service { public void save() {} }")
        add("Warmer", "public class Warmer { Service service; void run() { service.save(); } }")
        val way = ways("shop.Service.save").single()
        val sequence = draw("shop.Service.save", DiagramKind.SEQUENCE, way).diagram.source
        assertFalse(sequence, "Client" in sequence)
        assertTrue(sequence, "p1->>p2: save · picked method" in sequence)
        val flowchart = draw("shop.Service.save", DiagramKind.FLOWCHART, way).diagram.source
        assertFalse(flowchart, "ep" in flowchart.lines()[1])
        assertEquals(listOf("Warmer → Service.save"), bothSame("shop.Service.save", way))
    }

    fun testAnEntryPointPickedHasOnlyTheRequestInFront() {
        demoChanges()
        val way = ways("shop.order.OrderController.create").single()
        val drawn = draw("shop.order.OrderController.create", DiagramKind.SEQUENCE, way)
        assertTrue(drawn.diagram.source, "c->>p1: POST /orders → create · picked method" in drawn.diagram.source)
        assertEquals("Client → OrderController.create", bothSame("shop.order.OrderController.create", way).first())
    }

    /** The done-means test, on calls made twice, in a loop, under a condition, recursive ones and several implementations. */
    fun testBothKindsShowTheSameCallsInTheSameOrder() {
        add("Store", "public interface Store { void put(int i); }")
        add("Disk", "public class Disk implements Store { public void put(int i) { flush(); } private void flush() {} }")
        add("Memory", "public class Memory implements Store { public void put(int i) {} }")
        add(
            "Api",
            """
            @RestController public class Api {
                Store store;
                @GetMapping("/a") public void a() { work(1); }
                void work(int n) {
                    check(n);
                    for (int i = 0; i < n; i++) { store.put(i); }
                    if (n > 3) { check(n); } else { work(n - 1); }
                    check(helper(n));
                }
                void check(int n) { helper(n); }
                private int helper(int n) { return deep(n); }
                int deep(int n) { return n + 1; }
            }
            """,
        )
        val way = ways("shop.Api.work").first()
        val calls = bothSame("shop.Api.work", way)
        assertEquals(listOf("Client → Api.a", "Api → Api.work", "Api → Api.check", "Api → Api.helper"), calls.take(4))
        assertEquals("every time it is called", 3, calls.count { it == "Api → Api.check" })
        assertTrue("the call back to itself", calls.drop(2).contains("Api → Api.work"))
        assertTrue(calls.containsAll(listOf("Api → Disk.put", "Disk → Disk.flush", "Api → Memory.put")))
        bothSame("shop.Api.work")
        assertFalse(bothSame("shop.Api.work", way, FromHereOptions(privateMethods = false)).any { "helper" in it })
        assertEquals(2, bothSame("shop.Api.work", way, FromHereOptions(depth = 1)).indexOf("Api → Api.check"))
    }

    /** Flow Lens names an arrow as Mermaid does: `L_n1_n2_0`, and a second one between the same boxes `L_n1_n2_2`. */
    fun testAnArrowOpensTheMethodOrTheLineOfItsOwnCall() {
        add("Api", "public class Api {\n  void run() {\n    check();\n    check();\n    check();\n  }\n  void check() {}\n}")
        val drawn = draw("shop.Api.run", DiagramKind.FLOWCHART)
        fun line(id: String) = (FlowFromHere.place(drawn, DiagramHit(DiagramAction.WALK, edge = id, from = "n1", to = "n2")) as FromHerePlace.Line).line
        assertEquals(listOf(4, 5, 6), listOf(line("L_n1_n2_0"), line("L_n1_n2_2"), line("L_n1_n2_3")))
        val open = FlowFromHere.place(drawn, DiagramHit(DiagramAction.OPEN, edge = "L_n1_n2_0", from = "n1", to = "n2")) as FromHerePlace.Method
        assertEquals("Api.check", open.method.display)
        assertEquals("Api.run", (FlowFromHere.place(drawn, DiagramHit(DiagramAction.WALK, node = "n1")) as FromHerePlace.Method).method.display)
    }

    fun testTheCaretLightsTheBoxOfTheCallOnItsLineElseItsOwnMethod() {
        demoChanges()
        val drawn = draw("shop.order.OrderService.placeOrder", DiagramKind.FLOWCHART)
        val path = drawn.diagram.targets.getValue("n1").filePath
        assertEquals(DiagramSelection.Box("n3"), FlowFromHere.selection(drawn, path, 12, "shop.order.OrderService#placeOrder(Order,String)"))
        assertEquals(DiagramSelection.Box("n1"), FlowFromHere.selection(drawn, path, 9, "shop.order.OrderService#placeOrder(Order,String)"))
        assertNull(FlowFromHere.selection(drawn, path, 9, "shop.order.OrderService#findById(Long)"))
    }

    /** The first class and the picked method's are never merged into "Others"; two more classes fit than without a way. */
    fun testAWayThroughManyClassesKeepsItsEndsByName() {
        val names = (1..9).map { "C$it" }
        names.forEachIndexed { i, name -> add(name, "public class $name { ${if (i < 8) "C${i + 2} next; " else ""}void go() { ${if (i < 8) "next.go();" else ""} } }") }
        val source = draw("shop.C8.go", DiagramKind.SEQUENCE, ways("shop.C8.go").single()).diagram.source
        val participants = Regex("participant \\S+ as (\\S+)").findAll(source).map { it.groupValues[1] }.toList()
        assertEquals(FlowFromHere.MAX_WITH_WAY, participants.size)
        assertTrue("$participants", participants.containsAll(listOf("C1", "C8", "Others")))
        assertEquals("all calls are there", 8, Regex("->>").findAll(source).count())
    }

    /** Mermaid refuses a flowchart of more than 500 arrows. */
    fun testAFlowchartOfTooManyCallsIsCutAndSaysSo() {
        add("Api", "@RestController public class Api { @GetMapping(\"/a\") public void a() { big(); } void big() { ${"x(); ".repeat(495)} } void x() {} }")
        val drawn = draw("shop.Api.big", DiagramKind.FLOWCHART, ways("shop.Api.big").single())
        assertEquals(FlowFromHere.MAX_ARROWS, Regex(" --> ").findAll(drawn.diagram.source).count())
        assertTrue(drawn.size, drawn.size.endsWith("the flowchart stops at ${FlowFromHere.MAX_ARROWS} arrows"))
    }

    /** The kinds of entry point of phase 7h are ways too, and stand in front in both kinds of picture. */
    fun testEachNewKindOfEntryPointIsAWay() {
        add("Store", "public class Store { public void put() { } }")
        add("Kinds", """
            import io.awspring.cloud.sqs.annotation.SqsListener;
            import io.grpc.stub.StreamObserver;
            import jakarta.annotation.PostConstruct;
            import org.quartz.*;
            import org.springframework.batch.core.StepContribution;
            import org.springframework.batch.core.scope.context.ChunkContext;
            import org.springframework.batch.core.step.tasklet.Tasklet;
            import org.springframework.batch.repeat.RepeatStatus;
            import org.springframework.cloud.stream.annotation.StreamListener;
            import org.springframework.graphql.data.method.annotation.QueryMapping;
            import org.springframework.messaging.handler.annotation.MessageMapping;
            import org.springframework.pulsar.annotation.PulsarListener;
            public class Kinds {
                Store store;
                @QueryMapping public String books() { store.put(); return ""; }
                @MessageMapping("/chat/{room}") public void chat(String text) { store.put(); }
                @SqsListener("orders") public void sqs(String m) { store.put(); }
                @PulsarListener(topics = "orders") public void pulsar(String m) { store.put(); }
                @StreamListener("orders-in") public void stream(String m) { store.put(); }
                @PostConstruct public void warm() { store.put(); }
                static class Nightly implements Job { Store store; public void execute(JobExecutionContext c) { store.put(); } }
                static class Close implements Tasklet { Store store; public RepeatStatus execute(StepContribution c, ChunkContext x) { store.put(); return null; } }
                static class Events extends EventServiceGrpc.EventServiceImplBase { Store store; @Override public void send(String r, StreamObserver<String> out) { store.put(); } }
            }
        """)
        val labels = listOf(
            "GraphQL query books", "Message /chat/{room}", "SQS orders", "Pulsar orders", "Stream orders-in", "At start-up Kinds.warm", "Quartz job Nightly", "Batch tasklet Close", "gRPC EventService.send",
        )
        val ways = ways("shop.Store.put")
        assertEquals(labels.sorted(), ways.map { it.entryPoint?.label.orEmpty() }.sorted())
        for (way in ways) {
            assertEquals(listOf("Client → ${way.methods.first().display}", "${way.methods.first().display.substringBefore('.')} → Store.put"), bothSame("shop.Store.put", way))
            val label = way.entryPoint!!.label
            val source = draw("shop.Store.put", DiagramKind.FLOWCHART, way).diagram.source
            assertTrue(source, "  ep([\"$label\"])" in source.lines())
        }
    }
}
