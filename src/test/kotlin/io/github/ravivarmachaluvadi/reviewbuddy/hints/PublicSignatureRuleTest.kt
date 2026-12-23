package io.github.ravivarmachaluvadi.reviewbuddy.hints

/** A public or protected method whose signature changed, with how many places in the project call it. */
class PublicSignatureRuleTest : HintTestCase() {

    private val path = "src/main/java/shop/PriceService.java"

    private val base = """
        package shop;
        public class PriceService {
            public long price(String sku) {
                return lookup(sku);
            }
            private long lookup(String sku) {
                return 1;
            }
            public long total(String sku, int count) {
                return price(sku) * count;
            }
        }
    """

    fun testChangedParametersAreReportedWithTheirCallers() {
        val branch = base
            .edit("public long price(String sku) {", "public long price(String sku, String currency) {")
            .edit("return price(sku) * count;", "return price(sku, \"EUR\") * count;")
        unchanged(
            "src/main/java/shop/Cart.java",
            """
            package shop;
            public class Cart {
                long sum(PriceService prices) { return prices.price("a", "EUR") + prices.price("b", "EUR"); }
            }
            """,
        )
        unchanged(
            "src/test/java/shop/PriceServiceTest.java",
            """
            package shop;
            public class PriceServiceTest {
                void prices() { new PriceService().price("a", "EUR"); }
            }
            """,
        )
        assertEquals(
            listOf("PriceService.price(String, String): parameters changed, was price(String) · 4 callers (1 in tests)"),
            hints(HintKind.PUBLIC_SIGNATURE, changed(path, base, branch, inProject = true)),
        )
    }

    fun testReturnTypeChangeWithNoCallers() {
        val branch = base.edit("public long total(String sku, int count) {", "public int total(String sku, int count) {")
            .edit("return price(sku) * count;", "return (int) price(sku) * count;")
        assertEquals(
            listOf("PriceService.total(String, int): return type changed · no callers in this project"),
            hints(HintKind.PUBLIC_SIGNATURE, changed(path, base, branch, inProject = true)),
        )
    }

    fun testNarrowedVisibilityAndAddedThrows() {
        val branch = base.edit("public long price(String sku) {", "protected long price(String sku) throws java.io.IOException {")
        assertEquals(
            listOf("PriceService.price(String): visibility, throws changed · 1 caller"),
            hints(HintKind.PUBLIC_SIGNATURE, changed(path, base, branch, inProject = true)),
        )
    }

    /** Interface methods are public without saying so. */
    fun testInterfaceMethodCounts() {
        val base = """
            package shop;
            public interface PriceLookup {
                long find(String sku);
            }
        """
        val branch = base.edit("long find(String sku);", "long find(String sku, boolean cached);")
        assertEquals(
            listOf("PriceLookup.find(String, boolean): parameters changed, was find(String) · no callers in this project"),
            hints(HintKind.PUBLIC_SIGNATURE, changed("src/main/java/shop/PriceLookup.java", base, branch, inProject = true)),
        )
    }

    /** Without the project's code (the public-PR report) the count is said to be missing, never shown as 0. */
    fun testCallersNotCountedWhenTheMethodIsNotInTheProject() {
        val branch = base.edit("public long total(String sku, int count) {", "public long total(String sku, long count) {")
        assertEquals(
            listOf("PriceService.total(String, long): parameters changed, was total(String, int) · callers not counted (not found in the open project)"),
            hints(HintKind.PUBLIC_SIGNATURE, changed(path, base, branch)),
        )
    }

    fun testPrivateSignatureChangeIsQuiet() {
        val branch = base
            .edit("private long lookup(String sku) {", "private long lookup(String sku, boolean cached) {")
            .edit("return lookup(sku);", "return lookup(sku, true);")
        assertEquals(emptyList<String>(), hints(HintKind.PUBLIC_SIGNATURE, changed(path, base, branch, inProject = true)))
    }

    fun testBodyOnlyEditOfAPublicMethodIsQuiet() {
        val branch = base.edit("return price(sku) * count;", "return count <= 0 ? 0 : price(sku) * count;")
        assertEquals(emptyList<String>(), hints(HintKind.PUBLIC_SIGNATURE, changed(path, base, branch, inProject = true)))
    }

    /** A public method of a package-private class can't be called from outside its package. */
    fun testPublicMethodOfAPackagePrivateClassIsQuiet() {
        val base = """
            package shop;
            class Rounding {
                public long round(long value) { return value; }
            }
        """
        val branch = base.edit("public long round(long value)", "public long round(long value, int digits)")
        assertEquals(emptyList<String>(), hints(HintKind.PUBLIC_SIGNATURE, changed("src/main/java/shop/Rounding.java", base, branch, inProject = true)))
    }

    /**
     * Packages named `internal`, `internals` or `impl` hold code a project doesn't offer to others (Kafka's convention; a
     * Spring service's implementation, whose callers go through its interface). The compiler finds every caller inside
     * the project, so a change there breaks nobody unseen. Seen on apache/kafka #24501: 4 such hints, all noise.
     */
    fun testPublicMethodsInInternalPackagesAreQuiet() {
        for (pkg in listOf("org.apache.kafka.streams.processor.internals", "shop.internal", "shop.service.impl", "shop.impl.pricing")) {
            val (base, branch) = tasks(pkg)
            assertEquals(pkg, emptyList<String>(), hints(HintKind.PUBLIC_SIGNATURE, changed("src/main/java/${pkg.replace('.', '/')}/Tasks.java", base, branch)))
        }
    }

    /** Only a whole package name counts: `internalapi` or `implementation` is an ordinary package. */
    fun testAPackageThatOnlyStartsLikeInternalStillCounts() {
        for (pkg in listOf("shop.internalapi", "shop.implementation", "shop.impls")) {
            val (base, branch) = tasks(pkg)
            assertEquals(
                pkg,
                listOf("Tasks.run(String, int): parameters changed, was run(String) · callers not counted (not found in the open project)"),
                hints(HintKind.PUBLIC_SIGNATURE, changed("src/main/java/${pkg.replace('.', '/')}/Tasks.java", base, branch)),
            )
        }
    }

    /** A public class in [pkg] whose public method gains a parameter: base and branch text. */
    private fun tasks(pkg: String): Pair<String, String> {
        val base = "package $pkg;\npublic class Tasks {\n    public void run(String id) { }\n}\n"
        return base to base.edit("run(String id)", "run(String id, int retries)")
    }

    /** Spring calls a bean's constructor to inject its dependencies; nobody else does, so a new parameter breaks no caller. */
    fun testSpringBeanConstructorIsQuiet() {
        val base = """
            package shop;
            import org.springframework.stereotype.Service;
            @Service
            public class OrderService {
                private final PriceService prices;
                public OrderService(PriceService prices) { this.prices = prices; }
            }
        """
        val branch = base
            .edit("private final PriceService prices;", "private final PriceService prices;\n            private final Cart cart;")
            .edit("public OrderService(PriceService prices) { this.prices = prices; }", "public OrderService(PriceService prices, Cart cart) { this.prices = prices; this.cart = cart; }")
        assertEquals(emptyList<String>(), hints(HintKind.PUBLIC_SIGNATURE, changed("src/main/java/shop/OrderService.java", base, branch, inProject = true)))
    }
}
