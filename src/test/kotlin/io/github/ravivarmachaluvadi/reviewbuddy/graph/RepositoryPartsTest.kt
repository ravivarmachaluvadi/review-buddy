package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/**
 * Phase 7o: a Spring Data repository with a part written by hand. Spring Data makes the object behind the interface `OrderRepository` while
 * the application runs, and hands the calls of `OrderQueries` over to the class named `OrderQueriesImpl`. No class of the project is both,
 * so by Java's rules alone the call ended at the interface, and "nothing in the code calls OrderQueriesImpl.late" was said of code that
 * runs all the time. Apache Syncope and Gravitee write their repositories so.
 */
class RepositoryPartsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private val spring = "org.springframework.data.jpa.repository.JpaRepository"

    /** Adds each class to a file of its own. */
    private fun add(vararg classes: String) = classes.forEach { text ->
        val name = Regex("(?:class|interface) (\\w+)").find(text)!!.groupValues[1]
        myFixture.addFileToProject("shop/$name.java", "package shop;\nimport java.util.*;\nimport org.springframework.web.bind.annotation.*;\n$text")
    }

    /** `Web.get`. */
    private fun method(name: String): PsiMethod =
        JavaPsiFacade.getInstance(project).findClass("shop." + name.substringBefore('.'), GlobalSearchScope.projectScope(project))!!.findMethodsByName(name.substringAfter('.'), false).single()

    private fun down(name: String) = CallGraphBuilder(project, GraphLimits(calleeDepth = 1)).calleesDown(method(name)).map { it.method.display }

    private fun up(name: String) = CallGraphBuilder(project).callersUp(method(name)).entryPaths.map { path -> "${path.entryPoint.label}: " + path.methods.joinToString(" → ") { it.display } }.sorted()

    private fun ways(name: String) = WayFinder(project).find(method(name)).ways.filter { it.entryPoint != null }.map { way -> "${way.entryPoint!!.label}: " + way.methods.joinToString(" → ") { it.display } }.sorted()

    /** What "Flow from here" draws, the calls only. */
    private fun here(name: String): List<String> {
        fun calls(events: List<SeqEvent>): List<String> = events.flatMap { event ->
            when (event) {
                is SeqCall -> listOf(event.method.display) + calls(event.inner)
                is SeqBlock -> event.branches.flatMap { calls(it.events) }
                is SeqSend -> emptyList()
            }
        }
        return calls(CallSequenceBuilder(project, 6).build(method(name)).events)
    }

    private fun assertWays(name: String, vararg expected: String) {
        assertEquals("up", expected.toList(), up(name))
        assertEquals("ways", expected.toList(), ways(name))
    }

    private fun web(vararg methods: String) = "@RestController public class Web { OrderService service; ${methods.joinToString(" ") { "@GetMapping(\"/$it\") public void $it() { service.$it(); }" }} }"

    private val order = "public class Order { }"
    private val queries = "public interface OrderQueries { List<Order> late(); }"
    private val part = "public class OrderQueriesImpl implements OrderQueries { public List<Order> late() { return read(); } List<Order> read() { return new ArrayList<>(); } }"
    private val repository = "public interface OrderRepository extends $spring<Order, Long>, OrderQueries { }"

    fun testACallOfTheRepositoryRunsItsHandWrittenPart() {
        add(order, queries, part, repository, "public class OrderService { OrderRepository orders; public void late() { orders.late(); orders.save(new Order()); } }", web("late"))
        assertEquals(listOf("OrderQueriesImpl.late", "OrderRepository.save"), down("OrderService.late"))
        assertEquals(listOf("OrderService.late", "OrderQueriesImpl.late", "OrderQueriesImpl.read", "OrderRepository.save"), here("Web.late"))
        assertWays("OrderQueriesImpl.late", "GET /late: Web.late → OrderService.late → OrderQueriesImpl.late")
        assertWays("OrderQueriesImpl.read", "GET /late: Web.late → OrderService.late → OrderQueriesImpl.late → OrderQueriesImpl.read")
    }

    /** The older way: the class has the repository's own name. */
    fun testAPartNamedAfterTheRepository() {
        add(order, queries, part.replace("OrderQueriesImpl", "OrderRepositoryImpl"), repository, "public class OrderService { OrderRepository orders; public void late() { orders.late(); } }", web("late"))
        assertEquals(listOf("OrderRepositoryImpl.late"), down("OrderService.late"))
        assertWays("OrderRepositoryImpl.read", "GET /late: Web.late → OrderService.late → OrderRepositoryImpl.late → OrderRepositoryImpl.read")
    }

    /** Only the class of that name: another one is no part, and an interface of another library has none (a Feign client and the controller it calls elsewhere). */
    fun testOnlyTheNamedClassOfARepositoryIsAPart() {
        add(
            order, queries, part, repository,
            "public class SlowQueries implements OrderQueries { public List<Order> late() { return null; } }",
            "public interface OrderApi { List<Order> all(); }", "public class OrderApiImpl implements OrderApi { public List<Order> all() { return null; } }", "public interface OrderClient extends OrderApi { }",
            "public class OrderService { OrderRepository orders; OrderQueries any; OrderClient client; public void late() { orders.late(); } public void any() { any.late(); } public void all() { client.all(); } }",
            web("late", "any", "all"),
        )
        assertEquals(listOf("OrderQueriesImpl.late"), down("OrderService.late"))
        assertEquals(listOf("OrderQueriesImpl.late", "SlowQueries.late"), down("OrderService.any"))
        assertEquals(listOf("OrderApi.all"), down("OrderService.all"))
        assertWays("SlowQueries.late", "GET /any: Web.any → OrderService.any → SlowQueries.late")
        assertWays("OrderQueriesImpl.late", "GET /any: Web.any → OrderService.any → OrderQueriesImpl.late", "GET /late: Web.late → OrderService.late → OrderQueriesImpl.late")
        assertWays("OrderApiImpl.all")
    }

    /**
     * Syncope's: the code knows only its own `UserDAO`, whose methods the repository gets from its part, which knows nothing of the DAO.
     * Each DAO runs its own repository's part, and one held as the parent of all any of them.
     */
    fun testARepositoryBehindTheProjectsOwnInterface() {
        add(
            "public class Any { }", "public class User extends Any { }", "public class Group extends Any { }",
            "public interface DAO<E extends Any> { <S extends E> S keep(S what); void drop(E what); }",
            "public interface UserDAO extends DAO<User> { List<User> late(); }", "public interface GroupDAO extends DAO<Group> { }",
            "public interface PartOf<E extends Any> { <S extends E> S keep(S what); void drop(E what); }",
            "public abstract class AbstractPart<E extends Any> implements PartOf<E> { public void drop(E what) { gone(); } void gone() { } }",
            "public interface UserRepoExt extends PartOf<User> { List<User> late(); }", "public interface GroupRepoExt extends PartOf<Group> { }",
            "public class UserRepoExtImpl extends AbstractPart<User> implements UserRepoExt { public List<User> late() { return null; } public <S extends User> S keep(S what) { return what; } }",
            "public class GroupRepoExtImpl extends AbstractPart<Group> implements GroupRepoExt { public <S extends Group> S keep(S what) { return what; } public void drop(Group what) { } }",
            "public interface UserRepo extends $spring<User, String>, UserRepoExt, UserDAO { }", "public interface GroupRepo extends $spring<Group, String>, GroupRepoExt, GroupDAO { }",
            "public class OrderService { UserDAO users; GroupDAO groups; DAO<User> some;" +
                " public void late() { users.late(); } public void user() { users.keep(new User()); users.drop(null); } public void group() { groups.keep(new Group()); groups.drop(null); } public void some() { some.keep(null); }" +
                " public void any(DAO<?> dao) { dao.drop(null); } }",
            web("late", "user", "group", "some"),
        )
        assertEquals(listOf("UserRepoExtImpl.late"), down("OrderService.late"))
        assertEquals(listOf("UserRepoExtImpl.keep", "AbstractPart.drop"), down("OrderService.user").filterNot { it.startsWith("new ") })
        assertEquals(listOf("GroupRepoExtImpl.keep", "GroupRepoExtImpl.drop"), down("OrderService.group").filterNot { it.startsWith("new ") })
        assertEquals(listOf("UserRepoExtImpl.keep"), down("OrderService.some"))
        assertEquals(listOf("AbstractPart.drop", "GroupRepoExtImpl.drop"), down("OrderService.any"))
        assertWays("UserRepoExtImpl.late", "GET /late: Web.late → OrderService.late → UserRepoExtImpl.late")
        assertWays("UserRepoExtImpl.keep", "GET /some: Web.some → OrderService.some → UserRepoExtImpl.keep", "GET /user: Web.user → OrderService.user → UserRepoExtImpl.keep")
        assertWays("AbstractPart.gone", "GET /user: Web.user → OrderService.user → AbstractPart.drop → AbstractPart.gone")
        assertEquals(listOf("OrderService.late", "UserRepoExtImpl.late"), here("Web.late"))
    }

    /** A method the repository's interface has with code calls the part on the same object. */
    fun testADefaultMethodOfTheRepositoryCallsThePart() {
        add(
            order, queries, part, repository.replace("{ }", "{ default int count() { return late().size(); } }"),
            "public class OrderService { OrderRepository orders; public void count() { orders.count(); } }", web("count"),
        )
        assertEquals(listOf("OrderQueriesImpl.late"), down("OrderRepository.count"))
        assertEquals(listOf("OrderService.count", "OrderRepository.count", "OrderQueriesImpl.late", "OrderQueriesImpl.read"), here("Web.count"))
        assertWays("OrderQueriesImpl.read", "GET /count: Web.count → OrderService.count → OrderRepository.count → OrderQueriesImpl.late → OrderQueriesImpl.read")
    }

    /** The repository is named in the angle brackets of the service's parent: each service runs its own one's part. */
    fun testARepositoryNamedInAngleBrackets() {
        add(
            order, "public interface Late<T> { List<T> late(); }",
            "public interface OrderQueries extends Late<Order> { }", part,
            "public interface CarQueries extends Late<Long> { }", "public class CarQueriesImpl implements CarQueries { public List<Long> late() { return null; } }",
            repository, "public interface CarRepository extends $spring<Long, Long>, CarQueries { }",
            "public abstract class BaseService<T, R extends Late<T>> { R repository; public void late() { repository.late(); } }",
            "public class OrderService extends BaseService<Order, OrderRepository> { }", "public class CarService extends BaseService<Long, CarRepository> { }",
            "@RestController public class Web { OrderService orders; CarService cars; @GetMapping(\"/orders\") public void orders() { orders.late(); } @GetMapping(\"/cars\") public void cars() { cars.late(); } }",
        )
        assertEquals(listOf("BaseService.late", "OrderQueriesImpl.late", "OrderQueriesImpl.read"), here("Web.orders"))
        assertEquals(listOf("BaseService.late", "CarQueriesImpl.late"), here("Web.cars"))
        assertWays("OrderQueriesImpl.read", "GET /orders: Web.orders → BaseService.late → OrderQueriesImpl.late → OrderQueriesImpl.read")
        assertWays("CarQueriesImpl.late", "GET /cars: Web.cars → BaseService.late → CarQueriesImpl.late")
    }

    private val store = "public interface OrderStore { void drop(Order order); }"
    private val more = part.replace("List<Order> read()", "public void drop(Order order) { gone(); } public <S extends Order> S save(S order) { gone(); return order; } void gone() { } List<Order> read()")
    private val both = repository.replace("OrderQueries {", "OrderQueries, OrderStore {")
    private val dropping = "public class OrderService { OrderRepository orders; OrderStore store; public void late() { orders.late(); } public void drop() { store.drop(null); } public void save() { orders.save(null); } }"

    /** Spring Data hands over what the part's own interface has. That the class has a `save` too makes no difference: the repository's runs. */
    fun testOnlyWhatThePartsInterfaceHasIsHandedOver() {
        add(order, queries, store, more, both, dropping, web("late", "drop", "save"))
        assertEquals(listOf("OrderQueriesImpl.late"), down("OrderService.late"))
        assertEquals(listOf("OrderStore.drop"), down("OrderService.drop"))
        assertEquals(listOf("OrderRepository.save"), down("OrderService.save"))
        assertWays("OrderQueriesImpl.gone")
    }

    /** Code that only asks for the repository, `factory.getRepository(OrderRepository.class)`, gives it no part. */
    fun testAskingForARepositoryGivesItNoPart() {
        add(
            order, queries, store, more, both, dropping, web("late", "drop", "save"), "public class Factory { public <T> T getRepository(Class<T> type) { return null; } }",
            "public class Config { public OrderRepository orders(Factory factory) { return factory.getRepository(OrderRepository.class); } }",
        )
        assertEquals(listOf("OrderQueriesImpl.late"), down("OrderService.late"))
        assertEquals(listOf("OrderStore.drop"), down("OrderService.drop"))
        assertEquals(listOf("OrderRepository.save"), down("OrderService.save"))
        assertWays("OrderQueriesImpl.gone")
    }

    /** A class with the repository's own name replaces whatever it has. */
    fun testAPartNamedAfterTheRepositoryReplacesAll() {
        add(order, queries, store, more.replace("OrderQueriesImpl", "OrderRepositoryImpl"), both, dropping, web("late", "drop", "save"))
        assertEquals(listOf("OrderRepositoryImpl.drop"), down("OrderService.drop"))
        assertEquals(listOf("OrderRepositoryImpl.save"), down("OrderService.save"))
        assertWays("OrderRepositoryImpl.gone", "GET /drop: Web.drop → OrderService.drop → OrderRepositoryImpl.drop → OrderRepositoryImpl.gone", "GET /save: Web.save → OrderService.save → OrderRepositoryImpl.save → OrderRepositoryImpl.gone")
    }

    /**
     * Spring Data hands over public methods only. Syncope's parts have a protected `findById` for themselves: a call of the repository's
     * runs the library's code, not that one.
     */
    fun testWhatIsntPublicIsNotHandedOver() {
        add(
            order, "public interface OrderDAO { Order one(Long id); List<Order> late(); }",
            "public abstract class Part { protected Order one(Long id) { return null; } protected List<Order> late() { return null; } }",
            "public class OrderRepositoryImpl extends Part implements OrderQueries { public List<Order> late() { one(1L); return null; } }", queries,
            "public interface OrderRepository extends $spring<Order, Long>, OrderQueries, OrderDAO { }",
            "public class OrderService { OrderDAO orders; public void one() { orders.one(1L); } public void late() { orders.late(); } }", web("one", "late"),
        )
        assertEquals(listOf("OrderDAO.one"), down("OrderService.one"))
        assertEquals(listOf("OrderService.one", "OrderDAO.one"), here("Web.one"))
        assertEquals(listOf("OrderRepositoryImpl.late"), down("OrderService.late"))
        assertWays("Part.one", "GET /late: Web.late → OrderService.late → OrderRepositoryImpl.late → Part.one")
    }

    /** So does an object the code gives to Spring Data itself, as Syncope does. */
    fun testAPartGivenByHandReplacesAll() {
        add(
            order, queries, store, more, both, dropping, web("late", "drop", "save"), "public class Factory { public <T> T getRepository(Class<T> type, Object part) { return null; } }",
            "public class Config { public OrderRepository orders(Factory factory, OrderQueries part) { return factory.getRepository(OrderRepository.class, part); } }",
        )
        assertEquals(listOf("OrderQueriesImpl.drop"), down("OrderService.drop"))
        assertEquals(listOf("OrderQueriesImpl.save"), down("OrderService.save"))
        assertWays("OrderQueriesImpl.gone", "GET /drop: Web.drop → OrderService.drop → OrderQueriesImpl.drop → OrderQueriesImpl.gone", "GET /save: Web.save → OrderService.save → OrderQueriesImpl.save → OrderQueriesImpl.gone")
    }

    /** Then its name says nothing, only its type does: Syncope has a class for each database, and gives Spring Data the one that is set. */
    fun testAPartGivenByHandMayHaveAnyName() {
        val factory = "public class Factory { public <T> T getRepository(Class<T> type, Object part) { return null; } }"
        add(
            order, queries, repository, factory,
            "public abstract class SqlQueries implements OrderQueries { public List<Order> late() { return read(); } protected abstract List<Order> read(); }",
            "public class MySqlQueries extends SqlQueries { protected List<Order> read() { return null; } }",
            "public class OracleQueries extends SqlQueries { protected List<Order> read() { return null; } }",
            "public class Config { public OrderRepository orders(Factory factory, OrderQueries part) { return factory.getRepository(OrderRepository.class, part); } }",
            "public interface Cars { void wash(); }", "public interface Garage { void park(); }", "public interface CarRepository extends $spring<Long, Long>, Cars, Garage { }",
            "public class Wash implements Cars { public void wash() { } public void park() { soap(); } void soap() { } }", "public class Shine implements Cars { public void wash() { } }",
            "public class CarConfig { public CarRepository cars(Factory factory) { return factory.getRepository(CarRepository.class, new Wash()); } }",
            "public class OrderService { OrderRepository orders; CarRepository cars; public void late() { orders.late(); } public void wash() { cars.wash(); } public void park() { cars.park(); } }", web("late", "wash", "park"),
        )
        assertEquals(listOf("SqlQueries.late"), down("OrderService.late"))
        assertWays("MySqlQueries.read", "GET /late: Web.late → OrderService.late → SqlQueries.late → MySqlQueries.read")
        assertWays("OracleQueries.read", "GET /late: Web.late → OrderService.late → SqlQueries.late → OracleQueries.read")
        assertEquals(listOf("Wash.wash"), down("OrderService.wash"))
        assertWays("Shine.wash")
        assertEquals(listOf("OrderService.wash", "Wash.wash"), here("Web.wash"))
        // It doesn't know the interface of this one, only the repository does
        assertEquals(listOf("Wash.park"), down("OrderService.park"))
        assertWays("Wash.soap", "GET /park: Web.park → OrderService.park → Wash.park → Wash.soap")
    }

    /** Only main code gives a part: what a test hands over is the test's. */
    fun testAPartGivenByATestIsNoPart() {
        add(
            order, queries, repository, "public class Factory { public <T> T getRepository(Class<T> type, Object part) { return null; } }",
            "public class SqlQueries implements OrderQueries { public List<Order> late() { return null; } }",
            "public class OrderService { OrderRepository orders; public void late() { orders.late(); } }", web("late"),
        )
        myFixture.addFileToProject("shop/OrdersTest.java", "package shop;\npublic class OrdersTest { @org.junit.jupiter.api.Test void all() { new Factory().getRepository(OrderRepository.class, new SqlQueries()); } }")
        assertEquals(listOf("OrderQueries.late"), down("OrderService.late"))
        assertWays("SqlQueries.late")
    }

    /**
     * hawkbit's: one class of the project stands behind every repository, in the place of Spring Data's own. It has methods all repositories
     * offer, and its own version of some of Spring Data's.
     */
    fun testTheBaseClassOfAllRepositories() {
        add(
            order, "public interface Slices<T> { List<T> slice(); }",
            "public class BaseRepo<T, ID> extends org.springframework.data.jpa.repository.support.SimpleJpaRepository<T, ID> implements Slices<T> {" +
                " public List<T> slice() { return cut(); } List<T> cut() { return null; } @Override public <S extends T> S save(S what) { cut(); return super.save(what); } }",
            "public interface OrderRepository extends $spring<Order, Long>, Slices<Order> { Order findByNumber(String number); }",
            "public class OrderService { OrderRepository orders; public void late() { orders.slice(); } public void save() { orders.save(null); } public void find() { orders.findByNumber(null); orders.findById(1L); } }",
            web("late", "save", "find"),
        )
        assertEquals(listOf("BaseRepo.slice"), down("OrderService.late"))
        assertEquals(listOf("BaseRepo.save"), down("OrderService.save"))
        assertEquals(listOf("OrderRepository.findByNumber", "OrderRepository.findById"), down("OrderService.find"))
        assertEquals(listOf("OrderService.late", "BaseRepo.slice", "BaseRepo.cut"), here("Web.late"))
        assertWays("BaseRepo.cut", "GET /late: Web.late → OrderService.late → BaseRepo.slice → BaseRepo.cut", "GET /save: Web.save → OrderService.save → BaseRepo.save → BaseRepo.cut")
    }

    /** A class for one entity isn't behind the others, nor is a class of a repository the project makes itself. */
    fun testAClassOfOneRepositoryIsNoBaseClass() {
        val simple = "org.springframework.data.jpa.repository.support.SimpleJpaRepository"
        add(
            order, "public interface Slices<T> { List<T> slice(); }",
            "public class CarSlices extends $simple<Long, Long> implements Slices<Long> { public List<Long> slice() { return null; } }",
            "public interface OrderRepository extends $spring<Order, Long>, Slices<Order> { }",
            "public class OrderService { OrderRepository orders; public void late() { orders.slice(); } }", web("late"),
        )
        assertEquals(listOf("Slices.slice"), down("OrderService.late"))
        assertWays("CarSlices.slice")
    }
}
