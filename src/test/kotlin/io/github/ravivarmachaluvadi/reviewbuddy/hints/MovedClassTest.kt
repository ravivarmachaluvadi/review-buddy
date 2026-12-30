package io.github.ravivarmachaluvadi.reviewbuddy.hints

/**
 * A class moved to another package with its file: the change map has it once as deleted and once as added, because its full name changed. The
 * hints about its code compare it with what it was: nothing in it is new, or gone, only because of the move.
 */
class MovedClassTest : HintTestCase() {

    private val old = "src/main/java/shop/OrderEvents.java"
    private val new = "src/main/java/shop/events/OrderEvents.java"

    private val base = """
        package shop;
        import org.springframework.kafka.annotation.KafkaListener;
        import org.springframework.kafka.core.KafkaTemplate;
        public class OrderEvents {
            private final KafkaTemplate<String, Object> kafkaTemplate;
            private final RestTemplate restTemplate;
            @KafkaListener(topics = "orders", containerFactory = "plain")
            public void on(OrderPlaced event) {
                try {
                    kafkaTemplate.send("audit", event);
                } catch (IllegalStateException e) {
                }
            }
            @KafkaListener(topics = "refunds")
            public void refund(Refund event) {
                restTemplate.postForObject("/refunds", event, String.class);
            }
            @Transactional
            public void save(OrderPlaced event) {
            }
        }
    """

    private fun moved(branch: String) = changed(new, base, branch.edit("package shop;", "package shop.events;"), basePath = old)

    private fun aboutCode(input: HintInput) = all(input).filter { it.kind != HintKind.PUBLIC_METHOD_DELETED }

    fun testNothingIsNewOnlyBecauseItMoved() {
        assertEquals(emptyList<String>(), aboutCode(moved(base)).map { it.text })
        assertEquals(listOf("class OrderEvents deleted, with 3 public methods"), hints(HintKind.PUBLIC_METHOD_DELETED, moved(base)))
    }

    fun testWhatChangedOnTheWayIsSaid() {
        val input = moved(base.edit("containerFactory = \"plain\"", "containerFactory = \"retrying\"").edit("            @Transactional\n", ""))
        assertEquals(
            listOf("8: OrderEvents.on(OrderPlaced): @KafkaListener(topics = \"orders\", containerFactory = \"plain\") → @KafkaListener(topics = \"orders\", containerFactory = \"retrying\")"),
            hintsWithLines(HintKind.KAFKA, input),
        )
        assertEquals(listOf("OrderEvents.save(OrderPlaced): @Transactional removed"), hints(HintKind.TRANSACTIONAL, input))
        // The one that is there now: found again under its new name
        assertEquals("shop.events.OrderEvents#on(OrderPlaced)", aboutCode(input).first { it.kind == HintKind.KAFKA }.member!!.key)
    }

    fun testWhatCameAndWentOnTheWay() {
        val refund = "            @KafkaListener(topics = \"refunds\")\n            public void refund(Refund event) {\n                restTemplate.postForObject(\"/refunds\", event, String.class);\n            }\n"
        val input = moved(base.edit(refund, "            @KafkaListener(topics = \"returns\")\n            public void returned(Return event) {\n            }\n"))
        assertEquals(
            listOf("OrderEvents.refund(Refund) no longer listens: @KafkaListener(topics = \"refunds\") removed", "OrderEvents.returned(Return) listens on Kafka: @KafkaListener(topics = \"returns\")"),
            hints(HintKind.KAFKA, input),
        )
        assertEquals("shop.OrderEvents#refund(Refund)", aboutCode(input).first { "no longer" in it.text }.member!!.key)
    }

    fun testARepositoryAndAClient() {
        val orders = """
            package shop;
            import org.springframework.data.jpa.repository.JpaRepository;
            public interface OrderRepository extends JpaRepository<Order, Long> {
                List<Order> findByCustomer(String customer);
                @Query("select o from Order o where o.open = true")
                List<Order> findOpen();
                class Line {
                }
            }
        """
        fun run(branch: String) = aboutCode(changed("src/main/java/shop/data/OrderRepository.java", orders, branch.edit("package shop;", "package shop.data;"), basePath = "src/main/java/shop/OrderRepository.java")).map { it.text }
        assertEquals(emptyList<String>(), run(orders))
        assertEquals("only a space", emptyList<String>(), run(orders.edit("List<Order> findOpen();", "List<Order>  findOpen();")))
        assertEquals(listOf("OrderRepository.findOpen() changed: query written in @Query"), run(orders.edit("o.open = true", "o.open = false")))

        val client = """
            package shop;
            @FeignClient("prices")
            public interface PriceClient {
                @GetMapping("/prices")
                String prices();
            }
        """
        assertEquals(emptyList<String>(), aboutCode(changed("src/main/java/shop/out/PriceClient.java", client, client.edit("package shop;", "package shop.out;"), basePath = "src/main/java/shop/PriceClient.java")).map { it.text })
    }

    /** A class of its own that only has the same name is no moved one: it is in another file. */
    fun testAnotherClassOfThatName() {
        val inputs = arrayOf(changed(old, base, null), changed(new, null, base.edit("package shop;", "package shop.events;")))
        assertEquals(4, hints(HintKind.KAFKA, *inputs).count { "listens" in it })
    }
}
