package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMethod
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/**
 * Cases that need a rule of phase 7o and one of phase 7p at once: which object goes along the way (its brackets, the object around it), and
 * which children a method runs on at all. Each rule alone gives another answer. The way down and the way up have to agree.
 */
class BothRulesTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun code(text: String, path: String = "shop/Case.java"): PsiJavaFile = myFixture.addFileToProject(
        path, "package shop;\nimport java.util.*;\nimport org.springframework.web.bind.annotation.*;\n" + text.trimIndent(),
    ) as PsiJavaFile

    private fun method(file: PsiElement, name: String): PsiMethod =
        PsiTreeUtil.findChildrenOfType(file, PsiMethod::class.java).single { CallTargets.node(it).display == name }

    /** Every way down from [name], to the last step of each. */
    private fun down(file: PsiElement, name: String): List<String> {
        fun ways(node: CalleeNode): List<String> = if (node.callees.isEmpty()) listOf(node.method.display) else node.callees.flatMap(::ways).map { "${node.method.display} → $it" }
        return CallGraphBuilder(project, GraphLimits(calleeDepth = 5)).calleesDown(method(file, name)).flatMap(::ways).sorted()
    }

    /** The ways from entry points to a method, as the Flows tab has them. */
    private fun up(file: PsiElement, name: String): List<String> =
        CallGraphBuilder(project).callersUp(method(file, name)).entryPaths.map { path -> path.methods.joinToString(" → ") { it.display } }.sorted()

    /** The classes whose version a call runs, as the usual rule for one call says it. */
    private fun callers(file: PsiElement, name: String): List<String> =
        CallGraphBuilder(project).let { graph -> graph.callers(CallGraphBuilder.MethodCode(method(file, name))) }.map { it.code.node.display }.sorted()

    /** `run()` is declared by Java alone (7o), and `show()` never runs on a child that has its own (7p). */
    fun testAChildThatReplacesTheCallerOfALibrarysMethod() {
        val file = code(
            """
            abstract class Page implements Runnable { void show() { this.run(); } }
            class Plain extends Page { public void run() { } }
            class Own extends Page { void show() { } public void run() { } }
            class More extends Page { void show() { super.show(); } public void run() { } }
            """,
        )
        assertEquals(listOf("More.run", "Plain.run"), down(file, "Page.show"))
        assertEquals(listOf("Page.show"), callers(file, "Plain.run"))
        assertEquals(listOf("Page.show"), callers(file, "More.run"))
        assertEquals(emptyList<String>(), callers(file, "Own.run"))
    }

    /** The same through the type in the page's brackets: only pages that run `show()` say what their T is. */
    fun testAChildThatReplacesTheCallerSaysNothingOfItsBrackets() {
        val file = code(
            """
            interface Letter extends Runnable { }
            abstract class Page<T extends Letter> { T one; void show() { one.run(); } }
            class Mail implements Letter { public void run() { } }
            class Sms implements Letter { public void run() { } }
            class MailPage extends Page<Mail> { }
            class SmsPage extends Page<Sms> { void show() { } }
            """,
        )
        assertEquals(listOf("Mail.run"), down(file, "Page.show"))
        assertEquals(listOf("Page.show"), callers(file, "Mail.run"))
        assertEquals(emptyList<String>(), callers(file, "Sms.run"))
    }

    /** The object an inner one was made on (7o) is none whose class has its own `go()` (7p). */
    fun testAnInnerObjectIsMadeOnlyWhereItsMakerRuns() {
        val file = code(
            """
            abstract class Base {
                void go() { new Inner().call(); }
                class Inner { void call() { step(); } }
                abstract void step();
            }
            class A extends Base { void step() { } }
            class B extends Base { void go() { } void step() { } }
            @RestController class Web { Base base; @GetMapping("/go") void go() { base.go(); } }
            """,
        )
        assertEquals(listOf("B.go", "Base.go → Inner.call → A.step"), down(file, "Web.go"))
        assertEquals(listOf("Web.go → Base.go → Inner.call → A.step"), up(file, "A.step"))
        assertEquals(emptyList<String>(), up(file, "B.step"))
    }

    /** A named class inside the method: its code runs on the object of the method around it. */
    fun testALocalClassOfAMethodThatAChildReplaces() {
        val file = code(
            """
            abstract class Base {
                void go() { class Late { void call() { step(); } } new Late().call(); }
                abstract void step();
            }
            class A extends Base { void step() { } }
            class B extends Base { void go() { } void step() { } }
            @RestController class Web { Base base; @GetMapping("/go") void go() { base.go(); } }
            """,
        )
        assertEquals(listOf("Web.go → Base.go → A.step"), up(file, "A.step"))
        assertEquals(emptyList<String>(), up(file, "B.step"))
    }

    /** Both the brackets of the machine (7o) and the second type of the listener (7p) say which listener it is. */
    fun testSomethingOfTwoTypesInAMachinesBrackets() {
        val file = code(
            """
            interface Startable { }
            interface Listener<E> { void changed(); }
            class Order { }
            class Host { }
            class Machine<V> { Listener<V> last; <L extends Listener<V> & Startable> void tell(L one) { one.changed(); } }
            class OrderListener implements Listener<Order>, Startable { public void changed() { } }
            class QuietListener implements Listener<Order> { public void changed() { } }
            class HostListener implements Listener<Host>, Startable { public void changed() { } }
            @RestController class Web {
                Machine<Order> orders;
                @GetMapping("/go") void go() { orders.tell(null); }
            }
            """,
        )
        assertEquals(listOf("Machine.tell → OrderListener.changed"), down(file, "Web.go"))
        assertEquals(listOf("Web.go → Machine.tell → OrderListener.changed"), up(file, "OrderListener.changed"))
        assertEquals(emptyList<String>(), up(file, "QuietListener.changed"))
        assertEquals(emptyList<String>(), up(file, "HostListener.changed"))
    }

    /** `Op.ADD` names its object. A variable that got it once can get another constant: from a database, for example. */
    fun testAConstantIsKnownWhereItIsNamed() {
        val file = code(
            """
            enum Op { ADD { void run() { } }, SUB { void run() { } }; abstract void run(); }
            class Calc {
                private Op kept = Op.ADD;
                void named() { Op.ADD.run(); }
                void handed() { Runnable later = Op.ADD::run; }
                void held() { kept.run(); }
            }
            """,
        )
        assertEquals(listOf("Op.ADD.run"), down(file, "Calc.named"))
        assertEquals(listOf("Op.ADD.run"), down(file, "Calc.handed"))
        assertEquals(listOf("Op.ADD.run", "Op.SUB.run"), down(file, "Calc.held"))
        assertEquals(listOf("Calc.handed", "Calc.held", "Calc.named"), callers(file, "Op.ADD.run"))
        assertEquals(listOf("Calc.held"), callers(file, "Op.SUB.run"))
    }

    /** kafka: a class of the main code that isn't what the call is made on. Only a child of it in the tests is both, so only a test can meet it. */
    fun testAMockOfTheMainCodeThatOnlyATestMakesBoth() {
        val tests: VirtualFile = myFixture.tempDirFixture.findOrCreateDir("test")
        PsiTestUtil.addSourceRoot(module, tests, true)
        try {
            val file = code(
                """
                interface Context { void forward(); }
                interface InnerContext extends Context { }
                class RealContext implements InnerContext { public void forward() { } }
                class MockContext implements Context { public void forward() { } }
                class Node { void process(InnerContext context) { context.forward(); } }
                """,
            )
            val test = code("class MockInnerContext extends MockContext implements InnerContext { }\nclass NodeCheck { void check(InnerContext context) { context.forward(); } }", "test/shop/NodeCheck.java")
            assertEquals(listOf("RealContext.forward"), down(file, "Node.process"))
            assertEquals(emptyList<String>(), callers(file, "MockContext.forward").filter { it == "Node.process" })
            val call = PsiTreeUtil.findChildOfType(method(test, "NodeCheck.check"), com.intellij.psi.PsiMethodCallExpression::class.java)!!
            assertEquals(listOf("MockContext.forward", "RealContext.forward"), CallTargets.runs(call, call.resolveMethod()!!, includeTests = true).map { CallTargets.node(it).display }.sorted())
        } finally {
            PsiTestUtil.removeSourceRoot(module, tests)
        }
    }

    /** A class in the middle that nobody creates, whose children have versions of their own, below a type with brackets. */
    fun testAnAbstractVersionThatEveryChildReplaces() {
        val file = code(
            """
            interface Handler<T> { void handle(T it); }
            class Order { }
            class Host { }
            abstract class Basic<T> implements Handler<T> { public void handle(T it) { } }
            class OrderHandler extends Basic<Order> { public void handle(Order it) { } }
            class HostHandler extends Basic<Host> { }
            class Web {
                void orders(Handler<Order> all) { all.handle(null); }
                void hosts(Handler<Host> all) { all.handle(null); }
            }
            """,
        )
        assertEquals(listOf("OrderHandler.handle"), down(file, "Web.orders"))
        assertEquals(listOf("Basic.handle"), down(file, "Web.hosts"))
        assertEquals(listOf("Web.hosts"), callers(file, "Basic.handle"))
        assertEquals(listOf("Web.orders"), callers(file, "OrderHandler.handle"))
    }

    /** Read by itself ("Flow from here"), a named class inside a method still says what the T of the class around it can be: of a page that runs `show()`. */
    fun testALocalClassNamesTheBracketsOfThoseThatRunItsMethod() {
        val file = code(
            """
            interface Letter extends Runnable { }
            interface Card { void paint(); }
            abstract class Page<T extends Letter, C extends Card> {
                T one; C card;
                void show() { class Late { void call() { one.run(); card.paint(); } } new Late().call(); }
            }
            class Mail implements Letter { public void run() { } }
            class Sms implements Letter { public void run() { } }
            class Red implements Card { public void paint() { } }
            class Blue implements Card { public void paint() { } }
            class MailPage extends Page<Mail, Red> { }
            class SmsPage extends Page<Sms, Blue> { void show() { } }
            """,
        )
        assertEquals(listOf("Mail.run", "Red.paint"), down(file, "Late.call"))
        assertEquals(listOf("Page.show"), callers(file, "Mail.run"))
        assertEquals(listOf("Page.show"), callers(file, "Red.paint"))
        assertEquals(emptyList<String>(), callers(file, "Sms.run"))
        assertEquals(emptyList<String>(), callers(file, "Blue.paint"))
    }

    /** The way ends where the inner object is made: a B never gets there, because it has a `go()` of its own. */
    fun testAWayThatStartsWhereAnInnerObjectIsMade() {
        val file = code(
            """
            abstract class Base {
                @org.springframework.scheduling.annotation.Scheduled(fixedRate = 1000) void go() { new Inner().call(); }
                class Inner { void call() { step(); } }
                abstract void step();
            }
            class A extends Base { void step() { } }
            class B extends Base { void go() { } void step() { } }
            """,
        )
        assertEquals(listOf("Base.go → Inner.call → A.step"), up(file, "A.step"))
        assertEquals(emptyList<String>(), up(file, "B.step"))
    }

    /** One version for two listeners, of which only one is of both types: the way up from the other's own step ends there. */
    fun testTheSecondTypeCountsForTheObjectOfTheWayToo() {
        val file = code(
            """
            interface Startable { }
            interface Listener<E> { void changed(); }
            class Order { }
            class Machine<V> { <L extends Listener<V> & Startable> void tell(L one) { one.changed(); } }
            abstract class Basic<E> implements Listener<E> { public void changed() { step(); } abstract void step(); }
            class Loud extends Basic<Order> implements Startable { void step() { } }
            class Quiet extends Basic<Order> { void step() { } }
            @RestController class Web { Machine<Order> orders; @GetMapping("/go") void go() { orders.tell(null); } }
            """,
        )
        assertEquals(listOf("Machine.tell → Basic.changed → Loud.step"), down(file, "Web.go"))
        assertEquals(listOf("Web.go → Machine.tell → Basic.changed → Loud.step"), up(file, "Loud.step"))
        assertEquals(emptyList<String>(), up(file, "Quiet.step"))
    }

    /** What `catch (Late | Lost e)` caught stays one of the two along the way, in a method they both have from their parent. */
    fun testOneOfTwoCaughtExceptionsAlongTheWay() {
        val file = code(
            """
            abstract class Failure extends RuntimeException { void show() { step(); } abstract void step(); }
            class Late extends Failure { void step() { } }
            class Lost extends Failure { void step() { } }
            class Other extends Failure { void step() { } }
            @RestController class Web { void work() { } @GetMapping("/go") void go() { try { work(); } catch (Late | Lost e) { e.show(); } } }
            """,
        )
        assertEquals(listOf("Failure.show → Late.step", "Failure.show → Lost.step", "Web.work"), down(file, "Web.go"))
        assertEquals(listOf("Web.go → Failure.show → Late.step"), up(file, "Late.step"))
        assertEquals(emptyList<String>(), up(file, "Other.step"))
    }

    /** Only a lambda is of both types, and its interface has a `go()` of its own. */
    fun testALambdaIsAllThereIsOfTwoTypes() {
        val file = code(
            """
            interface Step { default void go() { } void run(); }
            interface Urgent { }
            interface Quick extends Step, Urgent { default void go() { } }
            class Slow implements Step { public void run() { } }
            class Web {
                <T extends Step & Urgent> void both(T it) { it.go(); }
                void start() { Quick quick = () -> { }; both(quick); }
            }
            """,
        )
        assertEquals(listOf("Quick.go"), down(file, "Web.both"))
        assertEquals(listOf("Web.both"), callers(file, "Quick.go"))
        assertEquals(emptyList<String>(), callers(file, "Step.go"))
    }

    /** Nobody extends it yet, so its objects come from elsewhere: a call of its method is one all the same. */
    fun testAnAbstractClassThatNobodyExtends() {
        val file = code("abstract class Weekly { void go() { } }\nclass Web { Weekly weekly; void web() { weekly.go(); } }")
        assertEquals(listOf("Weekly.go"), down(file, "Web.web"))
        assertEquals(listOf("Web.web"), callers(file, "Weekly.go"))
    }

    /** `Repo<Named>` is no repository of orders, although some class could be both an order and named. */
    fun testAnInterfaceInBracketsIsNoOtherClass() {
        val file = code(
            """
            interface Repo<T> { void save(T t); }
            interface Named { }
            class Order { }
            class Orders implements Repo<Order> { public void save(Order o) { } }
            class Names implements Repo<Named> { public void save(Named n) { } }
            class Web { Repo<Named> names; void web() { names.save(null); } }
            """,
        )
        assertEquals(listOf("Names.save"), down(file, "Web.web"))
        assertEquals(emptyList<String>(), callers(file, "Orders.save"))
    }
}
