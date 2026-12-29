package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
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
        assertEquals(listOf(null), at("notes.txt", "select * from ord|ers"))
    }
}
