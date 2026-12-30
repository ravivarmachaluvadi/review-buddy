package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Disposer
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import com.intellij.ui.components.JBList
import com.intellij.util.ui.UIUtil
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramAction
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramHit
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramKind
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramSelection
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import io.github.ravivarmachaluvadi.reviewbuddy.graph.WayFinder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Phase 7g in the "Flow from here" tab: the list "How work gets here", and the choice between the two kinds of picture. */
class FromHereWaysTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private lateinit var model: BranchReviewModel
    private lateinit var panel: FromHerePanel
    private val lights = ArrayList<DiagramSelection?>()
    private val searches = AtomicInteger()

    /** While true the search for the ways doesn't end, as on a method used everywhere. */
    private val stuck = AtomicBoolean(false)
    private var finder: () -> WayFinder = { WayFinder(project) }

    override fun setUp() {
        super.setUp()
        model = BranchReviewModel(project)
        Disposer.register(testRootDisposable, model)
        model.showSimpleCalls = false
        model.showConditions = true // remembered per project, and light tests share one project
        myFixture.addFileToProject("shop/Service.java", "package shop;\npublic class Service {\n  Store store;\n  public void save() { store.put(); }\n  public void lonely() {}\n}")
        myFixture.addFileToProject("shop/Store.java", "package shop; public class Store { public void put() {} }")
        myFixture.addFileToProject(
            "shop/Api.java",
            "package shop;\nimport org.springframework.web.bind.annotation.*;\n@RestController public class Api {\n  Service service;\n" +
                "  @PostMapping(\"/a\") public void a() { service.save(); }\n  @PostMapping(\"/b\") public void b() { service.save(); }\n}",
        )
        panel = newPanel(waitMs = 20_000)
        panel.depth = 3
        panel.kind = DiagramKind.SEQUENCE
    }

    override fun tearDown() {
        stuck.set(false)
        super.tearDown()
    }

    private fun newPanel(waitMs: Int) = FromHerePanel(
        project,
        model,
        jcefSupported = false,
        open = { _, _ -> },
        redrawDelayMs = 50,
        caretDelayMs = 20,
        light = { lights.add(it) },
        showing = { true },
        waysWaitMs = waitMs,
        findWays = { method: PsiMethod ->
            searches.incrementAndGet()
            while (stuck.get()) {
                com.intellij.openapi.progress.ProgressManager.checkCanceled()
                Thread.sleep(5)
            }
            finder().find(method)
        },
    ).also { Disposer.register(testRootDisposable, it) }

    private fun method(name: String): PsiMethod =
        JavaPsiFacade.getInstance(project).findClass("shop." + name.substringBefore('.'), GlobalSearchScope.projectScope(project))!!.methods.single { it.name == name.substringAfter('.') }

    private fun await(what: String, condition: () -> Boolean) = PlatformTestUtil.waitWithEventsDispatching(what, condition, 20)

    private fun draw(name: String) {
        panel.drawFrom(method(name))
        await("$name never drawn") { panel.titleLine == "From $name" && panel.waysKnown }
    }

    private val source get() = panel.shownSource!!

    private fun edit(file: String, change: (String) -> String) {
        val psi = myFixture.findFileInTempDir(file)
        val document = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(psi)!!
        WriteCommandAction.runWriteCommandAction(project) { document.setText(change(document.text)) }
        PsiDocumentManager.getInstance(project).commitAllDocuments()
    }

    /** Phase 7d: the switch is the Diagram tab's. */
    fun testTheConditionsOfTheFlowchartAreSwitchedWithTheDiagramTabs() {
        edit("shop/Service.java") { it.replace("{ store.put(); }", "{ if (store != null) store.put(); }") }
        panel.kind = DiagramKind.FLOWCHART
        draw("Service.save")
        assertTrue(source, "|\"if store != null\"|" in source)
        model.showConditions = false
        assertFalse(source, "|" in source)
        model.showConditions = true
        assertTrue(source, "|\"if store != null\"|" in source)
    }

    fun testSeveralWaysAreListedAndNoneIsPicked() {
        draw("Service.save")
        assertEquals(listOf("None: only what it calls", "POST /a > Api.a > save", "POST /b > Api.b > save"), panel.wayRows)
        assertEquals("How work gets here: 2 ways", panel.waysTitle)
        assertEquals(0, panel.pickedRow)
        assertFalse("Client" in source)
        assertEquals("Reached from POST /a, POST /b", panel.reachedFromLine)
    }

    fun testPickingAWayDrawsItInFrontAndNoneTakesItAway() {
        draw("Service.save")
        val plain = source
        panel.pickedRow = 2
        assertTrue(source, "c->>p1: POST /b → b" in source)
        assertTrue(source, "p1->>p2: save · picked method" in source)
        panel.pickedRow = 1
        assertTrue(source, "POST /a → a" in source)
        assertFalse(source, "POST /b" in source)
        panel.pickedRow = 0
        assertEquals(plain, source)
        assertEquals("picking works nothing out again", 1, searches.get())
        assertEquals(1, panel.computed)
    }

    fun testTheOnlyWayIsPickedAtOnce() {
        val draws = panel.draws
        draw("Store.put")
        assertEquals("two ways", 0, panel.pickedRow)
        edit("shop/Api.java") { it.replace("  @PostMapping(\"/b\") public void b() { service.save(); }\n", "") }
        await("the way that is left was never picked") { panel.pickedRow == 1 }
        assertEquals(listOf("None: only what it calls", "POST /a > Api.a > Service.save > put"), panel.wayRows)
        assertEquals("How work gets here: 1 way", panel.waysTitle)
        assertTrue(source, "POST /a" in source)
        panel.pickedRow = 0
        assertFalse("None can be picked there too", "POST /a" in source)
        assertTrue(panel.draws > draws)
    }

    fun testAMethodNothingCallsHasNoList() {
        draw("Service.save")
        assertTrue(panel.waysVisible)
        draw("Service.lonely")
        assertFalse(panel.waysVisible)
        assertEquals("Not reached from an entry point: may be called dynamically (nothing in the code calls Service.lonely)", panel.reachedFromLine)
    }

    /** A way picked stays picked when the code changes, found again by its methods; when it is gone, none is. */
    fun testThePickedWaySurvivesAnEditAndIsDroppedWhenItIsGone() {
        draw("Service.save")
        panel.pickedRow = 2
        edit("shop/Api.java") { it.replace("  Service service;\n", "  Service service;\n\n  @PostMapping(\"/0\") public void zero() { service.save(); }\n") }
        await("the new way was never listed") { panel.wayRows.size == 4 }
        assertEquals("POST /b > Api.b > save", panel.wayRows[panel.pickedRow])
        assertTrue(source, "POST /b" in source)
        edit("shop/Api.java") { it.replace("  @PostMapping(\"/b\") public void b() { service.save(); }\n", "") }
        await("the way that is gone stayed") { panel.wayRows.size == 3 }
        assertEquals(0, panel.pickedRow)
        assertFalse(source, "Client" in source)
    }

    fun testAnotherMethodStartsWithoutTheWayPickedBefore() {
        draw("Service.save")
        panel.pickedRow = 2
        draw("Store.put")
        assertEquals(0, panel.pickedRow)
        assertFalse("Client" in source)
    }

    /** What isn't listed is the last row, and it can't be picked. */
    fun testTheRowThatCountsTheRestCannotBePicked() {
        finder = { WayFinder(project, shown = 1) }
        draw("Service.save")
        assertEquals(listOf("None: only what it calls", "POST /a > Api.a > save", "and 1 more"), panel.wayRows)
        assertEquals("How work gets here: 2 ways", panel.waysTitle)
        assertEquals("one is listed, but it isn't the only one", 0, panel.pickedRow)
        panel.pickedRow = 1
        panel.pickedRow = 2
        assertEquals(1, panel.pickedRow)
        assertTrue("POST /a" in source)
    }

    /** The done-means test: the picture doesn't wait for a slow search, and is right when that ends. */
    fun testThePictureIsThereWhileTheWaysAreStillLookedFor() {
        panel = newPanel(waitMs = 50)
        stuck.set(true)
        panel.drawFrom(method("Store.put"))
        await("the picture waited for the ways") { panel.shownSource != null }
        assertEquals("Looking for what calls it…", panel.reachedFromLine)
        assertFalse(panel.waysVisible)
        stuck.set(false)
        await("the ways never came") { panel.waysVisible }
        assertEquals("Reached from POST /a, POST /b", panel.reachedFromLine)
        assertEquals(3, panel.wayRows.size)
    }

    fun testAQuickSearchDrawsOnlyOnce() {
        edit("shop/Api.java") { it.replace("  @PostMapping(\"/b\") public void b() { service.save(); }\n", "") }
        draw("Service.save")
        assertEquals("not first without the way and then with it", 1, panel.draws)
        assertTrue("POST /a" in source)
    }

    fun testFiltersAndDepthDoNotLookForTheWaysAgain() {
        draw("Service.save")
        panel.pickedRow = 1
        panel.depth = 1
        await("depth never drawn") { panel.computed == 2 }
        assertTrue("the way stays", "POST /a" in source)
        assertEquals(1, searches.get())
    }

    fun testTheKindIsRememberedAndShowsTheSameMethodAndWay() {
        assertEquals("as it always was", DiagramKind.SEQUENCE, panel.kind)
        draw("Service.save")
        panel.pickedRow = 1
        panel.kind = DiagramKind.FLOWCHART
        assertTrue(source, source.startsWith("flowchart TD\n  ep([\"POST /a\"])"))
        assertTrue(source, "Service.save<br>picked method" in source)
        assertEquals("nothing is worked out again", 1, panel.computed)
        assertEquals(DiagramKind.FLOWCHART, newPanel(waitMs = 50).kind)
        panel.kind = DiagramKind.SEQUENCE
        assertTrue(source.startsWith("sequenceDiagram"))
        assertEquals(DiagramKind.SEQUENCE, newPanel(waitMs = 50).kind)
    }

    /** Clicking a box moves the caret into its method: that isn't a reason to light it again. */
    fun testAClickInTheFlowchartIsNotLitAgain() {
        panel.kind = DiagramKind.FLOWCHART
        draw("Service.save")
        myFixture.openFileInEditor(myFixture.findFileInTempDir("shop/Store.java"))
        fun caret(offset: Int) {
            val read = panel.caretsRead
            myFixture.editor.caretModel.moveToOffset(offset)
            await("the caret was never read") { panel.caretsRead > read }
        }
        val put = myFixture.editor.document.text.indexOf("put")
        panel.hit(DiagramHit(DiagramAction.OPEN, node = "n2"))
        caret(put)
        assertEquals(emptyList<DiagramSelection?>(), lights)
        caret(0)
        caret(put)
        assertEquals(listOf(null, DiagramSelection.Box("n2")), lights)
    }

    fun testTheListIsForKeyboardAndScreenReaderToo() {
        draw("Service.save")
        val list = UIUtil.findComponentOfType(panel, JBList::class.java)!!
        assertEquals("How work gets here", list.accessibleContext.accessibleName)
        list.selectedIndex = 2 // as the arrow keys do
        assertTrue("POST /b" in source)
        assertEquals(plainTooltip("POST /b > Api.b > save"), panel.rowTooltip(2))
    }

    fun testNoWaysIsNotAnError() {
        finder = { WayFinder(project, maxMethods = 0) }
        draw("Service.save")
        assertEquals("Not reached from an entry point: the search stopped after 0 methods", panel.reachedFromLine)
        assertFalse(panel.waysVisible)
    }
}
