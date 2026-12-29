package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.MermaidGenerator

/** Phase 7d: the steps of the branch's flows know when their caller calls them, however the walks found them. */
class FlowConditionsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun controller(body: String) =
        "package shop;\nimport org.springframework.web.bind.annotation.*;\n@RestController\npublic class Api {\n  Service service;\n  @PostMapping(\"/x\") public void go(int n) { $body }\n}"

    /** `Service.save` changed: found by walking up from it. What it calls is found by walking down. */
    private fun flow(api: String, save: String, more: Map<String, String> = emptyMap(), rest: String = "", header: String = "public class Service"): Flow {
        val before = "package shop;\n$header {\n  public void save(int n) { }\n$rest\n}"
        val now = "package shop;\n$header {\n  public void save(int n) { $save }\n$rest\n}"
        return DemoShop.flowMap(myFixture, listOf(DemoShop.Changed("shop/Service.java", before, now)), mapOf("shop/Api.java" to api) + more).flows.single()
    }

    /** "caller → called" with the conditions of each kind of call, for every step below the first. */
    private fun steps(flow: Flow): List<String> {
        val found = ArrayList<String>()
        fun visit(step: FlowStep): Unit = step.children.forEach { child ->
            found += "${step.method.display} → ${child.method.display}: " + child.under.joinToString(" / ") { it.joinToString(" > ") { c -> c.full }.ifEmpty { "always" } }
            visit(child)
        }
        visit(flow.root)
        return found
    }

    fun testUpwardsAndDownwards() = assertEquals(
        listOf("Api.go → Service.save: if n > 1", "Service.save → Service.audit: for each s in java.util.List.of(1)", "Service.save → Service.done: always"),
        steps(flow(controller("if (n > 1) service.save(n);"), "for (int s : java.util.List.of(1)) audit(); done();", rest = "void audit() { int a = 1; }\nvoid done() { int a = 1; }")),
    )

    fun testTheSameMethodUnderDifferentConditionsKeepsThemApartAndTheSameOneOnce() = assertEquals(
        listOf("Api.go → Service.save: if n > 1 / unless n > 1 / always"),
        steps(flow(controller("if (n > 1) service.save(1); else service.save(2); if (n > 1) service.save(3); service.save(4);"), "int a = 1;")),
    )

    /** Called through the interface; two classes implement it. */
    fun testThroughAnInterface() {
        val more = mapOf(
            "shop/Saver.java" to "package shop; public interface Saver { void save(int n); }",
            "shop/Other.java" to "package shop; public class Other implements Saver { public void save(int n) { int o = 1; } }",
        )
        assertEquals(
            listOf("Api.go → Service.save: if n > 1 > one of these runs: Other, Service"),
            steps(flow(controller("if (n > 1) saver.save(n);").replace("Service service;", "Saver saver;"), "int a = 1;", more, header = "public class Service implements Saver")),
        )
    }

    /** A constructor that runs a field's initializer: no call is written there. */
    fun testWhatJavaRunsByItselfHasNoCondition() {
        val api = controller("if (n > 1) new Holder();")
        val more = mapOf("shop/Holder.java" to "package shop; public class Holder { int x = make(); int make() { new Service().save(1); return 1; } }")
        val steps = steps(flow(api, "int a = 1;", more))
        assertTrue("$steps", "Api.go → new Holder: if n > 1" in steps)
        assertTrue("$steps", "Holder.make → Service.save: always" in steps)
        assertTrue("$steps", steps.any { it.startsWith("new Holder → Holder.x: ") && it.endsWith(": ") })
    }

    fun testTheDemosFlowchartShowsWhenTheDiscountIsApplied() {
        val diagram = MermaidGenerator.flowchart(DemoShop.flowMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED).flows.first())
        assertTrue(diagram.source, """  n2 -->|"if discountCode != null"| n4""" in diagram.source.lines())
        assertEquals(mapOf("L_n2_n4_0" to "if discountCode != null"), diagram.tips)
    }

    /** The walk goes on above a start-up method that a request calls too (phase 7h): the calls up there have their conditions as well. */
    fun testAboveAStartUpMethodThatARequestCallsToo() {
        val before = "package shop;\npublic class Service {\n  boolean old;\n  @jakarta.annotation.PostConstruct public void warm() { if (old) save(); }\n  void save() { }\n}"
        val flows = DemoShop.flowMap(
            myFixture,
            listOf(DemoShop.Changed("shop/Service.java", before, before.replace("save() { }", "save() { int a = 1; }"))),
            mapOf("shop/Api.java" to controller("if (n > 1) service.warm();")),
        ).flows
        assertEquals(
            mapOf(
                "At start-up Service.warm" to listOf("Service.warm → Service.save: if old"),
                "POST /x" to listOf("Api.go → Service.warm: if n > 1", "Service.warm → Service.save: if old"),
            ),
            flows.associate { it.entryPoint.label to steps(it) },
        )
        val request = MermaidGenerator.flowchart(flows.single { it.entryPoint.label == "POST /x" })
        assertEquals(request.source, listOf("if n > 1", "if old"), request.tips.values.toList())
    }
}
