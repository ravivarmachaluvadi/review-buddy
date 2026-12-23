package io.github.ravivarmachaluvadi.reviewbuddy.hints

/**
 * Phase 4h-3: a client held somewhere the 4a-1 lookup didn't see, a local `var`, a lambda or for-each variable, a field
 * the class inherits; and the nearest declaration of a name winning over one in another block. The outbound-call rule
 * and the Kafka rule share the lookup (`ClientCalls`), so one Kafka case stands for both.
 */
class ClientVariablesTest : HintTestCase() {

    private val path = "src/main/java/shop/PriceClient.java"

    /** [body] is the changed method's body on the branch; on the base the method returns 0. */
    private fun priceClient(body: String, fields: String = "", extends: String = "", imports: String = "") = """
        package shop;
        import java.util.List;
        import java.util.Map;
        import org.springframework.web.client.RestTemplate;
        $imports
        public class PriceClient$extends {
            $fields
            public long price(String sku) {
                $body
            }
        }
    """

    private fun outbound(branchBody: String, fields: String = "", extends: String = "", imports: String = ""): List<String> =
        hintsWithLines(
            HintKind.OUTBOUND_CALL,
            changed(path, priceClient("return 0;", fields, extends, imports), priceClient(branchBody, fields, extends, imports)),
        )

    fun testAVarHoldingANewClient() {
        assertEquals(
            listOf("10: PriceClient.price(String) calls RestTemplate: rest.getForObject(\"/prices/\" + sku, Long.class)"),
            outbound("var rest = new RestTemplate();\n                return rest.getForObject(\"/prices/\" + sku, Long.class);"),
        )
    }

    /** `WebClient.builder()...build()` and `HttpClient.newHttpClient()` give the client; the chain counts once. */
    fun testAVarHoldingAClientFromAFactoryOrABuilder() {
        assertEquals(
            listOf(
                "10: PriceClient.price(String) calls WebClient: client.get().uri(\"/{sku}\", sku).retrieve().bodyToMono(Long.class).block()",
                "12: PriceClient.price(String) calls HttpClient: http.send(request, handler)",
            ),
            outbound(
                """var client = WebClient.builder().baseUrl("http://prices").build();
                Long price = client.get().uri("/{sku}", sku).retrieve().bodyToMono(Long.class).block();
                var http = HttpClient.newHttpClient();
                http.send(request, handler);
                return price;""",
            ),
        )
    }

    /** A builder isn't the client yet, and what a call returns (a response) isn't a client either. */
    fun testAVarHoldingABuilderOrAResponseIsQuiet() {
        assertEquals(
            listOf("12: PriceClient.price(String) calls RestTemplate: rest.getForEntity(\"/prices/\" + sku, Long.class)"),
            outbound(
                """var builder = WebClient.builder();
                builder.baseUrl("http://prices");
                var rest = new RestTemplate();
                var response = rest.getForEntity("/prices/" + sku, Long.class);
                return response.getBody();""",
            ),
        )
    }

    fun testALambdaParameterWithAWrittenType() {
        assertEquals(
            listOf("9: PriceClient.price(String) calls RestTemplate: m.put(\"/prices/\" + sku, 1L)"),
            outbound("mirrors.forEach((RestTemplate m) -> m.put(\"/prices/\" + sku, 1L));\n                return 1;", fields = "private List<Object> mirrors;"),
        )
    }

    /** No written type: the client type among the generics of the variable the lambda goes over. */
    fun testALambdaParameterTakesTheClientTypeOfWhatItGoesOver() {
        assertEquals(
            listOf("9: PriceClient.price(String) calls RestTemplate: m.put(\"/prices/\" + sku, 1L)"),
            outbound("mirrors.stream().filter(m -> m != null).forEach(m -> m.put(\"/prices/\" + sku, 1L));\n                return 1;", fields = "private List<RestTemplate> mirrors;"),
        )
    }

    /** `Map.forEach((key, value) -> ...)`: by position; the key's calls are not client calls. */
    fun testAMapLambdaMatchesItsParametersByPosition() {
        assertEquals(
            listOf("9: PriceClient.price(String) calls RestTemplate: rest.put(\"/\" + region.trim() + \"/prices/\" + sku, 1L)"),
            outbound(
                "regions.forEach((region, rest) -> rest.put(\"/\" + region.trim() + \"/prices/\" + sku, 1L));\n                return 1;",
                fields = "private Map<String, RestTemplate> regions;",
            ),
        )
    }

