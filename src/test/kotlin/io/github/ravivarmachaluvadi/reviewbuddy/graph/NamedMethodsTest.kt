package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintEngine
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintInput
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedSymbolMapper

/** Phase 8c: a method that nothing calls, but that a call by reflection names in quotes; and one the branch deleted. */
class NamedMethodsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun add(vararg classes: String) = classes.forEach { myFixture.addFileToProject("shop/${Regex("(?:class|interface) (\\w+)").find(it)!!.groupValues[1]}.java", "package shop;\n${it.trimIndent()}") }

    private fun method(name: String, at: Int = 0) =
        JavaPsiFacade.getInstance(project).findClass("shop." + name.substringBefore('.'), GlobalSearchScope.projectScope(project))!!.findMethodsByName(name.substringAfter('.'), false)[at]

    private fun places(name: String, at: Int = 0) = NamedMethods.places(method(name, at))

    private val checker = "public class Checker { public void verify(String sql) { } public void verify(int times) { } public void other() { } }"

    /** streampark: `clazz.getDeclaredMethod("verifySql", String.class)`, of a class another program made. */
    fun testAtTheDeadEnd() {
        add(checker, "public class Service { Object run(Class<?> type) throws Exception {\n return type.getDeclaredMethod(\"verify\", String.class); } }")
        assertEquals(listOf("Service.java:3"), places("Checker.verify"))
        assertEquals("by its types it is the other one", emptyList<String>(), places("Checker.verify", 1))
        assertEquals(emptyList<String>(), places("Checker.other"))
        val map = DemoShop.flowMap(myFixture, listOf(DemoShop.Changed("shop/Alone.java", "package shop; public class Alone { Checker c; void go() { } }", "package shop; public class Alone { Checker c; void go() { int a = 1; } }")))
        assertFalse(map.readingOrder.single().note!!, "reflection" in map.readingOrder.single().note!!)
        assertEquals(
            "may be called dynamically (nothing in the code calls Checker.verify(String)); a call by reflection names verify: Service.java:3",
            WayFinder(project).find(method("Checker.verify")).why,
        )
    }

    fun testInTheFlowsTab() {
        add("public class Service { Object run(Class<?> type) throws Exception { return type.getMethod(\"check\"); } }")
        val old = "package shop; public class Old { public void check() { } }"
        val map = DemoShop.flowMap(myFixture, listOf(DemoShop.Changed("shop/Old.java", old, old.replace("{ }", "{ int a = 1; }"))))
        assertEquals("may be called dynamically (nothing in the code calls Old.check); a call by reflection names check: Service.java:2", map.readingOrder.single().note)
    }

    /** Tests call it, so it isn't unused there; the main code names it. */
    fun testBesideTests() {
        add(checker, "public class Service { Object run(Class<?> type) throws Exception { return type.getMethod(\"other\"); } }")
        myFixture.addFileToProject("src/test/java/shop/CheckerTest.java", "package shop; public class CheckerTest { void test() { new Checker().other(); } Object own(Class<?> c) throws Exception { return c.getMethod(\"other\"); } }")
        assertEquals("only tests call Checker.other; a call by reflection names other: Service.java:2", WayFinder(project).find(method("Checker.other")).why)
    }

    /** The class is told: only its own methods, and those it gets from above, are meant. */
    fun testTheClassMeant() {
        add(
            "public class Base { public void given() { } public void own() { } }",
            "public class Child extends Base { public void mine() { } }",
            "public class Far { public void given() { } public void mine() { } public void own() { } }",
            """
            public class Service {
              void run(Class<? extends Base> some, Class<Child> child, Base object) throws Exception {
                Child.class.getMethod("given");
                some.getMethod("mine");
                child.getMethod("mine");
                object.getClass().getMethod("own");
                Base.class.getMethod("mine");
                String.class.getMethod("own");
                NotThere.class.getMethod("own");
              }
            }
            """,
        )
        assertEquals(listOf("Service.java:4"), places("Base.given"))
        assertEquals(listOf("Service.java:5", "Service.java:6"), places("Child.mine"))
        assertEquals(listOf("Service.java:7"), places("Base.own"))
        assertEquals(emptyList<String>(), listOf("Far.given", "Far.mine", "Far.own").flatMap { places(it) })
    }

    /** A helper gets the class, or the object, before the name. */
    fun testHelpers() {
        add(
            checker,
            "public class Tools { static Object invokeMethod(Object on, String name, Object... values) { return null; } static Object findMethod(Class<?> on, String name, Class<?>... types) { return null; } }",
            "public class Other { public void verify(String s) { } }",
            """
            public class Service {
              static final String NAME = "other";
              void run(Checker c, Object any) {
                Tools.invokeMethod(c, "verify", 1);
                Tools.findMethod(Checker.class, "verify", int.class);
                Tools.findMethod(any.getClass(), (NAME));
              }
            }
            """,
        )
        assertEquals(listOf("Service.java:5"), places("Checker.verify"))
        assertEquals(listOf("Service.java:5", "Service.java:6"), places("Checker.verify", 1))
        assertEquals(listOf("Service.java:7"), places("Checker.other"))
        assertEquals(emptyList<String>(), places("Other.verify"))
    }

    /** Code written before Java 5 puts the types in an array: OpenELIS asks 88 times with `new Class[0]`, for a method without parameters. */
    fun testTypesInAnArray() {
        add(
            checker,
            "public class Loads { public void go() { } public void go(Checker c) { } }",
            """
            public class Service {
              void run(Object any, Class[] some, int size) throws Exception {
                any.getClass().getMethod("go", new Class[0]);
                any.getClass().getMethod("verify", (new Class<?>[] { String.class }));
                any.getClass().getMethod("other", some);
                any.getClass().getMethod("verify", new Class[size]);
              }
            }
            """,
        )
        assertEquals(listOf("Service.java:4"), places("Loads.go"))
        assertEquals("it asks for one without parameters", emptyList<String>(), places("Loads.go", 1))
        assertEquals(listOf("Service.java:5", "Service.java:7"), places("Checker.verify"))
        assertEquals("types that aren't written there may be any", listOf("Service.java:7"), places("Checker.verify", 1))
        assertEquals(listOf("Service.java:6"), places("Checker.other"))
    }

    fun testAVariableThatStartsWithIt() {
        add(checker, "public class Service { Object run(Class<?> type, String other) throws Exception { String name = (\"other\"); type.getMethod(other); return type.getMethod(name); } }")
        assertEquals(listOf("Service.java:2"), places("Checker.other"))
    }

    /** The name is a constant of another class. */
    fun testAConstantFromElsewhere() {
        add(checker, "public interface Names { String CHECK = \"oth\" + \"er\"; }", "public class Service { Object run(Class<?> type) throws Exception { return type.getMethod(Names.CHECK); } }")
        assertEquals(listOf("Service.java:2"), places("Checker.other"))
    }

    /** `@PostMapping("copy")` has nothing to do with a `copy()`, nor has a text that stands alone. */
    fun testQuotesElsewhereDontCount() {
        add(
            "public class Copier { public void copy() { } }",
            "public class Service { String s = \"copy\"; @Deprecated(since = \"copy\") void run(java.util.Map<String, String> m, Class<?> c) throws Exception { m.get(\"copy\"); c.getMethod(\"copy all\"); c.getField(\"copy\"); } }",
        )
        assertEquals(emptyList<String>(), places("Copier.copy"))
    }

    fun testACommonNameIsNotNamed() {
        val many = (1..5).map { "public class C$it { public String label() { return \"\"; } }" }.toTypedArray()
        add(*many, "public class Service { Object run(Class<?> c) throws Exception { return c.getMethod(\"label\"); } }")
        assertEquals("five may be meant", listOf("Service.java:2"), places("C1.label"))
        add("public class C6 { public String label() { return C6.class.getMethod(\"label\") + \"\"; } }")
        assertEquals("one of six: nothing is said", emptyList<String>(), places("C1.label"))
        assertEquals("but where the class is told it is", listOf("C6.java:2"), places("C6.label"))
    }

    /** `getMethod` never finds a constructor, whatever its name. */
    fun testAConstructorIsNotMeant() {
        add("public class Checker { public Checker() { } }", "public class Service { void run() throws Exception { Checker.class.getMethod(\"Checker\"); } }")
        assertEquals(emptyList<String>(), places("Checker.Checker"))
    }

    fun testTwiceOnOneLineIsOnePlace() {
        add(checker, "public class Service { Object run(Class<?> a, Class<?> b, boolean first) throws Exception { return first ? a.getMethod(\"other\") : b.getMethod(\"other\"); } }")
        assertEquals(listOf("Service.java:2"), places("Checker.other"))
    }

    fun testThreePlacesAtMost() {
        add(checker, *(1..5).map { "public class S$it { Object run(Class<?> c) throws Exception { return c.getMethod(\"other\"); } }" }.toTypedArray())
        assertEquals(listOf("S1.java:2", "S2.java:2", "S3.java:2"), places("Checker.other"))
    }

    private fun hints(base: String, branch: String?, basePath: String = "src/main/java/shop/Checker.java"): List<String> {
        val path = "src/main/java/shop/Checker.java"
        if (branch != null) myFixture.addFileToProject("shop/Checker.java", branch)
        val members = ChangedSymbolMapper(project).map("Checker.java", base, branch).members
        val status = if (branch == null) FileChangeStatus.DELETED else FileChangeStatus.MODIFIED
        return HintEngine(project).find(listOf(HintInput(path, basePath, status, base, branch, members))).filter { it.kind == HintKind.NAMED_METHOD_DELETED }.map { "${it.basePath.substringAfterLast('/')}:${it.baseLine} ${it.text}" }
    }

    private val old = "package shop;\npublic class Checker {\n  public void verify(java.util.Map<String, String> sql, int times) { }\n  void quiet() { }\n  public void stays() { }\n}"
    private val new = "package shop;\npublic class Checker {\n  public void stays() { }\n}"

    /** The line is one of the file as the base had it, so that is the file to name. */
    fun testADeletedMethodOfAFileThatMoved() {
        add("public class Service { void run(Class<?> c) throws Exception { c.getDeclaredMethod(\"quiet\"); } }")
        assertEquals(listOf("Guard.java:3 Checker.quiet() deleted · a call by reflection names quiet: Service.java:2"), hints(old, new, "src/main/java/shop/Guard.java"))
    }

    fun testADeletedMethodStillNamed() {
        add("public class Service { void run(Class<?> c) throws Exception { c.getMethod(\"verify\", java.util.Map.class, int.class); c.getDeclaredMethod(\"quiet\"); c.getMethod(\"stays\"); } }")
        assertEquals(
            listOf(
                "Checker.java:2 Checker.verify(Map, int) deleted · a call by reflection names verify: Service.java:2",
                "Checker.java:3 Checker.quiet() deleted · a call by reflection names quiet: Service.java:2",
            ),
            hints(old, new),
        )
    }

    /** It was moved, or another class has one: the call may mean that one. */
    fun testADeletedMethodThatIsSomewhereElse() {
        add("public class Service { void run(Class<?> c) throws Exception { c.getMethod(\"quiet\"); } }", "public class Moved { void quiet() { } }")
        assertEquals(emptyList<String>(), hints(old, new))
    }

    /** With the class told, another class's method doesn't matter; its own of other values does. */
    fun testADeletedMethodOfTheClassMeant() {
        add("public class Service { void run() throws Exception { Checker.class.getDeclaredMethod(\"quiet\"); Checker.class.getMethod(\"verify\", int.class); } }", "public class Moved { void quiet() { } }")
        assertEquals(listOf("Checker.java:3 Checker.quiet() deleted · a call by reflection names quiet: Service.java:2"), hints(old, new))
    }

    /** The call names a class that never had it, or one that still gets it from above. */
    fun testADeletedMethodTheClassMeantNeverHadOrStillHas() {
        add("public class Service { void run() throws Exception { Far.class.getDeclaredMethod(\"quiet\"); Child.class.getMethod(\"verify\", java.util.Map.class, int.class); } }", "public class Far { }")
        add("public class Base { public void verify(java.util.Map<String, String> sql, int times) { } }", "public class Child extends Checker { }")
        val below = { text: String -> text.replace("class Checker", "class Checker extends Base") }
        assertEquals(emptyList<String>(), hints(below(old), below(new)))
    }

    fun testADeletedClass() {
        add("public class Service { void run(Class<?> c) throws Exception { c.getDeclaredMethod(\"quiet\"); } }")
        assertEquals(listOf("Checker.java:3 Checker.quiet() deleted · a call by reflection names quiet: Service.java:2"), hints(old, null))
    }

    fun testADeletedMethodNobodyNames() = assertEquals(emptyList<String>(), hints(old, new))
}
