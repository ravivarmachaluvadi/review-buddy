package io.github.ravivarmachaluvadi.reviewbuddy.psi

import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElement
import com.intellij.psi.augment.PsiAugmentProvider
import com.intellij.psi.impl.light.LightPsiClassBuilder
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/**
 * The mapper compares the base and branch text of one Java file member by member. Each test edits [BASE] in one way
 * and checks the exact list of changed members, so a wrong extra member shows up as clearly as a missing one.
 */
class ChangedSymbolMapperTest : LightJavaCodeInsightFixtureTestCase() {

    private fun map(base: String?, branch: String?): FileMapping =
        ChangedSymbolMapper(project).map("OrderService.java", base, branch)

    /** One line per changed member, e.g. "OrderService.placeOrder(Order) MODIFIED", sorted. */
    private fun FileMapping.summary(): List<String> = members.map { m ->
        val owner = m.classFqn.substringAfterLast('.')
        if (m.type == MemberType.CLASS) "class $owner ${m.kind}" else "$owner.${m.signature} ${m.kind}"
    }.sorted()

    private fun String.edit(old: String, new: String): String {
        assertTrue("fixture text must contain: $old", contains(old))
        return replace(old, new)
    }

    /** Phase 7m, gravitee-api-management #25185: Lombok's plugin adds the class `@Builder` makes to IntelliJ's view of the file; nobody wrote it. */
    fun testAClassAnotherPluginMakesUpIsNotAChange() {
        val lombok = object : PsiAugmentProvider() {
            override fun <T : PsiElement> getAugments(element: PsiElement, type: Class<T>, nameHint: String?): List<T> {
                if (type != PsiClass::class.java || element !is PsiClass || element.name != "OrderService") return emptyList()
                return listOf(type.cast(object : LightPsiClassBuilder(element, "OrderServiceBuilder") {
                    override fun getQualifiedName() = "shop.OrderService.OrderServiceBuilder"
                }.also { it.containingClass = element }))
            }
        }
        PsiAugmentProvider.EP_NAME.point.registerExtension(lombok, testRootDisposable)
        val file = ChangedSymbolMapper.parse(project, "OrderService.java", BASE)
        assertTrue("IntelliJ shows the made-up class", file.classes.single().innerClasses.any { it.name == "OrderServiceBuilder" })
        assertFalse(map(null, BASE).summary().any { "Builder" in it })
        assertFalse(map(BASE, null).summary().any { "Builder" in it })
    }

    /** Phase 7o, CloudStack #14270: two overloads whose types have the same short name; a change in one is none of the other. */
    fun testOverloadsWhoseTypesHaveTheSameShortName() {
        val store = "    void on(Store.Event e) { store(); }\n"
        val order = "    void on(Order.Event e) { order(); }\n"
        fun snapshot(vararg methods: String) = "package shop;\nclass Snapshot {\n${methods.joinToString("")}}\n"
        val both = snapshot(store, order)
        assertEquals(listOf("Snapshot.on(Order.Event) MODIFIED"), map(both, both.edit("order();", "order(); more();")).summary())
        assertEquals("moved", emptyList<String>(), map(both, snapshot(order, store)).summary())
        assertEquals("a new one above the old one", listOf("Snapshot.on(Order.Event) ADDED"), map(snapshot(store), snapshot(order, store)).summary())
        assertEquals("the first one goes", listOf("Snapshot.on(Store.Event) DELETED"), map(both, snapshot(order)).summary())
        assertEquals("one alone keeps its short name", listOf("Snapshot.on(Event) MODIFIED"), map(snapshot(store), snapshot(store.edit("store();", "more();"))).summary())
        assertEquals(2, map(both, both.edit("store();", "a();").edit("order();", "b();")).members.map { it.key }.toSet().size)
        val typed = snapshot("    <T extends Store> void put(T t) { store(); }\n", "    <T extends Order> void put(T t) { order(); }\n")
        assertEquals(listOf("Snapshot.put(T extends Order) MODIFIED"), map(typed, typed.edit("order();", "more();")).summary())
    }

    fun testUnchangedFileReportsNothing() {
        val result = map(BASE, BASE)
        assertEquals(emptyList<String>(), result.summary())
        assertFalse(result.mechanical)
    }

    fun testBodyEditIsModified() {
        val branch = BASE.edit("return repository.save(order);", "return repository.saveAndFlush(order);")
        assertEquals(listOf("OrderService.placeOrder(Order) MODIFIED"), map(BASE, branch).summary())
    }

    fun testAddedAndDeletedMethods() {
        val branch = BASE
            .edit(FIND_ALL, "")
            .edit("    public Order placeOrder(", "    public void cancel(Order order) {\n        order.cancel();\n    }\n\n    public Order placeOrder(")
        assertEquals(
            listOf("OrderService.cancel(Order) ADDED", "OrderService.findAll() DELETED"),
            map(BASE, branch).summary(),
        )
    }