    fun testAForEachVariable() {
        assertEquals(
            listOf(
                "11: PriceClient.price(String) calls RestTemplate: mirror.delete(\"/prices/\" + sku)",
                "14: PriceClient.price(String) calls RestTemplate: backup.delete(\"/prices/\" + sku)",
            ),
            outbound(
                """for (var mirror : mirrors) {
                    mirror.delete("/prices/" + sku);
                }
                for (RestTemplate backup : backups) {
                    backup.delete("/prices/" + sku);
                }
                return 1;""",
                fields = "private RestTemplate[] mirrors;\n            private List<Object> backups;",
            ),
        )
    }

    /** Lambdas and loops over things that hold no client stay quiet, and so do their calls. */
    fun testLambdasAndLoopsOverOtherThingsAreQuiet() {
        assertEquals(
            emptyList<String>(),
            outbound(
                """skus.forEach(s -> s.trim());
                prices.forEach((k, v) -> v.longValue());
                for (var s : skus) {
                    s.strip();
                }
                return 1;""",
                fields = "private List<String> skus;\n            private Map<String, Long> prices;",
            ),
        )
    }

    /** Two blocks may each declare the same name: the one around the call decides its type. */
    fun testTheNearestDeclarationOfANameWins() {
        assertEquals(
            listOf("11: PriceClient.price(String) calls RestTemplate: c.put(\"/prices/\" + sku, 1L)"),
            outbound(
                """{
                    RestTemplate c = new RestTemplate();
                    c.put("/prices/" + sku, 1L);
                }
                {
                    Cache c = cache;
                    c.get(sku);
                }
                return 1;""",
                fields = "private Cache cache;",
            ),
        )
    }

    /** A field the class inherits, from a parent in the same package, and from a grandparent imported from another. */
    fun testAFieldTheClassInherits() {
        unchanged(
            "src/main/java/shop/http/HttpSupport.java",
            """
            package shop.http;
            import org.springframework.web.client.RestTemplate;
            public abstract class HttpSupport {
                protected RestTemplate rest;
            }
            """,
        )
        unchanged(
            "src/main/java/shop/BaseClient.java",
            """
            package shop;
            import org.springframework.web.client.RestTemplate;
            import shop.http.HttpSupport;
            public abstract class BaseClient<T> extends HttpSupport {
                protected RestTemplate audit;
            }
            """,
        )
        assertEquals(
            listOf(
                "9: PriceClient.price(String) calls RestTemplate: rest.getForObject(\"/prices/\" + sku, Long.class)",
                "10: PriceClient.price(String) calls RestTemplate: super.audit.put(\"/audit\", sku)",
            ),
            outbound(
                "long price = rest.getForObject(\"/prices/\" + sku, Long.class);\n                super.audit.put(\"/audit\", sku);\n                return price;",
                extends = " extends BaseClient<Long>",
            ),
        )
    }

    /**
     * Quiet: a parent's private field (not inherited), a parent's field of another type, a local that hides the inherited
     * field, and a parent that isn't in the project.
     */
    fun testInheritedLookalikesAreQuiet() {
        unchanged(
            "src/main/java/shop/BaseClient.java",
            """
            package shop;
            import org.springframework.web.client.RestTemplate;
            public abstract class BaseClient {
                private RestTemplate secret;
                protected Cache rest;
                protected RestTemplate audit;
            }
            """,
        )
        assertEquals(
            emptyList<String>(),
            outbound(
                """secret.put("/x", sku);
                rest.get(sku);
                Cache audit = new Cache();
                audit.put("/audit", sku);
                return 1;""",
                extends = " extends BaseClient",
            ),
        )
        assertEquals(
            emptyList<String>(),
            outbound("rest.put(\"/x\", sku);\n                return 1;", extends = " extends GatewaySupport", imports = "import org.example.GatewaySupport;"),
        )
    }

    /** The Kafka rule uses the same lookup: a producer held in a `var` sends. */
    fun testAKafkaProducerInAVar() {
        val path = "src/main/java/shop/OrderEvents.java"
        fun events(body: String) = """
            package shop;
            import org.apache.kafka.clients.producer.KafkaProducer;
            public class OrderEvents {
                public void publish(String id) {
                    $body
                }
            }
        """
        assertEquals(
            listOf("OrderEvents.publish(String) sends to Kafka: producer.send(new ProducerRecord<>(\"orders\", id))"),
            hints(
                HintKind.KAFKA,
                changed(path, events("log(id);"), events("var producer = new KafkaProducer<String, String>(props());\n                    producer.send(new ProducerRecord<>(\"orders\", id));")),
            ),
        )
    }
}
