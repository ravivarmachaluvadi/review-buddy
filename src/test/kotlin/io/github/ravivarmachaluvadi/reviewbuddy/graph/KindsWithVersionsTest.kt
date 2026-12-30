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
 * are asked the same question and have to give the same steps. These need the rules of phase 7j too, so they came with the join.
 */
class KindsWithVersionsTest : LightJavaCodeInsightFixtureTestCase() {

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

    fun testAnEnumsConstantsWithBodies() {
        val file = code(
            """
            enum Op {
                ADD { int go() { return add(); } }, SUB { int go() { return 2 + 1; } }, NONE;
                int go() { return 0 + 1; }
                static int add() { return 1 + 1; }
            }
            class Calc {
                int any(Op op) { return op.go(); }
                int one() { return Op.ADD.go(); }
                int plain() { return Op.NONE.go(); }
            }
            """,
        )
        val steps = CallGraphBuilder(project, GraphLimits(calleeDepth = 1))
        fun runs(name: String) = steps.calleesDown(method(file, name)).map { it.method.display }
        assertEquals(listOf("Op.go", "Op.ADD.go", "Op.SUB.go"), runs("Calc.any"))
        assertEquals("the constant is named", listOf("Op.ADD.go"), runs("Calc.one"))
        assertEquals("the constant without a body has the enum's own", listOf("Op.go"), runs("Calc.plain"))
        assertEquals(listOf("Op.add"), runs("Op.ADD.go"))
    }

    fun testRecords() {
        val file = code(
            """
            record Range(int low, int high) {
                Range { check(low, high); }
                Range(int high) { this(0, high); }
                static void check(int a, int b) { }
                public int low() { return limit(low); }
                int limit(int a) { return a + 1; }
            }
            class Web { int run() { return new Range(5).low(); } }
            """,
        )
        assertSteps(
            """
            Range.Range(int,int) → Range.check(int,int)
            Range.Range(int) → Range.Range(int,int)
            Range.low() → Range.limit(int)
            Web.run() → Range.Range(int)
            Web.run() → Range.low()
            """,
            file,
        )
    }

    /** `close()` runs the version of the resource's own class: a sister class's never, a child's when the type allows one. */
    fun testATryBlockClosesOnlyWhatItCanHold() {
        val file = code(
            """
            class Base implements AutoCloseable { public void close() { free(); } void free() { } }
            class Plain extends Base { }
            class Net extends Base { public void close() { hangUp(); } void hangUp() { } }
            @RestController class Web {
                @GetMapping("/plain") void plain() { try (Plain p = new Plain()) { } }
                @GetMapping("/any") void any(Base given) { try (Base b = given) { } }
                @GetMapping("/some") void some(Base given, AutoCloseable other) throws Exception { try (AutoCloseable c = other) { } }
                <T extends Plain> void typed(T given) { try (T t = given) { } }
            }
            """,
        )
        assertSteps(
            """
            Base.close() → Base.free()
            Net.close() → Net.hangUp()
            Web.plain() → Base.close()
            Web.typed(T) → Base.close()
            Web.any(Base) → Base.close() · one of these runs: Base, Net
            Web.any(Base) → Net.close() · one of these runs: Base, Net
            """,
            file,
        )
        assertEquals(listOf("GET /any: Web.any → Net.close → Net.hangUp"), up(file, "Net.hangUp"))
        assertEquals(listOf("GET /any: Web.any → Net.close → Net.hangUp"), ways(file, "Net.hangUp"))
    }

    /** At the limit, callers the walk has been at already are nothing that is left out. */
    fun testTheLimitIsSaidOnlyWhenACallerIsLeftOut() {
        val file = code(
            """
            class Work { void end() { } void step() { end(); again(); } void again() { step(); } }
            @RestController class Web { Work work; @GetMapping("/go") void go() { work.step(); } }
            """,
        )
        fun walk(depth: Int) = CallGraphBuilder(project, GraphLimits(callerDepth = depth)).callersUp(method(file, "Work.end"))
        assertEquals(listOf("GET /go"), walk(2).entryPaths.map { it.entryPoint.label })
        assertFalse("again() is called by step() only, which was looked at", walk(2).cutAtDepth)
        assertTrue("the callers of step() aren't looked at", walk(1).cutAtDepth)
    }

    /** The same for a circle on an object that is known: the walk has been at it on that object. */
    fun testACircleOnAKnownObjectIsNothingLeftOut() {
        val file = code(
            """
            abstract class Base { void go() { work(); again(); } void again() { go(); } abstract void work(); }
            class One extends Base { void work() { } }
            class Two extends Base { void work() { } }
            """,
        )
        assertFalse(CallGraphBuilder(project, GraphLimits(callerDepth = 2)).callersUp(method(file, "One.work")).cutAtDepth)
    }

    /** Syncope #1360: a button inside a page calls the page's `getSession()`, which a library wrote: a step of the page, not nothing (phase 7o). */
    fun testALibraryCallInAnInnerClassIsMadeOnTheClassAroundIt() {
        val file = code(
            """
            interface Orders extends org.springframework.data.jpa.repository.JpaRepository<String, Long> { }
            abstract class Page implements Orders {
                void show(String a) {
                    save(a);
                    new Object() { void go() { save(a); } };
                    class Late { void go() { Runnable r = () -> save(a); } }
                }
                class Button { void click(String a) { save(a); Page.this.save(a); } }
            }
            """,
        )
        fun outside(name: String) = CallGraphBuilder(project, GraphLimits(calleeDepth = 1)).calleesDown(method(file, name)).filter { it.method.outsideProject }.map { it.method.display }
        assertEquals(listOf("Page.save"), outside("Page.show"))
        assertEquals(listOf("Page.save"), outside("Button.click"))
        assertEquals(listOf("Page.save"), outside("Late.go"))
        assertRuns("Page.save\nPage.save", file, "Button.click")
        assertRuns("Page.save", file, "Late.go")
    }

    /** The same: what `get(Class<S>)` returns for a `Class<? extends Service<T>>` is a service of the object's own `T`. */
    fun testAServiceAskedForByItsClassIsOneOfTheObjectsType() {
        val file = code(
            """
            class User { } class Thing { }
            interface Service<T> { T read(); }
            class UserService implements Service<User> { public User read() { return null; } }
            class ThingService implements Service<Thing> { public Thing read() { return null; } }
            abstract class Client<T> {
                abstract Class<? extends Service<T>> type();
                <S> S get(Class<S> type) { return null; }
                T load() { return get(type()).read(); }
            }
            class UserClient extends Client<User> { Class<? extends Service<User>> type() { return UserService.class; } }
            class ThingClient extends Client<Thing> { Class<? extends Service<Thing>> type() { return ThingService.class; } }
            @RestController class Web {
                UserClient users; ThingClient things; Client<User> some;
                @GetMapping("/user") void user() { users.load(); }
                @GetMapping("/thing") void thing() { things.load(); }
                @GetMapping("/some") void some() { some.load(); }
            }
            """,
        )
        val toUser = listOf("GET /some: Web.some → Client.load → UserService.read", "GET /user: Web.user → Client.load → UserService.read")
        assertEquals(toUser, up(file, "UserService.read"))
        assertEquals(toUser, ways(file, "UserService.read"))
        assertEquals(listOf("GET /thing: Web.thing → Client.load → ThingService.read"), up(file, "ThingService.read"))
        assertRuns("Client.load\n  UserClient.type\n  Client.get\n  UserService.read", file, "Web.user")
    }

    /** The same: a builder of `Wrapper<User>` is none of `Wrapper<Group>`, though both build a wrapper. */
    fun testBracketsInsideBracketsHaveToFit() {
        val file = code(
            """
            class User { } class Admin extends User { } class Group { }
            class Wrapper<T> { } class Box<T> extends Wrapper<T> { }
            abstract class Builder<T> { void build() { make(); } abstract void make(); }
            class UserBuilder extends Builder<Wrapper<User>> { void make() { } }
            class AdminBuilder extends Builder<Wrapper<Admin>> { void make() { } }
            class GroupBuilder extends Builder<Wrapper<Group>> { void make() { } }
            class GroupBoxes extends Builder<Box<Group>> { void make() { } }
            class AnyBuilder<T> extends Builder<Wrapper<T>> { void make() { } }
            class RawBuilder extends Builder<Wrapper> { void make() { } }
            class Web {
                void run(Builder<Wrapper<User>> b) { b.make(); }
                void some(Builder<Wrapper<? extends Group>> b) { b.make(); }
                Builder<Wrapper<User>> keep(Object given) { return (Builder<Wrapper<User>>) given; }
            }
            """,
        )
        fun runs(name: String) = CallGraphBuilder(project, GraphLimits(calleeDepth = 1)).calleesDown(method(file, name)).map { it.method.display }
        // An admin's builder may be kept as one of users, with a cast like that in keep()
        assertEquals(listOf("AdminBuilder.make", "AnyBuilder.make", "RawBuilder.make", "UserBuilder.make"), runs("Web.run"))
        assertEquals("whatever extends Group, a User doesn't", listOf("AnyBuilder.make", "GroupBoxes.make", "GroupBuilder.make", "RawBuilder.make"), runs("Web.some"))
    }

    /**
     * The same: a panel of `Serializable` holds a `Maker<Serializable>`. Java gives it no `Maker<User>`, though a user is serializable:
     * nothing could be made through it. Where the code casts, the brackets are only what someone promised, so there it can.
     */
    fun testWhatAnObjectHoldsIsOfExactlyItsType() {
        val file = code(
            """
            class User implements java.io.Serializable { }
            interface Maker<T> { void make(T what); }
            class AnyMaker implements Maker<java.io.Serializable> { public void make(java.io.Serializable what) { } }
            class UserMaker implements Maker<User> { public void make(User what) { } }
            class EachMaker<T> implements Maker<T> { public void make(T what) { } }
            abstract class Panel<T> {
                Maker<T> maker; Map<String, Maker<?>> makers;
                void show() { maker.make(null); }
                void cast() { ((Maker<T>) makers.get("a")).make(null); }
                void kept() { Maker<T> found = (Maker<T>) makers.get("a"); found.make(null); }
                void asked() { find("a").make(null); }
                Maker<T> find(String a) { if (a == null) return null; return (Maker<T>) makers.get(a); }
            }
            class UserPanel extends Panel<User> { }
            class AnyPanel extends Panel<java.io.Serializable> { }
            @RestController class Web {
                UserPanel users; AnyPanel any;
                @GetMapping("/users") void users() { users.show(); }
                @GetMapping("/any") void any() { any.show(); }
                @GetMapping("/cast") void cast() { any.cast(); }
                @GetMapping("/kept") void kept() { any.kept(); }
                @GetMapping("/asked") void asked() { any.asked(); }
            }
            """,
        )
        val cast = listOf("GET /asked: Web.asked → Panel.asked → UserMaker.make", "GET /cast: Web.cast → Panel.cast → UserMaker.make", "GET /kept: Web.kept → Panel.kept → UserMaker.make")
        assertEquals(cast + "GET /users: Web.users → Panel.show → UserMaker.make", up(file, "UserMaker.make"))
        assertEquals(cast + "GET /users: Web.users → Panel.show → UserMaker.make", ways(file, "UserMaker.make"))
        assertEquals(4, up(file, "AnyMaker.make").size)
        assertEquals(5, up(file, "EachMaker.make").size)
        assertRuns("Panel.show\n  [one of these runs: AnyMaker]\n    AnyMaker.make\n  [EachMaker]\n    EachMaker.make", file, "Web.any")
    }

    /** CloudStack #14270: two overloads whose types have the same short name are two methods: the second was left out without a word. */
    fun testOverloadsWhoseTypesHaveTheSameShortName() {
        val file = code(
            """
            class Store { enum Event { KEPT } }
            class Order { enum Event { SENT } }
            class Snapshot {
                void on(Store.Event e) { store(); } void on(Order.Event e) { order(); }
                <T extends Store> void put(T t) { store(); } <T extends Order> void put(T t) { order(); }
                void store() { } void order() { }
            }
            @RestController class Web {
                Snapshot snapshot;
                @GetMapping("/both") void both() { snapshot.on(Store.Event.KEPT); snapshot.on(Order.Event.SENT); }
                @GetMapping("/order") void order() { snapshot.on(Order.Event.SENT); }
                @GetMapping("/put") void put(Store store, Order order) { snapshot.put(store); snapshot.put(order); }
            }
            """,
        )
        assertSteps(
            """
            Snapshot.on(Store.Event) → Snapshot.store()
            Snapshot.on(Order.Event) → Snapshot.order()
            Snapshot.put(T extends Store) → Snapshot.store()
            Snapshot.put(T extends Order) → Snapshot.order()
            Web.both() → Snapshot.on(Store.Event)
            Web.both() → Snapshot.on(Order.Event)
            Web.order() → Snapshot.on(Order.Event)
            Web.put(Store,Order) → Snapshot.put(T extends Store)
            Web.put(Store,Order) → Snapshot.put(T extends Order)
            """,
            file,
        )
        assertEquals(listOf("GET /both: Web.both → Snapshot.on → Snapshot.store", "GET /put: Web.put → Snapshot.put → Snapshot.store"), up(file, "Snapshot.store"))
        assertEquals(listOf("GET /both: Web.both → Snapshot.on → Snapshot.store", "GET /put: Web.put → Snapshot.put → Snapshot.store"), ways(file, "Snapshot.store"))
    }

    /**
     * CloudStack #14270: what is written as a `Callback<Result>` is no `Callback<Created>`, though a Created is a Result: Java demands the same
     * type. Only code that leaves the brackets out, or casts, can keep one as the other.
     */
    fun testACallbackOfAChildsTypeIsNoneOfTheParents() {
        fun callbacks(more: String) = code(
            """
            class Result { } class Created extends Result { }
            interface Callback<T> { void complete(T result); }
            interface Loud<T> extends Callback<T> { }
            class ResultCallback implements Callback<Result> { public void complete(Result result) { } }
            class CreatedCallback implements Loud<Created> { public void complete(Created result) { } }
            class Driver { void delete(Callback<Result> done) { done.complete(null); } void some(Callback<? extends Result> done) { done.complete(null); } }
            @RestController class Web { Driver driver; @GetMapping("/delete") void delete(Callback<Result> done) { driver.delete(done); } }
            $more
            """,
            "shop/Case${more.length}.java",
        )
        fun runs(file: PsiElement, name: String) = CallGraphBuilder(project, GraphLimits(calleeDepth = 1)).calleesDown(method(file, name)).map { it.method.display }
        val exact = callbacks("")
        assertEquals(listOf("ResultCallback.complete"), runs(exact, "Driver.delete"))
        assertEquals("`? extends Result` holds both", listOf("CreatedCallback.complete", "ResultCallback.complete"), runs(exact, "Driver.some"))
        assertEquals(emptyList<String>(), up(exact, "CreatedCallback.complete"))
        assertEquals(emptyList<String>(), ways(exact, "CreatedCallback.complete"))
        code("class KeptTest { java.util.Map<String, Callback> all; Callback<Result> one(Object from) { return (Callback<Result>) from; } }", "shop/KeptTest.java")
        assertEquals("kept so in a test", listOf("ResultCallback.complete"), runs(exact, "Driver.delete"))
        com.intellij.openapi.application.WriteAction.run<Exception> { exact.virtualFile.delete(this) }
        // Another class of the family without brackets: a Dispatcher is kept so, and no CreatedCallback is one
        val other = callbacks("class Dispatcher<T, R> implements Callback { public void complete(Object result) { } Dispatcher next(Dispatcher from) { return from; } }")
        assertEquals(listOf("Dispatcher.complete", "ResultCallback.complete"), runs(other, "Driver.delete"))
        for (loose in listOf(
            "class Kept { Map<String, Callback> all; }",
            "class Kept { Object find(Class<?> type) { return null; } Object any() { return find(Loud.class); } }",
            "class Kept { Callback<Result> one(Object from) { return (Callback<Result>) from; } }",
            "class Kept { List<Callback<Result>> one(Object from) { return (List<Callback<Result>>) from; } }",
        )) {
            com.intellij.openapi.application.WriteAction.run<Exception> { other.virtualFile.parent.children.forEach { it.delete(this) } }
            assertEquals(loose, listOf("CreatedCallback.complete", "ResultCallback.complete"), runs(callbacks(loose), "Driver.delete"))
        }
    }

    /** What can be there says the class objects are made from, not the one that has the code: `Base<T>` would fit, its only child is a Run of Workers. */
    fun testTheObjectsClassSaysWhatItsBracketsAre() = assertSteps(
        """
        Caller.masters() → MasterRun.run()
        Caller.workers() → Base.run()
        Caller.listMasters() → MasterList.show()
        Caller.listWorkers() → List2.show()
        """,
        code(
            """
            class Master { } class Worker { }
            interface Run<T> { void run(); }
            abstract class Base<T> implements Run<T> { public void run() { int a = 1; } }
            class WorkerRun extends Base<Worker> { }
            class MasterRun implements Run<Master> { public void run() { int a = 2; } }
            abstract class List2<T> { void show() { int a = 3; } }
            class WorkerList extends List2<Worker> { }
            class MasterList extends List2<Master> { void show() { int a = 4; } }
            class Caller {
                Run<Master> masters; Run<Worker> workers; List2<Master> masterList; List2<Worker> workerList;
                void masters() { masters.run(); }
                void workers() { workers.run(); }
                void listMasters() { masterList.show(); }
                void listWorkers() { workerList.show(); }
            }
            """,
        ),
    )

    /** An abstract class in the middle has no objects of its own, and each real child has its own version. */
    fun testAnAbstractChildWhoseChildrenAllHaveTheirOwn() = assertSteps(
        """
        Caller.show() → Item.show() · one of these runs: Item, RedItem
        Caller.show() → RedItem.show() · one of these runs: Item, RedItem
        """,
        code(
            """
            class Item { void show() { int a = 1; } }
            abstract class SpecialItem extends Item { void show() { int a = 2; } }
            class RedItem extends SpecialItem { void show() { int a = 3; } }
            class Caller { Item item; void show() { item.show(); } }
            """,
        ),
    )

    /** `? extends User` is an Admin's too, and so is a class's own `T extends User`: these brackets name a bound, not one exact type. */
    fun testABoundIsNotOneExactType() = assertSteps(
        """
        Caller.some() → AdminStore.save() · one of these runs: AdminStore, UserStore
        Caller.some() → UserStore.save() · one of these runs: AdminStore, UserStore
        Caller.admins() → AdminStore.save()
        Caller.guests() → GeneralStore.save()
        Keeper.keep() → AdminKept.save() · one of these runs: AdminKept, UserKept
        Keeper.keep() → UserKept.save() · one of these runs: AdminKept, UserKept
        """,
        code(
            """
            class User { } class Admin extends User { } class Guest extends User { }
            interface Store<T> { void save(); }
            class UserStore implements Store<User> { public void save() { int a = 1; } }
            class AdminStore implements Store<Admin> { public void save() { int a = 2; } }
            interface General<T extends User> { void save(); }
            class GeneralStore<T extends User> implements General<T> { public void save() { int a = 3; } }
            interface Kept<T extends User> { void save(); }
            class UserKept implements Kept<User> { public void save() { int a = 4; } }
            class AdminKept implements Kept<Admin> { public void save() { int a = 5; } }
            class Caller {
                Store<? extends User> some; Store<Admin> admins; General<Guest> guests;
                void some() { some.save(); }
                void admins() { admins.save(); }
                void guests() { guests.save(); }
            }
            class Keeper<T extends User> { Kept<T> kept; void keep() { kept.save(); } }
            """,
        ),
    )

