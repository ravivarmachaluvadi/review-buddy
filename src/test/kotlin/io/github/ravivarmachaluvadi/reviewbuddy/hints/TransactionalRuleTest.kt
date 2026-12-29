package io.github.ravivarmachaluvadi.reviewbuddy.hints

/** `@Transactional` added, removed or changed, and new calls that skip Spring's proxy. */
class TransactionalRuleTest : HintTestCase() {

    private val path = "src/main/java/shop/OrderService.java"

    private val base = """
        package shop;
        import org.springframework.transaction.annotation.Transactional;
        public class OrderService {
            private final OrderStore store;
            public OrderService(OrderStore store) { this.store = store; }
            public void place(Order order) {
                audit(order);
            }
            @Transactional
            public void save(Order order) {
                store.save(order);
            }
            void audit(Order order) {
            }
        }
    """

    private fun run(branch: String, base: String = this.base) = hints(HintKind.TRANSACTIONAL, changed(path, base, branch))

    fun testAddedOnAMethod() {
        val branch = base.edit("    public void place(Order order) {", "    @Transactional\n            public void place(Order order) {")
        assertEquals(listOf("OrderService.place(Order): @Transactional added"), run(branch))
    }

    fun testRemovedFromAMethod() {
        val branch = base.edit("@Transactional\n            public void save(", "public void save(")
        assertEquals(listOf("OrderService.save(Order): @Transactional removed"), run(branch))
    }

    fun testAttributesChanged() {
        val branch = base.edit("@Transactional\n            public void save(", "@Transactional(readOnly = true)\n            public void save(")
        assertEquals(listOf("OrderService.save(Order): @Transactional → @Transactional(readOnly = true)"), run(branch))
    }

    fun testAddedOnTheClass() {
        val branch = base.edit("public class OrderService {", "@Transactional\n        public class OrderService {")
        assertEquals(listOf("class OrderService: @Transactional added"), run(branch))
    }

    fun testNewSelfCallSkipsTheProxy() {
        val branch = base.edit("                audit(order);\n", "                audit(order);\n                save(order);\n")
        assertEquals(
            listOf("8: OrderService.place(Order) calls save(Order) on its own class: Spring's proxy is skipped, so its @Transactional doesn't apply"),
            hintsWithLines(HintKind.TRANSACTIONAL, changed(path, base, branch)),
        )
    }

    /** Phase 7p: a new method of the same name, for another class named Order, doesn't make the old call a new one. */
    fun testAnOldSelfCallStaysOldBesideANewMethodThatIsCalledAlike() {
        val before = base.edit("import org", "import shop.model.Order;\n        import org").edit("                audit(order);\n", "                save(order);\n")
        val branch = before.edit("                save(order);\n", "                save(order);\n                audit(order);\n")
            .edit("            void audit(", "            @Transactional\n            public void save(stock.Order order) {\n            }\n            void audit(")
        assertEquals(emptyList<String>(), run(branch, before))
    }

    fun testSelfCallThroughThisCounts() {
        val branch = base.edit("                audit(order);\n", "                this.save(order);\n")
        assertEquals(
            listOf("OrderService.place(Order) calls save(Order) on its own class: Spring's proxy is skipped, so its @Transactional doesn't apply"),
            run(branch),
        )
    }

    /** The caller's own transaction doesn't help when the callee asks for different settings, e.g. a new transaction. */
    fun testSelfCallFromATransactionWithOtherSettings() {
        val base = this.base
            .edit("    public void place(Order order) {", "    @Transactional\n            public void place(Order order) {")
            .edit("@Transactional\n            public void save(", "@Transactional(propagation = Propagation.REQUIRES_NEW)\n            public void save(")
        val branch = base.edit("                audit(order);\n", "                audit(order);\n                save(order);\n")
        assertEquals(
            listOf("OrderService.place(Order) calls save(Order) on its own class: Spring's proxy is skipped, so its @Transactional doesn't apply"),
            run(branch, base),
        )
    }

    /** Phase 7p: the rule reads the text alone, so of two methods that take as many values it can't tell which one is called. */
    fun testSelfCallThatMayMeanAnotherMethodOfThatName() {
        val base = this.base.edit("            void audit(Order order) {", "            public void save(Item item) {\n            }\n            void save(Order order, int times) {\n            }\n            void audit(Order order) {")
        val branch = base.edit("                audit(order);\n", "                save(order.item());\n")
        assertEquals(
            listOf("OrderService.place(Order) may call save(Order) on its own class: Spring's proxy is skipped, so its @Transactional doesn't apply"),
            run(branch, base),
        )
    }

    fun testSelfCallWithAnyNumberOfValues() {
        val base = this.base.edit("public void save(Order order) {", "public void save(Order... orders) {")
        val branch = base.edit("                audit(order);\n", "                save(order, order, order);\n")
        assertEquals(
            listOf("OrderService.place(Order) calls save(Order[]) on its own class: Spring's proxy is skipped, so its @Transactional doesn't apply"),
            run(branch, base),
        )
    }

    /** A method of that name that takes another number of values isn't the one with the `@Transactional`. */
    fun testCallWithAnotherNumberOfValuesIsQuiet() {
        val base = this.base.edit("            void audit(Order order) {", "            void save(Order order, int times) {\n            }\n            void audit(Order order) {")
        val branch = base.edit("                audit(order);\n", "                save(order, 2);\n")
        assertEquals(emptyList<String>(), run(branch, base))
    }

    fun testBodyEditInsideATransactionalMethodIsQuiet() {
        val branch = base.edit("store.save(order);", "store.save(order);\n                store.flush();")
        assertEquals(emptyList<String>(), run(branch))
    }

    /** Another bean's method of the same name goes through that bean's proxy. */
    fun testCallToAnotherBeanIsQuiet() {
        val branch = base.edit("                audit(order);\n", "                audit(order);\n                store.save(order);\n")
        assertEquals(emptyList<String>(), run(branch))
    }

    /** The same settings on both: the call runs inside the caller's transaction, which is what it asked for. */
    fun testSelfCallFromTheSameTransactionIsQuiet() {
        val base = this.base.edit("    public void place(Order order) {", "    @Transactional\n            public void place(Order order) {")
        val branch = base.edit("                audit(order);\n", "                audit(order);\n                save(order);\n")
        assertEquals(emptyList<String>(), run(branch, base))
    }

    /** The self-call was already there: the change elsewhere in the method didn't add it. */
    fun testOldSelfCallIsQuiet() {
        val base = this.base.edit("                audit(order);\n", "                save(order);\n")
        val branch = base.edit("                save(order);\n", "                save(order);\n                audit(order);\n")
        assertEquals(emptyList<String>(), run(branch, base))
    }

    /** A brand-new transactional service is ordinary code, not a change to an existing transaction. */
    fun testNewClassIsQuiet() {
        assertEquals(emptyList<String>(), hints(HintKind.TRANSACTIONAL, changed(path, null, base)))
    }
}
