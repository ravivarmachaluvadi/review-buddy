package io.github.ravivarmachaluvadi.reviewbuddy.diagram

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallPath
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallSequenceBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SeqBlock
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SeqCall
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SeqEvent
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SeqSend
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind

/**
 * "Flow from here", step by step (phase 9a): what each press draws, without any screen. Every test presses buttons and compares
 * the whole picture as indented text, and what the bar would say.
 */
class StepWalkTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun add(path: String, code: String) {
        myFixture.addFileToProject(path, code.trimIndent())
    }

    /** `shop.Flow` with these members, and `shop.A` with the methods a to h, the last of which call each other: `d` calls `e` and `f`, `e` calls `g`. */
    private fun flow(body: String, more: String = "") {
        add(
            "shop/A.java",
            """
            package shop;
            public class A {
                public boolean a() { return true; }
                public boolean b() { return true; }
                public boolean c() { return true; }
                public void d() { e(); f(); }
                public void e() { g(); }
                public void f() { }
                public void g() { }
                public void h() { }
            }
            """,
        )
        myFixture.addFileToProject("shop/Flow.java", "package shop;\npublic class Flow {\n    A a;\n    int n;\n    public void run() throws Exception {\n$body\n    }\n$more\n}\n")
    }

    private fun method(name: String): PsiMethod =
        JavaPsiFacade.getInstance(project).findClass("shop." + name.substringBefore('.'), GlobalSearchScope.projectScope(project))!!.methods.single { it.name == name.substringAfter('.') }

    private var options = FromHereOptions()
    private var changes: Map<String, ChangeKind> = emptyMap()
    private lateinit var run: StepRun
    private lateinit var start: PsiMethod

    /** Walks only what is opened, as the tab does. */
    private fun tree(opened: Set<CallPath>) = StepTree(CallSequenceBuilder.steps(project, opened, privates = !options.privateMethods).build(start), opened)

    private fun begin(name: String = "Flow.run") {
        start = method(name)
        run = StepRun.start(tree(emptySet()), options, changes)
    }

    private fun press(vararg presses: StepPress) = presses.forEach { press ->
        run.opens(press)?.let { run = run.with(tree(it), options, changes) }
        run = run.press(press)
    }

    private fun next(times: Int = 1) = repeat(times) { press(StepPress.Next) }

    /** The way whose button starts with [label]. */
    private fun choose(label: String) {
        val ways = (run.next as StepNext.Question).ways
        press(StepPress.Choose(ways.indexOfFirst { it.label.startsWith(label) }.also { assertTrue("no $label in ${ways.map { w -> w.label }}", it >= 0) }))
    }

    private fun ways() = (run.next as? StepNext.Question)?.ways?.map { it.label }

    private fun text(events: List<SeqEvent>, indent: String = ""): List<String> = events.flatMap { event ->
        when (event) {
            is SeqCall -> listOf(indent + event.method.display.removePrefix("A.") + if (event.more) " +" else "") + text(event.inner, "$indent  ")
            is SeqSend -> listOf(indent + "sends to ${event.send.message.text}")
            is SeqBlock -> event.branches.flatMapIndexed { i, branch ->
                listOf(indent + (if (i == 0) "${event.kind.name.lowercase()} ${branch.label}" else "else ${branch.label}").trimEnd()) + text(branch.events, "$indent  ")
            } + (indent + "end")
        }
    }

    private fun drawn(vararg lines: String) = assertEquals(lines.joinToString("\n"), text(run.events).joinToString("\n"))

    fun testItStartsWithOnlyTheMethodAndNextAddsOneCallAtATime() {
        flow("a.a(); a.d(); a.h();")
        begin()
        drawn()
        assertEquals(0, run.step)
        assertFalse(run.can(StepPress.Back))
        assertFalse(run.can(StepPress.Into))
        next()
        drawn("a")
        next()
        drawn("a", "d +")
        assertEquals("Flow.run", run.within.display)
        next()
        drawn("a", "d +", "h")
        assertEquals(3, run.step)
        assertTrue(run.next is StepNext.End)
        assertFalse(run.can(StepPress.Next))
        next()
        drawn("a", "d +", "h")
    }

    fun testGoIntoDrawsWhatTheCallDoesAndReturnLeavesIt() {
        flow("a.d(); a.h();")
        begin()
        next()
        assertTrue(run.can(StepPress.Into))
        press(StepPress.Into)
        drawn("d", "  e +")
        assertEquals("A.d", run.within.display)
        press(StepPress.Into)
        drawn("d", "  e", "    g")
        assertFalse("g calls nothing", run.can(StepPress.Into))
        next()
        drawn("d", "  e", "    g", "  f")
        press(StepPress.Back, StepPress.Back)
        drawn("d", "  e +")
        press(StepPress.Return)
        drawn("d +", "  e +", "h")
        assertFalse(run.can(StepPress.Return))
        press(StepPress.Back)
        drawn("d", "  e +")
        next(2)
        drawn("d", "  e +", "  f", "h")
    }

    fun testReturnFromTheInnerMethodGoesOnInTheOneThatCalledIt() {
        flow("a.d(); a.h();", "void other() { }")
        begin()
        next()
        press(StepPress.Into)
        press(StepPress.Return)
        drawn("d +", "  e +", "h")
        press(StepPress.Again)
        drawn()
        assertFalse(run.can(StepPress.Again))
    }

    fun testAnIfAsksWhichWayAndDrawsOnlyThatOne() {
        flow("if (n > 1) { a.a(); a.b(); } else if (n < 0) { a.c(); } else { a.d(); } a.h();")
        begin()
        assertEquals(listOf("if n > 1", "if n < 0", "otherwise"), ways())
        next()
        drawn()
        choose("if n > 1")
        drawn("opt if n > 1", "  a", "end")
        assertEquals(2, run.otherWays)
        next(2)
        drawn("opt if n > 1", "  a", "  b", "end", "h")
        press(StepPress.Back, StepPress.Back, StepPress.Back)
        assertEquals(listOf("if n > 1", "if n < 0", "otherwise"), ways())
        choose("otherwise")
        drawn("opt unless n > 1 or n < 0", "  d +", "end")
    }

    fun testALoneIfCanBeSkipped() {
        flow("if (n > 1) a.a(); a.h();")
        begin()
        assertEquals(listOf("if n > 1", "skip"), ways())
        choose("skip")
        drawn("h")
        assertEquals(1, run.otherWays)
        press(StepPress.Again)
        assertEquals(0, run.otherWays)
    }

    fun testAnElseIfWithNoElseHasAWayForNone() {
        flow("if (n > 1) a.a(); else if (n < 0) a.b(); a.h();")
        begin()
        assertEquals(listOf("if n > 1", "if n < 0", "none of these"), ways())
        choose("none")
        drawn("h")
    }

    /** What an `else if` asks runs before its answer is known: its calls are drawn first. */
    fun testACallInAnElseIfsConditionComesBeforeTheQuestion() {
        flow("if (a.a()) a.f(); else if (a.b()) a.g(); else a.c();")
        begin()
        next()
        drawn("a")
        assertEquals(listOf("if a.a()", "otherwise"), ways())
        choose("otherwise")
        drawn("a", "opt unless a.a()", "  b", "end")
        assertEquals(listOf("if a.b()", "otherwise"), ways())
        choose("otherwise")
        drawn("a", "opt unless a.a()", "  b", "  opt unless a.b()", "    c", "  end", "end")
    }

    /** A way that returns ends the method: what comes after it is not offered. */
    fun testAWayThatReturnsEndsTheMethod() {
        flow("if (n > 1) { a.a(); return; } a.h();")
        begin()
        assertEquals(listOf("if n > 1 (returns)", "skip"), ways())
        choose("if")
        drawn("opt if n > 1", "  a", "end")
        assertTrue(run.next is StepNext.End)
        press(StepPress.Back)
        choose("skip")
        drawn("h")
    }

    fun testAReturnInsideACalledMethodGoesOnInItsCaller() {
        flow("go(); a.h();", "void go() { if (n > 1) { a.a(); return; } a.b(); }")
        begin()
        next()
        press(StepPress.Into)
        choose("if")
        drawn("Flow.go", "  opt if n > 1", "    a", "  end")
        next()
        drawn("Flow.go", "  opt if n > 1", "    a", "  end", "h")
    }

    fun testAnExceptionEndsItsCallersToo() {
        flow("go(); a.h();", "void go() { if (n > 1) { a.a(); throw new IllegalStateException(); } a.b(); }")
        begin()
        next()
        press(StepPress.Into)
        assertEquals(listOf("if n > 1 (throws)", "skip"), ways())
        choose("if")
        assertEquals("It ends here with an error", (run.next as StepNext.End).text)
    }

    /** `if (x == null) return;` with nothing to draw in it is no question: it is said on the line, and the flow goes on. */
    fun testAGuardWithoutCallsIsNoQuestionButIsSaid() {
        flow("if (n < 0) return; if (n == 7) throw new IllegalStateException(); a.a(); a.b();")
        begin()
        assertNull(ways())
        next()
        drawn("a")
        assertEquals(listOf("if n < 0 (returns)", "if n == 7 (throws)"), run.passed)
        next()
        assertEquals(emptyList<String>(), run.passed)
    }

    /** When every way ends the method, the flow ends, without a question about ways that draw nothing. */
    fun testWaysThatAllReturnEndIt() {
        flow("a.a(); if (n < 0) return; else throw new IllegalStateException();")
        begin()
        next()
        assertTrue(run.next is StepNext.End)
    }

    fun testASwitchAsksAndACaseWithoutABreakRunsOn() {
        flow("switch (n) { case 1: a.a(); case 2: a.b(); break; case 3: a.c(); return; } a.h();")
        begin()
        assertEquals(listOf("case 1", "case 2", "case 3 (returns)", "none of these"), ways())
        choose("case 1")
        next(2)
        drawn("opt case 1", "  a", "  b", "end", "h")
        press(StepPress.Again)
        choose("case 3")
        assertTrue(run.next is StepNext.End)
    }

    fun testASwitchWithADefaultHasNoWayForNone() {
        flow("switch (n) { case 1 -> a.a(); default -> a.b(); } a.h();")
        begin()
        assertEquals(listOf("case 1", "default"), ways())
        choose("default")
        next()
        drawn("opt unless case 1", "  b", "end", "h")
    }

    fun testALoopIsDrawnOnceWithoutAQuestion() {
        flow("for (int i = 0; i < n; i++) { if (i == 3) continue; a.a(); if (i == 4) { a.b(); break; } a.c(); } a.h();")
        begin()
        next()
        drawn("loop for i < n", "  a", "end")
        assertEquals(listOf("if i == 3 (goes on with the next round)"), run.passed)
        assertEquals(listOf("if i == 4 (leaves the loop)", "skip"), ways())
        choose("if")
        next()
        drawn("loop for i < n", "  a", "  opt if i == 4", "    b", "  end", "end", "h")
    }

    fun testALabelledBreakLeavesTheOuterLoop() {
        flow("out: for (;;) { for (int i = 0; i < n; i++) { if (i == 4) { a.b(); break out; } a.c(); } a.d(); } a.h();")
        begin()
        choose("if")
        next()
        drawn("loop for ever", "  loop for i < n", "    opt if i == 4", "      b", "    end", "  end", "end", "h")
    }

    /** `x && f()`: the frame says when it runs; that is no question of its own. */
    fun testAnAndIsNoQuestion() {
        flow("boolean x = n > 1 && a.a(); a.h();")
        begin()
        next(2)
        drawn("opt only when n > 1", "  a", "end", "h")
    }

    fun testSeveralImplementationsAskWhichOneRuns() {
        add("shop/Pay.java", "package shop; public interface Pay { void pay(); }")
        add("shop/Card.java", "package shop; public class Card implements Pay { public void pay() { new A().h(); } }")
        add("shop/Cash.java", "package shop; public class Cash implements Pay { public void pay() { new A().g(); } }")
        flow("pay.pay(); a.h();", "Pay pay;")
        begin()
        assertEquals(listOf("Card", "Cash"), ways())
        assertTrue((run.next as StepNext.Question).oneRuns)
        choose("Cash")
        drawn("opt one of these runs: Cash", "  Cash.pay +", "end")
        press(StepPress.Into)
        drawn("opt one of these runs: Cash", "  Cash.pay", "    g", "end")
        next()
        drawn("opt one of these runs: Cash", "  Cash.pay", "    g", "end", "h")
    }

    fun testAfterATryItAsksAboutErrorsOnlyWhenACatchDrawsSomething() {
        flow("try { a.a(); } catch (IllegalStateException e) { a.b(); return; } catch (RuntimeException e) { } finally { a.c(); } a.h();")
        begin()
        next()
        drawn("a")
        assertEquals(listOf("no error", "on IllegalStateException (returns)", "on RuntimeException"), ways())
        choose("on Ill")
        next()
        drawn("a", "opt on IllegalStateException", "  b", "end", "c")
        assertTrue(run.next is StepNext.End)
        press(StepPress.Again, StepPress.Next)
        choose("no error")
        next()
        drawn("a", "c", "h")
    }

    fun testACatchWithNothingToDrawIsNoQuestion() {
        flow("try { a.a(); } catch (IllegalStateException e) { throw new RuntimeException(e); } a.h();")
        begin()
        next(2)
        drawn("a", "h")
    }

    fun testAThrowInsideATryGoesToItsCatch() {
        flow("try { if (n > 1) { a.a(); throw new IllegalStateException(); } a.b(); } catch (IllegalStateException e) { a.c(); } a.h();")
        begin()
        choose("if")
        assertEquals(listOf("on IllegalStateException", "not caught here"), ways())
        choose("on")
        next()
        drawn("opt if n > 1", "  a", "end", "opt on IllegalStateException", "  c", "end", "h")
    }

    /** A `return` in a lambda leaves the lambda, not the method around it. */
    fun testAReturnInALambdaLeavesOnlyTheLambda() {
        flow("go(() -> { if (n > 1) { a.a(); return; } a.b(); }); a.h();", "void go(Runnable r) { r.run(); }")
        begin()
        next()
        drawn("Flow.go")
        choose("if")
        next()
        drawn("Flow.go", "opt if n > 1", "  a", "end", "h")
    }

    fun testARecursiveCallCantBeOpened() {
        flow("a.a(); if (n > 0) run();")
        begin()
        next()
        choose("if")
        drawn("a", "opt if n > 0", "  Flow.run", "end")
        assertFalse(run.can(StepPress.Into))
    }

    /** What the filters leave out is no step: no press draws nothing. */
    fun testHiddenCallsAreNoSteps() {
        add("shop/Thing.java", "package shop; public class Thing { private int n; public int getN() { return n; } public void setN(int n) { this.n = n; } }")
        flow("Thing t = new Thing(); t.setN(1); help(); if (t.getN() > 1) { t.setN(3); } a.h();", "private void help() { a.a(); a.b(); return; }")
        begin()
        next(2)
        drawn("Flow.help +", "h")
        options = FromHereOptions(privateMethods = false)
        begin()
        next(3)
        drawn("a", "b", "h")
        options = FromHereOptions(simpleCalls = true)
        begin()
        next(3)
        drawn("Thing.setN", "Flow.help +", "Thing.getN")
        assertEquals(listOf("if t.getN() > 1", "skip"), ways())
    }

    /** Opened, but all that it calls is hidden: it says so instead of going somewhere else. */
    fun testGoIntoWithNothingToShowSaysSo() {
        add("shop/Lib.java", "package shop; public interface Lib extends org.springframework.data.repository.CrudRepository<A, Long> { }")
        flow("save(); a.h();", "Lib lib; void save() { lib.save(a); new A().equals(null); lib.count(); }")
        options = FromHereOptions(libraryCalls = false)
        begin()
        next()
        if (run.can(StepPress.Into)) {
            press(StepPress.Into)
            assertEquals("Nothing to show inside Flow.save", run.note)
        }
        drawn("Flow.save" + if (run.can(StepPress.Into)) " +" else "")
        next()
        assertNull(run.note)
    }

    private fun edit(from: String, to: String) {
        val document = PsiDocumentManager.getInstance(project).getDocument(method("Flow.run").containingFile)!!
        WriteCommandAction.runWriteCommandAction(project) {
            val at = document.text.indexOf(from)
            assertTrue(from, at >= 0)
            document.replaceString(at, at + from.length, to)
        }
        PsiDocumentManager.getInstance(project).commitAllDocuments()
        start = method("Flow.run")
        run = run.with(tree(run.opened), options, changes)
    }

    fun testAnEditKeepsTheStepsUpToTheFirstThatIsGone() {
        flow("a.a(); if (n > 1) { a.b(); } a.d(); a.h();")
        begin()
        next()
        choose("if")
        next()
        press(StepPress.Into)
        next(3)
        val whole = arrayOf("a", "opt if n > 1", "  b", "end", "d", "  e +", "  f", "h")
        drawn(*whole)
        edit("a.h();", "a.h(); a.g();")
        drawn(*whole)
        next()
        drawn(*whole, "g")
        edit("{ a.b(); }", "{ a.b(); a.c(); }")
        drawn("a", "opt if n > 1", "  b", "end")
        next(2)
        drawn("a", "opt if n > 1", "  b", "  c", "end", "d +")
        edit("n > 1", "n > 2")
        drawn("a")
        assertEquals(listOf("if n > 2", "skip"), ways())
        assertTrue(run.can(StepPress.Back))
        press(StepPress.Back)
        drawn()
    }

    /** Nothing is read but what was opened, so a method that reaches thousands of calls doesn't stop at 500. */
    fun testOnlyOpenedMethodsAreRead() {
        val calls = (1..60).joinToString("\n") { "public void m$it() { ${(1..60).joinToString(" ") { k -> "if (x == $k) z$k();" }} }\npublic void z$it() { }" }
        add("shop/Big.java", "package shop; public class Big { int x; public void all() { ${(1..60).joinToString(" ") { "m$it();" }} } $calls }")
        assertTrue(CallSequenceBuilder(project, 3).build(method("Big.all")).truncated)
        begin("Big.all")
        next(60)
        assertFalse(run.truncated)
        assertEquals(60, run.step)
        press(StepPress.Into)
        assertEquals("Big.m60", (run.next as StepNext.Question).within.display)
        assertEquals(listOf("if x == 1", "skip"), ways())
    }

    /** Two calls of the same method on one line are two: going into the second leaves the first closed. */
    fun testTheSameMethodTwice() {
        flow("a.e(); a.e(); a.h();")
        begin()
        next(2)
        press(StepPress.Into)
        drawn("e +", "e", "  g")
    }

    fun testTheWholePictureHasNoneOfThis() {
        flow("if (n < 0) return; try { a.a(); } catch (RuntimeException e) { a.b(); } finally { a.c(); } go(() -> { a.d(); return; });", "void go(Runnable r) { r.run(); }")
        val lines = text(CallSequenceBuilder(project, 1).build(method("Flow.run")).events)
        assertEquals(listOf("a", "opt on RuntimeException", "  b", "end", "c", "Flow.go", "d +"), lines)
    }
}