    /** `ItemBuilder<T extends Item>` builds items only: an OrderPanel, whose builder is a `Builder<Order>`, can't have one (found on a large public project). */
    fun testABoundOfTheClassKeepsItOut() {
        val file = code(
            """
            class Item { } class Book extends Item { } class Order { }
            interface Builder<T> { void build(); }
            class ItemBuilder<T extends Item> implements Builder<T> { public void build() { int a = 1; } }
            class OrderBuilder implements Builder<Order> { public void build() { int a = 2; } }
            class AnyBuilder<T> implements Builder<T> { public void build() { int a = 3; } }
            class Panel<T> { Builder<T> builder; void show() { builder.build(); } }
            class OrderPanel extends Panel<Order> { }
            class BookPanel extends Panel<Book> { }
            class Direct { Builder<Order> builder; void go() { builder.build(); } }
            @RestController class Api {
                OrderPanel orders; BookPanel books;
                @PostMapping("/orders") void orders() { orders.show(); }
                @PostMapping("/books") void books() { books.show(); }
            }
            """,
        )
        fun from(name: String) = up(file, name).map { it.substringAfter("POST ").substringBefore(":") }.sorted()
        assertEquals(listOf("/books"), from("ItemBuilder.build"))
        assertEquals(listOf("/orders"), from("OrderBuilder.build"))
        assertEquals(listOf("/books", "/orders"), from("AnyBuilder.build"))
        assertRuns("[one of these runs: AnyBuilder]\n  AnyBuilder.build\n[OrderBuilder]\n  OrderBuilder.build", file, "Direct.go")
    }

    /** What `? extends User`, `? super Admin` and a method's own `T extends User` leave out. A child of User can be Named, so an interface leaves nothing out. */
    fun testABoundLeavesOutWhatCannotBeThere() = assertSteps(
        """
        Caller.below() → AdminStore.save() · one of these runs: AdminStore, NamedStore, UserStore
        Caller.below() → NamedStore.save() · one of these runs: AdminStore, NamedStore, UserStore
        Caller.below() → UserStore.save() · one of these runs: AdminStore, NamedStore, UserStore
        Caller.above() → AdminStore.save() · one of these runs: AdminStore, UserStore
        Caller.above() → UserStore.save() · one of these runs: AdminStore, UserStore
        Caller.own(Store) → AdminStore.save() · one of these runs: AdminStore, NamedStore, UserStore
        Caller.own(Store) → NamedStore.save() · one of these runs: AdminStore, NamedStore, UserStore
        Caller.own(Store) → UserStore.save() · one of these runs: AdminStore, NamedStore, UserStore
        """,
        code(
            """
            interface Named { } class User { } class Admin extends User { } class Order implements Named { } class Bill { }
            interface Store<T> { void save(); }
            class UserStore implements Store<User> { public void save() { int a = 1; } }
            class AdminStore implements Store<Admin> { public void save() { int a = 2; } }
            class OrderStore implements Store<Order> { public void save() { int a = 3; } }
            class NamedStore<T extends Named> implements Store<T> { public void save() { int a = 4; } }
            class BillStore<T extends Bill> implements Store<T> { public void save() { int a = 5; } }
            class Caller {
                Store<? extends User> below; Store<? super Admin> above;
                void below() { below.save(); }
                void above() { above.save(); }
                <T extends User> void own(Store<T> own) { own.save(); }
            }
            """,
        ),
    )

    /** The bound can be another type parameter, as in hawkbit's `<T, J extends T> … NoCountSliceRepository<J>`: then only that one's own bounds say something. */
    fun testABoundThatIsATypeParameterItself() = assertSteps(
        """
        Caller.any(Store) → CarStore.save() · one of these runs: CarStore, ItemStore, OrderStore
        Caller.any(Store) → ItemStore.save() · one of these runs: CarStore, ItemStore, OrderStore
        Caller.any(Store) → OrderStore.save() · one of these runs: CarStore, ItemStore, OrderStore
        Caller.items(Store) → CarStore.save() · one of these runs: CarStore, ItemStore
        Caller.items(Store) → ItemStore.save() · one of these runs: CarStore, ItemStore
        Caller.below(Store) → CarStore.save() · one of these runs: CarStore, ItemStore, OrderStore
        Caller.below(Store) → ItemStore.save() · one of these runs: CarStore, ItemStore, OrderStore
        Caller.below(Store) → OrderStore.save() · one of these runs: CarStore, ItemStore, OrderStore
        Caller.above(Store) → CarStore.save() · one of these runs: CarStore, ItemStore, OrderStore
        Caller.above(Store) → ItemStore.save() · one of these runs: CarStore, ItemStore, OrderStore
        Caller.above(Store) → OrderStore.save() · one of these runs: CarStore, ItemStore, OrderStore
        Caller.mine() → CarStore.save() · one of these runs: CarStore, ItemStore, OrderStore
        Caller.mine() → ItemStore.save() · one of these runs: CarStore, ItemStore, OrderStore
        Caller.mine() → OrderStore.save() · one of these runs: CarStore, ItemStore, OrderStore
        Caller.far(Store) → CarStore.save() · one of these runs: CarStore, ItemStore
        Caller.far(Store) → ItemStore.save() · one of these runs: CarStore, ItemStore
        """,
        code(
            """
            class Item { } class Car extends Item { } class Order { }
            interface Store<T> { void save(); }
            class ItemStore<T extends Item> implements Store<T> { public void save() { int a = 1; } }
            class CarStore implements Store<Car> { public void save() { int a = 2; } }
            class OrderStore implements Store<Order> { public void save() { int a = 3; } }
            class Caller<A, B extends A> {
                Store<B> mine;
                <T, J extends T> void any(Store<J> store) { store.save(); }
                <T extends Item, J extends T> void items(Store<J> store) { store.save(); }
                <T, J extends T> void below(Store<? extends J> store) { store.save(); }
                <T, J extends T> void above(Store<? super J> store) { store.save(); }
                <T extends Item, J extends T, K extends J> void far(Store<K> store) { store.save(); }
                void mine() { mine.save(); }
            }
            """,
        ),
    )

    /** An array is no number, but it is Serializable, and `? super byte[]` can be one. */
    fun testABoundLeavesOutArrays() = assertSteps(
        """
        Caller.numbers() → IntStore.save()
        Caller.sent() → BytesStore.save() · one of these runs: BytesStore, IntStore
        Caller.sent() → IntStore.save() · one of these runs: BytesStore, IntStore
        Caller.above() → BytesStore.save()
        Caller.below() → BytesStore.save()
        Caller.orders() → OrderStore.save()
        """,
        code(
            """
            class Order { }
            interface Store<T> { void save(); }
            class IntStore implements Store<Integer> { public void save() { int a = 1; } }
            class BytesStore implements Store<byte[]> { public void save() { int a = 2; } }
            class OrderStore implements Store<Order> { public void save() { int a = 3; } }
            class Caller {
                Store<? extends Number> numbers; Store<? extends java.io.Serializable> sent; Store<? super byte[]> above; Store<? extends byte[]> below; Store<? super Order> orders;
                void numbers() { numbers.save(); }
                void sent() { sent.save(); }
                void above() { above.save(); }
                void below() { below.save(); }
                void orders() { orders.save(); }
            }
            """,
        ),
    )

    /** Code that leaves the brackets out can keep an `ItemStore<T extends Item>` as a store of any thing. An order is no thing. */
    fun testABoundCountsLessWhereTheBracketsAreLeftOut() = assertSteps(
        "Caller.things() → ItemStore.save()",
        code(
            """
            class Thing { } class Item extends Thing { } class Order { }
            interface Store<T> { void save(); }
            class ItemStore<T extends Item> implements Store<T> { public void save() { int a = 1; } }
            class OrderStore<T extends Order> implements Store<T> { public void save() { int a = 2; } }
            class Caller { Store<Thing> things; Caller(Store any) { things = any; } void things() { things.save(); } }
            """,
        ),
    )

    private fun machines(more: String = "") = code(
        """
        class Order { } class Host { } class Bill { }
        interface Listener<V> { void changed(V it); }
        class Audit { static void log() { int a = 1; } }
        class OrderListener implements Listener<Order> { public void changed(Order it) { Audit.log(); } }
        class HostListener implements Listener<Host> { public void changed(Host it) { Audit.log(); } }
        interface Mover<V> { void move(V it); }
        class Machine<V> implements Mover<V> {
            private final List<Listener<V>> listeners = new ArrayList<>();
            public void move(V it) { tell(it); }
            private void tell(V it) { for (Listener<V> one : listeners) one.changed(it); }
        }
        class Pool<P> { Machine<P> machine; void all(P it) { machine.move(it); } }
        @RestController class Api {
            Machine<Order> orders = new Machine<>(); Mover<Host> hosts; Machine<Bill> bills; Machine<?> some; Pool<Order> pool;
            @PostMapping("/orders") void orders() { orders.move(null); }
            @PostMapping("/hosts") void hosts() { hosts.move(null); }
            @PostMapping("/bills") void bills() { bills.move(null); }
            @PostMapping("/some") void some() { some.move(null); }
            @PostMapping("/pool") void pool() { pool.all(null); }
            @PostMapping("/new") void made() { new Machine<Host>().move(null); }
            Class<?> kind() { return Machine.class; }
            boolean is(Object it) { return it instanceof Machine; }
        }
        $more
        """,
    )

    /**
     * Seen on cloudstack #14270 by reading a long flow: a machine for data centres was said to tell the listener of another kind of machine.
     * What stands in the brackets belongs to the one object, as its class does.
     */
    fun testTheBracketsOfOneObjectGoAlongTheWay() {
        val file = machines()
        val orders = listOf("POST /orders: Api.orders → Machine.move → Machine.tell → OrderListener.changed", "POST /pool: Api.pool → Pool.all → Machine.move → Machine.tell → OrderListener.changed")
        val some = "POST /some: Api.some → Machine.move → Machine.tell → "
        assertEquals((orders + "${some}OrderListener.changed").sorted(), up(file, "OrderListener.changed"))
        assertEquals((orders + "${some}OrderListener.changed").sorted(), ways(file, "OrderListener.changed"))
        val hosts = listOf("POST /hosts: Api.hosts → Machine.move → Machine.tell → HostListener.changed", "POST /new: Api.made → Machine.move → Machine.tell → HostListener.changed")
        assertEquals((hosts + "${some}HostListener.changed").sorted(), up(file, "HostListener.changed"))
        assertEquals((hosts + "${some}HostListener.changed").sorted(), ways(file, "HostListener.changed"))
        fun runs(listener: String, before: String = "") = "${before}Machine.move\n$before  Machine.tell\n$before    [for each one in listeners]\n$before      $listener.changed" + if (listener == "Listener") "" else "\n$before        Audit.log"
        assertRuns(runs("OrderListener"), file, "Api.orders")
        assertRuns(runs("HostListener"), file, "Api.hosts")
        assertRuns("Pool.all\n" + runs("OrderListener", "  "), file, "Api.pool")
        // Nothing of the project listens to bills: what is declared stays
        assertRuns(runs("Listener"), file, "Api.bills")
    }

    /** Two machines of one class are two objects: below a change both share, neither hides the other. And one method that moves both tells both listeners. */
    fun testTwoObjectsOfOneClassWithOtherBrackets() {
        val file = machines("@RestController class Two { Machine<Order> a; Machine<Host> b; @PostMapping(\"/two\") void two() { a.move(null); b.move(null); } }")
        val from = { ways: List<String> -> ways.map { it.substringAfter("POST ").substringBefore(":") + " " + it.split(" → ").let { way -> way[way.size - 2] }.substringBefore("Listener") } }
        assertEquals(listOf("/hosts Host", "/new Host", "/orders Order", "/pool Order", "/some Host", "/some Order", "/two Host", "/two Order"), from(ways(file, "Audit.log")).sorted())
        assertEquals(listOf("/hosts", "/new", "/orders", "/pool", "/some", "/two"), from(up(file, "Audit.log")).map { it.substringBefore(' ') }.sorted())
        fun below(nodes: List<CalleeNode>): Set<String> = nodes.flatMapTo(sortedSetOf()) { below(it.callees) + it.method.display }
        assertEquals("both", listOf("Audit.log", "HostListener.changed", "Machine.move", "Machine.tell", "OrderListener.changed"), below(CallGraphBuilder(project, GraphLimits(calleeDepth = 5)).calleesDown(method(file, "Two.two"))).toList())
    }

    /** A cast says what somebody thinks it is, so there every listener stays. A test's raw machine says nothing about main code. */
    fun testACastSaysNothingAboutTheBrackets() {
        code("import org.junit.Test;\nclass MachineTest { @Test public void move() { shop.Machine raw = new shop.Machine(); } }", "shop/MachineTest.java")
        val file = machines(
            """
            @RestController class Cast { @PostMapping("/cast") void cast(Object any) { ((Machine<Order>) any).move(null); } }
            class Casting<P> { void cast(Object any) { ((Machine<P>) any).move(null); } }
            class OrderCasting extends Casting<Order> { }
            @RestController class Casts {
                Casting<Bill> casting; OrderCasting child;
                @PostMapping("/cast/held") void held() { casting.cast(null); }
                @PostMapping("/cast/child") void child() { child.cast(null); }
            }
            """,
        )
        for (walk in listOf(::up, ::ways)) {
            assertEquals(listOf("/cast", "/cast/child", "/cast/held", "/hosts", "/new", "/some"), requests(walk(file, "HostListener.changed")).sorted())
        }
    }

    /** The brackets of a child say what its parent's code holds, though the child has no code of its own. */
    fun testAChildsBracketsSayWhatItsParentHolds() {
        val file = machines("class Child<W> extends Machine<W> { } @RestController class Children { Child<Order> child; @PostMapping(\"/child\") void child() { child.move(null); } }")
        for (walk in listOf(::up, ::ways)) {
            assertEquals(listOf("/hosts", "/new", "/some"), requests(walk(file, "HostListener.changed")).sorted())
            assertEquals(listOf("/child", "/orders", "/pool", "/some"), requests(walk(file, "OrderListener.changed")).sorted())
        }
    }

    /** A class that only has a `J job` of its `J extends Job`, and no list of anything of J. */
    fun testItsOwnTypeAloneSaysWhichJobRuns() {
        val file = code(
            """
            interface Job { void run(); }
            class Mail implements Job { public void run() { int a = 1; } }
            class Print implements Job { public void run() { int a = 2; } }
            class Starter<J extends Job> { J job; void start() { job.run(); } }
            @RestController class Api {
                Starter<Mail> mails; Starter<Print> prints;
                @PostMapping("/mail") void mail() { mails.start(); }
                @PostMapping("/print") void print() { prints.start(); }
            }
            """,
        )
        for (walk in listOf(::up, ::ways)) {
            assertEquals(listOf("/mail"), requests(walk(file, "Mail.run")))
            assertEquals(listOf("/print"), requests(walk(file, "Print.run")))
        }
        assertRuns("Starter.start\n  Mail.run", file, "Api.mail")
        assertRuns("Starter.start\n  Print.run", file, "Api.print")
    }

    /** `new Machine()` without brackets can hold anything, and Java lets it be kept as a `Machine<Order>`: then nothing is known. */
    fun testAClassMadeWithoutBracketsKeepsEveryVersion() {
        val file = machines("class Old { Machine<Order> all() { return new Machine(); } }")
        assertEquals(listOf("/bills", "/hosts", "/new", "/orders", "/pool", "/some"), up(file, "HostListener.changed").map { it.substringAfter("POST ").substringBefore(":") })
    }

    /** The same where the class calls its own `T`, and where what it holds can be wider or narrower than that. */
    fun testTheBracketsOfOneObjectSayWhatItsOwnTypeIs() {
        val file = code(
            """
            interface Job { void run(); }
            class Mail implements Job { public void run() { int a = 1; } }
            class Print implements Job { public void run() { int a = 2; } }
            class Letter extends Print { public void run() { int a = 3; } }
            interface Sink<T> { void take(T it); }
            class JobSink implements Sink<Job> { public void take(Job it) { int a = 4; } }
            class MailSink implements Sink<Mail> { public void take(Mail it) { int a = 5; } }
            class LetterSink implements Sink<Letter> { public void take(Letter it) { int a = 6; } }
            class Runner<J extends Job> { J job; Sink<? super J> sink; Sink<? extends J> some; void go() { job.run(); } void put() { sink.take(job); } void any() { some.take(null); } }
            @RestController class Api {
                Runner<Mail> mails = new Runner<>(); Runner<Print> prints = new Runner<>();
                @PostMapping("/mail") void mail() { mails.go(); mails.put(); mails.any(); }
                @PostMapping("/print") void print() { prints.go(); prints.put(); prints.any(); }
            }
            """,
        )
        fun short(way: String) = "${way.substringAfter("POST ").substringBefore(":")} ${way.split(" → ")[1].substringAfter('.')}"
        // Flows shows one way from each entry point, "How work gets here" all of them
        fun from(name: String) = ways(file, name).map(::short).also { all -> assertEquals(name, all.map { it.substringBefore(' ') }.distinct(), up(file, name).map { short(it).substringBefore(' ') }) }
        assertEquals(listOf("/mail go"), from("Mail.run"))
        assertEquals(listOf("/print go"), from("Print.run"))
        assertEquals(listOf("/print go"), from("Letter.run"))
        assertEquals("a sink of jobs takes both", listOf("/mail put", "/print put"), from("JobSink.take"))
        assertEquals("a Mail is what it needs", listOf("/mail any", "/mail put"), from("MailSink.take"))
        assertEquals("only as `? extends Print`", listOf("/print any"), from("LetterSink.take"))
    }

    private fun requests(ways: List<String>) = ways.map { it.substringAfter("POST ").substringBefore(":") }.distinct()

    /** Every service has a `Machine<T>`, and an OrderService says what T is: its machine is none of hosts (found with random programs that are run). */
    fun testTheCallersClassSaysWhatItsMachineHolds() {
        val file = machines(
            """
            abstract class Service<T> { Machine<T> machine; void go(T it) { machine.move(it); } }
            class OrderService extends Service<Order> { }
            class HostService extends Service<Host> { }
            @RestController class Shop {
                OrderService orders; HostService hosts;
                @PostMapping("/service/orders") void orders() { orders.go(null); }
                @PostMapping("/service/hosts") void hosts() { hosts.go(null); }
            }
            """,
        )
        for (walk in listOf(::up, ::ways)) {
            assertEquals(listOf("/hosts", "/new", "/service/hosts", "/some"), requests(walk(file, "HostListener.changed")).sorted())
            assertEquals(listOf("/orders", "/pool", "/service/orders", "/some"), requests(walk(file, "OrderListener.changed")).sorted())
        }
    }

