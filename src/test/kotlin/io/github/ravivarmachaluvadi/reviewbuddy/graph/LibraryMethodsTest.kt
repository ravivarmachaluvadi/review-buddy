package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.testing.TestFinder

/**
 * Phase 7o: a method a library declares and a class of the project has its own version of. With MyBatis-Plus, `interface UserService extends
 * IService<User>` gets `save` from the library, and `UserServiceImpl` writes it anew: `users.save(user)` runs the project's code. Until now
 * the call ended at "UserService.save, outside this project", and a change in `UserServiceImpl.save` was shown as something only the
 * library calls, not under `POST /users`. Found on Apache CloudStack (`Outcome extends Future`); Gravitee has hundreds of such calls.
 */
class LibraryMethodsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private val iService = "com.baomidou.mybatisplus.extension.service.IService"
    private val serviceImpl = "com.baomidou.mybatisplus.extension.service.impl.ServiceImpl"

    /** Adds each class to a file of its own. */
    private fun add(vararg classes: String, folder: String = "shop") = classes.forEach { text ->
        val name = Regex("(?:class|interface) (\\w+)").find(text)!!.groupValues[1]
        myFixture.addFileToProject("$folder/$name.java", "package shop;\nimport java.util.*;\nimport java.util.function.*;\nimport org.springframework.web.bind.annotation.*;\nimport org.springframework.data.jpa.repository.*;\n$text")
    }

    /** `Web.get`. */
    private fun method(name: String): PsiMethod =
        JavaPsiFacade.getInstance(project).findClass("shop." + name.substringBefore('.'), GlobalSearchScope.projectScope(project))!!.findMethodsByName(name.substringAfter('.'), false).single()

    /** The steps below a method, each with "outside" when it is the library's, and with the versions one of which runs. */
    private fun down(name: String): List<String> {
        val graph = CallGraphBuilder(project, GraphLimits(calleeDepth = 1))
        val from = CallTargets.node(method(name)).key
        return graph.calleesDown(method(name)).map { step ->
            val under = graph.conditions.getValue(from to step.method.key).flatten().joinToString(" › ") { it.full }
            step.method.display + (if (step.method.outsideProject) " outside" else "") + if (under.isEmpty()) "" else " · $under"
        }
    }

    private fun up(name: String) = CallGraphBuilder(project).callersUp(method(name)).entryPaths.map { path -> "${path.entryPoint.label}: " + path.methods.joinToString(" → ") { it.display } }.sorted()

    /** Where [method] is called from, as the number beside it counts. */
    private fun callersOf(method: PsiMethod) = CallTargets.callsOf(method, GlobalSearchScope.projectScope(project), viaImplementations = true)
        .map { CallTargets.node(PsiTreeUtil.getParentOfType(it, PsiMethod::class.java)!!).display }.sorted()

    private fun ways(name: String) = WayFinder(project).find(method(name)).ways.filter { it.entryPoint != null }.map { way -> "${way.entryPoint!!.label}: " + way.methods.joinToString(" → ") { it.display } }.sorted()

    /** What "Flow from here" draws, a block's branches by their labels. */
    private fun here(name: String): List<String> {
        fun lines(events: List<SeqEvent>): List<String> = events.flatMap { event ->
            when (event) {
                is SeqCall -> listOf(event.method.display + if (event.method.outsideProject) " outside" else "") + lines(event.inner)
                is SeqBlock -> event.branches.flatMap { listOf("[${it.label}]") + lines(it.events) }
                is SeqSend -> emptyList()
            }
        }
        return lines(CallSequenceBuilder(project, 6).build(method(name)).events)
    }

    private fun assertWays(name: String, vararg expected: String) {
        assertEquals("up", expected.toList(), up(name))
        assertEquals("ways", expected.toList(), ways(name))
    }

    private fun addServices() = add(
        "public class User { }", "public class Order { }",
        "public interface UserService extends $iService<User> { }", "public interface OrderService extends $iService<Order> { }",
        "public class UserServiceImpl extends $serviceImpl<Object, User> implements UserService { @Override public boolean save(User user) { check(user); return super.save(user); } void check(User user) { } }",
        "public class OrderServiceImpl extends $serviceImpl<Object, Order> implements OrderService { }",
    )

    fun testTheProjectsVersionOfALibrarysMethodRuns() {
        addServices()
        add(
            "@RestController public class Web { UserService users; OrderService orders;" +
                " @PostMapping(\"/users\") public void user(User user) { users.save(user); users.getById(1L); }" +
                " @PostMapping(\"/orders\") public void order(Order order) { orders.save(order); } }",
        )
        assertEquals(listOf("UserServiceImpl.save", "UserService.getById outside"), down("Web.user"))
        assertEquals(listOf("OrderService.save outside"), down("Web.order"))
        assertEquals(listOf("UserServiceImpl.save", "UserServiceImpl.check", "UserService.getById outside"), here("Web.user"))
        assertEquals("super.save() is the library's", listOf("UserServiceImpl.check"), down("UserServiceImpl.save"))
        assertWays("UserServiceImpl.save", "POST /users: Web.user → UserServiceImpl.save")
        assertWays("UserServiceImpl.check", "POST /users: Web.user → UserServiceImpl.save → UserServiceImpl.check")
    }

    /** Held as what both extend, either can run: the version a class has, and the library's in a class without one. The object decides, where it is known. */
    fun testTheLibrarysVersionCanRunToo() {
        add(
            "public class Car { }", "public class Van { }",
            "public abstract class BaseService<T> extends $serviceImpl<Object, T> { void all(T what) { save(what); } }",
            "public class CarService extends BaseService<Car> { }",
            "public class VanService extends BaseService<Van> { @Override public boolean save(Van van) { van(); return true; } void van() { } }",
            "@RestController public class Web { CarService cars; VanService vans; BaseService<?> any;" +
                " @GetMapping(\"/car\") public void car() { cars.all(null); } @GetMapping(\"/van\") public void van() { vans.all(null); } @GetMapping(\"/any\") public void any() { any.save(null); } }",
        )
        val either = "one of these runs: VanService, BaseService"
        assertEquals(listOf("VanService.save · $either", "BaseService.save outside · $either"), down("BaseService.all"))
        assertEquals(listOf("VanService.save · $either", "BaseService.save outside · $either"), down("Web.any"))
        assertEquals(listOf("[one of these runs: VanService]", "VanService.save", "VanService.van", "[BaseService]", "BaseService.save outside"), here("Web.any"))
        assertEquals(listOf("BaseService.all", "BaseService.save outside"), here("Web.car"))
        assertEquals(listOf("BaseService.all", "VanService.save", "VanService.van"), here("Web.van"))
        assertWays("VanService.van", "GET /any: Web.any → VanService.save → VanService.van", "GET /van: Web.van → BaseService.all → VanService.save → VanService.van")
    }

    /** Nothing overrides what a final class or a record has; the calls of the library's method run it all the same (Gravitee's `StreamableProcessorDecorator`). */
    fun testAFinalClassAndARecordHaveCallersToo() {
        add(
            "public interface Handler extends Consumer<String> { }",
            "public final class LogHandler implements Handler { @Override public void accept(String text) { } }",
            "public class MailHandler implements Handler { @Override public final void accept(String text) { } }",
            "@RestController public class Web { Handler handler; @GetMapping(\"/run\") public void run() { handler.accept(\"\"); } }",
        )
        myFixture.addFileToProject("shop/PageHandler.java", "package shop;\npublic record PageHandler(int page) implements Handler { public void accept(String text) { } }")
        for (cls in listOf("LogHandler", "MailHandler", "PageHandler")) {
            assertTrue(cls, down("Web.run").any { it.startsWith("$cls.accept ·") })
            assertWays("$cls.accept", "GET /run: Web.run → $cls.accept")
        }
    }

    /** `catch (StockException | PriceException e)`: Java says it is what they have in common, but only these two are caught (Gravitee's `verifyApiDeployment`). */
    fun testAMethodOfSeveralExceptionsCaughtTogether() {
        add(
            "public abstract class ShopException extends RuntimeException { }",
            "public class StockException extends ShopException { @Override public String getMessage() { return stock(); } String stock() { return \"\"; } }",
            "public class PriceException extends ShopException { }",
            "public class LateException extends ShopException { @Override public String getMessage() { return \"late\"; } }",
            "@RestController public class Web { @GetMapping(\"/run\") public void run() { try { sell(); } catch (StockException | PriceException e) { e.getMessage(); } } void sell() { } }",
        )
        assertEquals(listOf("Web.sell", "StockException.getMessage · on StockException | PriceException › one of these runs: StockException, ShopException"), down("Web.run"))
        assertWays("StockException.stock", "GET /run: Web.run → StockException.getMessage → StockException.stock")
        assertWays("LateException.getMessage")
    }

    /** `T extends Comparable<T>`: T is written in the project and still is Java's type; only a child that names one of the project's says more (Gravitee's `NumericRangeAccumulator`). */
    fun testATypeParameterIsNoTypeOfTheProject() {
        add(
            "public interface Amount extends Comparable<Amount> { }",
            "public class Price implements Amount { @Override public int compareTo(Amount other) { return 0; } }",
            "public class Range<T extends Comparable<T>> { T low; T high; boolean empty() { return low.compareTo(high) > 0; } static <C extends Comparable<C>> int order(C a, C b) { return a.compareTo(b); } }",
            "public interface Plugin extends Supplier<String> { }",
            "public class MailPlugin implements Plugin { @Override public String get() { return null; } }",
            "public interface Text extends Supplier<String> { }",
            "public class OtherText implements Text { @Override public String get() { return null; } }",
            "public abstract class Plugins<P extends Supplier<String>> { P plugin; String name() { return plugin.get(); } <Q extends Plugin> String own(Q one) { return one.get(); } }",
            "public class MailPlugins extends Plugins<Plugin> { }",
            "@RestController public class Web { Range<Integer> range; MailPlugins plugins; @GetMapping(\"/empty\") public void empty() { range.empty(); Range.order(1, 2); }" +
                " @GetMapping(\"/name\") public void name() { plugins.name(); } @GetMapping(\"/own\") public void own() { plugins.own(null); } }",
        )
        assertEquals(emptyList<String>(), down("Range.empty") + down("Range.order"))
        assertWays("Price.compareTo")
        assertEquals(listOf("MailPlugin.get"), down("Plugins.name"))
        assertWays("MailPlugin.get", "GET /name: Web.name → Plugins.name → MailPlugin.get", "GET /own: Web.own → Plugins.own → MailPlugin.get")
        assertWays("OtherText.get")
    }

    /** `Lease` leaves `close()` to the library's interface, and `var` names no class at all: `try (…)` ends with the project's version just the same. */
    fun testAResourceWhoseCloseTheLibraryDeclares() {
        add(
            "public interface Lease extends AutoCloseable { }",
            "public class RoomLease implements Lease { @Override public void close() { free(); } void free() { } }",
            "public class CarLease implements Lease { @Override public void close() { } }",
            "public class Desk { Lease any() { return null; } RoomLease room() { return null; } CarLease car() { return null; } }",
            "@RestController public class Web { Desk desk; @GetMapping(\"/named\") public void named() throws Exception { try (Lease lease = desk.any()) { } }" +
                " @GetMapping(\"/room\") public void room() throws Exception { try (final var lease = desk.room()) { } }" +
                " @GetMapping(\"/car\") public void car() throws Exception { try (var lease = desk.car()) { var other = 1; } } }",
            "@RestController public class Quick { Desk desk; @GetMapping(\"/var\") public void inferred() throws Exception { try (var lease = desk.any()) { } } }",
        )
        assertEquals(listOf("Desk.any", "CarLease.close", "RoomLease.close"), down("Quick.inferred").map { it.substringBefore(" ·") })
        assertWays("RoomLease.free", *listOf("named: Web.named", "room: Web.room", "var: Quick.inferred").map { "GET /$it → RoomLease.close → RoomLease.free" }.toTypedArray())
    }

    /** trino #32070: `try (Closeable back = action::run)` closes no stream of the project. What is kept as the library's type isn't followed, up as little as down. */
    fun testAResourceKeptAsTheLibrarysType() {
        add(
            "public abstract class Stream implements java.io.Closeable { }",
            "public class FileStream extends Stream { @Override public void close() { flush(); } void flush() { } }",
            "public class Keeper<C extends java.io.Closeable> { C kept; void end() throws Exception { try (C one = kept) { } } }",
            "public class StreamKeeper extends Keeper<Stream> { }", "public class AnyKeeper extends Keeper<java.io.Closeable> { }",
            "@interface Kept { }", "public class Room<A, @Kept C extends java.io.Closeable> { void leave(C door) throws Exception { try (C one = door) { } } }", "public class StreamRoom extends Room<String, Stream> { }",
            "public class Box<C extends java.io.Closeable> { void shut(C lid) throws Exception { try (C one = lid) { } } }",
            "@RestController public class Web { Stream stream; Runnable action; StreamKeeper streams; AnyKeeper any; StreamRoom room; Box<java.io.Closeable> box;" +
                " @GetMapping(\"/box\") public void box() throws Exception { box.shut(null); }" +
                " @GetMapping(\"/back\") public void back() throws Exception { try (java.io.Closeable back = action::run) { } }" +
                " @GetMapping(\"/given\") public void given(java.io.Closeable given) throws Exception { try (given) { } }" +
                " @GetMapping(\"/own\") public void own() throws Exception { try (Stream own = stream) { } }" +
                " @GetMapping(\"/streams\") public void streams() throws Exception { streams.end(); }" +
                " @GetMapping(\"/any\") public void any() throws Exception { any.end(); } @GetMapping(\"/room\") public void room() throws Exception { room.leave(null); } }",
        )
        assertEquals(emptyList<String>(), down("Web.back") + down("Web.given"))
        assertEquals(listOf("FileStream.close"), down("Web.own").map { it.substringBefore(" ·") })
        assertEquals(listOf("Keeper.end", "FileStream.close", "FileStream.flush"), here("Web.streams"))
        assertEquals(listOf("Keeper.end"), here("Web.any").filterNot { "outside" in it })
        assertEquals("nothing says that a Box closes a Stream", listOf("Box.shut"), here("Web.box").filterNot { "outside" in it })
        assertEquals(listOf("Keeper.end", "Room.leave", "Web.own"), callersOf(method("FileStream.close")))
        assertWays(
            "FileStream.flush", "GET /own: Web.own → FileStream.close → FileStream.flush", "GET /room: Web.room → Room.leave → FileStream.close → FileStream.flush",
            "GET /streams: Web.streams → Keeper.end → FileStream.close → FileStream.flush",
        )
    }

    /** The project's own class is in a jar too, and IntelliJ finds the jar's for a `try (…)`: it ends with the project's `close()` all the same. */
    fun testAResourceThatAJarHoldsToo() {
        val name = "org.springframework.context.ConfigurableApplicationContext"
        myFixture.addFileToProject(name.replace('.', '/') + ".java", "package org.springframework.context;\npublic interface ConfigurableApplicationContext extends java.io.Closeable { default void close() { stop(); } default void stop() { } }")
        add("public class App implements $name { }", "@RestController public class Web { @GetMapping(\"/app\") public void app() { try (App one = new App()) { } } @GetMapping(\"/any\") public void any($name given) { try (given) { } } }")
        val own = JavaPsiFacade.getInstance(project).findClasses(name, GlobalSearchScope.projectScope(project)).single()
        assertNotSame("this test needs the jar's to be the one that is found", own, (method("Web.any").parameterList.parameters.single().type as PsiClassType).resolve())
        assertEquals(listOf("Web.any", "Web.app"), callersOf(own.findMethodsByName("close", false).single()))
        val ways = CallGraphBuilder(project).callersUp(own.findMethodsByName("stop", false).single()).entryPaths.map { path -> path.methods.joinToString(" → ") { it.display } }
        assertEquals(listOf("Web.any", "Web.app").map { "$it → ConfigurableApplicationContext.close → ConfigurableApplicationContext.stop" }, ways.sorted())
    }

    /** Of two children, one names the project's type and one the library's: only calls on the project's are followed, up as well as down. */
    fun testAChildThatNamesALibrarysType() {
        add(
            "public interface Text extends Supplier<String> { }",
            "public class MailText implements Text { @Override public String get() { return null; } }",
            "public abstract class Page<S extends Supplier<String>> { S text; String show() { return text.get(); } }",
            "public class MailPage extends Page<Text> { }", "public class AnyPage extends Page<Supplier<String>> { }",
            "@RestController public class Web { MailPage mail; AnyPage any; @GetMapping(\"/mail\") public void mail() { mail.show(); } @GetMapping(\"/any\") public void any() { any.show(); } }",
        )
        assertEquals(listOf("Page.show", "MailText.get"), here("Web.mail"))
        assertEquals(listOf("Page.show"), here("Web.any").filterNot { "outside" in it })
        assertWays("MailText.get", "GET /mail: Web.mail → Page.show → MailText.get")
    }

    /** JeecgBoot's: the controller's parent calls the service its child names in angle brackets. */
    fun testAServiceNamedInAngleBrackets() {
        addServices()
        add(
            "public abstract class BaseController<T, S extends $iService<T>> { S service; void add(T what) { service.save(what); } }",
            "@RestController public class UserController extends BaseController<User, UserService> { @PostMapping(\"/users\") public void users(User user) { add(user); } }",
            "@RestController public class OrderController extends BaseController<Order, OrderService> { @PostMapping(\"/orders\") public void orders(Order order) { add(order); } }",
        )
        assertEquals(listOf("BaseController.add", "UserServiceImpl.save", "UserServiceImpl.check"), here("UserController.users"))
        assertEquals(listOf("BaseController.add", "IService.save outside"), here("OrderController.orders"))
        assertEquals(listOf("UserServiceImpl.save · one of these runs: UserServiceImpl, IService", "IService.save outside · one of these runs: UserServiceImpl, IService"), down("BaseController.add"))
        assertWays("UserServiceImpl.check", "POST /users: UserController.users → BaseController.add → UserServiceImpl.save → UserServiceImpl.check")
    }

    /** What Java itself declares: followed on a type of the project, but not on Java's (any `Supplier.get()` would be a call of each), and never what every object has. */
    fun testAMethodJavaItselfDeclares() {
        add(
            "public interface Outcome<T> extends Supplier<T> { }",
            "public class OutcomeImpl<T> implements Outcome<T> { public T get() { leave(); return null; } void leave() { } public String toString() { return text(); } String text() { return \"\"; } }",
            "public class Other implements Supplier<String> { public String get() { return null; } }",
            "@RestController public class Web { Outcome<String> outcome; Supplier<String> any;" +
                " @GetMapping(\"/outcome\") public void outcome() { outcome.get(); } @GetMapping(\"/any\") public void any() { any.get(); } @GetMapping(\"/text\") public void text() { outcome.toString(); } }",
        )
        assertEquals(listOf("OutcomeImpl.get"), down("Web.outcome"))
        assertEquals(emptyList<String>(), down("Web.any"))
        assertEquals(emptyList<String>(), down("Web.text"))
        assertWays("OutcomeImpl.leave", "GET /outcome: Web.outcome → OutcomeImpl.get → OutcomeImpl.leave")
        assertWays("Other.get")
        val why = NoEntryPoint.why(listOf(CallGraphBuilder(project).callersUp(method("OutcomeImpl.text"))), 8)
        assertEquals("may be called through Object.toString, whose calls aren't followed (OutcomeImpl.toString)", why)
    }

    /** What every object has is no step in "Flow from here" either, neither the project's version nor Java's. */
    fun testFlowFromHereLeavesOutWhatEveryObjectHas() {
        add(
            "public interface Outcome<T> extends Supplier<T> { }",
            "public class OutcomeImpl<T> implements Outcome<T> { public T get() { return null; } public String toString() { return \"\"; } }",
            "@RestController public class Web { Outcome<String> outcome; @GetMapping(\"/text\") public void text() { outcome.toString(); outcome.get(); } }",
        )
        assertEquals(listOf("OutcomeImpl.get"), here("Web.text"))
    }

    /** A test that calls the service through its interface tests the class's own version. */
    fun testATestThatCallsTheInterfaceReachesTheVersion() {
        addServices()
        add("class UserServiceTest { UserService users = new UserServiceImpl(); @org.junit.jupiter.api.Test void saves() { users.save(new User()); } }", folder = "src/test/java/shop")
        assertEquals(listOf("UserServiceTest.saves"), TestFinder(project).find(method("UserServiceImpl.save")).tests.map { it.display })
    }

    /** A call the branch adds is marked where the walk down shows it: at the class's own version, or at the library's when there is none. */
    fun testACallTheBranchAddsIsMarked() {
        addServices()
        fun web(body: String) = "package shop;\nimport org.springframework.web.bind.annotation.*;\n@RestController public class Web { UserService users; OrderService orders; @PostMapping(\"/users\") public void user(User user, Order order) { $body } }"
        val map = DemoShop.flowMap(myFixture, listOf(DemoShop.Changed("shop/Web.java", web("users.getById(1L);"), web("users.getById(1L); users.save(user); orders.save(order);"))), emptyMap())
        assertEquals(
            listOf("UserService.getById", "UserServiceImpl.save new", "OrderService.save new"),
            map.flows.single().root.children.map { it.method.display + if (it.newCall) " new" else "" },
        )
    }

    /** Where the way shown ends, "goes further" is said when the project's own code goes on: in its version, not in the library's. */
    fun testWhetherAWayGoesFurther() {
        addServices()
        add("public class Web { UserService users; OrderService orders; void user(User user) { users.save(user); } void order(Order order) { orders.save(order); } }")
        assertTrue(CallTargets.callsMore(method("Web.user")))
        assertFalse(CallTargets.callsMore(method("Web.order")))
    }

    private val jpa = "org.springframework.data.jpa.repository.JpaRepository"

    /**
     * The other way round: the project's own interface declares the method, and the repository declares it anew for the library, with its query.
     * That line is what runs, though it has no code. Callers know only `OrderPort` (Syncope, hawkbit). Without a line of its own the interface's stays.
     */
    fun testAQueryDeclaredAnewForTheProjectsInterface() {
        add(
            "public class Order { }", "public interface OrderPort { Order find(String number); Order plain(String number); }",
            "public interface OrderRepository extends $jpa<Order, Long>, OrderPort { @Query(\"select o from Order o\") @Override Order find(String number); }",
            "public class OrderService { OrderPort orders; public void get() { orders.find(null); } public void plain() { orders.plain(null); } }",
            "@RestController public class Web { OrderService service; @GetMapping(\"/get\") public void get() { service.get(); } @GetMapping(\"/plain\") public void plain() { service.plain(); } }",
        )
        assertEquals(listOf("OrderRepository.find"), down("OrderService.get"))
        assertEquals(listOf("OrderPort.plain"), down("OrderService.plain"))
        assertEquals(listOf("OrderService.get", "OrderRepository.find"), here("Web.get"))
        assertWays("OrderRepository.find", "GET /get: Web.get → OrderService.get → OrderRepository.find")
        assertWays("OrderPort.plain", "GET /plain: Web.plain → OrderService.plain → OrderPort.plain")
    }

    /** Beside a class of the project either can run, but not on something held as the repository; and each service knows its own one. */
    fun testAQueryBesideAClass() {
        add(
            "public class Order { }", "public class Car { }", "public interface Port<T> { T find(String number); }",
            "public interface OrderRepository extends $jpa<Order, Long>, Port<Order> { @Query(\"o\") @Override Order find(String number); }",
            "public interface CarRepository extends $jpa<Car, Long>, Port<Car> { @Query(\"c\") @Override Car find(String number); }",
            "public class OrdersInMemory implements Port<Order> { public Order find(String number) { return null; } }",
            "public abstract class BaseService<T, R extends Port<T>> { R port; void one() { port.find(null); } }",
            "public class OrderService extends BaseService<Order, OrderRepository> { }", "public class CarService extends BaseService<Car, CarRepository> { }",
            "@RestController public class Web { Port<Order> orders; OrderRepository own; OrderService service; CarService cars; @GetMapping(\"/any\") public void any() { orders.find(null); }" +
                " @GetMapping(\"/own\") public void own() { own.find(null); } @GetMapping(\"/order\") public void order() { service.one(); } @GetMapping(\"/car\") public void car() { cars.one(); } }",
        )
        val either = "one of these runs: OrderRepository, OrdersInMemory"
        assertEquals(listOf("OrderRepository.find · $either", "OrdersInMemory.find · $either"), down("Web.any"))
        assertEquals(listOf("OrderRepository.find"), down("Web.own"))
        assertEquals("a library can hand over to a class of the project", listOf("BaseService.one", "[one of these runs: OrderRepository]", "OrderRepository.find", "[OrdersInMemory]", "OrdersInMemory.find"), here("Web.order"))
        assertEquals(listOf("BaseService.one", "CarRepository.find"), here("Web.car"))
        assertWays("CarRepository.find", "GET /car: Web.car → BaseService.one → CarRepository.find")
        assertWays("OrdersInMemory.find", "GET /any: Web.any → OrdersInMemory.find", "GET /order: Web.order → BaseService.one → OrdersInMemory.find")
    }

    /** An interface of which the project has a class, or writes a lambda, declares nothing that runs; nor does one that nothing says a library reads. */
    fun testADeclarationTheProjectFillsItself() {
        add(
            "public interface Step { void go(); }", "public interface LoudStep extends Step { @Override void go(); }", "public class LoudStepImpl implements LoudStep { public void go() { } }",
            "public interface Quick extends Step { @Override void go(); }",
            "public interface Unused extends Step { @Override void go(); }", "@org.apache.ibatis.annotations.Mapper public interface Mapped extends Step { @Override void go(); }",
            "@RestController public class Web { Step step; Quick quick = () -> { }; @GetMapping(\"/go\") public void go() { step.go(); } }",
        )
        val either = "one of these runs: LoudStepImpl, Mapped, a lambda or method reference"
        assertEquals(listOf("LoudStepImpl.go · $either", "Mapped.go · $either"), down("Web.go"))
        assertWays("Unused.go")
        assertWays("LoudStep.go")
        assertWays("Quick.go")
    }

    /** An annotation can say that a library reads the declaration, but not one about null, and not when a class of the project fills the interface. */
    fun testWhichAnnotationsSayThatALibraryReadsIt() {
        add(
            "public @interface NonNull { }", "public @interface Address { }", "public interface Step { Object go(); }",
            "public interface Checked extends Step { @NonNull @Override Object go(); }",
            "public interface Filled extends Step { @Address @Override Object go(); }", "public class FilledStep implements Filled { public Object go() { return null; } }",
            "public interface Remote extends Step { @Address @Override Object go(); }",
            "@RestController public class Web { Step step; @GetMapping(\"/go\") public void go() { step.go(); } }",
        )
        val either = "one of these runs: FilledStep, Remote"
        assertEquals(listOf("FilledStep.go · $either", "Remote.go · $either"), down("Web.go"))
        assertWays("Remote.go", "GET /go: Web.go → Remote.go")
        assertWays("Checked.go")
        assertWays("Filled.go")
    }

    /** An annotated declaration that a class of the project fills has the callers of its name, also where a child says which class it calls. */
    fun testWhoCallsADeclarationThatAClassFills() {
        add(
            "public @interface Address { }", "public interface Port { @Address Object one(); }", "public class OrderPort implements Port { public Object one() { return null; } }",
            "public class Service<P extends Port> { P port; public Object get() { return port.one(); } }", "public class OrderService extends Service<OrderPort> { }",
            "@RestController public class Web { OrderService orders; @GetMapping(\"/one\") public void one() { orders.get(); } }",
        )
        assertWays("Port.one", "GET /one: Web.one → Service.get → Port.one")
    }

    /** Spring Data answers `plain` for the repository; on something that can't be a repository, only the project's code runs. */
    fun testACallOnWhatCanBeNoRepository() {
        add(
            "public class Order { }", "public interface Port { Order plain(String number); }", "public interface OrderRepository extends $jpa<Order, Long>, Port { }",
            "public abstract class Memory implements Port { }", "public class OrderMemory extends Memory { public Order plain(String number) { return null; } }",
            "@RestController public class Web { Port any; Memory memory; @GetMapping(\"/any\") public void any() { any.plain(null); } @GetMapping(\"/memory\") public void memory() { memory.plain(null); } }",
        )
        val either = "one of these runs: Port, OrderMemory"
        assertEquals(listOf("Port.plain · $either", "OrderMemory.plain · $either"), down("Web.any"))
        assertEquals(listOf("OrderMemory.plain"), down("Web.memory"))
        assertWays("Port.plain", "GET /any: Web.any → Port.plain", "GET /memory: Web.memory → Port.plain") // who calls it by the name declared there
    }

    /** `UserService extends NamedService<UserRepository>`: its parent's code asks that repository, never the one of orders, though both have a `findByName`. */
    fun testEachServiceAsksItsOwnRepository() {
        add(
            "public class User { }", "public class Order { }", "public interface Named { Object findByName(String name); }",
            "public interface UserRepository extends $jpa<User, Long>, Named { @Query(\"u\") @Override Object findByName(String name); }",
            "public interface OrderRepository extends $jpa<Order, Long>, Named { @Query(\"o\") @Override Object findByName(String name); }",
            "public class NamedInMemory implements Named { public Object findByName(String name) { return null; } }",
            "public abstract class NamedService<R extends Named> { R names; Object load() { return names.findByName(null); } }",
            "public class UserService extends NamedService<UserRepository> { }", "public class OrderService extends NamedService<OrderRepository> { }",
            "@RestController public class Web { UserService users; OrderService orders; @GetMapping(\"/user\") public void user() { users.load(); } @GetMapping(\"/order\") public void order() { orders.load(); } }",
        )
        assertWays("UserRepository.findByName", "GET /user: Web.user → NamedService.load → UserRepository.findByName")
        assertWays("OrderRepository.findByName", "GET /order: Web.order → NamedService.load → OrderRepository.findByName")
        val beside = listOf("GET /order: Web.order → NamedService.load → NamedInMemory.findByName", "GET /user: Web.user → NamedService.load → NamedInMemory.findByName")
        assertWays("NamedInMemory.findByName", *beside.toTypedArray())
        assertEquals(listOf("NamedService.load", "[one of these runs: NamedInMemory]", "NamedInMemory.findByName", "[UserRepository]", "UserRepository.findByName"), here("Web.user"))
    }

    /** One repository below another, each with its query: a service that has the lower one never runs the upper one's. */
    fun testARepositoryBelowAnotherHasAQueryOfItsOwn() {
        add(
            "public class Order { }", "public interface Port<T> { T find(String number); }",
            "public interface OrderRepository extends $jpa<Order, Long>, Port<Order> { @Query(\"o\") @Override Order find(String number); }",
            "public interface LateRepository extends OrderRepository { @Query(\"l\") @Override Order find(String number); }",
            "public abstract class BaseService<R extends Port<Order>> { R port; void one() { port.find(null); } }",
            "public class OrderService extends BaseService<OrderRepository> { }", "public class LateService extends BaseService<LateRepository> { }",
            "@RestController public class Web { OrderService orders; LateService late; @GetMapping(\"/order\") public void order() { orders.one(); } @GetMapping(\"/late\") public void late() { late.one(); } }",
        )
        assertWays("OrderRepository.find", "GET /order: Web.order → BaseService.one → OrderRepository.find")
        assertWays("LateRepository.find", "GET /late: Web.late → BaseService.one → LateRepository.find", "GET /order: Web.order → BaseService.one → LateRepository.find")
        assertEquals(listOf("BaseService.one", "LateRepository.find"), here("Web.late"))
        assertEquals(listOf("BaseService.one", "[one of these runs: LateRepository]", "LateRepository.find", "[OrderRepository]", "OrderRepository.find"), here("Web.order"))
    }

    /** `findById` with the project's own `@Query`, called through the parent all repositories share. */
    fun testALibrarysMethodDeclaredAnew() {
        add(
            "public class Order { }", "public class Car { }", "public interface BaseRepository<T> extends $jpa<T, Long> { }",
            "public interface OrderRepository extends BaseRepository<Order> { @Query(\"o\") @Override Optional<Order> findById(Long id); }", "public interface CarRepository extends BaseRepository<Car> { }",
            "@RestController public class Web { BaseRepository<Order> orders; BaseRepository<?> any; @GetMapping(\"/order\") public void order() { orders.findById(1L); } @GetMapping(\"/any\") public void any() { any.findById(1L); } }",
        )
        val either = "one of these runs: OrderRepository, BaseRepository"
        assertEquals(listOf("OrderRepository.findById · $either", "BaseRepository.findById outside · $either"), down("Web.any"))
        assertWays("OrderRepository.findById", "GET /any: Web.any → OrderRepository.findById", "GET /order: Web.order → OrderRepository.findById")
    }

    /** One repository has a query of its own, the other keeps the one of the parent both share: a call on the parent can run either. */
    fun testAQueryOnlyOneRepositoryDeclaresAnew() {
        add(
            "public class Order { }", "public class Car { }", "public interface Port<T> { T find(String number); }",
            "public interface BaseRepository<T> extends $jpa<T, Long>, Port<T> { @Query(\"all\") @Override T find(String number); }",
            "public interface OrderRepository extends BaseRepository<Order> { @Query(\"o\") @Override Order find(String number); }", "public interface CarRepository extends BaseRepository<Car> { }",
            "@RestController public class Web { BaseRepository<?> any; CarRepository cars; Port<Car> port; @GetMapping(\"/any\") public void any() { any.find(null); }" +
                " @GetMapping(\"/car\") public void car() { cars.find(null); } @GetMapping(\"/port\") public void port() { port.find(null); } }",
        )
        val either = "one of these runs: BaseRepository, OrderRepository"
        assertEquals(listOf("BaseRepository.find · $either", "OrderRepository.find · $either"), down("Web.any"))
        assertEquals(listOf("BaseRepository.find"), down("Web.car"))
        assertEquals(listOf("BaseRepository.find"), down("Web.port"))
        assertWays("BaseRepository.find", "GET /any: Web.any → BaseRepository.find", "GET /car: Web.car → BaseRepository.find", "GET /port: Web.port → BaseRepository.find")
        assertWays("OrderRepository.find", "GET /any: Web.any → OrderRepository.find")
    }

    /** Syncope's: one repository answers with a query Spring Data reads from the method's name, for the other database a class does. Both are named. */
    fun testAQueryFromTheNameBesideAClass() {
        add(
            "public class Order { }", "public interface OrderPort { List<Order> findLate(); void drop(); }", "public interface JpaOrders extends $jpa<Order, Long>, OrderPort { }",
            "public class MemoryOrders implements OrderPort { public List<Order> findLate() { return null; } public void drop() { } }",
            "@RestController public class Web { OrderPort orders; MemoryOrders memory; @GetMapping(\"/late\") public void late() { orders.findLate(); } @GetMapping(\"/memory\") public void memory() { memory.findLate(); } }",
        )
        val either = "one of these runs: OrderPort, MemoryOrders"
        assertEquals(listOf("OrderPort.findLate · $either", "MemoryOrders.findLate · $either"), down("Web.late"))
        assertEquals(listOf("MemoryOrders.findLate"), down("Web.memory"))
        assertWays("MemoryOrders.findLate", "GET /late: Web.late → MemoryOrders.findLate", "GET /memory: Web.memory → MemoryOrders.findLate")
    }

    /** And the same where the library has the method itself: `findById` of a repository, beside the one a class writes for the other database. */
    fun testALibrarysOwnMethodBesideAClass() {
        add(
            "public class Order { }", "public interface OrderPort { Optional<? extends Order> findById(Long id); }", "public interface JpaOrders extends $jpa<Order, Long>, OrderPort { }",
            "public class MemoryOrders implements OrderPort { public Optional<Order> findById(Long id) { return null; } }",
            "@RestController public class Web { OrderPort orders; MemoryOrders memory; @GetMapping(\"/one\") public void one() { orders.findById(1L); } @GetMapping(\"/memory\") public void memory() { memory.findById(1L); } }",
        )
        val either = "one of these runs: OrderPort, MemoryOrders"
        assertEquals(listOf("OrderPort.findById · $either", "MemoryOrders.findById · $either"), down("Web.one"))
        assertEquals(listOf("MemoryOrders.findById"), down("Web.memory"))
    }
}
