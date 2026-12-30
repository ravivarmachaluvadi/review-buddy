package io.github.ravivarmachaluvadi.reviewbuddy.diagram

import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Condition
import io.github.ravivarmachaluvadi.reviewbuddy.graph.DemoShop
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPoint
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPointKind
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Flow
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowStep
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MethodNode
import io.github.ravivarmachaluvadi.reviewbuddy.graph.RemovedCall
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind

/**
 * The Mermaid text Review Buddy hands to Flow Lens, as snapshots: a flowchart and a sequence diagram per flow, with the
 * change colours, and the map from each box or message back to its method (3a-2 opens the code with it).
 */
class MermaidGeneratorTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun demoFlows() = DemoShop.flowMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED).flows

    fun testFlowchartOfTheDemoBranch() {
        val diagram = MermaidGenerator.flowchart(demoFlows().first())
        assertEquals("POST /orders", diagram.title)
        assertEquals(DiagramKind.FLOWCHART, diagram.kind)
        assertEquals(
            """
            flowchart TD
              ep(["POST /orders"])
              n1["OrderController.create<br>Signature changed"]
              n2["OrderService.placeOrder<br>Signature changed"]
              n3["OrderService.calculateTotal<br>Modified"]
              n4["OrderService.applyDiscount<br>Added"]
              n5["DiscountPolicy.apply<br>Added"]
              n6["OrderRepository.save<br>outside this project"]
              ep --> n1
              n1 --> n2
              n2 --> n3
              n2 -->|"if discountCode != null"| n4
              n4 --> n5
              n2 --> n6
              classDef added fill:#DCF3E2,stroke:#2E9E4F,color:#12361E
              classDef modified fill:#FFEFD1,stroke:#C98500,color:#3D2A00
              classDef signature fill:#FCE1DE,stroke:#CF4338,color:#3F0F0B
              classDef outside fill:#ECEFF3,stroke:#8A93A0,color:#454D59,stroke-dasharray:4 3
              classDef unchanged fill:#F6F8FA,stroke:#8C959F,color:#24292F
              class n4,n5 added
              class n3 modified
              class n1,n2 signature
              class n6 outside
              class ep unchanged
            """.trimIndent(),
            diagram.source,
        )
    }

    fun testOnlyTheColoursAFlowUsesAreDefined() {
        assertEquals(
            """
            flowchart TD
              ep(["GET /orders/{id}/total"])
              n1["OrderController.total<br>Added"]
              n2["OrderService.findById"]
              n3["OrderRepository.findById<br>outside this project"]
              ep --> n1
              n1 --> n2
              n2 --> n3
              classDef added fill:#DCF3E2,stroke:#2E9E4F,color:#12361E
              classDef outside fill:#ECEFF3,stroke:#8A93A0,color:#454D59,stroke-dasharray:4 3
              classDef unchanged fill:#F6F8FA,stroke:#8C959F,color:#24292F
              class n1 added
              class n3 outside
              class ep,n2 unchanged
            """.trimIndent(),
            MermaidGenerator.flowchart(demoFlows()[1]).source,
        )
    }

    fun testEachBoxMapsToItsMethod() {
        val diagram = MermaidGenerator.flowchart(demoFlows().first())
        assertEquals(
            listOf(
                "ep → OrderController.create",
                "n1 → OrderController.create",
                "n2 → OrderService.placeOrder",
                "n3 → OrderService.calculateTotal",
                "n4 → OrderService.applyDiscount",
                "n5 → DiscountPolicy.apply",
                "n6 → OrderRepository.save",
            ),
            diagram.targets.map { (id, method) -> "$id → ${method.display}" },
        )
        assertTrue("project methods carry their file and line", diagram.targets.getValue("n4").let { it.filePath != null && it.line != null })
        assertTrue("a library method has nowhere to open", diagram.targets.getValue("n6").outsideProject)
    }

    /** Asked for, the simple calls come back, each method still one box however often it is called. */
    fun testSimpleCallsShowWhenAskedOneBoxPerMethod() {
        val source = MermaidGenerator.flowchart(demoFlows().first(), showSimpleCalls = true).source
        assertEquals(1, Regex("""\["Order\.setTotal"]""").findAll(source).count())
        assertEquals(1, Regex("""\["Order\.getTotal"]""").findAll(source).count())
        // Boxes numbered in the order the calls run (phase 4h-2): calculateTotal (n3, calling getTotal n4) before setTotal
        // (n5); applyDiscount (n6) runs getTotal, apply (n7), then setTotal
        assertEquals(
            listOf(
                "ep --> n1", "n1 --> n2", "n2 --> n3", "n3 --> n4", "n2 --> n5", "n2 -->|\"if discountCode != null\"| n6", "n6 --> n4", "n6 --> n7", "n6 --> n5", "n2 --> n8",
            ),
            source.lines().map(String::trim).filter { "-->" in it },
        )
        assertTrue(source, "n5[\"Order.setTotal\"]" in source && "n8[\"OrderRepository.save<br>outside this project\"]" in source)
    }

    fun testSequenceOfTheDemoBranch() {
        val parts = MermaidGenerator.sequence(demoFlows().first())
        assertEquals(1, parts.size)
        assertEquals("POST /orders", parts[0].title)
        assertEquals(DiagramKind.SEQUENCE, parts[0].kind)
        assertEquals(
            """
            sequenceDiagram
              autonumber
              actor c as Client
              participant p1 as OrderController
              participant p2 as OrderService
              participant p3 as DiscountPolicy
              participant p4 as OrderRepository
              rect rgba(207, 67, 56, 0.16)
                c->>p1: POST /orders → create · Signature changed
              end
              rect rgba(207, 67, 56, 0.16)
                p1->>p2: placeOrder · Signature changed
              end
              rect rgba(201, 133, 0, 0.18)
                p2->>p2: calculateTotal · Modified
              end
              rect rgba(46, 158, 79, 0.16)
                p2->>p2: applyDiscount · Added
              end
              rect rgba(46, 158, 79, 0.16)
                p2->>p3: apply · Added
              end
              p2->>p4: save · outside this project
            """.trimIndent(),
            parts[0].source,
        )
        assertEquals(
            listOf(
                "c → OrderController.create",
                "p1 → OrderController.create",
                "p2 → OrderService.placeOrder",
                "p3 → DiscountPolicy.apply",
                "p4 → OrderRepository.save",
                "m1 → OrderController.create",
                "m2 → OrderService.placeOrder",
                "m3 → OrderService.calculateTotal",
                "m4 → OrderService.applyDiscount",
                "m5 → DiscountPolicy.apply",
                "m6 → OrderRepository.save",
            ),
            parts[0].targets.map { (id, method) -> "$id → ${method.display}" },
        )
    }

    // ---- hand-made flows ----

    private fun method(cls: String, name: String, outside: Boolean = false) =
        MethodNode("shop.$cls#$name()", "$cls.$name", if (outside) null else "/src/shop/$cls.java", if (outside) null else 3, outsideProject = outside)

    private fun step(cls: String, name: String, change: ChangeKind? = null, vararg children: FlowStep) = FlowStep(method(cls, name), change, children.toList())

    /** Six classes in a row: with the Client that is seven participants, so the sequence is split, numbers carried on. */
    fun testASequenceWithMoreThanFiveParticipantsIsSplit() {
        val chain = step("A", "a", ChangeKind.MODIFIED, step("B", "b", null, step("C", "c", null, step("D", "d", null, step("E", "e", null, step("F", "f"))))))
        val parts = MermaidGenerator.sequence(Flow(EntryPoint(EntryPointKind.HTTP, "POST /x"), chain))
        assertEquals(listOf("POST /x · part 1 of 2", "POST /x · part 2 of 2"), parts.map { it.title })
        assertEquals(
            """
            sequenceDiagram
              autonumber
              actor c as Client
              participant p1 as A
              participant p2 as B
              participant p3 as C
              participant p4 as D
              rect rgba(201, 133, 0, 0.18)
                c->>p1: POST /x → a · Modified
              end
              p1->>p2: b
              p2->>p3: c
              p3->>p4: d
            """.trimIndent(),
            parts[0].source,
        )
        assertEquals(
            """
            sequenceDiagram
              autonumber 5
              participant p1 as D
              participant p2 as E
              participant p3 as F
              p1->>p2: e
              p2->>p3: f
            """.trimIndent(),
            parts[1].source,
        )
        assertEquals(listOf("p1 → D.d", "p2 → E.e", "p3 → F.f", "m1 → E.e", "m2 → F.f"), parts[1].targets.map { (id, m) -> "$id → ${m.display}" })
        parts.forEach { part ->
            val count = part.source.lines().count { it.trim().startsWith("participant ") || it.trim().startsWith("actor ") }
            assertTrue("${part.title} has $count participants", count <= MermaidGenerator.MAX_PARTICIPANTS)
        }
    }

    /** The same rule for the parts of the Diagram tab: a key such as `Rules$@380` is never shown, and two of one name are told apart (phase 7p). */
    fun testAPartWithoutAClassNameIsNamedAsTheBoxesAre() {
        fun ok(key: String, name: String, line: Int?) = FlowStep(MethodNode("$key#ok()", "$name.ok", "/src/shop/Rules.java", line), null, emptyList())
        fun parts(vararg called: FlowStep) = MermaidGenerator.sequence(flowOf(*called)).single().source.lines().map(String::trim)
            .filter { it.startsWith("participant") }.map { it.substringAfter(" as ") }.drop(1)
        assertEquals(listOf("Size.SMALL", "Late"), parts(ok("shop.Size\$@31", "Size.SMALL", 2), ok("shop.Rules\$Late@90", "Late", 7)))
        assertEquals(
            listOf("anonymous Rule (Rules, line 5)", "anonymous Rule (Rules, line 6)"),
            parts(ok("shop.Rules\$@31", "anonymous Rule", 4), ok("shop.Rules\$@60", "anonymous Rule", 5)),
        )
        assertEquals("one of them has a full name", listOf("Late (shop)", "Late (Rules, line 8)"), parts(ok("shop.Late", "Late", 3), ok("shop.Rules\$Late@90", "Late", 7)))
        assertEquals("a class made by new", listOf("Late"), parts(FlowStep(MethodNode("shop.Rules\$Late@90#Late()", "new Late", null, null), null, emptyList())))
        assertEquals("no line known", listOf("Late (shop)", "Late (Rules)"), parts(ok("shop.Late", "Late", 3), ok("shop.Rules\$Late@90", "Late", null)))
    }

    /** Copy as Mermaid: one part is plain Mermaid text (Flow Lens takes it as is); parts become Markdown, a block each. */
    fun testCopiedSequenceTextIsPlainForOnePartAndMarkdownForSeveral() {
        val one = MermaidGenerator.sequence(demoFlows().first())
        assertEquals(one.single().source, MermaidText.sequence(one))

        val chain = step("A", "a", null, step("B", "b", null, step("C", "c", null, step("D", "d", null, step("E", "e", null, step("F", "f"))))))
        val parts = MermaidGenerator.sequence(Flow(EntryPoint(EntryPointKind.HTTP, "POST /x"), chain))
        assertEquals(
            "### POST /x · part 1 of 2\n\n```mermaid\n${parts[0].source}\n```\n\n### POST /x · part 2 of 2\n\n```mermaid\n${parts[1].source}\n```\n",
            MermaidText.sequence(parts),
        )
    }

    /** Quotes, # and ; mean something to Mermaid, and < > to HTML labels: they are written as Mermaid's entity codes. */
    fun testLabelsAreEscaped() {
        val flow = Flow(EntryPoint(EntryPointKind.KAFKA, "Kafka \"orders#v2\";now <b>"), step("X", "run", ChangeKind.ADDED, step("Y", "go")))
        val chart = MermaidGenerator.flowchart(flow).source
        assertTrue(chart, """  ep(["Kafka #quot;orders#35;v2#quot;#59;now #lt;b#gt;"])""" in chart.lines())
        val sequence = MermaidGenerator.sequence(flow).single().source
        assertTrue(sequence, """    c->>p1: Kafka #quot;orders#35;v2#quot;#59;now #lt;b#gt; → run · Added""" in sequence.lines())
    }

    // ---- phase 7d: conditions on the arrows ----

    private fun FlowStep.under(vararg calls: List<Condition>) = copy(under = calls.toList())

    private fun on(vararg conditions: String) = conditions.map { Condition(it) }

    private fun arrows(diagram: Diagram) = diagram.source.lines().map(String::trim).filter { "->" in it }

    /**
     * Phase 7j: Mermaid draws nothing but an error above 500 arrows or 50,000 characters. The ways to a change come first,
     * then what is nearest the entry point; the rest is counted.
     */
    fun testAFlowTooBigForMermaidIsCutAndSaysSo() {
        val far = step("Far", "far", null, step("Deep", "deep", ChangeKind.MODIFIED))
        val wide = (1..600).map { step("C$it", "m$it") }
        val diagram = MermaidGenerator.flowchart(flowOf(*(wide + far).toTypedArray()))
        val arrows = diagram.source.lines().filter { "-->" in it }
        assertEquals(MermaidGenerator.MAX_ARROWS, arrows.size)
        assertTrue(diagram.targets.values.any { it.display == "Deep.deep" })
        assertTrue(diagram.source, "  more[\"113 more calls aren't drawn:<br>a diagram holds 490 arrows\"]" in diagram.source.lines())

        val long = (1..400).map { step("C$it", "m$it" + "x".repeat(200)) }
        val text = MermaidGenerator.flowchart(flowOf(*long.toTypedArray())).source
        assertTrue("${text.length}", text.length <= MermaidGenerator.MAX_TEXT)
        val drawn = text.lines().count { "-->" in it } - 1
        assertTrue(text, "${400 - drawn} more calls aren't drawn" in text)

        // Quiet case: one that just fits is drawn whole
        val whole = MermaidGenerator.flowchart(flowOf(*wide.take(489).toTypedArray())).source
        assertEquals(490, whole.lines().count { "-->" in it })
        assertFalse("more[" in whole)
    }

    private fun flowOf(vararg called: FlowStep) = Flow(EntryPoint(EntryPointKind.HTTP, "GET /x"), step("A", "a", null, *called))

    fun testAnArrowSaysWhenItsCallRuns() {
        val flow = flowOf(step("B", "b").under(on("if n > 1")), step("C", "c").under(on()), step("D", "d"))
        val diagram = MermaidGenerator.flowchart(flow)
        assertEquals(listOf("ep --> n1", "n1 -->|\"if n #gt; 1\"| n2", "n1 --> n3", "n1 --> n4"), arrows(diagram))
        assertEquals(mapOf("L_n1_n2_0" to "if n > 1"), diagram.tips)

        val off = MermaidGenerator.flowchart(flow, conditions = false)
        assertEquals(listOf("ep --> n1", "n1 --> n2", "n1 --> n3", "n1 --> n4"), arrows(off))
        assertEquals(emptyMap<String, String>(), off.tips)
    }

    /** Mermaid numbers the arrows between two boxes 0, 2, 3; the hover text hangs on that name. */
    fun testCallsUnderDifferentConditionsStayApart() {
        val diagram = MermaidGenerator.flowchart(flowOf(step("B", "b").under(on(), on("if n"), on("unless n"))))
        assertEquals(listOf("ep --> n1", "n1 --> n2", "n1 -->|\"if n\"| n2", "n1 -->|\"unless n\"| n2"), arrows(diagram))
        assertEquals(mapOf("L_n1_n2_2" to "if n", "L_n1_n2_3" to "unless n"), diagram.tips)
    }

    /** A method called in many cases would fill a big diagram with arrows side by side: they share one, which lists them on hover. */
    fun testMoreThanThreeDifferentConditionsShareOneArrow() {
        val diagram = MermaidGenerator.flowchart(flowOf(step("B", "b").under(on("case 1"), on("for each i in x", "case 2"), on("case 3"), on())))
        assertEquals(listOf("ep --> n1", "n1 -->|\"4 different conditions\"| n2"), arrows(diagram))
        assertEquals(mapOf("L_n1_n2_0" to "case 1\nfor each i in x › case 2\ncase 3\nalways"), diagram.tips)
    }

    /** One method drawn from two places still has one arrow for one call; the grey arrows keep their grey. */
    fun testTheGreyArrowsAreCountedAfterTheLabelledOnes() {
        val gone = RemovedCall(method("Cache", "clear"), deleted = false)
        val b = step("B", "b").under(on("if n"), on("unless n"))
        val flow = Flow(EntryPoint(EntryPointKind.HTTP, "GET /x"), step("A", "a", ChangeKind.MODIFIED, b).copy(removed = listOf(gone)))
        val source = MermaidGenerator.flowchart(flow).source
        assertTrue(source, "  n1 -.->|no longer| n3\n  linkStyle 3 stroke:#8C959F" in source)
    }

    /** The repository's code in a label: nothing in it may end the label, draw a formula or an icon, or break a line. */
    fun testAConditionsTextIsSafeInALabel() {
        val diagram = MermaidGenerator.flowchart(flowOf(step("B", "b").under(on("if s == \"\\n\$\$&lt;%%:fa-x\""))))
        assertEquals("n1 -->|\"if s == #quot;#92;n#36;#36;#amp;lt#59;#37;#37;#58;fa-x#quot;\"| n2", arrows(diagram)[1])
        assertEquals("the hover text is as written", "if s == \"\\n\$\$&lt;%%:fa-x\"", diagram.tips.values.single())
    }

    /** At most two or three short lines, broken where code may break, never by Mermaid. */
    fun testALongLabelIsBrokenIntoLines() {
        val label = "for each item in items › if item.getPrice() != 0"
        val text = arrows(MermaidGenerator.flowchart(flowOf(step("B", "b").under(on("for each item in items", "if item.getPrice() != 0")))))[1]
        val lines = text.substringAfter("|\"").substringBefore("\"|").split("<br>")
        assertEquals(label, lines.joinToString(" "))
        assertEquals("$lines", 2, lines.size)
        assertTrue("$lines", lines.all { BlockLabels.width(it) * 14 / 16 <= 170 })
    }

    /** An interface method drawn as its only implementation keeps the condition of the call. */
    fun testAMergedInterfaceMethodKeepsTheCondition() {
        val declared = step("Members", "list", ChangeKind.MODIFIED).under(on("if n"))
        val implementation = step("MembersImpl", "list", ChangeKind.MODIFIED)
        val flow = Flow(EntryPoint(EntryPointKind.HTTP, "GET /x"), step("A", "a", null, declared, step("B", "b", null, implementation)), mapOf(declared.method.key to implementation.method.key))
        assertEquals("n1 -->|\"if n\"| n2", arrows(MermaidGenerator.flowchart(flow))[1])
    }

    // ---- phase 4e-2: calls no longer made ----

    private val handleEscapes = RemovedCall(MethodNode("shop.ParameterUtils#handleEscapes(String)", "ParameterUtils.handleEscapes", null, null), deleted = true)

    /**
     * `UsersController.list` no longer calls `ParameterUtils.handleEscapes` (deleted), `Audit.record` (still called, by
     * `UserService.find`) and `Cache.clear` (called by nothing else here), and a removed getter, hidden as a simple call.
     */
    private fun removedCallsFlow(): Flow {
        val record = step("Audit", "record")
        val find = step("UserService", "find", ChangeKind.MODIFIED, record).copy(newCall = true)
        val getter = RemovedCall(method("Audit", "getName").copy(trivial = true), deleted = false)
        val list = step("UsersController", "list", ChangeKind.MODIFIED, find).copy(
            removed = listOf(handleEscapes, RemovedCall(record.method, false), RemovedCall(method("Cache", "clear"), false), getter),
        )
        return Flow(EntryPoint(EntryPointKind.HTTP, "GET /users"), list)
    }

    /**
     * A call no longer made is a dashed grey arrow labelled "no longer"; its box is the method's own when the flow still
     * reaches it, Deleted when the branch deleted it, and grey and dashed, "no longer called", otherwise.
     *
     * The arrow sets no label colour: the label sits on the theme's own background, dark in Flow Lens's dark theme, where
     * a grey label text was unreadable (runIde on #18919, 20 Dec 2026).
     */
    fun testAFlowchartDrawsACallNoLongerMadeAsADashedGreyArrow() {
        val diagram = MermaidGenerator.flowchart(removedCallsFlow())
        assertEquals(
            """
            flowchart TD
              ep(["GET /users"])
              n1["UsersController.list<br>Modified"]
              n2["UserService.find<br>Modified"]
              n3["Audit.record"]
              n4["ParameterUtils.handleEscapes<br>Deleted"]
              n5["Cache.clear<br>no longer called"]
              ep --> n1
              n1 --> n2
              n2 --> n3
              n1 -.->|no longer| n4
              n1 -.->|no longer| n3
              n1 -.->|no longer| n5
              linkStyle 3,4,5 stroke:#8C959F
              classDef modified fill:#FFEFD1,stroke:#C98500,color:#3D2A00
              classDef deleted fill:#E9E9E9,stroke:#7A7A7A,color:#333333,stroke-dasharray:2 2
              classDef unchanged fill:#F6F8FA,stroke:#8C959F,color:#24292F
              classDef removed fill:#FFFFFF,stroke:#8C959F,color:#57606A,stroke-dasharray:6 4
              class n1,n2 modified
              class n4 deleted
              class ep,n3 unchanged
              class n5 removed
            """.trimIndent(),
            diagram.source,
        )
        assertEquals("ParameterUtils.handleEscapes", diagram.targets.getValue("n4").display)
        assertEquals("Cache.clear", diagram.targets.getValue("n5").display)

        val withSimpleCalls = MermaidGenerator.flowchart(removedCallsFlow(), showSimpleCalls = true).source
        assertTrue(withSimpleCalls, "  n6[\"Audit.getName<br>no longer called\"]" in withSimpleCalls.lines())
        assertTrue(withSimpleCalls, "  linkStyle 3,4,5,6 stroke:#8C959F" in withSimpleCalls.lines())
    }

    /** In a sequence diagram it is a grey note beside the caller, after the message into it: not a numbered message. */
    fun testASequenceNotesACallNoLongerMadeWithoutNumberingIt() {
        val part = MermaidGenerator.sequence(removedCallsFlow()).single()
        assertEquals(
            """
            sequenceDiagram
              autonumber
              actor c as Client
              participant p1 as UsersController
              participant p2 as UserService
              participant p3 as Audit
              rect rgba(201, 133, 0, 0.18)
                c->>p1: GET /users → list · Modified
              end
              rect rgba(122, 122, 122, 0.16)
                Note right of p1: no longer calls ParameterUtils.handleEscapes (deleted), Audit.record, Cache.clear
              end
              rect rgba(201, 133, 0, 0.18)
                p1->>p2: find · Modified
              end
              p2->>p3: record
            """.trimIndent(),
            part.source,
        )
        assertEquals(listOf("c", "p1", "p2", "p3", "m1", "m2", "m3"), part.targets.keys.toList())
    }

    /** A split diagram numbers on from the part before; a note never counts as a message. */
    fun testANoteDoesNotMoveTheNumbersOfASplitSequence() {
        val flow = removedCallsFlow()
        val parts = MermaidGenerator.sequence(flow, maxParticipants = 2)
        assertEquals(listOf("  autonumber", "  autonumber 2", "  autonumber 3"), parts.map { it.source.lines()[1] })
        assertTrue(parts[0].source, parts[0].source.lines().any { it.trim().startsWith("Note right of p1: no longer calls") })
    }

    // ---- phase 4f-2b: SQL steps ----

    private val xmlPath = "C:/repo/src/main/resources/mapper/OrderMapper.xml"

    /** A statement of `OrderMapper.xml` as 4f-2a's flows make it: keyed `<namespace>#sql:<id>`, opening its line. */
    private fun statement(tag: String, id: String, line: Int, path: String? = xmlPath) =
        MethodNode("shop.OrderMapper#sql:$id", "OrderMapper: $tag $id", path, line, sql = true)

    /**
     * GET /orders/open: the DAO calls `OrderMapper.findOpen`, whose unchanged statement includes the changed fragment
     * `columns`, and `OrderMapper.markPaid`, whose statement changed.
     */
    private fun sqlFlow(path: String? = xmlPath): Flow {
        val columns = FlowStep(statement("sql", "columns", 1, path), ChangeKind.MODIFIED, emptyList())
        val findOpen = step("OrderMapper", "findOpen", null, FlowStep(statement("select", "findOpen", 3, path), null, listOf(columns)))
        val markPaid = step("OrderMapper", "markPaid", null, FlowStep(statement("update", "markPaid", 7, path), ChangeKind.MODIFIED, emptyList()))
        return Flow(EntryPoint(EntryPointKind.HTTP, "GET /orders/open"), step("OrderController", "open", null, step("OrderDao", "open", null, findOpen, markPaid)))
    }

    /** An SQL step is a cylinder, coloured by its change like any box; the statement that only includes the change is one too. */
    fun testAnSqlStepIsACylinderColouredByItsChange() {
        val diagram = MermaidGenerator.flowchart(sqlFlow())
        assertEquals(
            """
            flowchart TD
              ep(["GET /orders/open"])
              n1["OrderController.open"]
              n2["OrderDao.open"]
              n3["OrderMapper.findOpen"]
              n4[("OrderMapper: select findOpen")]
              n5[("OrderMapper: sql columns<br>Modified")]
              n6["OrderMapper.markPaid"]
              n7[("OrderMapper: update markPaid<br>Modified")]
              ep --> n1
              n1 --> n2
              n2 --> n3
              n3 --> n4
              n4 --> n5
              n2 --> n6
              n6 --> n7
              classDef modified fill:#FFEFD1,stroke:#C98500,color:#3D2A00
              classDef unchanged fill:#F6F8FA,stroke:#8C959F,color:#24292F
              class n5,n7 modified
              class ep,n1,n2,n3,n4,n6 unchanged
            """.trimIndent(),
            diagram.source,
        )
        assertEquals(xmlPath, diagram.targets.getValue("n7").filePath)
        assertEquals(7, diagram.targets.getValue("n7").line)
    }

    /**
     * Phase 4f rule 4: a mapper XML statement is a message to a participant of its own, named by the XML file; a fragment
     * the statement includes is a message from that file to itself. The participant opens its first statement in the part.
     */
    fun testASequenceGivesTheMapperXmlFileAParticipantOfItsOwn() {
        val part = MermaidGenerator.sequence(sqlFlow()).single()
        assertEquals(
            """
            sequenceDiagram
              autonumber
              actor c as Client
              participant p1 as OrderController
              participant p2 as OrderDao
              participant p3 as OrderMapper
              participant p4 as OrderMapper.xml
              c->>p1: GET /orders/open → open
              p1->>p2: open
              p2->>p3: findOpen
              p3->>p4: select findOpen
              rect rgba(201, 133, 0, 0.18)
                p4->>p4: sql columns · Modified
              end
              p2->>p3: markPaid
              rect rgba(201, 133, 0, 0.18)
                p3->>p4: update markPaid · Modified
              end
            """.trimIndent(),
            part.source,
        )
        assertEquals("OrderMapper: select findOpen", part.targets.getValue("p4").display)
        assertEquals(xmlPath, part.targets.getValue("p4").filePath)
        assertEquals(3, part.targets.getValue("p4").line)
        assertEquals("OrderMapper: update markPaid", part.targets.getValue("m7").display)

        val noPath = MermaidGenerator.sequence(sqlFlow(path = null)).single().source
        assertTrue("without the file's path, the namespace's class names it: $noPath", "  participant p4 as OrderMapper.xml" in noPath.lines())
    }

    /** A mapper method written with `@Select` is a cylinder too, but its message stays on its interface, marked SQL. */
    fun testAnAnnotatedMapperMethodStaysOnItsInterfaceMarkedSql() {
        val findBig = FlowStep(method("OrderMapper", "findBig").copy(sql = true), ChangeKind.MODIFIED, emptyList())
        val countAll = FlowStep(method("OrderMapper", "countAll").copy(sql = true), null, emptyList())
        val flow = Flow(EntryPoint(EntryPointKind.HTTP, "GET /orders/big"), step("OrderController", "big", null, step("OrderDao", "big", null, findBig, countAll)))

        val chart = MermaidGenerator.flowchart(flow).source.lines()
        assertTrue(chart.toString(), """  n3[("OrderMapper.findBig<br>Modified")]""" in chart)
        assertTrue(chart.toString(), """  n4[("OrderMapper.countAll")]""" in chart)

        val sequence = MermaidGenerator.sequence(flow).single().source
        assertEquals(
            """
            sequenceDiagram
              autonumber
              actor c as Client
              participant p1 as OrderController
              participant p2 as OrderDao
              participant p3 as OrderMapper
              c->>p1: GET /orders/big → big
              p1->>p2: big
              rect rgba(201, 133, 0, 0.18)
                p2->>p3: findBig · Modified · SQL
              end
              p2->>p3: countAll · SQL
            """.trimIndent(),
            sequence,
        )
    }

    /** The legend names the cylinder, in the unchanged box's colours: it says what the shape means, not a change. */
    fun testTheLegendEndsWithTheSqlCylinder() {
        val sql = MermaidGenerator.LEGEND.last()
        assertEquals("SQL statement", sql.label)
        assertEquals(LegendShape.CYLINDER, sql.shape)
        val unchanged = MermaidGenerator.LEGEND.single { it.label == "Unchanged" }
        assertEquals(unchanged.fill to unchanged.stroke, sql.fill to sql.stroke)
        assertEquals("every colour is a box", listOf(LegendShape.BOX), MermaidGenerator.LEGEND.dropLast(1).map { it.shape }.distinct())
    }

    // ---- phase 4i-3: an interface method drawn with its only implementation ----

    private val membersList = MethodNode("shop.Members#list()", "Members.list", "/src/shop/Members.java", 3)

    /**
     * Seen on #18830's GET /worker-groups: the added `WorkerGroupService.queryWorkerGroupMemberships` was a box of its own
     * beside `WorkerGroupServiceImpl.queryWorkerGroupMemberships`, the code that runs. Here `MembersImpl.page` calls
     * `MembersImpl.list` (Added), and the interface method `Members.list` (Added too) sits beside it.
     */
    private fun interfaceFlow(declaredChange: ChangeKind? = ChangeKind.ADDED, implChange: ChangeKind? = ChangeKind.ADDED): Flow {
        val impl = step("MembersImpl", "list", implChange, step("Store", "load"))
        val declared = FlowStep(membersList, declaredChange, emptyList())
        val page = step("MembersImpl", "page", ChangeKind.MODIFIED, impl, declared)
        return Flow(EntryPoint(EntryPointKind.HTTP, "GET /members"), step("Api", "page", null, page), mapOf(membersList.key to "shop.MembersImpl#list()"))
    }

    /**
     * One box: the implementation's name and change, then a line for the interface's change. The box opens the
     * implementation; the caret in the interface method lights it too.
     */
    fun testAnInterfaceMethodIsDrawnInItsOnlyImplementationsBox() {
        val diagram = MermaidGenerator.flowchart(interfaceFlow())
        assertEquals(
            """
            flowchart TD
              ep(["GET /members"])
              n1["Api.page"]
              n2["MembersImpl.page<br>Modified"]
              n3["MembersImpl.list<br>Added<br>declared in Members: Added"]
              n4["Store.load"]
              ep --> n1
              n1 --> n2
              n2 --> n3
              n3 --> n4
              classDef added fill:#DCF3E2,stroke:#2E9E4F,color:#12361E
              classDef modified fill:#FFEFD1,stroke:#C98500,color:#3D2A00
              classDef unchanged fill:#F6F8FA,stroke:#8C959F,color:#24292F
              class n3 added
              class n2 modified
              class ep,n1,n4 unchanged
            """.trimIndent(),
            diagram.source,
        )
        assertEquals("MembersImpl.list", diagram.targets.getValue("n3").display)
        assertEquals(mapOf(membersList.key to "shop.MembersImpl#list()"), diagram.aliases)
        assertEquals(DiagramSelection.Box("n3"), DiagramBridge.selection(diagram, membersList.key))
    }

    /** The sequence diagram: no message to `Members`, which drops out as a participant; one message says both changes. */
    fun testASequenceSendsOneMessageForAnInterfaceMethodAndItsImplementation() {
        val part = MermaidGenerator.sequence(interfaceFlow()).single()
        assertEquals(
            """
            sequenceDiagram
              autonumber
              actor c as Client
              participant p1 as Api
              participant p2 as MembersImpl
              participant p3 as Store
              c->>p1: GET /members → page
              rect rgba(201, 133, 0, 0.18)
                p1->>p2: page · Modified
              end
              rect rgba(46, 158, 79, 0.16)
                p2->>p2: list · Added · declared in Members: Added
              end
              p2->>p3: load
            """.trimIndent(),
            part.source,
        )
        assertEquals(listOf("m1 → Api.page", "m2 → MembersImpl.page", "m3 → MembersImpl.list", "m4 → Store.load"), part.targets.filterKeys { it.startsWith("m") }.map { (id, m) -> "$id → ${m.display}" })
        assertEquals(DiagramSelection.Message(3), DiagramBridge.selection(part, membersList.key))
    }

    /**
     * Where the interface method is called and its implementation is drawn elsewhere on the flow, the call goes to the
     * implementation's box. An unchanged implementation takes the interface's colour, its change said on its own line.
     */
    fun testAnInterfaceCallElsewhereOnTheFlowIsAnArrowToTheImplementation() {
        val impl = step("MembersImpl", "list", null)
        val declared = FlowStep(membersList, ChangeKind.MODIFIED, emptyList())
        val root = step("Api", "page", null, step("Jobs", "run", ChangeKind.MODIFIED, impl), step("Audit", "log", ChangeKind.MODIFIED, declared))
        val flow = Flow(EntryPoint(EntryPointKind.HTTP, "GET /members"), root, mapOf(membersList.key to "shop.MembersImpl#list()"))
        val chart = MermaidGenerator.flowchart(flow).source.lines().map(String::trim)
        assertEquals(
            listOf("n3[\"MembersImpl.list<br>declared in Members: Modified\"]", "n2 --> n3", "n4 --> n3", "class n2,n3,n4 modified"),
            chart.filter { "n3" in it },
        )
        assertFalse(chart.toString(), chart.any { "Members.list" in it })
        val messages = MermaidGenerator.sequence(flow).flatMap { it.source.lines() }.map(String::trim).filter { "->>" in it }
        assertEquals(listOf("c->>p1: GET /members → page", "p1->>p2: run · Modified", "p2->>p3: list · declared in Members: Modified", "p1->>p4: log · Modified", "p4->>p3: list · declared in Members: Modified"), messages)
    }

    /**
     * A call no longer made to an interface method drawn in its implementation's box is a dashed arrow to that box: the
     * method is still on the diagram, so it is not a "no longer called" box of its own.
     */
    fun testACallNoLongerMadeToAMergedInterfaceMethodGoesToTheImplementationsBox() {
        val flow = interfaceFlow(declaredChange = ChangeKind.MODIFIED).let { it.copy(root = it.root.copy(removed = listOf(RemovedCall(membersList, false)))) }
        val chart = MermaidGenerator.flowchart(flow).source.lines().map(String::trim)
        assertTrue(chart.toString(), "n1 -.->|no longer| n3" in chart)
        assertTrue(chart.toString(), """n3["MembersImpl.list<br>Added<br>declared in Members: Modified"]""" in chart)
        assertEquals("ep, Api.page, MembersImpl.page, MembersImpl.list, Store.load", 5, chart.count { Regex("""^(ep|n\d+)[\[(]""").containsMatchIn(it) })
        assertFalse(chart.toString(), chart.any { "no longer called" in it })
    }

    /** Quiet cases: with its implementation not on the flow, or no implementation given, the interface keeps its box. */
    fun testAnInterfaceMethodWhoseImplementationIsNotDrawnKeepsItsBox() {
        val declared = FlowStep(membersList, ChangeKind.ADDED, emptyList())
        val root = step("Api", "page", null, step("MembersImpl", "page", ChangeKind.MODIFIED, declared))
        val elsewhere = Flow(EntryPoint(EntryPointKind.HTTP, "GET /members"), root, mapOf(membersList.key to "shop.MembersImpl#list()"))
        val none = Flow(EntryPoint(EntryPointKind.HTTP, "GET /members"), interfaceFlow().root)
        for (flow in listOf(elsewhere, none)) {
            val chart = MermaidGenerator.flowchart(flow)
            assertTrue(chart.source, chart.source.lines().any { it.trim().endsWith("[\"Members.list<br>Added\"]") })
            assertFalse(chart.source, "declared in" in chart.source)
            assertEquals(emptyMap<String, String>(), chart.aliases)
            assertTrue(MermaidGenerator.sequence(flow).any { part -> part.source.lines().any { it.trim() == "participant p3 as Members" || it.trim() == "participant p4 as Members" } })
        }
    }

    // ---- phase 4i-3: "Changed paths only" ----

    /**
     * `Svc.a` (Modified) calls a leaf `Helper.x`, a new call `Helper.y` that calls `Util.z`, and `Mid.m`, which leads to
     * `Deep.d` (Added); `Api.run` also logs. Only the paths to a change stay, and the new call without what it calls.
     */
    private fun bigFlow(): Flow {
        val a = step(
            "Svc", "a", ChangeKind.MODIFIED,
            step("Helper", "x"),
            step("Helper", "y", null, step("Util", "z")).copy(newCall = true),
            step("Mid", "m", null, step("Deep", "d", ChangeKind.ADDED)),
        )
        return Flow(EntryPoint(EntryPointKind.HTTP, "GET /big"), step("Api", "run", null, a, step("Log", "info")))
    }

    fun testChangedPathsOnlyKeepsThePathsThatEndInAChange() {
        val chart = MermaidGenerator.flowchart(bigFlow(), changedPathsOnly = true).source.lines().map(String::trim)
        assertEquals(
            listOf("ep([\"GET /big\"])", "n1[\"Api.run\"]", "n2[\"Svc.a<br>Modified\"]", "n3[\"Helper.y\"]", "n4[\"Mid.m\"]", "n5[\"Deep.d<br>Added\"]"),
            chart.filter { it.startsWith("ep(") || it.matches(Regex("""n\d+\[.*""")) },
        )
        assertEquals(listOf("ep --> n1", "n1 --> n2", "n2 --> n3", "n2 --> n4", "n4 --> n5"), chart.filter { "-->" in it })

        val messages = MermaidGenerator.sequence(bigFlow(), changedPathsOnly = true).flatMap { it.source.lines() }.map(String::trim).filter { "->>" in it }
        assertEquals(5, messages.size)
        assertEquals(listOf("GET /big → run", "a · Modified", "y", "m", "d · Added"), messages.map { it.substringAfter(": ") })

        // Off, everything is drawn as before
        assertEquals(9, MermaidGenerator.flowchart(bigFlow()).source.lines().count { it.trim().matches(Regex("""(ep|n\d+)[\[(].*""")) })
    }

    /**
     * Calls no longer made stay with their dashed arrows, and their boxes look as in the whole flow: `Audit.record`, still
     * called (by `UserService.find`, an unchanged call left out here), is a plain box, not "no longer called".
     */
    fun testChangedPathsOnlyKeepsTheCallsNoLongerMadeAsTheWholeFlowDrawsThem() {
        val diagram = MermaidGenerator.flowchart(removedCallsFlow(), changedPathsOnly = true)
        assertEquals(
            """
            flowchart TD
              ep(["GET /users"])
              n1["UsersController.list<br>Modified"]
              n2["UserService.find<br>Modified"]
              n3["ParameterUtils.handleEscapes<br>Deleted"]
              n4["Audit.record"]
              n5["Cache.clear<br>no longer called"]
              ep --> n1
              n1 --> n2
              n1 -.->|no longer| n3
              n1 -.->|no longer| n4
              n1 -.->|no longer| n5
              linkStyle 2,3,4 stroke:#8C959F
              classDef modified fill:#FFEFD1,stroke:#C98500,color:#3D2A00
              classDef deleted fill:#E9E9E9,stroke:#7A7A7A,color:#333333,stroke-dasharray:2 2
              classDef unchanged fill:#F6F8FA,stroke:#8C959F,color:#24292F
              classDef removed fill:#FFFFFF,stroke:#8C959F,color:#57606A,stroke-dasharray:6 4
              class n1,n2 modified
              class n3 deleted
              class ep,n4 unchanged
              class n5 removed
            """.trimIndent(),
            diagram.source,
        )
        val notes = MermaidGenerator.sequence(removedCallsFlow(), changedPathsOnly = true).flatMap { it.source.lines() }.filter { "Note right" in it }
        assertEquals(1, notes.size)
    }

    /**
     * Phase 6b: a mapping written on an interface. The flow starts at the controller's method and has the interface's
     * method under it: one box and one message, with no arrow from the box to itself.
     */
    fun testAnInterfaceMethodUnderItsOwnImplementationIsDrawnInThatBox() {
        val declared = FlowStep(membersList, ChangeKind.ADDED, emptyList())
        val root = step("MembersImpl", "list", ChangeKind.ADDED, step("Store", "load"), declared)
        val flow = Flow(EntryPoint(EntryPointKind.HTTP, "GET /members"), root, mapOf(membersList.key to "shop.MembersImpl#list()"))
        val chart = MermaidGenerator.flowchart(flow).source.lines().map(String::trim)
        assertEquals(
            listOf("""ep(["GET /members"])""", """n1["MembersImpl.list<br>Added<br>declared in Members: Added"]""", """n2["Store.load"]""", "ep --> n1", "n1 --> n2"),
            chart.drop(1).takeWhile { !it.startsWith("classDef") },
        )
        val messages = MermaidGenerator.sequence(flow).flatMap { it.source.lines() }.map(String::trim).filter { "->>" in it }
        assertEquals(listOf("c->>p1: GET /members → list · Added · declared in Members: Added", "p1->>p2: load"), messages)
    }

    /** An address with a line break in it, as an annotation can hold one, must not start a line of its own in the drawing. */
    fun testALineBreakInANameStartsNoNewLineOfTheDiagram() {
        val label = "GET /a\nclick ep href \"https://evil.example\"\r\n\u2028participant evil"
        val flow = demoFlows().first().copy(entryPoint = EntryPoint(EntryPointKind.HTTP, label))
        for (source in MermaidGenerator.sequence(flow).map { it.source } + MermaidGenerator.flowchart(flow).source) {
            assertTrue(source, "evil.example" in source)
            assertEquals(source, emptyList<String>(), source.lines().filter { it.startsWith("click") || it.startsWith("participant evil") })
        }
    }
}