    /** The same for a method that Java's own Consumer declares, on an object of which only its one child says what it holds. */
    fun testTheBracketsGoAlongACallOfALibrarysMethod() {
        val file = code(
            """
            class Order { } class Host { }
            interface Sink<T> extends Consumer<T> { }
            class OrderSink implements Sink<Order> { public void accept(Order it) { int a = 1; } }
            class HostSink implements Sink<Host> { public void accept(Host it) { int a = 2; } }
            interface Pipe<T> extends Consumer<T> { }
            class Relay<T> implements Pipe<T> { Sink<T> next; public void accept(T it) { next.accept(it); } }
            abstract class Holder<T> { Pipe<T> pipe; void push(T it) { pipe.accept(it); } }
            class OrderHolder extends Holder<Order> { }
            @RestController class Api { OrderHolder orders; @PostMapping("/orders") void orders() { orders.push(null); } }
            """,
        )
        assertRuns("Holder.push\n  Relay.accept\n    OrderSink.accept", file, "Api.orders")
        for (walk in listOf(::up, ::ways)) {
            assertEquals(listOf("/orders"), requests(walk(file, "OrderSink.accept")))
            assertEquals(emptyList<String>(), walk(file, "HostSink.accept"))
        }
    }

    /** `Machine<? extends Order>` isn't `Machine<?>`: whatever it holds is an order. So is what a method's own `M extends Order` stands for. */
    fun testABoundInTheBracketsOfOneObject() {
        val file = machines(
            """
            class Big extends Order { }
            class BigListener implements Listener<Big> { public void changed(Big it) { Audit.log(); } }
            class AnyListener implements Listener<Object> { public void changed(Object it) { Audit.log(); } }
            @RestController class Bounds {
                Machine<? extends Order> below; Machine<? super Order> above;
                @PostMapping("/below") void below() { below.move(null); }
                @PostMapping("/above") void above() { above.move(null); }
                @PostMapping("/own") <M extends Order> void own(Machine<M> own) { own.move(null); }
            }
            """,
        )
        val bounds = setOf("/below", "/above", "/own")
        for (walk in listOf(::up, ::ways)) {
            fun from(name: String) = requests(walk(file, "$name.changed")).filter(bounds::contains).sorted()
            assertEquals(listOf("/above", "/below", "/own"), from("OrderListener"))
            assertEquals("an order can be a big one", listOf("/below", "/own"), from("BigListener"))
            assertEquals("above an order there is only Object", listOf("/above"), from("AnyListener"))
            assertEquals(emptyList<String>(), from("HostListener"))
        }
        val steps = CallGraphBuilder(project, GraphLimits(calleeDepth = 3))
        fun told(name: String) = steps.calleesDown(method(file, name)).single().callees.single().callees.map { it.method.display }
        assertEquals(listOf("BigListener.changed", "OrderListener.changed"), told("Bounds.below"))
        assertEquals(listOf("BigListener.changed", "OrderListener.changed"), told("Bounds.own"))
        assertEquals(listOf("AnyListener.changed", "OrderListener.changed"), told("Bounds.above"))
    }

    /** What a `? super J` can be isn't known when J itself is only some kind of Print: a sink of letters can be there. */
    fun testABoundTurnedRoundLeavesNothingOut() {
        val file = code(
            """
            interface Job { void run(); }
            class Mail implements Job { public void run() { int a = 1; } }
            class Print implements Job { public void run() { int a = 2; } }
            class Letter extends Print { public void run() { int a = 3; } }
            interface Sink<T> { void take(T it); }
            class MailSink implements Sink<Mail> { public void take(Mail it) { int a = 4; } }
            class LetterSink implements Sink<Letter> { public void take(Letter it) { int a = 5; } }
            class Runner<J extends Job> { J job; Sink<? super J> sink; Sink<? extends J> some; void go() { job.run(); } void put() { sink.take(job); } void any() { some.take(null); } }
            @RestController class Api {
                Runner<? extends Print> below; Runner<? super Letter> above;
                @PostMapping("/go") void go() { below.go(); }
                @PostMapping("/put") void put() { below.put(); }
                @PostMapping("/any") void any() { below.any(); }
                @PostMapping("/above/go") void aboveGo() { above.go(); }
                @PostMapping("/above/any") void aboveAny() { above.any(); }
            }
            """,
        )
        for (walk in listOf(::up, ::ways)) {
            assertEquals("a Print runs, no Mail", listOf("/above/go", "/go"), requests(walk(file, "Print.run")).sorted())
            assertEquals("above a Letter there can be a Job, and it can be a Mail", listOf("/above/go"), requests(walk(file, "Mail.run")))
            assertEquals("J can be a Letter", listOf("/above/any", "/any", "/put"), requests(walk(file, "LetterSink.take")).sorted())
            assertTrue("J isn't a Mail", "/any" !in requests(walk(file, "MailSink.take")))
        }
        fun takes(name: String) = CallGraphBuilder(project, GraphLimits(calleeDepth = 2)).calleesDown(method(file, name)).single().callees.map { it.method.display }.sorted()
        assertTrue("J can be a Letter", "LetterSink.take" in takes("Api.put"))
        assertEquals("only as `? extends Print`", listOf("LetterSink.take"), takes("Api.any"))
    }

    /** A `Runner<? super Letter>` can run any job, also when it is Java's own Runnable that declares `run`. */
    fun testABoundFromBelowLeavesEveryJobIn() {
        val file = code(
            """
            interface Job extends Runnable { }
            class Mail implements Job { public void run() { int a = 1; } }
            class Letter implements Job { public void run() { int a = 2; } }
            class Runner<J extends Job> { J job; void go() { job.run(); } }
            @RestController class Api { Runner<? super Letter> above; @PostMapping("/above") void above() { above.go(); } }
            """,
        )
        assertEquals(listOf("Letter.run", "Mail.run"), CallGraphBuilder(project, GraphLimits(calleeDepth = 2)).calleesDown(method(file, "Api.above")).single().callees.map { it.method.display }.sorted())
        for (walk in listOf(::up, ::ways)) for (name in listOf("Letter.run", "Mail.run")) assertEquals(name, listOf("/above"), requests(walk(file, name)))
    }

    /** Where [name] is reached from by both walks up, and what the endpoints of [prefix] reach going down, "Flow from here" included. */
    private fun assertOnlyFrom(prefix: String, endpoints: List<String>, file: PsiElement, name: String) {
        for (walk in listOf(::up, ::ways)) assertEquals(name, endpoints.map { "$prefix/$it" }.sorted(), requests(walk(file, name)).sorted())
        val others = name.substringAfter('.')
        for (endpoint in endpoints) {
            val from = method(file, "Api." + prefix.drop(1) + endpoint.replaceFirstChar(Char::uppercase))
            fun below(nodes: List<CalleeNode>): Set<String> = nodes.flatMapTo(sortedSetOf()) { below(it.callees) + it.method.display }
            assertEquals("down from $endpoint", listOf(name), below(CallGraphBuilder(project, GraphLimits(calleeDepth = 7)).calleesDown(from)).filter { it.endsWith(".$others") })
            assertEquals("Flow from $endpoint", listOf(name), lines(CallSequenceBuilder(project, 7).build(from).events).map(String::trim).filter { it.endsWith(".$others") }.distinct())
        }
    }

    /** `/a/<name>` calls it on an `A a`, `/b/<name>` on a `B b`. */
    private fun endpoints(names: List<String>, a: String, b: String) = "@RestController class Api { $a a; $b b;\n" + names.joinToString("\n") { name ->
        listOf("a", "b").joinToString(" ") { "@PostMapping(\"/$it/$name\") void $it${name.replaceFirstChar(Char::uppercase)}() { $it.$name(); }" }
    } + "\n}"

    /**
     * The code of an inner class works on the object around it: what an A starts that way ends at A's own `work()`, never at B's. The object
     * around was forgotten, however the inner class is written, only not in an anonymous one that is handed to a library.
     */
    fun testTheObjectAroundAnInnerClassGoesAlong() {
        val names = listOf("inner", "local", "made", "named", "deep", "further", "back", "created", "child", "sibling", "within", "library")
        val file = code(
            """
            abstract class Job { void go() { run(); } abstract void run(); }
            abstract class Task { void start() { now(); } abstract void now(); }
            abstract class Base {
                Executor pool;
                abstract void work();
                void mid() { work(); }
                void inner() { new Inner().call(); }
                void local() { class Local { void call() { work(); } } new Local().call(); }
                void made() { new Job() { void run() { work(); } }.go(); }
                void named() { new Job() { void run() { Base.this.work(); } }.go(); }
                void deep() { new Inner().deep(); }
                void further() { new Inner().further(); }
                void back() { new Job() { void run() { mid(); } }.go(); }
                void created() { new Creating(); }
                void child() { new Child().call(); }
                void sibling() { new Sibling().call(); }
                void within() { new Job() { void run() { new Task() { void now() { work(); } }.start(); } }.go(); }
                void library() { pool.execute(new Runnable() { public void run() { work(); } }); }
                class Inner {
                    void call() { work(); }
                    void further() { call(); }
                    void deep() { new Job() { void run() { work(); } }.go(); }
                }
                class Creating { Creating() { work(); } }
                class Child extends Inner { void call() { super.call(); } }
                class Sibling { void call() { new Inner().call(); } }
            }
            class A extends Base { void work() { int a = 1; } }
            class B extends Base { void work() { int a = 2; } }
            ${endpoints(names, "A", "B")}
            """,
        )
        assertOnlyFrom("/a", names, file, "A.work")
        assertOnlyFrom("/b", names, file, "B.work")
    }

    /** One inner class, and the objects around it are two: a way through an A doesn't stand for the one through a B. */
    fun testTheSameInnerClassInTwoObjects() {
        val file = code(
            """
            class Audit { static void log() { int a = 1; } }
            abstract class Base { abstract void work(); void start() { new Inner().call(); } class Inner { void call() { work(); } } }
            class A extends Base { void work() { Audit.log(); } }
            class B extends Base { void work() { Audit.log(); } }
            ${endpoints(listOf("start"), "A", "B")}
            """,
        )
        for (walk in listOf(::up, ::ways)) assertEquals(listOf("/a/start", "/b/start"), requests(walk(file, "Audit.log")).sorted())
    }

    /** Two calls of an inner class can each ask for another object around it: an A runs the first, an A or a B the second, a C neither. */
    fun testTwoCallsOfAnInnerClassAskForMoreThanOneObject() {
        val file = code(
            """
            abstract class Root { abstract void hook(); void common() { hook(); } }
            abstract class Base extends Root { void start() { new Inner().call(); } class Inner { void call() { common(); Base.super.common(); } } }
            abstract class Middle extends Base { void hook() { int a = 1; } }
            class A extends Middle { }
            class B extends Middle { void common() { int a = 2; } }
            class C extends Base { void hook() { int a = 3; } }
            interface Listener<V> { void changed(V it); }
            class TextListener implements Listener<String> { public void changed(String it) { int a = 4; } }
            class DateListener implements Listener<Date> { public void changed(Date it) { int a = 5; } }
            class Machine<X, Y> { Listener<X> x; Listener<Y> y; void go() { new Inner().call(); } class Inner { void call() { x.changed(null); y.changed(null); } } }
            @RestController class Api {
                A a; B b; C c; Machine<String, Date> one; Machine<Date, String> two;
                @PostMapping("/a") void a() { a.start(); }
                @PostMapping("/b") void b() { b.start(); }
                @PostMapping("/c") void c() { c.start(); }
                @PostMapping("/one") void one() { one.go(); }
                @PostMapping("/two") void two() { two.go(); }
            }
            """,
        )
        for (walk in listOf(::up, ::ways)) {
            assertEquals(listOf("/a", "/b"), requests(walk(file, "Middle.hook")).sorted())
            assertEquals(listOf("/c"), requests(walk(file, "C.hook")))
            assertEquals(listOf("/one", "/two"), requests(walk(file, "TextListener.changed")).sorted())
            assertEquals(listOf("/one", "/two"), requests(walk(file, "DateListener.changed")).sorted())
        }
    }

    /** An A that makes the inner class of its parent is the object around it, also when nothing else is known of it (found with random programs that are run). */
    fun testAChildMakesTheInnerClassOfItsParent() {
        val file = code(
            """
            abstract class Base { abstract void work(); class Inner { void call() { work(); } } }
            class A extends Base { void work() { int a = 1; } void start() { new Inner().call(); } }
            class B extends Base { void work() { int a = 2; } void start() { new Inner().call(); } }
            ${endpoints(listOf("start"), "A", "B")}
            """,
        )
        assertOnlyFrom("/a", listOf("start"), file, "A.work")
        assertOnlyFrom("/b", listOf("start"), file, "B.work")
        assertRuns("Inner.call\n  A.work", file, "A.start")
    }

    /** What a child inherits from another inner class works on the object around both, two classes further out. */
    fun testAnInnerClassInheritsFromOneFurtherOut() {
        val file = code(
            """
            abstract class Base {
                abstract void work();
                class Parent { void go() { work(); } }
                class Middle { class Child extends Parent { } void begin() { new Child().go(); } }
            }
            class A extends Base { void work() { int a = 1; } void start() { new Middle().begin(); } }
            class B extends Base { void work() { int a = 2; } void start() { new Middle().begin(); } }
            @RestController class Api {
                A a; B b;
                @PostMapping("/A") void a() { a.start(); }
                @PostMapping("/B") void b() { b.start(); }
            }
            """,
        )
        assertRuns("Middle.begin\n  Parent.go\n    A.work", file, "A.start")
        assertRuns("Middle.begin\n  Parent.go\n    B.work", file, "B.start")
        for (walk in listOf(::up, ::ways)) for (name in listOf("A", "B")) assertEquals(name, listOf("/$name"), requests(walk(file, "$name.work")))
    }

    fun testTheSameClassWithOtherBracketsGoesRound() {
        val file = code(
            """
            interface Listener<T> { void changed(T now); }
            class TextListener implements Listener<String> { public void changed(String now) { } }
            class DateListener implements Listener<Date> { public void changed(Date now) { } }
            class Nest<T> { Listener<T> one; Nest<List<T>> next; void dig() { one.changed(null); next.dig(); } void other() { one.changed(null); new Nest<Date>().other(); } }
            class Web { void run() { new Nest<String>().dig(); } void go() { new Nest<String>().other(); } }
            """,
        )
        assertRuns("Nest.dig\n  TextListener.changed\n  Nest.dig (again)", file, "Web.run")
        assertRuns("Nest.other\n  TextListener.changed\n  Nest.other (again)", file, "Web.go")
    }

    /** Kept in a field or made on another object, an inner object can be anybody's: then every version stays. */
    fun testAnInnerObjectOfAnotherOneCanBeAnybodys() {
        val file = code(
            """
            abstract class Base {
                Inner kept; Base other;
                abstract void work();
                void field() { kept.call(); }
                void foreign() { other.new Inner().call(); }
                static void still(Base one) { new Object() { void call() { one.work(); } }.call(); }
                void fixed() { still(other); }
                class Inner { void call() { work(); } }
            }
            class A extends Base { void work() { int a = 1; } }
            class B extends Base { void work() { int a = 2; } }
            ${endpoints(listOf("field", "foreign", "fixed"), "A", "B")}
            """,
        )
        val all = listOf("/a/field", "/a/fixed", "/a/foreign", "/b/field", "/b/fixed", "/b/foreign")
        for (walk in listOf(::up, ::ways)) for (name in listOf("A.work", "B.work")) assertEquals(name, all, requests(walk(file, name)).sorted())
        for (from in listOf("Api.aField", "Api.aForeign", "Api.aFixed"))
            assertEquals(from, listOf("A.work", "B.work"), lines(CallSequenceBuilder(project, 7).build(method(file, from)).events).map(String::trim).filter { it.endsWith(".work") }.distinct().sorted())
    }

    /** An inner class of a `Machine<V>` calls the listeners of that machine; V can also stand deeper in the type, and a constructor has brackets too. */
    fun testTheBracketsOfTheObjectAroundGoAlong() {
        val names = listOf("inner", "own", "made", "list", "array")
        val file = code(
            """
            class Order { } class Host { }
            interface Listener<V> { void changed(V it); }
            abstract class Job { void go() { run(); } abstract void run(); }
            class Machine<V> {
                Listener<V> one; Listener<List<V>> lists; Listener<V[]> arrays;
                void inner() { new Inner().call(); }
                void own() { new Inner().own(); }
                void made() { new Job() { void run() { one.changed(null); } }.go(); }
                void list() { lists.changed(null); }
                void array() { arrays.changed(null); }
                class Inner { Listener<V> mine; void call() { one.changed(null); } void own() { mine.changed(null); } }
            }
            class OrderListener implements Listener<Order> { public void changed(Order it) { int a = 1; } }
            class HostListener implements Listener<Host> { public void changed(Host it) { int a = 2; } }
            class OrderLists implements Listener<List<Order>> { public void changed(List<Order> it) { int a = 3; } }
            class HostLists implements Listener<List<Host>> { public void changed(List<Host> it) { int a = 4; } }
            class OrderArrays implements Listener<Order[]> { public void changed(Order[] it) { int a = 5; } }
            class HostArrays implements Listener<Host[]> { public void changed(Host[] it) { int a = 6; } }
            ${endpoints(names, "Machine<Order>", "Machine<Host>")}
            """,
        )
        assertOnlyFrom("/a", listOf("inner", "own", "made"), file, "OrderListener.changed")
        assertOnlyFrom("/b", listOf("inner", "own", "made"), file, "HostListener.changed")
        assertOnlyFrom("/a", listOf("list"), file, "OrderLists.changed")
        assertOnlyFrom("/b", listOf("list"), file, "HostLists.changed")
        assertOnlyFrom("/a", listOf("array"), file, "OrderArrays.changed")
        assertOnlyFrom("/b", listOf("array"), file, "HostArrays.changed")
    }

