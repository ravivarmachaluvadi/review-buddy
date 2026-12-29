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
        assertEquals("brackets make no other condition", listOf("branch `vip`: true and false"), points("int a(boolean vip) { return 1; }", "int a(boolean vip) { if (vip) b(); return (vip) ? 1 : 2; }"))
        assertEquals("brackets make no other condition", emptyList<String>(), points("void a(boolean vip) { if (vip) { b(); } }", "void a(boolean vip) { if ((vip)) { b(); } }"))
        assertEquals(listOf("branch `code != null`: with null and with a value"), points("void a(String code) { }", "void a(String code) { if (code != null) b(); }"))
    }

    fun testALimitValueWithTheNumbersOnBothSidesOfIt() {
        fun limit(condition: String) = points("boolean a(int n) { return true; }", "boolean a(int n) { return $condition; }").single()
        assertEquals("limit `n > 100`: try 100 and 101", limit("n > 100"))
        assertEquals("limit `n >= 100`: try 99 and 100", limit("n >= 100"))
        assertEquals("limit `n < 1_000L`: try 999 and 1000", limit("n < 1_000L"))
        assertEquals("limit `n <= -1`: try -1 and 0", limit("n <= -1"))
        assertEquals("the number on the left", "limit `100 < n`: try 100 and 101", limit("100 < n"))
        // Phase 7p: "just past it" was no test of the other side where the limit itself is on it, as in `n < MAX`
        assertEquals("limit `n > MAX`: try exactly the limit, and the nearest value that changes the result", limit("n > MAX"))
        assertEquals("limit `n < MAX`: try exactly the limit, and the nearest value that changes the result", limit("n < MAX"))
        assertEquals("limit `0.5 < n`: try exactly the limit, and the nearest value that changes the result", limit("0.5 < n"))
        assertEquals("limit `a.compareTo(b) > 0`: try equal, smaller and larger", limit("a.compareTo(b) > 0"))
        assertEquals("limit `Math.max(n, 0)`: try below, at and above the limit", points("int a(int n) { return n; }", "int a(int n) { return Math.max(n, 0); }").single())
    }

    fun testAChangedLimitCountsAndALoopsOwnConditionDoesNot() {
        assertEquals(listOf("limit `n > 200`: try 200 and 201"), points("void a(int n) { if (n > 100) b(); }", "void a(int n) { if (n > 200) b(); }"))
        assertEquals(emptyList<String>(), points("void a(int n) { }", "void a(int n) { for (int i = 0; i < 10; i++) b(); }"))
    }

    /** Phase 7p, JLS 14.11.2 and 15.28.1: without a `default`, these have to cover every value, so no test can bring one without a case. */
    fun testASwitchThatCoversEveryValue() {
        assertEquals(listOf("switch on `type`: case `NEW`, `PAID`"), points("int a(T type) { return 1; }", "int a(T type) { return switch (type) { case NEW -> 1; case PAID -> 2; }; }"))
        assertEquals(listOf("switch on `type`: case `NEW` and a value with no case, if there is one"), points("int a(T type) { return 1; }", "int a(T type) { return switch (type) { case NEW -> 1; default -> 2; }; }"))
        assertEquals(listOf("switch on `type`: case `NEW` and a value with no case, if there is one"), points("int a(T type) { return 1; }", "int a(T type) { return switch (type) { case NEW -> 1; case null, default -> 2; }; }"))
        assertEquals(listOf("switch on `s`: case `Circle c`, `Square q`"), points("void a(Shape s) { }", "void a(Shape s) { switch (s) { case Circle c -> b(); case Square q -> c(); } }"))
        assertEquals(listOf("switch on `type`: case `NEW`"), points("void a(T type) { }", "void a(T type) { switch (type) { case null -> b(); case NEW -> c(); } }"))
        assertEquals(listOf("switch on `s`: case `Circle c` and a value with no case"), points("void a(Shape s) { }", "void a(Shape s) { switch (s) { case Circle c -> b(); default -> c(); } }"))
    }

    /** Phase 7p: what stands behind `when` is a branch of its own. */
    fun testAGuardOfACase() {
        val base = "void a(Shape s) { switch (s) { case Circle c -> b(); default -> d(); } }"
        assertEquals(listOf("switch on `s`: case `Circle c when c.big()`"), points(base, "void a(Shape s) { switch (s) { case Circle c when c.big() -> e(); case Circle c -> b(); default -> d(); } }"))
        assertEquals(listOf("switch on `s`: case `Circle c when c.big()`, `Circle c`, and a value with no case"), points("void a(Shape s) { }", "void a(Shape s) { switch (s) { case Circle c when c.big() -> e(); case Circle c -> b(); default -> d(); } }"))
    }

    /** Phase 7p: whether an enum has more constants than the cases isn't read; of numbers and texts there are always more. */
    fun testAValueWithNoCase() {
        assertEquals(listOf("switch on `n`: case `1`, `-2`, and a value with no case"), points("void a(int n) { }", "void a(int n) { switch (n) { case 1: b(); break; case -2: c(); } }"))
        assertEquals(listOf("switch on `s`: case `\"a\"` and a value with no case"), points("void a(String s) { }", "void a(String s) { switch (s) { case \"a\" -> b(); } }"))
        assertEquals(listOf("switch on `n`: case `MIN`, `7`, and a value with no case"), points("void a(int n) { }", "void a(int n) { switch (n) { case MIN: b(); break; case 7: c(); } }"))
    }

    /** Phase 7p: long code is cut on the screen. Two that differ behind the cut are still two, and one that changed there is new. */
    fun testLongCodeThatDiffersBehindTheCut() {
        val long = "isTheVeryLongNameOfAConditionThatNobodyWouldWriteButAGeneratorDoes(first, second, third"
        val cut = "`" + long.take(79) + "…`"
        assertEquals(listOf("branch $cut: true and false", "branch $cut: true and false"), points("void a() { }", "void a() { if ($long, 1)) b(); if ($long, 2)) c(); if ($long, 1)) d(); }"))
        val throwing = { last: Int -> "void a() { b(); if ($long, 0)) { } if ($long, $last)) throw new X(); }" }
        assertEquals(listOf("branch $cut: true and false", "exception `X` when $cut"), points(throwing(1), throwing(2)))
        assertEquals(emptyList<String>(), points(throwing(1), throwing(1).replace(", 1", ",1")))
        val both = "void a() { if ($long, 1)) throw new X(); if ($long, 2)) throw new X(); }"
        assertEquals(listOf("exception `X` when $cut", "exception `X` when $cut"), points("void a() { }", both).filter { "exception" in it })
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

    /** Phase 7p: what makes the exception isn't always written as `new`. Its class is only named where it is written there. */
    fun testAnExceptionThatIsMadeElsewhere() {
        fun missing(supplier: String) = points("int a(int id) { return 1; }", "int a(int id) { return find(id).orElseThrow($supplier); }").single { "exception" in it }
        assertEquals("exception `NoSuchElementException` when `find(id)` finds nothing", missing(""))
        assertEquals("exception `this::notFound` when `find(id)` finds nothing", missing("this::notFound"))
        assertEquals("exception `notFound(id)` when `find(id)` finds nothing", missing("() -> notFound(id)"))
        assertEquals("exception `Errors.of(new Details(id))` when `find(id)` finds nothing", missing("() -> Errors.of(new Details(id))"))
        assertEquals("exception `missing` when `find(id)` finds nothing", missing("missing"))
        assertEquals("exception `NotFound` when `find(id)` finds nothing", missing("() -> { log(new Details(id)); return new NotFound(id); }"))
        assertEquals("exception `NotFound` when `find(id)` finds nothing", missing("(java.util.function.Supplier<NotFound>) () -> (new NotFound(id))"))
        assertEquals("an exception when `find(id)` finds nothing", missing("() -> { if (id > 0) return new NotFound(id); return new Gone(id); }"))
        fun thrown(body: String) = points("void a(int n) { }", "void a(int n) { $body }").filter { "exception" in it }
        assertEquals(listOf("exception `notFound(n)` when `ok`"), thrown("if (ok) throw notFound(n);"))
        assertEquals(listOf("exception `X`"), thrown("throw (X) new X(n);"))
        assertEquals(listOf("exception `X`"), thrown("throw new X(n) { };"))
        assertEquals("another cause is another point", listOf("exception `error.get()` when not `ok`", "exception `X`"), thrown("if (ok) b(); else throw error.get(); throw new X();"))
        assertEquals("the failure that was caught: said already", emptyList<String>(), thrown("try { b(); } catch (E e) { try { c(); } catch (F f) { throw e; } throw (X) e; }"))
        assertEquals("written with other spaces", emptyList<String>(), points("int a(int n) { b().orElseThrow(() -> gone(n,1)); throw gone(n,1); }", "int a(int n) { c(); b().orElseThrow(() -> gone(n, 1)); throw gone(n, 1); }"))
        assertEquals("in the condition, not because of it", listOf("exception `X`"), thrown("if (find(n).orElseGet(() -> { throw new X(); })) b();"))
    }

    /** Phase 7p: an `if` further out alone doesn't make it happen. */
    fun testTheNearestReasonForAnException() {
        fun whenThrown(body: String) = points("void a(int n) { }", "void a(int n) { $body }").single { it.startsWith("exception") }
        assertEquals("exception `X` when `E` is caught", whenThrown("if (ok) { try { b(); } catch (E e) { throw new X(); } }"))
        assertEquals("exception `X` when `E | F` is caught", whenThrown("try { b(); } catch (E | F e) { log(e); throw new X(); }"))
        assertEquals("exception `X` when `ok`", whenThrown("try { b(); } catch (E e) { if (ok) throw new X(); }"))
        assertEquals("exception `X` when `ok`", whenThrown("if (ok) { try { throw new X(); } catch (E e) { b(); } }"))
        assertEquals("exception `X` when `ok`", whenThrown("if (ok) { for (int i : all) { run(() -> { throw new X(); }); } }"))
        assertEquals("exception `X` in `default` of `switch (n)`", whenThrown("if (ok) { switch (n) { case 1: b(); break; default: throw new X(); } }"))
        assertEquals("exception `X` in `case 1, 2` of `switch (n)`", whenThrown("switch (n) { case 1: case 2: b(); throw new X(); default: b(); }"))
        assertEquals("exception `X` in `case 3` of `switch (n)`", whenThrown("int i = switch (n) { case 3 -> throw new X(); default -> 1; };"))
        assertEquals("exception `X` when not `ok`", whenThrown("switch (n) { case 1 -> { if (ok) b(); else { throw new X(); } } default -> b(); }"))
        assertEquals("exception `X`", whenThrown("b(); throw new X();"))
    }

    fun testNewCases() {
        assertEquals(
            listOf("switch on `type`: case `NEW`, `PAID`, and a value with no case, if there is one"),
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
