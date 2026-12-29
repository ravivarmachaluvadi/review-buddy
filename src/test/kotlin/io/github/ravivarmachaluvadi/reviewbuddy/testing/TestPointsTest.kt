package io.github.ravivarmachaluvadi.reviewbuddy.testing

import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintInput
import io.github.ravivarmachaluvadi.reviewbuddy.hints.rules.ChangedText
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedSymbolMapper
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperStatements

/** What a test of a changed method should try, read from what the change added (phase 7a). */
class TestPointsTest : LightJavaCodeInsightFixtureTestCase() {

    private fun points(base: String?, branch: String, wrap: (String) -> String = { "package shop;\nclass A {\n$it\n}\n" }): List<String> {
        val (old, new) = base?.let(wrap) to wrap(branch)
        val members = ChangedSymbolMapper(project).map("A.java", old, new).members
        val file = ChangedText(project, HintInput("src/main/java/shop/A.java", "src/main/java/shop/A.java", if (base == null) FileChangeStatus.ADDED else FileChangeStatus.MODIFIED, old, new, members))
        return TestPoints.of(file).values.flatten().map { it.text }
    }

    fun testANewBranch() {
        assertEquals(listOf("branch `vip`: true and false"), points("void a(boolean vip) { }", "void a(boolean vip) { if (vip) { b(); } }"))
        assertEquals("the same condition as before is not new", emptyList<String>(), points("void a(boolean vip) { if (vip) { b(); } }", "void a(boolean vip) { if ( vip ) { c(); } }"))
        assertEquals(listOf("branch `vip`: true and false"), points("int a(boolean vip) { return 1; }", "int a(boolean vip) { return vip ? 1 : 2; }"))
        assertEquals(listOf("branch `code != null`: with null and with a value"), points("void a(String code) { }", "void a(String code) { if (code != null) b(); }"))
    }

    fun testALimitValueWithTheNumbersOnBothSidesOfIt() {
        fun limit(condition: String) = points("boolean a(int n) { return true; }", "boolean a(int n) { return $condition; }").single()
        assertEquals("limit `n > 100`: try 100 and 101", limit("n > 100"))
        assertEquals("limit `n >= 100`: try 99 and 100", limit("n >= 100"))
        assertEquals("limit `n < 1_000L`: try 999 and 1000", limit("n < 1_000L"))
        assertEquals("limit `n <= -1`: try -1 and 0", limit("n <= -1"))
        assertEquals("the number on the left", "limit `100 < n`: try 100 and 101", limit("100 < n"))
        assertEquals("limit `n > MAX`: try exactly the limit, and just past it", limit("n > MAX"))
        assertEquals("limit `n > 0.5`: try exactly the limit, and just past it", limit("n > 0.5"))
        assertEquals("limit `a.compareTo(b) > 0`: try equal, smaller and larger", limit("a.compareTo(b) > 0"))
        assertEquals("limit `Math.max(n, 0)`: try below, at and above the limit", points("int a(int n) { return n; }", "int a(int n) { return Math.max(n, 0); }").single())
    }

    fun testAChangedLimitCountsAndALoopsOwnConditionDoesNot() {
        assertEquals(listOf("limit `n > 200`: try 200 and 201"), points("void a(int n) { if (n > 100) b(); }", "void a(int n) { if (n > 200) b(); }"))
        assertEquals(emptyList<String>(), points("void a(int n) { }", "void a(int n) { for (int i = 0; i < 10; i++) b(); }"))
    }

    fun testAConditionWithSeveralParts() {
        assertEquals(
            listOf("branch `vip && n > 10`: true and false", "limit `n > 10`: try 10 and 11"),
            points("void a(boolean vip, int n) { }", "void a(boolean vip, int n) { if (vip && n > 10) b(); }"),
        )
    }

    fun testANewException() {
        assertEquals(
            listOf("limit `n <= 0`: try 0 and 1", "exception `IllegalArgumentException` when `n <= 0`"),
            points("void a(int n) { }", "void a(int n) { if (n <= 0) throw new IllegalArgumentException(\"n\"); }"),
        )
        assertEquals("another message is no new exception", emptyList<String>(), points("void a() { throw new IllegalStateException(\"a\"); }", "void a() { throw new IllegalStateException(\"b\"); }"))
        assertEquals(listOf("branch `ok`: true and false", "exception `IllegalStateException` when not `ok`"), points("void a(boolean ok) { }", "void a(boolean ok) { if (ok) { b(); } else { throw new IllegalStateException(); } }"))
        assertEquals(listOf("exception `NotFound` when `find(id)` finds nothing"), points("int a(int id) { return 1; }", "int a(int id) { return find(id).orElseThrow(() -> new NotFound(id)); }"))
        assertEquals(listOf("exception `NotFound` when `find(id)` finds nothing"), points("int a(int id) { return 1; }", "int a(int id) { return find(id).orElseThrow(NotFound::new); }"))
        assertEquals(listOf("a failure caught: make it throw `IOException`"), points("void a() { b(); }", "void a() { try { b(); } catch (IOException e) { c(); } }"))
    }

    fun testNewCases() {
        assertEquals(
            listOf("switch on `type`: case `NEW`, `PAID`, and a value with no case"),
            points("void a(T type) { }", "void a(T type) { switch (type) { case NEW: b(); break; case PAID: c(); } }"),
        )
        assertEquals(
            listOf("switch on `type`: case `PAID`"),
            points("void a(T type) { switch (type) { case NEW -> b(); default -> d(); } }", "void a(T type) { switch (type) { case NEW -> b(); case PAID -> c(); default -> d(); } }"),
        )
    }

    fun testAChangedQuery() {
        val repository = { it: String -> "package shop;\ninterface A extends JpaRepository<Order, Long> {\n$it\n}\n" }
        val query = "query: rows that match, rows that don't, and none at all"
        assertEquals(listOf(query), points("@Query(\"select a\") int a();", "@Query(\"select b\") int a();", repository))
        assertEquals("the query is as it was", emptyList<String>(), points("@Query(\"select a\") int a();", "@Query(\"select a\") long a();", repository))
        assertEquals("made from its name", listOf(query), points("", "List<Order> findByCode(String code);", repository))
        assertEquals("no repository", emptyList<String>(), points("", "List<Order> findByCode(String code);") { "package shop;\ninterface A {\n$it\n}\n" })
    }

    fun testAChangedStatementOfAMapperFile() {
        fun xml(sql: String) = "<mapper namespace=\"shop.OrderMapper\"><select id=\"open\">$sql</select></mapper>"
        val members = MapperStatements.map(xml("select 1"), xml("select 2"))!!.members
        val file = ChangedText(project, HintInput("src/main/resources/OrderMapper.xml", "src/main/resources/OrderMapper.xml", FileChangeStatus.MODIFIED, xml("select 1"), xml("select 2"), members))
        assertEquals(listOf("query: rows that match, rows that don't, and none at all"), TestPoints.of(file).getValue("shop.OrderMapper#sql:open").map { it.text })
    }

    fun testTheLineOfEachPoint() {
        val new = "package shop;\nclass A {\nvoid a(boolean vip) {\n\n  if (vip) b();\n}\n}\n"
        val members = ChangedSymbolMapper(project).map("A.java", null, new).members
        val file = ChangedText(project, HintInput("A.java", "A.java", FileChangeStatus.ADDED, null, new, members))
        assertEquals(listOf(4), TestPoints.of(file).getValue("shop.A#a(boolean)").map { it.line })
    }
}