    /** V only stands deeper in the type of the listeners, or in an array: that asks for it as well. */
    fun testBracketsThatOnlyStandDeeperInAType() {
        val names = listOf("list", "array")
        val file = code(
            """
            class Order { } class Host { }
            interface Listener<V> { void changed(V it); }
            class OrderLists implements Listener<List<Order>> { public void changed(List<Order> it) { int a = 1; } }
            class HostLists implements Listener<List<Host>> { public void changed(List<Host> it) { int a = 2; } }
            class OrderArrays implements Listener<Order[]> { public void changed(Order[] it) { int a = 3; } }
            class HostArrays implements Listener<Host[]> { public void changed(Host[] it) { int a = 4; } }
            class Lists<V> { Listener<List<V>> lists; void go() { lists.changed(null); } }
            class Arrays<V> { Listener<V[]> arrays; void go() { arrays.changed(null); } }
            class Both<V> { Lists<V> lists; Arrays<V> arrays; void list() { lists.go(); } void array() { arrays.go(); } }
            ${endpoints(names, "Both<Order>", "Both<Host>")}
            """,
        )
        assertOnlyFrom("/a", listOf("list"), file, "OrderLists.changed")
        assertOnlyFrom("/b", listOf("list"), file, "HostLists.changed")
        assertOnlyFrom("/a", listOf("array"), file, "OrderArrays.changed")
        assertOnlyFrom("/b", listOf("array"), file, "HostArrays.changed")
    }

    /** `class Sheet<A> extends Page<Host>`: a listener of `Sheet<Order>` is one of a page of hosts; that its sheet is one of orders says nothing of the page. */
    fun testTheBracketsOfAChildAreNotThoseOfItsParent() {
        val file = code(
            """
            class Order { } class Host { }
            interface Listener<X> { void changed(X it); }
            class Page<X> { } class Sheet<A> extends Page<Host> { }
            class SheetListener implements Listener<Sheet<Order>> { public void changed(Sheet<Order> it) { int a = 1; } }
            class OrderListener implements Listener<Page<Order>> { public void changed(Page<Order> it) { int a = 2; } }
            class Machine<V> { Listener<? extends Page<V>> listener; void go() { listener.changed(null); } }
            ${endpoints(listOf("go"), "Machine<Order>", "Machine<Host>")}
            """,
        )
        assertOnlyFrom("/b", listOf("go"), file, "SheetListener.changed")
        assertOnlyFrom("/a", listOf("go"), file, "OrderListener.changed")
    }

    /** An inner class inside an anonymous one that a library runs: the machine is two objects further out. */
    fun testAnInnerClassInsideAnAnonymousOne() {
        val names = listOf("handed", "run")
        val file = code(
            """
            class Order { } class Host { }
            interface Listener<V> { void changed(V it); }
            class OrderListener implements Listener<Order> { public void changed(Order it) { int a = 1; } }
            class HostListener implements Listener<Host> { public void changed(Host it) { int a = 2; } }
            abstract class Job { void go() { run(); } abstract void run(); }
            class Machine<V> {
                Listener<V> listener; Executor pool;
                void handed() { pool.execute(new Runnable() { class Inner { void call() { listener.changed(null); } } public void run() { new Inner().call(); } }); }
                void run() { new Job() { class Inner { void call() { listener.changed(null); } } void run() { new Inner().call(); } }.go(); }
            }
            ${endpoints(names, "Machine<Order>", "Machine<Host>")}
            """,
        )
        assertOnlyFrom("/a", names, file, "OrderListener.changed")
        assertOnlyFrom("/b", names, file, "HostListener.changed")
    }

    /** Two objects around an inner one: the nearest says which class it is, a Special, and not only that it stands in an A. */
    fun testTheNearestObjectAroundAnInnerClassSaysMost() {
        val file = code(
            """
            abstract class Base {
                abstract void work();
                class Middle { void run() { } void step() { run(); } void begin() { new Child().call(); } class Child { void call() { step(); } } }
                class Special extends Middle { void run() { work(); } }
            }
            class A extends Base { void work() { int a = 1; } void plain() { new Middle().begin(); } void special() { new Special().begin(); } }
            class B extends Base { void work() { int a = 2; } }
            @RestController class Api {
                A a;
                @PostMapping("/plain") void plain() { a.plain(); }
                @PostMapping("/special") void special() { a.special(); }
            }
            """,
        )
        for (walk in listOf(::up, ::ways)) assertEquals(listOf("/special"), requests(walk(file, "A.work")))
    }

    /** Handlers whose brackets have a limit with T in them; an [a] is a Base of orders, a [b] one of hosts. */
    private fun assertHandlersOfABound(a: String, b: String) {
        val names = listOf("wider", "narrower", "each", "deep", "nested", "again", "stream", "supplied", "handed", "local", "both", "rows")
        val file = code(
            """
            class Order { } class Host { }
            interface Handler<X> { void handle(X it); }
            interface Keeper<X> { Handler<X> one(); Handler<? extends X> any(); Pair<String, List<X>> pair(); Pair<String, X[]> rows(); }
            interface Pair<X, Y> { void swap(); }
            class OrderHandler implements Handler<Order> { public void handle(Order it) { int a = 1; } }
            class HostHandler implements Handler<Host> { public void handle(Host it) { int a = 2; } }
            class OrderPair implements Pair<String, List<Order>> { public void swap() { int a = 3; } }
            class HostPair implements Pair<String, List<Host>> { public void swap() { int a = 4; } }
            class OrderRows implements Pair<String, Order[]> { public void swap() { int a = 5; } }
            class HostRows implements Pair<String, Host[]> { public void swap() { int a = 6; } }
            class Base<T> {
                Handler<? super T> wide; Handler<? extends T> narrow; Supplier<? extends Handler<? super T>> from; List<Handler<? super T>> all; Map<String, List<Handler<? extends T>>> deep; Keeper<? extends T> keeper;
                void wider() { wide.handle(null); }
                void narrower() { narrow.handle(null); }
                void each() { for (Handler<? super T> one : all) one.handle(null); }
                void deep() { deep.get("a").get(0).handle(null); }
                void nested() { keeper.one().handle(null); }
                void again() { keeper.any().handle(null); }
                void stream() { all.stream().filter(one -> one != null).forEach(one -> one.handle(null)); }
                void supplied() { from.get().handle(null); }
                void handed() { hand(wide); }
                private void hand(Handler<? super T> given) { given.handle(null); }
                void local() { var one = all.get(0); one.handle(null); }
                void both() { keeper.pair().swap(); }
                void rows() { keeper.rows().swap(); }
            }
            class OrderBase extends Base<Order> { }
            class HostBase extends Base<Host> { }
            ${endpoints(names, a, b)}
            """,
        )
        assertOnlyFrom("/a", names - listOf("both", "rows"), file, "OrderHandler.handle")
        assertOnlyFrom("/b", names - listOf("both", "rows"), file, "HostHandler.handle")
        assertOnlyFrom("/a", listOf("both"), file, "OrderPair.swap")
        assertOnlyFrom("/b", listOf("both"), file, "HostPair.swap")
        assertOnlyFrom("/a", listOf("rows"), file, "OrderRows.swap")
        assertOnlyFrom("/b", listOf("rows"), file, "HostRows.swap")
    }

    /** Where a field `Handler<? super T>` is used, Java gives it a type of its own ("captured"); what a child or an object says of T counts there too. */
    fun testWhatAChildSaysOfABoundInItsParent() = assertHandlersOfABound("OrderBase", "HostBase")

    fun testWhatAnObjectSaysOfABoundInItsClass() = assertHandlersOfABound("Base<Order>", "Base<Host>")

    /** A limit in a limit that points the other way says nothing: a `? super X` of some `X extends Order` can be a handler of anything. */
    fun testALimitInALimitThatPointsTheOtherWay() {
        val file = code(
            """
            class Order { } class Big extends Order { }
            interface Handler<X> { void handle(X it); }
            interface Keeper<X> { Handler<? super X> low(); }
            class OrderHandler implements Handler<Order> { public void handle(Order it) { int a = 1; } }
            class BigHandler implements Handler<Big> { public void handle(Big it) { int a = 2; } }
            class AnyHandler implements Handler<Object> { public void handle(Object it) { int a = 3; } }
            class Base<T> { Keeper<? extends T> keeper; void low() { keeper.low().handle(null); } }
            @RestController class Api { Base<Order> base; @PostMapping("/low") void low() { base.low(); } }
            """,
        )
        val all = listOf("AnyHandler.handle", "BigHandler.handle", "OrderHandler.handle")
        assertEquals(all, CallGraphBuilder(project, GraphLimits(calleeDepth = 2)).calleesDown(method(file, "Api.low")).single().callees.map { it.method.display }.filter { it != "Keeper.low" }.sorted())
        for (walk in listOf(::up, ::ways)) for (name in all) assertEquals(name, listOf("/low"), requests(walk(file, name)))
    }

    /** What the last of three objects says goes on to the first: a Relay for `? super Order` is the handler of a machine for `? super Order`. */
    fun testALimitGoesOnToTheNextObject() {
        val file = code(
            """
            class Order { } class Host { }
            interface Listener<X> { void changed(X it); }
            interface Handler<X> { void handle(X it); }
            class OrderListener implements Listener<Order> { public void changed(Order it) { int a = 1; } }
            class HostListener implements Listener<Host> { public void changed(Host it) { int a = 2; } }
            class Relay<T> implements Handler<T> { Listener<? extends T> out; public void handle(T it) { out.changed(null); } }
            class Machine<V> { Handler<V> first; void go() { first.handle(null); } }
            ${endpoints(listOf("go"), "Machine<Order>", "Machine<Host>")}
            """,
        )
        assertOnlyFrom("/a", listOf("go"), file, "OrderListener.changed")
        assertOnlyFrom("/b", listOf("go"), file, "HostListener.changed")
    }

    /** `new Press<>(all.get(0))` with a `List<? extends Order>`: what stands in the brackets there is of Java's making. */
    fun testAnObjectMadeOfSomeOrder() {
        val file = code(
            """
            class Order { } class Host { }
            interface Listener<X> { void changed(X it); }
            class OrderListener implements Listener<Order> { public void changed(Order it) { int a = 1; } }
            class HostListener implements Listener<Host> { public void changed(Host it) { int a = 2; } }
            class Press<V> { Listener<V> out; Press(V first) { } void go() { out.changed(null); } }
            @RestController class Api {
                List<? extends Order> orders;
                @PostMapping("/made") void made() { new Press<>(orders.get(0)).go(); }
            }
            """,
        )
        assertRuns("new Press\nPress.go\n  OrderListener.changed", file, "Api.made")
        for (walk in listOf(::up, ::ways)) {
            assertEquals(listOf("/made"), requests(walk(file, "OrderListener.changed")))
            assertEquals(emptyList<String>(), requests(walk(file, "HostListener.changed")))
        }
    }

    /** A handler of `X extends Master` is in no Base of workers, also when the Base only asks for `? super T`. */
    fun testTheLimitOfAChildSaysWhereItCanBe() {
        val names = listOf("same", "wider")
        val file = code(
            """
            class Master { } class Junior extends Master { } class Worker { }
            interface Handler<X> { void handle(X it); }
            class MasterHandler<X extends Master> implements Handler<X> { public void handle(X it) { int a = 1; } }
            class WorkerHandler implements Handler<Worker> { public void handle(Worker it) { int a = 2; } }
            class Base<T> { Handler<T> one; Handler<? super T> wide; void same() { one.handle(null); } void wider() { wide.handle(null); } }
            ${endpoints(names, "Base<Junior>", "Base<Worker>")}
            """,
        )
        assertOnlyFrom("/a", names, file, "MasterHandler.handle")
        assertOnlyFrom("/b", names, file, "WorkerHandler.handle")
    }

    /** A limit is more than its class: what takes `? super List<Order>` is no handler of `List<Host>`, and what takes some `Order[]` none of `Host[]`. */
    fun testALimitIsComparedWithWhatStandsInIt() {
        val lists = listOf("above", "below", "itself")
        val pages = listOf("page", "someExtend", "someTake")
        val rows = listOf("aboveRows", "belowRows")
        val file = code(
            """
            class Order { } class Host { }
            interface Handler<X> { void handle(X it); }
            class OrderLists implements Handler<List<Order>> { public void handle(List<Order> it) { int a = 1; } }
            class HostLists implements Handler<List<Host>> { public void handle(List<Host> it) { int a = 2; } }
            class OrderRows implements Handler<Order[]> { public void handle(Order[] it) { int a = 3; } }
            class HostRows implements Handler<Host[]> { public void handle(Host[] it) { int a = 4; } }
            class Page<X> { }
            class OrderPages<X extends Order> implements Handler<Page<X>> { public void handle(Page<X> it) { int a = 5; } }
            class HostPages<X extends Host> implements Handler<Page<X>> { public void handle(Page<X> it) { int a = 6; } }
            class Machine<V> { Handler<? super V> out; void go() { out.handle(null); } }
            class Base<T> {
                Handler<? super List<T>> high; Handler<? extends List<T>> low; Handler<? super T[]> highRows; Handler<? extends T[]> lowRows; Machine<List<T>> machine;
                Handler<Page<T>> page; Handler<? extends Page<T>> extend; Handler<? super Page<T>> take;
                void page() { page.handle(null); }
                void someExtend() { extend.handle(null); }
                void someTake() { take.handle(null); }
                void above() { high.handle(null); }
                void below() { low.handle(null); }
                void itself() { machine.go(); }
                void aboveRows() { highRows.handle(null); }
                void belowRows() { lowRows.handle(null); }
            }
            ${endpoints(lists + rows + pages, "Base<Order>", "Base<Host>")}
            """,
        )
        assertOnlyFrom("/a", lists, file, "OrderLists.handle")
        assertOnlyFrom("/b", lists, file, "HostLists.handle")
        assertOnlyFrom("/a", pages, file, "OrderPages.handle")
        assertOnlyFrom("/b", pages, file, "HostPages.handle")
        assertOnlyFrom("/a", rows, file, "OrderRows.handle")
        assertOnlyFrom("/b", rows, file, "HostRows.handle")
    }

    /**
     * `new Copy<OnlineOrder>(new OrderHandler())` is a `Job<Sink<? super OnlineOrder>>`, and Java lets a `Desk<Sink<OnlineOrder>>` hold it. Of the
     * Copy the OrderHandler says only that its V is some order: that says nothing of a `Sink<? super V>`, which needn't be a sink of all orders.
     */
    fun testALimitTurnedRoundInsideAnotherTypeSaysNothing() {
        val file = code(
            """
            class Order { } class OnlineOrder extends Order { }
            interface Sink<T> { }
            interface Handler<T> { void handle(T it); }
            class OrderHandler implements Handler<Order> { public void handle(Order it) { int a = 1; } }
            interface Job<T> { void run(T it); }
            class Copy<V> implements Job<Sink<? super V>> {
                final Handler<? super V> handler; V one;
                Copy(Handler<? super V> handler) { this.handler = handler; }
                public void run(Sink<? super V> it) { handler.handle(one); }
            }
            class Desk<T> { final Job<? super T> job; T sink; Desk(Job<? super T> job) { this.job = job; } void open() { job.run(sink); } }
            @RestController class Web {
                Desk<Sink<OnlineOrder>> desk = new Desk<>(new Copy<OnlineOrder>(new OrderHandler()));
                @GetMapping("/online") void online() { desk.open(); }
            }
            """,
        )
        assertEquals(listOf("GET /online: Web.online → Desk.open → Copy.run → OrderHandler.handle"), up(file, "OrderHandler.handle"))
    }

    /** Of a `Machine<List<T>>` nobody says the T, but it is one of lists: no handler of an order or of an `Order[]` is in it. */
    fun testWhatIsHalfKnownCounts() {
        val file = code(
            """
            class Order { } class Host { } class Page<X> { }
            interface Handler<X> { void handle(X it); }
            class OrderHandler implements Handler<Order> { public void handle(Order it) { int a = 1; } }
            class OrderLists implements Handler<List<Order>> { public void handle(List<Order> it) { int a = 2; } }
            class HostLists implements Handler<List<Host>> { public void handle(List<Host> it) { int a = 3; } }
            class OrderRows implements Handler<Order[]> { public void handle(Order[] it) { int a = 4; } }
            class OrderPages<X extends Order> implements Handler<Page<X>> { public void handle(Page<X> it) { int a = 5; } }
            class HostPages implements Handler<Page<Host>> { public void handle(Page<Host> it) { int a = 6; } }
            class Machine<V> { Handler<V> out; void go() { out.handle(null); } }
            @RestController class Api<T, M extends Page<Host>, N extends List<N>> {
                Machine<List<T>> lists; Machine<? extends List<T>> some; Machine<Page<T>> pages; Machine<M> bound; Machine<N> itself; Machine<T> any;
                @PostMapping("/lists") void lists() { lists.go(); }
                @PostMapping("/some") void some() { some.go(); }
                @PostMapping("/pages") void pages() { pages.go(); }
                @PostMapping("/bound") void bound() { bound.go(); }
                @PostMapping("/itself") void itself() { itself.go(); }
                @PostMapping("/any") void any() { any.go(); }
            }
            """,
        )
        val all = listOf("HostLists", "HostPages", "OrderHandler", "OrderLists", "OrderPages", "OrderRows")
        val expected = mapOf(
            "lists" to listOf("HostLists", "OrderLists"), "some" to listOf("HostLists", "OrderLists"), "pages" to listOf("HostPages", "OrderPages"),
            "bound" to listOf("HostPages"), "itself" to listOf("HostLists", "OrderLists"), "any" to all,
        )
        for ((name, handlers) in expected) {
            val steps = CallGraphBuilder(project, GraphLimits(calleeDepth = 2)).calleesDown(method(file, "Api.$name")).single()
            assertEquals(name, handlers.map { "$it.handle" }, steps.callees.map { it.method.display }.sorted())
        }
        for (walk in listOf(::up, ::ways)) for (one in all) assertEquals(one, expected.filterValues { one in it }.keys.map { "/$it" }.sorted(), requests(walk(file, "$one.handle")).sorted())
    }

    /** A machine of something above some list can hold what takes any object; nothing says that its V is a list. */
    fun testWhatIsAboveAHalfKnownTypeIsNotKnown() {
        val file = code(
            """
            class Order { }
            interface Handler<X> { void handle(X it); }
            class AnyHandler implements Handler<Object> { public void handle(Object it) { int a = 1; } }
            class OrderLists implements Handler<List<Order>> { public void handle(List<Order> it) { int a = 2; } }
            class Machine<V> { Handler<V> out; void go() { out.handle(null); } }
            @RestController class Api<T> { Machine<? super List<T>> wide; @PostMapping("/wide") void wide() { wide.go(); } }
            """,
        )
        val steps = CallGraphBuilder(project, GraphLimits(calleeDepth = 2)).calleesDown(method(file, "Api.wide")).single()
        assertEquals(listOf("AnyHandler.handle", "OrderLists.handle"), steps.callees.map { it.method.display }.sorted())
        for (walk in listOf(::up, ::ways)) for (one in listOf("AnyHandler", "OrderLists")) assertEquals(one, listOf("/wide"), requests(walk(file, "$one.handle")))
    }

