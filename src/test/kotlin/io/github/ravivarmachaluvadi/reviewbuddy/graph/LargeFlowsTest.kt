package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/**
 * Phase 7p: a branch that adds a whole service. A method is drawn on every way that leads to it, so each layer of new code multiplies
 * the steps: 80 methods had 2.8 million, and a chain of 4,000 calls ended in a crash. Past a limit a flow shows what a method calls once.
 */
class LargeFlowsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    /** [layers] new classes below a controller, each with [wide] methods that call [wide] of the next one's. */
    private fun service(layers: Int, wide: Int): List<DemoShop.Changed> = (0..layers).map { layer ->
        val methods = (0 until wide).joinToString("\n") { m ->
            val body = if (layer < layers) (0 until wide).joinToString(" ") { "next.m${(m + it) % wide}();" } else "Math.abs(1);"
            (if (layer == 0) "@GetMapping(\"/$m\") " else "") + "public void m$m() { $body }"
        }
        val head = if (layer == 0) "import org.springframework.web.bind.annotation.*;\n@RestController\n" else ""
        val next = if (layer < layers) "private L${layer + 1} next;" else ""
        DemoShop.Changed("src/main/java/shop/L$layer.java", null, "package shop;\n${head}public class L$layer {\n$next\n$methods\n}\n")
    }

    /** A controller's method that calls the first of [long] methods, each of which calls the next, and then the last once more. */
    private fun chain(long: Int): List<DemoShop.Changed> {
        val methods = (0 until long).joinToString("\n") { "void m$it() { ${if (it + 1 < long) "m${it + 1}();" else "Math.abs(1);"} }" }
        return listOf(DemoShop.Changed("src/main/java/shop/Chain.java", null, "package shop;\nimport org.springframework.web.bind.annotation.*;\n@RestController\npublic class Chain {\n@GetMapping(\"/chain\") public void go() { m0(); m${long - 1}(); }\n$methods\n}\n"))
    }

    private fun flows(changed: List<DemoShop.Changed>, vararg limits: GraphLimits): List<FlowMap> {
        val map = DemoShop.changeMap(myFixture, changed, emptyMap())
        return limits.map { FlowBuilder(project, it).build(map) }
    }

    private fun steps(flow: Flow): Int { var n = 0; flow.root.visitAll { n++ }; return n }

    private fun calls(flow: Flow): Set<String> { val found = sortedSetOf<String>(); flow.root.visitAll { step -> step.children.forEach { found += "${step.method.display} → ${it.method.display}" } }; return found }

    private fun depth(step: FlowStep): Int = 1 + (step.children.maxOfOrNull(::depth) ?: 0)

    fun testPastTheLimitWhatAMethodCallsIsShownOnce() {
        val (whole, cut) = flows(service(layers = 5, wide = 3), GraphLimits(), GraphLimits(flowSteps = 60))
        assertEquals(listOf(364, 364, 364), whole.flows.map(::steps)) // 1 + 3 + 9 + 27 + 81 + 243
        assertNull(FlowText.deeper(whole.flows))
        for ((all, some) in whole.flows.zip(cut.flows)) {
            assertEquals(all.entryPoint.label, some.entryPoint.label)
            assertTrue("${steps(some)} steps", steps(some) in 60..120)
            assertEquals("no call may be missing", calls(all), calls(some))
        }
        assertEquals(FlowText.readingOrder(whole), FlowText.readingOrder(cut))
        assertEquals("3 flows are too large to show whole: further down, what a method calls is shown once at most", FlowText.deeper(cut.flows))
        assertEquals("This flow is too large to show whole: further down, what a method calls is shown once at most", FlowText.deeper(cut.flows.take(1)))
    }

    /** All flows together have a limit too: after it, even the first time is too much, and only the ways to the changes and their own first calls stay. */
    fun testManyLargeFlowsTogether() {
        val cut = flows(service(layers = 5, wide = 3), GraphLimits(flowSteps = 2)).single()
        assertEquals(3, cut.flows.size)
        assertTrue("${cut.flows.map(::steps)}", cut.flows.sumOf(::steps) < 250)
        assertEquals(18, cut.flows.flatMap { it.root.changedKeys() }.toSet().size) // every changed method is still on a flow
        assertEquals("3 flows are too large to show whole: further down, what a method calls is shown once at most", FlowText.deeper(cut.flows))
    }

    /** Large flows may use up what all flows have together, but a small one after them stays whole. */
    fun testASmallFlowAfterManyLargeOnes() {
        val small = DemoShop.Changed("src/main/java/shop/Zoo.java", null, "package shop;\nimport org.springframework.web.bind.annotation.*;\n@RestController\npublic class Zoo {\n@GetMapping(\"/zoo\") public void go() { a(); b(); }\nvoid a() { c(); }\nvoid b() { c(); }\nvoid c() { d(); }\nvoid d() { Math.abs(1); }\n}\n")
        val found = flows(service(layers = 3, wide = 12) + small, GraphLimits(flowSteps = 1_000)).single()
        val (zoo, large) = found.flows.partition { it.root.method.display == "Zoo.go" }
        assertEquals(12, large.size)
        assertTrue("${large.map(::steps)}", large.sumOf(::steps) > 10_000)
        assertEquals(7, steps(zoo.single())) // go, a, c, d, b, c, d
        assertEquals("12 flows are too large to show whole: further down, what a method calls is shown once at most", FlowText.deeper(found.flows))
    }

    /** Past the limit a method still brings its calls the first time. So this one, nearly without a second way, stays whole, and nothing is said. */
    fun testPastTheLimitWhatIsNewIsStillShown() {
        val (whole, cut) = flows(chain(30), GraphLimits(), GraphLimits(flowSteps = 10)).map { it.flows.single() }
        assertEquals(31, calls(whole).size)
        assertEquals(calls(whole), calls(cut))
        assertNull(FlowText.deeper(listOf(cut)))
    }

    fun testAVeryLongChainEnds() {
        val (whole, cut) = flows(chain(60), GraphLimits(), GraphLimits(flowDepth = 40)).map { it.flows.single() }
        assertEquals(61, depth(whole.root))
        assertTrue("${depth(cut.root)}", depth(cut.root) in 40..42)
        assertEquals("This flow is too large to show whole: further down, what a method calls is shown once at most", FlowText.deeper(listOf(cut)))
    }

    /** What the default limits leave of the largest case measured: 80 methods, 2.8 million steps without them. */
    fun testAServiceInTenLayers() {
        val found = flows(service(layers = 9, wide = 4), GraphLimits()).single()
        assertEquals(4, found.flows.size)
        for (flow in found.flows) {
            assertTrue("${steps(flow)} steps", steps(flow) in 100_000..101_000)
            assertEquals(4 + 8 * 16, calls(flow).size)
        }
    }
}
