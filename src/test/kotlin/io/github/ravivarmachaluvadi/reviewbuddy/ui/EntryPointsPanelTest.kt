package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.ide.ActivityTracker
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiMethod
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.graph.DemoShop
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MethodNode
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import java.awt.datatransfer.DataFlavor
import java.awt.event.HierarchyEvent
import java.nio.file.Path

/** The "Entry points" tab (phase 7h), the real panel in a headless IDE. */
class EntryPointsPanelTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private lateinit var model: BranchReviewModel
    private lateinit var panel: EntryPointsPanel
    private val opened = ArrayList<MethodNode>()
    private val drawn = ArrayList<PsiMethod>()
    private var onScreen = false

    override fun setUp() {
        super.setUp()
        model = BranchReviewModel(project).also { Disposer.register(testRootDisposable, it) }
        myFixture.addFileToProject("shop/Web.java", """
            package shop;
            import org.springframework.context.annotation.Bean;
            import org.springframework.web.bind.annotation.*;
            @RestController
            public class Web {
                @GetMapping("/orders") public void list() { }
                @GetMapping("/customers") public void customers() { }
                @ExceptionHandler(IllegalStateException.class) public void broken() { }
                @Bean public String clock() { return ""; }
            }
        """.trimIndent())
        panel = EntryPointsPanel(project, model, open = { opened += it }, draw = { drawn += it }, showing = { onScreen }, quietMillis = 30)
        Disposer.register(testRootDisposable, panel)
        model.showForTests(ReviewSnapshot.Message("This project is not a git repository", ""))
    }

    private fun await(what: String, condition: () -> Boolean) = PlatformTestUtil.waitWithEventsDispatching(what, condition, 20)

    private fun shownOrHidden(now: Boolean) {
        onScreen = now
        val event = HierarchyEvent(panel, HierarchyEvent.HIERARCHY_CHANGED, panel, panel.parent, HierarchyEvent.SHOWING_CHANGED.toLong())
        panel.hierarchyListeners.forEach { it.hierarchyChanged(event) }
    }

    private fun show() {
        val before = panel.searches
        shownOrHidden(true)
        await("the entry points weren't found") { panel.searches > before && !panel.searching }
    }

    private fun row(label: String) = panel.rows.flatMap { it.children }.single { it.label == label }

    private fun edit(text: String) {
        myFixture.openFileInEditor(myFixture.findFileInTempDir("shop/Web.java"))
        myFixture.editor.caretModel.moveToOffset(myFixture.editor.document.text.indexOf("    @GetMapping(\"/orders\")"))
        myFixture.type(text)
        PsiDocumentManager.getInstance(project).commitAllDocuments()
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
    }

    /** Nothing is looked for until somebody opens the tab; and it needs no branch. */
    fun testItLooksOnlyWhenTheTabIsOpened() {
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals(0, panel.searches)
        assertEquals(emptyList<EntryPointsRow>(), panel.rows)
        show()
        assertEquals("2 places where work comes in: 2 HTTP endpoints · also 1 exception handler, 1 bean", panel.title)
        assertEquals(1, panel.searches)
        shownOrHidden(false)
        shownOrHidden(true)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals("the same list again: nothing changed", 1, panel.searches)
    }

    /** IntelliJ asks a toolbar's buttons again only after a key or a click: the first click on "Copy as Text" did nothing (seen in the test IDE). */
    fun testTheToolbarIsAskedAgainWhenTheListArrives() {
        shownOrHidden(true)
        val before = ActivityTracker.getInstance().count
        await("the entry points weren't found") { !panel.searching }
        assertTrue("the buttons stay grey", ActivityTracker.getInstance().count > before)
    }

    fun testBeansAndExceptionHandlersAreClosedAtFirst() {
        show()
        assertEquals(listOf("HTTP endpoints", "GET /customers", "GET /orders", "Exception handlers", "Beans"), panel.openRows())
    }

    fun testWhatIsOpenStaysSoWhenTheListIsMadeAgain() {
        show()
        panel.toggle("Beans")
        panel.toggle("HTTP endpoints")
        val expected = listOf("HTTP endpoints", "Exception handlers", "Beans", "Bean clock")
        assertEquals(expected, panel.openRows())
        panel.refresh()
        await("not made again") { panel.searches == 2 && !panel.searching }
        assertEquals(expected, panel.openRows())
    }

    /** What the filter finds is seen, also in a closed group; without it the groups are as they were. */
    fun testTheFilterOpensWhatItFinds() {
        show()
        panel.filter = "clock"
        assertEquals(listOf("Beans", "Bean clock"), panel.openRows())
        assertEquals("1 of 4 match \"clock\"", panel.title)
        panel.filter = ""
        assertEquals(listOf("HTTP endpoints", "GET /customers", "GET /orders", "Exception handlers", "Beans"), panel.openRows())
        panel.filter = "nowhere"
        assertEquals(emptyList<String>(), panel.openRows())
        assertEquals("0 of 4 match \"nowhere\"", panel.title)
    }

    fun testItIsDrawnAsItIsCopied() {
        show()
        assertEquals(EntryPointsTree.lines(panel.rows).map { it.trim().replace(" · ", "  ") }, panel.drawnRows().map { it.text })
        panel.copy()
        val copied = CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor)!!.lines()
        assertEquals("Review Buddy: entry points of ${project.name}", copied[0])
        assertEquals(panel.title, copied[1])
        assertEquals("closed groups too", EntryPointsTree.lines(panel.rows), copied.drop(4))
        assertTrue(copied[2], copied[2].startsWith("Not seen: routes built at run time"))
    }

    fun testItSaysWhatItCannotSee() {
        show()
        for (words in listOf("routes built at run time", "reflection", "other repositories", "isn't Java", "Flows")) assertTrue("$words: ${panel.detail}", words in panel.detail)
    }

    /** The double-click finds the method again by its signature, so it is right also after lines moved. */
    fun testADoubleClickOpensTheMethodWhereItIsNow() {
        show()
        edit("\n\n")
        panel.activate(row("GET /orders"))
        await("not opened") { opened.isNotEmpty() }
        assertEquals("shop.Web#list()", opened.single().key)
        assertEquals(7, opened.single().line)
        panel.activate(panel.rows.first())
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals("a group opens nothing", 1, opened.size)
    }

    fun testFlowFromHereIsOneClickAway() {
        show()
        panel.flowFromHere(row("GET /customers"))
        await("not drawn") { drawn.isNotEmpty() }
        assertEquals("customers", drawn.single().name)
    }

    /** Edits don't start a search: a line says that the list is older. Opening the tab again makes it new. */
    fun testAfterAnEditItSaysSoAndIsNewWhenOpenedAgain() {
        show()
        assertFalse(panel.detail, "changed since" in panel.detail)
        edit("    @GetMapping(\"/new\") public void more() { }\n")
        await("it doesn't say so: ${panel.detail}") { panel.detail.startsWith("The code changed since this list was made; Refresh makes it new.") }
        assertEquals(1, panel.searches)
        shownOrHidden(false)
        show()
        assertEquals(2, panel.searches)
        assertNotNull(row("GET /new"))
        assertFalse(panel.detail, "changed since" in panel.detail)
    }

    /** A Maven or Gradle import adds modules: the list is made again by itself, if somebody looks at it. */
    fun testNewModulesOrLibrariesMakeItNew() {
        show()
        panel.projectChanged()
        await("not made again") { panel.searches == 2 && !panel.searching }
        shownOrHidden(false)
        panel.projectChanged()
        Thread.sleep(100)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals("nobody looks", 2, panel.searches)
        show()
        assertEquals(3, panel.searches)
    }

    fun testWhatTheBranchChangesIsMarked() {
        val map = DemoShop.changeMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED)
        show()
        assertEquals("", row("POST /orders").mark)
        // The demo's changes are below src/main/java, its files in this test aren't
        val here = map.copy(files = map.files.map { it.copy(file = it.file.copy(path = it.file.path.removePrefix("src/main/java/"))) })
        model.showForTests(ReviewSnapshot.Ready(Path.of("."), here, FlowBuilder(project).build(map)))
        assertEquals("signature changed, reaches 4 other changed methods", row("POST /orders").mark)
        assertEquals("added", row("GET /orders/{id}/total").mark)
        assertEquals("", row("GET /orders/{id}").mark)
        assertEquals("the marks need no new search", 1, panel.searches)
    }
}