    fun testParameterChangeIsSignatureChanged() {
        val branch = BASE
            .edit("BigDecimal calculateTotal(Order order) {", "BigDecimal calculateTotal(Order order, BigDecimal discount) {")
            .edit("return total;", "return total.subtract(discount);")
        assertEquals(listOf("OrderService.calculateTotal(Order, BigDecimal) SIGNATURE_CHANGED"), map(BASE, branch).summary())
    }

    fun testReturnTypeChangeIsSignatureChanged() {
        val branch = BASE.edit("public List<Order> findAll()", "public Collection<Order> findAll()")
        assertEquals(listOf("OrderService.findAll() SIGNATURE_CHANGED"), map(BASE, branch).summary())
    }

    fun testVisibilityChangeIsSignatureChanged() {
        val branch = BASE.edit("    BigDecimal calculateTotal(", "    public BigDecimal calculateTotal(")
        assertEquals(listOf("OrderService.calculateTotal(Order) SIGNATURE_CHANGED"), map(BASE, branch).summary())
    }

    fun testNewOverloadLeavesTheOriginalAlone() {
        val overload = """
            |    public Order placeOrder(Order order, String couponCode) {
            |        order.applyCoupon(couponCode);
            |        return placeOrder(order);
            |    }
            |
            |    BigDecimal calculateTotal(""".trimMargin()
        val branch = BASE.edit("    BigDecimal calculateTotal(", overload)
        assertEquals(listOf("OrderService.placeOrder(Order, String) ADDED"), map(BASE, branch).summary())
    }

    fun testReorderedMethodsAreNotChanges() {
        val branch = BASE.edit(FIND_ALL, "").edit("    public Order placeOrder(", FIND_ALL.trimStart('\n') + "\n\n    public Order placeOrder(")
        assertEquals(emptyList<String>(), map(BASE, branch).summary())
    }

    /** git's changed-line blocks often take in the closing brace of the method above; comparing members must not. */
    fun testMethodInsertedRightAfterAnotherFlagsOnlyTheNewOne() {
        val rush = """
            |        return repository.save(order);
            |    }
            |
            |    public Order placeRushOrder(Order order) {
            |        order.setRush(true);
            |        order.setTotal(calculateTotal(order));
            |        return repository.save(order);
            |    }""".trimMargin()
        val branch = BASE.edit("        return repository.save(order);\n    }", rush)
        assertEquals(listOf("OrderService.placeRushOrder(Order) ADDED"), map(BASE, branch).summary())
    }

    fun testWhitespaceOnlyReformatIsMechanical() {
        val branch = BASE
            .edit("for (Item item : order.getItems()) {", "for(Item item:order.getItems())\n        {")
            .edit("BigDecimal total = BigDecimal.ZERO;", "BigDecimal total=BigDecimal.ZERO;\n")
        val result = map(BASE, branch)
        assertEquals(listOf("OrderService.calculateTotal(Order) MECHANICAL"), result.summary())
        assertTrue("only whitespace changed, so the whole file is Mechanical", result.mechanical)
    }

    fun testWhitespaceInsideAStringIsNotMechanical() {
        val base = "class Label {\n    String text() {\n        return \"Order total\";\n    }\n}\n"
        val branch = base.edit("\"Order total\"", "\"Order  total\"")
        val result = map(base, branch)
        assertEquals(listOf("Label.text() MODIFIED"), result.summary())
        assertFalse(result.mechanical)
    }

    fun testImportOnlyChangeMakesTheFileMechanical() {
        val base = BASE.edit("import java.util.List;", "import java.util.List;\nimport java.util.Map;")
        val branch = BASE.edit("import java.math.BigDecimal;\nimport java.util.List;", "import java.util.List;\nimport java.math.BigDecimal;")
        val result = map(base, branch)
        assertEquals(emptyList<String>(), result.summary())
        assertTrue("removing an unused import and reordering imports is Mechanical", result.mechanical)
    }

    /** Same code, but `List` now means a different class: telling the reviewer to skip this would be wrong. */
    fun testImportSwappedToAnotherClassIsNotMechanical() {
        val branch = BASE.edit("import java.util.List;", "import java.awt.List;")
        val result = map(BASE, branch)
        assertEquals(emptyList<String>(), result.summary())
        assertFalse(result.mechanical)
    }

