package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiEnumConstantInitializer
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMethod
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/**
 * Phase 7k: kinds of calls that large projects are full of. For each, a small case and what Java's rules say about it, written before
 * the plugin was asked: every step between the case's methods, and no other one. The walk down, the walk up and "Flow from here"
 * are asked the same question and have to give the same steps.
 */
class KindsOfCallsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun code(text: String, path: String = "shop/Case.java"): PsiJavaFile {
        val head = if (text.trimStart().startsWith("package")) "" else "package shop;\nimport java.util.*;\nimport java.util.function.*;\nimport java.util.concurrent.*;\nimport org.springframework.web.bind.annotation.*;\n"
        return myFixture.addFileToProject(path, head + text.trimIndent()) as PsiJavaFile
    }

    /** `shop.Web#run(int)` as `Web.run(int)`. */
    private fun name(node: MethodNode) = node.key.removePrefix("shop.").replace('#', '.')

    private fun methods(vararg files: PsiJavaFile) = files.flatMap { PsiTreeUtil.findChildrenOfType(it, PsiMethod::class.java) }

    /** Every step between methods, as the three walks see it: "caller → called · when". */
    private fun assertSteps(expected: String, vararg files: PsiJavaFile) {
        val wanted = expected.trimIndent().lines().filter(String::isNotBlank).sorted().joinToString("\n")
        val methods = methods(*files)
        fun line(from: MethodNode, to: MethodNode, under: List<Condition>) = "${name(from)} → ${name(to)}" + if (under.isEmpty()) "" else " · " + under.joinToString(" › ") { it.full }

        val down = methods.flatMap { method ->
            val graph = CallGraphBuilder(project, GraphLimits(calleeDepth = 1))
            val from = CallTargets.node(method)
            graph.calleesDown(method).filterNot { it.method.outsideProject }.flatMap { to -> graph.conditions.getValue(from.key to to.method.key).map { line(from, to.method, it) } }
        }
        assertEquals("down", wanted, down.sorted().joinToString("\n"))

        val here = methods.flatMap { method ->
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
        assertEquals("Flow from here", wanted, here.sorted().joinToString("\n"))

        // A call of an interface's method is a call of the versions it can run
        val up = methods.filterNot { CallTargets.isAbstract(it) && CallTargets.implementationsOf(it).isNotEmpty() }.flatMap { method ->
            val graph = CallGraphBuilder(project)
            val code = CallGraphBuilder.MethodCode(method)
            graph.callers(code).filter { it.code is CallGraphBuilder.MethodCode }.flatMap { caller -> graph.conditions(caller, code).map { line(caller.code.node, code.node, it) } }
        }
        assertEquals("up", wanted, up.sorted().joinToString("\n"))
    }

    private fun method(file: PsiElement, name: String): PsiMethod =
        PsiTreeUtil.findChildrenOfType(file, PsiMethod::class.java).filter { "${className(it.containingClass)}.${it.name}" == name }.let { found -> found.singleOrNull() ?: error("$name: ${found.size}") }

    private fun className(cls: PsiClass?) = if (cls is PsiEnumConstantInitializer) "${cls.enumConstant.containingClass?.name}.${cls.enumConstant.name}" else cls?.name

    /** The ways from entry points to a method, as the Flows tab has them. */
    private fun up(file: PsiElement, name: String): List<String> =
        CallGraphBuilder(project).callersUp(method(file, name)).entryPaths.map { path -> "${path.entryPoint.label}: " + path.methods.joinToString(" → ") { it.display } }.sorted()

    /** The same from "How work gets here". */
    private fun ways(file: PsiElement, name: String): List<String> =
        WayFinder(project).find(method(file, name)).ways.filter { it.entryPoint != null }.map { way -> "${way.entryPoint!!.label}: " + way.methods.joinToString(" → ") { it.display } }.sorted()

    private fun lines(events: List<SeqEvent>, indent: String = ""): List<String> = events.flatMap { event ->
        when (event) {
            is SeqCall -> listOf(indent + event.method.display + if (event.recursive) " (again)" else "") + lines(event.inner, "$indent  ")
            is SeqSend -> listOf("${indent}sends to ${event.send.message.text}")
            is SeqBlock -> event.branches.flatMap { listOf("$indent[${it.label}]") + lines(it.events, "$indent  ") }
        }
    }

    /** What "Flow from here" draws below a method, in run order. */
    private fun assertRuns(expected: String, file: PsiElement, name: String, depth: Int = 6) =
        assertEquals(expected.trimIndent(), lines(CallSequenceBuilder(project, depth).build(method(file, name)).events).joinToString("\n"))

    /** JLS 15.12.2: first without boxing, then with it, then as varargs; of those that fit, the most specific. */
    fun testOverloads() {
        val file = code(
            """
            class Pricer {
                void set(long a) { }
                void set(Integer a) { }
                void set(Object a) { }
                void set(int... a) { }
                void name(String s) { }
                void name(Object o) { }
            }
            class Web {
                Pricer p;
                void widened() { p.set(5); }
                void character(char c) { p.set(c); }
                void boxed(Integer i) { p.set(i); }
                void boxedFirst(float f) { p.set(f); }
                void several() { p.set(1, 2); }
                void none() { p.set(); }
                void nothing() { p.name(null); }
                void any(Object o) { p.name(o); }
                void cast(String s) { p.name((Object) s); }
                void byReference(List<String> all) { all.forEach(p::name); }
            }
            """,
        )
        assertSteps(
            """
            Web.widened() → Pricer.set(long)
            Web.character(char) → Pricer.set(long)
            Web.boxed(Integer) → Pricer.set(Integer)
            Web.boxedFirst(float) → Pricer.set(Object)
            Web.several() → Pricer.set(int[])
            Web.none() → Pricer.set(int[])
            Web.nothing() → Pricer.name(String)
            Web.any(Object) → Pricer.name(Object)
            Web.cast(String) → Pricer.name(Object)
            Web.byReference(List) → Pricer.name(String)
            """,
            file,
        )
    }

    /** Which bean a field gets is Spring's choice at start (profiles, conditions, XML): every version stays possible, and says so. */
    fun testSeveralBeansOfOneInterface() {
        val file = code(
            """
            @interface Primary { }
            @interface Qualifier { String value(); }
            interface Pay { void pay(); }
            @Primary class Card implements Pay { public void pay() { } }
            class Cash implements Pay { public void pay() { } }
            class Shop {
                Pay chosen;
                @Qualifier("cash") Pay named;
                List<Pay> all;
                Card card;
                void byPrimary() { chosen.pay(); }
                void byName() { named.pay(); }
                void each() { for (Pay p : all) p.pay(); }
                void byClass() { card.pay(); }
            }
            """,
        )
        assertSteps(
            """
            Shop.byPrimary() → Card.pay() · one of these runs: Card, Cash
            Shop.byPrimary() → Cash.pay() · one of these runs: Card, Cash
            Shop.byName() → Card.pay() · one of these runs: Card, Cash
            Shop.byName() → Cash.pay() · one of these runs: Card, Cash
            Shop.each() → Card.pay() · for each p in all › one of these runs: Card, Cash
            Shop.each() → Cash.pay() · for each p in all › one of these runs: Card, Cash
            Shop.byClass() → Card.pay()
            """,
            file,
        )
    }

    private val exports = """
        abstract class Export {
            void write() { open(); row(); }
            void open() { }
            abstract void row();
        }
        class CsvExport extends Export { void row() { csv(); } void csv() { } }
        class XmlExport extends Export { void open() { } void row() { } }
        @RestController class Web {
            CsvExport csv; XmlExport xml; Export any;
            @GetMapping("/csv") void csv() { csv.write(); }
            @GetMapping("/xml") void xml() { xml.write(); }
            @GetMapping("/any") void any() { any.write(); }
        }
    """

    /** A template method's steps are those of the object it was called on: `csv.write()` never writes an XML row. */
    fun testATemplateMethodRunsTheStepsOfTheObjectItWasCalledOn() {
        val file = code(exports)
        assertEquals(listOf("GET /any: Web.any → Export.write → CsvExport.row → CsvExport.csv", "GET /csv: Web.csv → Export.write → CsvExport.row → CsvExport.csv"), up(file, "CsvExport.csv"))
        assertEquals(listOf("GET /any: Web.any → Export.write → XmlExport.row", "GET /xml: Web.xml → Export.write → XmlExport.row"), up(file, "XmlExport.row"))
        assertEquals("only a CSV export keeps this one", listOf("GET /any: Web.any → Export.write → Export.open", "GET /csv: Web.csv → Export.write → Export.open"), up(file, "Export.open"))
        assertEquals(up(file, "CsvExport.csv"), ways(file, "CsvExport.csv"))
        assertEquals(up(file, "XmlExport.row"), ways(file, "XmlExport.row"))
        assertRuns("Export.write\n  Export.open\n  CsvExport.row\n    CsvExport.csv", file, "Web.csv")
        assertRuns("Export.write\n  XmlExport.open\n  XmlExport.row", file, "Web.xml")
    }

    /** Bounded types through two levels: an OrderService holds an OrderDao, whatever its parent class calls it. */
    fun testATypeInAngleBracketsIsKnownInTheParentClassToo() {
        val file = code(
            """
            class Order { } class User { }
            interface Dao<T> { void insert(T t); }
            class OrderDao implements Dao<Order> { public void insert(Order o) { } }
            class UserDao implements Dao<User> { public void insert(User u) { } }
            abstract class Base<T, D extends Dao<T>> { D dao; void save(T t) { dao.insert(t); } }
            abstract class Checked<T, D extends Dao<T>> extends Base<T, D> { void saveChecked(T t) { save(t); } }
            class OrderService extends Checked<Order, OrderDao> { }
            class UserService extends Checked<User, UserDao> { }
            @RestController class Web {
                OrderService orders; UserService users;
                @GetMapping("/order") void order(Order o) { orders.saveChecked(o); }
                @GetMapping("/user") void user(User u) { users.saveChecked(u); }
            }
            """,
        )
        assertEquals(listOf("GET /order: Web.order → Checked.saveChecked → Base.save → OrderDao.insert"), up(file, "OrderDao.insert"))
        assertEquals(listOf("GET /user: Web.user → Checked.saveChecked → Base.save → UserDao.insert"), ways(file, "UserDao.insert"))
        assertRuns("Checked.saveChecked\n  Base.save\n    OrderDao.insert", file, "Web.order")
    }

    /**
     * Nothing in the project is an OrderRepo: a library makes it while the application runs, perhaps one that hands over to the project's own
     * wrapper (seen in hawkbit). The code doesn't tell, so both are shown, as "one of these runs". A StoreRepo has a class, so there it is known.
     */
    fun testAClassMadeWhileTheApplicationRunsIsSaidToBeUnsure() {
        val file = code(
            """
            class Order { } class Store { }
            interface Repo<T> { T load(); }
            interface OrderRepo extends Repo<Order> { }
            interface StoreRepo extends Repo<Store> { }
            class StoreFiles implements StoreRepo { public Store load() { return new Store(); } }
            class Guarded<T> implements Repo<T> { public T load() { check(); return null; } void check() { int a = 1; } }
            abstract class Base<T, R extends Repo<T>> { R repo; T get() { return repo.load(); } }
            class OrderService extends Base<Order, OrderRepo> { }
            class StoreService extends Base<Store, StoreRepo> { }
            @RestController class Web {
                OrderService orders; StoreService stores;
                @GetMapping("/order") void order() { orders.get(); }
                @GetMapping("/store") void store() { stores.get(); }
            }
            """,
        )
        assertRuns("Base.get\n  [one of these runs: Repo]\n    Repo.load\n  [Guarded]\n    Guarded.load\n      Guarded.check", file, "Web.order")
        assertRuns("Base.get\n  StoreFiles.load", file, "Web.store")
        assertEquals(listOf("GET /order: Web.order → Base.get → Guarded.load → Guarded.check"), up(file, "Guarded.check"))
        assertEquals(up(file, "Guarded.check"), ways(file, "Guarded.check"))
        val graph = CallGraphBuilder(project).also { it.callersUp(method(file, "Guarded.check")) }
        val said = graph.conditions.filterKeys { it.second == "shop.Guarded#load()" }.values.single().single().map { it.full }
        assertEquals(listOf("one of these runs: Repo, Guarded"), said)
    }

    fun testDefaultAndStaticMethodsOfAnInterface() {
        val file = code(
            """
            interface Shape {
                double area();
                default String text() { return label() + area(); }
                default String label() { return "s" + 1; }
                static Shape unit() { return new Square(1); }
            }
            class Square implements Shape { Square(int a) { } public double area() { return 1 + 1; } public String label() { return "q" + 1; } }
            class Circle implements Shape { public double area() { return 2 + 1; } }
            @RestController class Web {
                Square square; Circle circle;
                @GetMapping("/square") void square() { square.text(); }
                @GetMapping("/circle") void circle() { circle.text(); }
                @GetMapping("/unit") void unit() { Shape.unit(); }
            }
            """,
        )
        assertEquals(listOf("GET /square: Web.square → Shape.text → Square.area"), up(file, "Square.area"))
        assertEquals(listOf("GET /circle: Web.circle → Shape.text → Shape.label"), up(file, "Shape.label"))
        assertEquals(listOf("GET /unit: Web.unit → Shape.unit → new Square"), up(file, "Square.Square"))
        assertRuns("Shape.text\n  Shape.label\n  Circle.area", file, "Web.circle")
    }

    /** `super()` runs first, written or not, and what the parent's constructor calls is the child's version. */
    fun testAChainOfConstructors() {
        val file = code(
            """
            class Parent { Parent() { init(); } void init() { } }
            class Child extends Parent {
                Child() { this(1); }
                Child(int a) { log(); }
                void init() { setup(); }
                void log() { }
                void setup() { }
            }
            class Kid extends Child { void init() { other(); } void other() { } }
            @RestController class Web { @GetMapping("/new") void make() { new Child(); } }
            """,
        )
        assertEquals(listOf("GET /new: Web.make → new Child → new Child → new Parent → Child.init → Child.setup"), up(file, "Child.setup"))
        assertRuns("new Child\n  new Child\n    new Parent\n      Child.init\n        Child.setup\n    Child.log", file, "Web.make")
        assertEquals("a Child is made, no Kid", emptyList<String>(), up(file, "Kid.other"))
    }

    fun testSuperAndThis() {
        val file = code(
            """
            interface Greets { default void hello() { } }
            class A { void go() { step(); } void step() { } }
            class B extends A implements Greets {
                void go() { super.go(); this.extra(); }
                void step() { }
                void extra() { }
                public void hello() { Greets.super.hello(); }
                class Inner { void run() { B.this.extra(); go(); } void other() { B.super.go(); } }
            }
            @RestController class Web { B b; @GetMapping("/b") void b() { b.go(); } }
            """,
        )
        assertEquals(listOf("GET /b: Web.b → B.go → A.go → B.step"), up(file, "B.step"))
        assertEquals("a B has its own step", emptyList<String>(), up(file, "A.step"))
        assertEquals("no way found: all calls of A.go are on objects of other classes", NoEntryPoint.why(listOf(CallGraphBuilder(project).callersUp(method(file, "A.step"))), 8))
        assertRuns("B.go\n  A.go\n    B.step\n  B.extra", file, "Web.b")
        val steps = CallGraphBuilder(project, GraphLimits(calleeDepth = 1))
        assertEquals(listOf("B.extra", "B.go"), steps.calleesDown(method(file, "Inner.run")).map { it.method.display })
        assertEquals(listOf("A.go"), steps.calleesDown(method(file, "Inner.other")).map { it.method.display })
        assertEquals(listOf("Greets.hello"), steps.calleesDown(method(file, "B.hello")).map { it.method.display })
    }

    /** What a class written inside a method does belongs to that method; a nested class is a class of its own. */
    fun testClassesInsideMethodsAndClasses() {
        val file = code(
            """
            @RestController class Web {
                Job job;
                @GetMapping("/local") void local() {
                    class Row { void print() { job.one(); } }
                    new Row().print();
                }
                @GetMapping("/anonymous") void anonymous() { Runnable r = new Runnable() { public void run() { job.two(); } }; r.run(); }
                @GetMapping("/nested") void nested() { new Part().go(); }
                static class Part { Job job; void go() { job.three(); } }
            }
            class Job { void one() { } void two() { } void three() { } }
            """,
        )
        assertEquals(listOf("GET /local: Web.local → Job.one"), up(file, "Job.one"))
        assertEquals(listOf("GET /anonymous: Web.anonymous → Job.two"), up(file, "Job.two"))
        assertEquals(listOf("GET /nested: Web.nested → Part.go → Job.three"), up(file, "Job.three"))
    }

    /** What is handed over runs somewhere else, but it is written here: a step of the method that hands it over. The place that runs it says so. */
    fun testAFunctionHandedOverThroughAParameterOrAField() {
        val file = code(
            """
            interface Step { void go(); }
            class LogStep implements Step { public void go() { } }
            class Runner {
                Step saved;
                void now(Step s) { s.go(); }
                void keep(Step s) { saved = s; }
                void later() { saved.go(); }
            }
            class Job { void work() { } void rest() { } }
            @RestController class Web {
                Runner runner; Job job;
                @GetMapping("/now") void now() { runner.now(() -> job.work()); }
                @GetMapping("/keep") void keep() { runner.keep(job::rest); }
            }
            """,
        )
        assertEquals(listOf("GET /now: Web.now → Job.work"), up(file, "Job.work"))
        assertEquals(listOf("GET /keep: Web.keep → Job.rest"), up(file, "Job.rest"))
        assertRuns("Runner.now\n  [one of these runs: LogStep]\n    LogStep.go\n  [a lambda or method reference]\nJob.work", file, "Web.now")
    }

    fun testACircleOfThreeMethodsWithTwoWaysIn() {
        val file = code(
            """
            class Ring { void a(int n) { if (n > 0) b(n); } void b(int n) { c(n); } void c(int n) { a(n - 1); out(); } void out() { } }
            @RestController class Web { Ring ring; @GetMapping("/a") void a() { ring.a(3); } @GetMapping("/c") void c() { ring.c(3); } }
            """,
        )
        assertSteps(
            """
            Ring.a(int) → Ring.b(int) · if n > 0
            Ring.b(int) → Ring.c(int)
            Ring.c(int) → Ring.a(int)
            Ring.c(int) → Ring.out()
            Web.a() → Ring.a(int)
            Web.c() → Ring.c(int)
            """,
            file,
        )
        assertEquals(listOf("GET /a: Web.a → Ring.a → Ring.b → Ring.c → Ring.out", "GET /c: Web.c → Ring.c → Ring.out"), up(file, "Ring.out"))
        assertRuns("Ring.a\n  [if n > 0]\n    Ring.b\n      Ring.c\n        Ring.a (again)\n        Ring.out", file, "Web.a")
    }

    /** `try (…)` closes what it opened: no call is written, but it runs, after the block. */
    fun testWhatATryBlockClosesByItself() {
        val file = code(
            """
            class Lock implements AutoCloseable { public void close() { free(); } void free() { } }
            class Job { void work() { } void after() { } }
            @RestController class Web { Job job; @GetMapping("/lock") void run() { try (Lock l = new Lock()) { job.work(); } job.after(); } }
            """,
        )
        assertEquals(listOf("GET /lock: Web.run → Lock.close → Lock.free"), up(file, "Lock.free"))
        assertRuns("Job.work\nLock.close\n  Lock.free\nJob.after", file, "Web.run")
        assertEquals("Flows, in the order it runs", listOf("Job.work", "Lock.close", "Job.after"), CallGraphBuilder(project).calleesDown(method(file, "Web.run")).map { it.method.display })
    }

    /** JLS 14.20.3: what was opened last is closed first, and all of it before a `catch` runs. */
    fun testTheOrderInWhichATryBlockCloses() {
        val file = code(
            """
            class In implements AutoCloseable { public void close() { drop(); } void drop() { } }
            class Out implements AutoCloseable { public void close() { flush(); } void flush() { } }
            class Copy {
                void run() { try (In in = new In(); Out out = new Out()) { move(); } catch (RuntimeException e) { failed(); } }
                void move() { } void failed() { }
            }
            """,
        )
        assertRuns("Copy.move\nOut.close\n  Out.flush\nIn.close\n  In.drop\n[on RuntimeException]\n  Copy.failed", file, "Copy.run")
        assertEquals(listOf("Copy.move", "Out.close", "In.close", "Copy.failed"), CallGraphBuilder(project).calleesDown(method(file, "Copy.run")).map { it.method.display })
    }

    /** The same names in two packages: the import decides, for a class and for a static method. */
    fun testTheSameNamesInTwoPackages() {
        val a = code("package shop.a; public class Tools { public static void go() { } public void run() { } }", "shop/a/Tools.java")
        val b = code("package shop.b; public class Tools { public static void go() { } public void run() { } }", "shop/b/Tools.java")
        val one = code("package shop; import static shop.a.Tools.go; class One { shop.b.Tools tools; void one() { go(); tools.run(); } }", "shop/One.java")
        val two = code("package shop; import static shop.b.Tools.*; import shop.a.Tools; class Two { Tools tools; void two() { go(); tools.run(); } }", "shop/Two.java")
        assertSteps(
            """
            One.one() → a.Tools.go()
            One.one() → b.Tools.run()
            Two.two() → b.Tools.go()
            Two.two() → a.Tools.run()
            """,
            a, b, one, two,
        )
    }

    /** Versions whose classes have the same short name are told apart: by the class around them, or by the package. */
    fun testVersionsOfOneShortNameAreToldApart() {
        val file = code(
            """
            interface Id { long id(); }
            interface Orders { class Update implements Id { public long id() { return 1 + 1; } } }
            interface Items { class Update implements Id { public long id() { return 2 + 2; } } }
            class Plain implements Id { public long id() { return 3 + 3; } }
            class Store { long store(Id id) { return id.id(); } }
            """,
        )
        assertRuns("[one of these runs: Plain]\n  Plain.id\n[Items.Update]\n  Update.id\n[Orders.Update]\n  Update.id", file, "Store.store")
        for (pkg in listOf("a", "b")) code("package shop.$pkg; public class Mail implements shop.Sender { public void send() { log(); } void log() { } }", "shop/$pkg/Mail.java")
        val sender = code("public interface Sender { void send(); } class Desk { void go(Sender sender) { sender.send(); } }", "shop/Sender.java")
        assertRuns("[one of these runs: shop.a.Mail]\n  Mail.send\n    Mail.log\n[shop.b.Mail]\n  Mail.send\n    Mail.log", sender, "Desk.go")
    }

    /** What a worker does runs because someone starts the worker. Java's own code does that, so there is no way, and the reason is said. */
    fun testAWorkerHandedToAThread() {
        val file = code(
            """
            class Job { void work() { } }
            class Worker implements Runnable { Job job; Worker(Job job) { this.job = job; } public void run() { job.work(); } }
            @RestController class Web { ExecutorService pool; Job job; @GetMapping("/go") void go() { pool.submit(new Worker(job)); } }
            """,
        )
        assertEquals(listOf("GET /go: Web.go → new Worker"), up(file, "Worker.Worker"))
        assertEquals(emptyList<String>(), up(file, "Job.work"))
        val walk = CallGraphBuilder(project).callersUp(method(file, "Job.work"))
        assertEquals("may be called through Runnable.run, whose calls aren't followed (Worker.run)", NoEntryPoint.why(listOf(walk), 8))
    }

    /** Code Spring or the servlet container calls: a filter, a listener after the commit, a start-up runner. Each starts a flow. */
    fun testWhatAFrameworkCalls() {
        val file = code(
            """
            class Log { void filtered() { } void committed() { } void started() { } void gated() { } }
            class Gate implements org.springframework.web.servlet.HandlerInterceptor { Log log; public boolean preHandle(Object request, Object response, Object handler) { log.gated(); return true; } }
            class AuthFilter extends org.springframework.web.filter.OncePerRequestFilter { Log log; protected void doFilterInternal(Object request, Object response) { step(); } void step() { log.filtered(); } }
            class Paid { }
            class Mail { Log log; @org.springframework.transaction.event.TransactionalEventListener public void after(Paid paid) { log.committed(); } }
            class Warm implements org.springframework.boot.CommandLineRunner { Log log; public void run(String... args) { log.started(); } }
            """,
        )
        assertEquals(listOf("OncePerRequestFilter AuthFilter.doFilterInternal: AuthFilter.doFilterInternal → AuthFilter.step → Log.filtered"), up(file, "Log.filtered"))
        assertEquals(listOf("HandlerInterceptor Gate.preHandle: Gate.preHandle → Log.gated"), up(file, "Log.gated"))
        assertEquals("Mail.after → Log.committed", up(file, "Log.committed").single().substringAfter(": "))
        assertEquals("Warm.run → Log.started", up(file, "Log.started").single().substringAfter(": "))
    }

    /** A function handed to an executor or a scheduler runs on another thread, but it is written here: a step of this method. */
    fun testAnExecutorAndAScheduler() {
        val file = code(
            """
            class Job { void one() { } void two() { } int three() { return 1 + 1; } void four() { } }
            @RestController class Web {
                Job job; ExecutorService pool; ScheduledExecutorService timer;
                @GetMapping("/go") void go() {
                    pool.execute(() -> job.one());
                    timer.schedule(job::two, 1, TimeUnit.SECONDS);
                    Callable<Integer> later = job::three;
                    pool.submit(later);
                    new Thread(() -> job.four()).start();
                }
            }
            """,
        )
        for (name in listOf("one", "two", "three", "four")) assertEquals(listOf("GET /go: Web.go → Job.$name"), up(file, "Job.$name"))
        assertRuns("Job.one\nJob.two\nJob.three\nJob.four", file, "Web.go")
    }

    /** Work in a transaction, in a reactive chain and in an `@Async` method, with a library that isn't imported (Mono, TransactionTemplate): the project's own calls stay. */
    fun testWorkInsideCallsOfALibraryThatIsMissing() {
        val file = code(
            """
            class Order { }
            class Repo { void save(Order order) { } Order load(Order order) { return order; } }
            class Mail { @org.springframework.scheduling.annotation.Async void send(Order order) { later(order); } void later(Order order) { } }
            @RestController class Web {
                Repo repo; Mail mail; org.springframework.transaction.support.TransactionTemplate tx;
                @PostMapping("/place") void place(Order order) { tx.execute(status -> { repo.save(order); return null; }); mail.send(order); }
                @PostMapping("/paid") void paid(reactor.core.publisher.Flux<Order> orders) { orders.flatMap(order -> repo.load(order)).subscribe(this::told); }
                void told(Order order) { mail.send(order); }
            }
            """,
        )
        assertEquals(listOf("POST /place: Web.place → Repo.save"), up(file, "Repo.save"))
        assertEquals(listOf("POST /paid: Web.paid → Repo.load"), up(file, "Repo.load"))
        assertEquals(listOf("POST /paid: Web.paid → Web.told → Mail.send → Mail.later", "POST /place: Web.place → Mail.send → Mail.later"), up(file, "Mail.later").sorted())
        assertRuns("Repo.save\nMail.send\n  Mail.later", file, "Web.place")
        assertRuns("Repo.load\nWeb.told\n  Mail.send\n    Mail.later", file, "Web.paid")
    }

    /** A record: the short constructor checks, an accessor written by hand runs for `price.cents()`. */
    fun testARecord() {
        val file = code(
            """
            record Price(int cents) {
                Price { check(cents); }
                public int cents() { return round(cents); }
                static void check(int c) { }
                int round(int c) { return c / 5 * 5; }
                int twice() { return cents() * 2; }
            }
            class Till { int pay(int c) { return new Price(c).twice(); } }
            """,
        )
        assertSteps(
            """
            Price.Price(int) → Price.check(int)
            Price.cents() → Price.round(int)
            Price.twice() → Price.cents()
            Till.pay(int) → Price.Price(int)
            Till.pay(int) → Price.twice()
            """,
            file,
        )
    }

    /** On a branch: a renamed method, one with another parameter, a deleted one, and a class moved to another package, each on its flow as it is now. */
    fun testRenamedMovedAndDeletedMethodsOnAFlow() {
        val head = "package shop; import org.springframework.web.bind.annotation.*;"
        val web = "$head @RestController public class Web { Stock stock; %s tools; @GetMapping(\"/a\") public void a() { %s } }"
        fun tools(pack: String) = "package $pack; public class Tools { public void fix(int n) { int a = n + 1; } }"
        val flows = DemoShop.flowMap(
            myFixture,
            listOf(
                DemoShop.Changed("shop/Web.java", web.format("shop.Tools", "stock.oldName(); stock.count(1); stock.gone(); tools.fix(1);"), web.format("shop.util.Tools", "stock.newName(); stock.count(1, 2); tools.fix(1);")),
                DemoShop.Changed("shop/Stock.java", "$head public class Stock { public void oldName() { int a = 1; int b = 2; } public void count(int n) { int c = n; } public void gone() { int d = 4; } }", "$head public class Stock { public void newName() { int a = 1; int b = 2; } public void count(int n, int m) { int c = n; } }"),
                DemoShop.Changed("shop/Tools.java", tools("shop"), null),
                DemoShop.Changed("shop/util/Tools.java", null, tools("shop.util")),
            ),
        )
        val flow = flows.flows.single()
        assertEquals(listOf("Stock.newName", "Stock.count", "Tools.fix"), flow.root.children.map { it.method.display })
        assertEquals("shop.util.Tools#fix(int)", flow.root.children.last().method.key)
        assertTrue("every one of them is marked as changed", flow.root.children.all { it.change != null })
        assertEquals(listOf("shop.Stock#gone()", "shop.Stock#oldName()"), flow.root.removed.filter { it.deleted }.map { it.target.key }.filter { "Stock" in it }.sorted() - "shop.Stock#count(int)")
        assertEquals(listOf("shop.Tools#fix(int)"), flows.readingOrder.filter { it.note == "deleted on this branch" && it.member.isMethod }.map { it.member.key }.filter { "Tools" in it })
    }

    /** Spring Data and MyBatis write the code of these methods while the application runs: the step is there, and nothing is made up below it. */
    fun testAStoreWhoseCodeIsWrittenByALibrary() {
        val file = code(
            """
            interface Rows extends org.springframework.data.jpa.repository.JpaRepository<String, Long> { List<String> findByName(String name); }
            interface Lines { @org.apache.ibatis.annotations.Select("select 1") int one(); }
            class Shop { Rows rows; Lines lines; void all() { rows.findByName("a"); lines.one(); rows.save("b"); } }
            """,
        )
        assertSteps("Shop.all() → Rows.findByName(String)\nShop.all() → Lines.one()", file)
        val graph = CallGraphBuilder(project)
        assertEquals(listOf("Rows.findByName", "Lines.one", "Rows.save"), graph.calleesDown(method(file, "Shop.all")).map { it.method.display })
        assertEquals("nothing below them", emptyList<CalleeNode>(), graph.calleesDown(method(file, "Shop.all")).flatMap { it.callees })
    }

    /** As in Spring Boot's OracleXeJdbcDockerComposeConnectionDetailsFactory: the class made is two below the template, and its own body is empty. */
    fun testAVersionInheritedFromAnAbstractClassInBetween() {
        val file = code(
            """
            interface Details { }
            interface Source<S> { }
            interface Factory<S, D extends Details> { D get(S source); }
            abstract class Compose<D extends Details> implements Factory<String, D> {
                public final D get(String source) { return source == null ? null : make(source); }
                protected abstract D make(String source);
            }
            abstract class Oracle extends Compose<Details> {
                @Override protected Details make(String source) { return new Made(source); }
                static class Made implements Details { Made(String source) { } }
            }
            class OracleXe extends Oracle { protected OracleXe() { } }
            class OracleFree extends Oracle { protected OracleFree() { } }
            class Redis extends Compose<Details> { @Override protected Details make(String source) { return null; } }
            @RestController class Web { Factory<String, Details> factory; @GetMapping("/a") void a() { factory.get("x"); } }
            """,
        )
        assertEquals(listOf("GET /a: Web.a → Compose.get → Oracle.make → new Made"), up(file, "Made.Made"))
    }

    /**
     * Seen on spring-boot #52832: the project's own class is in a jar too (a published copy of a module), and what IntelliJ finds above
     * `Gate` is the jar's. It is the same method, so the way through the project's source stays.
     */
    fun testAClassOfTheProjectThatAJarHoldsToo() {
        val file = code(
            """
            package org.springframework.web.servlet;
            class Log { void seen() { } }
            public interface HandlerInterceptor {
                @org.springframework.scheduling.annotation.Scheduled(fixedRate = 1000) default void go() throws Exception { preHandle(null, null, null); }
                default boolean preHandle(Object request, Object response, Object handler) throws Exception { new Log().seen(); added(); return true; }
                default void added() { }
            }
            """,
            "org/springframework/web/servlet/HandlerInterceptor.java",
        )
        code("class Gate implements org.springframework.web.servlet.HandlerInterceptor { }", "shop/Gate.java")
        assertEquals(listOf("HandlerInterceptor.go → HandlerInterceptor.preHandle → Log.seen"), up(file, "Log.seen").map { it.substringAfter(": ") })
        assertEquals("a method the jar's copy doesn't have yet", listOf("HandlerInterceptor.go → HandlerInterceptor.preHandle → HandlerInterceptor.added"), up(file, "HandlerInterceptor.added").map { it.substringAfter(": ") })
        val down = CallGraphBuilder(project).calleesDown(method(file, "HandlerInterceptor.go"))
        assertEquals(listOf("HandlerInterceptor.preHandle" to listOf("Log.seen")), down.map { step -> step.method.display to step.callees.map { it.method.display }.filter { it == "Log.seen" } })
        val web = code("@RestController class Web { @GetMapping(\"/web\") boolean web() throws Exception { return new Gate().preHandle(null, null, null); } }", "shop/Web.java")
        val called = CallGraphBuilder(project).calleesDown(method(web, "Web.web"))
        assertEquals("a call that names the jar's", listOf("HandlerInterceptor.preHandle in the project: Log.seen, HandlerInterceptor.added"), called.filter { it.method.display == "HandlerInterceptor.preHandle" }.map { step -> "${step.method.display} ${if (step.method.outsideProject) "outside" else "in the project"}: ${step.callees.joinToString { it.method.display }}" })
        assertEquals(listOf("HandlerInterceptor.go", "Web.web").map { "$it → HandlerInterceptor.preHandle → HandlerInterceptor.added" }, up(file, "HandlerInterceptor.added").map { it.substringAfter(": ") }.sorted())
    }

    /**
     * Seen on kafka #24589: `record()` goes on for a request quota and ends for a mutation quota, which has a `record()` of its own. So
     * "all calls are on objects of other classes" isn't the reason: one of the ways does go on.
     */
    fun testAMethodThatLeadsOnForOneObjectAndNotForAnother() {
        val file = code(
            """
            class Rate { void add() { } }
            class Quota { Rate rate; void record() { sensors(); } void sensors() { register(); } void register() { rate.add(); } }
            class RequestQuota extends Quota { void request() { record(); } }
            class MutationQuota extends Quota { void record() { } void register() { rate.add(); } }
            """,
        )
        fun why(name: String) = NoEntryPoint.why(listOf(CallGraphBuilder(project).callersUp(method(file, name))), 8)
        // A MutationQuota has a `record` of its own, so the one of Quota, which alone calls `sensors`, never runs on it (phase 7p)
        assertEquals("no way found: all calls of Quota.sensors are on objects of other classes", why("MutationQuota.register"))
        assertEquals("may be called dynamically (nothing in the code calls RequestQuota.request)", why("Rate.add"))
        assertEquals(
            listOf("RequestQuota.request → Quota.record → Quota.sensors → Quota.register → Rate.add"),
            WayFinder(project).find(method(file, "Rate.add")).ways.map { way -> way.methods.joinToString(" → ") { it.display } },
        )
        // The same where the other way only leads into a circle
        val circle = code(
            """
            class Bell { void ring() { } }
            class Clock { Bell bell; void hour() { tick(); } void tick() { hour(); strike(); } void strike() { sound(); } void sound() { bell.ring(); } }
            class Watch extends Clock { void tick() { } void sound() { bell.ring(); } }
            """,
            "shop/Clock.java",
        )
        assertEquals(
            listOf("Clock.hour → Clock.tick → Clock.strike → Clock.sound → Bell.ring: called only in a circle"),
            WayFinder(project).find(method(circle, "Bell.ring")).ways.map { way -> way.methods.joinToString(" → ") { it.display } + ": " + way.reason },
        )
    }

    /** A Feign client's method is a request to another application. */
    fun testAFeignClient() {
        myFixture.addFileToProject("org/springframework/cloud/openfeign/FeignClient.java", "package org.springframework.cloud.openfeign; public @interface FeignClient { String value() default \"\"; }")
        val file = code(
            """
            @org.springframework.cloud.openfeign.FeignClient("stock") interface StockClient { @GetMapping("/stock") int left(); }
            class Orders { StockClient stock; int place() { return stock.left(); } }
            """,
        )
        assertSteps("Orders.place() → StockClient.left()", file)
        assertNull("the request leaves here, it doesn't come in", EntryPointDetector.detect(method(file, "StockClient.left")))
        val call = CallSequenceBuilder(project, 1).build(method(file, "Orders.place")).events.single() as SeqCall
        assertTrue(call.remote)
    }
}
