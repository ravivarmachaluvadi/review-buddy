package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import com.intellij.toolWindow.ToolWindowHeadlessManagerImpl
import com.intellij.ui.content.ContentFactory
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramKind
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import java.awt.event.HierarchyEvent

/**
 * "Flow from here" on a row of the "Entry points" tab (phase 7h) draws on the other tab, with the ways to the method and both kinds
 * of picture (phase 7g) and the conditions on the arrows (phase 7d). The two real panels in a headless tool window.
 */
class EntryPointWaysTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private lateinit var list: EntryPointsPanel
    private lateinit var drawing: FromHerePanel
    private val windows get() = ToolWindowManager.getInstance(project) as ToolWindowHeadlessManagerImpl

    override fun setUp() {
        super.setUp()
        val model = BranchReviewModel(project).also { Disposer.register(testRootDisposable, it) }
        model.showSimpleCalls = false
        model.showConditions = true // remembered per project, and light tests share one project
        model.showForTests(ReviewSnapshot.Message("This project is not a git repository", ""))
        myFixture.addFileToProject("shop/Prices.java", """
            package shop;
            import jakarta.annotation.PostConstruct;
            public class Prices {
                boolean old;
                @PostConstruct public void reload() { if (old) read(); }
                void read() { }
            }
        """.trimIndent())
        myFixture.addFileToProject("shop/PriceController.java", """
            package shop;
            import org.springframework.web.bind.annotation.*;
            @RestController
            public class PriceController {
                Prices prices;
                @PostMapping("/prices/reload") public void renew(boolean force) { if (force) prices.reload(); }
            }
        """.trimIndent())
        drawing = FromHerePanel(project, model, jcefSupported = false, redrawDelayMs = 50, showing = { true }, waysWaitMs = 20_000)
        drawing.kind = DiagramKind.SEQUENCE
        list = EntryPointsPanel(project, model, showing = { true }) // draws as in the real tool window
        windows.doRegisterToolWindow(ReviewBuddyToolWindowFactory.ID)
        val contents = window().contentManager
        for ((panel, title) in listOf(list to "Entry points", drawing to ReviewBuddyToolWindowFactory.FROM_HERE_TAB)) {
            contents.addContent(ContentFactory.getInstance().createContent(ScopeBar(panel, model, panel), title, false).also { it.setDisposer(panel) })
        }
        val shown = HierarchyEvent(list, HierarchyEvent.HIERARCHY_CHANGED, list, list.parent, HierarchyEvent.SHOWING_CHANGED.toLong())
        list.hierarchyListeners.forEach { it.hierarchyChanged(shown) }
        await("the entry points weren't found") { list.rows.isNotEmpty() && !list.searching }
    }

    override fun tearDown() {
        try {
            drawing.kind = DiagramKind.SEQUENCE
            window().contentManager.removeAllContents(true)
            windows.unregisterToolWindow(ReviewBuddyToolWindowFactory.ID)
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    private fun window() = windows.getToolWindow(ReviewBuddyToolWindowFactory.ID)!!

    private fun await(what: String, condition: () -> Boolean) = PlatformTestUtil.waitWithEventsDispatching(what, condition, 20)

    private fun flowFrom(label: String, title: String) {
        list.flowFromHere(list.rows.flatMap { it.children }.single { it.label == label })
        await("$label never drawn") { drawing.titleLine == "From $title" && drawing.waysKnown && drawing.shownSource != null }
        assertEquals(ReviewBuddyToolWindowFactory.FROM_HERE_TAB, window().contentManager.selectedContent?.displayName)
    }

    private val source get() = drawing.shownSource!!

    fun testARowsFlowOffersTheWaysBothPicturesAndTheConditions() {
        flowFrom("At start-up Prices.reload", "Prices.reload")
        assertEquals("Entry point: At start-up Prices.reload", drawing.reachedFromLine)
        assertEquals(
            listOf("None: only what it calls", "At start-up Prices.reload > reload", "POST /prices/reload > PriceController.renew > reload"),
            drawing.wayRows,
        )
        assertTrue(source, source.startsWith("sequenceDiagram"))
        assertTrue(source, "opt if old" in source)
        drawing.pickedRow = 2
        assertTrue(source, "POST /prices/reload → renew" in source)

        drawing.kind = DiagramKind.FLOWCHART
        val lines = source.lines()
        assertEquals("flowchart TD", lines.first())
        assertTrue(source, "  ep([\"POST /prices/reload\"])" in lines)
        assertTrue(source, "Prices.reload<br>picked method" in source)
        assertEquals("the way's condition, then the method's own", listOf("if force", "if old"), Regex("\\|\"(.*?)\"\\|").findAll(source).map { it.groupValues[1] }.toList())
        drawing.pickedRow = 1
        assertTrue(source, "  ep([\"At start-up Prices.reload\"])" in source.lines())
        assertFalse(source, "if force" in source)
    }

    fun testARequestsOnlyWayIsPickedAtOnce() {
        flowFrom("POST /prices/reload", "PriceController.renew")
        assertEquals(listOf("None: only what it calls", "POST /prices/reload > renew"), drawing.wayRows)
        assertEquals(1, drawing.pickedRow)
        drawing.kind = DiagramKind.FLOWCHART
        assertTrue(source, source.contains("|\"if force\"|") && source.contains("|\"if old\"|"))
    }
}
