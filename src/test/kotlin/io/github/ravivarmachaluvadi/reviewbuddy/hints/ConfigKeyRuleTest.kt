package io.github.ravivarmachaluvadi.reviewbuddy.hints

/** Config keys the branch adds: in Spring's application/bootstrap files, and read with `@Value`. */
class ConfigKeyRuleTest : HintTestCase() {

    private val yml = "src/main/resources/application.yml"

    private val baseYml = """
        server:
          port: 8080
        spring:
          datasource:
            url: jdbc:postgresql://localhost:5432/shop
    """

    private fun run(vararg files: HintInput) = hintsWithLines(HintKind.CONFIG_KEY, *files)

    fun testNewYamlKey() {
        val branch = "$baseYml\n        discount:\n          max-percent: 20\n"
        assertEquals(listOf("8: application.yml: new key discount.max-percent"), run(changed(yml, baseYml, branch)))
    }

    fun testNewPropertiesKeysInAProfileFile() {
        val base = "server.port=8080\n"
        val branch = "server.port=8080\norder.timeout=30s\norder.retries=3\n"
        assertEquals(
            listOf("2: application-prod.properties: 2 new keys: order.timeout, order.retries"),
            run(changed("src/main/resources/application-prod.properties", base, branch)),
        )
    }

    fun testNewValuePlaceholders() {
        val base = """
            package shop;
            public class OrderService {
                private int retries;
                public OrderService() {
                }
            }
        """
        val branch = """
            package shop;
            import org.springframework.beans.factory.annotation.Value;
            public class OrderService {
                @Value("${'$'}{order.retries:3}")
                private int retries;
                private final String pricingUrl;
                public OrderService(@Value("${'$'}{pricing.url}") String pricingUrl) {
                    this.pricingUrl = pricingUrl;
                }
            }
        """
        assertEquals(
            listOf(
                "5: OrderService.retries reads new key order.retries (default 3)",
                "7: new OrderService(String) reads new key pricing.url (no default: the app won't start where it isn't set)",
            ),
            run(changed("src/main/java/shop/OrderService.java", base, branch)),
        )
    }

    /** Phase 7p: from a field to the constructor, or to a field with another name: the application asked for that key before. */
    fun testAKeyThatMovesInsideItsClassIsNotNew() {
        val base = """
            package shop;
            import org.springframework.beans.factory.annotation.Value;
            public class OrderService {
                @Value("${'$'}{order.retries:3}")
                private int retries;
                @Value("${'$'}{pricing.url}")
                private String pricingUrl;
            }
        """
        val branch = """
            package shop;
            import org.springframework.beans.factory.annotation.Value;
            public class OrderService {
                @Value("${'$'}{order.retries:3}")
                private int tries;
                private final String pricingUrl;
                public OrderService(@Value("${'$'}{pricing.url}") String pricingUrl, @Value("${'$'}{pricing.key}") String pricingKey) {
                    this.pricingUrl = pricingUrl;
                }
            }
        """
        assertEquals(
            listOf("7: new OrderService(String, String) reads new key pricing.key (no default: the app won't start where it isn't set)"),
            run(changed("src/main/java/shop/OrderService.java", base, branch)),
        )
    }

    /** Nor is one that goes to another class with its code, when a class is split: who starts the application has set it already (artemis 14370). */
    fun testAKeyThatMovesToAnotherClassIsNotNew() {
        val fields = "    @Value(\"${'$'}{order.retries:3}\") private int retries;\n    @Value(\"${'$'}{pricing.url}\") private String url;\n"
        val old = "package shop;\npublic class OrderResource {\n$fields}\n"
        val split = changed("src/main/java/shop/SubmitResource.java", null, "package shop;\npublic class SubmitResource {\n$fields    @Value(\"${'$'}{pricing}\") private String all;\n}\n")
        val new = listOf("5: SubmitResource.all reads new key pricing (no default: the app won't start where it isn't set)")
        assertEquals(new, run(changed("src/main/java/shop/OrderResource.java", old, old.replace(fields, "")), split))
        assertEquals("its old class is gone", new, run(split, changed("src/main/java/shop/OrderResource.java", old, null)))
    }

    /** Phase 7p: the key in a default is only asked for when the other one isn't set, so it is said there and not as a key of its own. */
    fun testAKeyInsideAnotherKeysDefault() {
        fun read(value: String): List<String> {
            val base = "package shop;\npublic class OrderService {\n    private String url;\n}\n"
            return run(changed("src/main/java/shop/OrderService.java", base, base.edit("    private String url;", "    @org.springframework.beans.factory.annotation.Value(\"$value\") private String url;")))
        }
        assertEquals(listOf("3: OrderService.url reads new key pricing.url (default ${'$'}{base.url}/prices)"), read("${'$'}{pricing.url:${'$'}{base.url}/prices}"))
        assertEquals(listOf("3: OrderService.url reads new key pricing.${'$'}{region}.url (no default: the app won't start where it isn't set)"), read("${'$'}{pricing.${'$'}{region}.url}"))
        assertEquals(listOf("3: OrderService.url reads new key a (default ${'$'}{b:${'$'}{c}})"), read("${'$'}{a:${'$'}{b:${'$'}{c}}}"))
        assertEquals(listOf("3: OrderService.url reads new key pricing.url (default #{null})"), read("${'$'}{pricing.url:#{null}}"))
        assertEquals(listOf("3: OrderService.url reads new key pricing.url (default empty)"), read("${'$'}{pricing.url:}"))
        assertEquals(listOf("3: OrderService.url reads new key host (default localhost)", "3: OrderService.url reads new key port (no default: the app won't start where it isn't set)"), read("http://${'$'}{host:localhost}:${'$'}{port}"))
    }

