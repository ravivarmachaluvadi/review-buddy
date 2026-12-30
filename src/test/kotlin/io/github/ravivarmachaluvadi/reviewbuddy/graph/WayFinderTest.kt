package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/** Phase 7g, "How work gets here": every way that leads to a method, each once, and nothing left out without saying so. */
class WayFinderTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun add(name: String, code: String, folder: String = "shop") {
        myFixture.addFileToProject("$folder/$name.java", "package shop;\nimport org.springframework.web.bind.annotation.*;\n" + code.trimIndent())
    }

    private fun method(name: String): PsiMethod =
        JavaPsiFacade.getInstance(project).findClass("shop." + name.substringBefore('.'), GlobalSearchScope.projectScope(project))!!.methods.single { it.name == name.substringAfter('.') }

    private fun find(name: String, finder: WayFinder = WayFinder(project)) = finder.find(method(name))

    private fun check(name: String, vararg rows: String) = assertEquals(rows.toList(), find(name).rows())

    private fun addService() = add("Service", "public class Service { public void save() {} public void other() {} }")

    fun testAMethodNothingCallsHasNoWay() {
        addService()
        val found = find("Service.save")
        assertEquals(emptyList<Way>(), found.ways)
        assertEquals("may be called dynamically (nothing in the code calls Service.save)", found.why)
        assertNull(found.rest())
    }

    fun testOneWayFromTheEntryPointToTheMethod() {
        addService()
        add("Api", "@RestController public class Api {\n  Service service;\n  @PostMapping(\"/orders\") public void create() { load(); service.save(); }\n  void load() {}\n}")
        val found = find("Service.save")
        assertEquals(listOf("POST /orders > Api.create > save"), found.rows())
        assertEquals(listOf("POST /orders"), found.entryLabels)
        assertFalse(found.isEntry)
        val way = found.ways.single()
        assertEquals(listOf("shop.Api#create()", "shop.Service#save()"), way.methods.map { it.key })
        val site = way.calls.single().site
        assertTrue(site.filePath!!.endsWith("shop/Api.java"))
        assertEquals(4 to "  @PostMapping(\"/orders\") public void create() { load(); service.".length, site.line to site.column)
    }

    fun testAnEntryPointItselfIsOneWay() {
        addService()
        add("Api", "@RestController public class Api { @GetMapping(\"/a\") public void a() {} }")
        check("Api.a", "GET /a > a")
        assertTrue(find("Api.a").isEntry)
    }

    /** Two ways from one entry point are two rows; the shorter first. */
    fun testTwoWaysFromTheSameEntryPointAreBothListed() {
        addService()
        add("Api", "@RestController public class Api { Service service; @GetMapping(\"/a\") public void a() { service.save(); helper(); } void helper() { service.save(); } }")
        check("Service.save", "GET /a > Api.a > save", "GET /a > Api.a > Api.helper > save")
    }

    /** Entry points first, although the other way is shorter; and what calls it without one says why. */
    fun testCallersNoEntryPointReachesComeLastWithTheReason() {
        addService()
        add("Warmer", "public class Warmer { Service service; void run() { service.save(); } }")
        add("Mid", "public class Mid { Service service; void mid() { service.save(); } }")
        add("Api", "@RestController public class Api { Mid mid; @GetMapping(\"/a\") public void a() { mid.mid(); } }")
        check("Service.save", "GET /a > Api.a > Mid.mid > save", "Warmer.run > save · may be called dynamically (nothing in the code calls Warmer.run)")
    }

    /** An entry point that code calls too: work gets there both ways. */
    fun testAnEntryPointThatCodeCallsHasItsCallersToo() {
        addService()
        add("Job", "public class Job { Service service; @org.springframework.scheduling.annotation.Scheduled(fixedRate = 5) public void tick() { service.save(); } }")
        add("Api", "@RestController public class Api { Job job; @PostMapping(\"/now\") public void now() { job.tick(); } }")
        check("Service.save", "Scheduled every 5 ms > Job.tick > save", "POST /now > Api.now > Job.tick > save")
    }

    fun testACallThroughAnInterfaceLeadsToEachImplementation() {
        add("Store", "public interface Store { void put(); }")
        add("Disk", "public class Disk implements Store { public void put() {} }")
        add("Memory", "public class Memory implements Store { public void put() {} }")
        add("Api", "@RestController public class Api { Store store; Disk disk; @GetMapping(\"/a\") public void a() { store.put(); } @GetMapping(\"/b\") public void b() { disk.put(); } }")
        check("Disk.put", "GET /a > Api.a > put", "GET /b > Api.b > put")
        check("Memory.put", "GET /a > Api.a > put")
        check("Store.put", "GET /a > Api.a > put")
    }

    /** As in dolphinscheduler: a list of `Listener<Master>` never holds a `Listener<Worker>`. Where the type isn't sure, the call counts. */
    fun testACallOnAnotherTypeOfTheSameInterfaceIsNoWay() {
        add("Master", "public class Master {}")
        add("Worker", "public class Worker {}")
        add("Listener", "public interface Listener<S> { void added(); }")
        add("Masters", "public class Masters implements Listener<Master> { public void added() {} }")
        add("Workers", "public class Workers implements Listener<Worker> { public void added() {} }")
        add("Any", "public class Any<T> implements Listener<T> { public void added() {} }")
        add(
            "Api",
            "@RestController public class Api {\n  Listener<Master> masters; Listener<Worker> workers; Listener<?> some; Listener raw;\n" +
                "  @GetMapping(\"/m\") public void m() { masters.added(); }\n  @GetMapping(\"/w\") public void w() { workers.added(); Runnable r = workers::added; }\n" +
                "  @GetMapping(\"/x\") public void x() { some.added(); }\n  @GetMapping(\"/y\") public void y() { raw.added(); }\n" +
                "  @GetMapping(\"/z\") public <M extends Master> void z(Listener<M> m) { m.added(); }\n}",
        )
        check("Masters.added", "GET /m > Api.m > added", "GET /x > Api.x > added", "GET /y > Api.y > added", "GET /z > Api.z > added")
        // Not /z (phases 7o and 7p, each on its own): no M that extends Master is a Worker; javac refuses the cast, "Listener<M> cannot be converted to Workers"
        check("Workers.added", "GET /w > Api.w > added", "GET /x > Api.x > added", "GET /y > Api.y > added")
        // Kept as the other type with a cast: possible, so listed
        add("Boss", "public class Boss extends Master {}")
        add("Bosses", "public class Bosses implements Listener<Boss> { public void added() {} }")
        check("Bosses.added", "GET /m > Api.m > added", "GET /x > Api.x > added", "GET /y > Api.y > added", "GET /z > Api.z > added")
        assertEquals(5, find("Any.added").ways.size)
        assertEquals(5, find("Listener.added").ways.size)
    }

    /** Java calls the parent's constructor by itself where no `super()` is written: a way like any other (phase 7e). */
    fun testAConstructorJavaCallsByItselfIsOnTheWay() {
        add("Base", "public class Base { public Base() { load(); } void load() {} }")
        add("Written", "public class Written extends Base { public Written(int n) {} }")
        add("None", "public class None extends Base {}")
        add("Api", "@RestController public class Api { @GetMapping(\"/w\") public void w() { new Written(1); } @GetMapping(\"/n\") public void n() { new None(); } }")
        check("Base.load", "GET /n > Api.n > new None > new Base > load", "GET /w > Api.w > new Written > new Base > load")
    }

    /** The mapping is on the interface, the request enters in the controller that implements it. */
    fun testAnInterfaceThatCarriesTheMappingIsServedByItsController() {
        add("Contract", "public interface Contract { @GetMapping(\"/a\") void a(); }")
        add("Api", "@RestController public class Api implements Contract { public void a() {} }")
        check("Contract.a", "GET /a > Api.a > a")
    }

    /** No method twice on one way: the circle isn't walked, and it hides nothing. */
    fun testRecursionEndsAndEachWayIsListedOnce() {
        add("Tree", "public class Tree { void visit() { visit(); children(); } void children() { visit(); } }")
        add("Api", "@RestController public class Api { Tree tree; @GetMapping(\"/a\") public void a() { tree.visit(); } @GetMapping(\"/b\") public void b() { tree.children(); } }")
        check("Tree.visit", "GET /a > Api.a > visit", "GET /b > Api.b > Tree.children > visit")
        check("Tree.children", "GET /b > Api.b > children", "GET /a > Api.a > Tree.visit > children")
    }

    /** Flowable: the process engine's `build` sets up the case engine, whose `build` is the same inherited method (phase 7m). */
    fun testAMethodIsTwiceOnAWayWhenItRunsOnTwoObjects() {
        add("Config", "public abstract class Config { public void build() { init(); } abstract void init(); }")
        add("Inner", "public class Inner extends Config { void init() { work(); } void work() { } }")
        add("Outer", "public class Outer extends Config { Inner inner; void init() { inner.build(); } }")
        add("Api", "@RestController public class Api { Outer outer; @GetMapping(\"/outer\") public void a() { outer.build(); } }")
        check("Inner.work", "GET /outer > Api.a > Config.build > Outer.init > Config.build > Inner.init > work")
        add("Direct", "@RestController public class Direct { Inner inner; @GetMapping(\"/inner\") public void b() { inner.build(); } }")
        check("Inner.work", "GET /inner > Direct.b > Config.build > Inner.init > work", "GET /outer > Api.a > Config.build > Outer.init > Config.build > Inner.init > work")
    }

    /** A group that visits its child is another way than the visit of a leaf itself; a leaf that visits the next leaf is none: it only goes round. */
    fun testAMethodIsOnceOnAWayWhenItCanBeTheSameObject() {
        add("Node", "public abstract class Node { public void visit() { each(); } abstract void each(); }")
        add("Leaf", "public class Leaf extends Node { Leaf next; void each() { work(); next.visit(); } void work() { } }")
        add("Api", "@RestController public class Api { Node node; @GetMapping(\"/visit\") public void a() { node.visit(); } }")
        check("Leaf.work", "GET /visit > Api.a > Node.visit > Leaf.each > work")
        add("Group", "public class Group extends Node { Node child; void each() { child.visit(); } }")
        check("Leaf.work", "GET /visit > Api.a > Node.visit > Leaf.each > work", "GET /visit > Api.a > Node.visit > Group.each > Node.visit > Leaf.each > work")
    }

    /** Two methods of the parent that call each other go round on one and the same object. */
    fun testGoingRoundOnOneObjectIsNoOtherWay() {
        add("Node", "public abstract class Node { public void visit() { each(); twice(); } void twice() { visit(); } abstract void each(); }")
        add("Leaf", "public class Leaf extends Node { void each() { int a = 1; } }")
        add("Twig", "public class Twig extends Node { void each() { int b = 2; } }")
        add("Api", "@RestController public class Api { Leaf leaf; @GetMapping(\"/visit\") public void a() { leaf.visit(); } }")
        check("Leaf.each", "GET /visit > Api.a > Node.visit > each")
    }

    fun testMethodsThatOnlyCallEachOtherSaySo() {
        add("Loop", "public class Loop { void ping() { pong(); } void pong() { ping(); } }")
        check("Loop.ping", "Loop.pong > ping · called only in a circle")
        assertEquals("called only in a circle", find("Loop.ping").why)
    }

    fun testTestsAreNoWayAndAreSaidWhenNothingElseCalls() {
        addService()
        add("Mid", "public class Mid { Service service; public void mid() { service.save(); } }")
        add("ServiceTest", "class ServiceTest { void saves() { new Mid().mid(); new Service().other(); } }", folder = "src/test/java/shop")
        check("Service.save", "Mid.mid > save · only tests call Mid.mid")
        assertEquals(emptyList<Way>(), find("Service.other").ways)
        assertEquals("only tests call Service.other", find("Service.other").why)
    }

    /** The code does call it, on objects of another class: "only tests call it" would be wrong (phase 7p, flowable's queries). */
    fun testCallsOnOtherObjectsAreNotForgottenBesideThoseOfATest() {
        add("Query", "public abstract class Query { public void list() { run(); } abstract void run(); }")
        add("OrderQuery", "public class OrderQuery extends Query { void run() { int a = 1; } }")
        add("ItemQuery", "public class ItemQuery extends Query { void run() { int b = 2; } }")
        add("Web", "public class Web { void items() { new ItemQuery().list(); } }")
        add("QueryTest", "class QueryTest { void lists() { new OrderQuery().list(); } }", folder = "src/test/java/shop")
        check("OrderQuery.run", "Query.list > run · no way found: all calls of Query.list are on objects of other classes")
        assertEquals("no way found: all calls of Query.list are on objects of other classes", find("OrderQuery.run").why)
    }

    /** An executor of the JDK calls it, whatever tests do as well. */
    fun testATestIsNotTheOnlyCallerOfWhatALibraryCalls() {
        addService()
        add("Job", "public class Job implements Runnable { Service service; public void run() { service.save(); } }")
        add("Starter", "public class Starter { java.util.concurrent.ExecutorService pool; void start() { pool.execute(new Job()); } }")
        val said = "may be called through Runnable.run, whose calls aren't followed (Job.run)"
        assertEquals(said, find("Service.save").why)
        add("JobTest", "class JobTest { void runs() { new Job().run(); } }", folder = "src/test/java/shop")
        check("Service.save", "Job.run > save · $said")
        assertEquals(said, find("Service.save").why)
        assertEquals(said, find("Job.run").why)
    }

    /** Main code calls it too, on another class's objects. */
    fun testATestIsNotTheOnlyCallerWhenMainCodeCallsItOnOtherObjects() {
        add("Panel", "public abstract class Panel { public void show() { fill(); } abstract void fill(); }")
        add("Orders", "public class Orders extends Panel { void fill() { int a = 1; } }")
        add("Users", "public class Users extends Panel { void fill() { int a = 2; } }")
        add("Page", "public class Page { void open() { new Users().show(); } }")
        val said = "no way found: all calls of Panel.show are on objects of other classes"
        assertEquals(said, find("Orders.fill").why)
        add("PanelTest", "class PanelTest { void shows() { new Orders().show(); } }", folder = "src/test/java/shop")
        assertEquals(said, find("Orders.fill").why)
    }

    fun testATestsHelperIsReachedFromItsTests() {
        add("HelperTest", "class HelperTest { void works() { help(); } void help() {} }", folder = "src/test/java/shop")
        val file = myFixture.findFileInTempDir("src/test/java/shop/HelperTest.java")
        val help = (com.intellij.psi.PsiManager.getInstance(project).findFile(file) as com.intellij.psi.PsiJavaFile).classes.single().methods.single { it.name == "help" }
        assertEquals(listOf("HelperTest.works > help · test code"), WayFinder(project).find(help).rows())
    }

    private fun addChain(length: Int) {
        val steps = (1..length).joinToString(" ") { "void s$it() { ${if (it == length) "" else "s${it + 1}();"} }" }
        add("Chain", "@RestController public class Chain { @GetMapping(\"/deep\") public void top() { s1(); } $steps }")
    }

    /** The Flows tab stops after 8 calls; here the way is followed further. */
    fun testAWayOfMoreThanEightCallsIsWhole() {
        addChain(12)
        val found = find("Chain.s12")
        assertEquals("GET /deep > Chain.top > " + (1..11).joinToString("") { "Chain.s$it > " } + "s12", found.rows().single())
        assertEquals(12, found.ways.single().calls.size)
    }

    fun testAWayLongerThanTheLimitSaysItGoesOn() {
        addChain(12)
        val found = find("Chain.s12", WayFinder(project, maxCalls = 5))
        assertEquals(listOf("Chain.s7 > Chain.s8 > Chain.s9 > Chain.s10 > Chain.s11 > s12 · goes on above, not followed past 5 calls"), found.rows())
        assertEquals("no entry point within 5 calls", found.why)
    }

    fun testAWayExactlyAsLongAsTheLimitIsWhole() {
        addChain(5)
        assertEquals("GET /deep > Chain.top > Chain.s1 > Chain.s2 > Chain.s3 > Chain.s4 > s5", find("Chain.s5", WayFinder(project, maxCalls = 5)).rows().single())
    }

    private fun addMany(count: Int) {
        addService()
        add("Api", "@RestController public class Api { Service service; " + (10 until 10 + count).joinToString(" ") { "@GetMapping(\"/$it\") public void a$it() { service.save(); }" } + " }")
    }

    fun testWhatTheListLeavesOutIsCounted() {
        addMany(15)
        val found = find("Service.save", WayFinder(project, shown = 3))
        assertEquals(listOf("GET /10 > Api.a10 > save", "GET /11 > Api.a11 > save", "GET /12 > Api.a12 > save"), found.rows())
        assertEquals("and 12 more", found.rest())
        assertEquals("also the entry points of the ways not listed", 15, found.entryLabels.size)
        assertNull(find("Service.save", WayFinder(project, shown = 15)).rest())
    }

    fun testWhenTheCountingStopsItSaysMoreThan() {
        addMany(15)
        assertEquals("and more than 7 more", find("Service.save", WayFinder(project, shown = 3, counted = 10)).rest())
    }

    /** One used everywhere: the search ends, and that is said, in the row and in the list. */
    fun testWhenNotEveryCallerIsLookedUpItSaysSo() {
        addMany(3)
        add("Far", "public class Far { Service service; void far() { service.other(); } void farther() { far(); } }")
        val found = find("Service.other", WayFinder(project, maxMethods = 1))
        assertEquals(listOf("Far.far > other · its callers weren't looked up"), found.rows())
        assertTrue(found.searchCut)
        assertEquals("the search stopped after 1 method: there may be more ways", found.rest())
        assertEquals("the search stopped after 1 method", found.why)
    }

    /** Many crossing ways: 2 to the power of 16. It must end, quickly, and say there are more. */
    fun testCrossingWaysDoNotTakeForever() {
        val steps = (0 until 16).joinToString(" ") { "void a$it() { a${it + 1}(); b${it + 1}(); } void b$it() { a${it + 1}(); b${it + 1}(); }" }
        add("Mesh", "@RestController public class Mesh { @GetMapping(\"/m\") public void top() { a0(); b0(); } $steps void a16() {} void b16() {} }")
        val started = System.nanoTime()
        val found = find("Mesh.a16")
        assertEquals(50, found.ways.size)
        assertTrue(found.rest(), found.rest()!!.startsWith("and more than "))
        assertTrue("${(System.nanoTime() - started) / 1_000_000} ms", System.nanoTime() - started < 10_000_000_000)
    }

    fun testAFieldsInitializerAndTheConstructorThatRunsItAreOnTheWay() {
        add("Rules", "public class Rules { static int load() { return 1; } static int once() { return 2; } }")
        add("Holder", "public class Holder { int rules = Rules.load(); static int ONCE = Rules.once(); }")
        add("Api", "@RestController public class Api { @GetMapping(\"/a\") public void a() { new Holder(); } }")
        check("Rules.load", "GET /a > Api.a > new Holder > Holder.rules > load")
        check("Rules.once", "Holder.ONCE > once · runs when Holder is first used")
    }

    fun testAClassNothingCreatesSaysSo() {
        addService()
        add("Bean", "public class Bean { public Bean(Service service) { service.save(); } }")
        check("Service.save", "new Bean > save · may be created by a framework (nothing in the code creates Bean)")
    }

    fun testTwoWaysThatReadTheSameShowTheirParameters() {
        addService()
        add("Two", "public class Two { Service s; void go(int a) { s.save(); } void go(String b) { s.save(); } }")
        check(
            "Service.save",
            "Two.go(String) > save() · may be called dynamically (nothing in the code calls Two.go(String))",
            "Two.go(int) > save() · may be called dynamically (nothing in the code calls Two.go(int))",
        )
    }

    /** With ways of at most 8 calls and no entry point calling another, the entry points are those of the Flows tab. */
    fun testTheEntryPointsAreThoseOfTheFlowsTab() {
        DemoShop.changeMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED)
        val facade = JavaPsiFacade.getInstance(project)
        var compared = 0
        for (name in listOf("shop.order.OrderService", "shop.order.OrderController", "shop.discount.DiscountPolicy", "shop.order.Order", "shop.order.OrderMapper")) {
            for (method in facade.findClass(name, GlobalSearchScope.projectScope(project))!!.methods) {
                val walk = CallGraphBuilder(project).callersUp(method)
                val ways = WayFinder(project).find(method)
                assertEquals(method.name, walk.entryPaths.map { it.entryPoint.label }.toSet(), ways.entryLabels.toSet())
                if (walk.entryPaths.isEmpty() && ways.ways.isEmpty()) assertEquals(NoEntryPoint.why(listOf(walk), 8), ways.why)
                compared++
            }
        }
        assertTrue("$compared", compared > 10)
    }

    /** Shapes of hertzbeat #4486 and dolphinscheduler #18830 that the check there missed, where the types they use weren't there. */
    fun testCallsToOneOfSeveralMethodsOfTheSameName() {
        add("Spec", "public class Spec { public static final int ON = 1; }")
        add("Base", "public abstract class Base { void init(int mode, Spec key, Spec iv) {} public abstract void init(int mode, byte[] key, byte[] iv); public abstract void encrypt(); }")
        add("Aes", "public class Aes extends Base { @Override public void init(int mode, byte[] key, byte[] iv) { super.init(mode, new Spec(), new Spec()); } @Override public void encrypt() { byte[] k = {}; this.init(Spec.ON, k, k); } }")
        val aes = JavaPsiFacade.getInstance(project).findClass("shop.Aes", GlobalSearchScope.projectScope(project))!!.methods.single { it.name == "init" }
        assertEquals(listOf("Aes.encrypt > init · may be called dynamically (nothing in the code calls Aes.encrypt)"), WayFinder(project).find(aes).rows())
    }

    fun testACallOnWhatAGenericMethodReturns() {
        addService()
        add("Context", "public interface Context { <T> T getBean(Class<T> type); }")
        add("Task", "public class Task { Context context; void trigger() { context.getBean(Service.class).save(); } }")
        check("Service.save", "Task.trigger > save · may be called dynamically (nothing in the code calls Task.trigger)")
    }

    /** submit > (lambda) done > submit is a circle; the way into it from outside is the one listed. */
    fun testAPrivateMethodThatCallsItselfThroughALambda() {
        addService()
        add("State", "public class State { Service service; void request() { submit(); } private void submit() { Runnable r = () -> { service.save(); done(); }; } private void done() { submit(); } }")
        check("Service.save", "State.request > State.submit > save · may be called dynamically (nothing in the code calls State.request)")
        check("State.done", "State.request > State.submit > done · may be called dynamically (nothing in the code calls State.request)")
        check("State.submit", "State.request > submit · may be called dynamically (nothing in the code calls State.request)")
    }
}
