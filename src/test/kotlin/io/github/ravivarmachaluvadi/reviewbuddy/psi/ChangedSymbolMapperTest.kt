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

    /**
     * Phase 7p, kestra #14505: IntelliJ counts a `//` comment as part of the member below it. When that member goes, or a new one comes in
     * between, the comment stays where it is and stands above another member, which nobody has changed.
     */
    fun testACommentThatStaysIsNoChangeOfTheMemberBelowIt() {
        fun file(vararg lines: String) = "package shop;\npublic class OrderService {\n${lines.joinToString("\n")}\n}\n"
        val stores = "    // Stores\n    private Object store;\n"
        val base = file(stores, "    // Services", "    private Object gone;", "    private Object kept;", "", "    // Reading", "    void read() { }")
        assertEquals(listOf("OrderService.gone DELETED"), map(base, base.edit("    private Object gone;\n", "")).summary())
        assertEquals(listOf("OrderService.gone ADDED"), map(base.edit("    private Object gone;\n", ""), base).summary())
        assertEquals(listOf("OrderService.load() ADDED"), map(base, base.edit("    void read() { }", "    void load() { }\n    void read() { }")).summary())
        assertEquals("above nothing any more", listOf("OrderService.read() DELETED"), map(base, base.edit("    void read() { }", "")).summary())
        assertEquals("the member below it is changed too", listOf("OrderService.gone DELETED", "OrderService.kept SIGNATURE_CHANGED"), map(base, base.edit("    private Object gone;\n    private Object kept;", "    private String kept;")).summary())
        assertEquals("a comment that says something else is a change", listOf("OrderService.read() MODIFIED"), map(base, base.edit("// Reading", "// Reading, slowly")).summary())
        assertEquals("a new comment is one too", listOf("OrderService.kept MODIFIED"), map(base, base.edit("    private Object kept;", "    // used once\n    private Object kept;")).summary())
        assertEquals("also with words that stand above another member", listOf("OrderService.kept MODIFIED"), map(base, base.edit("    private Object kept;", "    // Reading\n    private Object kept;")).summary())
        val twice = base.edit("    // Reading", "    // Reading\n    // Reading").edit("    private Object kept;", "    // Reading\n    private Object kept;")
        val other = base.edit("    private Object kept;", "    // Reading\n    // Reading\n    private Object kept;")
        assertEquals("one of two moves to a member that has one", listOf("OrderService.kept MODIFIED", "OrderService.read() MODIFIED"), map(twice, other).summary().sorted())
        assertEquals("a comment that nothing is above or below", listOf("class OrderService MODIFIED"), map(base, base.edit("    void read() { }", "    void read() { }\n\n    // the end")).summary())
        val classes = "package shop;\n// Orders\nclass Gone { }\nclass Kept {\n    // Parts\n    int gone;\n    static class Part { }\n}\n"
        assertEquals("above a class inside the class", listOf("Kept.gone DELETED"), map(classes, classes.edit("    int gone;\n", "")).summary())
        assertEquals("above a class of the file", listOf("class Gone DELETED"), map(classes, classes.edit("class Gone { }\n", "")).summary())
    }

    /** Phase 7p: members written in ways that no pull request so far had changed. */
    fun testUnusualMembers() {
        val wanted = StringBuilder()
        val found = StringBuilder()
        fun check(what: String, expected: String, actual: String) {
            wanted.appendLine("$what: $expected")
            found.appendLine("$what: $actual")
        }
        fun changed(base: String, from: String, to: String) = map(base, base.edit(from, to)).summary().joinToString(", ")
        val fields = "package shop;\nclass A {\n    int a = 1, b = 2;\n}\n"
        check("one of two in a line", "A.b MODIFIED", changed(fields, "b = 2", "b = 3"))
        check("their type", "A.a SIGNATURE_CHANGED, A.b SIGNATURE_CHANGED", changed(fields, "int a", "long a"))
        check("one more in the line", "A.d ADDED", changed(fields, "b = 2;", "b = 2, d = 3;"))
        check("the first one goes", "A.a DELETED", changed(fields, "int a = 1, b", "int b"))
        val op = "package shop;\nenum Op {\n    // Adds\n    ADD(1) { int go() { return 1; } },\n    SUB(2);\n    Op(int n) { }\n    int go() { return 0; }\n}\n"
        check("what a constant is made with", "Op.SUB MODIFIED", changed(op, "SUB(2)", "SUB(3)"))
        check("a constant's own code", "Op.ADD MODIFIED", changed(op, "return 1;", "return 2;"))
        check("a new constant", "Op.MUL ADDED", changed(op, "SUB(2);", "SUB(2), MUL(3);"))
        check("the first constant goes, its comment stays", "Op.ADD DELETED", changed(op, "ADD(1) { int go() { return 1; } },\n", ""))
        val range = "package shop;\nrecord Range(int low, int high) {\n    Range { if (low > high) throw null; }\n    int size() { return high - low; }\n}\n"
        check("a record's checks", "Range.Range(int, int) MODIFIED", changed(range, "low > high", "low >= high"))
        check("one more value", "Range.Range(int, int, int) SIGNATURE_CHANGED, class Range MODIFIED", changed(range, "int high)", "int high, int step)"))
        val note = "package shop;\n@interface Note {\n    int value() default 1;\n    String text();\n}\n"
        check("an annotation's default", "Note.value() MODIFIED", changed(note, "default 1", "default 2"))
        val start = "package shop;\nclass A {\n    static { go(1); }\n    { go(2); }\n    static void go(int n) { }\n}\n"
        check("code that belongs to no method", "class A MODIFIED", changed(start, "go(1)", "go(3)"))
        check("a file without a class", "OrderService.greet(String) MODIFIED", changed("void main() { greet(\"a\"); }\n\nvoid greet(String name) { }\n", "name) { }", "name) { main(); }"))
        val sealed = "package shop;\nsealed interface Shape permits Circle, Square { }\nrecord Circle() implements Shape { }\nrecord Square() implements Shape { }\n"
        check("what may extend it", "class Shape MODIFIED", changed(sealed, "permits Circle, Square", "permits Circle"))
        assertEquals(wanted.toString(), found.toString())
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

    /** DataEase's `AiToolProtocol.Definition`: one more value, and the old constructor is written out, so that its callers go on as before. */
    fun testARecordsShortConstructorWrittenOutIsStillTheSame() {
        val base = "package shop;\n\npublic record Range(long from, java.util.List<String> names) {\n    public Range { names = java.util.List.copyOf(names); }\n}\n"
        val old = "public Range(long from, java.util.List<String> names) { this(from, names, 1); }"
        val more = base.edit("names) {", "names, int step) {")
        assertEquals(
            listOf("Range.Range(long, List) MODIFIED", "Range.Range(long, List, int) ADDED", "class Range MODIFIED"),
            map(base, more.edit("public Range {", "$old\n    public Range {")).summary(),
        )
        val long = base.edit("public Range {", "public Range(long from, java.util.List<String> names) {").edit("names = java", "this.from = from; this.names = java")
        assertEquals("the long form", listOf("Range.Range(long, List) MODIFIED"), map(base, long).summary())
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

    /**
     * Phase 7p, dependency-track #6516: `convert(Component)` stands twice in a class, for two classes of that name in two packages. Each
     * version may have both or only one of them, and the one that isn't changed must not be taken for the other.
     */
    fun testTwoMethodsWhoseTypesOnlyDifferByPackage() {
        val mine = "    int of(Order o) { return 1; }\n"
        val theirs = "    int of(stock.Order o) { return 2; }\n"
        fun file(vararg methods: String, imports: String = "import shop.model.Order;\n") = "package shop;\n${imports}public class OrderService {\n${methods.joinToString("")}}\n"
        fun lines(mapping: FileMapping) = mapping.members.map { "${it.kind} ${it.baseLine} ${it.line}" }
        val both = file(mine, theirs)
        assertEquals("the first of the two", listOf("OrderService.of(shop.model.Order) MODIFIED"), map(both, both.edit("return 1", "return 3")).summary())
        val second = map(both, both.edit("return 2", "return 3"))
        assertEquals("the second", listOf("OrderService.of(stock.Order) MODIFIED"), second.summary())
        assertEquals(listOf("MODIFIED 4 4"), lines(second))
        assertEquals("they change places", emptyList<String>(), map(both, file(theirs, mine)).summary())
        val added = map(file(mine), file(theirs, mine))
        assertEquals("a second one above it", listOf("OrderService.of(stock.Order) ADDED"), added.summary())
        assertEquals(listOf("ADDED null 3"), lines(added))
        assertEquals("the first goes", listOf("OrderService.of(shop.model.Order) DELETED"), map(both, file(theirs)).summary())
        assertEquals("the second goes", listOf("OrderService.of(stock.Order) DELETED"), map(both, file(mine)).summary())
        assertEquals("one alone is called by the short name", listOf("OrderService.of(Order) MODIFIED"), map(file(theirs), file(theirs.edit("2", "3"))).summary())
        val all = map(both, both.edit("return 1", "return 3").edit("return 2", "return 4"))
        assertEquals(2, all.members.map { it.key }.toSet().size)
        assertEquals("their edits are kept apart", all.members.map { it.key }.toSet(), all.edits.keys)

        // Written without a package and without an import, a deleted one still doesn't take the name of the one that stays
        val gone = map(file(mine, theirs, imports = ""), file(theirs.edit("2", "3"), imports = ""))
        assertEquals(listOf("OrderService.of(Order) DELETED", "OrderService.of(Order) MODIFIED"), gone.summary())
        assertEquals(2, gone.members.map { it.key }.toSet().size)
    }

    /** A class moves to another package, and the method that takes one is the same method as before. */
    fun testAMethodWhoseTypeMovesToAnotherPackage() {
        fun file(from: String, returns: Int) = "package shop;\nimport $from.Order;\npublic class OrderService {\n    int of(Order o) { return $returns; }\n}\n"
        val moved = map(file("shop.model", 1), file("stock", 2))
        assertEquals(listOf("OrderService.of(Order) MODIFIED"), moved.summary())
    }

    /** The same with a type parameter, which can stand for two things, and with brackets behind the name. */
    fun testTwoMethodsWhoseTypesAreWrittenTheSame() {
        val base = "package shop;\npublic class OrderService {\n    <T extends Number> int check(T t) { return 1; }\n    <T extends CharSequence> int check(T t) { return 2; }\n" +
            "    int put(byte b) { return 3; }\n    int put(byte b[]) { return 4; }\n}\n"
        assertEquals(listOf("OrderService.check(T extends CharSequence) MODIFIED"), map(base, base.edit("return 2", "return 5")).summary())
        assertEquals(listOf("OrderService.put(byte[]) MODIFIED"), map(base, base.edit("return 4", "return 5")).summary())
        assertEquals(listOf("OrderService.put(byte) DELETED"), map(base, base.edit("    int put(byte b) { return 3; }\n", "")).summary())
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