    fun testChangedValueIsQuiet() {
        assertEquals(emptyList<String>(), run(changed(yml, baseYml, baseYml.replace("port: 8080", "port: 9090"))))
    }

    fun testReorderedKeysAreQuiet() {
        val branch = """
            spring:
              datasource:
                url: jdbc:postgresql://localhost:5432/shop
            server:
              port: 8080
        """
        assertEquals(emptyList<String>(), run(changed(yml, baseYml, branch)))
    }

    fun testOtherFilesAreQuiet() {
        assertEquals(
            emptyList<String>(),
            run(
                changed("src/test/resources/application.yml", baseYml, "$baseYml\n        test-only: true\n"),
                changed("src/main/resources/messages.properties", "greeting=Hi\n", "greeting=Hi\nfarewell=Bye\n"),
            ),
        )
    }

    /** Phase 4h-3: a key added to an anchored block is new in every map that merges it. */
    fun testAKeyAddedToAnAnchoredBlockIsNewWhereverItIsMerged() {
        val base = """
            defaults: &defaults
              timeout: 5s
            orders:
              <<: *defaults
            payments:
              <<: *defaults
              timeout: 2s
        """
        val branch = base.edit("  timeout: 5s", "  timeout: 5s\n              retries: 3")
        assertEquals(
            listOf("3: application.yml: 3 new keys: defaults.retries, orders.retries, payments.retries"),
            run(changed(yml, base, branch)),
        )
    }

    /** Phase 4h-3: the same keys written as a flow map instead of a block are neither new nor removed. */
    fun testABlockRewrittenAsAFlowMapIsQuiet() {
        val base = "$baseYml\n        retry:\n          max: 3\n          delay: 1s\n"
        val branch = "$baseYml\n        retry: {max: 3, delay: 1s}\n"
        val file = changed(yml, base, branch)
        assertEquals(emptyList<String>(), run(file))
        assertEquals(emptyList<String>(), removed(file))
    }

    // Removed keys (phase 4e-1): environments that still set one are ignored without an error.

    /** Each removed-key hint as "<1-based base line>: <text>": a removed key only has a line on the base. */
    private fun removed(vararg files: HintInput): List<String> =
        all(*files).filter { it.kind == HintKind.CONFIG_KEY_REMOVED }.map { "${it.baseLine?.plus(1)}: ${it.text}" }

    private val discountYml = "$baseYml\n        discount:\n          max-percent: 20\n          code-length: 8\n"

    fun testRemovedYamlKey() {
        val branch = "$baseYml\n        discount:\n          max-percent: 20\n"
        assertEquals(listOf("9: application.yml: key discount.code-length removed"), removed(changed(yml, discountYml, branch)))
    }

    fun testRemovedPropertiesKeysInAProfileFile() {
        assertEquals(
            listOf("2: application-prod.properties: 2 keys removed: order.timeout, order.retries"),
            removed(changed("src/main/resources/application-prod.properties", "server.port=8080\norder.timeout=30s\norder.retries=3\n", "server.port=8080\n")),
        )
    }

    fun testADeletedConfigFileRemovesItsKeys() {
        assertEquals(
            listOf("2: application-dev.yml deleted: 2 keys removed: server.port, spring.datasource.url"),
            removed(changed("src/main/resources/application-dev.yml", baseYml, null)),
        )
    }

    /** The line of a removed key is one of the file as it was, so the hint knows that file, too. */
    fun testARemovedKeyOfAFileThatMovedKnowsWhereTheFileWas() {
        val moved = changed("shop-core/src/main/resources/application.yml", "shop:\n  name: a\n  size: 2\n", "shop:\n  name: a\n", basePath = "shop-web/src/main/resources/application.yml")
        val hint = all(moved).single { it.kind == HintKind.CONFIG_KEY_REMOVED }
        assertEquals("shop-web/src/main/resources/application.yml, 3", "${hint.basePath}, ${hint.baseLine!! + 1}")
    }

    /** A renamed key is a new key and a removed one: environments that set the old name now set nothing. */
    fun testARenamedKeyIsNewAndRemoved() {
        val file = changed(yml, discountYml, discountYml.edit("code-length: 8", "code-size: 8"))
        assertEquals(listOf("9: application.yml: new key discount.code-size"), run(file))
        assertEquals(listOf("9: application.yml: key discount.code-length removed"), removed(file))
    }

    fun testChangedValuesReorderingNewFilesAndOtherFilesRemoveNothing() {
        val reordered = """
            spring:
              datasource:
                url: jdbc:postgresql://localhost:5432/shop
            server:
              port: 9090
        """
        assertEquals(
            emptyList<String>(),
            removed(
                changed(yml, baseYml, reordered),
                changed("src/main/resources/application-prod.yml", null, baseYml),
                changed("src/test/resources/application.yml", baseYml, "server:\n  port: 1\n"),
                changed("src/main/resources/messages.properties", "greeting=Hi\nfarewell=Bye\n", "greeting=Hi\n"),
            ),
        )
    }
}
