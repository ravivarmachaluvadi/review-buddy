package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import com.intellij.toolWindow.ToolWindowHeadlessManagerImpl
import com.intellij.util.ui.UIUtil
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import io.github.ravivarmachaluvadi.reviewbuddy.sql.TableUses

/** Which table "Who uses this table" means at a place in an editor (phase 8e). */
class TableActionTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    /** The table at each `|` of [code]. */
    private fun at(file: String, code: String): List<String?> {
        val places = code.indices.filter { code[it] == '|' }.mapIndexed { i, at -> at - i }
        val psi = myFixture.configureByText(file, code.replace("|", ""))
        return places.map { TableUses(project).at(psi, it) }
    }

    fun testAnEntity() {
        assertEquals(
            listOf("sales.orders", "sales.orders", "order_tags", null, null),
            at("Order.java", "import jakarta.persistence.*;\n@Entity\n@Ta|ble(schema = \"sales\", name = \"orders\")\nclass Ord|er {\n    @CollectionTable(name = \"order|_tags\") java.util.Set<String> tags;\n    int cou|nt;\n    void pay() { St|ring s; }\n}"),
        )
        assertEquals(listOf("order_item"), at("OrderItem.java", "@jakarta.persistence.Entity class OrderItem| { }"))
        assertEquals(listOf(null), at("Plain.java", "class Pla|in { }"))
    }

    fun testQueriesInJava() {
        myFixture.addFileToProject("shop/Order.java", "package shop; import jakarta.persistence.*; @Entity @Table(name = \"orders\") public class Order { }")
        assertEquals(
            listOf("orders", "orders", "items", null, "items", "items", null),
            at("Dao.java", """
                import org.springframework.data.jpa.repository.Query;
                interface Dao {
                    @Query("select o from Ord|er o where o.st|ate = 1") Object open();
                    @Query(value = "select * from ite|ms i join tags t on t.id = i.id wh|ere 1 = 1", nativeQuery = true) Object items();
                    default void run() { jdbc.update("update " +
                        "items set n|ame = ?" + " where i|d = 1"); log.info("Items fr|om the shop"); }
                }
            """.trimIndent()),
        )
        myFixture.addFileToProject("shop/Item.java", "package shop; import jakarta.persistence.*; @Entity @Table(name = \"m_item\") public class Item { }")
        assertEquals(
            "a table of that name, though a class has it too",
            listOf("Item", "m_item"),
            at("Items.java", "import org.springframework.data.jpa.repository.Query; interface Items { @Query(value = \"select * from It|em\", nativeQuery = true) Object a(); @Query(\"select i from It|em i\") Object b(); }"),
        )
    }

    /** In the right-click menu only where a table is meant; from Find Action always, as the tab can be asked. */
    fun testWhereTheMenuHasIt() {
        myFixture.configureByText("Order.java", "@jakarta.persistence.Entity class Ord<caret>er { int count; }")
        fun shows(place: String): Boolean {
            val context = SimpleDataContext.builder().add(CommonDataKeys.PROJECT, project).add(CommonDataKeys.EDITOR, myFixture.editor).add(CommonDataKeys.PSI_FILE, myFixture.file).build()
            val event = AnActionEvent.createEvent(context, Presentation(), place, if (place == ActionPlaces.EDITOR_POPUP) ActionUiKind.POPUP else ActionUiKind.NONE, null)
            TableAction().update(event)
            return event.presentation.isEnabledAndVisible
        }
        assertTrue(shows(ActionPlaces.EDITOR_POPUP))
        assertTrue(shows(ActionPlaces.ACTION_SEARCH))
        myFixture.editor.caretModel.moveToOffset(myFixture.file.text.indexOf("count"))
        assertFalse(shows(ActionPlaces.EDITOR_POPUP))
        assertTrue(shows(ActionPlaces.ACTION_SEARCH))
    }

    /** The tab is there from the first question on; the next one goes to the same tab. */
    fun testTheTabComesOnce() {
        val windows = ToolWindowManager.getInstance(project) as ToolWindowHeadlessManagerImpl
        windows.doRegisterToolWindow(ReviewBuddyToolWindowFactory.ID)
        val contents = windows.getToolWindow(ReviewBuddyToolWindowFactory.ID)!!.contentManager
        try {
            for (table in listOf("orders", "items")) {
                TableAction.show(project, table)
                assertEquals(listOf(ReviewBuddyToolWindowFactory.TABLE_TAB), contents.contents.map { it.displayName })
                assertEquals(ReviewBuddyToolWindowFactory.TABLE_TAB, contents.selectedContent?.displayName)
                val panel = UIUtil.findComponentOfType(contents.contents.single().component, TablePanel::class.java)!!
                assertEquals(table, panel.asked)
                PlatformTestUtil.waitWithEventsDispatching("the search didn't end", { !panel.searching }, 20)
            }
        } finally {
            contents.removeAllContents(true)
            windows.unregisterToolWindow(ReviewBuddyToolWindowFactory.ID)
        }
    }

    fun testMappersAndSqlFiles() {
        assertEquals(
            listOf(null, "orders", "items", null, "archive"),
            at("OrderMapper.xml", "<mapper names|pace=\"shop.OrderMapper\">\n<select id=\"a\">select * from ord|ers o join ite|ms i on i.id = o.id wh|ere 1 = 1</select>\n<delete id=\"b\">delete from archive where i|d = 1</delete>\n</mapper>"),
        )
        assertEquals(
            listOf("orders", "orders", "tags", null),
            at("V1__a.sql", "create table ord|ers (id int, na|me int);\nalter table ta|gs add x int;\ninsert into a select b fr|om c;"),
        )
        assertEquals("between two statements", listOf(null, "b"), at("Two.xml", "<mapper namespace=\"shop.Two\">\n<select id=\"a\">select * from a</select>\n<!-- wh|at b is for -->\n<select id=\"b\">sel|ect * from b</select>\n</mapper>"))
        assertEquals(listOf(null), at("notes.txt", "select * from ord|ers"))
    }
}
