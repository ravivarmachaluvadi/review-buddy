package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.ide.ActivityTracker
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiMethod
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.ui.SearchTextField
import com.intellij.util.ui.UIUtil
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.sql.TableUseKind
import io.github.ravivarmachaluvadi.reviewbuddy.sql.TableUseList
import java.awt.event.KeyEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import io.github.ravivarmachaluvadi.reviewbuddy.sql.TableUse
import java.awt.datatransfer.DataFlavor

/** The "Table" tab (phase 8e), the real panel in a headless IDE. */
class TablePanelTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private lateinit var panel: TablePanel
    private lateinit var model: BranchReviewModel
    private val opened = ArrayList<TableUse>()
    private val drawn = ArrayList<PsiMethod>()

    override fun setUp() {
        super.setUp()
        model = BranchReviewModel(project).also { Disposer.register(testRootDisposable, it) }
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

    /** A name of 48 letters was cut off at 300 pixels (phase 8). */
    fun testInANarrowWindowTheWholeNameOfTheTableShows() {
        ask("order_fulfilment_customer_contact_history_archive_by_month")
        val title = "order_fulfilment_customer_contact_history_archive_by_month: no use found in the code"
        WholeText.withEachKindOfMetrics { WholeText.assertShown(panel, title, *(150..900 step 25).toList().toIntArray(), 300, 150) }
        assertTrue(WholeText.assertShown(panel, panel.detail, 300).size > 1)
    }

    /** IntelliJ asks a toolbar's buttons again only after a key or a click: the first click on "Copy as Text" did nothing (seen in the test IDE). */
    fun testTheToolbarIsAskedAgainWhenTheAnswerArrives() {
        panel.find("orders")
        val before = ActivityTracker.getInstance().count
        await("the search didn't end") { !panel.searching }
        assertTrue("the buttons stay grey", ActivityTracker.getInstance().count > before)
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

    /** A panel whose searches end as the test says. */
    private fun panelWith(search: (String) -> TableUseList) = TablePanel(project, model, open = { }, draw = { }, search = { table, _ -> search(table) }).also { Disposer.register(testRootDisposable, it) }

    private fun reads(table: String, vararg labels: String) =
        TableUseList(table, labels.map { TableUse(TableUseKind.READS, "@Query", it, table, "/shop/A.java", 3, 40, key = "shop.${it.replace('.', '#')}") }, 9, 9)

    fun testTheBox() {
        val box = UIUtil.findComponentOfType(panel, SearchTextField::class.java)!!
        ask("orders")
        assertEquals("orders", box.text)
        fun press(key: Int) = KeyEvent(box.textEditor, KeyEvent.KEY_PRESSED, 0, 0, key, KeyEvent.CHAR_UNDEFINED).let { event -> box.textEditor.keyListeners.forEach { it.keyPressed(event) } }
        box.text = "nothing_here"
        press(KeyEvent.VK_A)
        assertEquals("orders", panel.asked)
        press(KeyEvent.VK_ENTER)
        assertEquals("nothing_here", panel.asked)
        await("the search didn't end") { !panel.searching }
    }

    /** Another table's places aren't an answer; the same table's stay until the new ones are there. */
    fun testWhatShowsWhileItSearches() {
        val gate = Semaphore(1)
        val slow = panelWith { table -> gate.acquire(); reads(table, "Dao.$table") }
        fun end() = PlatformTestUtil.waitWithEventsDispatching("the search didn't end", { !slow.searching }, 20)
        slow.find("orders")
        end()
        slow.find("orders")
        assertEquals("orders: 1 place that reads it found in the code", slow.title)
        assertTrue(slow.detail, slow.detail.startsWith("Making the list new…"))
        gate.release()
        end()
        slow.find("items")
        assertEquals("Finding who uses items…", slow.title)
        assertEquals(emptyList<String>(), slow.openRows())
        gate.release()
        end()
        assertEquals(listOf("Reads", "Dao.items"), slow.openRows())
    }

    /** The first search is through when the second starts, but the window hears of it only after that. */
    fun testAnOlderSearchDoesntCount() {
        val ended = CountDownLatch(1)
        val two = panelWith { table -> if (table == "new") error("no luck") else reads(table, "Dao.old").also { ended.countDown() } }
        two.find("old")
        assertTrue(ended.await(20, TimeUnit.SECONDS))
        Thread.sleep(300)
        two.find("new")
        await("the search didn't end") { !two.searching }
        assertEquals("Couldn't find who uses new: no luck", two.title)
        assertEquals(emptyList<TableRow>(), two.rows)
    }

    fun testNotAllFilesWereRead() {
        val few = panelWith { reads(it, "Dao.all").copy(files = 12, read = 4) }
        few.find("orders")
        await("the search didn't end") { !few.searching }
        assertTrue(few.detail, few.detail.startsWith("Only 4 of the 12 files with this name in them were read."))
    }

    fun testTheClassesOfALongListAreClosed() {
        val many = panelWith { table -> reads(table, *(1..26).map { "Dao${it % 2}.m$it" }.toTypedArray()) }
        many.find("orders")
        await("the search didn't end") { !many.searching }
        assertEquals(listOf("Reads", "Dao0", "Dao1"), many.openRows())
    }

    /** While the branch is compared again, the old marks stay. */
    fun testTheBranchsMarksComeAndGo() {
        ask("orders")
        fun marks() = panel.rows.flatMap { it.children }.filter { it.mark.isNotEmpty() }.map { "${it.label} ${it.mark}" }
        assertEquals(emptyList<String>(), marks())
        model.showForTests(TableTreeTest.branch(TableTreeTest.member("shop.Dao", "all()", ChangeKind.MODIFIED)))
        assertEquals(listOf("Dao.all modified in this branch"), marks())
        assertTrue("${panel.drawnRows()}", panel.drawnRows().any { "modified in this branch" in it.text })
        model.showForTests(ReviewSnapshot.Comparing)
        assertEquals(listOf("Dao.all modified in this branch"), marks())
        model.showForTests(ReviewSnapshot.Message("This project is not a git repository", ""))
        assertEquals(emptyList<String>(), marks())
    }

    fun testCopied() {
        ask("orders")
        panel.copy()
        val text = CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor)!!.lines()
        assertEquals("Review Buddy: who uses a table of ${project.name}", text.first())
        assertEquals(listOf("", "Writes · 1", "  Dao.clear · SQL in a string"), text.subList(3, 6))
    }
}