    fun testFieldsConstructorsAndNestedClasses() {
        val base = BASE.edit(FIND_ALL, FIND_ALL + "\n\n    static class Line {\n        int qty;\n        int total() {\n            return qty;\n        }\n    }")
        val branch = base
            .edit("private final OrderRepository repository;", "private final OrderRepository repository;\n    private final Clock clock;")
            .edit("public OrderService(OrderRepository repository) {", "public OrderService(OrderRepository repository, Clock clock) {\n        this.clock = clock;")
            .edit("            return qty;", "            return qty * 2;")
        assertEquals(
            listOf(
                "Line.total() MODIFIED",
                "OrderService.OrderService(OrderRepository, Clock) SIGNATURE_CHANGED",
                "OrderService.clock ADDED",
            ),
            map(base, branch).summary(),
        )
    }

    fun testNewFileReportsEveryMemberAsAdded() {
        assertEquals(
            listOf(
                "OrderService.OrderService(OrderRepository) ADDED",
                "OrderService.calculateTotal(Order) ADDED",
                "OrderService.findAll() ADDED",
                "OrderService.placeOrder(Order) ADDED",
                "OrderService.repository ADDED",
                "class OrderService ADDED",
            ),
            map(null, BASE).summary(),
        )
    }

    fun testDeletedFileReportsEveryMemberAsDeleted() {
        val result = map(BASE, null)
        assertEquals(6, result.members.size)
        assertTrue(result.summary().toString(), result.members.all { it.kind == ChangeKind.DELETED })
    }

    fun testLinesPointAtTheMemberName() {
        val branch = "// a comment that pushes every line down by one\n" +
            BASE.edit("return repository.save(order);", "return repository.saveAndFlush(order);")
        val member = map(BASE, branch).members.single()
        assertEquals(lineOf(branch, "public Order placeOrder("), member.line)
        assertEquals(lineOf(BASE, "public Order placeOrder("), member.baseLine)
    }

    fun testAnonymousClassMethodsBelongToTheEnclosingMethod() {
        val base = "class Jobs {\n    Runnable job() {\n        return new Runnable() {\n            public void run() {\n                System.out.println(1);\n            }\n        };\n    }\n}\n"
        val branch = base.edit("println(1)", "println(2)")
        assertEquals(listOf("Jobs.job() MODIFIED"), map(base, branch).summary())
    }

    fun testRecordMethodChangeIsFound() {
        val base = "package shop;\n\npublic record Money(java.math.BigDecimal amount) {\n    public Money plus(Money other) {\n        return new Money(amount.add(other.amount));\n    }\n}\n"
        val branch = base.edit("amount.add(other.amount)", "amount.add(other.amount()).stripTrailingZeros()")
        assertEquals(listOf("Money.plus(Money) MODIFIED"), map(base, branch).summary())
    }

    /** Phase 7j: a record's short constructor writes no parameters, but it takes the record's values. */
    fun testARecordsShortConstructorIsNamedByItsValues() {
        val base = "package shop;\n\npublic record Range(long from, java.util.List<String> names) {\n    public Range {\n        if (from < 0) throw new IllegalArgumentException();\n    }\n}\n"
        val member = map(base, base.edit("from < 0", "from < 1")).members.single()
        assertEquals("shop.Range#Range(long,List)", member.key)
        assertEquals("Range(long, List)", member.signature)
    }

    fun testClassAnnotationChangeIsAClassChangeAndAnnotationsAreReported() {
        val base = BASE.edit("public class OrderService {", "@Service\npublic class OrderService {")
        val branch = BASE.edit("public class OrderService {", "@Service\n@Transactional\npublic class OrderService {")
        val result = map(base, branch)
        assertEquals(listOf("class OrderService MODIFIED"), result.summary())
        assertEquals(setOf("Service", "Transactional"), result.classAnnotations)
    }

    fun testKeyIsStableAcrossOverloadsAndGenerics() {
        val branch = BASE.edit("public List<Order> findAll()", "public List<Order> findAll(java.util.Map<String, List<Order>> filter, int... ids)")
        val member = map(BASE, branch).members.single()
        assertEquals("shop.OrderService#findAll(Map,int[])", member.key)
    }

    private fun lineOf(text: String, marker: String): Int = text.substring(0, text.indexOf(marker)).count { it == '\n' }

    companion object {
        private const val FIND_ALL = "\n\n    public List<Order> findAll() {\n        return repository.findAll();\n    }"

        val BASE = """
            |package shop;
            |
            |import java.math.BigDecimal;
            |import java.util.List;
            |
            |public class OrderService {
            |    private final OrderRepository repository;
            |
            |    public OrderService(OrderRepository repository) {
            |        this.repository = repository;
            |    }
            |
            |    public Order placeOrder(Order order) {
            |        order.setTotal(calculateTotal(order));
            |        return repository.save(order);
            |    }
            |
            |    BigDecimal calculateTotal(Order order) {
            |        BigDecimal total = BigDecimal.ZERO;
            |        for (Item item : order.getItems()) {
            |            total = total.add(item.getPrice());
            |        }
            |        return total;
            |    }$FIND_ALL
            |}
            |""".trimMargin()
    }
}
