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
 * Phase 8a: an event's way from the code that publishes it to who hears it, wherever flows are shown.
 *
 * POST /orders → Service.place → event Placed → Mails.on (after the commit) and, only for an Online one, Net.on → event Told, which leaves
 * the application. Service.close publishes two events that Books.on hears both, one of them by a method reference.
 */
class EventFlowsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private val spring = "import org.springframework.context.*;\nimport org.springframework.context.event.*;\nimport org.springframework.transaction.event.*;"

    private val all = mapOf(
        "Api" to "import org.springframework.web.bind.annotation.*;\n@RestController public class Api { Service service; @PostMapping(\"/orders\") public void create(Placed placed) { service.place(placed); } }",
        "Placed" to "public class Placed { }",
        "Online" to "public class Online extends Placed { }",
        "Told" to "@org.springframework.modulith.events.Externalized(\"told\") public class Told { }",
        "Closed" to "public class Closed implements Booked { }",
        "Moved" to "public class Moved implements Booked { }",
        "Booked" to "public interface Booked { }",
        "Service" to """
            $spring
            public class Service {
              ApplicationEventPublisher events;
              public void place(Placed placed) { check(); if (placed != null) events.publishEvent(placed); done(); }
              void check() { int a = 1; }
              void done() { int b = 1; }
              java.util.List<Moved> moved;
              @org.springframework.scheduling.annotation.Scheduled(cron = "0 0 1 * * *") public void close() { events.publishEvent(new Closed()); moved.forEach(events::publishEvent); }
            }
        """.trimIndent(),
        "Mails" to "$spring\npublic class Mails { int sent; @TransactionalEventListener public void on(Placed placed) { sent++; } }",
        "Net" to "$spring\npublic class Net { ApplicationContext context; @EventListener public void on(Online online) { context.publishEvent(new Told()); } }",
        "Books" to "$spring\npublic class Books { int lines; @EventListener public void on(Booked booked) { lines++; } }",
    ).entries.associate { (name, text) -> "shop/$name.java" to "package shop;\n$text" }

    /** The project with [name]'s method changed by the branch: it had one more line before. */
    private fun flows(name: String, method: String): FlowMap {
        val path = "shop/$name.java"
        val text = all.getValue(path)
        val at = text.indexOf("{", text.indexOf("$method(")) + 1
        return DemoShop.flowMap(myFixture, listOf(DemoShop.Changed(path, text.substring(0, at) + " int before = 0;" + text.substring(at), text)), all - path)
    }

    private fun add() = all.forEach { (path, text) -> myFixture.addFileToProject(path, text) }

    private fun method(name: String): PsiMethod =
        JavaPsiFacade.getInstance(project).findClass("shop." + name.substringBefore('.'), GlobalSearchScope.projectScope(project))!!.methods.single { it.name == name.substringAfter('.') }

    fun testDownFromWhoPublishes() {
        assertEquals(
            """
            POST /orders · 1 changed
              Api.create
                [ ] 1. Service.place(Placed) · Modified
                  Service.check
                  Mails.on · by event, Placed, after the commit · heard only in a transaction, and none is seen
                  Net.on · by event, Placed
                    publishes event Told · goes out of the application to told (@Externalized)
                  Service.done
            """.trimIndent(),
            FlowsTree.lines(FlowsTree.build(flows("Service", "place"))).joinToString("\n"),
        )
    }

    /** A listener keeps a flow of its own: an event can come from a library too. */
    fun testUpFromWhoHearsIt() {
        val map = flows("Net", "on")
        assertEquals(
            """
            Event Online · 1 changed
              [ ] 1. Net.on(Online) · Modified
                publishes event Told · goes out of the application to told (@Externalized)
            POST /orders · 1 changed
              Api.create
                Service.place
                  [ ] 1. Net.on(Online) · Modified · by event, Placed
                    publishes event Told · goes out of the application to told (@Externalized)
            """.trimIndent(),
            FlowsTree.lines(FlowsTree.build(map)).joinToString("\n"),
        )
        val place = map.flows.single { it.entryPoint.label == "POST /orders" }.root.children.single()
        assertEquals(listOf("if placed != null", "if the event is Online"), place.children.single().under.single().map { it.label })
    }

    fun testTheFlowchart() {
        assertEquals(
            """
            flowchart TD
              ep(["POST /orders"])
              n1["Api.create"]
              n2["Service.place"]
              n3["Net.on<br>Modified<br>publishes event Told:<br>goes out of the application to told (@Externalized)"]
              ep --> n1
              n1 --> n2
              n2 -.->|"if placed != null › if<br>the event is Online<br>· by event, Placed"| n3
            """.trimIndent(),
            MermaidGenerator.flowchart(flows("Net", "on").flows.first { it.entryPoint.label == "POST /orders" }).source.substringBefore("\n  classDef"),
        )
    }

    /** What hears only some of the events stands in a block that says which. */
    fun testFlowFromHere() {
        add()
        fun drawn(kind: DiagramKind) = FlowFromHere.diagram(CallSequenceBuilder(project).build(method("Service.place")), kind = kind, conditions = true).diagram.source
        assertEquals(
            """
            p1->>p1: check
            opt if placed != null
              p1-->>p2: on · by event, Placed, after the commit
              opt if the event is Online
                p1-->>p3: on · by event, Placed
                activate p3
                Note right of p3: publishes event Told: goes out of the application to told (@Externalized)
                deactivate p3
              end
            end
            p1->>p1: done
            """.trimIndent(),
            drawn(DiagramKind.SEQUENCE).substringAfter("participant p3 as Net\n").trimIndent(),
        )
        assertEquals(
            """
            n1["Service.place"]
            n2["Service.check"]
            n3["Mails.on"]
            n4["Net.on<br>publishes event Told:<br>goes out of the application to told (@Externalized)"]
            n5["Service.done"]
            n1 --> n2
            n1 -.->|"if placed != null ·<br>by event, Placed,<br>after the commit"| n3
            n1 -.->|"if placed != null › if<br>the event is Online<br>· by event, Placed"| n4
            n1 --> n5
            """.trimIndent(),
            drawn(DiagramKind.FLOWCHART).substringAfter("flowchart TD\n").substringBefore("\n  classDef").trimIndent(),
        )
    }

    /** Two events between the same two methods are one step that names both; the second one is published by a method reference. */
    fun testTwoEventsToOneListener() {
        val step = flows("Service", "close").flows.single().root.children.single { it.method.display == "Books.on" }
        assertEquals("by event, Closed and Moved", step.byMessage?.by())
        val up = CallGraphBuilder(project).also { it.callersUp(method("Books.on")) }
        assertEquals("by event, Closed and Moved", up.byMessage["shop.Service#close()" to "shop.Books#on(Booked)"]?.by())
        val steps = CallSequenceBuilder(project).build(method("Service.close")).events.filterIsInstance<SeqCall>()
        assertEquals(listOf("Books.on: by event, Closed", "Books.on: by event, Moved"), steps.filter { it.message != null }.map { "${it.method.display}: ${it.message?.by()}" })
    }

    /** Two that hear the same events both run: they aren't "one of these". */
    fun testTwoListenersWithTheSameCondition() {
        add()
        myFixture.addFileToProject("shop/Phone.java", "package shop;\n$spring\npublic class Phone { int calls; @EventListener public void on(Online online) { calls++; } }")
        val source = FlowFromHere.diagram(CallSequenceBuilder(project).build(method("Service.place")), kind = DiagramKind.SEQUENCE, conditions = true).diagram.source
        assertEquals(source, 2, Regex("opt if the event is Online").findAll(source).count())
        assertFalse(source, "alt " in source)
    }

    fun testWaysToAListener() {
        add()
        val ways = WayFinder(project).find(method("Net.on"))
        assertEquals(listOf("Event Online > on", "POST /orders > Api.create > Service.place > by event: on"), ways.rows())
        assertEquals("Entry point: Event Online · published by Service.place", FlowFromHere.reachedFrom(ways))
        assertEquals("by event, Placed, after the commit", WayFinder(project).find(method("Mails.on")).ways.last().calls.last().message?.by())
    }

    /** hawkbit publishes its events with `afterCommit(event, publisher::publishEvent)`: the way's step points to that name. */
    fun testAWayFromAMethodReference() {
        add()
        myFixture.addFileToProject("shop/Rare.java", "package shop; public class Rare { }")
        myFixture.addFileToProject("shop/Hears.java", "package shop;\n$spring\npublic class Hears { int n; @EventListener public void on(Rare rare) { n++; } }")
        val out = "public class Out { ApplicationEventPublisher events; java.util.List<Rare> all; public void out() { all.forEach(events::publishEvent); } }"
        val file = myFixture.addFileToProject("shop/Out.java", "package shop;\n$spring\n$out")
        val call = WayFinder(project).find(method("Hears.on")).ways.single { it.calls.isNotEmpty() }.calls.single()
        assertEquals("by event, Rare", call.message?.by())
        assertEquals(file.text.lines().lastIndex to out.indexOf("publishEvent"), call.site.line to call.site.column)
    }

    fun testAListenersRowSaysWhoPublishes() {
        add()
        assertEquals(
            """
            HTTP endpoints · 1
              POST /orders · Api.create
            Scheduled jobs · 1
              Scheduled cron 0 0 1 * * * · Service.close
            Event listeners · 3
              Event Booked · Books.on · published by Service.close
              Event Online · Net.on · published by Service.place
              Event Placed · Mails.on · published by Service.place
            """.trimIndent(),
            EntryPointsTree.lines(EntryPointsTree.build(ProjectEntryPoints(project).find())).joinToString("\n"),
        )
    }

    /** A test's own flow follows calls only, as with messages. */
    fun testTestsFollowCallsOnly() {
        add()
        myFixture.addFileToProject("src/test/java/shop/ServiceTest.java", "package shop;\npublic class ServiceTest { public void places() { new Service().place(new Online()); } }")
        assertEquals(listOf("Service.check", "Service.done"), CallSequenceBuilder(project).build(method("ServiceTest.places")).events.map { it as SeqCall }.first { it.method.display == "Service.place" }.inner.filterIsInstance<SeqCall>().map { it.method.display })
    }

    /** The annotation stands on the interface: each class that replaces the method is an entry point, and it is what runs. */
    fun testAListenerOfAnInterface() {
        myFixture.addFileToProject("shop/Placed.java", "package shop; public class Placed { }")
        myFixture.addFileToProject("shop/Hears.java", "package shop;\n$spring\npublic interface Hears { @EventListener void on(Placed placed); }")
        myFixture.addFileToProject("shop/Mails.java", "package shop; public class Mails implements Hears { int sent; public void on(Placed placed) { sent++; } }")
        myFixture.addFileToProject("shop/Out.java", "package shop;\n$spring\npublic class Out { ApplicationEventPublisher events; public void out() { events.publishEvent(new Placed()); } }")
        assertEquals(listOf("Event Placed · Mails.on · published by Out.out"), EntryPointsTree.lines(EntryPointsTree.build(ProjectEntryPoints(project).find())).filter { "Event Placed" in it }.map(String::trim))
        val graph = CallGraphBuilder(project).also { it.calleesDown(method("Out.out")) }
        assertEquals(listOf("shop.Mails#on(Placed)"), graph.byMessage.keys.map { it.second })
    }
}
