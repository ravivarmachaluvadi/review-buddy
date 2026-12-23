package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.lang.java.JavaLanguage
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.JavaRecursiveElementWalkingVisitor
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiNewExpression
import com.intellij.psi.impl.light.LightMethodBuilder
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/**
 * Which calls are "simple" and hidden from the Flows tab and the diagrams: getters and setters that only read or write a
 * field, Lombok-style builder steps, exception constructors and result holders. Each rule has a case that is hidden and
 * one that looks like it but isn't, because a hidden call with real logic in it is the costly mistake.
 */
class TrivialCallsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun add(path: String, code: String) {
        myFixture.addFileToProject(path, code.trimIndent())
    }

    /** Every call in `shop.Calls.run`, in code order, as "call text → hidden or not". */
    private fun calls(body: String): List<String> {
        add("shop/Calls.java", "package shop;\npublic class Calls {\n    void run(Order o, Money m) {\n$body\n    }\n}")
        val run = JavaPsiFacade.getInstance(project).findClass("shop.Calls", GlobalSearchScope.projectScope(project))!!.methods.single { it.name == "run" }
        val out = ArrayList<String>()
        run.body!!.accept(object : JavaRecursiveElementWalkingVisitor() {
            override fun visitMethodCallExpression(expression: PsiMethodCallExpression) {
                super.visitMethodCallExpression(expression)
                val target = expression.resolveMethod()
                assertNotNull("doesn't resolve: ${expression.text}", target)
                out += "${expression.methodExpression.referenceName} → ${if (TrivialCalls.isTrivial(target!!)) "hidden" else "shown"}"
            }

            override fun visitNewExpression(expression: PsiNewExpression) {
                super.visitNewExpression(expression)
                val target = expression.resolveConstructor()
                assertNotNull("doesn't resolve: ${expression.text}", target)
                out += "new ${expression.classReference?.referenceName} → ${if (TrivialCalls.isTrivial(target!!)) "hidden" else "shown"}"
            }
        })
        return out
    }

    private fun addOrder() = add(
        "shop/Order.java",
        """
        package shop;
        public class Order {
            private long total;
            private long price;
            private int quantity;
            private boolean paid;
            public Order() {}
            public long getTotal() { return total; }
            public long getPrice() { return this.price; }
            public boolean isPaid() { return paid; }
            public long getAmount() { return price * quantity; }
            public long getLine(int index) { return price; }
            public void setTotal(long total) { this.total = total; }
            public Order setPrice(long price) { this.price = price; return this; }
            public void setQuantity(int quantity) { if (quantity < 0) throw new IllegalArgumentException(); this.quantity = quantity; }
        }
        """,
    )

    private fun addMoney() = add("shop/Money.java", "package shop;\npublic record Money(long amount) {}")

    fun testGettersAndSettersThatOnlyReadOrWriteAFieldAreHidden() {
        addOrder()
        addMoney()
        assertEquals(
            listOf(
                "getTotal → hidden",
                "getPrice → hidden",
                "isPaid → hidden",
                "amount → hidden",
                "setTotal → hidden",
                "setPrice → hidden",
            ),
            calls("o.getTotal(); o.getPrice(); o.isPaid(); m.amount(); o.setTotal(1); o.setPrice(2);"),
        )
    }

    fun testGettersAndSettersWithLogicOrParametersAreShown() {
        addOrder()
        addMoney()
        assertEquals(
            listOf("getAmount → shown", "getLine → shown", "setQuantity → shown"),
            calls("o.getAmount(); o.getLine(0); o.setQuantity(3);"),
        )
    }

    fun testAnAbstractGetterIsHiddenButAnAbstractActionIsNot() {
        addOrder()
        addMoney()
        add("shop/Named.java", "package shop;\npublic interface Named { String getName(); void rename(String name); }")
        assertEquals(
            listOf("getName → hidden", "rename → shown"),
            calls("Named n = null; n.getName(); n.rename(\"x\");"),
        )
    }

    fun testLombokStyleBuilderStepsAreHiddenButATopLevelBuilderClassIsNot() {
        addOrder()
        addMoney()
        add(
            "shop/Invoice.java",
            """
            package shop;
            public class Invoice {
                private long total;
                public static InvoiceBuilder builder() { return new InvoiceBuilder(); }
                public static class InvoiceBuilder {
                    private long total;
                    public InvoiceBuilder() {}
                    public InvoiceBuilder total(long total) { this.total = total; return this; }
                    public Invoice build() { Invoice invoice = new Invoice(); invoice.total = total; return invoice; }
                }
            }
            """,
        )
        add(
            "shop/QueryBuilder.java",
            """
            package shop;
            public class QueryBuilder {
                public QueryBuilder() {}
                public QueryBuilder where(String column) { return this; }
            }
            """,
        )
        assertEquals(
            // calls() lists the outer call of a chain first (the order the code reads, as the walk down does)
            listOf("build → hidden", "total → hidden", "builder → hidden", "new InvoiceBuilder → hidden", "where → shown", "new QueryBuilder → shown"),
            calls("Invoice.builder().total(5).build(); new Invoice.InvoiceBuilder(); new QueryBuilder().where(\"id\");"),
        )
    }

    fun testExceptionConstructorsAreHiddenButOtherConstructorsAreNot() {
        addOrder()
        addMoney()
        add("shop/OrderException.java", "package shop;\npublic class OrderException extends RuntimeException { public OrderException(String why) { super(why); } }")
        add("shop/Receipt.java", "package shop;\npublic class Receipt { public Receipt(String text) {} }")
        assertEquals(
            listOf("new OrderException → hidden", "new Receipt → shown", "new Order → shown"),
            calls("new OrderException(\"x\"); new Receipt(\"y\"); new Order();"),
        )
    }

    /**
     * A constructor nobody wrote has no code to read: a record's implicit one, or one Lombok makes up for `@Data`,
     * `@NoArgsConstructor` or `@AllArgsConstructor`. Found on apache/dolphinscheduler: `new Server()` on a Lombok `@Data` class
     * was drawn as a step and pushed a real call into "Others". A constructor someone wrote is shown, even an empty one, and
     * so is a record's compact constructor, which can check its values.
     */
    fun testConstructorsNobodyWroteAreHiddenButWrittenOnesAreNot() {
        addOrder()
        addMoney()
        add("shop/Price.java", "package shop;\npublic record Price(long cents) { public Price { if (cents < 0) throw new IllegalArgumentException(); } }")
        assertEquals(
            listOf("new Money → hidden", "new Price → shown", "new Order → shown"),
            calls("new Money(5); new Price(1); new Order();"),
        )
        // Lombok's plugin makes its constructors as light methods like this one (with a body text it writes), pointing at
        // the annotation that asked for them; the test IDE has no Lombok, so the class stands in for the annotation
        val order = JavaPsiFacade.getInstance(project).findClass("shop.Order", GlobalSearchScope.projectScope(project))!!
        val lombok = LightMethodBuilder(psiManager, JavaLanguage.INSTANCE, "Order").setConstructor(true).setContainingClass(order)
        lombok.navigationElement = order
        assertTrue("a constructor Lombok makes up is simple", TrivialCalls.isTrivial(lombok))
        // A light method standing in for written code (as the IDE's stand-in for a record's compact constructor does) is
        // judged as that code: hiding a constructor that checks its values is the costly mistake
        val price = JavaPsiFacade.getInstance(project).findClass("shop.Price", GlobalSearchScope.projectScope(project))!!
        val standIn = LightMethodBuilder(psiManager, JavaLanguage.INSTANCE, "Price").setConstructor(true).setContainingClass(price)
        standIn.navigationElement = price.constructors.single()
        assertFalse("a stand-in for a written constructor is shown", TrivialCalls.isTrivial(standIn))
    }

    fun testResultHoldersAreHiddenButClassesThatOnlyStartLikeOneAreNot() {
        addOrder()
        addMoney()
        add("shop/Result.java", "package shop;\npublic class Result { public static Result success(Object data) { return new Result(); } }")
        add("shop/OrderResponse.java", "package shop;\npublic class OrderResponse { public OrderResponse(long total) {} }")
        add("shop/OrderDto.java", "package shop;\npublic class OrderDto { public static OrderDto from(Order order) { return null; } }")
        add("shop/ResultProcessor.java", "package shop;\npublic class ResultProcessor { public ResultProcessor() {} public void process(Object o) {} }")
        assertEquals(
            listOf("success → hidden", "new OrderResponse → hidden", "from → hidden", "process → shown", "new ResultProcessor → shown"),
            calls("Result.success(null); new OrderResponse(1); OrderDto.from(o); new ResultProcessor().process(o);"),
        )
    }

    /** The walk down marks them, so the Flows tab and the diagrams can leave them out without searching again. */
    fun testTheWalkDownMarksSimpleCalls() {
        addOrder()
        add("shop/OrderRepository.java", "package shop;\npublic interface OrderRepository extends org.springframework.data.jpa.repository.JpaRepository<Order, Long> {}")
        add(
            "shop/OrderService.java",
            """
            package shop;
            public class OrderService {
                private OrderRepository repository;
                public Order place(Order order) {
                    order.setTotal(order.getAmount());
                    return repository.save(order);
                }
            }
            """,
        )
        val place = JavaPsiFacade.getInstance(project).findClass("shop.OrderService", GlobalSearchScope.projectScope(project))!!.methods.single { it.name == "place" }
        val callees = CallGraphBuilder(project).calleesDown(place)
        // In the order they run (phase 4h-2): the argument getAmount before setTotal
        assertEquals(
            listOf("Order.getAmount shown", "Order.setTotal hidden", "OrderRepository.save shown"),
            callees.map { "${it.method.display} ${if (it.method.trivial) "hidden" else "shown"}" },
        )
    }
}
