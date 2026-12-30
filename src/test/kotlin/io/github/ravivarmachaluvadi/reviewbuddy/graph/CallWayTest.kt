package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiMethodReferenceExpression
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.SyntaxTraverser
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/** Phase 8d: whether a call goes through a bean, and who runs it. */
class CallWayTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    /** What is told of the call of `go("…")`, by its text; and of `X::go` as "::". */
    private fun ways(code: String, more: String = ""): Map<String, String> {
        myFixture.addFileToProject("shop/Task.java", "package shop; public class Task { public void go(String s) { } public String told(String s) { return s; } public void quiet() { } }")
        val file = myFixture.addFileToProject(
            "shop/A.java",
            """
            package shop;
            import java.util.*;
            import java.util.concurrent.*;
            import org.springframework.transaction.support.*;
            public class A extends Task {
              Task task; final Task made = new Task(); final Task self = this; List<String> list; ExecutorService pool; TransactionTemplate template;
              $more
              void run() { $code }
              Task find() { return task; }
              void own(Runnable r) { r.run(); }
              void lock(String key, Runnable r) { r.run(); }
            }
            """.trimIndent(),
        )
        return SyntaxTraverser.psiTraverser(file).filter { it is PsiReferenceExpression && it.referenceName in setOf("go", "told", "quiet") }.toList().associate { found ->
            val name = found as PsiReferenceExpression
            val said = (name.parent as? PsiMethodCallExpression)?.argumentList?.expressions?.single()?.text?.trim('"') ?: "::"
            val way = CallWay.of(name)
            assertEquals("the same by its name as by its call", way, CallWay.of(if (name is PsiMethodReferenceExpression) name else name.parent))
            assertEquals("the same by its last word", way, CallWay.of(name.referenceNameElement!!))
            said to (listOf(if (way.proxied) "bean" else "own") + way.through.map { it.name }).joinToString(" ")
        }
    }

    private fun check(code: String, vararg expected: Pair<String, String>, more: String = "") = assertEquals(expected.toMap(), ways(code, more))

    /** Only a call on another object goes through what Spring puts around a bean. */
    fun testOnWhichObject() = check(
        """
        go("own"); this.go("this"); super.go("super"); A.this.go("outer"); task.go("field"); (task).go("brackets"); ((Task) task).go("cast"); ((Task) this).go("cast this"); find().go("found");
        new Task().go("new"); (new Task()).go("new in brackets"); made.go("made"); self.go("self");
        Task local = new Task(); local.go("local"); Task other = find(); other.go("local bean");
        """,
        "own" to "own", "this" to "own", "super" to "own", "outer" to "own", "field" to "bean", "brackets" to "bean", "cast" to "bean", "cast this" to "own", "found" to "bean",
        "new" to "own", "new in brackets" to "own", "made" to "own", "self" to "own", "local" to "own", "local bean" to "bean",
    )

    fun testHandedToAnotherThread() = check(
        """
        pool.submit(() -> task.go("submit")); pool.execute(() -> { if (list != null) task.go("execute"); });
        new Thread(() -> task.go("thread")).start(); new Thread() { public void run() { task.go("child of Thread"); } }.start();
        pool.submit(new Runnable() { public void run() { task.go("anonymous"); } });
        pool.submit((Runnable) (() -> task.go("cast")));
        pool.submit(new Runnable() { final String before = task.told("field of it"); public void run() { } });
        pool.submit(list == null ? () -> task.go("one") : () -> task.go("other"));
        CompletableFuture.runAsync(() -> task.go("runAsync")).thenRun(() -> task.go("thenRun")).thenRunAsync(() -> task.go("thenRunAsync"));
        scheduler.schedule(() -> task.go("scheduled"), null);
        pool.submit(() -> list.forEach(s -> task.go("loop in it"))); pool.submit(() -> go("own"));
        pool.submit(this::asked).equals(find().told("beside it"));
        """,
        "submit" to "bean THREAD", "execute" to "bean THREAD", "thread" to "bean THREAD", "child of Thread" to "bean THREAD", "anonymous" to "bean THREAD", "cast" to "bean THREAD",
        "one" to "bean THREAD", "other" to "bean THREAD", "runAsync" to "bean THREAD", "thenRun" to "bean SOMEBODY", "thenRunAsync" to "bean THREAD", "scheduled" to "bean THREAD",
        "field of it" to "bean", "loop in it" to "bean THREAD", "own" to "own THREAD", "beside it" to "bean",
        more = "org.springframework.scheduling.TaskScheduler scheduler; void asked() { }",
    )

    fun testAMethodReference() {
        assertEquals(mapOf("::" to "bean THREAD"), ways("pool.submit(task::quiet);"))
    }

    /** The code doesn't compile, but whose `submit` it is can still be told. */
    fun testAMethodReferenceThatDoesntFit() {
        assertEquals(mapOf("::" to "bean THREAD"), ways("pool.submit(task::go);"))
    }

    fun testAMethodReferenceOnTheOwnObject() {
        assertEquals(mapOf("::" to "own"), ways("list.forEach(this::go);"))
    }

    fun testRunRightThere() = check(
        """
        list.forEach(s -> task.go("forEach")); list.stream().filter(s -> s != null).map(s -> task.told("stream")).forEach(s -> { });
        list.parallelStream().forEach(s -> task.go("parallelStream")); list.stream().map(s -> s).parallel().forEach(s -> task.go("parallel"));
        Optional.of("x").ifPresent(s -> task.go("optional")); new HashMap<String, String>().computeIfAbsent("x", s -> task.told("map")); jdbc.query("x", row -> task.told("jdbc"));
        list.sort(new Comparator<String>() { final String before = task.told("field of it"); public int compare(String a, String b) { task.go("compare"); return 0; } });
        """,
        "forEach" to "bean", "stream" to "bean", "parallelStream" to "bean SOMEBODY", "parallel" to "bean SOMEBODY", "optional" to "bean", "map" to "bean", "jdbc" to "bean",
        "field of it" to "bean", "compare" to "bean",
        more = "org.springframework.jdbc.core.JdbcTemplate jdbc;",
    )

    /** Kept for later, or handed to code of which nothing is known. */
    fun testNotKnown() = check(
        """
        Runnable later = () -> task.go("kept"); own(() -> task.go("own method")); lock("x", () -> task.go("lock")); java.util.function.Function<String, String> f = s -> task.told("function");
        f.andThen(s -> task.told("andThen")); missing(() -> task.go("missing"));
        class Local { void run() { task.go("local class"); } }
        Object same = new Object() { public void afterCommit() { task.go("only its name"); } };
        new Object() { void now() { task.go("made and called"); } }.now();
        """,
        "kept" to "bean SOMEBODY", "own method" to "bean SOMEBODY", "lock" to "bean SOMEBODY", "function" to "bean SOMEBODY", "andThen" to "bean SOMEBODY", "missing" to "bean SOMEBODY",
        "local class" to "bean SOMEBODY", "only its name" to "bean SOMEBODY", "made and called" to "bean",
    )

    fun testTransactionTemplate() = check(
        """
        template.execute(status -> task.told("execute")); template.executeWithoutResult(status -> task.go("without result"));
        template.execute(new TransactionCallback<String>() { public String doInTransaction(Object status) { return task.told("anonymous"); } });
        pool.submit(() -> template.execute(status -> task.told("in a thread"))); template.execute(status -> pool.submit(() -> task.go("thread in it")));
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
          public void afterCommit() { task.go("after"); } public void afterCompletion(int status) { task.go("completion"); } public void beforeCommit(boolean readOnly) { task.go("before"); }
        });
        """,
        "execute" to "bean TRANSACTION", "without result" to "bean TRANSACTION", "anonymous" to "bean TRANSACTION", "in a thread" to "bean THREAD TRANSACTION", "thread in it" to "bean TRANSACTION THREAD",
        "after" to "bean AFTER_COMMIT", "completion" to "bean AFTERWARDS", "before" to "bean SOMEBODY",
    )

    /** An anonymous class in a static field: its method stands for itself ([CallGraphBuilder.enclosingCode]); who runs it is its caller's business. */
    fun testInStaticCode() = check(
        "",
        "static method" to "own", "static lambda" to "own SOMEBODY", "field" to "bean SOMEBODY", "initializer" to "bean",
        more = """
            static final Runnable KEPT = new Runnable() { public void run() { new Task().go("static method"); } };
            static final Runnable MADE = () -> new Task().go("static lambda");
            final Runnable held = () -> task.go("field"); { task.go("initializer"); }
        """,
    )

    /** `new Job(task.told(…)) { … }`: the value is asked for by the code around it. */
    fun testAValueForAnAnonymousClass() = check(
        """pool.submit(new Job(task.told("value")) { public void run() { task.go("inside"); } });""",
        "value" to "bean", "inside" to "bean THREAD", more = "static class Job implements Runnable { Job(String s) { } public void run() { } }",
    )
}
