package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Disposer
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramKind
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramSelection
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramStep
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.FromHerePlace
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.StepPress
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import javax.swing.JButton

/** Phase 9: "Step by step" in the "Flow from here" tab: the switch, the buttons, the line above the picture, and the editor following. */
class StepByStepPanelTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private lateinit var model: BranchReviewModel
    private lateinit var panel: FromHerePanel
    private val opened = ArrayList<Pair<FromHerePlace, Boolean>>()
    private val lights = ArrayList<DiagramSelection?>()

    private val code = """
        package shop;
        public class Flow {
            private final Store store = new Store();
            public void go(int n, String word) {
                if (word == null) {
                    return;
                }
                check(n);
                if (n > 1) {
                    store.many(n);
                } else if (n < 0) {
                    store.none();
                }
                store.close();
            }
            void check(int n) {
                store.look();
                store.count();
            }
            void plain() {
            }
            void pick(int n) {
                switch (n) {
                    case 1: store.look(); break;
                    case 2: store.count(); break;
                    case 3: store.none(); break;
                    case 4: store.close(); break;
                    case 5: store.many(5); break;
                    default: break;
                }
            }
        }
    """.trimIndent()

    override fun setUp() {
        super.setUp()
        model = BranchReviewModel(project)
        Disposer.register(testRootDisposable, model)
        model.showSimpleCalls = true
        myFixture.addFileToProject("shop/Flow.java", code)
        myFixture.addFileToProject("shop/Store.java", "package shop; public class Store { void look() { } void count() { } void many(int n) { deep(); } void deep() { } void none() { } void close() { } }")
        panel = FromHerePanel(
            project, model, jcefSupported = false, open = { place, focus -> opened.add(place to focus) }, redrawDelayMs = 50, caretDelayMs = 20,
            light = { lights.add(it) }, showing = { true }, waysWaitMs = 20_000,
        ).also { Disposer.register(testRootDisposable, it) }
        panel.depth = 3
        panel.libraryCalls = true
        panel.privateMethods = true
        panel.kind = DiagramKind.SEQUENCE
    }

    private fun method(name: String): PsiMethod =
        JavaPsiFacade.getInstance(project).findClass("shop.Flow", GlobalSearchScope.projectScope(project))!!.findMethodsByName(name, false).single()

    private fun await(what: String, condition: () -> Boolean) = PlatformTestUtil.waitWithEventsDispatching(what, condition, 20)

    private fun start(name: String = "go") {
        panel.drawFrom(method(name))
        await("$name never drawn") { panel.titleLine == "From Flow.$name" && panel.shownSource != null }
        panel.stepByStep = true
    }

    private fun press(press: StepPress) {
        panel.press(press)
        await("$press never done") { !panel.stepping }
    }

    private fun choose(way: String) = press(StepPress.Choose(panel.bar.ways.indexOf(way).also { assertTrue("$way is not in ${panel.bar.ways}", it >= 0) }))

    private fun messages() = panel.shownSource!!.lines().filter { ">>" in it }.map { it.substringAfter(": ") }

    private fun line(at: Int) = code.lines()[(opened.last().first as FromHerePlace.Line).line].trim().also { assertEquals(at, opened.size) }

    fun testTheSwitchChangesBetweenTheWholePictureAndTheSteps() {
        panel.drawFrom(method("go"))
        await("never drawn") { panel.shownSource != null }
        assertFalse("a small flow opens whole", panel.stepByStep)
        assertTrue(panel.bar.isVisible)
        val whole = panel.shownSource!!
        assertEquals(7, messages().size)
        assertEquals("", panel.bar.line)
        assertEquals(emptyList<String>(), panel.bar.buttons)
        panel.stepByStep = true
        assertEquals(emptyList<String>(), messages())
        assertEquals("Start of Flow.go. Next draws its first call", panel.bar.line)
        assertEquals(listOf("Next", "Go into", "Return", "Back", "Start again"), panel.bar.buttons)
        assertEquals(listOf("Next"), panel.bar.canPress)
        assertEquals("In the whole picture: 7 calls across 2 classes", panel.sizeLine)
        press(StepPress.Next)
        panel.stepByStep = false
        assertEquals(whole, panel.shownSource)
        assertEquals("7 calls across 2 classes", panel.sizeLine)
        panel.stepByStep = true
        assertEquals("it goes on where it was", listOf("check · more inside"), messages())
    }

    /** The picture needs the room, and the row lit in the list is what is drawn. */
    fun testTheListOfWaysIsShortAndTrue() {
        myFixture.addFileToProject("shop/Callers.java", "package shop; public class Callers { Flow flow = new Flow(); " + (1..8).joinToString(" ") { "void c$it() { flow.go($it, null); }" } + " void only() { flow.plain(); } }")
        panel.drawFrom(method("go"))
        await("never drawn") { panel.shownSource != null && panel.waysKnown }
        assertEquals(9, panel.wayRows.size)
        assertEquals(6, panel.rowsInView)
        panel.stepByStep = true
        assertEquals(2, panel.rowsInView)
        panel.stepByStep = false
        assertEquals(6, panel.rowsInView)
        panel.drawFrom(method("plain"))
        await("never drawn") { panel.shownSource?.contains("plain") == true && panel.waysKnown && panel.wayRows.size == 2 }
        assertEquals("the only way is drawn in front", 1, panel.pickedRow)
        panel.stepByStep = true
        assertEquals("not step by step", 0, panel.pickedRow)
        assertFalse(panel.shownSource!!, "Callers" in panel.shownSource!!)
        panel.pickedRow = 1
        assertTrue(panel.shownSource!!, "Callers" in panel.shownSource!!)
        assertEquals(1, panel.pickedRow)
        panel.pickedRow = 0
        assertFalse(panel.shownSource!!, "Callers" in panel.shownSource!!)
    }

    /** Every button once, with what is drawn, what the line says, and where the editor goes. */
    fun testEachButton() {
        start()
        press(StepPress.Next)
        assertEquals(listOf("check · more inside"), messages())
        assertEquals("Step 1 · in Flow.go · not the case: if word == null (returns)", panel.bar.line)
        assertEquals("check(n);", line(1))
        assertFalse("the keyboard stays with the steps", opened.last().second)
        assertEquals(DiagramStep("m1"), panel.newest)
        assertEquals("Next, Go into, Back and Start again", listOf("Go into", "Back", "Start again"), panel.bar.canPress)
        assertEquals(listOf("if n > 1", "if n < 0", "none of these"), panel.bar.ways)
        assertEquals("Which way?", panel.bar.question)

        press(StepPress.Into)
        assertEquals(listOf("check", "look"), messages())
        assertEquals("Step 2 · in Flow.check", panel.bar.line)
        assertEquals("store.look();", line(2))
        assertEquals(listOf("Next", "Return", "Back", "Start again"), panel.bar.canPress)
        assertEquals("", panel.bar.question)

        press(StepPress.Return)
        assertEquals("nothing of go comes without an answer", listOf("check · more inside", "look"), messages())
        assertEquals("Step 2 · in Flow.check", panel.bar.line)
        assertEquals("Which way in Flow.go?", panel.bar.question)
        assertEquals("if (n > 1) {", line(3))
        choose("if n > 1")
        assertEquals(listOf("check · more inside", "look", "many · more inside"), messages())
        assertEquals("Step 3 · in Flow.go · 2 other ways not drawn", panel.bar.line)
        assertEquals("store.many(n);", line(4))

        press(StepPress.Next)
        assertEquals("Step 4 · in Flow.go · End of the flow", panel.bar.line)
        assertEquals(listOf("Back", "Start again"), panel.bar.canPress)

        press(StepPress.Back)
        press(StepPress.Back)
        assertEquals(listOf("check · more inside", "look"), messages())
        assertEquals("store.look();", line(7))
        choose("none of these")
        assertEquals(listOf("check · more inside", "look", "close"), messages())
        press(StepPress.Again)
        assertEquals(emptyList<String>(), messages())
    }

    fun testPressesWhileAMethodIsReadAreKept() {
        start()
        panel.press(StepPress.Next)
        panel.press(StepPress.Into)
        panel.press(StepPress.Next)
        panel.press(StepPress.Back)
        panel.press(StepPress.Next)
        await("never done") { !panel.stepping }
        assertEquals(listOf("check", "look", "count"), messages())
    }

    fun testWithMoreThanFourWaysOneButtonListsThem() {
        start("pick")
        assertEquals(6, panel.bar.ways.size)
        assertEquals(listOf("Choose one of 6…"), panel.bar.wayButtons)
        choose("case 3")
        assertEquals(listOf("none"), messages())
    }

    fun testAMethodThatCallsNothing() {
        start("plain")
        assertEquals("Flow.plain calls nothing that is shown", panel.bar.line)
        assertEquals(emptyList<String>(), panel.bar.canPress)
    }

    /** The caret is moved to the step's line by the step itself: that doesn't dim the other steps. */
    fun testTheEditorFollowingDoesNotPickAStep() {
        start()
        press(StepPress.Next)
        val place = opened.last().first as FromHerePlace.Line
        myFixture.openFileInEditor(method("go").containingFile.virtualFile)
        fun caretTo(line: Int, column: Int) {
            val read = panel.caretsRead
            myFixture.editor.caretModel.moveToOffset(myFixture.editor.document.getLineStartOffset(line) + column)
            await("never read") { panel.caretsRead > read }
        }
        caretTo(place.line, place.column ?: 0)
        assertEquals(emptyList<DiagramSelection?>(), lights)
        caretTo(1, 0)
        caretTo(place.line, place.column ?: 0)
        assertEquals("the reader's own click does", DiagramSelection.Message(1), lights.last())
    }

    fun testAFlowchartIsBuiltTheSameWay() {
        start()
        panel.kind = DiagramKind.FLOWCHART
        press(StepPress.Next)
        assertEquals(DiagramStep("L_n1_n2_0"), panel.newest)
        assertTrue(panel.shownSource!!, "Flow.check<br>more inside" in panel.shownSource!!)
        panel.kind = DiagramKind.SEQUENCE
        assertEquals(listOf("check · more inside"), messages())
    }

    /** An edit above the newest step changes nothing of the steps; one that takes a step away goes back to before it (phase 9c). */
    fun testTheStepsStayAfterAnEdit() {
        start()
        press(StepPress.Next)
        press(StepPress.Into)
        press(StepPress.Next)
        assertEquals(listOf("check", "look", "count"), messages())
        fun edit(from: String, to: String) {
            val computed = panel.computed
            val document = PsiDocumentManager.getInstance(project).getDocument(method("go").containingFile)!!
            WriteCommandAction.runWriteCommandAction(project) { document.text.indexOf(from).let { document.replaceString(it, it + from.length, to) } }
            PsiDocumentManager.getInstance(project).commitAllDocuments()
            await("never worked out") { panel.computed > computed }
        }
        val moves = opened.size
        edit("store.close();", "store.close();\n        store.look();")
        assertEquals(listOf("check", "look", "count"), messages())
        assertEquals("Step 3 · in Flow.check", panel.bar.line)
        edit("store.count();", "")
        assertEquals(listOf("check", "look"), messages())
        assertEquals("an edit doesn't move the editor", moves, opened.size)
        assertTrue(panel.stepByStep)
    }

    fun testTheSwitchLastsUntilAnotherMethodIsPicked() {
        start()
        panel.drawFrom(method("check"))
        await("check never drawn") { panel.titleLine == "From Flow.check" }
        assertFalse(panel.stepByStep)
    }

    /** Phase 9c: a flow too large to read opens step by step; the reader's switch wins, and a small window makes more flows too large. */
    fun testALargeFlowOpensStepByStep() {
        val calls = (1..40).joinToString(" ") { "store.look(); store.count();" }
        myFixture.addFileToProject("shop/Large.java", "package shop; public class Large { Store store; void all() { $calls } void some() { store.look(); store.count(); store.none(); store.close(); store.look(); store.count(); } }")
        fun open(name: String, width: Int = 900) {
            panel.size = Dimension(width, 700)
            repeat(3) { layout(panel) }
            panel.drawFrom(JavaPsiFacade.getInstance(project).findClass("shop.Large", GlobalSearchScope.projectScope(project))!!.findMethodsByName(name, false).single())
            await("$name never drawn") { panel.shownSource != null && panel.titleLine == "From Large.$name" }
        }
        open("all")
        assertTrue(panel.stepByStep)
        assertEquals(emptyList<String>(), messages())
        assertEquals("In the whole picture: 80 calls across 2 classes", panel.sizeLine)
        press(StepPress.Next)
        assertEquals(listOf("look"), messages())
        panel.stepByStep = false
        assertEquals(80, messages().size)
        panel.kind = DiagramKind.FLOWCHART
        assertFalse("the reader's choice stays", panel.stepByStep)
        panel.kind = DiagramKind.SEQUENCE
        open("some")
        assertFalse(panel.stepByStep)
        panel.kind = DiagramKind.FLOWCHART // four boxes beside each other
        open("some")
        assertFalse(panel.stepByStep)
        open("some", width = 200)
        assertTrue(panel.stepByStep)
        panel.kind = DiagramKind.SEQUENCE
        assertFalse("two classes are narrow", panel.stepByStep)
    }

    /** At 300 pixels every button is there whole, under each other if need be, and no line is cut off. */
    fun testInANarrowWindowNothingIsCutOff() {
        start()
        press(StepPress.Next)
        for (width in listOf(300, 420, 900)) {
            panel.size = Dimension(width, 700)
            repeat(3) { layout(panel) }
            val buttons = all(panel.bar).filterIsInstance<JButton>().filter { it.isVisible && it.parent.isVisible }
            assertEquals("5 buttons, 3 ways, and the condition's line", 9, buttons.size)
            for (button in buttons) {
                assertTrue("$width: ${button.text} is ${button.width} wide, needs ${button.preferredSize.width}", button.width >= button.preferredSize.width && button.height > 0)
                assertTrue("$width: ${button.text} ends at ${button.x + button.width}", button.x + button.width <= width && button.y + button.height <= button.parent.height)
            }
            val text = all(panel.bar).filterIsInstance<WrappedText>().first { it.text.startsWith("Step 1") }
            assertTrue("$width: the line needs ${text.preferredHeight(text.width)}, has ${text.height}", text.height >= text.preferredHeight(text.width) && text.drawnLines().all { it.second <= text.width })
        }
    }

    private fun all(component: Component): List<Component> = listOf(component) + ((component as? Container)?.components?.flatMap(::all) ?: emptyList())

    private fun layout(component: Component) {
        component.invalidate()
        component.doLayout()
        (component as? Container)?.components?.forEach(::layout)
    }
}
