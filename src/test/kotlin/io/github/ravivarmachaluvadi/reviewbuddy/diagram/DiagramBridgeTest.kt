package io.github.ravivarmachaluvadi.reviewbuddy.diagram

import com.google.gson.JsonParser
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MethodNode
import junit.framework.TestCase
import java.nio.file.Files

/**
 * What passes between the Diagram tab and Flow Lens: the messages Flow Lens sends (a double-click, a walk step), the
 * method each one opens, the box or message the caret lights, and the JavaScript the tab runs. All plain text, so it is
 * tested here without a browser.
 */
class DiagramBridgeTest : TestCase() {

    private fun method(cls: String, name: String, outside: Boolean = false) =
        MethodNode("shop.$cls#$name()", "$cls.$name", if (outside) null else "/src/shop/$cls.java", if (outside) null else 3, outsideProject = outside)

    private val create = method("OrderController", "create")
    private val placeOrder = method("OrderService", "placeOrder")
    private val calculateTotal = method("OrderService", "calculateTotal")
    private val save = method("OrderRepository", "save", outside = true)

    /** Shaped like MermaidGenerator's output for POST /orders: `ep` and `n1` both open the entry method. */
    private val flowchart = Diagram(
        "POST /orders", DiagramKind.FLOWCHART, "flowchart TD",
        linkedMapOf("ep" to create, "n1" to create, "n2" to placeOrder, "n3" to calculateTotal, "n4" to save),
    )

    /** `c` is the Client, `p1`… the participants, `m1`… the messages in the order written. placeOrder is called twice. */
    private val sequence = Diagram(
        "POST /orders", DiagramKind.SEQUENCE, "sequenceDiagram",
        linkedMapOf(
            "c" to create, "p1" to create, "p2" to placeOrder,
            "m1" to create, "m2" to placeOrder, "m3" to calculateTotal, "m4" to placeOrder,
        ),
    )

    // ---- messages from Flow Lens ----

    fun testItReadsADoubleClickedBox() {
        assertEquals(DiagramHit(DiagramAction.OPEN, node = "n3"), DiagramBridge.parse("open\tnode\tn3"))
    }

    fun testItReadsAWalkStepOnAFlowchartArrowAndOnASequenceMessage() {
        assertEquals(DiagramHit(DiagramAction.WALK, edge = "L_n1_n2_0", from = "n1", to = "n2"), DiagramBridge.parse("walk\tedge\tL_n1_n2_0\tn1\tn2"))
        assertEquals(DiagramHit(DiagramAction.WALK, message = 4, from = "p1", to = "p2"), DiagramBridge.parse("walk\tmessage\t4\tp1\tp2"))
    }

    fun testItIgnoresAnythingElse() {
        listOf("", "open", "jump\tnode\tn1", "open\tnode\t", "open\tmessage\tfour\tp1\tp2", "walk\tedge\tL1", "open\tbox\tn1").forEach {
            assertNull(it, DiagramBridge.parse(it))
        }
    }

    // ---- what each one opens ----

    fun testABoxOpensItsMethodAndTheEntryBoxOpensTheEntryMethod() {
        assertEquals(placeOrder, DiagramBridge.target(flowchart, DiagramHit(DiagramAction.OPEN, node = "n2")))
        assertEquals(create, DiagramBridge.target(flowchart, DiagramHit(DiagramAction.OPEN, node = "ep")))
        assertEquals(placeOrder, DiagramBridge.target(sequence, DiagramHit(DiagramAction.OPEN, node = "p2")))
    }

    /** A walk step is an arrow: the editor goes to the method the arrow calls, its far end. */
    fun testAnArrowOpensTheMethodItCalls() {
        assertEquals(calculateTotal, DiagramBridge.target(flowchart, DiagramHit(DiagramAction.WALK, edge = "L1", from = "n2", to = "n3")))
        assertEquals(calculateTotal, DiagramBridge.target(sequence, DiagramHit(DiagramAction.WALK, message = 3, from = "p2", to = "p2")))
    }

    fun testUnknownIdsOpenNothing() {
        assertNull(DiagramBridge.target(flowchart, DiagramHit(DiagramAction.OPEN, node = "zz")))
        assertNull(DiagramBridge.target(sequence, DiagramHit(DiagramAction.WALK, message = 9, from = "p1", to = "p2")))
        assertNull(DiagramBridge.target(flowchart, DiagramHit(DiagramAction.WALK, edge = "L1", from = "n1", to = null)))
    }

    // ---- what the caret lights ----

    fun testTheCaretLightsTheMethodsBoxNotTheEntryOval() {
        assertEquals(DiagramSelection.Box("n2"), DiagramBridge.selection(flowchart, placeOrder.key))
        assertEquals(DiagramSelection.Box("n1"), DiagramBridge.selection(flowchart, create.key))
    }

    /** In a sequence diagram the caret lights the first message that calls the method. */
    fun testInASequenceTheCaretLightsTheFirstCallToTheMethod() {
        assertEquals(DiagramSelection.Message(2), DiagramBridge.selection(sequence, placeOrder.key))
        assertEquals(DiagramSelection.Message(1), DiagramBridge.selection(sequence, create.key))
    }

