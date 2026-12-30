package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramKind
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.FlowFromHere
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.MermaidGenerator
import io.github.ravivarmachaluvadi.reviewbuddy.ui.EntryPointsTree
import io.github.ravivarmachaluvadi.reviewbuddy.ui.FlowsTree

/**
 * Phase 7c: a message's way from its sender to its listener, wherever flows are shown.
 *
 * POST /orders → Service.place → Kafka orders → Payments.on → Kafka paid → Receipts.on → RabbitMQ stock → Stock.reserve;
 * Receipts.on sends to Kafka orders again (a circle) and to an audit topic nobody listens to.
 */
class MessageFlowsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private val kafka = "import org.springframework.kafka.annotation.*;\nimport org.springframework.kafka.core.*;"

    private val api = "package shop;\nimport org.springframework.web.bind.annotation.*;\n@RestController public class Api { Service service; @PostMapping(\"/orders\") public void create(int n) { service.place(n); } }"
    private val service = "package shop;\n$kafka\npublic class Service {\n  KafkaTemplate<String, String> kafka;\n  public void place(int n) { check(); if (n > 1) kafka.send(\"orders\", \"x\"); done(); }\n  void check() { int a = 1; }\n  void done() { int a = 1; }\n}"
    private val payments = "package shop;\n$kafka\npublic class Payments {\n  KafkaTemplate<String, String> kafka;\n  @KafkaListener(topics = \"orders\") public void on(String m) { kafka.send(\"paid\", m); }\n}"
    private val receipts = "package shop;\n$kafka\npublic class Receipts {\n  KafkaTemplate<String, String> kafka;\n  org.springframework.amqp.rabbit.core.RabbitTemplate rabbit;\n  @KafkaListener(topics = \"paid\") public void on(String m) {\n    if (m.isEmpty()) kafka.send(\"orders\", m);\n    rabbit.convertAndSend(\"stock\", m); kafka.send(\"audit\", m);\n  }\n}"
    private val stock = "package shop;\npublic class Stock {\n  int left;\n  @org.springframework.amqp.rabbit.annotation.RabbitListener(queues = \"stock\") public void reserve(String m) { left--; }\n}"
    private val all = mapOf("shop/Api.java" to api, "shop/Service.java" to service, "shop/Payments.java" to payments, "shop/Receipts.java" to receipts, "shop/Stock.java" to stock)

    /** The project with [names] changed by the branch: their bodies had one more line before. */
    private fun flows(vararg names: String): FlowMap {
        val changed = names.map { name ->
            val text = all.getValue("shop/$name.java")
            val at = text.indexOf("{", text.indexOf(if (name == "Service") "place(" else if (name == "Stock") "reserve(" else "on(String")) + 1
            DemoShop.Changed("shop/$name.java", text.substring(0, at) + " int before = 0;" + text.substring(at), text)
        }
        return DemoShop.flowMap(myFixture, changed, all - changed.map { it.path }.toSet())
    }

    private fun add() = all.forEach { (path, text) -> myFixture.addFileToProject(path, text) }

    private fun method(name: String): PsiMethod =
        JavaPsiFacade.getInstance(project).findClass("shop." + name.substringBefore('.'), GlobalSearchScope.projectScope(project))!!.methods.single { it.name == name.substringAfter('.') }

    fun testDownFromTheSender() {
        assertEquals(
            """
            POST /orders · 1 changed
              Api.create
                [ ] 1. Service.place(int) · Modified
                  Service.check
                  Payments.on · by message, Kafka orders
                    Receipts.on · by message, Kafka paid
                  Service.done
            """.trimIndent(),
            FlowsTree.lines(FlowsTree.build(flows("Service"))).joinToString("\n"),
        )
    }

    /** The listener keeps the flow of its own: other applications may send to it too. */
    fun testUpFromTheListener() {
        val map = flows("Stock")
        assertEquals(
            """
            Kafka orders · 1 changed
              Payments.on
                Receipts.on · by message, Kafka paid
                  [ ] 1. Stock.reserve(String) · Modified · by message, RabbitMQ stock
            Kafka paid · 1 changed
              Receipts.on
                [ ] 1. Stock.reserve(String) · Modified · by message, RabbitMQ stock
            POST /orders · 1 changed
              Api.create
                Service.place
                  Payments.on · by message, Kafka orders
                    Receipts.on · by message, Kafka paid
                      [ ] 1. Stock.reserve(String) · Modified · by message, RabbitMQ stock
            RabbitMQ stock · 1 changed
              [ ] 1. Stock.reserve(String) · Modified
            """.trimIndent(),
            FlowsTree.lines(FlowsTree.build(map)).joinToString("\n"),
        )
        val place = map.flows.single { it.entryPoint.label == "POST /orders" }.root.children.single()
        assertEquals(listOf(listOf(Condition("if n > 1"))), place.children.single().under)
    }

    /** Phase 7l: a listener at the limit has an entry of its own, and nothing said that its senders weren't followed. */
    fun testSendersPastTheLimitAreSaid() {
        add()
        fun walk(depth: Int) = CallGraphBuilder(project, GraphLimits(callerDepth = depth)).callersUp(method("Stock.reserve"))
        val short = walk(1)
        assertEquals(listOf("RabbitMQ stock", "Kafka paid"), short.entryPaths.map { it.entryPoint.label })
        assertTrue("Payments.on sends to Kafka paid", short.cutAtDepth)
        val whole = walk(8)
        assertEquals(4, whole.entryPaths.size)
        assertFalse("every sender was followed, and the circle has no other", whole.cutAtDepth)
    }

    /** Payments → Receipts → Payments: each once on a way. What Receipts sends to nobody is said. */
    fun testCirclesEndAndASendToNobodyIsSaid() {
        assertEquals(
            """
            Kafka orders · 1 changed
              Payments.on
                [ ] 1. Receipts.on(String) · Modified · by message, Kafka paid
                  sends to Kafka audit · no listener of that name found in this project
                  Stock.reserve · by message, RabbitMQ stock
            """.trimIndent(),
            FlowsTree.lines(FlowsTree.build(flows("Receipts"))).joinToString("\n").substringBefore("\nKafka paid"),
        )
    }

    fun testTheFlowchart() {
        val flow = flows("Receipts").flows.first { it.entryPoint.label == "Kafka paid" }
        val drawn = MermaidGenerator.flowchart(flow)
        assertEquals(
            """
            flowchart TD
              ep(["Kafka paid"])
              n1["Receipts.on<br>Modified<br>sends to Kafka audit:<br>no listener of that name found in this project"]
              n2["Payments.on"]
              n3["Stock.reserve"]
              ep --> n1
              n1 -.->|"if m.isEmpty() · by<br>message, Kafka orders"| n2
              n1 -.->|"by message,<br>RabbitMQ stock"| n3
            """.trimIndent(),
            drawn.source.substringBefore("\n  classDef"),
        )
        assertEquals(mapOf("L_n1_n2_0" to "if m.isEmpty()\nby message, Kafka orders", "L_n1_n3_0" to "by message, RabbitMQ stock"), drawn.tips)
    }

    fun testTheSequenceDiagram() {
        val drawn = MermaidGenerator.sequence(flows("Receipts").flows.first { it.entryPoint.label == "Kafka paid" }).single()
        assertEquals(
            """
            sequenceDiagram
              autonumber
              actor c as Client
              participant p1 as Receipts
              participant p2 as Payments
              participant p3 as Stock
              rect rgba(201, 133, 0, 0.18)
                c->>p1: Kafka paid → on · Modified
              end
              Note right of p1: sends to Kafka audit: no listener of that name found in this project
              p1-->>p2: on · by message, Kafka orders
              p1-->>p3: reserve · by message, RabbitMQ stock
            """.trimIndent(),
            drawn.source,
        )
    }

    private fun fromHere(kind: DiagramKind) =
        FlowFromHere.diagram(CallSequenceBuilder(project).build(method("Service.place")), kind = kind, conditions = true)

    fun testFlowFromHere() {
        add()
        assertEquals(
            """
              p1->>p1: check
              opt if n #gt; 1
                p1-->>p2: on · by message, Kafka orders
                activate p2
                p2-->>p3: on · by message, Kafka paid
                activate p3
                opt if m.isEmpty()
                  p3-->>p2: on · recursive, not expanded · by message, Kafka orders
                end
                p3-->>p4: reserve · by message, RabbitMQ stock
                Note right of p3: sends to Kafka audit: no listener of that name found in this project
                deactivate p3
                deactivate p2
              end
              p1->>p1: done
            """.trimIndent().prependIndent("  "),
            fromHere(DiagramKind.SEQUENCE).diagram.source.substringAfter("participant p4 as Stock\n"),
        )
        val chart = fromHere(DiagramKind.FLOWCHART)
        assertEquals(
            """
              n1["Service.place"]
              n2["Service.check"]
              n3["Payments.on"]
              n4["Receipts.on<br>sends to Kafka audit:<br>no listener of that name found in this project"]
              n5["Stock.reserve"]
              n6["Service.done"]
              n1 --> n2
              n1 -.->|"if n #gt; 1 · by message,<br>Kafka orders"| n3
              n3 -.->|"by message, Kafka paid"| n4
              n4 -.->|"if m.isEmpty() · by<br>message, Kafka orders"| n3
              n4 -.->|"by message,<br>RabbitMQ stock"| n5
              n1 --> n6
            """.trimIndent().prependIndent("  "),
            chart.diagram.source.substringAfter("flowchart TD\n").substringBefore("\n  classDef"),
        )
        // A walk step opens the line that sends
        assertEquals(5, chart.callSites.getValue("L_n1_n3_0").line)
        val steps = chart.root.children.single { it.method.display == "Payments.on" }
        assertEquals("Kafka orders", steps.byMessage?.text)
        assertEquals(listOf("audit"), steps.children.single().sends.map { it.message.text.substringAfter(' ') })
    }

    fun testWaysToAListener() {
        add()
        val ways = WayFinder(project).find(method("Stock.reserve"))
        assertEquals(
            listOf(
                "RabbitMQ stock > reserve",
                "Kafka paid > Receipts.on > by message: reserve",
                "Kafka orders > Payments.on > by message: Receipts.on > by message: reserve",
                "POST /orders > Api.create > Service.place > by message: Payments.on > by message: Receipts.on > by message: reserve",
            ),
            ways.rows(),
        )
        assertEquals("Entry point: RabbitMQ stock · sent to by Receipts.on", FlowFromHere.reachedFrom(ways))
        assertEquals(listOf(Condition("if n > 1")), ways.ways.last().calls[1].under)
        val picture = FlowFromHere.diagram(CallSequenceBuilder(project).build(method("Stock.reserve")), way = ways.ways[1])
        assertTrue(picture.diagram.source, "p1-->>p2: reserve · picked method · by message, RabbitMQ stock" in picture.diagram.source)
    }

    /** What to test, and a test's own flow, follow calls only. */
    fun testTestsFollowCallsOnly() {
        add()
        myFixture.addFileToProject("src/test/java/shop/ServiceTest.java", "package shop;\npublic class ServiceTest { public void places() { new Service().place(2); } }")
        assertEquals(listOf("Service.check", "Service.done"), CallSequenceBuilder(project).build(method("ServiceTest.places")).events.map { it as SeqCall }.first { it.method.display == "Service.place" }.inner.map { (it as SeqCall).method.display })
    }

    fun testAListenersRowSaysWhoSendsToIt() {
        add()
        val list = ProjectEntryPoints(project).find()
        assertEquals(
            """
            HTTP endpoints · 1
              POST /orders · Api.create
            Kafka listeners · 2
              Kafka orders · Payments.on · sent to by Receipts.on, Service.place
              Kafka paid · Receipts.on · sent to by Payments.on
            RabbitMQ listeners · 1
              RabbitMQ stock · Stock.reserve · sent to by Receipts.on
            """.trimIndent(),
            EntryPointsTree.lines(EntryPointsTree.build(list)).joinToString("\n"),
        )
        assertEquals(listOf("Kafka orders"), EntryPointsTree.build(list, filter = "Service.place").single().children.map { it.label })
    }
}
