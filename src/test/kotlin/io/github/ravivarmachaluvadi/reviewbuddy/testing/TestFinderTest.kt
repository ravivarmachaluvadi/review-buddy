package io.github.ravivarmachaluvadi.reviewbuddy.testing

import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallGraphBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs

/**
 * Which tests reach a method (phase 7a): the nearest ones, up through main code and test helpers. What a test replaces by a
 * mock doesn't run, so it isn't reached; neither is anything by a test that is switched off.
 */
class TestFinderTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    override fun setUp() {
        super.setUp()
        add("shop/PriceService.java", "public class PriceService { public int price(int n) { return tax(n) + 1; } int tax(int n) { return n; } public static int round(int n) { return n; } }")
        add("shop/OrderService.java", "public class OrderService { PriceService prices; public OrderService(PriceService p) { prices = p; } public int place(int n) { return prices.price(n); } }")
        add("shop/OrderController.java", "public class OrderController { OrderService orders; public int post(int n) { return orders.place(n); } }")
    }

    private fun add(path: String, body: String) {
        myFixture.addFileToProject(path, "package shop;\n$body\n")
    }

    private fun method(cls: String, name: String): PsiMethod =
        JavaPsiFacade.getInstance(project).findClass("shop.$cls", GlobalSearchScope.projectScope(project))!!.let { c ->
            if (name == "new") c.constructors.single() else c.methods.first { it.name == name }
        }

    private fun found(cls: String, name: String, depth: Int = 8): String {
        val result = TestFinder(project, depth).find(method(cls, name))
        return if (result.found) "${result.steps}: ${result.tests.joinToString(", ") { it.display }}" else if (result.cut) "none, cut" else "none"
    }

    fun testATestThatCallsItItself() {
        add("shop/PriceServiceTest.java", "class PriceServiceTest { @Test void prices() { new PriceService().price(1); } @ParameterizedTest void many(int n) { new PriceService().price(n); } }")
        assertEquals("1: PriceServiceTest.many, PriceServiceTest.prices", found("PriceService", "price"))
    }

    fun testATestThatReachesItThroughMainCode() {
        add("shop/PriceServiceTest.java", "class PriceServiceTest { @Test void prices() { new PriceService().price(1); } }")
        assertEquals("2: PriceServiceTest.prices", found("PriceService", "tax"))
        assertEquals("nothing calls the controller", "none", found("OrderController", "post"))
    }

    /** Phase 7p, kafka: `@ClusterTest` is no name a test framework has, but it carries `@TestTemplate`, and so is one. */
    fun testAnAnnotationThatStandsForATest() {
        add("shop/ClusterTest.java", "@TestTemplate public @interface ClusterTest { }")
        add("shop/SlowTest.java", "@ClusterTest public @interface SlowTest { }")
        add("shop/Sometimes.java", "@Disabled public @interface Sometimes { }")
        add("shop/Label.java", "@Label public @interface Label { }")
        add("shop/PriceServiceTest.java", "class PriceServiceTest { @ClusterTest void cluster() { new PriceService().price(1); } @SlowTest void slow() { new PriceService().price(1); } @ClusterTest @Sometimes void off() { new PriceService().price(1); } @Label void helper() { new PriceService().price(2); } }")
        assertEquals("1: PriceServiceTest.cluster, PriceServiceTest.slow", found("PriceService", "price"))
    }

    /** Phase 7p: TestNG runs every public method of a class with `@Test` above it. */
    fun testATestNgClassWithTheAnnotationAboveIt() {
        add("shop/PriceServiceTest.java", "@Test public class PriceServiceTest extends Prices { public void prices() { new PriceService().price(1); } void helper() { new PriceService().price(2); } @BeforeMethod public void before() { } }")
        add("shop/PricesTest.java", "public class Prices { public void inherited() { new PriceService().price(1); } }")
        assertEquals("1: PriceServiceTest.prices", found("PriceService", "price"))
    }

    /** Phase 7p: TestNG looks for the `@Test` above a class in its parents too (`JDK15AnnotationFinder.findAnnotationInSuperClasses`), and so for `enabled = false`. */
    fun testATestNgClassWithTheAnnotationAboveItsParent() {
        add("shop/BaseTest.java", "@Test public abstract class BaseTest { }")
        add("shop/PriceServiceTest.java", "public class PriceServiceTest extends BaseTest { private int one = PriceService.round(1); public void prices() { new PriceService().price(1); } void helper() { new PriceService().price(2); } }")
        assertEquals("1: PriceServiceTest.prices", found("PriceService", "price"))
        assertEquals("and its fields", "1: PriceServiceTest.one", found("PriceService", "round"))
        add("shop/OffTest.java", "@Test(enabled = false) public abstract class OffTest { }")
        add("shop/OrderControllerTest.java", "public class OrderControllerTest extends OffTest { public void off() { new OrderController().post(1); } }")
        assertEquals("none", found("OrderController", "post"))
        add("shop/OuterTest.java", "@Test(enabled = false) public class OuterTest { public static class In { private int one = PriceService.round(2); @Test public void runs() { } } }")
        assertEquals("a class inside one that is off isn't off", "1: In.one, PriceServiceTest.one", found("PriceService", "round"))
    }

    /** `new Express()` runs its parent's constructor, though no `super()` is written (phase 7e). */
    fun testAConstructorJavaCallsByItself() {
        add("shop/Shipping.java", "public class Shipping { public Shipping() { PriceService.round(1); } }")
        add("shop/Express.java", "public class Express extends Shipping { public Express(int days) { } }")
        add("shop/ExpressTest.java", "class ExpressTest { @Test void creates() { new Express(1); } }")
        assertEquals("2: ExpressTest.creates", found("Shipping", "new"))
        assertEquals("3: ExpressTest.creates", found("PriceService", "round"))
    }

    /** What a call is made on is remembered (phase 7o); with the tests it can also be an object of a class that only a test has. */
    fun testAnObjectOfATestsOwnClassAfterTheSameWayWithoutTests() {
        add("shop/Step.java", "public abstract class Step { public void go() { work(); } abstract void work(); }")
        add("shop/Count.java", "public class Count extends Step { void work() { PriceService.round(2); } }")
        add("shop/Runner.java", "public class Runner { public static void main(String[] args) { run(new Count()); } static void run(Step step) { step.go(); } }")
        add("shop/RunnerTest.java", "class RunnerTest { static class Mine extends Step { void work() { new PriceService().price(1); } } @Test void runs() { Runner.run(new Mine()); } }")
        val way = CallGraphBuilder(project).callersUp(method("Count", "work")).entryPaths.single()
        assertEquals("Runner.main → Runner.run → Step.go → Count.work", way.methods.joinToString(" → ") { it.display })
        assertEquals("4: RunnerTest.runs", found("PriceService", "price"))
    }

    /** StreamPark #4475: a test that only asks for the method by its name, to look at its return type, doesn't run it. */
    fun testAMethodOnlyLookedUpByItsNameIsNotCalled() {
        add("shop/PriceServiceTest.java", "class PriceServiceTest { @Test void looks() throws Exception { PriceService.class.getMethod(\"price\", int.class).getReturnType(); } }")
        assertEquals("none", found("PriceService", "price"))
        add("shop/RoundTest.java", "class RoundTest { @Test void rounds() { java.util.function.IntUnaryOperator op = PriceService::round; } }")
        assertEquals("a method reference is code", "1: RoundTest.rounds", found("PriceService", "round"))
    }

    /** The nearest tests say most; those further away are left out. */
    fun testOnlyTheNearestTests() {
        add("shop/OrderServiceTest.java", "class OrderServiceTest { @Test void places() { new OrderService(new PriceService()).place(1); } }")
        assertEquals("2: OrderServiceTest.places", found("PriceService", "price"))
        add("shop/PriceServiceTest.java", "class PriceServiceTest { @Test void prices() { new PriceService().price(1); } }")
        assertEquals("1: PriceServiceTest.prices", found("PriceService", "price"))
    }

    fun testAHelperInTestCodeIsNoTestButLeadsToOne() {
        add("shop/PricesTest.java", "class PricesTest { int help() { return new PriceService().price(1); } }")
        assertEquals("a test class with nothing to run", "none", found("PriceService", "price"))
        add("shop/MoreTest.java", "class MoreTest { @Test void runs() { new PricesTest().help(); } }")
        assertEquals("2: MoreTest.runs", found("PriceService", "price"))
    }

    fun testSetUpAndFieldsOfATestClassRunWithItsTests() {
        add("shop/OrderServiceTest.java", "class OrderServiceTest { OrderService service = new OrderService(null); PriceService prices; @BeforeEach void setUp() { new PriceService().price(1); } @Test void one() { } }")
        assertEquals("1: OrderServiceTest.service", found("OrderService", "new"))
        assertEquals("1: OrderServiceTest.setUp", found("PriceService", "price"))
    }

    /** Phase 7p: they run with the tests of a nested class, of a parent and of a child too. */
    fun testFieldsAndConstructorsOfATestClassWithoutATestOfItsOwn() {
        add("shop/OuterTest.java", "class OuterTest { int n = new PriceService().price(1); @Nested class In { @Nested class Deep { @Test void t() { } } } }")
        assertEquals("tests in a nested class", "1: OuterTest.n", found("PriceService", "price"))
        add("shop/BaseTest.java", "abstract class BaseTest { BaseTest() { PriceService.round(1); } }")
        assertEquals("nobody extends it yet", "none", found("PriceService", "round"))
        add("shop/FirstTest.java", "class FirstTest extends BaseTest { @Test void t() { } }")
        assertEquals("tests in a child", "1: new BaseTest", found("PriceService", "round"))
        add("shop/RulesTest.java", "abstract class RulesTest { @Test void t() { } }")
        add("shop/SecondTest.java", "class SecondTest extends RulesTest { static { new OrderService(null).place(1); } }")
        assertEquals("tests in the parent", "1: SecondTest static initializer", found("OrderService", "place"))
        add("shop/HelperTest.java", "class HelperTest { int n = new OrderController().post(1); static class Inner { @Test void t() { } } @Disabled class Off extends HelperTest { @Test void t() { } } }")
        assertEquals("no test makes a HelperTest", "none", found("OrderController", "post"))
    }

    /** Phase 7p: the framework calls what a test class's static field keeps, so the field stands for it; in main code it stands for itself. */
    fun testCodeKeptInAStaticFieldOfATestClass() {
        add("shop/PriceServiceTest.java", "class PriceServiceTest { @RegisterExtension static final Runnable BEFORE = new Runnable() { public void run() { PriceService.round(1); } }; @Test void one() { } }")
        assertEquals("1: PriceServiceTest.BEFORE", found("PriceService", "round"))
    }

    fun testAJUnit3Test() {
        add("shop/PriceServiceTest.java", "class PriceServiceTest extends junit.framework.TestCase { public void testPrice() { new PriceService().price(1); } public void other() { PriceService.round(1); } }")
        assertEquals("1: PriceServiceTest.testPrice", found("PriceService", "price"))
        assertEquals("none", found("PriceService", "round"))
    }

    /** Phase 7p: JUnit 3 runs these two around each test, by their names. */
    fun testAJUnit3TestsSetUp() {
        add("shop/PriceServiceTest.java", "class PriceServiceTest extends junit.framework.TestCase { protected void setUp() { new PriceService().price(1); } protected void tearDown() { new PriceService().price(2); } void setUp(int n) { new PriceService().price(n); } public void testOne() { } }")
        assertEquals("1: PriceServiceTest.setUp, PriceServiceTest.tearDown", found("PriceService", "price"))
        add("shop/RoundTest.java", "class RoundTest { void setUp() { PriceService.round(1); } @Test void one() { } }")
        assertEquals("only JUnit 3 goes by the name", "none", found("PriceService", "round"))
        add("shop/OffTest.java", "@Ignore class OffTest extends junit.framework.TestCase { protected void setUp() { new OrderController().post(1); } public void testOne() { } }")
        assertEquals("none", found("OrderController", "post"))
    }

    /** Phase 7p: with `@Test` above the class, TestNG leaves out what gives a value (`AnnotationHelper.findMethodsWithAnnotation`). It has more to run around the tests than JUnit. */
    fun testWhatElseTestNgRuns() {
        add("shop/PriceServiceTest.java", "@Test public class PriceServiceTest { public void prices() { new PriceService().price(1); } public int helper() { return new PriceService().price(2); } @DataProvider public Object[][] values() { new PriceService().price(3); return null; } }")
        assertEquals("1: PriceServiceTest.prices", found("PriceService", "price"))
        val around = listOf("BeforeSuite", "AfterSuite", "BeforeTest", "AfterTest", "BeforeGroups", "AfterGroups")
        add("shop/RoundTest.java", "public class RoundTest { ${around.joinToString(" ") { "@$it public void on$it() { PriceService.round(1); }" }} @Test public void one() { } }")
        assertEquals("1: " + around.sorted().joinToString(", ") { "RoundTest.on$it" }, found("PriceService", "round"))
    }

    fun testATestThatIsSwitchedOffReachesNothing() {
        add("shop/PriceServiceTest.java", "class PriceServiceTest { @Test @Disabled void prices() { new PriceService().price(1); } }")
        add("shop/OldTest.java", "@Ignore class OldTest { @Test public void prices() { new PriceService().price(1); } }")
        assertEquals("none", found("PriceService", "price"))
    }

    /** Phase 7p: TestNG's own way to switch a test off, or all of a class that have no `@Test` of their own. */
    fun testATestNgTestThatIsNotEnabled() {
        add("shop/PriceServiceTest.java", "public class PriceServiceTest { @Test(enabled = false) public void off() { new PriceService().price(1); } @Test(enabled = true) public void on() { new PriceService().price(1); } }")
        assertEquals("1: PriceServiceTest.on", found("PriceService", "price"))
        add("shop/RoundTest.java", "@Test(enabled = false) public class RoundTest { public void off() { PriceService.round(1); } @Test public void on() { new OrderController().post(1); } }")
        assertEquals("none", found("PriceService", "round"))
        // What runs before a test is none itself: here no test is left
        add("shop/IdleTest.java", "@Test public class IdleTest { @Test(enabled = false) public void off() { } @BeforeMethod public void before() { new OrderController().post(2); } }")
        assertEquals("1: RoundTest.on", found("OrderController", "post"))
    }

    /** Phase 7p: `@BeforeEach` and `@After` run around a test, so not where all are switched off. `@BeforeAll` and the fields do (JUnit's guide, "Disabling tests"). */
    fun testSetUpWhereEveryTestIsSwitchedOff() {
        add("shop/PriceServiceTest.java", "class PriceServiceTest { @BeforeEach void setUp() { new PriceService().price(1); } @Test @Disabled void one() { } @Nested class In { @AfterEach void tearDown() { new PriceService().price(1); } @Test @Disabled void two() { } } }")
        assertEquals("none", found("PriceService", "price"))
        add("shop/RoundTest.java", "class RoundTest { OrderService orders = new OrderService(null); @BeforeAll static void setUp() { PriceService.round(1); } @Test @Disabled void one() { } }")
        assertEquals("1: RoundTest.setUp", found("PriceService", "round"))
        assertEquals("1: RoundTest.orders", found("OrderService", "new"))
        add("shop/ChildTest.java", "class ChildTest extends PriceServiceTest { @Test void three() { } }")
        assertEquals("a child has a test that runs", "1: PriceServiceTest.setUp", found("PriceService", "price"))
    }

    /** Who runs it isn't known then: Cucumber has a `@Before` too, and no tests. */
    fun testSetUpInAClassWithoutTests() {
        add("shop/StepsTest.java", "class StepsTest { @Before public void setUp() { new PriceService().price(1); } }")
        assertEquals("1: StepsTest.setUp", found("PriceService", "price"))
    }

    fun testACallOnAMockDoesNotReachIt() {
        add("shop/OrderControllerTest.java", "class OrderControllerTest { @Mock OrderService orders; @InjectMocks OrderController controller; @Test void posts() { when(orders.place(1)).thenReturn(2); controller.post(1); verify(orders).place(1); } }")
        assertEquals("1: OrderControllerTest.posts", found("OrderController", "post"))
        assertEquals("the controller calls the mock", "none", found("OrderService", "place"))
        assertEquals("and so nothing below it runs", "none", found("PriceService", "price"))
    }

    fun testMocksMadeByHand() {
        add("shop/ATest.java", "class ATest { @Test void a() { OrderService orders = mock(OrderService.class); orders.place(1); } }")
        add("shop/BTest.java", "class BTest { OrderService orders; @BeforeEach void setUp() { orders = Mockito.mock(OrderService.class); } @Test void b() { this.orders.place(1); } }")
        add("shop/CTest.java", "class CTest { OrderService orders = mock(); @Test void c() { orders.place(1); doReturn(1).when(orders).place(2); } }")
        assertEquals("none", found("OrderService", "place"))
    }

    fun testOneTestsOwnMockSaysNothingAboutTheTestBesideIt() {
        add("shop/DTest.java", "class DTest { @Test void mocked() { OrderService orders = mock(OrderService.class); orders.place(1); } @Test void real() { OrderService orders = new OrderService(null); orders.place(1); } }")
        assertEquals("1: DTest.real", found("OrderService", "place"))
    }

    /** The same for a call further away, which is judged by the test's mocks. */
    fun testAMockOfTheTestBesideItDoesNotStopOtherCode() {
        add("shop/ETest.java", "class ETest { @Test void mocked() { OrderService orders = mock(OrderService.class); } @Test void besideIt() { new OrderController().post(1); } }")
        assertEquals("2: ETest.besideIt", found("OrderService", "place"))
    }

    /** A mock stands in for the types it extends, not for those that extend it. */
    fun testTheMockThatFits() {
        add("shop/Base.java", "public class Base { public int run() { return 1; } }")
        add("shop/Special.java", "public class Special extends Base { public int run() { return 2; } }")
        add("shop/User.java", "public class User { Special special; int use() { return special.run(); } }")
        add("shop/UserTest.java", "class UserTest { @Mock Base base; @Test void uses() { new User().use(); } }")
        assertEquals("2: UserTest.uses", found("Special", "run"))
        add("shop/Wide.java", "public class Wide { Base base; int use() { return base.run(); } }")
        add("shop/WideTest.java", "class WideTest { @Mock Special special; @InjectMocks Wide wide; @Test void uses() { wide.use(); } }")
        assertEquals("none", found("Base", "run"))
    }

    /** One finder serves a branch; code edited between two of its searches is read again. */
    fun testAfterAnEditTheCallersAreFoundAgain() {
        val finder = TestFinder(project)
        assertFalse(finder.find(method("PriceService", "price")).found)
        add("shop/PriceServiceTest.java", "class PriceServiceTest { @Test void prices() { new PriceService().price(1); } }")
        assertTrue(finder.find(method("PriceService", "price")).found)
    }

    /** Mockito's own shape is needed: without it the calls after `verify(…)` lead nowhere, and nothing would be checked. */
    fun testVerifyOnASpyIsNoCall() {
        add("shop/Mockito.java", """
            public class Mockito {
                public static <T> T verify(T mock) { return mock; }
                public static Stubber doReturn(Object value) { return null; }
                public static <T> Then<T> then(T mock) { return null; }
                public interface Stubber { <T> T when(T mock); }
                public interface Then<T> { T should(); T should(int times); }
            }
        """.trimIndent())
        add("shop/ATest.java", "class ATest { @Spy OrderService orders; @Test void a() { Mockito.verify(orders).place(1); } }")
        add("shop/BTest.java", "class BTest { @Spy OrderService orders; @Test void b() { Mockito.doReturn(1).when(orders).place(1); } }")
        add("shop/CTest.java", "class CTest { @Spy OrderService orders; @Test void c() { Mockito.then(orders).should().place(1); } }")
        add("shop/DTest.java", "class DTest { @Spy OrderService orders; @Test void d() { Mockito.then(orders).should(2).place(1); } }")
        assertEquals("none", found("OrderService", "place"))
        add("shop/ETest.java", "class ETest { @Spy OrderService orders; @Test void e() { orders.place(1); } }")
        assertEquals("a spy runs the real code", "1: ETest.e", found("OrderService", "place"))
    }

    fun testAStaticMethodReplacedByAMock() {
        add("shop/ATest.java", "class ATest { @Test void a() { try (var m = mockStatic(PriceService.class)) { PriceService.round(1); new PriceService().price(1); } } }")
        assertEquals("none", found("PriceService", "round"))
        assertEquals("only its static methods are replaced", "1: ATest.a", found("PriceService", "price"))
    }

    /** `mockConstruction(X.class)`: each `new X()` gives a mock, wherever it stands, and X's own constructor doesn't run (streampipes 5397). */
    fun testAnObjectThatIsAMockAsSoonAsItIsMade() {
        add("shop/Desk.java", "public class Desk { public int sell() { return new OrderService(new PriceService()).place(1); } }")
        add("shop/ATest.java", "class ATest { @Test void a() { try (var made = mockConstruction(OrderService.class)) { new Desk().sell(); } } }")
        add("shop/BTest.java", "class BTest { @Test void b() { try (var made = Mockito.mockConstruction(OrderService.class, (mock, context) -> when(mock.place(1)).thenReturn(2))) { new Desk().sell(); } } }")
        assertEquals("1: ATest.a, BTest.b", found("Desk", "sell"))
        assertEquals("a mock's method", "none", found("OrderService", "place"))
        assertEquals("nor does its constructor run", "none", found("OrderService", "new"))
        add("shop/Hire.java", "public class Hire { public OrderService hire() { java.util.function.Function<PriceService, OrderService> next = OrderService::new; return next.apply(new PriceService()); } }")
        add("shop/HireTest.java", "class HireTest { @Test void hires() { try (var made = mockConstruction(OrderService.class)) { new Hire().hire(); } } }")
        assertEquals("written `OrderService::new`", "none", found("OrderService", "new"))
        add("shop/CTest.java", "class CTest { @Test void c() { try (var made = mockConstruction(PriceService.class)) { new Desk().sell(); } } }")
        assertEquals("another class is replaced", "2: CTest.c", found("OrderService", "new"))
        assertEquals("2: CTest.c", found("OrderService", "place"))
        assertEquals("none", found("PriceService", "price"))
    }

    /** What a helper replaces, it replaces for the tests that call it, and for no other (kafka 24501's KafkaStreamsTest). */
    fun testAMockThatAHelperMakes() {
        add("shop/Desk.java", "public class Desk { public int sell() { return new OrderService(new PriceService()).place(1); } }")
        add("shop/ATest.java", """class ATest {
            @Test void replaced() { sellWithMocks(); }
            void sellWithMocks() { withMocks(() -> new Desk().sell()); }
            private void withMocks(Runnable code) { try (var made = mockConstruction(OrderService.class)) { code.run(); } }
        }""")
        add("shop/BTest.java", "class BTest { @BeforeEach void before() { replace(); } @SuppressWarnings(\"unused\") void replace() { mockConstruction(OrderService.class); } @Test void b() { new Desk().sell(); } }")
        add("shop/Base.java", "public abstract class Base { protected abstract void prepare(); @BeforeEach void before() { prepare(); } }")
        add("shop/CTest.java", "class CTest extends Base { protected void prepare() { mockConstruction(OrderService.class); } @Test void c() { new Desk().sell(); } }")
        add("shop/OldTest.java", "public class OldTest extends TestCase { protected void setUp() { mockConstruction(OrderService.class); } public void testOld() { new Desk().sell(); } }")
        add("shop/ETest.java", "class ETest implements Runnable { public void run() { mockConstruction(OrderService.class); } @Test void e() { new Desk().sell(); } }")
        assertEquals("a helper of a helper, one that runs before each test, one that the parent calls, JUnit 3's, one a library may call", "none", found("OrderService", "place"))
        add("shop/DTest.java", """class DTest {
            @Test void real() { new Desk().sell(); }
            @Test void replaced() { withMocks(); }
            private void withMocks() { try (var made = mockConstruction(OrderService.class)) { new Desk().sell(); } }
        }""")
        assertEquals("2: DTest.real", found("OrderService", "place"))
    }

    /** `@MethodSource("prices")` names the helper that makes the values, without a name it is the test's own. */
    fun testAMockThatIsATestsValue() {
        add("shop/Till.java", "public class Till { public int quote(PriceService prices) { return prices.price(1); } }")
        add("shop/ATest.java", """class ATest {
            @ParameterizedTest @MethodSource("prices") void named(PriceService one) { new Till().quote(one); }
            static java.util.List<PriceService> prices() { return java.util.List.of(mock(PriceService.class)); }
            @ParameterizedTest @MethodSource("shop.ATest#others") void inFull(PriceService one) { new Till().quote(one); }
            static java.util.List<PriceService> others() { return java.util.List.of(mock(PriceService.class)); }
            @ParameterizedTest @MethodSource void same(PriceService one) { new Till().quote(one); }
            static java.util.List<PriceService> same() { return java.util.List.of(mock(PriceService.class)); }
        }""")
        assertEquals("none", found("PriceService", "price"))
        add("shop/BTest.java", "class BTest { @Test void real() { new Till().quote(new PriceService()); } @Test void other() { made(); } PriceService made() { return mock(PriceService.class); } }")
        assertEquals("2: BTest.real", found("PriceService", "price"))
    }

    /** Only a mock's answer can be set, so what stands in `when(…)` is a mock's, whatever gave it (hapifhir 8217). A spy's runs. */
    fun testACallWhoseAnswerIsSetIsOnAMock() {
        add("shop/ATest.java", "class ATest { OrderService made() { return mock(OrderService.class); } @Test void a() { OrderService orders = made(); when(orders.place(1)).thenReturn(2); } }")
        add("shop/Made.java", "public class Made { public static OrderService orders() { return Mockito.mock(OrderService.class); } }")
        add("shop/BTest.java", "class BTest { @Test void b() { BDDMockito.given(Made.orders().place(1)).willReturn(2); } }")
        assertEquals("none", found("OrderService", "place"))
        add("shop/CTest.java", "class CTest { @Test void c() { OrderService orders = spy(new OrderService(new PriceService())); when(orders.place(1)).thenReturn(2); } }")
        add("shop/DTest.java", "class DTest { @Spy OrderService orders; @Test void d() { when(orders.place(1)).thenReturn(2); } }")
        add("shop/ETest.java", "class ETest { OrderService made() { return new OrderService(new PriceService()); } @Test void e() { given(made().place(1)).when().get(); } }")
        assertEquals("a spy runs the real code, and another library's `given` sets nothing", "1: CTest.c, DTest.d, ETest.e", found("OrderService", "place"))
    }

    /** Phase 8h, cloudstack 14270: Mockito's `spy(new Shop())` runs a Shop's code and no child's, and so does what `@InjectMocks` and `@Spy` make. */
    fun testASpyIsOfTheClassItWasMadeOf() {
        add("shop/LoudService.java", "public class LoudService extends OrderService { public LoudService() { super(null); } public int place(int n) { return 2; } }")
        fun test(name: String, field: String, first: String = "") = add("shop/${name}Test.java", "class ${name}Test { $field @Test void t() { $first orders.place(1); } }")
        test("Field", "private OrderService orders = Mockito.spy(new OrderService(null));")
        test("Local", "", "OrderService orders = spy(OrderService.class);")
        test("Injected", "@InjectMocks private OrderService orders;")
        test("Late", "@Spy @InjectMocks private OrderService orders; @BeforeEach void set() { orders = new LoudService(); }")
        test("Child", "@Spy private OrderService orders = new LoudService();")
        assertEquals("1: FieldTest.t, InjectedTest.t, LateTest.t, LocalTest.t", found("OrderService", "place"))
        assertEquals("1: ChildTest.t, LateTest.t", found("LoudService", "place"))
        test("Spring", "@MockitoSpyBean private OrderService orders;")
        test("Open", "@InjectMocks OrderService orders;")
        test("Given", "OrderService made; private OrderService orders = spy(made);")
        assertEquals("Spring's bean, a field others can set, and a spy of what they set can be a child", "1: ChildTest.t, GivenTest.t, LateTest.t, OpenTest.t, SpringTest.t", found("LoudService", "place"))
    }

    /** `RETURNS_DEEP_STUBS`: what a mock gives is a mock as well (streampipes 5397, camunda 54108). */
    fun testWhatAMockWithDeepStubsGives() {
        add("shop/Shop.java", "public class Shop { public OrderService orders() { return new OrderService(new PriceService()); } }")
        add("shop/Desk.java", "public class Desk { public int sell(Shop shop) { return shop.orders().place(1); } }")
        add("shop/ATest.java", "class ATest { @Test void a() { Shop shop = mock(Shop.class, RETURNS_DEEP_STUBS); new Desk().sell(shop); when(shop.orders().place(1)).thenReturn(2); } }")
        add("shop/BTest.java", "class BTest { @Mock(answer = Answers.RETURNS_DEEP_STUBS) Shop shop; @Test void b() { new Desk().sell(shop); shop.orders().place(1); } }")
        assertEquals("1: ATest.a, BTest.b", found("Desk", "sell"))
        assertEquals("none", found("OrderService", "place"))
        add("shop/CTest.java", "class CTest { @Test void c() { new Desk().sell(new Shop()); } }")
        assertEquals("2: CTest.c", found("OrderService", "place"))
    }

    /** `try (Till till = …)` closes the mock it was given (hapifhir 8217). */
    fun testAMockThatATryBlockCloses() {
        add("shop/Till.java", "public class Till implements AutoCloseable { public void close() { PriceService.round(1); } }")
        add("shop/Tills.java", "public class Tills { public Till open() { return new Till(); } }")
        add("shop/Desk.java", "public class Desk { Tills tills; public void sell() { try (Till till = tills.open()) { } } }")
        add("shop/ATest.java", "class ATest { @Mock Tills tills; @Mock Till till; @InjectMocks Desk desk; @Test void a() { when(tills.open()).thenReturn(till); desk.sell(); } }")
        add("shop/BTest.java", "class BTest { @Test void b() { try (Till till = mock(Till.class)) { } } }")
        assertEquals("1: ATest.a", found("Desk", "sell"))
        assertEquals("none", found("Till", "close"))
        add("shop/CTest.java", "class CTest { @Test void c() { try (Till till = new Till()) { } } }")
        assertEquals("1: CTest.c", found("Till", "close"))
    }

    /** `CALLS_REAL_METHODS`: such a mock runs the project's code, as a spy does (streampipes 5397, artemis 14370). */
    fun testAMockThatCallsTheRealMethods() {
        add("shop/ATest.java", "class ATest { @Test void a() { OrderService orders = mock(OrderService.class, CALLS_REAL_METHODS); orders.place(1); } }")
        add("shop/BTest.java", "class BTest { @Mock(answer = Answers.CALLS_REAL_METHODS) OrderService orders; @Test void b() { orders.place(1); } }")
        add("shop/CTest.java", "class CTest { @Mock(answer = Answers.CALLS_REAL_METHODS) OrderService orders; @InjectMocks OrderController controller; @Test void c() { controller.post(1); } }")
        add("shop/DTest.java", "class DTest { @Test void d() { try (var m = mockStatic(PriceService.class, Mockito.CALLS_REAL_METHODS)) { PriceService.round(1); } } }")
        assertEquals("1: ATest.a, BTest.b", found("OrderService", "place"))
        assertEquals("1: DTest.d", found("PriceService", "round"))
        assertEquals("1: CTest.c", found("OrderController", "post"))
    }

    /** The same one step further away, where the test's mocks decide. */
    fun testAMockThatCallsTheRealMethodsFromOtherCode() {
        add("shop/CTest.java", "class CTest { @Mock(answer = Answers.CALLS_REAL_METHODS) OrderService orders; @InjectMocks OrderController controller; @Test void c() { controller.post(1); } }")
        assertEquals("2: CTest.c", found("OrderService", "place"))
    }

    /** `Shop::open` runs on what the list holds: on the mocks, when it holds those (modsearch 658). */
    fun testAMethodNamedByItsClass() {
        add("shop/Shop.java", "public class Shop { public int open() { return 1; } }")
        add("shop/Mall.java", "public class Mall { java.util.List<Shop> shops; public Mall(java.util.List<Shop> all) { shops = all; } public int open() { return shops.stream().mapToInt(Shop::open).sum(); } }")
        add("shop/ATest.java", "class ATest { @Mock Shop shop; @Test void a() { new Mall(java.util.List.of(shop)).open(); } }")
        assertEquals("Mall is real", "1: ATest.a", found("Mall", "open"))
        assertEquals("none", found("Shop", "open"))
        add("shop/BTest.java", "class BTest { @Test void b() { new Mall(java.util.List.of(new Shop())).open(); } }")
        assertEquals("2: BTest.b", found("Shop", "open"))
    }

    /** The shorter way goes through a mock, a longer one doesn't. */
    fun testAnotherWayAroundTheMock() {
        add("shop/Desk.java", "public class Desk { OrderService orders; PriceService prices = new PriceService(); int sell() { return orders.place(1) + quote(); } int quote() { return again(); } int again() { return prices.price(1); } }")
        add("shop/DeskTest.java", "class DeskTest { @Mock OrderService orders; @InjectMocks Desk desk; @Test void sells() { desk.sell(); } }")
        assertEquals("4: DeskTest.sells", found("PriceService", "price"))
        add("shop/QuoteTest.java", "class QuoteTest { @Test void quotes() { new Desk().quote(); } }")
        assertEquals("a nearer test, found together with the one that goes around", "3: QuoteTest.quotes", found("PriceService", "price"))
    }

    /** A class around a mock of its own interface is real code. */
    fun testAWrapperAroundAMockIsReached() {
        add("shop/Client.java", "public interface Client { int call(); }")
        add("shop/RealClient.java", "public class RealClient implements Client { public int call() { return 1; } }")
        add("shop/RetryClient.java", "public class RetryClient implements Client { Client inner; RetryClient(Client c) { inner = c; } public int call() { return inner.call(); } }")
        add("shop/RetryClientTest.java", "class RetryClientTest { @Mock Client inner; @Test void retries() { RetryClient client = new RetryClient(inner); client.call(); } }")
        assertEquals("1: RetryClientTest.retries", found("RetryClient", "call"))
        assertEquals("the inner one is the mock", "none", found("RealClient", "call"))
    }

    fun testACallThroughAnInterfaceReachesTheImplementation() {
        add("shop/Client.java", "public interface Client { int call(); }")
        add("shop/RealClient.java", "public class RealClient implements Client { public int call() { return 1; } }")
        add("shop/ClientTest.java", "class ClientTest { Client client = new RealClient(); @Test void calls() { client.call(); } }")
        assertEquals("1: ClientTest.calls", found("RealClient", "call"))
    }

    /** Only the test's own class keeps the parent's version: the test runs it, main code never does (phase 7o). */
    fun testAClassOfTheTestsIsThereForTestsOnly() {
        add("shop/Store.java", "public interface Store { void put(); }")
        add("shop/BaseStore.java", "public abstract class BaseStore implements Store { public void put() { int kept = 1; } }")
        add("shop/FileStore.java", "public class FileStore extends BaseStore { @Override public void put() { int written = 2; } }")
        add("shop/Till.java", "public class Till { Store store; public void sell() { store.put(); } }")
        add("shop/StoreTest.java", "class StoreTest { static class FakeStore extends BaseStore { } Store store = new FakeStore(); @Test void puts() { store.put(); } }")
        fun callers(cls: String) = CallGraphBuilder(project).callers(CallGraphBuilder.MethodCode(method(cls, "put"))).map { it.code.node.display }
        assertEquals("main code has no object that keeps it", emptyList<String>(), callers("BaseStore"))
        assertEquals("1: StoreTest.puts", found("BaseStore", "put"))
        assertEquals(listOf("Till.sell"), callers("FileStore"))
    }

    /** Java runs the listener of a Paid for what a cast calls a listener of any Event, but never the one of an Order, which is no Event (phase 7o). */
    fun testACastInATestSaysWhatItRunsOn() {
        add("shop/Event.java", "public interface Event { }")
        add("shop/Paid.java", "public class Paid implements Event { }")
        add("shop/Order.java", "public final class Order { }")
        add("shop/Listener.java", "public interface Listener<T> { void on(T one); }")
        add("shop/PaidListener.java", "public class PaidListener implements Listener<Paid> { public void on(Paid one) { int a = 1; } }")
        add("shop/OrderListener.java", "public class OrderListener implements Listener<Order> { public void on(Order one) { int b = 2; } }")
        add("shop/ListenerTest.java", "class ListenerTest { Object kept = new PaidListener(); @Test void hears() { ((Listener<Event>) kept).on(new Paid()); } }")
        assertEquals("1: ListenerTest.hears", found("PaidListener", "on"))
        assertEquals("none", found("OrderListener", "on"))
    }

    /** A template method runs the steps of the object a test calls it on (phase 7k). */
    fun testATestOfOneExportDoesNotReachTheOthers() {
        add("shop/Export.java", "public abstract class Export { public void write() { part(); } void part() { row(); } abstract void row(); }")
        add("shop/CsvExport.java", "public class CsvExport extends Export { void row() { quote(); } void quote() { } }")
        add("shop/XmlExport.java", "public class XmlExport extends Export { void row() { } }")
        add("shop/CsvExportTest.java", "class CsvExportTest { @Test void writes() { new CsvExport().write(); } }")
        assertEquals("4: CsvExportTest.writes", found("CsvExport", "quote"))
        assertEquals("none", found("XmlExport", "row"))
        add("shop/AnyExportTest.java", "class AnyExportTest { Export any; @Test void parts() { any.part(); } }")
        assertEquals("on any export", "2: AnyExportTest.parts", found("XmlExport", "row"))
        assertEquals("3: AnyExportTest.parts", found("CsvExport", "quote"))
    }

    fun testCirclesEndAndTheLimitIsSaid() {
        add("shop/Ring.java", "public class Ring { void a() { b(); } void b() { a(); } }")
        assertEquals("none", found("Ring", "a"))
        add("shop/OrderServiceTest.java", "class OrderServiceTest { @Test void places() { new OrderService(new PriceService()).place(1); } }")
        assertEquals("3: OrderServiceTest.places", found("PriceService", "tax"))
        assertEquals("none, cut", found("PriceService", "tax", depth = 2))
    }

    /** A method called from everywhere, and by no test, doesn't hold the comparison up. */
    fun testAMethodWithVeryManyCallersIsCutOff() {
        add("shop/Many.java", "public class Many {\n" + (0 until 700).joinToString("\n") { "void m$it() { PriceService.round($it); }" } + "\n}")
        add("shop/ManyUsers.java", "public class ManyUsers {\n" + (0 until 700).joinToString("\n") { "void u$it() { new Many().m$it(); }" } + "\n}")
        assertEquals("none, cut", found("PriceService", "round"))
    }
}
