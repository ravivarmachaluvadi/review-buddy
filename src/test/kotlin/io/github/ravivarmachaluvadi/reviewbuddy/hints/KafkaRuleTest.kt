package io.github.ravivarmachaluvadi.reviewbuddy.hints

/** Kafka listeners added, removed or pointed elsewhere; payload types; new sends. */
class KafkaRuleTest : HintTestCase() {

    private val path = "src/main/java/shop/OrderEvents.java"

    private val base = """
        package shop;
        import org.springframework.kafka.annotation.KafkaListener;
        import org.springframework.kafka.core.KafkaTemplate;
        public class OrderEvents {
            private final KafkaTemplate<String, Object> kafkaTemplate;
            public OrderEvents(KafkaTemplate<String, Object> kafkaTemplate) {
                this.kafkaTemplate = kafkaTemplate;
            }
            @KafkaListener(topics = "orders", groupId = "shop")
            public void on(OrderPlaced event) {
                handle(event);
            }
            void handle(OrderPlaced event) {
            }
            public void publish(OrderPlaced event) {
                kafkaTemplate.send("orders", event);
            }
        }
    """

    private fun run(branch: String) = hints(HintKind.KAFKA, changed(path, base, branch))

    fun testTopicChanged() {
        val branch = base.edit("topics = \"orders\", groupId", "topics = \"orders-v2\", groupId")
        assertEquals(
            listOf("OrderEvents.on(OrderPlaced): @KafkaListener(topics = \"orders\", groupId = \"shop\") → @KafkaListener(topics = \"orders-v2\", groupId = \"shop\")"),
            run(branch),
        )
    }

    fun testPayloadTypeChanged() {
        val branch = base.edit("public void on(OrderPlaced event) {\n                handle(event);", "public void on(OrderPlacedV2 event) {\n                handle(event.toV1());")
        assertEquals(listOf("OrderEvents.on(OrderPlacedV2): the listener's payload type changed, was on(OrderPlaced)"), run(branch))
    }

    /** Phase 7p: Spring hands these over by itself. The producer has nothing to match, so "payload type changed" would be untrue. */
    fun testWhatSpringAddsIsNoPayload() {
        val on = "public void on(OrderPlaced event) {"
        assertEquals(emptyList<String>(), run(base.edit(on, "public void on(OrderPlaced event, Acknowledgment ack, Consumer<?, ?> consumer) {")))
        assertEquals(emptyList<String>(), run(base.edit(on, "public void on(@Header(\"id\") String id, @Payload OrderPlaced event, @Headers Map<String, Object> all) {")))
        assertEquals(emptyList<String>(), run(base.edit(on, "public void on(OrderPlaced renamed, ConsumerRecordMetadata where, MessageHeaders headers) {")))
        assertEquals(
            listOf("OrderEvents.on(ConsumerRecord, Acknowledgment): the listener's payload type changed, was on(OrderPlaced)"),
            run(base.edit(on, "public void on(ConsumerRecord<String, OrderPlaced> event, Acknowledgment ack) {")),
        )
    }

    /** Phase 7p: a class can listen, and its `@KafkaHandler` methods take the messages, each its type. */
    fun testTheHandlersOfAListenerClass() {
        val base = """
            package shop;
            @KafkaListener(topics = "orders")
            public class OrderEvents {
                @KafkaHandler
                public void on(OrderPlaced event) {
                }
            }
        """
        fun run(branch: String) = hints(HintKind.KAFKA, changed(path, base, branch))
        assertEquals(listOf("OrderEvents.on(OrderPlacedV2): the listener's payload type changed, was on(OrderPlaced)"), run(base.edit("on(OrderPlaced event)", "on(OrderPlacedV2 event)")))
        val paid = "                @KafkaHandler\n                public void paid(OrderPaid event) {\n                }\n"
        assertEquals(listOf("OrderEvents.paid(OrderPaid) listens on Kafka: @KafkaHandler"), run(base.edit("                @KafkaHandler\n", paid + "                @KafkaHandler\n")))
        assertEquals(listOf("OrderEvents.on(OrderPlaced) no longer listens: @KafkaHandler removed"), run(base.edit("                @KafkaHandler\n", "")))
    }

    fun testNewListener() {
        val branch = base.edit(
            "            void handle(OrderPlaced event) {",
            "            @KafkaListener(topics = \"refunds\")\n            public void onRefund(Refund refund) {\n            }\n            void handle(OrderPlaced event) {",
        )
        assertEquals(listOf("OrderEvents.onRefund(Refund) listens on Kafka: @KafkaListener(topics = \"refunds\")"), run(branch))
    }

    fun testListenerRemoved() {
        val branch = base.edit("            @KafkaListener(topics = \"orders\", groupId = \"shop\")\n", "")
        assertEquals(listOf("OrderEvents.on(OrderPlaced) no longer listens: @KafkaListener(topics = \"orders\", groupId = \"shop\") removed"), run(branch))
    }

    fun testNewSend() {
        val branch = base.edit("            void handle(OrderPlaced event) {\n", "            void handle(OrderPlaced event) {\n                kafkaTemplate.send(\"audit\", event);\n")
        assertEquals(listOf("OrderEvents.handle(OrderPlaced) sends to Kafka: kafkaTemplate.send(\"audit\", event)"), run(branch))
    }

    /** Setting a producer up, or closing it, sends nothing (phase 4j-1, as for the HTTP clients). */
    fun testSettingAProducerUpIsNotASend() {
        val branch = base.edit(
            "            void handle(OrderPlaced event) {\n",
            "            void handle(OrderPlaced event) {\n                kafkaTemplate.setObservationEnabled(true);\n                if (kafkaTemplate.isTransactional()) kafkaTemplate.getProducerFactory().reset();\n",
        )
        assertEquals(emptyList<String>(), run(branch))
    }

    fun testBodyOnlyEditOfAListenerIsQuiet() {
        val branch = base.edit("                handle(event);\n", "                if (event != null) handle(event);\n")
        assertEquals(emptyList<String>(), run(branch))
    }

    fun testExistingSendIsQuiet() {
        val branch = base.edit("                kafkaTemplate.send(\"orders\", event);\n", "                event.validate();\n                kafkaTemplate.send(\"orders\", event);\n")
        assertEquals(emptyList<String>(), run(branch))
    }

    /** A send to Kafka is the Kafka rule's, not an HTTP call to another service. */
    fun testSendIsNotAnOutboundHttpCall() {
        val branch = base.edit("            void handle(OrderPlaced event) {\n", "            void handle(OrderPlaced event) {\n                kafkaTemplate.send(\"audit\", event);\n")
        assertEquals(emptyList<String>(), hints(HintKind.OUTBOUND_CALL, changed(path, base, branch)))
    }
}
