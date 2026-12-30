package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.lang.java.JavaLanguage
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.pom.java.LanguageLevel
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiAnonymousClass
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiEnumConstantInitializer
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiTypes
import com.intellij.psi.augment.PsiAugmentProvider
import com.intellij.psi.impl.light.LightMethodBuilder
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.IdeaTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/**
 * Phase 7p: ways of writing Java that no pull request had shown before. For each, a small case and what Java's rules say about it,
 * written before the plugin was asked. As in [KindsOfCallsTest] the walk down, the walk up and "Flow from here" have to agree.
 */
class UnusualCodeTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun code(text: String, path: String = "shop/Case.java"): PsiJavaFile {
        val head = if (text.trimStart().startsWith("package")) "" else "package shop;\nimport java.util.*;\nimport java.util.function.*;\nimport org.springframework.web.bind.annotation.*;\n"
        return myFixture.addFileToProject(path, head + text.trimIndent()) as PsiJavaFile
    }

    /** One file for each class, as projects have them. */
    private fun files(vararg types: String): Array<PsiJavaFile> =
        types.map { code(it, "shop/${Regex("(?:class|interface|enum|record) (\\w+)").find(it)!!.groupValues[1]}.java") }.toTypedArray()

    /** `shop.Web#run(int)` as `Web.run(int)`; a class without a name by the one around it, `Web$.run()`. */
    private fun name(node: MethodNode) = node.key.removePrefix("shop.").replace('#', '.').replace(Regex("@\\d+"), "")

    private fun methods(vararg files: PsiJavaFile) = files.flatMap { PsiTreeUtil.findChildrenOfType(it, PsiMethod::class.java) }

    /** Every step between methods, as the three walks see it: "caller → called · when". [more]: methods that stand in none of the [files]. */
    private fun assertSteps(expected: String, vararg files: PsiJavaFile, more: List<PsiMethod> = emptyList()) {
        val wanted = expected.trimIndent().lines().filter(String::isNotBlank).sorted().joinToString("\n")
        val methods = methods(*files) + more
        fun line(from: MethodNode, to: MethodNode, under: List<Condition>) = "${name(from)} → ${name(to)}" + if (under.isEmpty()) "" else " · " + under.joinToString(" › ") { it.full }

        val callers = methods.filter { it.containingClass !is PsiAnonymousClass || it.containingClass is PsiEnumConstantInitializer } // else its code is part of the code around it
        val down = callers.flatMap { method ->
            val graph = CallGraphBuilder(project, GraphLimits(calleeDepth = 1))
            val from = CallTargets.node(method)
            graph.calleesDown(method).filterNot { it.method.outsideProject }.flatMap { to -> graph.conditions.getValue(from.key to to.method.key).map { line(from, to.method, it) } }
        }
        val here = callers.flatMap { method ->
            val found = LinkedHashSet<String>()
            fun visit(events: List<SeqEvent>) {
                for (event in events) when (event) {
                    is SeqCall -> if (!event.method.outsideProject && !event.recursive) found += line(CallTargets.node(method), event.method, event.under)
                    is SeqBlock -> event.branches.forEach { visit(it.events) }
                    is SeqSend -> Unit
                }
            }
            visit(CallSequenceBuilder(project, 1).build(method).events)
            found
        }
        val up = methods.filterNot { CallTargets.isAbstract(it) && CallTargets.implementationsOf(it).isNotEmpty() }.flatMap { method ->
            val graph = CallGraphBuilder(project)
            val code = CallGraphBuilder.MethodCode(method)
            graph.callers(code).filter { it.code is CallGraphBuilder.MethodCode }.flatMap { caller -> graph.conditions(caller, code).map { line(caller.code.node, code.node, it) } }
        }
        fun all(steps: List<String>) = steps.sorted().joinToString("\n")
        assertEquals("== down\n$wanted\n== Flow from here\n$wanted\n== up\n$wanted", "== down\n${all(down)}\n== Flow from here\n${all(here)}\n== up\n${all(up)}")
    }

    private fun method(file: PsiElement, name: String): PsiMethod =
        PsiTreeUtil.findChildrenOfType(file, PsiMethod::class.java).filter { "${it.containingClass?.name}.${it.name}" == name }.let { found -> found.singleOrNull() ?: error("$name: ${found.size}") }

    /** The ways from entry points to a method, as the Flows tab has them. */
    private fun up(file: PsiElement, name: String): List<String> =
        CallGraphBuilder(project).callersUp(method(file, name)).entryPaths.map { path -> "${path.entryPoint.label}: " + path.methods.joinToString(" → ") { it.display } }.sorted()

    /**
     * hertzbeat: `LogService.java` lies in another folder than its package says. Java doesn't mind, but IntelliJ looks for the uses of what is
     * neither public nor private in the package's folders only, and so not even in the file itself.
     */
    fun testFilesInAnotherFolderThanTheirPackage() = assertStepsOfAPackage("moved")

    /** The same code where it belongs. */
    fun testFilesInTheirPackagesFolder() = assertStepsOfAPackage("shop")

    private fun assertStepsOfAPackage(folder: String) {
        val home = files(
            """
            public class Till {
                static int total() { return 1; }
                void calls(Rule rule, Box box) { rule.check(); box.size(); Stock.count(); }
                void creates() { new Box(1); new Stock.Shelf(); }
                void both(Counter counter, Task task) { counter.add(); task.go(); }
                void taken(Object o) { if (o instanceof Size(var width)) { } }
                void shuts(Crate.Lid lid, Pantry pantry) { lid.shut(); pantry.last(); }
                void opens(Shop shop, Check check) { shop.open(); check.note(); }
            }
            """,
            "class Counter { Counter() { } Counter(String name) { } void add() { } void fill() { add(); } }",
            "public interface Shop { void open(); }",
            "abstract class Corner implements Shop { }",
            "interface Check { void test(); default void note() { } }", // no lambda is written for it
            "class Exact implements Check { public void test() { } public void note() { } }",
            "interface Task { void run(); default void go() { run(); } }",
            "class Quick implements Task { public void run() { } public void go() { } }",
            "class Steady implements Task { public void run() { } }",
            "class Below extends Between { void add() { } }",
            "final class Crate { public static class Lid { void shut() { } } }", // final: so no other class can hand its Lid on
            "public class Pantry { void last() { } }",
            "public class Stock { public void show() { count(); Till.total(); } static int count() { return 0; } static class Shelf { Shelf() { count(); } } }",
        )
        fun there(name: String, text: String) = code("package shop;\n${text.trimIndent()}", "$folder/$name.java")
        val away = arrayOf(
            there("Box", "class Box { Box(int n) { size(); } void size() { } }\nclass Small extends Box { Small() { super(1); } void size() { Till.total(); } }"),
            there("Rule", "abstract class Rule { abstract void check(); }\nclass Strict extends Rule { void check() { } }"),
            there("Size", "record Size(int width) { public int width() { return Till.total(); } }"),
            there("Between", "class Between extends Counter { void add() { } }"),
            there("Booth", "class Booth extends Counter { Booth() { this(1); } Booth(int n) { } }\nclass Faster extends Quick { public void go() { } }"),
            there("Kiosk", "class Kiosk extends Corner { public void open() { } public void open(int hour) { } }"),
            there("Backroom", "public class Backroom extends Pantry { void last() { } }\nclass Tight extends Crate.Lid { void shut() { } }"),
            there("Day", "class Day { Task task() { return () -> { }; } void uses(Counter c) { new Counter(); c.fill(); } void size(Object o) { if (o instanceof Size(int w)) { } } }"),
        )
        assertSteps(
            """
            Till.calls(Rule,Box) → Strict.check()
            Till.calls(Rule,Box) → Box.size() · one of these runs: Box, Small
            Till.calls(Rule,Box) → Small.size() · one of these runs: Box, Small
            Till.calls(Rule,Box) → Stock.count()
            Till.creates() → Box.Box(int)
            Till.creates() → Stock.Shelf.Shelf()
            Till.both(Counter,Task) → Counter.add() · one of these runs: Counter, Below, Between
            Till.both(Counter,Task) → Between.add() · one of these runs: Counter, Below, Between
            Till.both(Counter,Task) → Below.add() · one of these runs: Counter, Below, Between
            Till.both(Counter,Task) → Quick.go() · one of these runs: Task, Faster, Quick
            Till.both(Counter,Task) → Task.go() · one of these runs: Task, Faster, Quick
            Till.both(Counter,Task) → Faster.go() · one of these runs: Task, Faster, Quick
            Till.opens(Shop,Check) → Kiosk.open()
            Till.opens(Shop,Check) → Exact.note()
            Till.shuts(Lid,Pantry) → Crate.Lid.shut() · one of these runs: Lid, Tight
            Till.shuts(Lid,Pantry) → Tight.shut() · one of these runs: Lid, Tight
            Till.shuts(Lid,Pantry) → Pantry.last() · one of these runs: Pantry, Backroom
            Till.shuts(Lid,Pantry) → Backroom.last() · one of these runs: Pantry, Backroom
            Task.go() → Steady.run() · one of these runs: Steady, a lambda or method reference
            Till.taken(Object) → Size.width() · only when o instanceof Size
            Counter.fill() → Counter.add() · one of these runs: Counter, Below, Between
            Counter.fill() → Between.add() · one of these runs: Counter, Below, Between
            Counter.fill() → Below.add() · one of these runs: Counter, Below, Between
            Stock.show() → Stock.count()
            Stock.show() → Till.total()
            Stock.Shelf.Shelf() → Stock.count()
            Box.Box(int) → Box.size() · one of these runs: Box, Small
            Box.Box(int) → Small.size() · one of these runs: Box, Small
            Small.Small() → Box.Box(int)
            Small.size() → Till.total()
            Size.width() → Till.total()
            Booth.Booth() → Booth.Booth(int)
            Booth.Booth(int) → Counter.Counter()
            Day.uses(Counter) → Counter.Counter()
            Day.uses(Counter) → Counter.fill()
            Day.size(Object) → Size.width() · only when o instanceof Size
            """,
            *home, *away,
        )
    }

    /**
     * What `this` is: a method doesn't run on an object whose class has its own version of it. So `Task.go()` never leads to the `run()` of a
     * `Quick`, which replaces both; it does lead to that of a class that hands over with `super`.
     */
    fun testAMethodDoesNotRunOnAChildThatReplacesIt() {
        val files = files(
            "public interface Task { void run(); default void go() { run(); } }",
            "public class Quick implements Task { public void run() { } public void go() { } }",
            "public class Plain implements Task { public void run() { } }",
            "public class Handing implements Task { public void run() { } public void go() { Task.super.go(); } }",
            "public class Uses { Task task() { return () -> { }; } void make(Task task) { task.go(); } }",
            "public class Base { public void list() { load(); lambda(); } public void list(int page) { } protected void lambda() { Runnable r = () -> this.load(); } protected void load() { } }",
            "public class Own extends Base { @Override public void list() { super.list(1); } @Override protected void load() { } }", // super, but another method
            "public abstract class Middle extends Base { @Override public void list() { super.list(); } }",
            "public class Above extends Middle { @Override protected void load() { } }",
            "public class Other extends Middle { @Override public void list() { } @Override protected void load() { } }",
            "public class Said extends Base { @Override public void list() { } void other() { super.list(); } @Override protected void load() { } }",
            "public interface Dao { void save(); }",
            "public class Money implements Dao { public void save() { } }",
            "public class Stamps implements Dao { public void save() { } }",
            "public abstract class Store<D extends Dao> { protected D dao; public void keep() { dao.save(); } }",
            "public class Album extends Store<Stamps> { }",
            "public class Coins extends Store<Money> { @Override public void keep() { dao.save(); } }",
            "public abstract class Idle { public void go() { step(); } protected void step() { } }",
            "public class Busy extends Idle { @Override public void go() { } @Override protected void step() { } }", // nobody runs Idle.go: its calls are an Idle's
            "public interface Rows { default void few() { some(); } default void some() { many(); } default void many() { } }", // as hertzbeat's TraceQueryRepository
            "public class Real implements Rows { public void few() { } public void some() { } public void many() { } }",
            "public class Aside extends Middle { @Override public void list() { } private void unused() { super.list(); } @Override protected void load() { } }",
        )
        assertSteps(
            """
            Task.go() → Handing.run() · one of these runs: Handing, Plain, a lambda or method reference
            Task.go() → Plain.run() · one of these runs: Handing, Plain, a lambda or method reference
            Handing.go() → Task.go()
            Uses.make(Task) → Task.go() · one of these runs: Task, Handing, Quick
            Uses.make(Task) → Handing.go() · one of these runs: Task, Handing, Quick
            Uses.make(Task) → Quick.go() · one of these runs: Task, Handing, Quick
            Base.list() → Base.load() · one of these runs: Base, Above, Aside, Said
            Base.list() → Above.load() · one of these runs: Base, Above, Aside, Said
            Base.list() → Aside.load() · one of these runs: Base, Above, Aside, Said
            Base.list() → Said.load() · one of these runs: Base, Above, Aside, Said
            Base.list() → Base.lambda()
            Base.lambda() → Base.load() · one of these runs: Base, Above, Aside, Other, Own, Said
            Base.lambda() → Above.load() · one of these runs: Base, Above, Aside, Other, Own, Said
            Base.lambda() → Aside.load() · one of these runs: Base, Above, Aside, Other, Own, Said
            Base.lambda() → Other.load() · one of these runs: Base, Above, Aside, Other, Own, Said
            Base.lambda() → Own.load() · one of these runs: Base, Above, Aside, Other, Own, Said
            Base.lambda() → Said.load() · one of these runs: Base, Above, Aside, Other, Own, Said
            Own.list() → Base.list(int)
            Middle.list() → Base.list()
            Said.other() → Base.list()
            Aside.unused() → Middle.list()
            Store.keep() → Stamps.save()
            Coins.keep() → Money.save()
            Idle.go() → Idle.step()
            Rows.few() → Rows.some()
            Rows.some() → Rows.many()
            """,
            *files,
        )
        // Two calls on: an Own and an Other run Base.lambda() as well, but not from Base.list(), which they replace
        fun named(key: String) = methods(*files).single { name(CallTargets.node(it)) == key }
        val list = named("Base.list()")
        val loads = listOf("Above.load", "Aside.load", "Base.load", "Said.load")
        assertEquals(loads, CallGraphBuilder(project, GraphLimits(calleeDepth = 2)).calleesDown(list).single { it.method.display == "Base.lambda" }.callees.map { it.method.display }.sorted())
        fun calls(events: List<SeqEvent>): List<SeqCall> = events.flatMap { if (it is SeqBlock) it.branches.flatMap { branch -> calls(branch.events) } else listOfNotNull(it as? SeqCall) }
        val lambda = calls(CallSequenceBuilder(project, 2).build(list).events).single { it.method.display == "Base.lambda" }
        assertEquals(loads, calls(lambda.inner).map { it.method.display }.sorted())
        // In "How work gets here" a way that starts at Middle.list() has nothing to do with an Other, which replaces that one
        val way = WayFinder(project).find(named("Above.load()")).ways.single { way -> way.methods.map { it.display } == listOf("Middle.list", "Base.list", "Base.lambda", "Above.load") }
        assertEquals("one of these runs: Above, Aside", way.calls.last().under.joinToString { it.full })
        // The same where the next one has no code of its own: it is named as it is declared. The only frame is a door, whose open() paints nothing
        val frame = code("abstract class Frame { void open() { paint(); } abstract void paint(); } class Door extends Frame { void open() { } void paint() { } } class Hall { void in(Frame frame) { frame.open(); } }", "shop/Frame.java")
        assertEquals(listOf("Frame.paint"), CallGraphBuilder(project).calleesDown(method(frame, "Frame.open")).map { it.method.display })
        assertEquals("may be called dynamically (nothing in the code calls Door.paint)", NoEntryPoint.why(listOf(CallGraphBuilder(project).callersUp(method(frame, "Door.paint"))), 8))
        assertEquals("every call of it runs Door.open instead (Frame.open)", NoEntryPoint.why(listOf(CallGraphBuilder(project).callersUp(method(frame, "Frame.paint"))), 8))
    }

    /** What a call is made on is kept, but not mixed up: `step()` is written in two classes, one inside the other, and each says something else. */
    fun testACallInsideAClassInsideAMethod() {
        val files = files(
            "public class Child extends Base { void go() { } void step() { } }", // never runs Base.go
            "public class Plain extends Base { void step() { } }",
            """
            public class Base {
                void go() {
                    class Local { void run() { step(); } }
                    class Nearer extends Local { void run() { } }
                    new Local().run();
                    new Nearer().run();
                }
                void step() { }
            }""",
        )
        val callers = listOf("Base.step", "Child.step", "Plain.step").associateWith { version ->
            val code = CallGraphBuilder.MethodCode(files.firstNotNullOf { file -> methods(file).singleOrNull { "${it.containingClass?.name}.${it.name}" == version } })
            CallGraphBuilder(project).callers(code).joinToString { name(it.code.node) }
        }
        assertEquals("{Base.step=Base.go(), Child.step=, Plain.step=Base.go()}", callers.toString())
    }

    /** The same for a question with and without test code, one after the other: only a test's `Fake` has this `work()`. */
    fun testAWayUpWithAndWithoutTestCode() {
        code("package shop; public class Step { void run() { work(); } void work() { } }", "shop/Step.java")
        val real = code("package shop; public class Real extends Step { void work() { } }", "shop/Real.java")
        code("package shop; public class Runner { void go(Step s) { s.run(); } }", "shop/Runner.java")
        val fake = code("package shop; public class Fake extends Step { void work() { } }", "src/test/java/shop/Fake.java")
        fun up(file: PsiElement, name: String, tests: Boolean): String {
            val graph = CallGraphBuilder(project, withTests = tests)
            fun of(code: CallGraphBuilder.Code, self: Receivers.Self?) = graph.reaching(code, self, graph.callers(code))
            return of(CallGraphBuilder.MethodCode(method(file, name)), null).flatMap { of(it.caller.code, it.self) }.joinToString { name(it.caller.code.node) }
        }
        assertEquals("Runner.go(Step)", up(real, "Real.work", tests = false)) // the call of run() is asked here first
        assertEquals("Runner.go(Step)", up(fake, "Fake.work", tests = true))
        assertEquals("", up(fake, "Fake.work", tests = false))
    }

    /** Which of many versions a call runs is kept for the call: with and without test code apart, and until the code changes. */
    fun testACallWithManyVersions() {
        code("package shop; public interface Task { void run(); }", "shop/Task.java")
        for (n in 1..20) code("package shop; public class Task$n implements Task { public void run() { } }", "shop/Task$n.java")
        code("package shop; public class Fake implements Task { public void run() { } }", "src/test/java/shop/Fake.java")
        val runner = code("package shop; public class Runner { void any(Task t) { t.run(); } void one(Task1 t) { t.run(); } }", "shop/Runner.java")
        val (any, one) = PsiTreeUtil.findChildrenOfType(runner, PsiMethodCallExpression::class.java).toList()
        fun versions(call: PsiMethodCallExpression, tests: Boolean = false) = CallTargets.runs(call, call.resolveMethod()!!, tests).size
        assertEquals("20, 21, 20, 1", "${versions(any)}, ${versions(any, tests = true)}, ${versions(any)}, ${versions(one)}")
        code("package shop; public class Task21 implements Task { public void run() { } }", "shop/Task21.java")
        assertEquals("21, 22, 1", "${versions(any)}, ${versions(any, tests = true)}, ${versions(one)}")
    }

    /** Whether a file is test code is kept, until it moves or its folder is marked as another kind. */
    fun testAFileBecomesTestCode() {
        val store = code("package shop; public class Store { void put() { } }", "shop/Store.java")
        val user = code("package shop; public class User { void use(Store s) { s.put(); } }", "shop/User.java")
        val checks = code("package checks; public class Checks { }", "checks/Checks.java")
        fun callers() = CallGraphBuilder(project).callers(CallGraphBuilder.MethodCode(methods(store).single())).joinToString { name(it.code.node) }
        assertEquals("User.use(Store), false, false", "${callers()}, ${ProjectCode.isTest(user)}, ${ProjectCode.isTest(checks)}")
        val tests = myFixture.tempDirFixture.findOrCreateDir("src/test/java/shop")
        ApplicationManager.getApplication().runWriteAction { user.virtualFile.move(this, tests) }
        assertEquals(", true, false", "${callers()}, ${ProjectCode.isTest(user)}, ${ProjectCode.isTest(checks)}")
        val folder = checks.virtualFile.parent
        PsiTestUtil.addSourceRoot(module, folder, true)
        try {
            assertTrue(ProjectCode.isTest(checks))
        } finally {
            PsiTestUtil.removeSourceRoot(module, folder)
        }
        assertFalse(ProjectCode.isTest(checks))
    }

    /**
     * gravitee-api-management: `@EqualsAndHashCode(callSuper = true)` writes a `hashCode()` that calls `super.hashCode()`. It stands in no file,
     * only in IntelliJ's view of the class, and the parent's method runs on such a child all the same.
     */
    fun testAMethodLombokWritesCanHandOver() {
        val bodies = mapOf("Event" to "{ int result = super.hashCode(); return result * 59; }", "Alone" to "{ return 1; }", "Late" to "{ return super.hashCode(); }", "Below" to "{ return 2; }")
        val lombok = object : PsiAugmentProvider() {
            override fun <T : PsiElement> getAugments(element: PsiElement, type: Class<T>, nameHint: String?): List<T> {
                val body = (element as? PsiClass)?.takeIf { type == PsiMethod::class.java }?.let { bodies[it.name] } ?: return emptyList()
                val made = object : LightMethodBuilder(element.manager, JavaLanguage.INSTANCE, "hashCode") {
                    override fun getBody() = JavaPsiFacade.getElementFactory(project).createCodeBlockFromText(body, this)
                }
                return listOf(type.cast(made.setMethodReturnType(PsiTypes.intType()).addModifier(PsiModifier.PUBLIC).setContainingClass(element)))
            }
        }
        PsiAugmentProvider.EP_NAME.point.registerExtension(lombok, testRootDisposable)
        assertSteps(
            """
            Base.hashCode() → Event.id() · one of these runs: Event, Plain
            Base.hashCode() → Plain.id() · one of these runs: Event, Plain
            """,
            *files(
                "public abstract class Base { protected abstract void id(); public int hashCode() { id(); return 1; } }",
                "public class Plain extends Base { protected void id() { } }",
                "public class Event extends Base { protected void id() { } }",
                "public class Below extends Event { protected void id() { } }", // Lombok's again, without callSuper
                "public class Alone extends Base { protected void id() { } }",
                "public abstract class Own extends Base { public int hashCode() { return 3; } }",
                "public class Late extends Own { protected void id() { } }", // hands over, but to Own's
            ),
        )
    }

    /** A `super()` that nobody writes runs the parent's constructor without values; when it has none, the one that takes any number of them. */
    fun testAnUnwrittenSuperCallCanMeanAnyNumberOfValues() {
        val files = files(
            "public class Named { Named(String... names) { note(); } Named(int n, String... names) { } static void note() { } }",
            "public class First extends Named { First() { note(); } First(int n) { super(n); } First(long n) { this(); } }",
            "public class Plain extends Named { }",
            "public class Both { Both() { } Both(String... names) { } }",
            "public class Second extends Both { Second() { } }",
            "public class Third extends Both { Third() { super(\"a\"); } }",
            "public class Silent extends Both { }",
            "public class Hidden { private Hidden() { } Hidden(Object... all) { } Hidden(String... all) { } static class In extends Hidden { In() { } } }",
            "public class Fourth extends Hidden { Fourth() { } }", // the private one is out of reach, and a String is nearer than an Object
            "public class Open { Open() { } protected Open(int... sizes) { } }",
        ) + code("package other; public class Far extends shop.Open { Far() { } }", "other/Far.java") // so is one of the package only
        assertSteps(
            """
            Named.Named(String[]) → Named.note()
            First.First() → Named.Named(String[])
            First.First() → Named.note()
            First.First(int) → Named.Named(int,String[])
            First.First(long) → First.First()
            Second.Second() → Both.Both()
            Third.Third() → Both.Both(String[])
            Hidden.In.In() → Hidden.Hidden()
            Fourth.Fourth() → Hidden.Hidden(String[])
            other.Far.Far() → Open.Open(int[])
            """,
            *files,
        )
        val constructors = methods(*files).filter { it.isConstructor }.associateBy { name(CallTargets.node(it)) }
        // The order the code runs in; and the callers with the constructors Java writes, which stand in no file
        assertEquals("Named.Named(String[]), Named.note()", CallGraphBuilder(project).calleesDown(constructors.getValue("First.First()")).joinToString { name(it.method) })
        fun callers(of: String) = CallGraphBuilder(project).let { graph -> graph.callers(CallGraphBuilder.MethodCode(constructors.getValue(of))) }.map { name(it.code.node) }.sorted().joinToString()
        assertEquals("First.First(), Plain.Plain()", callers("Named.Named(String[])"))
        assertEquals("Second.Second(), Silent.Silent()", callers("Both.Both()"))
        assertEquals("Third.Third()", callers("Both.Both(String[])"))
    }

    /** Only Java code is read. But a child written in Kotlin can hand over with `super.go()` as well. */
    fun testAChildInKotlinCanHandOver() {
        val java = files(
            "public abstract class Base { public void go() { hook(); } protected abstract void hook(); }",
            "public class Plain extends Base { protected void hook() { } }",
            "public class Loud extends Base { public void go() { } protected void hook() { } }",
        )
        myFixture.addFileToProject("shop/Audit.kt", "package shop\n\nclass Audit : Base() {\n    override fun go() { super.go() }\n    override fun hook() { }\n}\n")
        myFixture.addFileToProject("shop/Quiet.kt", "package shop\n\nclass Quiet : Base() {\n    override fun go() { }\n    override fun hook() { }\n}\n")
        // Kotlin's plugin answers in the background only
        ApplicationManager.getApplication().executeOnPooledThread {
            ReadAction.run<RuntimeException> {
                val kotlin = listOf("Audit", "Quiet").map { JavaPsiFacade.getInstance(project).findClass("shop.$it", GlobalSearchScope.projectScope(project))!! }
                assertEquals(listOf("kotlin", "kotlin"), kotlin.map { it.language.id })
                assertSteps(
                    """
                    Base.go() → Audit.hook() · one of these runs: Audit, Plain
                    Base.go() → Plain.hook() · one of these runs: Audit, Plain
                    """,
                    *java,
                    more = kotlin.flatMap { it.findMethodsByName("hook", false).toList() },
                )
            }
        }.get()
    }

    /**
     * kestra #14505: `try (Worker w = …)` ends with the `close()` that the worker's class has from its parent. The file names neither the
     * parent nor the class, and with `var` it names nothing at all.
     */
    fun testATryBlockClosesWhatItsFileDoesNotName() {
        val all = files(
            "public class Base implements AutoCloseable { public void close() { free(); } void free() { } }",
            "public interface Worker extends AutoCloseable { void close(); void work(); }",
            "public class Agent extends Base implements Worker { public void work() { } }",
            "public class Pool { Agent open() { return null; } }",
            "public class Lent { void byInterface(Worker given) { try (Worker w = given) { } } }",
            """
            public class Web {
                private Pool pool; private Agent kept;
                void child() { try (Agent a = null) { } }
                void unnamed() { try (var a = pool.open()) { } }
                void opened(Agent a) { try (a) { } }
                void field() { try (this.kept) { } }
                void other(Runnable r) { r.run(); }
            }
            """,
        )
        assertSteps(
            """
            Base.close() → Base.free()
            Web.child() → Base.close()
            Lent.byInterface(Worker) → Base.close()
            Web.unnamed() → Pool.open()
            Web.unnamed() → Base.close()
            Web.opened(Agent) → Base.close()
            Web.field() → Base.close()
            """,
            *all,
        )
    }

    /** Each of these stands alone in its file, which names neither the class nor a parent of it. */
    fun testATryBlockWhoseFileNamesNothing() {
        val all = files(
            "public class Door implements AutoCloseable { public void close() { free(); } void free() { } }",
            "public class Pool { final Door kept = null; Door open() { return null; } }",
            "public class Desk { protected final Door mine = null; }",
            "public class Declared { Pool pool; void a() { try (var w = pool.open()) { } } }",
            "public class Before { Pool pool; void b() { var w = pool.open(); try (w) { } } }",
            "public class Elsewhere { Pool pool; void c() { try (pool.kept) { } } }",
            "public class Inherited extends Desk { void d() { try (mine) { } } }",
            "public class Second { Pool pool; void e(java.io.Reader r) throws Exception { var w = pool.open(); try (r; w) { } } }",
            "public class Last { Pool pool; void f() throws Exception { var w = pool.open(); try (java.io.Reader r = null; w) { } } }",
        )
        assertSteps(
            """
            Door.close() → Door.free()
            Declared.a() → Pool.open()
            Declared.a() → Door.close()
            Before.b() → Pool.open()
            Before.b() → Door.close()
            Elsewhere.c() → Door.close()
            Inherited.d() → Door.close()
            Second.e(Reader) → Pool.open()
            Second.e(Reader) → Door.close()
            Last.f() → Pool.open()
            Last.f() → Door.close()
            """,
            *all,
        )
    }

    /** kestra #14505: what is held as `A & B` is both at once, so a class that is only a B never runs. */
    fun testSomethingHeldAsTwoTypesAtOnceIsBoth() {
        val all = files(
            "public abstract class Task { void log() { } }",
            "public interface Startable { void start(); default void later() { start(); } }",
            "public class Subflow extends Task implements Startable { public void start() { } }",
            "public record Wrapper(Task task) implements Startable { public void start() { } }",
            "public enum Step implements Startable { ONE; public void start() { } }",
            """
            public class Web {
                void cast(Task task) { ((Task & Startable) task).start(); }
                void variable(Task task) { var both = (Task & Startable) task; both.start(); }
                <T extends Task & Startable> void typed(T both) { both.start(); }
                <T extends Task & Startable> void each(List<T> all) { all.forEach(T::start); }
                <E extends Enum<E> & Startable> void step(E step) { step.start(); }
                void any(Startable one) { one.start(); }
                void castLater(Task task) { ((Task & Startable) task).later(); }
                <T extends Task & Startable> void typedLater(T both) { both.later(); }
            }
            """,
        )
        assertSteps(
            """
            Web.cast(Task) → Subflow.start()
            Web.variable(Task) → Subflow.start()
            Web.typed(T) → Subflow.start()
            Web.each(List) → Subflow.start()
            Web.step(E) → Step.start()
            Web.any(Startable) → Step.start() · one of these runs: Step, Subflow, Wrapper
            Web.any(Startable) → Subflow.start() · one of these runs: Step, Subflow, Wrapper
            Web.any(Startable) → Wrapper.start() · one of these runs: Step, Subflow, Wrapper
            Web.castLater(Task) → Startable.later()
            Web.typedLater(T) → Startable.later()
            Startable.later() → Step.start() · one of these runs: Step, Subflow, Wrapper
            Startable.later() → Subflow.start() · one of these runs: Step, Subflow, Wrapper
            Startable.later() → Wrapper.start() · one of these runs: Step, Subflow, Wrapper
            """,
            *all,
        )
        for (name in listOf("castLater", "typedLater")) {
            assertEquals(name, listOf("Subflow.start"), CallGraphBuilder(project).calleesDown(method(all.last(), "Web.$name")).flatMap { it.callees }.map { it.method.display })
        }
    }

    /** Which version the parents have doesn't matter when every class that is both has its own. */
    fun testTheParentsVersionOfSomethingHeldAsTwoTypes() {
        val all = files(
            "public class Job { void go() { } void stop() { } void pause() { } }",
            "public class Mail extends Job { void go() { } void stop() { } }",
            "public interface Urgent { }",
            "public class Express extends Mail implements Urgent { void go() { } }",
            "public abstract class Pressing extends Mail implements Urgent { }", // is both, but nobody creates one
            "public class Now extends Pressing { void go() { } }",
            "public interface Rare { }",
            """
            public class Web {
                <T extends Job & Urgent> void both(T it) { it.go(); it.stop(); it.pause(); }
                void cast(Job job) { ((Job & Urgent) job).go(); }
                void nobody(Job job) { ((Job & Rare) job).go(); }
                void any(Job job) { job.stop(); }
            }
            """,
        )
        assertSteps(
            """
            Web.both(T) → Express.go() · one of these runs: Express, Now
            Web.both(T) → Now.go() · one of these runs: Express, Now
            Web.both(T) → Mail.stop()
            Web.both(T) → Job.pause()
            Web.cast(Job) → Express.go() · one of these runs: Express, Now
            Web.cast(Job) → Now.go() · one of these runs: Express, Now
            Web.nobody(Job) → Job.go()
            Web.any(Job) → Job.stop() · one of these runs: Job, Mail
            Web.any(Job) → Mail.stop() · one of these runs: Job, Mail
            """,
            *all,
        )
    }

    /** A lambda of an interface that extends both is both, and keeps the `default` method. */
    fun testALambdaHeldAsTwoTypes() {
        val all = files(
            "public interface Step { default void go() { } void run(); }",
            "public interface Urgent { }",
            "public interface Quick extends Step, Urgent { }",
            "public class Express implements Step, Urgent { public void go() { } public void run() { } }",
            """
            public class Web {
                <T extends Step & Urgent> void both(T it) { it.go(); }
                void start() { Quick quick = () -> { }; both(quick); }
            }
            """,
        )
        assertSteps(
            """
            Web.both(T) → Step.go() · one of these runs: Step, Express
            Web.both(T) → Express.go() · one of these runs: Step, Express
            Web.start() → Web.both(T)
            """,
            *all,
        )
    }

    /** A class in the middle that nobody creates, and whose children all have their own version: only `super.go()` runs its code. */
    fun testAVersionInTheMiddleThatEveryChildReplaces() {
        val all = files(
            "public class Job { void go() { } void stop() { } }",
            "public abstract class Timed extends Job { void go() { } void stop() { } }",
            "public class Daily extends Timed { void go() { } }",
            "public class Hourly extends Timed { void go() { super.go(); } void stop() { } }",
            "public abstract class Weekly extends Timed { }", // nobody creates one, so it keeps nothing
            """
            public class Web {
                void any(Job job) { job.go(); }
                void stop(Job job) { job.stop(); }
                void timed(Timed job) { job.go(); }
            }
            """,
        )
        assertSteps(
            """
            Hourly.go() → Timed.go()
            Web.any(Job) → Job.go() · one of these runs: Job, Daily, Hourly
            Web.any(Job) → Daily.go() · one of these runs: Job, Daily, Hourly
            Web.any(Job) → Hourly.go() · one of these runs: Job, Daily, Hourly
            Web.stop(Job) → Job.stop() · one of these runs: Job, Hourly, Timed
            Web.stop(Job) → Hourly.stop() · one of these runs: Job, Hourly, Timed
            Web.stop(Job) → Timed.stop() · one of these runs: Job, Hourly, Timed
            Web.timed(Timed) → Daily.go() · one of these runs: Daily, Hourly
            Web.timed(Timed) → Hourly.go() · one of these runs: Daily, Hourly
            """,
            *all,
        )
    }

    /** A lambda is an object of the interface it is written for: it has that one's methods, not those of an interface below it. */
    fun testAVersionBelowTheInterfaceALambdaIsWrittenFor() {
        val all = files(
            "public interface Job { boolean go(); default void stop() { } default void pause() { } }",
            "public interface Timed extends Job { void plan(); default void stop() { } default void pause() { } }",
            "public class Daily implements Timed { public boolean go() { return true; } public void plan() { } public void stop() { } }",
            "public interface Quick extends Job { default void stop() { } }",
            "public class Mail implements Quick { public boolean go() { return true; } public void stop() { } }",
            """
            public class Web {
                void lambda() { Job job = () -> true; job.stop(); }
                void quick() { Quick job = () -> true; job.stop(); }
                void any(Job job) { job.stop(); }
                void anyQuick(Quick job) { job.stop(); }
                void pause(Job job) { job.pause(); }
            }
            """,
        )
        assertSteps(
            """
            Web.lambda() → Job.stop()
            Web.quick() → Quick.stop()
            Web.any(Job) → Job.stop() · one of these runs: Job, Daily, Mail, Quick
            Web.any(Job) → Daily.stop() · one of these runs: Job, Daily, Mail, Quick
            Web.any(Job) → Mail.stop() · one of these runs: Job, Daily, Mail, Quick
            Web.any(Job) → Quick.stop() · one of these runs: Job, Daily, Mail, Quick
            Web.anyQuick(Quick) → Mail.stop() · one of these runs: Quick, Mail
            Web.anyQuick(Quick) → Quick.stop() · one of these runs: Quick, Mail
            Web.pause(Job) → Job.pause() · one of these runs: Job, Timed
            Web.pause(Job) → Timed.pause() · one of these runs: Job, Timed
            """,
            *all,
        )
    }

    /** The same along a whole way: the parent's method calls a step on an object that is known to be two things. */
    fun testAWayOverSomethingHeldAsTwoTypes() {
        val all = files(
            "public abstract class Task { public void go() { step(); } protected abstract void step(); }",
            "public interface Startable { }",
            "public class Subflow extends Task implements Startable { protected void step() { } }",
            "public class Mail extends Task { protected void step() { } }",
            "@RestController public class Web { @GetMapping(\"/go\") <T extends Task & Startable> void go(T both) { both.go(); } }",
        )
        assertEquals(listOf("GET /go: Web.go → Task.go → Subflow.step"), up(all[2], "Subflow.step"))
        assertEquals(emptyList<String>(), up(all[3], "Mail.step"))
    }

    /** Java 25 (JEP 513): code may stand before `super(…)` and `this(…)`. */
    fun testAConstructorWithCodeBeforeItsSuperCall() = IdeaTestUtil.withLevel(module, LanguageLevel.JDK_25) {
        val all = files(
            "public class Parent { Parent() { } Parent(int size) { } }",
            """
            public class Child extends Parent {
                private final Object kept = Child.make();
                Child(int size) { check(size); super(size); }
                Child(String size) { int n = parse(size); this(n); }
                static void check(int n) { } static int parse(String s) { return 1; } static Object make() { return null; }
            }
            """,
        )
        assertSteps(
            """
            Child.Child(int) → Child.check(int)
            Child.Child(int) → Parent.Parent(int)
            Child.Child(String) → Child.parse(String)
            Child.Child(String) → Child.Child(int)
            """,
            *all,
        )
        assertEquals("only the constructor that hands over to no other runs the fields", listOf("Child(int)"), creators(all[1], "Child.make"))
    }

    /** The constructors on the ways up from a method that a field's initializer calls. */
    private fun creators(file: PsiElement, name: String): List<String> {
        val graph = CallGraphBuilder(project)
        val field = graph.callers(CallGraphBuilder.MethodCode(method(file, name))).single()
        return graph.callers(field.code).map { it.code.node.key.substringAfter('#') }
    }

    /** JLS 8.4.8.1: a method without a modifier isn't overridden by one of the same name in a child in another package. */
    fun testAPackagesOwnMethodIsNotReplacedFromAnotherPackage() {
        val base = code("package shop.a; public class Base { public void run() { step(); } void step() { } }", "shop/a/Base.java")
        val near = code("package shop.a; public class Near extends Base { void step() { } }", "shop/a/Near.java")
        val far = code("package shop.b; public class Far extends shop.a.Base { void step() { } }", "shop/b/Far.java")
        val web = code("package shop; class Web { void near(shop.a.Near n) { n.run(); } void far(shop.b.Far f) { f.run(); } }", "shop/Web.java")
        assertSteps(
            """
            a.Base.run() → a.Base.step() · one of these runs: Base, Near
            a.Base.run() → a.Near.step() · one of these runs: Base, Near
            Web.near(Near) → a.Base.run()
            Web.far(Far) → a.Base.run()
            """,
            base, near, far, web,
        )
        fun below(name: String) = CallGraphBuilder(project).calleesDown(method(web, name)).flatMap { it.callees }.map { it.method.display }
        assertEquals(listOf("Near.step"), below("Web.near"))
        assertEquals(listOf("Base.step"), below("Web.far"))
    }

    /** `A.super.go()` names the interface whose version runs; a private method of an interface and a static one have only one version. */
    fun testCallsOfOneInterfacesVersion() {
        val file = code(
            """
            interface Left { default void go() { mine(); } private void mine() { } static void all() { } }
            interface Right { default void go() { } }
            class Both implements Left, Right { public void go() { Left.super.go(); Right.super.go(); Left.all(); } }
            class Third extends Both { public void go() { super.go(); Runnable r = super::go; } }
            """,
        )
        assertSteps(
            """
            Left.go() → Left.mine()
            Both.go() → Left.go()
            Both.go() → Right.go()
            Both.go() → Left.all()
            Third.go() → Both.go()
            """,
            file,
        )
    }

    /** What a condition, a `switch` or a generic method hands over is one of its types. */
    fun testCallsOnWhatAnExpressionGives() {
        val file = code(
            """
            sealed interface Shape permits Circle, Square { double area(); }
            record Circle(double r) implements Shape { public double area() { return r; } }
            record Square(double a) implements Shape { public double area() { return a; } }
            class Web {
                Circle circle; Square square;
                void either(boolean b) { (b ? circle : square).area(); }
                void cases(int n) { (switch (n) { case 1 -> circle; default -> { yield circle; } }).area(); }
                void picked() { pick(square, square).area(); }
                void exactly() { this.<Circle>pick(circle, circle).area(); }
                <T> T pick(T a, T b) { return a; }
            }
            """,
        )
        assertSteps(
            """
            Web.either(boolean) → Circle.area() · one of these runs: Circle, Square
            Web.either(boolean) → Square.area() · one of these runs: Circle, Square
            Web.cases(int) → Circle.area()
            Web.picked() → Web.pick(T,T)
            Web.picked() → Square.area()
            Web.exactly() → Web.pick(T,T)
            Web.exactly() → Circle.area()
            """,
            file,
        )
    }

    /** Constructors in unusual places: of an inner class on another object, with types, of an anonymous child, of a class made by a method reference. */
    fun testUnusualConstructors() {
        val file = code(
            """
            class Outer {
                class Inner { Inner(int n) { } }
                class Deeper extends Inner { Deeper() { super(1); } }
            }
            class Far extends Outer.Inner { Far(Outer outer) { outer.super(2); } }
            class Typed { <T> Typed(T value) { } }
            abstract class Plan { Plan(int n) { } abstract void step(); void run() { step(); } }
            class Web {
                void inner(Outer outer) { outer.new Inner(3); }
                void typed() { new <String>Typed("a"); }
                void planned() { new Plan(4) { void step() { } }.run(); }
                void made(List<String> all) { all.stream().map(Typed::new); }
                void arrays(List<String> all) { all.toArray(String[]::new); }
            }
            """,
        )
        assertSteps(
            """
            Deeper.Deeper() → Inner.Inner(int)
            Far.Far(Outer) → Inner.Inner(int)
            Plan.run() → Web$.step()
            Web.inner(Outer) → Inner.Inner(int)
            Web.typed() → Typed.Typed(T)
            Web.planned() → Plan.Plan(int)
            Web.planned() → Plan.run()
            Web.made(List) → Typed.Typed(T)
            """.replace("Deeper.D", "Outer.Deeper.D").replace(Regex("→ Inner."), "→ Outer.Inner."),
            file,
        )
    }

    /** trino #32070: what a `case` asks before it fits runs too, in "Flow from here" as in Flows. */
    fun testCallsInACasesCondition() {
        val file = code(
            """
            class Order { boolean paid() { return true; } }
            class Web {
                void rule(Object o) { switch (o) { case Order a when a.paid() && small(a) -> ship(); case String s -> mail(); default -> { } } }
                void label(Object o) { switch (o) { case Order a when small(a): ship(); break; default: mail(); } }
                boolean small(Order a) { return true; } void ship() { } void mail() { }
            }
            """,
        )
        assertSteps(
            """
            Web.rule(Object) → Order.paid() · case Order a of switch (o)
            Web.rule(Object) → Web.small(Order) · case Order a of switch (o) › only when a.paid()
            Web.rule(Object) → Web.ship() · case Order a when a.paid() && small(a) of switch (o)
            Web.rule(Object) → Web.mail() · case String s of switch (o)
            Web.label(Object) → Web.small(Order) · case Order a of switch (o)
            Web.label(Object) → Web.ship() · case Order a when small(a) of switch (o)
            Web.label(Object) → Web.mail() · default of switch (o)
            """,
            file,
        )
    }

    /** JLS 14.30.2: `case Range(var low, var high)` reads each value with the record's method, which a class may write itself. */
    fun testARecordTakenApartRunsItsWrittenMethods() {
        val file = code(
            """
            record Range(int low, int high) { public int low() { return Math.max(low, 0); } int high(int most) { return most; } }
            class Web {
                int tested(Object o) { return o instanceof Range(var a, int b) ? a + b : 0; }
                int cases(Object o) { return switch (o) { case Range(int a, int b) when a > 1 -> a; default -> 0; }; }
                int kept(Object o) { return o instanceof Range r ? 1 : 0; }
            }
            """,
        )
        assertSteps(
            """
            Web.tested(Object) → Range.low() · only when o instanceof Range
            Web.cases(Object) → Range.low() · case Range(int a, int b) of switch (o)
            """,
            file,
        )
    }

    /** JLS 8.4.8 and 9.4.1: a class's method goes before an interface's, and the nearer interface's before the one above it. */
    fun testWhichInheritedVersionAClassHas() {
        val file = code(
            """
            interface Top { default void go() { } }
            interface Near extends Top { default void go() { } }
            class Parent { public void go() { } }
            class ByInterface implements Top, Near { }
            class ByParent extends Parent implements Near { }
            abstract class Again extends Parent { public abstract void go(); }
            class Last extends Again { public void go() { } }
            class Web {
                void byInterface(ByInterface c) { c.go(); }
                void byParent(ByParent c) { c.go(); }
                void again(Again c) { c.go(); }
                void near(Near c) { c.go(); }
            }
            """,
        )
        assertSteps(
            """
            Web.byInterface(ByInterface) → Near.go()
            Web.byParent(ByParent) → Parent.go()
            Web.again(Again) → Last.go()
            Web.near(Near) → Near.go() · one of these runs: Near, Parent
            Web.near(Near) → Parent.go() · one of these runs: Near, Parent
            """,
            file,
        )
    }

    /** What overrides what, where the two are written differently: varargs and an array, a generic method, a parent without its types. */
    fun testVersionsWrittenInAnotherWay() {
        val file = code(
            """
            abstract class Base<T> { abstract void many(T... all); abstract <A> void typed(A a, T t); abstract void set(T t); }
            class Words extends Base<String> { void many(String[] all) { } <B> void typed(B b, String t) { } void set(String t) { } void set(Integer t) { } }
            class Raw extends Base { void many(Object... all) { } void typed(Object a, Object t) { } void set(Object t) { } }
            class Web {
                Base<String> words; Base raw;
                void words() { words.many("a", "b"); words.typed(1, "a"); words.set("a"); }
                void numbers(Base<Integer> numbers) { numbers.set(1); }
            }
            """,
        )
        assertSteps(
            """
            Web.words() → Raw.many(Object[]) · one of these runs: Raw, Words
            Web.words() → Words.many(String[]) · one of these runs: Raw, Words
            Web.words() → Raw.typed(Object,Object) · one of these runs: Raw, Words
            Web.words() → Words.typed(B,String) · one of these runs: Raw, Words
            Web.words() → Raw.set(Object) · one of these runs: Raw, Words
            Web.words() → Words.set(String) · one of these runs: Raw, Words
            Web.numbers(Base) → Raw.set(Object)
            """,
            file,
        )
    }

    /** JLS 6.5.7.1, 8.4.8: which object a name without anything before it means, inside classes in classes. */
    fun testCallsFromInsideAnInnerClass() {
        val file = code(
            """
            class Base { void go() { } void only() { } }
            class Outer extends Base {
                void go() { }
                class Inner { void run() { go(); only(); Outer.super.go(); Outer.this.go(); } }
                class Own extends Base { void run() { go(); super.go(); Outer.this.go(); } }
                Runnable later() { return new Runnable() { public void run() { go(); Outer.super.go(); } }; }
                static class Child extends Outer { void go() { } }
            }
            """,
        )
        assertSteps(
            """
            Outer.Inner.run() → Outer.go() · one of these runs: Outer, Child
            Outer.Inner.run() → Outer.Child.go() · one of these runs: Outer, Child
            Outer.Inner.run() → Base.only()
            Outer.Inner.run() → Base.go()
            Outer.Own.run() → Base.go()
            Outer.Own.run() → Outer.go() · one of these runs: Outer, Child
            Outer.Own.run() → Outer.Child.go() · one of these runs: Outer, Child
            Outer.later() → Outer.go() · one of these runs: Outer, Child
            Outer.later() → Outer.Child.go() · one of these runs: Outer, Child
            Outer.later() → Base.go()
            """,
            file,
        )
    }

    /** JLS 8.4.8: a private and a static method aren't replaced by one of the same name in a child; `super.go()` can mean the grandparent's. */
    fun testMethodsThatAChildOnlySeemsToReplace() {
        val file = code(
            """
            class Top { void go() { } static void make() { } }
            class Parent extends Top { private void own() { } static void all() { } void run() { own(); all(); } }
            class Child extends Parent { void own() { } static void all() { } void go() { super.go(); } void both() { own(); all(); make(); Child.make(); } }
            class Web { void web(Child c, Parent p) { c.run(); p.go(); } }
            """,
        )
        assertSteps(
            """
            Parent.run() → Parent.own()
            Parent.run() → Parent.all()
            Child.go() → Top.go()
            Child.both() → Child.own()
            Child.both() → Child.all()
            Child.both() → Top.make()
            Web.web(Child,Parent) → Parent.run()
            Web.web(Child,Parent) → Top.go() · one of these runs: Top, Child
            Web.web(Child,Parent) → Child.go() · one of these runs: Top, Child
            """,
            file,
        )
    }

    /** What a pattern, a `catch` of two kinds, a child's narrower return type and a `? extends` say about the object a call is made on. */
    fun testCallsOnWhatAPatternOrAnotherMethodSaysItIs() {
        val file = code(
            """
            sealed interface Shape permits Circle, Square { double area(); }
            record Circle(double r) implements Shape { public double area() { return r; } }
            record Square(double a) implements Shape { public double area() { return a; } }
            record Box<T extends Shape>(T content) { }
            interface Factory { Shape create(); }
            class Circles implements Factory { public Circle create() { return null; } }
            class Failure extends RuntimeException { int code() { return 0; } }
            class Late extends Failure { int code() { return 1; } } class Lost extends Failure { int code() { return 2; } } class Other extends Failure { int code() { return 3; } }
            class Web {
                Circles circles; Factory any;
                void pattern(Box<Circle> box) { switch (box) { case Box<Circle>(var c) -> c.area(); } }
                void typed(Object o) { if (o instanceof Box<?>(Square s)) s.area(); }
                void not(Shape shape) { if (!(shape instanceof Circle c)) return; c.area(); }
                void narrower() { circles.create().area(); }
                void wider() { any.create().area(); }
                void each(List<? extends Shape> all) { for (var one : all) one.area(); }
                void caught() { try { narrower(); } catch (Late | Lost e) { e.code(); } }
            }
            """,
        )
        assertSteps(
            """
            Web.pattern(Box) → Circle.area() · case Box<Circle>(var c) of switch (box)
            Web.typed(Object) → Square.area() · if o instanceof Box<?>(Square s)
            Web.not(Shape) → Circle.area()
            Web.narrower() → Circles.create()
            Web.narrower() → Circle.area()
            Web.wider() → Circles.create()
            Web.wider() → Circle.area() · one of these runs: Circle, Square
            Web.wider() → Square.area() · one of these runs: Circle, Square
            Web.each(List) → Circle.area() · for each one in all › one of these runs: Circle, Square
            Web.each(List) → Square.area() · for each one in all › one of these runs: Circle, Square
            Web.caught() → Web.narrower()
            Web.caught() → Late.code() · on Late | Lost › one of these runs: Late, Lost
            Web.caught() → Lost.code() · on Late | Lost › one of these runs: Late, Lost
            """,
            file,
        )
    }

    /** A builder whose parent knows its child's type, a class with its code in `{{ }}`, a method handed over from what another returns, an array's size. */
    fun testBuildersAndCodeWithoutAMethodOfItsOwn() {
        val file = code(
            """
            abstract class Builder<B extends Builder<B>> { abstract B self(); void note() { } B name(String n) { note(); return self(); } }
            class Mail extends Builder<Mail> { Mail self() { return this; } Mail to(String t) { return self(); } void note() { } }
            class Call extends Builder<Call> { Call self() { return this; } }
            class Bag { void add(int n) { } Runnable later() { return null; } int size() { return 1; } }
            enum Op { ADD { void go() { super.go(); more(); } }, SUB; void go() { } void more() { } }
            interface Step { void go(); default Step then(Step next) { return () -> { go(); next.go(); }; } }
            class Web {
                Bag bag;
                void built(Mail mail) { mail.name("a").to("b"); }
                void filled() { new Bag() {{ add(1); }}; }
                void handed(List<Integer> all) { all.forEach(pick()::add); new Thread(bag.later()::run); }
                Bag pick() { return bag; }
                void sized() { Object[] made = new Object[bag.size()]; }
                void op(Op op) { op.go(); Op.SUB.more(); }
            }
            """,
        )
        assertSteps(
            """
            Builder.name(String) → Builder.note() · one of these runs: Builder, Mail
            Builder.name(String) → Mail.note() · one of these runs: Builder, Mail
            Builder.name(String) → Mail.self() · one of these runs: Call, Mail
            Builder.name(String) → Call.self() · one of these runs: Call, Mail
            Mail.to(String) → Mail.self()
            Web.built(Mail) → Builder.name(String)
            Web.built(Mail) → Mail.to(String)
            Web.filled() → Bag.add(int)
            Web.handed(List) → Web.pick()
            Web.handed(List) → Bag.add(int)
            Web.handed(List) → Bag.later()
            Web.sized() → Bag.size()
            Web.op(Op) → Op.go() · one of these runs: Op, Op.ADD
            Web.op(Op) → Op$.go() · one of these runs: Op, Op.ADD
            Web.op(Op) → Op.more()
            Step.then(Step) → Step.go()
            Op$.go() → Op.go()
            Op$.go() → Op.more()
            """,
            file,
        )
        assertEquals(listOf("Op.go", "Op.more"), CallGraphBuilder(project, GraphLimits(calleeDepth = 1)).calleesDown(methods(file).single { it.name == "go" && it.containingClass is PsiEnumConstantInitializer }).map { it.method.display })
        fun below(name: String) = CallGraphBuilder(project).calleesDown(method(file, name)).flatMap { it.callees }.map { it.method.display }
        assertEquals("a mail's name() notes and returns the mail", listOf("Mail.note", "Mail.self", "Mail.self"), below("Web.built"))
    }

    /** JLS 14.14.2, 15.18.1: calls Java makes and nobody writes aren't followed; a changed method that only they reach says so. */
    fun testCallsJavaMakesByItselfAreSaidNotToBeFollowed() {
        val file = code(
            """
            class Lines implements Iterable<String>, Comparable<Lines> {
                public Iterator<String> iterator() { return null; }
                public int compareTo(Lines other) { return 0; }
                public String toString() { return ""; }
                public boolean equals(Object o) { return true; }
            }
            @RestController class Web { @GetMapping("/a") void web(Lines lines) { for (String line : lines) { } String text = "a" + lines; } }
            """,
        )
        assertEquals(
            """
            iterator: may be called through Iterable.iterator, whose calls aren't followed
            compareTo: may be called through Comparable.compareTo, whose calls aren't followed
            toString: may be called through Object.toString, whose calls aren't followed
            equals: may be called through Object.equals, whose calls aren't followed
            """.trimIndent(),
            listOf("iterator", "compareTo", "toString", "equals").joinToString("\n") { name -> "$name: " + NoEntryPoint.why(listOf(CallGraphBuilder(project).callersUp(method(file, "Lines.$name"))), GraphLimits().callerDepth).removeSuffix(" (Lines.$name)") },
        )
    }

    /** Java 25 (JEP 512): a file with methods and no class. */
    fun testAFileWithoutAClass() = IdeaTestUtil.withLevel(module, LanguageLevel.JDK_25) {
        val file = myFixture.addFileToProject("Tool.java", "void main() { greet(\"a\"); }\nvoid greet(String name) { count(); }\nint count() { return 1; }\n") as PsiJavaFile
        assertEquals(listOf("main Tool: Tool.main → Tool.greet → Tool.count"), CallGraphBuilder(project).callersUp(file.classes.single().findMethodsByName("count", false).single()).entryPaths.map { path -> "${path.entryPoint.label}: " + path.methods.joinToString(" → ") { it.display } })
    }

    /**
     * What an enum constant's own method, an anonymous class or a lambda in a static field does runs when somebody calls it, and not
     * when Java loads the class (JLS 12.4.2): only making it does.
     */
    fun testCodeThatAStaticFieldKeepsForLater() {
        val all = files(
            """
            @RestController class Web {
                @GetMapping("/any") void any(Op op) { op.run(); }
                @GetMapping("/add") void add() { Op.ADD.run(); }
                @GetMapping("/handled") void handled() { Handlers.MAIN.handle(); }
                @GetMapping("/worked") void worked() { Handlers.WORK.run(); }
            }
            """,
            """enum Op { ADD(1), SUB(2) { void run() { Log.sub(); } }; Op(int n) { Log.made(); } void run() { Log.add(); } }""",
            """interface Handler { void handle(); }""",
            """
            class Handlers {
                static final Handler MAIN = new Handler() { public void handle() { Log.handled(); } };
                static final Runnable WORK = () -> Log.worked();
                static final Supplier<Object> REF = Log::referred;
                static final Runnable RUN = new Runnable() { public void run() { Log.ran(); } };
                static final Object NOW = Log.loaded();
                static final Object BOTH = List.of(Log.both(), (Runnable) () -> Log.both());
                static { Log.loaded(); }
                final Runnable each = () -> Log.each();
            }
            """,
            """
            class Log {
                static void sub() { } static void made() { } static void add() { } static void handled() { } static void worked() { }
                static Object referred() { return null; } static void ran() { } static Object loaded() { return null; } static void each() { } static Object both() { return null; }
            }
            """,
        )
        fun found(name: String): String {
            val walk = CallGraphBuilder(project).callersUp(method(all.last(), "Log.$name"))
            val ways = walk.entryPaths.map { path -> "${path.entryPoint.label}: " + path.methods.dropLast(1).joinToString(" → ") { it.display } }.sorted()
            val there = WayFinder(project).find(method(all.last(), "Log.$name"))
            return "$name | " + ways.joinToString(", ").ifEmpty { NoEntryPoint.why(listOf(walk), callerDepth = 8) } + if (ways.isEmpty()) " | ${there.why}" else ""
        }
        val kept = "may be called through a function in static code of Handlers, whose calls aren't followed"
        assertEquals(
            """
            sub | GET /any: Web.any → Op.SUB.run
            add | GET /add: Web.add → Op.run, GET /any: Web.any → Op.run
            made | runs when Op is first used | runs when Op is first used
            handled | GET /handled: Web.handled → anonymous Handler.handle
            worked | $kept | $kept
            referred | $kept | $kept
            ran | may be called through Runnable.run, whose calls aren't followed (anonymous Runnable.run) | may be called through Runnable.run, whose calls aren't followed (anonymous Runnable.run)
            loaded | runs when Handlers is first used | runs when Handlers is first used
            both | runs when Handlers is first used | runs when Handlers is first used
            each | may be created by a framework (nothing in the code creates Handlers) | may be created by a framework (nothing in the code creates Handlers)
            """.trimIndent(),
            listOf("sub", "add", "made", "handled", "worked", "referred", "ran", "loaded", "both", "each").joinToString("\n", transform = ::found),
        )
    }

    /** A call that says itself which class its object has, by `new` or an enum's constant, runs that one's version and no child's. */
    fun testCallsOnAnObjectWhoseClassIsWrittenThere() {
        assertSteps(
            """
            Web.made() → Job.start()
            Web.parent() → Job.start()
            Web.child() → Mail.start()
            Web.bracketed() → Job.start()
            Web.referred() → Job.start()
            Web.referred() → Op.run()
            Web.referred() → Web.use(Runnable)
            Web.add() → Op.run()
            Web.sub() → Op$.run()
            Web.any(Op) → Op.run() · one of these runs: Op, Op.SUB
            Web.any(Op) → Op$.run() · one of these runs: Op, Op.SUB
            """,
            *files(
                """
                class Web {
                    void made() { new Job().start(); }
                    void parent() { new Sms().start(); }
                    void child() { new Mail().start(); }
                    void bracketed() { (new Job()).start(); }
                    void referred() { use(new Job()::start); use(Op.ADD::run); }
                    void use(Runnable r) { }
                    void add() { Op.ADD.run(); }
                    void sub() { Op.SUB.run(); }
                    void any(Op op) { op.run(); }
                }
                """,
                "class Job { void start() { } }", "class Mail extends Job { void start() { } }", "class Sms extends Job { }",
                "enum Op { ADD, SUB { void run() { } }; void run() { } }",
            ),
        )
    }

    /** The same for a whole way: the parent's code calls the `step()` that stands in the braces behind `new Job()`. */
    fun testAWayFromAnObjectWithCodeOfItsOwn() {
        val all = files(
            "public class Job { public void go() { step(); } void step() { } }",
            """
            @RestController
            public class Web {
                @GetMapping("/own") void own() { new Job() { void step() { } }.go(); }
                @GetMapping("/plain") void plain() { new Job().go(); }
            }
            """,
        )
        assertEquals(listOf("GET /plain: Web.plain → Job.go → Job.step"), up(all[0], "Job.step"))
    }

    /** `Repo<? super Order>` can be a repository of orders or of anything an order is, never one of users; and so on for the other bounds. */
    fun testTypesInAngleBracketsWithABound() {
        assertSteps(
            """
            Web.orders(Repo) → Items.save(Item) · one of these runs: Items, Orders
            Web.orders(Repo) → Orders.save(Order) · one of these runs: Items, Orders
            Web.users(Repo) → Users.save(User)
            Web.items(Repo) → Items.save(Item) · one of these runs: Items, Orders
            Web.items(Repo) → Orders.save(Order) · one of these runs: Items, Orders
            Web.list(List) → Users.save(User) · for each r in all
            Web.named(Repo) → Kept.save(T) · one of these runs: Kept, Users
            Web.named(Repo) → Users.save(User) · one of these runs: Kept, Users
            Web.own(Repo) → Kept.save(T)
            Web.any(Repo) → Items.save(Item) · one of these runs: Items, Kept, Orders, Users
            Web.any(Repo) → Kept.save(T) · one of these runs: Items, Kept, Orders, Users
            Web.any(Repo) → Orders.save(Order) · one of these runs: Items, Kept, Orders, Users
            Web.any(Repo) → Users.save(User) · one of these runs: Items, Kept, Orders, Users
            """,
            *files(
                """
                class Web {
                    void orders(Repo<? super Order> r) { r.save(null); }
                    void users(Repo<? extends User> r) { r.save(null); }
                    <T extends Item> void items(Repo<T> r) { r.save(null); }
                    void list(List<? extends Repo<? extends User>> all) { for (var r : all) r.save(null); }
                    void named(Repo<? extends Named> r) { r.save(null); }
                    void own(Repo<Thing> r) { r.save(null); }
                    void any(Repo<?> r) { r.save(null); }
                }
                """,
                "interface Repo<T> { void save(T t); }", "class Items implements Repo<Item> { public void save(Item i) { } }",
                "class Orders implements Repo<Order> { public void save(Order o) { } }", "class Users implements Repo<User> { public void save(User u) { } }",
                "class Kept<T extends Thing> implements Repo<T> { public void save(T t) { } }",
                "interface Named { }", "class Thing { }", "class Item { }", "class Order extends Item { }", "class User implements Named { }",
            ),
        )
    }

    /** An array is a `Serializable` and a `Cloneable` too; `J extends T` says nothing when `T` has no bound; and an `Enum<F> & Column` is an enum. */
    fun testArraysAndTypesThatDependOnEachOtherInAngleBrackets() {
        assertSteps(
            """
            Web.kept(Repo) → Bytes.save(byte[]) · one of these runs: Bytes, Longs
            Web.kept(Repo) → Longs.save(Long) · one of these runs: Bytes, Longs
            Web.copies(Repo) → Bytes.save(byte[])
            Web.numbers(Repo) → Longs.save(Long)
            Web.any(Repo) → Bytes.save(byte[]) · one of these runs: Bytes, Items, Longs
            Web.any(Repo) → Items.save(Item) · one of these runs: Bytes, Items, Longs
            Web.any(Repo) → Longs.save(Long) · one of these runs: Bytes, Items, Longs
            Web.sort(F) → Fixed.title()
            """,
            *files(
                """
                class Web {
                    void kept(Repo<? extends java.io.Serializable> r) { r.save(null); }
                    <T extends Cloneable> void copies(Repo<T> r) { r.save(null); }
                    void numbers(Repo<? extends Number> r) { r.save(null); }
                    <T, J extends T> void any(Repo<J> r) { r.save(null); }
                    <F extends Enum<F> & Column> void sort(F f) { f.title(); f.name(); }
                }
                """,
                "interface Repo<T> { void save(T t); }", "class Bytes implements Repo<byte[]> { public void save(byte[] b) { } }",
                "class Items implements Repo<Item> { public void save(Item i) { } }", "class Longs implements Repo<Long> { public void save(Long l) { } }", "class Item { }",
                "interface Column { String title(); String name(); }", "enum Fixed implements Column { ID; public String title() { return null; } }",
                "class Free implements Column { public String title() { return null; } public String name() { return null; } }",
            ),
        )
    }

    /**
     * dependency-track #6516: `new ComponentIdentity(Component)` for two classes named Component in two packages, `<T extends A> f(T)` beside
     * `<T extends B> f(T)`, and `put(byte b[])` beside `put(byte b)`. Each of the two has callers of its own.
     */
    fun testTwoMethodsWhoseTypesOnlyDifferByPackage() {
        code("package stock;\npublic class Order { }", "stock/Order.java")
        val files = files(
            """
            class Web {
                void mine(Mapper m, Order o) { m.of(o); }
                void theirs(Mapper m, stock.Order o) { m.of(o); }
                Object newOfMine(Order o) { return new Mapper(o); }
                Object newOfTheirs(stock.Order o) { return new Mapper(o); }
                void number(Mapper m) { m.check(1); }
                void text(Mapper m) { m.check("a"); }
                void array(Mapper m, byte[] all) { m.put(all); }
                void one(Mapper m, byte b) { m.put(b); }
            }
            """,
            """
            class Mapper {
                Mapper(Order o) { a(); }
                Mapper(stock.Order o) { b(); }
                void of(Order o) { a(); }
                void of(stock.Order o) { b(); }
                <T extends Number> void check(T t) { a(); }
                <T extends CharSequence> void check(T t) { b(); }
                void put(byte b[]) { a(); }
                void put(byte b) { b(); }
                void a() { }
                void b() { }
            }
            """,
            "class Order { }",
        )
        assertSteps(
            """
            Web.mine(Mapper,Order) → Mapper.of(Order)
            Web.theirs(Mapper,Order) → Mapper.of(stock.Order)
            Web.newOfMine(Order) → Mapper.Mapper(Order)
            Web.newOfTheirs(Order) → Mapper.Mapper(stock.Order)
            Web.number(Mapper) → Mapper.check(T extends Number)
            Web.text(Mapper) → Mapper.check(T extends CharSequence)
            Web.array(Mapper,byte[]) → Mapper.put(byte[])
            Web.one(Mapper,byte) → Mapper.put(byte)
            Mapper.Mapper(Order) → Mapper.a()
            Mapper.Mapper(stock.Order) → Mapper.b()
            Mapper.of(Order) → Mapper.a()
            Mapper.of(stock.Order) → Mapper.b()
            Mapper.check(T extends Number) → Mapper.a()
            Mapper.check(T extends CharSequence) → Mapper.b()
            Mapper.put(byte[]) → Mapper.a()
            Mapper.put(byte) → Mapper.b()
            """,
            *files,
        )
        // One graph keeps what it has found, so the second question must not get the answer to the first
        val graph = CallGraphBuilder(project)
        val asked = methods(files[1]).filter { it.name == "of" }.map { of -> graph.callers(CallGraphBuilder.MethodCode(of)).map { it.code.node.display } }
        assertEquals(listOf(listOf("Web.mine"), listOf("Web.theirs")), asked)
    }

    /**
     * gravitee #25185: classes a build generates (`gen.Order`) are missing in a project nobody has built. Then IntelliJ can't tell which of two
     * methods `map(order)` means. Going down that is no step; going up it stood under both. Now it is said why there is no way.
     */
    fun testACallThatCanMeanTwoMethods() {
        val files = files(
            """
            class Web {
                void unclear(Mapper m, gen.Source s) { m.map(s.order()); }
                void typed(Mapper m, Object o) { if (o instanceof gen.Order order) m.map(order); }
                void clear(Mapper m, Item i) { m.map(i, 1); m.only(i.missing()); }
                void missing(Mapper m, Item i) { m.turn(i.missing()); }
                void several(Mapper m, Item i) { m.pack(i.missing(), i.missing()); }
                Object field = new Mapper().turn(new Item().missing());
            }
            """,
            """
            class Mapper {
                Object map(gen.Order o) { return null; }
                Object map(api.Order o) { return null; }
                Object map(Item i, int n) { return null; }
                Object only(gen.Order o) { return null; }
                Object turn(Item i) { return null; }
                Object turn(Other o) { return null; }
                Object turn(Other o, int n) { return null; }
                Object turn(Item... all) { return null; }
                Object pack(Item... all) { return null; }
                Object pack(Other... all) { return null; }
            }
            """,
            "class Item { }",
            "class Other { Object map(Item i) { return null; } }",
        )
        assertSteps("Web.clear(Mapper,Item) → Mapper.map(Item,int)\nWeb.clear(Mapper,Item) → Mapper.only(Order)", *files)
        val graph = CallGraphBuilder(project)
        fun said(map: PsiMethod) = "${map.name}${map.parameterList.text}: ${graph.callers(CallGraphBuilder.MethodCode(map)).map { it.code.node.display }}, ${NoEntryPoint.why(listOf(graph.callersUp(map)), 8)}"
        val found = methods(files[1]).map(::said)
        fun unclear(name: String) = "[], may be called from Web.typed and Web.unclear: IntelliJ can't tell which map is meant ($name)"
        fun missing(name: String) = "[], may be called from Web and Web.missing: IntelliJ can't tell which turn is meant ($name)"
        fun several(name: String) = "[], may be called from Web.several: IntelliJ can't tell which pack is meant ($name)"
        val nothing = "[], may be called dynamically (nothing in the code calls Mapper.turn(Other, int))"
        val clear = "[Web.clear], may be called dynamically (nothing in the code calls Web.clear)"
        assertEquals(listOf("map(gen.Order o): ${unclear("Mapper.map(gen.Order)")}", "map(api.Order o): ${unclear("Mapper.map(api.Order)")}", "map(Item i, int n): $clear", "only(gen.Order o): $clear", "turn(Item i): ${missing("Mapper.turn(Item)")}", "turn(Other o): ${missing("Mapper.turn(Other)")}",
            "turn(Other o, int n): $nothing", "turn(Item... all): ${missing("Mapper.turn(Item[])")}", "pack(Item... all): ${several("Mapper.pack(Item[])")}", "pack(Other... all): ${several("Mapper.pack(Other[])")}"), found)
        assertEquals("a map of another class isn't meant", "map(Item i): [], may be called dynamically (nothing in the code calls Other.map)", said(methods(files[3]).single()))
    }

    /** The same for one of several constructors: `new Range(…)`, `Range::new`, `this(…)` and a child's `super(…)`. */
    fun testACreationThatCanMeanTwoConstructors() {
        val files = files(
            """
            class Web {
                Object make(gen.Source s) { return new Range(s.order()); }
                Object body(gen.Source s) { return new Range(s.order()) { }; }
                java.util.function.Function<gen.Source, Object> later() { return Range::new; }
                Object[] none() { return new Range[2]; }
                Object clear(gen.Source s) { return new Single(s.order()); }
            }
            """,
            """
            class Range {
                Range(gen.Order o) { }
                Range(Item i) { }
                Range(gen.Source s, int n) { this(s.order()); }
            }
            """,
            "class Small extends Range { Small(gen.Source s) { super(s.order()); } }",
            "class Single { Single(gen.Order o) { } }",
            "class Item { }",
        )
        val graph = CallGraphBuilder(project)
        val found = listOf(files[1], files[3]).flatMap { file -> file.classes.flatMap { it.constructors.asList() } }
            .map { made -> "${made.name}${made.parameterList.text}: ${graph.callers(CallGraphBuilder.MethodCode(made)).map { it.code.node.display }}, ${NoEntryPoint.why(listOf(graph.callersUp(made)), 8)}" }
        assertEquals(
            listOf(
                "Range(gen.Order o): [], may be called from Web.body and 4 others: IntelliJ can't tell which new Range is meant (new Range(Order))",
                "Range(Item i): [], may be called from Web.body and 4 others: IntelliJ can't tell which new Range is meant (new Range(Item))",
                "Range(gen.Source s, int n): [], may be called from Web.later: IntelliJ can't tell which new Range is meant (new Range(Source, int))",
                "Single(gen.Order o): [Web.clear], may be called dynamically (nothing in the code calls Web.clear)",
            ),
            found,
        )
    }

    /** `new Row[3]` makes room for rows, and no Row (JLS 15.10.2). The same with a class whose constructor nobody wrote, and for `Row[]::new`. */
    fun testAnArrayCreatesNoneOfItsObjects() {
        val files = files(
            """
            @RestController class Web {
                @GetMapping("/row") Object row() { return new Row[Work.size()]; }
                @GetMapping("/rows") Object rows() { return new Row[] { new Row() }; }
                @GetMapping("/cell") Object cell() { return new Cell[2][3]; }
                @GetMapping("/cells") Object cells() { return new Cell[] { new Cell() }; }
                @GetMapping("/later") java.util.function.IntFunction<Object> later() { return Row[]::new; }
                @GetMapping("/later2") java.util.function.IntFunction<Object> later2() { return Cell[]::new; }
            }
            """,
            "class Row { Row() { Work.row(); } Row(int n) { } }",
            "class Cell { Object made = Work.cell(); }",
            "class Work { static int size() { return 1; } static void row() { } static Object cell() { return null; } }",
        )
        assertEquals(listOf("GET /rows: Web.rows → new Row → Work.row"), up(files[3], "Work.row"))
        assertEquals(listOf("GET /cells: Web.cells → new Cell → Cell.made → Work.cell"), up(files[3], "Work.cell"))
        val scope = GlobalSearchScope.projectScope(project)
        assertEquals(1, CallTargets.callsOf(files[1].classes.single().constructors.first(), scope, viaImplementations = true).size)
        fun down(name: String) = CallSequenceBuilder(project, 1, javaWrittenConstructors = true).build(method(files[0], name)).events.map { (it as SeqCall).method.display }
        assertEquals(
            mapOf("row" to listOf("Work.size"), "rows" to listOf("new Row"), "cell" to emptyList(), "cells" to listOf("new Cell"), "later" to emptyList(), "later2" to emptyList()),
            listOf("row", "rows", "cell", "cells", "later", "later2").associateWith { down("Web.$it") },
        )
    }

    /** The same in an earlier commit: that one had the array, today's code makes a row. An enum's constant runs its constructor and doesn't name it. */
    fun testAnEarlierCommitWithOnlyAnArray() {
        val then = "package shop;\nclass Web {\n Object a() { return new Row[1]; }\n Object b() { return new Row(1); }\n Object c() { return Row[]::new; }\n Object d() { return shop.Row::new; }\n}\n"
        val op = "package shop;\nenum Op {\n ADD(1);\n Op(int n) { }\n}\n"
        val web = code(then.replace("return ", "return (Object) ").replace("Row[1]", "Row(1)").replace("Row[]", "Row"), "shop/Web.java")
        val row = code("package shop;\nclass Row { Row(int n) { } }\n", "shop/Row.java")
        val enum = code(op.replace("ADD(1)", "ADD(2)"), "shop/Op.java")
        val paths = listOf("shop/Web.java", "shop/Op.java").associateWith { it }
        val old = CodeAtCommit(project, java.nio.file.Path.of("/src"), paths, mapOf("shop/Web.java" to then, "shop/Op.java" to op))
        assertEquals(listOf(false, true, false, true), listOf("Web.a", "Web.b", "Web.c", "Web.d").map { old.called(method(web, it), method(row, "Row.Row")) })
        assertTrue("an enum's constant", old.called(enum.classes.single().fields.single(), method(enum, "Op.Op")))
        assertEquals(listOf(0, 1, 0, 1), listOf("Web.a", "Web.b", "Web.c", "Web.d").map { old.callsThen(method(web, it), method(row, "Row.Row"), "Row")!!.size })
    }

    /** A reason says which of several constructors or methods it means, and "nothing creates it" only where no other constructor is used. */
    fun testAReasonIsAboutOneOfSeveral() {
        val files = files(
            "class Web { Object make() { return new Range(); } void run() { } void run(String s) { run(); } void one(int n) { } }",
            "class Range { Range() { } Range(int n) { } private Range(String s) { } }",
            "class Bean { Bean(int a) { this(a, 1); } Bean(int a, int b) { } }",
            "class Base { Base() { } Base(int n) { } }",
            "class Child extends Base { }",
            "class Util { private Util() { } private Util(int n) { } }",
            "class Mixed { private Mixed() { } Mixed(int n) { } }",
            "class Kept { Kept() { } Kept(int n) { } }",
            "class Later { java.util.function.Supplier<Object> kept() { return Kept::new; } }",
            "class Rows { Rows() { } Rows(int n) { } static Object none(Object a) { return new Rows[3]; } }",
            "enum Op { ADD; Op() { } Op(int n) { } }",
        )
        val graph = CallGraphBuilder(project)
        fun why(type: String) = files.flatMap { it.classes.asList() }.single { it.name == type }.let { cls ->
            PsiTreeUtil.getChildrenOfTypeAsList(cls, PsiMethod::class.java).associate { it.parameterList.text to NoEntryPoint.why(listOf(graph.callersUp(it)), 8) }
        }
        fun not(name: String) = "may be called dynamically (nothing in the code calls $name)"
        fun never(name: String) = "may be created by a framework (nothing in the code creates $name)"
        val kept = "not meant to be created (nothing in the code calls the private constructor of Util)"
        assertEquals(mapOf("()" to not("Web.make"), "(int n)" to not("new Range(int)"), "(String s)" to not("new Range(String)")), why("Range"))
        assertEquals(mapOf("()" to not("Web.run(String)"), "(String s)" to not("Web.run(String)"), "(int n)" to not("Web.one")), why("Web"))
        assertEquals(mapOf("(int a)" to never("Bean"), "(int a, int b)" to never("Bean")), why("Bean"))
        assertEquals(mapOf("()" to never("Child"), "(int n)" to not("new Base(int)")), why("Base"))
        assertEquals(mapOf("()" to kept, "(int n)" to kept), why("Util"))
        assertEquals(mapOf("()" to never("Mixed"), "(int n)" to never("Mixed")), why("Mixed"))
        assertEquals(mapOf("()" to not("Later.kept"), "(int n)" to not("new Kept(int)")), why("Kept"))
        assertEquals(mapOf("()" to "runs when Op is first used", "(int n)" to not("new Op(int)")), why("Op"))
        assertEquals(mapOf("()" to never("Rows"), "(int n)" to never("Rows"), "(Object a)" to not("Rows.none")), why("Rows"))
    }

    /** Two classes inside two methods may have one name; each way up goes through its own. */
    fun testTwoClassesOfOneNameInsideTwoMethods() {
        val file = code(
            """
            @RestController class Web {
                @GetMapping("/a") Object a() { class Part extends Base { } return new Part(); }
                @GetMapping("/b") Object b() { class Part extends Base { } return new Part(); }
            }
            class Base { Object made = Work.run(); }
            class Work { static Object run() { return null; } }
            """,
        )
        assertEquals(listOf("GET /a: Web.a → new Part → new Base → Base.made → Work.run", "GET /b: Web.b → new Part → new Base → Base.made → Work.run"), up(file, "Work.run"))
    }

    /** "Flow from here" draws what is written in a constructor, not what the class's fields run; the README says so, and the way up has it. */
    fun testFlowFromHereLeavesOutWhatFieldsRun() {
        val file = code(
            """
            @RestController class Web { @GetMapping("/a") void a() { new Job(); } @GetMapping("/b") void b() { new Plain(); } }
            class Job { Object rules = Work.one(); Job() { Work.two(); } }
            class Plain { Object rules = Work.one(); }
            class Work { static Object one() { return null; } static void two() { } }
            """,
        )
        fun calls(events: List<SeqEvent>): List<String> = events.filterIsInstance<SeqCall>().flatMap { listOf(it.method.display) + calls(it.inner) }
        assertEquals(listOf("new Job", "Work.two"), calls(CallSequenceBuilder(project, 6).build(method(file, "Web.a")).events))
        assertEquals(emptyList<String>(), calls(CallSequenceBuilder(project, 6).build(method(file, "Web.b")).events))
        assertEquals(listOf("GET /a: Web.a → new Job → Job.rules → Work.one", "GET /b: Web.b → new Plain → Plain.rules → Work.one"), up(file, "Work.one"))
    }

    /** What an earlier commit had of two methods called alike: only the second, so the first's call wasn't made then. */
    fun testAnEarlierCommitWithOnlyOneOfTwoMethodsCalledAlike() {
        val then = "package shop;\nclass Mapper {\n void of(stock.Order o) { a(); }\n void a() { }\n}\n"
        val file = code(then.replace(" void of(", " void of(Order o) { a(); }\n void of("), "shop/Mapper.java")
        val old = CodeAtCommit(project, java.nio.file.Path.of("/src"), mapOf("shop/Mapper.java" to "shop/Mapper.java"), mapOf("shop/Mapper.java" to then))
        val (mine, theirs, a) = methods(file)
        assertEquals("wasn't there" to "was there", (if (old.called(mine, a)) "was there" else "wasn't there") to (if (old.called(theirs, a)) "was there" else "wasn't there"))
    }

    /** Calls where statements rarely have them: a loop's parts, `assert`, `yield`, a label, an array, a `throw`, a `synchronized`. */
    fun testCallsInUnusualPlaces() {
        val file = code(
            """
            class Work { static int n(int i) { return i; } static RuntimeException bad() { return null; } static boolean ok() { return true; } }
            class Web {
                void loop() { for (int i = Work.n(0); i < Work.n(3); i += Work.n(1)) { } }
                void asserted() { assert Work.ok() : Work.bad(); }
                int yielded(String s) { return switch (s) { case "a": yield Work.n(1); default: { yield 0; } }; }
                int[] array() { return new int[] { Work.n(1), Work.n(2) }; }
                void thrown() { throw Work.bad(); }
                void locked() { synchronized (Work.bad()) { Work.ok(); } }
                void labelled() { out: while (true) { if (Work.ok()) break out; } }
                int nested() { return new int[][] { { Work.n(1) } }[Work.n(0)][0]; }
                Supplier<Supplier<Integer>> twice() { return () -> () -> Work.n(4); }
            }
            """,
        )
        val steps = methods(file).filter { it.containingClass?.name == "Web" }.associate { method -> method.name to CallGraphBuilder(project, GraphLimits(calleeDepth = 1)).calleesDown(method).map { it.method.display } }
        assertEquals(
            mapOf(
                "loop" to listOf("Work.n"), "asserted" to listOf("Work.ok", "Work.bad"), "yielded" to listOf("Work.n"), "array" to listOf("Work.n"), "thrown" to listOf("Work.bad"),
                "locked" to listOf("Work.bad", "Work.ok"), "labelled" to listOf("Work.ok"), "nested" to listOf("Work.n"), "twice" to listOf("Work.n"),
            ),
            steps,
        )
    }

    /** `linkTo(methodOn(Rollouts.class).approve(id))`: Spring notes which method was named and writes its address. It runs nothing. */
    fun testACallThatOnlyWritesAnAddressRunsNothing() {
        val files = arrayOf(
            code("package shop; public interface RolloutApi { Object approve(long id); ItemApi items(); }", "shop/RolloutApi.java"),
            code("package shop; public interface ItemApi { Object find(long id); }", "shop/ItemApi.java"),
            code("package shop; public class Rollouts implements RolloutApi { public Object approve(long id) { return Work.audit(); } public ItemApi items() { return new Items(); } }", "shop/Rollouts.java"),
            code("package shop; public class Items implements ItemApi { public Object find(long id) { return Work.audit(); } }", "shop/Items.java"),
            code("package shop; public class OldRollouts extends Rollouts { public Object approve(long id) { return Work.audit(); } public ItemApi items() { return null; } }", "shop/OldRollouts.java"),
            code("package shop; public class Work { static long id() { return Long.parseLong(\"1\"); } static Object audit() { return new Object(); } static <T> T on(Class<T> type) { return null; } }", "shop/Work.java"),
            code(
                """
                package shop;
                import static org.springframework.hateoas.server.mvc.WebMvcLinkBuilder.*;
                import org.springframework.web.servlet.mvc.method.annotation.MvcUriComponentsBuilder;
                class Web {
                    Object link() { return linkTo(methodOn(Rollouts.class).approve(Work.id())).withSelfRel(); }
                    Object ofAnInterface() { return linkTo((methodOn(RolloutApi.class)).approve(1)).withSelfRel(); }
                    Object further() { return linkTo(methodOn(RolloutApi.class).items().find(1)).withSelfRel(); }
                    Object listed() { return linkTo(methodOn(Rollouts.class).items()).withSelfRel(); }
                    Object inline() { return MvcUriComponentsBuilder.fromMethodCall(MvcUriComponentsBuilder.on(RolloutApi.class).approve(1)); }
                    Object kept() { RolloutApi api = MvcUriComponentsBuilder.controller(RolloutApi.class); api.approve(1); return MvcUriComponentsBuilder.fromMethodCall(api); }
                    Object maybeReal(RolloutApi real) { RolloutApi api = methodOn(RolloutApi.class); if (real != null) api = real; return api.approve(1); }
                    Object ownMethod() { return Work.on(RolloutApi.class).approve(1); }
                    Object real(OldRollouts api) { return linkTo(api.approve(1)); }
                }
                """, "shop/Web.java",
            ),
        )
        assertSteps(
            """
            Rollouts.approve(long) → Work.audit()
            Items.find(long) → Work.audit()
            OldRollouts.approve(long) → Work.audit()
            Web.link() → Work.id()
            Web.maybeReal(RolloutApi) → Rollouts.approve(long) · one of these runs: OldRollouts, Rollouts
            Web.maybeReal(RolloutApi) → OldRollouts.approve(long) · one of these runs: OldRollouts, Rollouts
            Web.ownMethod() → Work.on(Class)
            Web.ownMethod() → Rollouts.approve(long) · one of these runs: OldRollouts, Rollouts
            Web.ownMethod() → OldRollouts.approve(long) · one of these runs: OldRollouts, Rollouts
            Web.real(OldRollouts) → OldRollouts.approve(long)
            """,
            *files,
        )
        assertEquals(listOf("link", "maybeReal", "ownMethod", "real"), methods(files.last()).filter(CallTargets::callsMore).map { it.name })
        // `items()` is only named for a link: no call of it runs OldRollouts.items instead
        assertNull(CallTargets.replacing(method(files[2], "Rollouts.items"), GlobalSearchScope.projectScope(project)))
    }

    /** MyBatis-Plus reads a column's name from `eq(User::getName, name)` and never calls it. `SimpleQuery.list` does call what it gets. */
    fun testAMethodReferenceThatOnlyNamesAColumnRunsNothing() {
        val files = arrayOf(
            code("package shop; public class User { String name; public String getName() { return Names.clean(name); } }", "shop/User.java"),
            code("package shop; public class Names { static String clean(String name) { return name.trim(); } }", "shop/Names.java"),
            code(
                """
                package shop;
                import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
                import com.baomidou.mybatisplus.extension.toolkit.SimpleQuery;
                class Web {
                    Object find(String name) { return new LambdaQueryWrapper<User>().eq(User::getName, name); }
                    Object names(LambdaQueryWrapper<User> all) { return SimpleQuery.list(all, User::getName); }
                    Object mapped(java.util.List<User> users) { return users.stream().map(User::getName).toList(); }
                }
                """, "shop/Web.java",
            ),
        )
        assertSteps(
            """
            User.getName() → Names.clean(String)
            Web.names(LambdaQueryWrapper) → User.getName()
            Web.mapped(List) → User.getName()
            """,
            *files,
        )
    }

    /** "Flow from here" draws what `assert` runs in a frame that says when: Java leaves it out unless started with -ea. */
    fun testFlowFromHereSaysWhenAnAssertRuns() {
        val file = code("class Work { static boolean ok() { return Boolean.getBoolean(\"a\"); } static String bad() { return String.valueOf(1); } }\nclass Web { void run() { assert Work.ok() : Work.bad(); } }")
        fun lines(events: List<SeqEvent>): List<String> = events.flatMap { event ->
            when (event) {
                is SeqCall -> if (event.method.outsideProject) emptyList() else listOf(event.method.display)
                is SeqBlock -> event.branches.flatMap { listOf(it.label) + lines(it.events) }
                is SeqSend -> emptyList()
            }
        }
        assertEquals(listOf("only when assertions are on", "Work.ok", "only when assertions are on and not (Work.ok())", "Work.bad"), lines(CallSequenceBuilder(project, 1).build(method(file, "Web.run")).events))
    }
}