    /** Something only known as "an order or narrower", held as `Handler<? extends T>`, says nothing of the T: it is in a `Base<Object>` too. */
    fun testTwoLimitsThatPointTheSameWaySayNothing() {
        val file = code(
            """
            class Thing { } class Order extends Thing { } class Big extends Order { }
            interface Tool<X> { void use(X it); }
            class OrderTool implements Tool<Order> { public void use(Order it) { int a = 1; } }
            class BigTool implements Tool<Big> { public void use(Big it) { int a = 2; } }
            interface Handler<X> { void handle(X it); }
            class Passing<X> implements Handler<X> { Tool<? super X> tool; public void handle(X it) { tool.use(it); } }
            class Other implements Handler<Big> { public void handle(Big it) { int a = 3; } }
            class Base<T> { Handler<? extends T> handler; void go() { handler.handle(null); } }
            @RestController class Api {
                Base<Object> any; Base<Thing> things; Base<Order> orders;
                @PostMapping("/any") void any() { any.go(); }
                @PostMapping("/things") void things() { things.go(); }
                @PostMapping("/orders") void orders() { orders.go(); }
            }
            """,
        )
        for (walk in listOf(::up, ::ways)) assertEquals(listOf("/any", "/orders", "/things"), requests(walk(file, "OrderTool.use")).sorted())
    }

    /** Handlers that the code also keeps without brackets can be where another type is written, but only a related one: none of hosts behind `? super Order`. */
    fun testWhatIsKeptLooselyIsStillComparedWithALimit() {
        val file = code(
            """
            class Thing { } class Order extends Thing { } class Big extends Order { } class Host { }
            interface Handler<X> { void handle(X it); }
            class ThingHandler implements Handler<Thing> { public void handle(Thing it) { int a = 1; } }
            class OrderHandler implements Handler<Order> { public void handle(Order it) { int a = 2; } }
            class BigHandler implements Handler<Big> { public void handle(Big it) { int a = 3; } }
            class HostHandler implements Handler<Host> { public void handle(Host it) { int a = 4; } }
            @RestController class Api {
                Handler kept; Handler<? super Order> wide;
                @PostMapping("/wide") void wide() { wide.handle(null); }
            }
            """,
        )
        val steps = CallGraphBuilder(project, GraphLimits(calleeDepth = 1)).calleesDown(method(file, "Api.wide"))
        assertEquals(listOf("BigHandler.handle", "OrderHandler.handle", "ThingHandler.handle"), steps.map { it.method.display }.sorted())
        for (walk in listOf(::up, ::ways)) for (one in listOf("Thing", "Order", "Big", "Host")) {
            assertEquals(one, if (one == "Host") emptyList() else listOf("/wide"), requests(walk(file, "${one}Handler.handle")))
        }
    }

    /** `Handler kept` can hand a handler of `Sheet<Order>` over as one of `Page<V>`. Then it says nothing of V, although a Sheet is a `Page<Host>`. */
    fun testWhatIsKeptLooselySaysNothingOfTheTypeAboveIt() {
        val file = code(
            """
            class Order { } class Host { } class Page<X> { } class Sheet<A> extends Page<Host> { }
            interface Handler<X> { void handle(X it); }
            class SheetHandler implements Handler<Sheet<Order>> { public void handle(Sheet<Order> it) { int a = 1; } }
            class Machine<V> { Handler<Page<V>> one; void go() { one.handle(null); } }
            @RestController class Api {
                Handler kept; Machine<Order> orders; Machine<Host> hosts;
                @PostMapping("/orders") void orders() { orders.go(); }
                @PostMapping("/hosts") void hosts() { hosts.go(); }
            }
            """,
        )
        for (walk in listOf(::up, ::ways)) assertEquals(listOf("/hosts", "/orders"), requests(walk(file, "SheetHandler.handle")).sorted())
    }

    /** Two limits that are arrays: nothing is an `Order[]` and a `Host[]`, an `int[]` and a `long[]`, or an array and a `Runnable`; but every array is an Object and Serializable. */
    fun testLimitsThatAreArrays() {
        val file = code(
            """
            class Order { } class Host { }
            interface Tool<X> { void use(X it); }
            class OrderRows implements Tool<Order[]> { public void use(Order[] it) { int a = 1; } }
            class HostRows implements Tool<Host[]> { public void use(Host[] it) { int a = 2; } }
            class Ints implements Tool<int[]> { public void use(int[] it) { int a = 3; } }
            class Longs implements Tool<long[]> { public void use(long[] it) { int a = 4; } }
            class Any implements Tool<Object> { public void use(Object it) { int a = 5; } }
            class Save implements Tool<java.io.Serializable> { public void use(java.io.Serializable it) { int a = 6; } }
            class Run implements Tool<Runnable> { public void use(Runnable it) { int a = 7; } }
            class One implements Tool<Order> { public void use(Order it) { int a = 8; } }
            class Machine<V> { Tool<? super V> tool; void go() { tool.use(null); } }
            @RestController class Api {
                Machine<? extends Order[]> orders; Machine<? extends Host[]> hosts; Machine<? extends int[]> ints; Machine<int[]> exact; Machine<Order[]> rows;
                @PostMapping("/orders") void orders() { orders.go(); }
                @PostMapping("/hosts") void hosts() { hosts.go(); }
                @PostMapping("/ints") void ints() { ints.go(); }
                @PostMapping("/exact") void exact() { exact.go(); }
                @PostMapping("/rows") void rows() { rows.go(); }
            }
            """,
        )
        val expected = mapOf("orders" to "OrderRows", "hosts" to "HostRows", "ints" to "Ints", "exact" to "Ints", "rows" to "OrderRows").mapValues { listOf("Any", it.value, "Save") }
        for ((name, tools) in expected) {
            val steps = CallGraphBuilder(project, GraphLimits(calleeDepth = 2)).calleesDown(method(file, "Api.$name")).single()
            assertEquals(name, tools.sorted().map { "$it.use" }, steps.callees.map { it.method.display }.sorted())
        }
        for (walk in listOf(::up, ::ways)) for (one in listOf("OrderRows", "HostRows", "Ints", "Longs", "Any", "Save", "Run", "One")) {
            assertEquals(one, expected.filterValues { one in it }.keys.map { "/$it" }.sorted(), requests(walk(file, "$one.use")).sorted())
        }
    }

    /** With a cast the types can be wider than what the class's own limit says, but what the object says of them still counts. */
    fun testACastInsideAClassWithLimits() {
        val file = code(
            """
            class Thing { } class Order extends Thing { } class Big extends Order { } class Host { }
            interface Handler<X> { void handle(X it); }
            class ThingHandler implements Handler<Thing> { public void handle(Thing it) { int a = 1; } }
            class OrderHandler implements Handler<Order> { public void handle(Order it) { int a = 2; } }
            class BigHandler implements Handler<Big> { public void handle(Big it) { int a = 3; } }
            class HostHandler implements Handler<Host> { public void handle(Host it) { int a = 4; } }
            class Base<T extends Order> { Object kept; void go() { ((Handler<T>) kept).handle(null); } }
            class Machine<V, J extends Handler<V>> { Object kept; Handler<V> first; void run() { ((J) kept).handle(null); } }
            @RestController class Api {
                Base<?> base; Machine<Order, ?> machine;
                @PostMapping("/base") void base() { base.go(); }
                @PostMapping("/machine") void machine() { machine.run(); }
            }
            """,
        )
        for (name in listOf("base", "machine")) {
            val steps = CallGraphBuilder(project, GraphLimits(calleeDepth = 2)).calleesDown(method(file, "Api.$name")).single()
            assertEquals(name, listOf("BigHandler.handle", "OrderHandler.handle", "ThingHandler.handle"), steps.callees.map { it.method.display }.sorted())
        }
    }

    /** A limit goes on to the next object: what a `Base<? extends Order>` holds as `Handler<? extends V>` hands its orders to no tool for hosts. */
    fun testALimitGoesOnInWhatTheObjectHolds() {
        val file = code(
            """
            class Order { } class Big extends Order { } class Host { }
            interface Tool<X> { void use(X it); }
            class OrderTool implements Tool<Order> { public void use(Order it) { int a = 1; } }
            class BigTool implements Tool<Big> { public void use(Big it) { int a = 2; } }
            class HostTool implements Tool<Host> { public void use(Host it) { int a = 3; } }
            interface Handler<X> { void handle(X it); }
            class Passing<X> implements Handler<X> { Tool<X> tool; public void handle(X it) { tool.use(it); } }
            class Other implements Handler<Host> { public void handle(Host it) { int a = 4; } }
            class Base<V> { Handler<? extends V> handler; void go() { handler.handle(null); } }
            @RestController class Api {
                Base<? extends Order> orders; Base<? extends Host> hosts;
                @PostMapping("/orders") void orders() { orders.go(); }
                @PostMapping("/hosts") void hosts() { hosts.go(); }
            }
            """,
        )
        for ((name, handlers, tools) in listOf(Triple("orders", listOf("Passing"), listOf("BigTool", "OrderTool")), Triple("hosts", listOf("Other", "Passing"), listOf("HostTool")))) {
            val steps = CallGraphBuilder(project, GraphLimits(calleeDepth = 3)).calleesDown(method(file, "Api.$name")).single().callees
            assertEquals(name, handlers.map { "$it.handle" }, steps.map { it.method.display }.sorted())
            assertEquals(name, tools.map { "$it.use" }, steps.single { it.method.display == "Passing.handle" }.callees.map { it.method.display }.sorted())
        }
        for (walk in listOf(::up, ::ways)) for ((tool, path) in listOf("OrderTool" to "/orders", "BigTool" to "/orders", "HostTool" to "/hosts")) {
            assertEquals(tool, listOf(path), requests(walk(file, "$tool.use")))
        }
    }

    /** `? extends Page<Big>` takes no page of orders: inside the brackets one extending the other isn't enough. A `Page<?>` counts as a page of anything, more isn't worked out. */
    fun testInsideALimitTheTypesHaveToBeTheSame() {
        val file = code(
            """
            class Order { } class Big extends Order { } class Page<X> { } class Sheet<X> extends Page<X> { }
            interface Handler<X> { void handle(X it); }
            class OrderPages implements Handler<Page<Order>> { public void handle(Page<Order> it) { int a = 1; } }
            class BigPages implements Handler<Page<Big>> { public void handle(Page<Big> it) { int a = 2; } }
            class OrderSheets implements Handler<Sheet<Order>> { public void handle(Sheet<Order> it) { int a = 3; } }
            class BigSheets implements Handler<Sheet<Big>> { public void handle(Sheet<Big> it) { int a = 4; } }
            class AnyPages implements Handler<Page<?>> { public void handle(Page<?> it) { int a = 5; } }
            @RestController class Api {
                Handler<? extends Page<Big>> low; Handler<? super Page<Big>> high; Handler<? super Sheet<Big>> sheet; Handler<? extends Page<? extends Order>> some;
                @PostMapping("/low") void low() { low.handle(null); }
                @PostMapping("/high") void high() { high.handle(null); }
                @PostMapping("/sheet") void sheet() { sheet.handle(null); }
                @PostMapping("/some") void some() { some.handle(null); }
            }
            """,
        )
        val expected = mapOf(
            "low" to listOf("AnyPages", "BigPages", "BigSheets"), "high" to listOf("AnyPages", "BigPages"), "sheet" to listOf("AnyPages", "BigPages", "BigSheets"),
            "some" to listOf("AnyPages", "BigPages", "BigSheets", "OrderPages", "OrderSheets"),
        )
        for ((name, handlers) in expected) {
            assertEquals(name, handlers.map { "$it.handle" }, CallGraphBuilder(project, GraphLimits(calleeDepth = 1)).calleesDown(method(file, "Api.$name")).map { it.method.display }.sorted())
        }
        for (walk in listOf(::up, ::ways)) for (one in expected.getValue("some")) {
            assertEquals(one, expected.filterValues { one in it }.keys.map { "/$it" }.sorted(), requests(walk(file, "$one.handle")).sorted())
        }
    }

    /** In a `Base<T extends Item>` a `Handler<? super T>` handles some item, whatever T is there: never hosts, which are no items. */
    fun testTheOwnLimitOfATypeParameterCounts() {
        val file = code(
            """
            class Item { } class Order extends Item { } class Host { }
            interface Handler<X> { void handle(X it); }
            class AnyHandler implements Handler<Object> { public void handle(Object it) { int a = 1; } }
            class HostHandler implements Handler<Host> { public void handle(Host it) { int a = 2; } }
            class ItemHandler implements Handler<Item> { public void handle(Item it) { int a = 3; } }
            class OrderHandler implements Handler<Order> { public void handle(Order it) { int a = 4; } }
            class Base<T extends Item> { Handler<? super T> out; void go() { out.handle(null); } }
            class Rest<T> { Handler<? super T> out; void go() { out.handle(null); } }
            @RestController class Api {
                Base<?> base; Base<? extends Order> orders; Rest<?> rest;
                @PostMapping("/base") void base() { base.go(); }
                @PostMapping("/orders") void orders() { orders.go(); }
                @PostMapping("/rest") void rest() { rest.go(); }
            }
            """,
        )
        val expected = mapOf("base" to listOf("Any", "Item", "Order"), "orders" to listOf("Any", "Item", "Order"), "rest" to listOf("Any", "Host", "Item", "Order"))
        for ((name, handlers) in expected) {
            val steps = CallGraphBuilder(project, GraphLimits(calleeDepth = 2)).calleesDown(method(file, "Api.$name")).single().callees
            assertEquals(name, handlers.map { "${it}Handler.handle" }, steps.map { it.method.display }.sorted())
        }
        for (walk in listOf(::up, ::ways)) for (one in expected.getValue("rest")) {
            assertEquals(one, expected.filterValues { one in it }.keys.map { "/$it" }.sorted(), requests(walk(file, "${one}Handler.handle")).sorted())
        }
        // The walk begins in the class itself: nothing says more of its T than its limit
        assertEquals(expected.getValue("base").map { "${it}Handler.handle" }, CallGraphBuilder(project, GraphLimits(calleeDepth = 1)).calleesDown(method(file, "Base.go")).map { it.method.display }.sorted())
    }

    /** What `<L extends Handler<T>> tell(L one)` calls is a handler of the object's T, and so is the J of a `Keeps<Order, ?>` that `J extends Handler<T>`. */
    fun testATypeParameterThatHasToHandleT() {
        val file = code(
            """
            class Order { } class Host { }
            interface Handler<X> { void handle(X it); }
            class OrderHandler implements Handler<Order> { public void handle(Order it) { int a = 1; } }
            class HostHandler implements Handler<Host> { public void handle(Host it) { int a = 2; } }
            class Base<T, J extends Handler<T>> {
                Handler<T> first; J own; List<? extends J> more;
                void handed() { tell(first); }
                <L extends Handler<T>> void tell(L one) { one.handle(null); }
                void kept() { own.handle(null); }
                void each() { for (J one : more) one.handle(null); }
            }
            class Child<X, K extends Handler<X>> extends Base<X, K> { void below() { own.handle(null); } }
            ${endpoints(listOf("handed", "kept", "each", "below"), "Child<Order, ?>", "Child<Host, ?>")}
            """,
        )
        assertOnlyFrom("/a", listOf("handed", "kept", "each", "below"), file, "OrderHandler.handle")
        assertOnlyFrom("/b", listOf("handed", "kept", "each", "below"), file, "HostHandler.handle")
    }

    /** The same when only a limit names the T: no field and no parameter of the class is a `Handler<T>`. */
    fun testATypeThatOnlyALimitNames() {
        val file = code(
            """
            class Order { } class Host { }
            interface Handler<X> { void handle(X it); }
            interface Startable { }
            class OrderHandler implements Handler<Order>, Startable { public void handle(Order it) { int a = 1; } }
            class HostHandler implements Handler<Host>, Startable { public void handle(Host it) { int a = 2; } }
            class Tells<T> { <L extends Handler<T>> void tell(L one) { one.handle(null); } void told() { tell(null); } }
            class Both<T> { <L extends Handler<T> & Startable> void tell(L one) { one.handle(null); } void told() { tell(null); } }
            class Keeps<T, J extends Handler<T>> { J own; void told() { own.handle(null); } }
            @RestController class Web {
                Tells<Order> tells; Both<Order> both; Keeps<Order, ?> keeps;
                @GetMapping("/tells") void tells() { tells.told(); }
                @GetMapping("/both") void both() { both.told(); }
                @GetMapping("/keeps") void keeps() { keeps.told(); }
            }
            """,
        )
        for (name in listOf("tells", "both", "keeps")) {
            fun last(node: CalleeNode): List<String> = if (node.callees.isEmpty()) listOf(node.method.display) else node.callees.flatMap(::last)
            assertEquals(name, listOf("OrderHandler.handle"), CallGraphBuilder(project, GraphLimits(calleeDepth = 4)).calleesDown(method(file, "Web.$name")).flatMap(::last))
        }
        assertEquals(3, CallGraphBuilder(project).callersUp(method(file, "OrderHandler.handle")).entryPaths.size)
        assertEquals(emptyList<EntryPath>(), CallGraphBuilder(project).callersUp(method(file, "HostHandler.handle")).entryPaths)
    }

    /** Two children inherit `save()`, a third has its own: a `Page<Host>` runs that one, never the parent's, though the parent's own code doesn't say for whom it is. */
    fun testAMethodThatSomeChildrenInherit() {
        val names = listOf("exact", "wider", "narrower", "list")
        val file = code(
            """
            class User { } class Order { } class Host { }
            abstract class Keeper<X> { void save() { int a = 1; } }
            class UserKeeper extends Keeper<User> { } class OrderKeeper extends Keeper<Order> { }
            class HostKeeper extends Keeper<Host> { void save() { int a = 2; } }
            abstract class Lists<X> { void save() { int a = 3; } }
            class UserLists extends Lists<List<User>> { } class OrderLists extends Lists<List<Order>> { }
            class HostLists extends Lists<List<Host>> { void save() { int a = 4; } }
            class Page<T> {
                Keeper<T> keeper; Keeper<? super T> wide; Keeper<? extends T> narrow; Lists<List<T>> lists;
                void exact() { keeper.save(); }
                void wider() { wide.save(); }
                void narrower() { narrow.save(); }
                void list() { lists.save(); }
            }
            @RestController class Api {
                Page<User> users; Page<Order> orders; Page<Host> hosts;
                ${listOf("users", "orders", "hosts").joinToString("\n") { page -> names.joinToString(" ") { "@PostMapping(\"/$page/$it\") void $page$it() { $page.$it(); }" } }}
            }
            """,
        )
        fun from(vararg pages: String, names: List<String>) = pages.flatMap { page -> names.map { "/$page/$it" } }.sorted()
        for (walk in listOf(::up, ::ways)) {
            assertEquals(from("users", "orders", names = names - "list"), requests(walk(file, "Keeper.save")).sorted())
            assertEquals(from("hosts", names = names - "list"), requests(walk(file, "HostKeeper.save")).sorted())
            assertEquals(from("users", "orders", names = listOf("list")), requests(walk(file, "Lists.save")).sorted())
            assertEquals(from("hosts", names = listOf("list")), requests(walk(file, "HostLists.save")).sorted())
        }
        for (page in listOf("users", "orders", "hosts")) for (name in names) {
            val steps = CallGraphBuilder(project, GraphLimits(calleeDepth = 2)).calleesDown(method(file, "Api.$page$name")).single().callees
            assertEquals("$page $name", listOf((if (page == "hosts") "Host" else "") + (if (name == "list") "Lists" else "Keeper") + ".save"), steps.map { it.method.display })
        }
    }

