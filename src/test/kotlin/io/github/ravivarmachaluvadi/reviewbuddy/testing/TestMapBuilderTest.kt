package io.github.ravivarmachaluvadi.reviewbuddy.testing

import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.graph.DemoShop
import io.github.ravivarmachaluvadi.reviewbuddy.graph.DemoShop.Changed
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintInput
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperStatements
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperXml

/** Which of a branch's changes the "What to test" tab is about, with the tests found for each (phase 7a). */
class TestMapBuilderTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun build(changed: List<Changed>, unchanged: Map<String, String> = emptyMap(), extra: List<FileReview> = emptyList()): TestMap {
        val shop = DemoShop.changeMap(myFixture, changed, unchanged)
        val map = ChangeMap(BranchDiff("feature/x", "master", "1a2b3c4d", (shop.files + extra).map { it.file }), shop.files + extra)
        val inputs = changed.zip(shop.files).map { (texts, review) ->
            HintInput(review.file.path, review.file.path, review.file.status, texts.base?.trimIndent(), texts.branch?.trimIndent(), review.members)
        }
        return TestMapBuilder(project).build(map, inputs)
    }

    private fun words(map: TestMap) = map.methods.map { (key, tests) -> "${key.substringAfterLast('.')} ${tests?.let { found -> found.tests.joinToString { it.display }.ifEmpty { "none" } } ?: "not there"}" }

    fun testEachChangedMethodOfTheMainCode() {
        val test = "package shop.order; class DiscountTest { @Test void vip() { new shop.discount.DiscountPolicy(10).apply(1, \"VIP\"); } }"
        val map = build(DemoShop.DEMO, DemoShop.DEMO_UNCHANGED + ("src/main/java/shop/order/DiscountTest.java" to test))
        assertEquals(
            listOf(
                "DiscountPolicy#DiscountPolicy(int) DiscountTest.vip",
                "DiscountPolicy#apply(long,String) DiscountTest.vip",
                "OrderController#create(Order,String) none",
                "OrderController#total(Long) none",
                "OrderService#OrderService(OrderRepository,DiscountPolicy) none",
                "OrderService#placeOrder(Order,String) none",
                "OrderService#calculateTotal(Order) none",
                "OrderService#applyDiscount(Order,String) none",
            ),
            words(map),
        )
        assertEquals("deleted, whitespace-only and test methods aren't in it", 8, map.methods.size)
        assertEquals(listOf("branch `discountCode != null`: with null and with a value"), map.points.getValue("shop.order.OrderService#placeOrder(Order,String)").map { it.text })
        assertTrue(map.testCode)
    }

    /** An interface's method has nothing to run; one with a query has. */
    fun testAMethodWithoutABody() {
        val map = build(
            listOf(
                Changed("src/main/java/shop/Orders.java", null, "package shop; public interface Orders { int open(); }"),
                Changed("src/main/java/shop/OrderRepo.java", null, "package shop; public interface OrderRepo { @Query(\"select 1\") int open(); }"),
            ),
        )
        assertEquals(listOf("OrderRepo#open() none"), words(map))
        assertFalse("nothing here is a test", map.testCode)
    }

    fun testAMethodThatIsNotInTheOpenProject() {
        val file = Changed("src/main/java/shop/Gone.java", null, "package shop; public class Gone { void a() { } }")
        val map = DemoShop.changeMap(myFixture, listOf(file))
        com.intellij.openapi.application.WriteAction.runAndWait<Exception> { myFixture.findFileInTempDir("shop/Gone.java").delete(this) }
        val input = HintInput(file.path, file.path, FileChangeStatus.ADDED, null, file.branch, map.files.single().members)
        assertEquals(listOf("Gone#a() not there"), words(TestMapBuilder(project).build(map, listOf(input))))
    }

    /** A statement of a mapper file is reached where its mapper method is called; a fragment where a statement with it is. */
    fun testAStatementOfAMapperFile() {
        fun xml(open: String, columns: String) = "<mapper namespace=\"shop.OrderMapper\"><sql id=\"cols\">$columns</sql><select id=\"open\">$open</select><select id=\"all\"><include refid=\"cols\"/></select><select id=\"lost\">$open</select></mapper>"
        val path = "src/main/resources/OrderMapper.xml"
        val (old, new) = xml("select 1", "a") to xml("select 2", "b")
        val review = FileReview(
            ChangedFile(path, null, FileChangeStatus.MODIFIED, 1, 1, false), MapperStatements.map(old, new)!!.members, false,
            ImportanceGroups.classify(path, emptySet(), mechanical = false), mapper = true, mapperFile = MapperXml.parse(new),
        )
        val map = build(
            emptyList(),
            mapOf(
                "src/main/java/shop/OrderMapper.java" to "package shop; public interface OrderMapper { int open(); int all(); }",
                "src/main/java/shop/OrderMapperTest.java" to "package shop; class OrderMapperTest { OrderMapper mapper; @Test void opens() { mapper.open(); } @Test void lists() { mapper.all(); } }",
            ),
            listOf(review),
        )
        assertEquals(listOf("OrderMapper#sql:cols OrderMapperTest.lists", "OrderMapper#sql:lost not there", "OrderMapper#sql:open OrderMapperTest.opens"), words(map))
        assertEquals(setOf("shop.OrderMapper#sql:cols", "shop.OrderMapper#sql:open", "shop.OrderMapper#sql:lost"), map.points.keys)
    }

    /** The statement written for Oracle only runs when the same mapper method is called. */
    fun testAStatementForOneDatabase() {
        fun xml(open: String) = "<mapper namespace=\"shop.OrderMapper\"><select id=\"open\" databaseId=\"mysql\">select 1</select><select id=\"open\" databaseId=\"oracle\">$open</select></mapper>"
        val path = "src/main/resources/OrderMapper.xml"
        val review = FileReview(
            ChangedFile(path, null, FileChangeStatus.MODIFIED, 1, 1, false), MapperStatements.map(xml("select 1"), xml("select 2"))!!.members, false,
            ImportanceGroups.classify(path, emptySet(), mechanical = false), mapper = true, mapperFile = MapperXml.parse(xml("select 2")),
        )
        val map = build(
            emptyList(),
            mapOf(
                "src/main/java/shop/OrderMapper.java" to "package shop; public interface OrderMapper { int open(); }",
                "src/main/java/shop/OrderMapperTest.java" to "package shop; class OrderMapperTest { OrderMapper mapper; @Test void opens() { mapper.open(); } }",
            ),
            listOf(review),
        )
        assertEquals(listOf("OrderMapper#sql:open (oracle) OrderMapperTest.opens"), words(map))
    }
}
