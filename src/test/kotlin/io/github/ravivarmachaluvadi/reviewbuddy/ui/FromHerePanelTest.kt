package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.google.gson.JsonParser
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.util.Disposer
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramAction
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramHit
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramKind
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramSelection
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.FlowFromHere
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.FromHereOptions
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.FromHerePlace
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallSequenceBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.DemoShop
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import io.github.ravivarmachaluvadi.reviewbuddy.graph.WayFinder
import java.awt.datatransfer.DataFlavor
import java.nio.file.Files
import java.awt.event.HierarchyEvent
import java.nio.file.Path

/**
 * The "Flow from here" tab without JCEF (what a headless test IDE has): it shows the Mermaid text of the method it was
 * started on, with the lines above it, and draws it again by itself when the code changes. Depth and filters redraw it,
 * a click opens the code, and Copy / Open in Browser work as in the Diagram tab.
 */
class FromHerePanelTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private lateinit var model: BranchReviewModel
    private lateinit var panel: FromHerePanel
    private val browsed = ArrayList<Path>()
    private val opened = ArrayList<Pair<FromHerePlace, Boolean>>()

    /** What the caret lit on the diagram, in order: a step, or nothing (null). Flow Lens needs JCEF, which tests lack. */
    private val lights = ArrayList<DiagramSelection?>()
    private lateinit var map: ChangeMap

    /** Whether the tab is on screen: a headless test shows no window. */
    private var onScreen = true

    override fun setUp() {
        super.setUp()
        model = BranchReviewModel(project)
        Disposer.register(testRootDisposable, model)
        model.showSimpleCalls = false // settings are remembered per project, and light tests share one project
        panel = newPanel()
        panel.depth = 3
        panel.libraryCalls = true
        panel.privateMethods = true
        panel.kind = DiagramKind.SEQUENCE
        map = DemoShop.changeMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED)
    }

    private fun newPanel() = FromHerePanel(
        project,
        model,
        jcefSupported = false,
        browse = { browsed.add(it) },
        open = { place, focus -> opened.add(place to focus) },
        redrawDelayMs = 50,
        caretDelayMs = 20,
        light = { lights.add(it) },
        showing = { onScreen },
        waysWaitMs = 20_000,
    ).also { Disposer.register(testRootDisposable, it) }

    private fun method(name: String): PsiMethod {
        val cls = JavaPsiFacade.getInstance(project).findClass(name.substringBeforeLast('.'), GlobalSearchScope.projectScope(project))!!
        return cls.methods.single { it.name == name.substringAfterLast('.') }
    }

    private val placeOrder get() = method("shop.order.OrderService.placeOrder")

    /** With the only way to it in front (phase 7g): POST /orders > OrderController.create > placeOrder. */
    private fun expected(options: FromHereOptions = FromHereOptions(), changed: Boolean = false) = FlowFromHere.diagram(
        CallSequenceBuilder(project, options.depth).build(placeOrder),
        options,
        if (changed) FlowFromHere.changesOf(map) else emptyMap(),
        way = WayFinder(project).find(placeOrder).ways.single(),
    ).diagram.source

    /** The panel works in the background; this lets it finish (and its UI-thread half run) until [condition] holds. */
    private fun await(what: String, condition: () -> Boolean) = PlatformTestUtil.waitWithEventsDispatching(what, condition, 20)

    private fun drawPlaceOrder(): String {
        panel.drawFrom(placeOrder)
        await("placeOrder never drawn") { panel.shownSource != null }
        return panel.shownSource!!
    }

    fun testBeforeAnythingIsPickedTheTabSaysHowToStart() {
        assertTrue(panel.isFallback)
        assertNull(panel.shownSource)
        assertEquals("Right-click a Java method and choose Flow from here", panel.status)
    }

    fun testItDrawsTheMethodWithWhereItIsReachedFromAndHowBigItIs() {
        assertEquals(expected(), drawPlaceOrder())
        assertEquals("From OrderService.placeOrder", panel.titleLine)
        assertEquals("Reached from POST /orders", panel.reachedFromLine)
        assertEquals("4 calls across 3 classes", panel.sizeLine)
        assertEquals("", panel.status)
    }

    /** Phase 6a: before the project is imported a caller may not be found yet. The line corrects itself when that ends. */
    fun testDuringAnImportNoEntryPointIsOnlyNotFoundYet() {
        val imports = project.service<ProjectImports>()
        val constructor = placeOrder.containingClass!!.constructors.single()
        imports.started("test")
        try {
            panel.drawFrom(constructor)
            await("never drawn") { panel.shownSource != null }
            assertEquals("No entry point found yet: the project is still being imported", panel.reachedFromLine)
            panel.drawFrom(placeOrder)
            await("placeOrder never drawn") { panel.titleLine == "From OrderService.placeOrder" }
            assertEquals("one that was found is right", "Reached from POST /orders", panel.reachedFromLine)
            panel.drawFrom(constructor)
            await("never drawn again") { panel.titleLine != "From OrderService.placeOrder" }
        } finally {
            imports.ended("test")
        }
        await("the line never corrected: ${panel.reachedFromLine}") { panel.reachedFromLine.startsWith("Not reached from an entry point: ") }
    }

    /**
     * Found on apache/dolphinscheduler: in a tool window of normal width the lines above the diagram were cut off ("Reached
     * from GET /monitor/{nodeType}, POST /projects/{projectC…"), with no way to read the rest. Hovering a line shows all of it.
     */
    fun testHoveringALineAboveTheDiagramShowsAllOfIt() {
        drawPlaceOrder()
        assertEquals(listOf("From OrderService.placeOrder", "Reached from POST /orders", "4 calls across 3 classes"), panel.lineTooltips)
    }

    /** The done-means test: an unsaved edit redraws the diagram, with nothing pressed. */
    fun testAnUnsavedEditRedrawsTheDiagramByItself() {
        val before = drawPlaceOrder()
        val draws = panel.draws
        val document = PsiDocumentManager.getInstance(project).getDocument(placeOrder.containingFile)!!
        WriteCommandAction.runWriteCommandAction(project) {
            document.insertString(document.text.indexOf("return repository.save(order);"), "calculateTotal(order);\n        ")
        }
        PsiDocumentManager.getInstance(project).commitAllDocuments()
        assertTrue("the edit isn't saved", FileDocumentManager.getInstance().isDocumentUnsaved(document))

        await("the edit was never drawn") { panel.shownSource != before }
        assertEquals(expected(), panel.shownSource)
        assertEquals(2, Regex("p2->>p2: calculateTotal").findAll(panel.shownSource!!).count())
        assertEquals(draws + 1, panel.draws)
        assertEquals("5 calls across 3 classes", panel.sizeLine)
    }

    /** A comment changes the code but not the diagram: it is worked out again (counted), but not drawn again. */
    fun testAnEditThatChangesNothingDoesNotRedraw() {
        val before = drawPlaceOrder()
        val draws = panel.draws
        val computed = panel.computed
        val document = PsiDocumentManager.getInstance(project).getDocument(placeOrder.containingFile)!!
        WriteCommandAction.runWriteCommandAction(project) {
            document.insertString(document.text.indexOf("return repository.save(order);"), "// the total is final here\n        ")
        }
        PsiDocumentManager.getInstance(project).commitAllDocuments()
        await("the edit was never worked out") { panel.computed > computed }
        assertEquals(before, panel.shownSource)
        assertEquals(draws, panel.draws)
    }

    /** "None" gives exactly the picture there was before the ways (phase 7g). */
    fun testNoneIsThePictureWithoutAWay() {
        drawPlaceOrder()
        panel.pickedRow = 0
        assertEquals(FlowFromHere.draw(project, placeOrder).diagram.source, panel.shownSource)
    }

    fun testWhenTheMethodIsDeletedItSaysSo() {
        drawPlaceOrder()
        WriteCommandAction.runWriteCommandAction(project) { placeOrder.delete() }
        await("the deletion was never noticed") { panel.shownSource == null }
        assertEquals("OrderService.placeOrder no longer exists. Right-click a Java method and choose Flow from here", panel.status)
    }

    // ---- the tab hidden (phase 4j-3) ----

    /** Inserts [code] before placeOrder's last statement, unsaved, and lets the redraw timer (50 ms here) run out. */
    private fun edit(code: String) {
        val document = PsiDocumentManager.getInstance(project).getDocument(placeOrder.containingFile)!!
        WriteCommandAction.runWriteCommandAction(project) {
            document.insertString(document.text.indexOf("return repository.save(order);"), code + "\n        ")
        }
        PsiDocumentManager.getInstance(project).commitAllDocuments()
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        settle()
    }

    /** Waits well past the redraw timer, so a redraw that was going to come has come. */
    private fun settle() {
        val until = System.nanoTime() + 400_000_000
        await("time stood still") { System.nanoTime() > until }
    }

    /** The tab comes on screen: the event Swing sends when that happens. */
    private fun show() {
        onScreen = true
        panel.dispatchEvent(HierarchyEvent(panel, HierarchyEvent.HIERARCHY_CHANGED, panel, null, HierarchyEvent.SHOWING_CHANGED.toLong()))
    }

    /**
     * Found on apache/dolphinscheduler: with another tab in front, every pause in typing worked the diagram out again
     * (107-154 ms each) for nobody to see. Now the edits are only remembered, and drawn once when the tab shows.
     */
    fun testWhileTheTabIsHiddenEditsAreNotWorkedOutUntilItShows() {
        drawPlaceOrder()
        val computed = panel.computed
        onScreen = false
        repeat(3) { edit("calculateTotal(order);") }
        assertEquals("worked out while hidden", computed, panel.computed)

        show()
        await("the edits were never drawn") { panel.shownSource == expected() }
        assertEquals(4, Regex("p2->>p2: calculateTotal").findAll(panel.shownSource!!).count())
        settle()
        assertEquals("once for all three edits", computed + 1, panel.computed)
    }

    fun testShowingTheTabAgainWithNothingChangedWorksNothingOut() {
        drawPlaceOrder()
        val computed = panel.computed
        onScreen = false
        settle()
        show()
        settle()
        assertEquals(computed, panel.computed)
    }

    /** "Flow from here" picks the method before the tool window opens. */
    fun testAMethodPickedWhileTheTabIsHiddenIsDrawnWhenItShows() {
        onScreen = false
        panel.drawFrom(placeOrder)
        settle()
        assertNull(panel.shownSource)
        show()
        await("placeOrder never drawn") { panel.shownSource == expected() }
    }

    fun testAMethodDeletedWhileTheTabIsHiddenSaysSoWhenItShows() {
        drawPlaceOrder()
        onScreen = false
        WriteCommandAction.runWriteCommandAction(project) { placeOrder.delete() }
        settle()
        show()
        await("the deletion was never noticed") { panel.shownSource == null }
        assertEquals("OrderService.placeOrder no longer exists. Right-click a Java method and choose Flow from here", panel.status)
    }

    /** The other reasons to redraw wait too: the branch's colours, and "Show simple calls" clicked in the Flows tab. */
    fun testAComparisonAndAFilterChangedWhileHiddenAreDrawnOnceWhenTheTabShows() {
        drawPlaceOrder()
        val computed = panel.computed
        onScreen = false
        panel.show(ReviewSnapshot.Ready(Path.of("/demo"), map, flows = null))
        model.showSimpleCalls = true
        settle()
        assertEquals("worked out while hidden", computed, panel.computed)
        show()
        await("never drawn") { panel.shownSource == expected(FromHereOptions(simpleCalls = true), changed = true) }
        settle()
        assertEquals(computed + 1, panel.computed)
    }

    fun testDepthAndEachFilterRedrawIt() {
        drawPlaceOrder()
        panel.depth = 1
        await("depth 1 never drawn") { panel.shownSource == expected(FromHereOptions(depth = 1)) }
        assertFalse("DiscountPolicy is two calls down", "DiscountPolicy" in panel.shownSource!!)

        panel.depth = 3
        panel.libraryCalls = false
        await("library calls never left out") { panel.shownSource == expected(FromHereOptions(libraryCalls = false)) }
        assertFalse("save" in panel.shownSource!!)

        panel.libraryCalls = true
        panel.privateMethods = false
        await("private methods never left out") { panel.shownSource == expected(FromHereOptions(privateMethods = false)) }

        panel.privateMethods = true
        model.showSimpleCalls = true // the same setting as in the Flows and Diagram tabs
        await("simple calls never shown") { panel.shownSource == expected(FromHereOptions(simpleCalls = true)) }
        assertTrue("setTotal" in panel.shownSource!!)
    }

    fun testTheSettingsAreRememberedPerProject() {
        panel.depth = 2
        panel.libraryCalls = false
        val next = newPanel()
        assertEquals(2, next.depth)
        assertFalse(next.libraryCalls)
        assertTrue(next.privateMethods)
    }

    /** The branch's changes come from the tool window's model: coloured while a branch is compared, plain without one. */
    fun testTheBranchChangesAreColouredWhileTheBranchIsCompared() {
        assertEquals(expected(changed = false), drawPlaceOrder())
        panel.show(ReviewSnapshot.Ready(Path.of("/demo"), map, flows = null))
        await("the branch's changes never coloured") { panel.shownSource == expected(changed = true) }
        assertTrue("calculateTotal · Modified" in panel.shownSource!!)
        panel.show(ReviewSnapshot.Message("This project is not a git repository", ""))
        await("the colours never went") { panel.shownSource == expected(changed = false) }
    }

    fun testADoubleClickOpensTheCalledMethodAndAWalkStepTheLineOfTheCall() {
        drawPlaceOrder()
        panel.pickedRow = 0 // "None": the picture as it was before phase 7g
        panel.hit(DiagramHit(DiagramAction.OPEN, message = 2, from = "p1", to = "p1"))
        panel.hit(DiagramHit(DiagramAction.WALK, message = 2, from = "p1", to = "p1"))
        assertEquals(2, opened.size)
        val (open, openFocus) = opened[0]
        assertEquals("OrderService.applyDiscount", (open as FromHerePlace.Method).method.display)
        assertTrue("a double-click moves the keyboard to the code", openFocus)
        val (walk, walkFocus) = opened[1]
        assertEquals(12, (walk as FromHerePlace.Line).line)
        assertFalse("a walk step leaves the keyboard in the diagram", walkFocus)
    }

    // ---- the caret and the walk (phase 4i-2) ----

    /** Moves the caret in OrderService.java to the 0-based [line] and [column], and waits until the panel has read it. */
    private fun caretTo(line: Int, column: Int) {
        if (myFixture.editor?.document?.let { FileDocumentManager.getInstance().getFile(it) } != placeOrder.containingFile.virtualFile) {
            myFixture.openFileInEditor(placeOrder.containingFile.virtualFile)
        }
        val read = panel.caretsRead
        val document = myFixture.editor.document
        myFixture.editor.caretModel.moveToOffset(document.getLineStartOffset(line) + column)
        await("the caret at $line:$column was never read") { panel.caretsRead > read }
    }

    private val orderService get() = DemoShop.ORDER_SERVICE_BRANCH.trimIndent().lines()

    /**
     * 3b-2: the caret outside the drawn code left the last lit step lit and the rest dimmed. Now it clears the highlight,
     * once: moving on outside changes nothing more, and coming back to a call lights it again.
     */
    fun testTheCaretOutsideTheDrawnCodeClearsTheHighlight() {
        drawPlaceOrder()
        panel.pickedRow = 0 // "None": the picture as it was before phase 7g
        caretTo(12, 8) // applyDiscount(order, discountCode); in placeOrder
        assertEquals(listOf(DiagramSelection.Message(2)), lights)
        caretTo(9, 8) // placeOrder's own first line: nothing on the diagram stands for it
        assertEquals(listOf(DiagramSelection.Message(2), null), lights)
        caretTo(5, 0) // the class's line, outside every method
        caretTo(6, 4) // a field
        assertEquals("already cleared: nothing more to do", listOf(DiagramSelection.Message(2), null), lights)
        caretTo(12, 8)
        assertEquals(listOf(DiagramSelection.Message(2), null, DiagramSelection.Message(2)), lights)
    }

    /**
     * A walk step opens the call's own column (two calls on one line: `order.setTotal(calculateTotal(order));` is steps 1
     * and 3 with simple calls shown). The caret landing there is the step already shown, so nothing is lit again: with
     * the line's start, the caret lit step 1 and pulled the walk back.
     */
    fun testAWalkStepOpensTheCallsColumnAndTheCaretLandingThereKeepsTheStep() {
        model.showSimpleCalls = true
        drawPlaceOrder()
        panel.pickedRow = 0 // "None": the picture as it was before phase 7g
        panel.hit(DiagramHit(DiagramAction.WALK, message = 3, from = "p1", to = "p2"))
        val walk = opened.single().first as FromHerePlace.Line
        assertEquals(10 to orderService[10].indexOf("setTotal"), walk.line to walk.column)
        caretTo(walk.line, walk.column!!)
        assertEquals(emptyList<DiagramSelection?>(), lights)
    }

    /**
     * The caret's column is counted in characters, as the calls' columns are: in a file indented with tabs, the editor's own
     * column counts each tab as several and would put the caret past the call it is on (`a()` read as `b()`).
     */
    fun testTheCaretColumnCountsATabAsOneCharacter() {
        val file = myFixture.addFileToProject(
            "shop/Tabs.java",
            "package shop;\npublic class Tabs {\n\tpublic int run() {\n\t\t{\n\t\t\treturn a() + b();\n\t\t}\n\t}\n\tint a() { return 1; }\n\tint b() { return 2; }\n}\n",
        )
        panel.drawFrom(JavaPsiFacade.getInstance(project).findClass("shop.Tabs", GlobalSearchScope.projectScope(project))!!.findMethodsByName("run", false).single())
        await("Tabs.run never drawn") { panel.shownSource?.contains("p1->>p1: b") == true }
        myFixture.openFileInEditor(file.virtualFile)
        val code = "\t\t\treturn a() + b();"
        for ((name, step) in listOf("a()" to 1, "b()" to 2)) {
            val read = panel.caretsRead
            myFixture.editor.caretModel.moveToOffset(myFixture.editor.document.getLineStartOffset(4) + code.indexOf(name))
            await("the caret on $name was never read") { panel.caretsRead > read }
            assertEquals(name, DiagramSelection.Message(step), lights.last())
        }
    }

    fun testCopyAndOpenInBrowser() {
        drawPlaceOrder()
        panel.copyMermaid()
        assertEquals(panel.shownSource, CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor))
        panel.openInBrowser()
        val page = Files.readString(browsed.single())
        val given = Regex("""<script>window\.FLOW_LENS_SOURCE = ("(?:[^"\\]|\\.)*");</script>""").find(page)
        assertNotNull(given)
        assertEquals(panel.shownSource, JsonParser.parseString(given!!.groupValues[1]).asString)
    }
}