    /** What comes out of a `List<? extends Machine<Order>>` is a machine of orders, and so is a variable written with `var`. */
    fun testAnObjectOutOfAListKeepsItsBrackets() {
        val file = code(
            """
            class Order { } class Host { }
            interface Listener<X> { void changed(X it); }
            class OrderListener implements Listener<Order> { public void changed(Order it) { int a = 1; } }
            class HostListener implements Listener<Host> { public void changed(Host it) { int a = 2; } }
            class Machine<V> { Listener<V> listener; void fire() { listener.changed(null); } }
            @RestController class Api {
                List<? extends Machine<Order>> orders; List<? extends Machine<Host>> hosts;
                @PostMapping("/orders") void orders() { orders.get(0).fire(); }
                @PostMapping("/hosts") void hosts() { hosts.get(0).fire(); }
                @PostMapping("/first") void first() { var one = orders.get(0); one.fire(); }
            }
            """,
        )
        for (walk in listOf(::up, ::ways)) {
            assertEquals(listOf("/first", "/orders"), requests(walk(file, "OrderListener.changed")).sorted())
            assertEquals(listOf("/hosts"), requests(walk(file, "HostListener.changed")))
        }
        for ((name, listener) in listOf("orders" to "OrderListener", "hosts" to "HostListener", "first" to "OrderListener")) {
            val steps = CallGraphBuilder(project, GraphLimits(calleeDepth = 2)).calleesDown(method(file, "Api.$name"))
            val fire = steps.single { it.method.display == "Machine.fire" }
            assertEquals(name, listOf("$listener.changed"), fire.callees.map { it.method.display })
        }
    }

    /** One method calls the same code on several objects, and a book has a page: it is a page of users or of orders then, so both handlers run and the one of hosts doesn't. */
    fun testAnObjectThatIsOneOfSeveralKinds() {
        val file = code(
            """
            class User { } class Order { } class Host { }
            interface Handler<X> { void handle(X it); }
            class UserHandler implements Handler<User> { public void handle(User it) { int a = 1; } }
            class OrderHandler implements Handler<Order> { public void handle(Order it) { int a = 2; } }
            class HostHandler implements Handler<Host> { public void handle(Host it) { int a = 3; } }
            class Page<T> { Handler<T> handler; void show() { handler.handle(null); } }
            class Left<T> extends Page<T> { } class Right<T> extends Page<T> { }
            class Book<T> { Page<T> page; void read() { page.show(); } }
            @RestController class Api {
                Page<User> users; Page<Order> orders; Page<?> any; Left<User> left; Right<Order> right; Book<User> userBook; Book<Order> orderBook;
                @PostMapping("/pages") void pages() { users.show(); orders.show(); }
                @PostMapping("/turned") void turned() { orders.show(); users.show(); }
                @PostMapping("/sides") void sides() { left.show(); right.show(); }
                @PostMapping("/books") void books() { userBook.read(); orderBook.read(); }
                @PostMapping("/open") void open() { users.show(); any.show(); }
            }
            """,
        )
        for (name in listOf("pages", "turned", "sides", "books", "open")) {
            val top = CallGraphBuilder(project, GraphLimits(calleeDepth = 3)).calleesDown(method(file, "Api.$name")).single()
            val page = if (name == "books") top.callees.single() else top
            val expected = listOf("UserHandler", "OrderHandler") + if (name == "open") listOf("HostHandler") else emptyList()
            assertEquals(name, expected.toSet(), page.callees.map { it.method.display.substringBefore(".") }.toSet())
        }
        for (walk in listOf(::up, ::ways)) {
            assertEquals(listOf("/books", "/open", "/pages", "/sides", "/turned"), requests(walk(file, "UserHandler.handle")).sorted())
            assertEquals(listOf("/open"), requests(walk(file, "HostHandler.handle")))
        }
    }

    /** Several possibilities, and one of them says nothing: a `Left<?>` can be one of hosts, and so can a keeper whose class leaves open for whom it is. */
    fun testAPossibilityThatSaysNothing() {
        val file = code(
            """
            class User { } class Order { } class Host { }
            interface Handler<X> { void handle(X it); }
            class UserHandler implements Handler<User> { public void handle(User it) { int a = 1; } }
            class OrderHandler implements Handler<Order> { public void handle(Order it) { int a = 2; } }
            class HostHandler implements Handler<Host> { public void handle(Host it) { int a = 3; } }
            class Page<T> { Handler<T> handler; void show() { handler.handle(null); } }
            class Left<T> extends Page<T> { } class Right<T> extends Page<T> { }
            abstract class Keeper<X> { void save() { int a = 4; } }
            class UserKeeper extends Keeper<User> { } class AnyKeeper<X> extends Keeper<X> { }
            class HostKeeper extends Keeper<Host> { void save() { int a = 5; } }
            class Shelf<T> { Keeper<T> keeper; void store() { keeper.save(); } }
            @RestController class Api {
                Left<User> left; Left<?> some; Shelf<User> users; Shelf<Host> hosts;
                @PostMapping("/lefts") void lefts() { left.show(); some.show(); }
                @PostMapping("/users") void users() { users.store(); }
                @PostMapping("/hosts") void hosts() { hosts.store(); }
            }
            """,
        )
        val show = CallGraphBuilder(project, GraphLimits(calleeDepth = 2)).calleesDown(method(file, "Api.lefts")).single()
        assertEquals(listOf("HostHandler.handle", "OrderHandler.handle", "UserHandler.handle"), show.callees.map { it.method.display }.sorted())
        for (walk in listOf(::up, ::ways)) {
            assertEquals(listOf("/hosts", "/users"), requests(walk(file, "Keeper.save")).sorted())
            assertEquals(listOf("/hosts"), requests(walk(file, "HostKeeper.save")))
            for (one in listOf("User", "Order", "Host")) assertEquals(one, listOf("/lefts"), requests(walk(file, "${one}Handler.handle")))
        }
    }

    /** Several children inherit the method, and a caller two steps further up says which of them it has. */
    fun testAFewChildrenThatInherit() = childrenThatInherit(3, listOf())

    /** Of very many children nobody compares each; then none of the right callers may be missing, and one of hosts can be among them. */
    fun testVeryManyChildrenThatInherit() = childrenThatInherit(30, listOf("/hosts"))

    private fun childrenThatInherit(many: Int, more: List<String>) {
        val kinds = (1..many).map { "K$it" }
        val file = code(
            """
            class Host { } ${kinds.joinToString(" ") { "class $it { }" }}
            abstract class Keeper<X> { void save() { int a = 1; } }
            ${kinds.joinToString(" ") { "class Keeper$it extends Keeper<$it> { }" }}
            class HostKeeper extends Keeper<Host> { void save() { int a = 2; } }
            class Page<T> { Keeper<T> keeper; void store() { keeper.save(); } }
            class Book<T> { Page<T> page; void close() { page.store(); } }
            @RestController class Api {
                Book<Host> hosts; @PostMapping("/hosts") void hosts() { hosts.close(); }
                ${kinds.joinToString(" ") { "Book<$it> book$it; @PostMapping(\"/$it\") void go$it() { book$it.close(); }" }}
            }
            """,
        )
        for (walk in listOf(::up, ::ways)) {
            assertEquals((kinds.map { "/$it" } + more).sorted(), requests(walk(file, "Keeper.save")).sorted())
            assertEquals(listOf("/hosts"), requests(walk(file, "HostKeeper.save")))
        }
    }

    /** The brackets of two limits count too: a `Shelf<T extends Crate<Order>>` hands its T to no handler of a `Crate<Host>`, and nothing is a crate of both. */
    fun testLimitsWithOtherBracketsNeverMeet() {
        val file = code(
            """
            class Order { } class Big extends Order { } class Host { }
            class Crate<X> { } class OrderCrate extends Crate<Order> { } class HostCrate extends Crate<Host> { }
            interface Handler<X> { void handle(X it); }
            class SameHandler implements Handler<Crate<Order>> { public void handle(Crate<Order> it) { int a = 1; } }
            class LimitHandler implements Handler<Crate<? extends Order>> { public void handle(Crate<? extends Order> it) { int a = 2; } }
            class ChildHandler implements Handler<OrderCrate> { public void handle(OrderCrate it) { int a = 3; } }
            class AnyHandler implements Handler<Object> { public void handle(Object it) { int a = 4; } }
            class RunHandler implements Handler<Runnable> { public void handle(Runnable it) { int a = 5; } }
            class HostHandler implements Handler<Crate<Host>> { public void handle(Crate<Host> it) { int a = 6; } }
            class HostsHandler implements Handler<HostCrate> { public void handle(HostCrate it) { int a = 7; } }
            class BigHandler implements Handler<Crate<? extends Host>> { public void handle(Crate<? extends Host> it) { int a = 8; } }
            class DeepHandler implements Handler<Crate<Crate<Order>>> { public void handle(Crate<Crate<Order>> it) { int a = 9; } }
            class Shelf<T extends Crate<Order>> { Handler<? super T> handler; void run(T it) { handler.handle(it); } }
            @RestController class Api { Shelf<?> shelf; @PostMapping("/run") void run() { shelf.run(null); } }
            """,
        )
        val possible = setOf("SameHandler", "LimitHandler", "ChildHandler", "AnyHandler", "RunHandler")
        val steps = CallGraphBuilder(project, GraphLimits(calleeDepth = 2)).calleesDown(method(file, "Api.run")).single().callees
        assertEquals(possible, steps.map { it.method.display.substringBefore(".") }.toSet())
        for (name in possible + listOf("HostHandler", "HostsHandler", "BigHandler", "DeepHandler")) for (walk in listOf(::up, ::ways)) {
            assertEquals(name, if (name in possible) listOf("/run") else emptyList(), requests(walk(file, "$name.handle")))
        }
    }

    /** Two objects with limits, one after the other: what is below a `Page<T>` and below a page of orders makes T an Order, and nothing above a `Sheet<T>` is a single order. */
    fun testTheLimitsOfTwoObjectsOneAfterTheOther() {
        val names = listOf("below", "above")
        val file = code(
            """
            class Order { } class Host { } class Page<X> { } class Sheet<X> extends Page<X> { }
            interface Listener<X> { void changed(X it); }
            class OrderPages implements Listener<Page<Order>> { public void changed(Page<Order> it) { int a = 1; } }
            class HostPages implements Listener<Page<Host>> { public void changed(Page<Host> it) { int a = 2; } }
            class OneOrder implements Listener<Order> { public void changed(Order it) { int a = 3; } }
            class Wide<V> { Listener<? super V> out; void go() { out.changed(null); } }
            class Exact<V> { Listener<V> out; void go() { out.changed(null); } }
            class Machine<T> { Wide<? extends Page<T>> wide; Exact<? super Sheet<T>> exact; void below() { wide.go(); } void above() { exact.go(); } }
            ${endpoints(names, "Machine<Order>", "Machine<Host>")}
            """,
        )
        assertOnlyFrom("/a", names, file, "OrderPages.changed")
        assertOnlyFrom("/b", names, file, "HostPages.changed")
        for (walk in listOf(::up, ::ways)) assertEquals(emptyList<String>(), requests(walk(file, "OneOrder.changed")))
    }

    /** Above a `Page<T>` and a `Page<Order>` there can be an Object: that says nothing of T. And a T that is some order says nothing of what is above it. */
    fun testWhatIsAboveTwoTypesSaysNothing() {
        val file = code(
            """
            class Order { } class Host { } class Page<X> { }
            interface Tool<X> { void use(X it); }
            class AnyTool implements Tool<Object> { public void use(Object it) { int a = 1; } }
            interface Handler<X> { void handle(X it); }
            class PageTool implements Tool<Page<Order>> { public void use(Page<Order> it) { int a = 2; } }
            class Passing<X> implements Handler<X> { Tool<? extends X> tool; public void handle(X it) { tool.use(null); } }
            class Exact<X> implements Handler<X> { Tool<X> tool; public void handle(X it) { tool.use(null); } }
            class Base<V> { Handler<V> handler; void go() { handler.handle(null); } }
            class Machine<T> { Base<? super Page<T>> base; void go() { base.go(); } }
            class Orders<T extends Order> { Base<? super T> base; void go() { base.go(); } }
            @RestController class Api {
                Machine<Order> orders; Machine<Host> hosts; Orders<?> some;
                @PostMapping("/orders") void orders() { orders.go(); }
                @PostMapping("/hosts") void hosts() { hosts.go(); }
                @PostMapping("/some") void some() { some.go(); }
            }
            """,
        )
        for (walk in listOf(::up, ::ways)) for (tool in listOf("AnyTool", "PageTool")) assertEquals(tool, listOf("/hosts", "/orders", "/some"), requests(walk(file, "$tool.use")).sorted())
    }

    /** What has to hold for two limits together: in a `Base<? extends Order>` a `Handler<? super T>` can be one of anything above some order, never one of hosts. */
    fun testTwoLimitsThatPointApart() {
        val file = code(
            """
            class Order { } class Big extends Order { } class Host { }
            interface Handler<X> { void handle(X it); }
            class OrderHandler implements Handler<Order> { public void handle(Order it) { int a = 1; } }
            class BigHandler implements Handler<Big> { public void handle(Big it) { int a = 2; } }
            class HostHandler implements Handler<Host> { public void handle(Host it) { int a = 3; } }
            class AnyHandler implements Handler<Object> { public void handle(Object it) { int a = 4; } }
            class Base<T> { Handler<? super T> wide; Handler<? extends T> narrow; void wider() { wide.handle(null); } void narrower() { narrow.handle(null); } }
            ${endpoints(listOf("wider", "narrower"), "Base<? extends Order>", "Base<? super Order>")}
            """,
        )
        val expected = mapOf(
            "/a/wider" to listOf("Any", "Big", "Order"), "/a/narrower" to listOf("Big", "Order"),
            "/b/wider" to listOf("Any", "Order"), "/b/narrower" to listOf("Any", "Big", "Host", "Order"),
        )
        for ((from, handlers) in expected) {
            val api = method(file, "Api." + from[1] + from.drop(3).replaceFirstChar(Char::uppercase))
            assertEquals(from, handlers.map { "${it}Handler.handle" }, CallGraphBuilder(project, GraphLimits(calleeDepth = 2)).calleesDown(api).single().callees.map { it.method.display }.sorted())
        }
        for (walk in listOf(::up, ::ways)) for (one in listOf("Any", "Big", "Host", "Order")) {
            assertEquals(one, expected.filterValues { one in it }.keys.sorted(), requests(walk(file, "${one}Handler.handle")).sorted())
        }
    }

    /** `new Machine<Order>(…)` says what the machine is made for, and so on the way up. */
    fun testAConstructorHasBracketsToo() {
        val file = code(
            """
            class Order { } class Host { }
            interface Listener<V> { void changed(V it); }
            class OrderListener implements Listener<Order> { public void changed(Order it) { int a = 1; } }
            class HostListener implements Listener<Host> { public void changed(Host it) { int a = 2; } }
            class Machine<V> { Machine(Listener<V> first) { first.changed(null); } }
            @RestController class Api {
                @PostMapping("/a") void a() { new Machine<Order>(null); }
                @PostMapping("/b") void b() { Machine<Host> made = new Machine<>(null); }
            }
            """,
        )
        for (walk in listOf(::up, ::ways)) {
            assertEquals(listOf("/a"), requests(walk(file, "OrderListener.changed")))
            assertEquals(listOf("/b"), requests(walk(file, "HostListener.changed")))
        }
    }

    /** Every object of an abstract class is one of its children, and they say what T is: no Base has a Host, so none calls the handler of hosts. */
    fun testWhatNoChildHasInItsBracketsIsNotCalled() {
        val file = code(
            """
            class Order { } class User { } class Host { }
            interface Handler<T> { void handle(); }
            class OrderHandler implements Handler<Order> { public void handle() { int a = 1; } }
            class UserHandler implements Handler<User> { public void handle() { int a = 2; } }
            class HostHandler implements Handler<Host> { public void handle() { int a = 3; } }
            abstract class Base<T> { Handler<T> handler; void go() { handler.handle(); } }
            class OrderBase extends Base<Order> { }
            class UserBase extends Base<User> { }
            @RestController class Api { Base<?> base; @PostMapping("/any") void any() { base.go(); } }
            """,
        )
        assertRuns("[one of these runs: OrderHandler]\n  OrderHandler.handle\n[UserHandler]\n  UserHandler.handle", file, "Base.go")
        val steps = CallGraphBuilder(project, GraphLimits(calleeDepth = 1))
        assertEquals(listOf("OrderHandler.handle", "UserHandler.handle"), steps.calleesDown(method(file, "Base.go")).map { it.method.display })
        for (walk in listOf(::up, ::ways)) {
            assertEquals(listOf("POST /any: Api.any → Base.go → UserHandler.handle"), walk(file, "UserHandler.handle"))
            assertEquals(emptyList<String>(), walk(file, "HostHandler.handle"))
        }
        assertEquals("no way found: all calls of HostHandler.handle are on objects of other classes", NoEntryPoint.why(listOf(CallGraphBuilder(project).callersUp(method(file, "HostHandler.handle"))), 8))
    }