    /**
     * Phase 4i-3: an interface method drawn in its only implementation's box (`OrderOps.place` in `OrderService.placeOrder`'s)
     * lights that box, or the first message to it; its own key isn't a target, since nothing opens it.
     */
    fun testTheCaretInAMethodDrawnInAnothersBoxLightsThatBox() {
        val aliases = mapOf("shop.OrderOps#place()" to placeOrder.key)
        assertEquals(DiagramSelection.Box("n2"), DiagramBridge.selection(flowchart.copy(aliases = aliases), "shop.OrderOps#place()"))
        assertEquals(DiagramSelection.Message(2), DiagramBridge.selection(sequence.copy(aliases = aliases), "shop.OrderOps#place()"))
        assertNull("no alias, no box", DiagramBridge.selection(flowchart, "shop.OrderOps#place()"))
    }

    fun testAMethodThatIsNotOnTheDiagramLightsNothing() {
        assertNull(DiagramBridge.selection(flowchart, "shop.Other#run()"))
        assertNull(DiagramBridge.selection(sequence, "shop.Other#run()"))
    }

    // ---- the JavaScript the tab runs ----

    fun testTextIsHandedToTheBrowserAsASafeStringLiteral() {
        assertEquals(""""a\"b\\c"""", DiagramBridge.jsString("""a"b\c"""))
        assertEquals(""""1\n2\r3\t4"""", DiagramBridge.jsString("1\n2\r3\t4"))
        assertEquals(""""\u003c/script\u003e"""", DiagramBridge.jsString("</script>"))
        assertEquals(""""\u2028\u2029\u0001"""", DiagramBridge.jsString("\u2028\u2029\u0001"))
        assertEquals(""""POST /orders → create"""", DiagramBridge.jsString("POST /orders → create"))
    }

    fun testAStringLiteralReadsBackAsTheSameText() {
        val text = "flowchart TD\n  ep([\"POST /orders\"])\n  n1[\"a\\b <br> </script> ' \u2028 #35; →\"]\n"
        assertEquals(text, JsonParser.parseString(DiagramBridge.jsString(text)).asString)
    }

    fun testTheCallsTheTabMakes() {
        assertEquals("""window.reviewBuddyTips = {}; FlowLens.load("flowchart TD\n  ep", {keepView: false}).then(window.reviewBuddyDrawn, window.reviewBuddyDrawn);""", DiagramBridge.loadScript("flowchart TD\n  ep", keepView = false))
        assertEquals("""window.reviewBuddyTips = {}; FlowLens.load("x", {keepView: true}).then(window.reviewBuddyDrawn, window.reviewBuddyDrawn);""", DiagramBridge.loadScript("x", keepView = true))
        assertEquals(
            "a condition is the repository's text",
            """window.reviewBuddyTips = {"L_n1_n2_0": "if a \u003c \"b\"\nif c"}; FlowLens.load("x", {keepView: true}).then(window.reviewBuddyDrawn, window.reviewBuddyDrawn);""",
            DiagramBridge.loadScript("x", keepView = true, tips = mapOf("L_n1_n2_0" to "if a < \"b\"\nif c")),
        )
        assertEquals(
            "step by step (phase 9)",
            """window.reviewBuddyTips = {}; FlowLens.load("x", {keepView: true, step: "m3"}).then(window.reviewBuddyDrawn, window.reviewBuddyDrawn);""",
            DiagramBridge.loadScript("x", keepView = true, step = DiagramStep("m3")),
        )
        assertTrue("before the first step", "{keepView: false, step: null}" in DiagramBridge.loadScript("x", keepView = false, step = DiagramStep(null)))
        assertEquals("""FlowLens.select("n2");""", DiagramBridge.selectScript(DiagramSelection.Box("n2")))
        assertEquals("""FlowLens.select({message: 3});""", DiagramBridge.selectScript(DiagramSelection.Message(3)))
        assertEquals("""FlowLens.select(null);""", DiagramBridge.selectScript(null))
        assertEquals("""FlowLens.theme("dark");""", DiagramBridge.themeScript(dark = true))
        assertEquals("""FlowLens.theme("light");""", DiagramBridge.themeScript(dark = false))
        assertEquals("window.FlowLens && FlowLens.pinch(1.25, 30, 40);", DiagramBridge.pinchScript(1.25, 30, 40))
    }

    /** The hooks send each double-click and walk step through the IDE's own call, in the format [DiagramBridge.parse] reads. */
    fun testTheHooksSendDoubleClicksAndWalkStepsToTheIde() {
        val script = DiagramBridge.hookScript { message -> "IDE.send($message);" }
        // Which is which: a walk step reported as a double-click would take the keyboard and end the walk (phase 4j-1)
        assertTrue(script, "FlowLens.onOpen(function (info) { report('open', info); });" in script)
        assertTrue(script, "FlowLens.onWalk(function (info) { report('walk', info); });" in script)
        assertTrue(script, Regex("""IDE\.send\(\w+\);""").containsMatchIn(script))
        assertTrue(script, "'\\t'" in script)
        assertTrue("and says when a drawing is finished", Regex("""window\.reviewBuddyDrawn = function \(\) \{\s*var message = 'drawn';\s*IDE\.send\(message\);\s*};""").containsMatchIn(script))
        assertNull("which is no click", DiagramBridge.parse(DiagramBridge.DRAWN))
        assertTrue("and the keys for Next and Back", Regex("""FlowLens\.onStep\(function \(where\) \{\s*var message = 'step\\t' \+ where;\s*IDE\.send\(message\);\s*}\);""").containsMatchIn(script))
        assertEquals(listOf(StepPress.Next, StepPress.Back, null, null), listOf("step\tnext", "step\tback", "step\tagain", "drawn").map(DiagramBridge::stepPress))
        assertTrue("and hovering an arrow shows its condition", DiagramBridge.TIPS_SCRIPT in script)
    }

    /**
     * Only a redraw of the same diagram (an edit, a refresh, Show simple calls) keeps the zoom and position. Found in
     * runIde: the flowchart and the sequence diagram of one flow share a title, and the sequence opened at the flowchart's
     * zoom and scroll.
     */
    fun testOnlyTheSameDiagramDrawnAgainKeepsTheView() {
        val sequencePart2 = sequence.copy(title = "POST /orders · part 2 of 2")
        assertTrue(DiagramBridge.keepsView(flowchart, flowchart.copy(source = "flowchart TD\n  n9")))
        assertFalse("flowchart → sequence of the same flow", DiagramBridge.keepsView(flowchart, sequence))
        assertFalse("another part", DiagramBridge.keepsView(sequence, sequencePart2))
        assertFalse("another flow", DiagramBridge.keepsView(flowchart, flowchart.copy(title = "GET /orders/{id}/total")))
        assertFalse("nothing drawn yet", DiagramBridge.keepsView(null, flowchart))
    }

    // ---- the page ----

    private val flowLens: String by lazy {
        javaClass.getResourceAsStream("/web/flow-lens.html")!!.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    /** "Open in browser" without JCEF: Flow Lens with the diagram written in, before any of its own scripts runs. */
    fun testTheBrowserCopyCarriesTheDiagramBeforeFlowLensStarts() {
        val source = "flowchart TD\n  n1[\"</script><b>\"]"
        val page = FlowLensPage.withSource(flowLens, source)
        assertTrue(page.startsWith("<!doctype html>\n<!-- Flow Lens from personal-apps commit "))
        val given = Regex("""<script>window\.FLOW_LENS_SOURCE = ("(?:[^"\\]|\\.)*");</script>""").findAll(page).toList()
        assertEquals(1, given.size)
        assertEquals(source, JsonParser.parseString(given[0].groupValues[1]).asString)
        assertEquals("it runs before every other script", page.indexOf("<script"), given[0].range.first)
        assertEquals("nothing else changes", flowLens.length + given[0].value.length, page.length)
    }

    /** The copy shows the whole conditions on hover too; their text can't end the script it is in. */
    fun testTheBrowserCopyCarriesTheConditions() {
        val page = FlowLensPage.withSource(flowLens, "flowchart TD", mapOf("L_n1_n2_0" to "if a </script>"))
        assertTrue("""window.reviewBuddyTips = {"L_n1_n2_0": "if a \u003c/script\u003e"};""" in page)
        assertEquals(1, page.split(DiagramBridge.TIPS_SCRIPT).size - 1)
    }

    fun testAPageWithoutAHeadIsRefused() {
        try {
            FlowLensPage.withSource("<html><body></body></html>", "x")
            fail("expected a refusal")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message, "<head>" in expected.message.orEmpty())
        }
    }

    fun testTheAddressAsksForTheEmbedModeAndTheIdeTheme() {
        val file = Files.createTempDirectory("review buddy").resolve("flow-lens.html")
        val url = FlowLensPage.url(file, dark = true)
        assertEquals(file.toUri().toString() + "?embed=1&theme=dark", url)
        assertTrue(url, url.startsWith("file:/") && "%20" in url && ' ' !in url)
        assertTrue(FlowLensPage.url(file, dark = false).endsWith("?embed=1&theme=light"))
    }

    /** Everything the page needs is inside the file, so anything that would reach the network is blocked. */
    fun testOnlyLocalRequestsAreAllowed() {
        listOf("file:///C:/Users/x/flow-lens.html?embed=1", "data:image/svg+xml,%3Csvg%3E", "blob:file:///1234", "about:blank").forEach {
            assertTrue(it, FlowLensPage.isLocal(it))
        }
        listOf("https://cdn.jsdelivr.net/npm/mermaid", "http://127.0.0.1:1234/v1", "ws://localhost", "chrome-extension://abc/x.js", "FILE", "").forEach {
            assertFalse(it, FlowLensPage.isLocal(it))
        }
    }
}
