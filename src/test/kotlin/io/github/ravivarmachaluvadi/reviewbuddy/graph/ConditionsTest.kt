package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.pom.java.LanguageLevel
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.IdeaTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/** Phase 7d: under which conditions a call runs inside its method, read upwards from the call. */
class ConditionsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    /** Each call of `run`, whose body is [body], as "name | its conditions, outer first". */
    private fun conditions(body: String, more: String = ""): List<String> = calls(body, more).map { call ->
        (listOf(call.method.display.substringAfter('.')) + call.under.map { it.full }).joinToString(" | ")
    }

    private fun calls(body: String, more: String = ""): List<SeqCall> {
        IdeaTestUtil.setModuleLanguageLevel(module, LanguageLevel.JDK_21, testRootDisposable)
        val names = ('a'..'g').joinToString("\n") { "boolean $it() { return true; }" }
        myFixture.addFileToProject("shop/Case.java", "package shop;\nimport java.util.*;\npublic class Case {\n$names\nvoid run(int n, String s, Object o, List<String> items) throws Exception {\n$body\n}\n$more\n}")
        val run = JavaPsiFacade.getInstance(project).findClass("shop.Case", GlobalSearchScope.projectScope(project))!!.methods.single { it.name == "run" }
        val found = ArrayList<SeqCall>()
        fun collect(events: List<SeqEvent>) {
            for (event in events) when (event) {
                is SeqCall -> found += event
                is SeqSend -> Unit
                is SeqBlock -> event.branches.forEach { collect(it.events) }
            }
        }
        collect(CallSequenceBuilder(project, 1).build(run).events)
        return found
    }

    fun testACallThatAlwaysRunsHasNoCondition() =
        assertEquals(listOf("a", "b", "c"), conditions("a(); try { b(); } finally { c(); }"))

    /** An arrow stands alone, so `else` says what it skips, in the words the sequence diagram has for an `else` alone. */
    fun testIfElseIfAndElse() = assertEquals(
        listOf("a", "b | if a()", "c | else if n > 1 (not a())", "d | unless a() or n > 1"),
        conditions("if (a()) { b(); } else if (n > 1) c(); else { d(); }"),
    )

    /** The second condition is only asked when the first wasn't true; it doesn't run under itself. */
    fun testAConditionsOwnCallRunsUnderTheOnesBeforeIt() = assertEquals(
        listOf("a", "b | unless a()", "c | else if b() (not a())"),
        conditions("if (a()) { } else if (b()) c();"),
    )

    fun testConditionsInsideEachOtherAreListedOuterFirst() = assertEquals(
        listOf("a | for each item in items | if n > 1 | unless s == null"),
        conditions("for (String item : items) { if (n > 1) { if (s == null) return; else a(); } }"),
    )

    /** The hover text ends somewhere too: five hundred arrows with a condition of a hundred thousand characters stop the page. */
    fun testAVeryLongConditionIsCutInTheHoverToo() {
        val found = calls("if (s.equals(\"${"x".repeat(5_000)}\")) a(); if (s.equals(\"${"y".repeat(500)}\")) b();").map { it.under.single() }
        assertEquals(1_001, found[0].full.length)
        assertTrue(found[0].full.endsWith("x…"))
        assertEquals("if s.equals(\"${"y".repeat(500)}\")", found[1].full)
    }

    fun testLoops() = assertEquals(
        listOf("a | while n > 1", "b | do … while n > 2", "c | for int_ < 3".replace("int_", "i"), "d | for ever"),
        conditions("while (n > 1) a(); do { b(); } while (n > 2); for (int i = 0; i < 3; i++) c(); for (;;) d();"),
    )

    /** What a for loop starts with, and a for-each loop's list, are asked once, before the loop. */
    fun testWhatALoopStartsWithIsNotInIt() = assertEquals(
        listOf("a", "b | for b()", "d | for b()", "c | for b()", "e"),
        conditions("for (boolean x = a(); b(); c()) d(); for (String i : list(e())) { }", "List<String> list(boolean x) { return null; }").filterNot { it.startsWith("list") },
    )

    fun testSwitchCases() = assertEquals(
        listOf("a", "b | case 1, 2 of switch (n)", "c | case 3 of switch (n)", "d | default of switch (n)"),
        conditions("if (a()) { } switch (n) { case 1: case 2: b(); break; case 3: { c(); return; } default: d(); }"),
    )

    /** No `break` before it: it runs for the case above too, so "case 2" alone would be wrong. */
    fun testACaseReachedFromTheOneAboveSaysSo() = assertEquals(
        listOf("a | case 1 of switch (n)", "b | case 2 of switch (n), or on from the case above", "c | case 3 of switch (n)"),
        conditions("switch (n) { case 1: a(); case 2: b(); if (n > 1) return; else break; case 3: c(); }"),
    )

    /** Phase 7p: nor is it when the case above always leaves by more than a `return` or `break` at its end (JLS 14.22). */
    fun testACaseBelowOneThatAlwaysLeaves() {
        fun second(first: String): String {
            val found = conditions("switch (n) { case 1: $first case 2: a(); }").last().removePrefix("a | case 2 of switch (n)")
            com.intellij.openapi.application.WriteAction.run<Exception> { myFixture.findFileInTempDir("shop/Case.java").delete(this) }
            return found
        }
        val always = listOf(
            "try { return; } catch (RuntimeException e) { throw e; }", "try { n++; } finally { return; }", "synchronized (s) { return; }", "while (true) { n++; }",
            "for (;;) { n++; }", "do { n++; } while (true);", "out: { return; }", "switch (s) { case \"x\": return; default: throw new IllegalStateException(); }",
            "switch (s) { case \"x\" -> { return; } default -> throw new IllegalStateException(); }", "while (true) { switch (n) { case 5: break; } }",
        )
        val sometimes = listOf(
            "try { return; } catch (RuntimeException e) { n++; }", "try { n++; } finally { n++; }", "while (n > 1) { return; }", "while (true) { if (n > 1) break; }",
            "for (String i : items) { return; }", "out: { if (n > 1) break out; return; }", "out: while (true) { while (true) { break out; } }",
            "switch (s) { case \"x\": return; }", "switch (s) { case \"x\": break; default: return; }", "switch (s) { case \"x\" -> n++; default -> { return; } }",
        )
        assertEquals(always.map { "$it no" } + sometimes.map { "$it yes" }, (always + sometimes).map { it + if (second(it) == ", or on from the case above") " yes" else second(it) + " no" })
    }

    fun testArrowCasesAndGuards() = assertEquals(
        listOf("a | case String t when t.isEmpty() of switch (o)", "b | case null, default of switch (o)"),
        conditions("var x = switch (o) { case String t when t.isEmpty() -> a(); case null, default -> b(); };"),
    )

    /** Phase 7p: a case's own condition is asked only of what has its type (JLS 14.11.3); its code runs only when that is true as well. */
    fun testWhatACaseAsksRunsOnlyForItsType() = assertEquals(
        listOf(
            "a | case String t of switch (o)", "b | case String t of switch (o) | only when a()", "c | case String t when a() && b() of switch (o)",
            "d | case Integer i of switch (o)", "e | case Integer i when d() of switch (o)", "f | default of switch (o)",
        ),
        conditions("switch (o) { case String t when a() && b() -> c(); default -> { } } switch (o) { case Integer i when d(): e(); break; default: f(); }"),
    )

    /** Phase 7p: Java leaves an `assert` out unless it is started with -ea (JLS 14.10); its text is only made when it fails. */
    fun testAssert() = assertEquals(
        listOf("a | only when assertions are on", "b | only when assertions are on and not (a())", "c"),
        conditions("assert a() : b(); c();"),
    )

    fun testCatch() = assertEquals(
        listOf("a", "b | on IllegalStateException | IllegalArgumentException", "c | on Exception"),
        conditions("try { a(); } catch (IllegalStateException | IllegalArgumentException e) { b(); } catch (Exception e) { c(); }"),
    )

    fun testTheQuestionMark() = assertEquals(
        listOf("a", "b | if a()", "c | unless a()"),
        conditions("boolean x = a() ? b() : c();"),
    )

    /** The words the sequence diagram has: "only when", with `||` turned round. */
    fun testAndAndOr() = assertEquals(
        listOf("a", "b | only when a()", "c | only when a() and b()", "d | only when s == null and not (n > 1)"),
        conditions("boolean x = a() && b() && c(); boolean y = s != null || n > 1 || d();"),
    )

    /** What a lambda or an anonymous class does belongs to the method around it; a loop inside it is still a loop. */
    fun testLambdasAndAnonymousClassesBelongToTheCodeAroundThem() = assertEquals(
        listOf("a | if n > 1", "b | if n > 1 | if s == null"),
        conditions("if (n > 1) { items.forEach(i -> a()); new Thread() { public void run() { if (s == null) b(); } }; }"),
    )

    /** The label is cut as the sequence diagram's; hovering shows all of it. */
    fun testALongConditionIsCutInTheLabelOnly() {
        val long = "s.length() > 100 && s.startsWith(\"abcdefghijklmnop\") && n > 1"
        val under = calls("if ($long) a();").single().under.single()
        assertEquals("if $long", under.full)
        assertEquals("if s.length() > 100 && s.startsWith(\"abcdefghijk…", under.label)
        assertEquals("a line break in the code is a space", "if n > 1", Conditions.full(calls2("if (n\n   >  1) a();")))
    }

    private fun calls2(body: String): List<Condition> {
        com.intellij.openapi.application.WriteAction.run<Exception> { myFixture.findFileInTempDir("shop/Case.java").delete(this) }
        return calls(body).single().under
    }

    /** Several conditions share the label while there is room; else the nearest one stays, and says that there are more. */
    fun testTheShortTextOfSeveralConditions() {
        fun list(vararg labels: String) = labels.map { Condition(it) }
        assertEquals("", Conditions.short(emptyList()))
        assertEquals("if a", Conditions.short(list("if a")))
        assertEquals("for each i in items › if a", Conditions.short(list("for each i in items", "if a")))
        assertEquals("… › if anotherVeryLongName", Conditions.short(list("for each item in order.getItems()", "if anotherVeryLongName")))
        assertEquals("for each i in items\nif a", Conditions.full(list("for each i in items", "if a")))
    }

    /** Which implementation runs is a condition too. */
    fun testACallWithSeveralImplementationsSaysThatOneOfThemRuns() {
        myFixture.addFileToProject("shop/Sender.java", "package shop; public interface Sender { void send(); }")
        myFixture.addFileToProject("shop/Mail.java", "package shop; public class Mail implements Sender { public void send() {} }")
        myFixture.addFileToProject("shop/Sms.java", "package shop; public class Sms implements Sender { public void send() {} }")
        val calls = calls("if (n > 1) sender.send();", "Sender sender;")
        assertEquals(listOf("Mail.send", "Sms.send"), calls.map { it.method.display })
        calls.forEach { assertEquals(listOf(Condition("if n > 1"), Condition("one of these runs", "one of these runs: Mail, Sms", 2)), it.under) }
    }
}