    /**
     * A variable that only ever gets new objects holds one of these: `resource = new DhcpResource(); resource.configure()` configures no other resource. Every truth list so far
     * called the others right too, because it looked at the type the variable is declared with (found by reading whole ways of cloudstack). When anything else can be in it, all count.
     */
    fun testAVariableThatOnlyGetsNewObjectsHoldsNoOther() {
        val known = listOf("local", "later", "chosen", "field", "set", "lazy", "constant")
        val open = listOf("bean", "empty", "found", "given", "handed", "never", "shared", "wired")
        myFixture.addFileToProject("lombok/Data.java", "package lombok; public @interface Data { }")
        val file = code(
            """
            interface Tool { void use(); void work(); }
            abstract class Base implements Tool { public void work() { use(); } }
            class Saw extends Base { public void use() { int a = 1; } }
            class Pen extends Base { public final void use() { int a = 2; } }
            final class Axe extends Base { public void use() { int a = 3; } }
            @interface Wired { }
            @RestController class Api {
                private Tool field = new Saw(), lazy, handed = new Saw(), never, empty = null;
                final Tool set;
                static final Tool CONSTANT = new Saw();
                Tool shared = new Saw();
                @Wired private Tool wired = new Saw();
                Api() { set = new Saw(); }
                void hand(Tool tool) { handed = tool; }
                Tool find() { return null; }
                @PostMapping("/local") void local() { Tool tool = new Saw(); tool.use(); tool.work(); }
                @PostMapping("/later") void later(boolean a) { Tool tool = null; if (a) tool = new Saw(); else tool = new Pen(); tool.use(); tool.work(); }
                @PostMapping("/chosen") void chosen(boolean a) { final Tool tool = a ? new Saw() : (new Pen()); tool.use(); tool.work(); }
                @PostMapping("/field") void field() { field.use(); this.field.work(); }
                @PostMapping("/set") void set() { set.use(); set.work(); }
                @PostMapping("/lazy") void lazy() { if (lazy == null) lazy = new Saw(); lazy.use(); lazy.work(); }
                @PostMapping("/constant") void constant() { CONSTANT.use(); Api.CONSTANT.work(); }
                @PostMapping("/found") void found() { Tool tool = new Saw(); tool = find(); tool.use(); tool.work(); }
                @PostMapping("/given") void given(Tool tool) { tool.use(); tool.work(); }
                @PostMapping("/handed") void handed() { handed.use(); handed.work(); }
                @PostMapping("/never") void never() { never.use(); never.work(); }
                @PostMapping("/empty") void empty() { empty.use(); empty.work(); }
                @PostMapping("/shared") void shared() { shared.use(); shared.work(); }
                @PostMapping("/wired") void wired() { wired.use(); wired.work(); }
            }
            @lombok.Data @RestController class Bean { private Tool tool = new Saw(); @PostMapping("/bean") void bean() { tool.use(); tool.work(); } }
            """,
        )
        for (walk in listOf(::up, ::ways)) {
            assertEquals("Axe", open, requests(walk(file, "Axe.use")).map { it.removePrefix("/") }.sorted())
            assertEquals("Pen", (open + "later" + "chosen").sorted(), requests(walk(file, "Pen.use")).map { it.removePrefix("/") }.sorted())
            assertEquals("Saw", (open + known).sorted(), requests(walk(file, "Saw.use")).map { it.removePrefix("/") }.sorted())
        }
        fun below(nodes: List<CalleeNode>): Set<String> = nodes.flatMapTo(sortedSetOf()) { below(it.callees) + it.method.display }
        for (name in known + open) {
            val from = method(file, if (name == "bean") "Bean.bean" else "Api.$name")
            val runs = if (name in open) listOf("Axe.use", "Pen.use", "Saw.use") else if (name in setOf("later", "chosen")) listOf("Pen.use", "Saw.use") else listOf("Saw.use")
            assertEquals("down from $name", runs, below(CallGraphBuilder(project, GraphLimits(calleeDepth = 4)).calleesDown(from)).filter { it.endsWith(".use") })
            assertEquals("Flow from $name", runs, lines(CallSequenceBuilder(project, 4).build(from).events).map(String::trim).filter { it.endsWith(".use") }.distinct().sorted())
        }
    }

    /**
     * `if (tool instanceof Saw)`: inside it `tool` is a saw, in its `else` and behind an `if (tool instanceof Saw) return;` it is none. Not when it can have got
     * another value since, and not on a way round the question. When no class of the project is what it asks for, none of their versions runs (phase 7q).
     */
    fun testInsideAnInstanceofItIsThatClass() {
        val saw = listOf("asked", "both", "captured", "chosen", "denied", "either", "endless", "named", "thrown")
        val none = listOf("chain", "early", "neither", "otherwise", "skipped", "turned", "until")
        val sharp = listOf("sharp")
        val open = listOf("after", "again", "changed", "field", "jumped", "maybe", "other", "round")
        val file = code(
            """
            interface Sharp { }
            interface Tool { boolean use(); }
            class Saw implements Tool { public boolean use() { int a = 1; return true; } }
            class Jigsaw extends Saw { public boolean use() { int a = 2; return true; } }
            class Pen implements Tool { public boolean use() { int a = 3; return true; } }
            final class Axe implements Tool, Sharp { public boolean use() { int a = 4; return true; } }
            @RestController class Api {
                Tool field;
                Tool find() { return field; }
                @PostMapping("/asked") void asked(Tool tool) { if (tool instanceof Saw) { tool.use(); } }
                @PostMapping("/both") boolean both(Tool tool, boolean a) { return a && (tool instanceof Saw) && tool.use(); }
                @PostMapping("/captured") void captured(Tool tool, List<String> all) { if (tool instanceof Saw) all.forEach(one -> tool.use()); }
                @PostMapping("/chosen") boolean chosen(Tool tool) { return tool instanceof Saw ? tool.use() : false; }
                @PostMapping("/denied") boolean denied(Tool tool) { return !(tool instanceof Saw) || tool.use(); }
                @PostMapping("/either") void either(Tool tool, boolean a) { if (a || !(tool instanceof Saw)) a = false; else tool.use(); }
                @PostMapping("/endless") void endless(Tool tool) { while (tool instanceof Saw) { tool.use(); tool = find(); } }
                @PostMapping("/named") void named() { Tool tool = find(); if (tool instanceof Saw one) (tool).use(); }
                @PostMapping("/thrown") void thrown(Tool tool) { if (!(tool instanceof Saw)) { int b = 1; throw new IllegalStateException(); } tool.use(); }
                @PostMapping("/chain") void chain(Tool tool, boolean a) { if (a) return; else if (tool instanceof Saw) return; tool.use(); }
                @PostMapping("/early") void early(Tool tool) { if (tool instanceof Saw) return; int b = 1; tool.use(); }
                @PostMapping("/neither") void neither(Tool tool, boolean a) { if (tool instanceof Saw || a) a = false; else tool.use(); }
                @PostMapping("/otherwise") void otherwise(Tool tool) { if (tool instanceof Saw) find(); else tool.use(); }
                @PostMapping("/skipped") void skipped(List<Tool> all) { for (Tool tool : all) { if (tool instanceof Saw) continue; tool.use(); } }
                @PostMapping("/turned") void turned(Tool tool) { if (!(tool instanceof Saw)) find(); else return; tool.use(); }
                @PostMapping("/until") void until(Tool tool) { while (!(tool instanceof Saw)) tool = tool.use() ? find() : null; }
                @PostMapping("/sharp") void sharp(Tool tool) { if (tool instanceof Sharp) tool.use(); }
                @PostMapping("/after") void after(Tool tool, boolean a) { if (tool instanceof Saw) a = false; tool.use(); }
                @PostMapping("/again") void again(Tool tool) { if (tool instanceof Saw) for (int i = 0; i < 9; i++) { tool.use(); tool = find(); } }
                @PostMapping("/changed") void changed(Tool tool) { if (tool instanceof Saw) { tool = find(); tool.use(); } }
                @PostMapping("/field") void field() { if (field instanceof Saw) field.use(); }
                @PostMapping("/foreign") void foreign(Tool tool) { if (tool instanceof Comparable) tool.use(); }
                @PostMapping("/jumped") void jumped(Tool tool, int n) { switch (n) { case 1: if (tool instanceof Saw) break; case 2: tool.use(); } }
                @PostMapping("/maybe") void maybe(Tool tool, boolean a) { if (tool instanceof Saw || a) tool.use(); }
                @PostMapping("/other") void other(Tool tool, Tool other) { if (other instanceof Saw) tool.use(); }
                @PostMapping("/round") void round(Tool tool) { do { tool.use(); } while (tool instanceof Saw); }
            }
            """,
        )
        val runs = mapOf("Axe" to none + sharp + open, "Pen" to none + open, "Saw" to saw + open, "Jigsaw" to saw + open)
        for (walk in listOf(::up, ::ways)) for ((cls, from) in runs) assertEquals(cls, from.sorted(), requests(walk(file, "$cls.use")).map { it.removePrefix("/") }.sorted())
        for (name in saw + none + sharp + open) {
            val wanted = runs.filterValues { name in it }.keys.map { "$it.use" }.sorted()
            val down = CallGraphBuilder(project).calleesDown(method(file, "Api.$name")).map { it.method.display }.filter { it.endsWith(".use") }.sorted()
            assertEquals("down from $name", wanted, down)
            assertEquals("Flow from $name", wanted, lines(CallSequenceBuilder(project, 1).build(method(file, "Api.$name")).events).map(String::trim).filter { it.endsWith(".use") }.distinct().sorted())
        }
        assertEquals("the object is made elsewhere", listOf("Tool.use"), CallGraphBuilder(project).calleesDown(method(file, "Api.foreign")).map { it.method.display })
    }

    /**
     * broadleaf's `if (processor instanceof NullURLProcessor) … else processor.processURL(…)`: the project's only version is the one it has just ruled out, so
     * the object comes from another project. The step names what is called; the version that can't run was shown before (phase 7q).
     */
    fun testAQuestionThatRulesOutEveryClass() {
        val file = code(
            """
            interface Step { boolean run(); }
            class NoStep implements Step { public boolean run() { return mark(); } boolean mark() { int a = 1; return true; } }
            abstract class Base { void work(Step step) { if (step instanceof NoStep) return; step.run(); } abstract void go(Step step); }
            class Work extends Base { void go(Step step) { work(step); } }
            abstract class Desk<T extends Step> { void open(T step) { if (step instanceof NoStep) return; step.run(); } }
            class NoDesk extends Desk<NoStep> { }
            class Plan { void start() { int a = 1; } }
            class Quick extends Plan { void start() { int a = 2; } }
            class Slow extends Plan { void start() { int a = 3; } }
            @RestController class Api {
                Base base; NoDesk desk;
                @PostMapping("/skip") void skip(Step step) { if (step instanceof NoStep) return; step.run(); }
                @PostMapping("/deep") void deep(Step step) { base.go(step); }
                @PostMapping("/desk") void desk(NoStep step) { desk.open(step); }
                @PostMapping("/made") void made() { Step step = new NoStep(); if (step instanceof Comparable) step.run(); }
                @PostMapping("/any") void any(Step step) { step.run(); }
                @PostMapping("/never") void never() { Plan plan = new Quick(); if (plan instanceof Slow) plan.start(); }
            }
            """,
        )
        for (walk in listOf(::up, ::ways)) {
            // Neither what is made nor what is asked for: only what is called is named
            for ((name, who) in mapOf("Plan.start" to listOf("/never"), "Quick.start" to listOf(), "Slow.start" to listOf())) assertEquals(name, who, requests(walk(file, name)))
            for (name in listOf("NoStep.run", "NoStep.mark")) assertEquals(name, listOf("/any"), requests(walk(file, name)))
            assertEquals("who calls it is still there", listOf("/any", "/deep", "/desk", "/made", "/skip"), requests(walk(file, "Step.run")).sorted())
        }
        val shown = mapOf(
            "any" to listOf("NoStep.run", "NoStep.mark"), "deep" to listOf("Work.go", "Base.work", "Step.run"), "desk" to listOf("Desk.open", "Step.run"),
            "made" to listOf("Step.run"), "skip" to listOf("Step.run"), "never" to listOf("Plan.start"),
        )
        for ((name, steps) in shown) assertEquals(name, steps, lines(CallSequenceBuilder(project, 4).build(method(file, "Api.$name")).events).map(String::trim).filter { "." in it })
        // In a test the tests' own classes can be there too, and a test can hand them to main code
        val test = code(
            """
            package shop;
            class StepTest {
                static class FakeStep implements Step { public boolean run() { return false; } }
                static class QuietStep extends NoStep { }
                @Test void fake(Step step) { if (step instanceof FakeStep) step.run(); }
                @Test void quiet(Step step) { if (step instanceof QuietStep) step.run(); }
            }
            """,
            "src/test/java/shop/StepTest.java",
        )
        val graph = CallGraphBuilder(project, withTests = true)
        assertEquals(listOf("Api.any", "Api.skip", "Base.work", "Desk.open", "StepTest.fake"), graph.callers(CallGraphBuilder.MethodCode(method(test, "FakeStep.run"))).map { it.code.node.display }.sorted())
        assertEquals(listOf("FakeStep.run"), graph.calleesDown(method(test, "StepTest.fake")).map { it.method.display })
        assertEquals(listOf("NoStep.run"), graph.calleesDown(method(test, "StepTest.quiet")).map { it.method.display })
        assertEquals(listOf("Api.any", "StepTest.quiet"), graph.callers(CallGraphBuilder.MethodCode(method(file, "NoStep.run"))).map { it.code.node.display }.sorted())
    }

    /** `catch (Late | Lost e)`: it can be either, until the code asks which. When it is neither, the code that all have from their parent still runs (phase 7q). */
    fun testAnInstanceofInACatchOfSeveral() {
        val file = code(
            """
            class Trouble extends RuntimeException { int code() { int a = 1; return a; } }
            class Late extends Trouble { int code() { int a = 2; return a; } }
            class Lost extends Trouble { int code() { int a = 3; return a; } }
            @RestController class Api {
                void send() { }
                @PostMapping("/both") void both() { try { send(); } catch (Late | Lost e) { e.code(); } }
                @PostMapping("/late") void late() { try { send(); } catch (Late | Lost e) { if (e instanceof Late) e.code(); } }
                @PostMapping("/not") void not() { try { send(); } catch (Late | Lost e) { if (!(e instanceof Late)) e.code(); } }
                @PostMapping("/other") void other() { try { send(); } catch (Late | Lost e) { if (e instanceof Comparable) e.code(); } }
            }
            """,
        )
        val runs = mapOf("both" to listOf("Late.code", "Lost.code"), "late" to listOf("Late.code"), "not" to listOf("Lost.code"), "other" to listOf("Trouble.code"))
        for ((name, versions) in runs) {
            assertEquals("down from $name", versions, CallGraphBuilder(project).calleesDown(method(file, "Api.$name")).map { it.method.display }.filter { it.endsWith(".code") }.sorted())
            assertEquals("Flow from $name", versions, lines(CallSequenceBuilder(project, 1).build(method(file, "Api.$name")).events).map(String::trim).filter { it.endsWith(".code") }.distinct().sorted())
        }
        for (walk in listOf(::up, ::ways)) for (version in runs.values.flatten().distinct())
            assertEquals(version, runs.filterValues { version in it }.keys.map { "/$it" }.sorted(), requests(walk(file, version)).sorted())
    }

    /**
     * The same further up the way, for an object that is known there (nothing leads from `Cap.mark` over `pen.use()` when `pen` is no cap), also where the
     * class itself says what its `T` is. A lambda is no class that the code asks for; what a library makes can be more than the code shows.
     */
    fun testAnInstanceofBesideBracketsAndLambdas() {
        val file = code(
            """
            interface Tool { void use(); }
            class Saw implements Tool { public void use() { int a = 1; } }
            class Pen implements Tool { public void use() { mark(); } void mark() { int a = 2; } }
            class Cap extends Pen { void mark() { int a = 3; } }
            abstract class Desk<T extends Tool> { void work(T tool) { if (tool instanceof Cap) return; tool.use(); } }
            @RestController class SawDesk extends Desk<Saw> { @PostMapping("/saw") void saw(Saw saw) { work(saw); } }
            @RestController class PenDesk extends Desk<Pen> {
                @PostMapping("/pen") void pen(Pen pen) { work(pen); }
                @PostMapping("/plain") void plain(Pen pen) { if (pen instanceof Cap) return; pen.use(); }
                @PostMapping("/cap") void cap(Pen pen) { if (pen instanceof Cap) pen.use(); }
            }
            interface Job { void run(); }
            class Big implements Job { public void run() { int a = 4; } }
            class Small implements Job { public void run() { int a = 5; } }
            interface Quick extends Runnable { }
            class Slow implements Quick { public void run() { int a = 9; } }
            @RestController class Jobs {
                void add(Job job) { }
                void start() { add(() -> { }); }
                @PostMapping("/big") void big(Job job) { if (job instanceof Big) job.run(); }
                @PostMapping("/small") void small(Job job) { if (job instanceof Big) return; job.run(); }
                void later(Quick job) { later(() -> { }); job.run(); }
            }
            interface Store { default void save() { write(); } void write(); }
            interface Safe { }
            class Paper implements Store { public void write() { int a = 6; } }
            class Vault implements Store, Safe { public void write() { int a = 7; } }
            interface Table extends Store, org.springframework.data.jpa.repository.JpaRepository<String, Long> { default void write() { int a = 8; } }
            @RestController class Stores { @PostMapping("/safe") void safe(Store store) { if (store instanceof Safe) store.write(); } }
            """,
        )
        for (walk in listOf(::up, ::ways)) {
            assertEquals("Saw", listOf("/saw"), requests(walk(file, "Saw.use")))
            assertEquals("Pen", listOf("/cap", "/pen", "/plain"), requests(walk(file, "Pen.use")).sorted())
            assertEquals("Pen.mark", listOf("/pen", "/plain"), requests(walk(file, "Pen.mark")).sorted())
            assertEquals("Cap", listOf("/cap"), requests(walk(file, "Cap.mark")))
            assertEquals("Paper", emptyList<String>(), requests(walk(file, "Paper.write")))
            assertEquals("Vault", listOf("/safe"), requests(walk(file, "Vault.write")))
            assertEquals("Table", listOf("/safe"), requests(walk(file, "Table.write")))
            assertEquals("Big", listOf("/big"), requests(walk(file, "Big.run")))
            assertEquals("Small", listOf("/small"), requests(walk(file, "Small.run")))
        }
        fun conditions(name: String) = CallGraphBuilder(project).let { graph ->
            val from = method(file, "Jobs.$name")
            graph.calleesDown(from).associate { it.method.display to graph.conditions.getValue(CallTargets.node(from).key to it.method.key).map { under -> under.last().full } }
        }
        assertEquals(mapOf("Big.run" to listOf("if job instanceof Big")), conditions("big"))
        assertEquals(mapOf("Small.run" to listOf("one of these runs: Small, a lambda or method reference")), conditions("small").filterKeys { it.endsWith(".run") })
        fun above(name: String) = CallGraphBuilder(project).let { graph ->
            val code = CallGraphBuilder.MethodCode(method(file, name))
            graph.callers(code).flatMap { caller -> graph.conditions(caller, code).map { it.last().full } }
        }
        assertEquals(listOf("if job instanceof Big"), above("Big.run"))
        assertEquals(listOf("one of these runs: Small, a lambda or method reference"), above("Small.run"))
        assertEquals(listOf("one of these runs: Slow, a lambda or method reference"), above("Slow.run"))
    }

