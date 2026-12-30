package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/** Phase 8d: what Spring does around a method, by its annotations. */
class TransactionsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private val spring = "import org.springframework.transaction.annotation.*;\nimport org.springframework.scheduling.annotation.*;"

    private fun add(vararg classes: String) = classes.forEach { myFixture.addFileToProject("shop/${Regex("(?:class|interface) (\\w+)").find(it)!!.groupValues[1]}.java", "package shop;\n$spring\n$it") }

    /** "ONE", "ITS_OWN, read-only, async", or "nothing". */
    private fun around(name: String): String = around(name, 0)?.let { listOfNotNull(it.asks.name, "read-only".takeIf { _ -> it.readOnly }, "async".takeIf { _ -> it.async }).joinToString(", ") } ?: "nothing"

    private fun around(name: String, at: Int): Around? =
        Transactions.around(JavaPsiFacade.getInstance(project).findClass("shop." + name.substringBefore('.'), GlobalSearchScope.projectScope(project))!!.findMethodsByName(name.substringAfter('.'), false)[at])

    private fun check(vararg expected: Pair<String, String>) = assertEquals(expected.toList(), expected.map { it.first to around(it.first) })

    fun testOnTheMethodOrOnTheClass() {
        add(
            "public class A { @Transactional public void on() { } public void off() { } @Transactional(readOnly = true) public void reads() { } }",
            "@Transactional(readOnly = true) public class B { public void both() { } @Transactional public void own() { } }",
        )
        check("A.on" to "ONE", "A.off" to "nothing", "A.reads" to "ONE, read-only", "B.both" to "ONE, read-only", "B.own" to "ONE")
    }

    /** Spring makes a child class at run time: what that can't override runs as it is. */
    fun testMethodsNobodyCanStandAround() {
        add(
            """
            @Transactional @Async public class A {
              public A() { }
              private void hidden() { }
              public static void shared() { }
              public final void last() { }
              protected void kept() { }
              void near() { }
            }
            """.trimIndent(),
        )
        check("A.A" to "nothing", "A.hidden" to "nothing", "A.shared" to "nothing", "A.last" to "nothing", "A.kept" to "ONE, async", "A.near" to "ONE, async")
    }

    fun testWhatItAsksFor() {
        add(
            """
            public class A {
              @Transactional(propagation = Propagation.REQUIRES_NEW) public void fresh() { }
              @Transactional(propagation = Propagation.NOT_SUPPORTED) public void without() { }
              @Transactional(propagation = Propagation.NEVER) public void never() { }
              @Transactional(propagation = Propagation.SUPPORTS) public void joins() { }
              @Transactional(propagation = Propagation.MANDATORY) public void needs() { }
              @Transactional(propagation = Propagation.NESTED) public void nested() { }
              @Transactional(value = "REQUIRES_NEW") public void manager() { }
              @jakarta.transaction.Transactional(jakarta.transaction.Transactional.TxType.REQUIRES_NEW) public void jakarta() { }
              @jakarta.transaction.Transactional public void plain() { }
            }
            """.trimIndent(),
        )
        check(
            "A.fresh" to "ITS_OWN", "A.without" to "NONE", "A.never" to "NONE", "A.joins" to "NOTHING", "A.needs" to "NOTHING", "A.nested" to "ONE", "A.manager" to "ONE",
            "A.jakarta" to "ITS_OWN", "A.plain" to "ONE",
        )
    }

    /** The method before the class, the nearest first; and a class's own annotation is not for what its parent class has written. */
    fun testFromAbove() {
        add(
            "public interface Api { @Transactional(readOnly = true) void find(); void save(); }",
            "@Transactional(propagation = Propagation.SUPPORTS) public class Impl implements Api { public void find() { } public void save() { } }",
            "@Transactional public interface All { default void given() { } void each(); }",
            "public class AllImpl implements All { public void each() { } }",
            "public class Base { public void inherited() { } @Transactional public void again() { } }",
            "@Transactional public class Child extends Base { public void again() { } }",
            "public class Below extends Child { public void mine() { } }",
        )
        check(
            "Impl.find" to "ONE, read-only", "Impl.save" to "NOTHING", "AllImpl.each" to "ONE", "All.given" to "ONE", "Base.inherited" to "nothing", "Child.again" to "ONE", "Below.mine" to "ONE",
            // No code to run
            "Api.find" to "nothing", "All.each" to "nothing",
        )
        assertEquals("@Transactional(readOnly = true) on Api.find", around("Impl.find", 0)!!.why)
        assertEquals("@Transactional on the interface All", around("AllImpl.each", 0)!!.why)
        assertEquals("@Transactional on the class Child", around("Below.mine", 0)!!.why)
    }

    /** gravitee writes `@UseCase` on 400 classes, which carries `@Transactional`. */
    fun testCarriedByTheTeamsOwn() {
        add(
            "@Transactional(readOnly = true) public @interface UseCase { }",
            "public @interface Settings { }",
            "@Transactional public @interface Fresh { @org.springframework.core.annotation.AliasFor(annotation = Transactional.class, attribute = \"propagation\") Propagation how() default Propagation.REQUIRES_NEW; }",
            "@UseCase public class Search { public void run() { } }",
            "@Settings public class Other { public void run() { } @Fresh public void fresh() { } @Fresh(how = Propagation.SUPPORTS) public void joins() { } }",
        )
        check("Search.run" to "ONE, read-only", "Other.run" to "nothing", "Other.fresh" to "ITS_OWN", "Other.joins" to "NOTHING")
        assertEquals("@UseCase on the class Search, which stands for @Transactional(readOnly = true)", around("Search.run", 0)!!.why)
    }

    fun testInAnotherThread() {
        add(
            "public interface Work { @Async void start(); }",
            "public class A implements Work { @Async public void one() { } @Async @Transactional public void both() { } public void start() { } public void none() { } }",
            "@Async public class All { public void any() { } }",
            "public class Under extends All { public void own() { } }",
            "public class Hears { @org.springframework.modulith.events.ApplicationModuleListener void on(String said) { } }",
        )
        check("A.one" to "NOTHING, async", "A.both" to "ONE, async", "A.start" to "NOTHING, async", "A.none" to "nothing", "All.any" to "NOTHING, async", "Under.own" to "NOTHING, async", "Hears.on" to "ITS_OWN, async")
    }

    /** The transaction of a reactive method follows its chain of calls. */
    fun testReactive() {
        add("@Transactional public class A { public reactor.core.publisher.Mono<String> later() { return null; } public String now() { return null; } }")
        check("A.later" to "REACTIVE", "A.now" to "ONE")
    }

    /** A repository's own method: Spring Data writes the code, and reads the annotation. */
    fun testWhatALibraryFills() {
        add("public interface Orders extends org.springframework.data.repository.CrudRepository<String, Long> { @Transactional void deleteByName(String name); void findByName(String name); }")
        check("Orders.deleteByName" to "ONE", "Orders.findByName" to "nothing")
    }

    fun testTooEarlyForIt() {
        add(
            """
            public class A implements org.springframework.beans.factory.InitializingBean {
              @jakarta.annotation.PostConstruct public void first() { }
              public void afterPropertiesSet() { }
              public void afterPropertiesSet(int again) { }
              public void other() { }
            }
            """.trimIndent(),
        )
        val methods = JavaPsiFacade.getInstance(project).findClass("shop.A", GlobalSearchScope.projectScope(project))!!.methods
        assertEquals(listOf(true, true, false, false), methods.map(Transactions::isTooEarly))
    }

    fun testAnAnnotationOverSeveralLines() {
        add("public class A { @Transactional(\n    timeout = 5,\n    readOnly = true\n) public void go() { } }")
        assertEquals("@Transactional( timeout = 5, readOnly = true ) on the method", around("A.go", 0)!!.why)
    }

    fun testALongAnnotationIsCut() {
        add("public class A { @Transactional(value = \"${"x".repeat(300)}\",\n\n   readOnly = true) public void go() { } }")
        val why = around("A.go", 0)!!.why
        assertTrue(why, why.startsWith("@Transactional(value = \"xxx") && why.endsWith("x… on the method") && why.length < 200)
    }
}
