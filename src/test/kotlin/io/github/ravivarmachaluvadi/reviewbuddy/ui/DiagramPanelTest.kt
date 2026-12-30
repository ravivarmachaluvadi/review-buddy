package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.google.gson.JsonParser
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramBridge
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramKind
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.MermaidGenerator
import io.github.ravivarmachaluvadi.reviewbuddy.graph.DemoShop
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EffortScore
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPoint
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPointKind
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Flow
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowMap
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowStep
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MethodNode
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingSection
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import java.awt.Component
import java.awt.Rectangle
import java.awt.datatransfer.DataFlavor
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JComboBox
import javax.swing.SwingUtilities

/**
 * The Diagram tab without JCEF (the IDE's built-in browser), which is what a headless test IDE has: the tab shows the
 * Mermaid text, copies it, and opens it in the system browser. The same panel picks the flow, the kind and the part.
 */
class DiagramPanelTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private lateinit var model: BranchReviewModel
    private lateinit var panel: DiagramPanel
    private val opened = ArrayList<Path>()

    override fun setUp() {
        super.setUp()
        model = BranchReviewModel(project)
        Disposer.register(testRootDisposable, model)
        model.showSimpleCalls = false // remembered per project, and light tests share one project
        panel = DiagramPanel(project, model, jcefSupported = false, browse = { opened.add(it) })
        Disposer.register(testRootDisposable, panel)
        panel.changedPathsOnly = false // remembered per project too
    }

    private fun demo(): ReviewSnapshot.Ready {
        val map = DemoShop.changeMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED)
        return ReviewSnapshot.Ready(Path.of("/demo"), map, FlowBuilder(project).build(map))
    }

    fun testWithoutJcefTheTabShowsTheMermaidTextOfTheFirstFlow() {
        val ready = demo()
        panel.show(ready)
        assertTrue(panel.isFallback)
        assertTrue(panel.fallbackNote, "JCEF" in panel.fallbackNote)
        assertEquals(listOf("POST /orders", "GET /orders/{id}/total"), panel.flowTitles)
        assertEquals(MermaidGenerator.flowchart(ready.flows!!.flows[0]).source, panel.shownSource)
        // The text and its note are really in sight, not behind another card of the tab (phase 4j-1)
        val text = UIUtil.findComponentOfType(panel, JBTextArea::class.java)!!
        assertEquals(panel.shownSource, text.text)
        assertTrue(generateSequence<Component>(text) { it.parent }.takeWhile { it !== panel }.all { it.isVisible })
        val note = UIUtil.findComponentsOfType(panel, JBLabel::class.java).single { "JCEF" in it.text.orEmpty() }
        assertTrue(generateSequence<Component>(note) { it.parent }.takeWhile { it !== panel }.all { it.isVisible })
    }

    /**
     * One line under the pickers says what the colours mean. On #18919 an unchanged box had Flow Lens's own red border,
     * close to "Signature changed" red. Each swatch must be the colour the diagram really uses: read from its classDef.
     */
    fun testTheLegendNamesEveryColourTheDiagramUses() {
        assertFalse("nothing drawn yet", panel.legendVisible)
        val ready = demo()
        panel.show(ready)
        assertTrue(panel.legendVisible)
        assertEquals(listOf("Added", "Modified", "Signature changed", "Deleted", "Outside the project", "Unchanged", "No longer called", "SQL statement"), panel.legend.map { it.label })
        assertTrue("its box is dashed, as its arrow is", panel.legend.single { it.label == "No longer called" }.dashed)

        val defs = (MermaidGenerator.flowchart(ready.flows!!.flows[0]).source + "\n" + MermaidGenerator.flowchart(ready.flows!!.flows[1]).source)
            .lines().map(String::trim).filter { it.startsWith("classDef ") }
            .associate { line -> line.split(' ')[1] to line.substringAfter(' ').substringAfter(' ') }
        val drawn = listOf("Added" to "added", "Modified" to "modified", "Signature changed" to "signature", "Outside the project" to "outside", "Unchanged" to "unchanged")
        for ((label, style) in drawn) {
            val swatch = panel.legend.single { it.label == label }
            val def = defs[style] ?: error("the demo flows draw no $style box: $defs")
            assertEquals(label, def.substringAfter("fill:").take(7).lowercase(), swatch.fill.lowercase())
            assertEquals(label, def.substringAfter("stroke:").take(7).lowercase(), swatch.stroke.lowercase())
        }

        panel.show(ReviewSnapshot.Comparing)
        assertFalse("no diagram, no legend", panel.legendVisible)
    }

    /**
     * Phase 4f-2b: the "SQL statement" swatch is a small cylinder, so its top corners stay empty, where a colour's box
     * paints its border.
     */
    fun testTheSqlStatementSwatchIsACylinder() {
        fun corners(label: String): List<Int> {
            val icon = DiagramPanel.Swatch(panel.legend.single { it.label == label })
            val image = BufferedImage(icon.iconWidth, icon.iconHeight, BufferedImage.TYPE_INT_ARGB)
            val g = image.createGraphics()
            try {
                icon.paintIcon(null, g, 0, 0)
            } finally {
                g.dispose()
            }
            return listOf(image.getRGB(0, 0), image.getRGB(icon.iconWidth - 1, 0)).map { it ushr 24 }
        }
        assertEquals("a box's corners are painted", listOf(255, 255), corners("Unchanged"))
        assertEquals("a cylinder's top corners are not", listOf(0, 0), corners("SQL statement"))
    }

    fun testTheSequenceSwitchShowsTheSequenceDiagram() {
        val ready = demo()
        panel.show(ready)
        panel.kind = DiagramKind.SEQUENCE
        assertEquals(listOf("POST /orders"), panel.partTitles)
        assertEquals(MermaidGenerator.sequence(ready.flows!!.flows[0]).single().source, panel.shownSource)
    }

    /** Seven participants with the Client: the sequence comes in two parts, and the part picker shows either. */
    fun testASplitSequenceShowsOnePartAtATime() {
        val ready = demo()
        fun step(cls: String, vararg children: FlowStep) =
            FlowStep(MethodNode("shop.$cls#run()", "$cls.run", "/src/shop/$cls.java", 3), null, children.toList())
        val wide = Flow(EntryPoint(EntryPointKind.HTTP, "POST /x"), step("A", step("B", step("C", step("D", step("E", step("F")))))))
        panel.show(ready.copy(flows = FlowMap(listOf(wide), emptyList(), EffortScore(1, 0.0, ""))))
        panel.kind = DiagramKind.SEQUENCE
        val parts = MermaidGenerator.sequence(wide)
        assertEquals(listOf("POST /x · part 1 of 2", "POST /x · part 2 of 2"), panel.partTitles)
        assertEquals(parts[0].source, panel.shownSource)
        panel.part = 1
        assertEquals(parts[1].source, panel.shownSource)
        panel.kind = DiagramKind.FLOWCHART
        assertEquals(listOf("POST /x"), panel.partTitles)
        assertEquals(MermaidGenerator.flowchart(wide).source, panel.shownSource)
    }

    /** What draws at once, right after another flow was picked, starts that flow at its part 1, not at the part shown before (phase 7l). */
    fun testAFlowJustPickedStartsAtItsFirstPart() {
        showWideSequence(another = "POST /y")
        panel.part = 1
        (panel.pickers.first() as JComboBox<*>).selectedIndex = 1
        model.showSimpleCalls = !model.showSimpleCalls
        assertEquals("POST /y · part 1 of 2", panel.partTitles[panel.part])
    }

    fun testCopyPutsTheShownTextOnTheClipboard() {
        panel.show(demo())
        panel.kind = DiagramKind.SEQUENCE
        panel.copyMermaid()
        assertEquals(panel.shownSource, CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor))
    }

    /** With part 2 of a split sequence shown, Copy and Open in Browser give part 2 (phase 4j-1: the tests only had one part). */
    fun testCopyAndOpenInBrowserGiveThePartShown() {
        showWideSequence()
        panel.part = 1
        val part2 = panel.shownSource!!
        assertEquals("POST /x · part 2 of 2", panel.partTitles[panel.part])
        panel.copyMermaid()
        assertEquals(part2, CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor))
        panel.openInBrowser()
        assertTrue(DiagramBridge.jsString(part2) in Files.readString(opened.single()))
    }

    /** "Open in browser": a copy of Flow Lens (the full page, not the embed mode) that opens the shown diagram. */
    fun testOpenInBrowserWritesFlowLensWithTheDiagramIn() {
        panel.show(demo())
        panel.openInBrowser()
        val page = Files.readString(opened.single())
        assertTrue(page.startsWith("<!doctype html>"))
        val given = Regex("""<script>window\.FLOW_LENS_SOURCE = ("(?:[^"\\]|\\.)*");</script>""").find(page)
        assertNotNull(given)
        assertEquals(panel.shownSource, JsonParser.parseString(given!!.groupValues[1]).asString)
    }

    fun testTheFlowPickedInTheFlowsTabIsShown() {
        val ready = demo()
        panel.show(ready)
        model.selectedFlow = ready.flows!!.flows[1]
        assertEquals("GET /orders/{id}/total", panel.flowTitles[panel.flowIndex])
        val wanted = MermaidGenerator.flowchart(ready.flows.flows[1]).source
        PlatformTestUtil.waitWithEventsDispatching("the flow picked was never drawn", { panel.shownSource == wanted }, 20) // once the choice has rested
    }

    fun testShowSimpleCallsInTheFlowsTabAppliesHereToo() {
        val ready = demo()
        panel.show(ready)
        model.showSimpleCalls = true
        assertEquals(MermaidGenerator.flowchart(ready.flows!!.flows[0], showSimpleCalls = true).source, panel.shownSource)
        model.showSimpleCalls = false
        assertEquals(MermaidGenerator.flowchart(ready.flows.flows[0]).source, panel.shownSource)
    }

    /**
     * A refresh keeps the flow the reviewer was looking at, found again by its entry point: at its place, and when the
     * flows come in another order. (With the reversed order alone, "back to the first flow" passed too; phase 4j-1.)
     */
    fun testARefreshKeepsTheChosenFlow() {
        val ready = demo()
        panel.show(ready)
        panel.flowIndex = 1
        panel.show(ready.copy())
        assertEquals("GET /orders/{id}/total", panel.flowTitles[panel.flowIndex])
        panel.show(ready.copy(flows = ready.flows!!.copy(flows = ready.flows.flows.reversed())))
        assertEquals("GET /orders/{id}/total", panel.flowTitles[panel.flowIndex])
    }

    /** Phase 7j: a flow whose last methods call more says so under the diagram; one that is whole says nothing. */
    fun testCallsTheDiagramLeavesOutAreSaid() {
        val ready = demo()
        fun flow(more: Boolean) = Flow(EntryPoint(EntryPointKind.HTTP, "GET /x"), FlowStep(MethodNode("shop.A#run()", "A.run", "/src/shop/A.java", 3), null, listOf(FlowStep(MethodNode("shop.B#run()", "B.run", "/src/shop/B.java", 3), null, emptyList(), more = more))))
        fun show(more: Boolean) = panel.show(ready.copy(flows = FlowMap(listOf(flow(more)), emptyList(), EffortScore(1, 0.0, ""))))
        show(true)
        assertEquals("The calls of 1 method aren't shown: calls are followed 2 levels below a change", panel.notShownText)
        show(false)
        assertEquals("", panel.notShownText)
    }

    // ---- phase 4i-3 ----

    /** Seven participants, so two parts, behind a flow name as long as #18830's longest. */
    private fun showWideSequence(label: String = "POST /x", change: ChangeKind? = null, extra: List<FlowStep> = emptyList(), another: String? = null) {
        val ready = demo()
        fun step(cls: String, vararg children: FlowStep) =
            FlowStep(MethodNode("shop.$cls#run()", "$cls.run", "/src/shop/$cls.java", 3), change, children.toList())
        val wide = Flow(EntryPoint(EntryPointKind.HTTP, label), step("A", step("B", step("C", step("D", step("E", step("F")))))).let { it.copy(children = it.children + extra) })
        panel.show(ready.copy(flows = FlowMap(listOf(wide) + listOfNotNull(another?.let { wide.copy(entryPoint = EntryPoint(EntryPointKind.HTTP, it)) }), emptyList(), EffortScore(1, 0.0, ""))))
        panel.kind = DiagramKind.SEQUENCE
    }

    /**
     * Lays the tab out at [width] as Swing does after the tool window is resized: the tab is invalidated, and validating
     * it lays out each panel that isn't valid, from the top down, asking for preferred sizes before handing out the new
     * width. (Without a peer `validate()` does nothing, so the tab gets one: the peer a lightweight component gets in the
     * IDE too, one that draws nothing.)
     */
    private fun layOut(width: Int) {
        if (!panel.isDisplayable) panel.addNotify()
        panel.setSize(width, 600)
        panel.validate()
    }

    /**
     * Found in 4f-2b's `runIde` and measured in 4i-3's: at the tool window's default width (455 px on a 2880 px screen) the
     * Diagram tab showed only the flow picker, cut at its bottom; the kind and part pickers had wrapped onto a row
     * nobody could see (a FlowLayout row is one row high), so nothing said the diagram had a part 2. All of each picker
     * must be in sight, also after the tab is made narrower; a flow picker wider than the row is narrowed to it
     * (IntelliJ's WrapLayout cut its right end off).
     */
    fun testEveryPickerIsInsideTheTabAtItsDefaultWidth() {
        showWideSequence(label = "POST /projects/{projectCode}/executors/start-workflow-instance")
        val (flow, _, part) = panel.pickers
        assertEquals("flow, kind and part", 3, panel.pickers.count { it.isVisible })
        try {
            // Wide enough for one row, then narrower: the row's height must follow
            for ((pass, width) in listOf(455, 1400, 455).withIndex()) {
                layOut(width)
                val at = "pass ${pass + 1}, $width px"
                assertTrue("$at: laid out", panel.isValid)
                for ((picker, name) in panel.pickers.zip(listOf("flow picker", "kind picker", "part picker"))) {
                    // What can be seen of it, inside every panel around it
                    val seen = picker.visibleRect
                    assertEquals("$at: all of the $name is in sight, at ${picker.bounds} in ${picker.parent.bounds}", Rectangle(0, 0, picker.width, picker.height), seen)
                    assertTrue("$at: the $name is ${picker.size}", picker.width > 0 && picker.height >= picker.preferredSize.height)
                }
                val (flowAt, partAt) = listOf(flow, part).map { SwingUtilities.convertPoint(it.parent, it.location, panel) }
                if (width == 455) assertTrue("$at: the part picker is on a row below the flow picker's", partAt.y > flowAt.y)
                else assertEquals("$at: one row", flowAt.y, partAt.y)
            }
        } finally {
            panel.removeNotify()
        }
    }

    /** The flow is named by the flow picker already: a part says which one, of how many. */
    fun testThePartPickerSaysWhichPartOfHowMany() {
        showWideSequence()
        assertEquals(listOf("Part 1 of 2", "Part 2 of 2"), panel.partLabels)
        assertEquals("the diagrams keep their titles", listOf("POST /x · part 1 of 2", "POST /x · part 2 of 2"), panel.partTitles)
    }

    /**
     * "Changed paths only" draws the paths that end in a change (GET /worker-groups on #18830: about 70 boxes, most of
     * them unchanged calls under the 12 changed methods), in both kinds, and stays on for the project until turned off.
     */
    fun testChangedPathsOnlyDrawsThePathsToChangesAndIsRemembered() {
        val ready = demo()
        val flow = ready.flows!!.flows[0]
        panel.show(ready)
        assertFalse(panel.changedPathsOnly)
        panel.changedPathsOnly = true
        val filtered = MermaidGenerator.flowchart(flow, changedPathsOnly = true).source
        assertFalse("the demo flow has unchanged calls to leave out", filtered == MermaidGenerator.flowchart(flow).source)
        assertEquals(filtered, panel.shownSource)
        panel.kind = DiagramKind.SEQUENCE
        assertEquals(MermaidGenerator.sequence(flow, changedPathsOnly = true)[0].source, panel.shownSource)

        val again = DiagramPanel(project, model, jcefSupported = false)
        Disposer.register(testRootDisposable, again)
        assertTrue("remembered for the project", again.changedPathsOnly)
        panel.changedPathsOnly = false
        assertEquals(MermaidGenerator.sequence(flow)[0].source, panel.shownSource)
    }

    /**
     * Turning "Changed paths only" on or off draws a different diagram: it starts at its part 1 (in 4i-3's `runIde`,
     * "Part 2 of 2" became "Part 2 of 15", the middle of an unrelated drawing).
     */
    fun testChangedPathsOnlyStartsAtPartOne() {
        val unchanged = FlowStep(MethodNode("shop.Log#info()", "Log.info", "/src/shop/Log.java", 3), null, emptyList())
        showWideSequence(change = ChangeKind.MODIFIED, extra = listOf(unchanged))
        panel.part = 1
        panel.changedPathsOnly = true
        assertEquals(listOf("Part 1 of 2", "Part 2 of 2"), panel.partLabels)
        assertEquals(0, panel.part)
        assertEquals("part 1 is drawn: its numbers start at 1", "autonumber", panel.shownSource!!.lines()[1].trim())
    }

    fun testWithNothingToDrawItSaysWhy() {
        panel.show(ReviewSnapshot.Message("This project is not a git repository", "Check out a feature branch"))
        assertNull(panel.shownSource)
        assertEquals("This project is not a git repository", panel.status)

        val ready = demo()
        panel.show(ready.copy(flows = null))
        assertNull(panel.shownSource)
        assertEquals("Finding the flows…", panel.status)

        panel.show(ready.copy(flows = ready.flows!!.copy(flows = emptyList())))
        assertNull(panel.shownSource)
        assertEquals("No changed method on this branch is reached from an entry point", panel.status)

        // Phase 7k: nor when IntelliJ doesn't have the changed methods: nothing was looked for then
        val lost = ready.flows!!.readingOrder.first().copy(section = ReadingSection.NO_FLOW, flow = null, note = "not found in the project")
        panel.show(ready.copy(flows = ready.flows!!.copy(flows = emptyList(), readingOrder = listOf(lost))))
        assertEquals("No entry point found, but 1 changed method isn't in the project as IntelliJ knows it: is its source folder set?", panel.status)

        // Phase 6a: not while Gradle or Maven is still importing the project
        panel.show(ready.copy(flows = ready.flows!!.copy(flows = emptyList()), importing = true))
        assertEquals("No entry point found yet: the project is still being imported", panel.status)
    }
}