    /**
     * What is known of an object counts for what it calls on itself too: `Step.run` calls `step()`, and which one that is depends on the object. Also in a class
     * with a `T`; and when no class of the project passes the question, all count. A field of the same name is another variable.
     */
    fun testWhatIsKnownOfAnObjectCountsInsideItToo() {
        val file = code(
            """
            abstract class Step<T> { void run() { step(); } abstract void step(); }
            class Kid<T> extends Step<T> { void step() { int a = 1; } }
            class Other<T> extends Step<T> { void step() { int a = 2; } }
            class Box<T> {
                void made() { Step<T> it = new Kid<T>(); it.run(); }
                void any(Step<T> it) { it.run(); }
            }
            @RestController class Api {
                Step<String> step;
                Box<String> box;
                @PostMapping("/any") void any(Step<String> it) { box.any(it); }
                @PostMapping("/foreign") void foreign(Step<String> it) { if (it instanceof Comparable) it.run(); }
                @PostMapping("/kept") void kept(Step<String> step) { if (step instanceof Kid<String>) { this.step = step; step.run(); } }
                @PostMapping("/made") void made() { box.made(); }
            }
            """,
        )
        for (walk in listOf(::up, ::ways)) {
            assertEquals("Kid", listOf("/any", "/foreign", "/kept", "/made"), requests(walk(file, "Kid.step")).sorted())
            assertEquals("Other", listOf("/any", "/foreign"), requests(walk(file, "Other.step")).sorted())
            // A Step that is Comparable is none of these, but it runs the code they all have from Step (phase 7q). What that code runs on it isn't known
            assertEquals("Step", listOf("/any", "/foreign", "/kept", "/made"), requests(walk(file, "Step.run")).sorted())
        }
        assertEquals(listOf("Step.run"), CallGraphBuilder(project).calleesDown(method(file, "Api.foreign")).map { it.method.display })
        for ((name, runs) in mapOf("any" to listOf("Kid.step", "Other.step"), "foreign" to listOf("Kid.step", "Other.step"), "kept" to listOf("Kid.step"), "made" to listOf("Kid.step")))
            assertEquals(name, runs, lines(CallSequenceBuilder(project, 6).build(method(file, "Api.$name")).events).map(String::trim).filter { it.endsWith(".step") }.sorted())
    }

    /**
     * The same for what the code shows in another way: a cast, another such variable, and a method nobody can replace that always returns a new object. One
     * value from elsewhere, or a method a child could write anew, and every tool counts.
     */
    fun testWhatIsAlwaysMadeHereIsNoOther() {
        val known = listOf("cast", "circle", "end", "fixed", "handedOn", "named", "own", "single", "twice")
        val both = listOf("either", "several")
        val open = listOf("asked", "beside", "given", "gives", "loaded", "round", "sometimes")
        val file = code(
            """
            interface Tool { void use(); }
            class Saw implements Tool { public void use() { int a = 1; } }
            class Pen implements Tool { public void use() { int a = 2; } }
            final class Axe implements Tool { public void use() { int a = 3; } }
            class Make {
                private static Tool one;
                static Tool saw() { return new Saw(); }
                static Tool single() { if (one == null) one = new Saw(); return one; }
                static Tool either(boolean a) { if (a) return new Saw(); return new Pen(); }
                static Tool gives(Tool tool) { return tool; }
                static Tool sometimes(Tool tool) { if (tool == null) return new Saw(); return tool; }
                static Tool named() { Runnable later = () -> { return; }; Tool made = new Saw(); return made; }
                static native Tool load();
                final Tool end() { return new Saw(); }
                Tool asked() { return new Saw(); }
            }
            class Better extends Make { Tool asked() { return new Pen(); } }
            final class Last { Tool saw() { return new Saw(); } }
            @RestController class Api {
                Make make;
                private Tool never;
                private Tool own() { return Make.saw(); }
                private Tool circle(int a) { return a > 0 ? circle(a - 1) : new Saw(); }
                @PostMapping("/cast") void cast() { Tool tool = (Tool) new Saw(); tool.use(); }
                @PostMapping("/handedOn") void handedOn() { Tool first = new Saw(); Tool tool = first; tool.use(); }
                @PostMapping("/round") void round(Tool any) { Tool a = any; Tool b = a; a = b; b.use(); }
                @PostMapping("/twice") void twice() { Make.saw().use(); Tool tool = Make.saw(); tool.use(); }
                @PostMapping("/single") void single() { Make.single().use(); }
                @PostMapping("/named") void named() { Make.named().use(); }
                @PostMapping("/fixed") void fixed(Last last) { last.saw().use(); }
                @PostMapping("/end") void end() { make.end().use(); }
                @PostMapping("/own") void own(int a) { own().use(); }
                @PostMapping("/either") void either(boolean a) { Make.either(a).use(); }
                @PostMapping("/several") void several(boolean a) { Tool tool = a ? Make.saw() : (Tool) (new Pen()); tool.use(); }
                @PostMapping("/gives") void gives() { Make.gives(new Saw()).use(); }
                @PostMapping("/sometimes") void sometimes(Tool tool) { Make.sometimes(tool).use(); }
                @PostMapping("/beside") void beside(boolean a) { Tool tool = a ? never : new Saw(); tool.use(); }
                @PostMapping("/loaded") void loaded(boolean a) { Tool tool = a ? new Saw() : Make.load(); tool.use(); }
                @PostMapping("/circle") void circle() { circle(1).use(); }
                @PostMapping("/asked") void asked() { make.asked().use(); }
                @PostMapping("/given") void given(Tool tool) { ((Tool) tool).use(); }
            }
            """,
        )
        for (walk in listOf(::up, ::ways)) {
            fun from(name: String) = requests(walk(file, name)).map { it.removePrefix("/") }.sorted()
            assertEquals("Axe", open, from("Axe.use"))
            assertEquals("Pen", (open + both).sorted(), from("Pen.use"))
            assertEquals("Saw", (open + both + known).sorted(), from("Saw.use"))
        }
        for (name in known + both + open) {
            val from = PsiTreeUtil.findChildrenOfType(file, PsiMethod::class.java).single { it.name == name && it.containingClass?.name == "Api" && it.annotations.isNotEmpty() }
            val runs = when (name) { in open -> listOf("Axe.use", "Pen.use", "Saw.use"); in both -> listOf("Pen.use", "Saw.use"); else -> listOf("Saw.use") }
            assertEquals("down from $name", runs, CallGraphBuilder(project, GraphLimits(calleeDepth = 1)).calleesDown(from).map { it.method.display }.filter { it.endsWith(".use") }.sorted())
        }
    }

    /** A variable that is given nothing but a lambda or a method reference runs no class of the project; beside a new object, both are named. */
    fun testAVariableWithALambdaRunsNoClass() {
        val file = code(
            """
            interface Rule { boolean ok(int it); default boolean both() { return ok(1); } }
            class Price implements Rule { public boolean ok(int it) { return it > 1; } }
            class Stock implements Rule { public boolean ok(int it) { return it > 2; } }
            class Web {
                private final Rule field = it -> true;
                boolean lambda() { Rule rule = it -> true; return rule.ok(1); }
                boolean kept() { return field.both(); }
                boolean named() { Rule rule = this::check; return rule.ok(1); }
                boolean check(int it) { return true; }
                boolean either(boolean a) { Rule rule = a ? new Price() : it -> true; return rule.ok(1); }
                boolean made() { Rule rule = new Price(); return rule.both(); }
                boolean any(Rule rule) { return rule.ok(1); }
            }
            """,
        )
        val all = "one of these runs: Price, Stock, a lambda or method reference"
        val below = mapOf(
            "Rule.both" to listOf("Price.ok · $all", "Stock.ok · $all"), "Web.any" to listOf("Price.ok · $all", "Stock.ok · $all"), "Web.either" to listOf("Price.ok · one of these runs: Price, a lambda or method reference"),
            "Web.kept" to listOf("Rule.both"), "Web.lambda" to listOf("Rule.ok"), "Web.made" to listOf("Rule.both"), "Web.named" to listOf("Rule.ok", "Web.check"),
        )
        for ((name, expected) in below) {
            val from = method(file, name)
            val graph = CallGraphBuilder(project, GraphLimits(calleeDepth = 1))
            val steps = graph.calleesDown(from).map { step -> step.method.display + graph.conditions.getValue(CallTargets.node(from).key to step.method.key).flatten().joinToString("") { " · ${it.full}" } }
            assertEquals("down from $name", expected, steps.sorted())
            assertEquals("Flow from $name", expected.map { it.substringBefore(" ·") }, lines(CallSequenceBuilder(project, 1).build(from).events).map(String::trim).filterNot { it.startsWith("[") }.sorted())
        }
        fun callers(name: String) = CallGraphBuilder(project).callers(CallGraphBuilder.MethodCode(method(file, name))).map { it.code.node.display }.sorted()
        assertEquals(listOf("Rule.both", "Web.any", "Web.either"), callers("Price.ok"))
        assertEquals(listOf("Rule.both", "Web.any"), callers("Stock.ok"))
        assertEquals(listOf("Web.kept", "Web.made"), callers("Rule.both"))
        val within = lines(CallSequenceBuilder(project, 3).build(method(file, "Web.made")).events).map(String::trim).filterNot { it.startsWith("[") }
        assertEquals("on a new Price, both() asks that one", listOf("Rule.both", "Price.ok"), within)
    }

    /** `Task it = new Machine<Order>()`: the variable's own type says nothing of orders, but the object is a machine of them (found with random programs that are run). */
    fun testTheBracketsOfANewObjectAreKnownToo() {
        val orders = listOf("cast", "castTwo", "exactly", "field", "handed", "kept", "limit", "made", "own", "part", "twoTypes")
        val hosts = listOf("hosts", "other")
        val both = listOf("beside", "diamond", "either", "limited", "open", "given")
        val file = code(
            """
            class Thing { }
            class Order extends Thing { }
            class Host extends Thing { }
            interface Listener<V> { void changed(V v); }
            class OrderListener implements Listener<Order> { public void changed(Order v) { int a = 1; } }
            class HostListener implements Listener<Host> { public void changed(Host v) { int a = 2; } }
            interface Task { void run(); }
            interface Named<N> extends Task { }
            class Machine<V> implements Task { Listener<V> listener; public void run() { listener.changed(null); } }
            class Two<N, V> implements Named<N> { Listener<V> listener; public void run() { listener.changed(null); } }
            class Make {
                static Task orders() { return new Machine<Order>(); }
                static <X> Task open() { return new Machine<X>(); }
                static <X extends Order> Task limit() { return new Machine<X>(); }
            }
            class Keeper<T extends Thing> {
                private final Task open = new Machine<T>();
                private final Machine<T> kept = new Machine<T>();
                private final Named<T> two = new Two<T, Order>();
                void open() { open.run(); }
                void two() { two.run(); }
                private final Named<T> sure = (Named<T>) new Two<T, Order>();
                void sure() { sure.run(); }
                void kept() { kept.run(); }
            }
            @RestController class Api {
                Keeper<Order> keeper;
                private final Task field = new Machine<Order>();
                private Task own() { return new Machine<Order>(); }
                @PostMapping("/field") void field() { field.run(); }
                @PostMapping("/own") void own(int a) { own().run(); }
                @PostMapping("/made") void made() { Make.orders().run(); }
                @PostMapping("/handed") void handed() { Task first = new Machine<Order>(); Task it = first; it.run(); }
                @PostMapping("/part") void part() { Named<Host> it = new Two<Host, Order>(); it.run(); }
                @PostMapping("/exactly") void exactly() { Machine<? extends Object> it = new Machine<Order>(); it.run(); }
                @PostMapping("/limit") void limit() { Make.limit().run(); }
                @PostMapping("/kept") void kept() { keeper.kept(); }
                @PostMapping("/twoTypes") void twoTypes(Keeper<Host> keeper) { keeper.two(); }
                @PostMapping("/cast") void cast() { Machine<?> it = (Machine<?>) new Machine<Order>(); it.run(); }
                @PostMapping("/castTwo") void castTwo(Keeper<Host> keeper) { keeper.sure(); }
                @PostMapping("/hosts") void hosts() { Task it = new Machine<Host>(); it.run(); }
                @PostMapping("/other") void other() { Named<Order> it = new Two<Order, Host>(); it.run(); }
                @PostMapping("/either") void either(boolean a) { Task it = a ? new Machine<Order>() : new Machine<Host>(); it.run(); }
                @PostMapping("/open") void open() { Make.open().run(); }
                @PostMapping("/limited") void limited() { keeper.open(); }
                @PostMapping("/diamond") void diamond() { Task it = new Machine<>(); it.run(); }
                @PostMapping("/beside") void beside(boolean a) { Task it = a ? new Machine<Order>() : new Machine<>(); it.run(); }
                @PostMapping("/given") void given(boolean a, Task task) { Task it = a ? new Machine<Order>() : task; it.run(); }
            }
            """,
        )
        for (walk in listOf(::up, ::ways)) {
            assertEquals("orders", (orders + both).sorted(), requests(walk(file, "OrderListener.changed")).map { it.removePrefix("/") }.sorted())
            assertEquals("hosts", (hosts + both).sorted(), requests(walk(file, "HostListener.changed")).map { it.removePrefix("/") }.sorted())
        }
        fun below(nodes: List<CalleeNode>): Set<String> = nodes.flatMapTo(sortedSetOf()) { below(it.callees) + it.method.display }
        for (name in orders + hosts + both) {
            val from = PsiTreeUtil.findChildrenOfType(file, PsiMethod::class.java).single { it.name == name && it.containingClass?.name == "Api" && it.annotations.isNotEmpty() }
            val runs = when (name) { in orders -> listOf("OrderListener.changed"); in hosts -> listOf("HostListener.changed"); else -> listOf("HostListener.changed", "OrderListener.changed") }
            assertEquals("down from $name", runs, below(CallGraphBuilder(project, GraphLimits(calleeDepth = 4)).calleesDown(from)).filter { it.endsWith(".changed") })
            assertEquals("Flow from $name", runs, lines(CallSequenceBuilder(project, 4).build(from).events).map(String::trim).filter { it.endsWith(".changed") }.distinct().sorted())
        }
    }

    /** What Lombok writes can set a field to something else: a setter or a builder a private one, a constructor beside the written one a final one without a value. */
    fun testLombokCanSetAFieldToo() {
        val kinds = listOf(
            Triple("private Tool tool = new Saw();", "Private", listOf("Data", "Setter", "Builder", "SuperBuilder", "AllArgsConstructor") to listOf("RequiredArgsConstructor", "ToString")),
            Triple("private final Tool tool; %s() { tool = new Saw(); }", "Final", listOf("AllArgsConstructor", "RequiredArgsConstructor", "SuperBuilder") to listOf("Data", "ToString")),
            Triple("private final Tool tool = new Saw();", "Fixed", emptyList<String>() to listOf("Data", "AllArgsConstructor", "RequiredArgsConstructor", "SuperBuilder")),
        )
        val names = kinds.flatMap { it.third.first + it.third.second }.toSet()
        for (name in names) myFixture.addFileToProject("lombok/$name.java", "package lombok; public @interface $name { }")
        fun each(line: (String, String, String) -> String) = kinds.flatMap { (field, kind, by) -> (by.first + by.second).map { line(it, kind + it, field.replace("%s", kind + it)) } }
        val file = code(
            """
            interface Tool { void use(); }
            class Saw implements Tool { public void use() { int a = 1; } }
            class Pen implements Tool { public void use() { int a = 2; } }
            """ + each { by, name, field -> "@lombok.$by @RestController class $name { $field @PostMapping(\"/$name\") void go() { tool.use(); } }" }.joinToString("\n"),
        )
        val open = kinds.flatMap { (_, kind, by) -> by.first.map { kind + it } }.sorted()
        val all = each { _, name, _ -> name }.sorted()
        for (walk in listOf(::up, ::ways)) {
            assertEquals(open, requests(walk(file, "Pen.use")).map { it.removePrefix("/") }.sorted())
            assertEquals(all, requests(walk(file, "Saw.use")).map { it.removePrefix("/") }.sorted())
        }
        for (name in all) {
            val down = CallGraphBuilder(project, GraphLimits(calleeDepth = 4)).calleesDown(method(file, "$name.go")).map { it.method.display }.filter { it.endsWith(".use") }.sorted()
            assertEquals("down from $name", if (name in open) listOf("Pen.use", "Saw.use") else listOf("Saw.use"), down)
        }
    }

    /** Then nothing else is named beside it either, no lambda and no other class; and `try (…)` closes just that one. */
    fun testANewObjectInAVariableIsNoneOfSeveral() = assertSteps(
        """
        Web.all(Rule) → Price.ok(int) · one of these runs: Price, Stock, a lambda or method reference
        Web.all(Rule) → Stock.ok(int) · one of these runs: Price, Stock, a lambda or method reference
        Web.again() → Net.close()
        Web.one() → Price.ok(int)
        Web.read() → File.close()
        """,
        code(
            """
            interface Rule { boolean ok(int it); }
            class Price implements Rule { public boolean ok(int it) { return it > 1; } }
            class Stock implements Rule { public boolean ok(int it) { return it > 2; } }
            abstract class Source implements AutoCloseable { public abstract void close(); }
            class File extends Source { public void close() { int a = 1; } }
            class Net extends Source { public void close() { int a = 2; } }
            class Web {
                Rule any = it -> true;
                boolean all(Rule rule) { return rule.ok(1); }
                boolean one() { Rule rule = new Price(); return rule.ok(1); }
                void read() { try (Source source = new File()) { int a = 3; } }
                void again() { Source source = new Net(); try (source) { int a = 4; } }
            }
            """,
        ),
    )

    /** The variable says which class it is, and its declared type what stands in the brackets: a `Desk<Order>` tells listeners of orders, from its own kind of machine. */
    fun testANewObjectInAVariableOfAGenericClass() {
        val file = code(
            """
            class Order { } class Host { }
            interface Listener<V> { void changed(V it); }
            class OrderListener implements Listener<Order> { public void changed(Order it) { int a = 1; } }
            class HostListener implements Listener<Host> { public void changed(Host it) { int a = 2; } }
            interface Machine<V> { void go(); }
            class Fast<V> implements Machine<V> { Listener<V> one; public void go() { one.changed(null); quick(); } void quick() { int a = 3; } }
            class Slow<V> implements Machine<V> { Listener<V> one; public void go() { one.changed(null); slowly(); } void slowly() { int a = 4; } }
            class Desk<T> { private final Machine<T> machine = new Fast<>(); void open() { machine.go(); } }
            ${endpoints(listOf("open"), "Desk<Order>", "Desk<Host>")}
            """,
        )
        assertOnlyFrom("/a", listOf("open"), file, "OrderListener.changed")
        assertOnlyFrom("/b", listOf("open"), file, "HostListener.changed")
        for (walk in listOf(::up, ::ways)) {
            assertEquals(listOf("/a/open", "/b/open"), requests(walk(file, "Fast.quick")))
            assertEquals(emptyList<String>(), walk(file, "Slow.slowly"))
        }
        assertRuns("Desk.open\n  Fast.go\n    OrderListener.changed\n    Fast.quick", file, "Api.aOpen", depth = 3)
    }

    /** Java lets a class write a method of `T extends Master` with a Master, and one method then serves `save(T)` and an older `save(Master)`. */
    fun testAMethodWrittenWithTheBoundInsteadOfT() = assertSteps(
        """
        Caller.save(Junior) → Store.save(Master)
        Caller.old(Master) → Store.save(Master)
        """,
        code(
            """
            class Master { } class Junior extends Master { }
            interface Old { void save(Master it); }
            interface Saver<T> extends Old { void save(T it); }
            class Store<T extends Master> implements Saver<T> { public void save(Master it) { int a = 1; } }
            class Caller {
                Saver<Junior> saver; Old before;
                void save(Junior it) { saver.save(it); }
                void old(Master it) { before.save(it); }
            }
            """,
        ),
    )
}
