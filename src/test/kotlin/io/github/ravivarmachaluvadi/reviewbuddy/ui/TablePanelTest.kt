package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiMethod
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import io.github.ravivarmachaluvadi.reviewbuddy.sql.TableUse
import java.awt.datatransfer.DataFlavor

/** The "Table" tab (phase 8e), the real panel in a headless IDE. */
class TablePanelTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private lateinit var panel: TablePanel
    private val opened = ArrayList<TableUse>()
    private val drawn = ArrayList<PsiMethod>()

    override fun setUp() {
        super.setUp()
        val model = BranchReviewModel(project).also { Disposer.register(testRootDisposable, it) }
        myFixture.addFileToProject("shop/Order.java", "package shop;\nimport jakarta.persistence.*;\n@Entity\n@Table(name = \"orders\")\npublic class Order { }")
        myFixture.addFileToProject("shop/Dao.java", "package shop;\npublic class Dao {\n    void all() { jdbc.query(\"select * from orders\"); }\n    void clear() { jdbc.update(\"delete from orders\"); }\n}")
        panel = TablePanel(project, model, open = { opened += it }, draw = { drawn += it })
        Disposer.register(testRootDisposable, panel)
        model.showForTests(ReviewSnapshot.Message("This project is not a git repository", ""))
    }

    private fun await(what: String, condition: () -> Boolean) = PlatformTestUtil.waitWithEventsDispatching(what, condition, 20)

    private fun ask(table: String) {
        panel.find(table)
        await("the search didn't end") { !panel.searching }
    }

    private fun place(label: String) = panel.rows.flatMap { it.children }.single { it.label == label }

    fun testAQuestionAndItsAnswer() {
        assertEquals("Type a table's name, or right-click one in a query, a mapper file or an entity", panel.title)
        panel.find("  ")
        assertFalse("no name, no search", panel.searching)
        panel.find(" orders ")
        assertEquals("Finding who uses orders…", panel.title)
        await("the search didn't end") { !panel.searching }
        assertEquals("orders: 1 place that writes it, 1 place that reads it, 1 entity found in the code", panel.title)
        assertEquals(listOf("Writes", "Dao.clear", "Reads", "Dao.all", "Through the entity", "Order"), panel.openRows())
        assertTrue(panel.detail, panel.detail.startsWith("Not seen: names put together when the code runs"))
        assertEquals(TableTree.lines(panel.rows).map(String::trim).map { it.replace(" · ", "  ") }, panel.drawnRows().map { it.text.trim() })
        ask("nothing_here")
        assertEquals("nothing_here: no use found in the code", panel.title)
        assertEquals(emptyList<String>(), panel.openRows())
    }

    fun testAPlaceOpensAndItsMethodIsDrawn() {
        ask("orders")
        panel.activate(place("Order"))
        panel.activate(place("Dao.all"))
        assertEquals(listOf("Order" to 4, "Dao.all" to 2), opened.map { it.label to it.line })
        panel.flowFromHere(place("Order"))
        panel.flowFromHere(place("Dao.clear"))
        await("the flow wasn't drawn") { drawn.isNotEmpty() }
        assertEquals(listOf("clear"), drawn.map { it.name })
    }

    fun testAfterAnEditItSaysSo() {
        ask("orders")
        assertFalse(panel.detail, "The code changed" in panel.detail)
        myFixture.openFileInEditor(myFixture.findFileInTempDir("shop/Dao.java"))
        myFixture.editor.caretModel.moveToOffset(myFixture.editor.document.text.indexOf("    void clear"))
        myFixture.type("    void more() { jdbc.query(\"select 1 from orders\"); }\n")
        PsiDocumentManager.getInstance(project).commitAllDocuments()
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertTrue(panel.detail, panel.detail.startsWith("The code changed since this list was made; Refresh makes it new."))
        ask("orders")
        assertFalse(panel.detail, "The code changed" in panel.detail)
        assertEquals(listOf("Dao.all", "Dao.more"), panel.rows.single { it.label == "Reads" }.children.map { it.label })
    }

    fun testCopied() {
        ask("orders")
        panel.copy()
        val text = CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor)!!.lines()
        assertEquals("Review Buddy: who uses a table of ${project.name}", text.first())
        assertEquals(listOf("", "Writes · 1", "  Dao.clear · SQL in a string"), text.subList(3, 6))
    }
}
