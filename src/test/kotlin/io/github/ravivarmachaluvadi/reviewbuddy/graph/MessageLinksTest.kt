package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import java.util.concurrent.TimeUnit

/** Phase 7c: which listeners get a message, by the name it is sent to. */
class MessageLinksTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private val imports = """
        import org.apache.kafka.clients.producer.*;
        import org.springframework.amqp.core.*;
        import org.springframework.amqp.rabbit.annotation.*;
        import org.springframework.amqp.rabbit.core.*;
        import org.springframework.beans.factory.annotation.Value;
        import org.springframework.jms.annotation.*;
        import org.springframework.jms.core.*;
        import org.springframework.kafka.annotation.*;
        import org.springframework.kafka.core.*;
        import org.springframework.kafka.support.KafkaHeaders;
        import org.springframework.messaging.Message;
        import org.springframework.messaging.support.MessageBuilder;
    """.trimIndent()

    /** [app]: the folder of one application among several, with `src/main/java` in it. */
    private fun add(name: String, body: String, app: String? = null, before: String = "") {
        val folder = if (app == null) "shop" else "$app/src/main/java/shop"
        myFixture.addFileToProject("$folder/$name.java", "package shop;\n$imports\n$before public class $name {\n$body\n}")
    }

    private fun config(name: String, text: String, app: String? = null) {
        myFixture.addFileToProject((if (app == null) "" else "$app/src/main/resources/") + name, text.trimIndent())
    }

    private fun method(name: String): PsiMethod =
        JavaPsiFacade.getInstance(project).findClass("shop." + name.substringBefore('.'), GlobalSearchScope.projectScope(project))!!.methods.single { it.name == name.substringAfter('.') }

    /** "Kafka orders → Pay.on", or "Kafka · why there is no link". */
    private fun sent(name: String): List<String> = MessageLinks(project).sends(method(name)).map { sent ->
        sent.message.text + (if (sent.listeners.isEmpty()) " · ${sent.why}" else " → " + sent.listeners.joinToString { CallTargets.node(it).display })
    }

    private fun listener(name: String, topics: String, app: String? = null, before: String = "") = add(name, "@KafkaListener(topics = $topics) public void on(String m) { }", app, before)

    private fun send(expression: String, fields: String = "", parameters: String = "", app: String? = null) =
        add("Out", "KafkaTemplate<String, String> kafka; $fields\n public void out($parameters) { $expression }", app)

    private val none = "no listener of that name found in this project"

    // ---- names ----

    /** Each value names the next one eight times: written out, 16 million texts, and the last one is long. The rest of the project still has its links. */
    fun testConfigurationValuesThatMultiply() {
        config("application.properties", (0..7).joinToString("") { "p$it=" + "\${p${it + 1}}".repeat(8) + "\n" } + "p8=" + "y".repeat(100) + "\nok=orders\n")
        listener("Pay", "\"\${ok}\"")
        listener("Odd", "\"\${p0}\"")
        send("kafka.send(topic, \"a\"); kafka.send(odd, \"b\");", fields = "@Value(\"\${ok}\") String topic; @Value(\"\${p0}\") String odd;")
        assertEquals(listOf("Kafka orders → Pay.on", "Kafka · the name is worked out while the code runs"), sentInTime())
    }

    /** The same in code: each variable is made of the next one forty times. */
    fun testVariablesThatMultiply() {
        listener("Pay", "\"orders\"")
        val variables = (3 downTo 0).joinToString(" ") { "String s$it = " + List(40) { _ -> "s${it + 1}" }.joinToString(" + ") + ";" }
        send("String s4 = System.lineSeparator(); $variables kafka.send(s0, \"a\"); kafka.send(\"orders\", \"b\");")
        assertEquals(listOf("Kafka · the name is worked out while the code runs", "Kafka orders → Pay.on"), sentInTime())
    }

    /** The limits are for one name, not for all names of the project together. */
    fun testALotOfNamesAreEachWorkedOut() {
        config("application.properties", "ok=orders\n")
        listener("Pay", "\"orders\"")
        send("String end = \"ers\"; " + "kafka.send(topic, \"a\"); kafka.send(\"ord\" + end, \"a\"); ".repeat(600), fields = "@Value(\"\${ok}\") String topic;")
        assertEquals(List(1_200) { "Kafka orders → Pay.on" }, sent("Out.out"))

        add("Topics", "private String ok; public String getOk() { return ok; } public void setOk(String s) { ok = s; }", before = "@org.springframework.boot.context.properties.ConfigurationProperties(\"my\")")
        config("bootstrap.properties", "my.ok=orders\n")
        add("More", "KafkaTemplate<String, String> kafka; Topics topics; public void out() { ${"kafka.send(topics.getOk(), \"a\"); ".repeat(1_200)} }")
        assertEquals(List(1_200) { "Kafka orders → Pay.on" }, sent("More.out"))
    }

    private fun sentInTime(): List<String> =
        ApplicationManager.getApplication().executeOnPooledThread<List<String>> { ReadAction.compute<List<String>, Throwable> { sent("Out.out") } }.get(20, TimeUnit.SECONDS)

    /** A file far bigger than any configuration isn't read at all. */
    fun testAConfigurationFileOfManyMegabytesIsLeftOut() {
        config("application.properties", "ok=orders\n" + "# comment\n".repeat(300_000))
        listener("Pay", "\"\${ok}\"")
        send("kafka.send(\"orders\", \"a\");")
        assertEquals(listOf("Kafka orders · $none"), sent("Out.out"))
    }

    fun testTheSameNameAndOnlyTheSameName() {
        listener("Pay", "\"orders\"")
        listener("Audit", "{\"refunds\", \"orders\"}")
        listener("Other", "\"orders-dlt\"")
        send("kafka.send(\"orders\", \"x\"); kafka.send(\"Orders\", \"key\", \"x\");")
        assertEquals(listOf("Kafka orders → Audit.on, Pay.on", "Kafka Orders · $none"), sent("Out.out"))
    }

    fun testConstantsAreJoinedAndVariablesThatNeverChangeAreFollowed() {
        add("Names", "public static final String BASE = \"shop.\"; public static final String ORDERS = BASE + \"orders\";")
        listener("Pay", "Names.ORDERS")
        send(
            "String topic = Names.BASE + suffix; kafka.send(topic, \"a\"); String other = \"shop.orders\"; other = other + 1; kafka.send(other, \"b\"); kafka.send(changed, \"c\");",
            fields = "private final String suffix = \"orders\"; private String changed = \"shop.orders\"; void set(String s) { changed = s; }",
        )
        assertEquals(listOf("Kafka shop.orders → Pay.on", "Kafka · the name is worked out while the code runs", "Kafka · the name is worked out while the code runs"), sent("Out.out"))
    }

    fun testANameFromTheConfiguration() {
        config("application.yml", """
            topics:
              orders: "shop.orders" # the main one
              refunds: ${'$'}{topics.orders}.refunds
        """)
        config("application.properties", "topics.stock-level=stock")
        listener("Pay", "\"\${topics.orders}\"")
        listener("Refund", "\"shop.orders.refunds\"")
        listener("Stock", "\"stock\"")
        add("Out", """
            @Value("${'$'}{topics.orders}") private String orders;
            private final String refunds; private final String level;
            private final KafkaTemplate<String, String> kafka;
            public Out(KafkaTemplate<String, String> kafka, @Value("${'$'}{topics.refunds}") String refunds, @Value("${'$'}{topics.stockLevel:none}") String level) {
              this.kafka = kafka; this.refunds = refunds; this.level = level;
            }
            public void out() { kafka.send(orders, "a"); kafka.send(refunds, "b"); kafka.send(level, "c"); }
        """)
        assertEquals(listOf("Kafka shop.orders → Pay.on", "Kafka shop.orders.refunds → Refund.on", "Kafka stock → Stock.on"), sent("Out.out"))
        assertEquals("Kafka \${topics.orders}", MessageLinks(project).sends(method("Out.out")).first().message.written)
    }

    fun testADefaultCountsWhereTheConfigurationSaysNothing() {
        listener("Pay", "\"\${topics.orders:orders}\"")
        send("kafka.send(\"orders\", \"a\"); kafka.send(\"\${topics.orders:orders}\", \"b\");")
        // Only an annotation's text is looked up: the second name is that very text
        assertEquals(listOf("Kafka orders → Pay.on", "Kafka \${topics.orders:orders} · $none"), sent("Out.out"))
    }

    /** The same key on both sides is the same topic, whatever it is. A name written out matches only when every profile says it. */
    fun testAKeyWhoseValueDependsOnTheProfile() {
        config("application-dev.yml", "topics:\n  orders: orders-dev\n  same: one")
        config("application-prod.yml", "topics:\n  orders: orders-prod\n  same: one")
        listener("Pay", "\"\${topics.orders}\"")
        listener("One", "\"one\"")
        listener("Dev", "\"orders-dev\"")
        send("kafka.send(orders, \"a\"); kafka.send(same, \"b\"); kafka.send(\"orders-prod\", \"c\"); kafka.send(missing, \"d\");",
            fields = "@Value(\"\${topics.orders}\") String orders; @Value(\"\${topics.same}\") String same; @Value(\"\${topics.missing}\") String missing;")
        assertEquals(
            listOf("Kafka \${topics.orders} → Pay.on", "Kafka one → One.on", "Kafka orders-prod · $none", "Kafka \${topics.missing} · topics.missing has no value in the configuration files"),
            sent("Out.out"),
        )
    }

    /** The names of a `@ConfigurationProperties` class, through its getter or a record's own method. */
    fun testAConfigurationPropertiesClass() {
        config("application.yml", "shop:\n  topics:\n    orders: shop.orders\n    paid: shop.paid")
        listener("Pay", "{\"shop.orders\", \"shop.paid\", \"refunds\"}")
        add("Topics", "private String orders; private String refunds = \"refunds\"; private String stock = \"stock\"; public String getOrders() { return orders; } public void setOrders(String o) { orders = o; } public String getRefunds() { return refunds; }",
            before = "@org.springframework.boot.context.properties.ConfigurationProperties(prefix = \"shop.topics\")")
        myFixture.addFileToProject("shop/More.java", "package shop; @org.springframework.boot.context.properties.ConfigurationProperties(\"shop.topics\") public record More(String paid) { }")
        send("kafka.send(topics.getOrders(), \"a\"); kafka.send(topics.getRefunds(), \"b\"); kafka.send(more.paid(), \"c\");", fields = "Topics topics; More more;")
        assertEquals(List(3) { "Pay.on" }, sent("Out.out").map { it.substringAfter(" → ") })
    }

    fun testNamesThatOnlyTheRunningCodeKnows() {
        listener("Pay", "\"orders\"")
        listener("Pattern", "\"unused\"")
        add("Rx", "@KafkaListener(topicPattern = \"ord.*\") public void on(String m) { }")
        add("Spel", "@KafkaListener(topics = \"#{'orders'}\") public void on(String m) { }")
        send("kafka.send(topic, \"a\"); kafka.send(topic(), \"b\"); kafka.send(\"orders-\" + topic, \"c\"); kafka.send(spel, \"d\"); kafka.sendDefault(\"e\"); kafka.send(\"ordinary\", \"f\");",
            fields = "@Value(\"#{x.y}\") String spel; String topic() { return \"orders\"; }", parameters = "String topic")
        assertEquals(
            listOf(
                "Kafka · the name comes from whoever calls Out.out", "Kafka · the name is worked out while the code runs", "Kafka · the name comes from whoever calls Out.out",
                "Kafka · the name is worked out while the code runs", "Kafka · it goes to the template's default, which the configuration files don't name",
                "Kafka ordinary · $none; 2 listeners have a name that can't be read: Rx.on, Spel.on",
            ),
            sent("Out.out"),
        )
    }

    // ---- ways to send with Kafka ----

    fun testARecordAMessageHeaderAndTheDefaultTopic() {
        config("application.yml", "spring:\n  kafka:\n    template:\n      default-topic: orders")
        listener("Pay", "\"orders\"")
        send("""
            kafka.send(new ProducerRecord<>("orders", "a"));
            ProducerRecord<String, String> record = new ProducerRecord<>("orders", "k", "b");
            kafka.send(record);
            Message<String> message = MessageBuilder.withPayload("c").setHeader(KafkaHeaders.KEY, "x").setHeader(KafkaHeaders.TOPIC, "orders").build();
            kafka.send(message);
            kafka.sendDefault("d");
        """)
        assertEquals(List(4) { "Kafka orders → Pay.on" }, sent("Out.out"))
    }

    fun testAClassOfTheProjectWithASendOfItsOwnIsNoBroker() {
        listener("Pay", "\"orders\"")
        add("Mailer", "public void send(String to, String text) { }")
        add("Out", "Mailer kafka; public void out() { kafka.send(\"orders\", \"x\"); }")
        assertEquals(emptyList<String>(), sent("Out.out"))
    }

    /** What it does with the name is in its own code. The library's `send` with a key, which it doesn't change, is one. */
    fun testATemplateOfTheProjectIsReadAsCode() {
        listener("Pay", "\"orders\"")
        myFixture.addFileToProject("shop/Eu.java", "package shop; public class Eu extends org.springframework.kafka.core.KafkaTemplate<String, String> { @Override public Object send(String topic, String data) { return null; } }")
        add("Out", "Eu kafka; public void out() { kafka.send(\"orders\", \"x\"); kafka.send(\"orders\", \"key\", \"x\"); }")
        assertEquals(listOf("Kafka orders → Pay.on"), sent("Out.out"))
    }

    /** One of these is kept for a whole branch, and typing goes on meanwhile. */
    fun testAnEditIsSeen() {
        listener("Pay", "\"orders\"")
        send("kafka.send(\"orders\", \"x\");")
        val links = MessageLinks(project)
        assertEquals(1, links.sends(method("Out.out")).single().listeners.size)
        val text = com.intellij.psi.PsiDocumentManager.getInstance(project).getDocument(method("Pay.on").containingFile)!!
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
            text.setText(text.text.replace("\"orders\"", "\"refunds\""))
            com.intellij.psi.PsiDocumentManager.getInstance(project).commitAllDocuments()
        }
        assertEquals(none, links.sends(method("Out.out")).single().why)
    }

    fun testHandlersOfOneClassAndPartitions() {
        add("Many", "@KafkaHandler public void text(String m) { } @KafkaHandler public void number(Integer m) { } public void helper() { }", before = "@KafkaListener(topics = \"orders\")")
        add("Part", "@KafkaListener(topicPartitions = @TopicPartition(topic = \"orders\", partitions = \"0\")) public void on(String m) { }")
        send("kafka.send(\"orders\", \"x\");")
        assertEquals(listOf("Kafka orders → Many.number, Many.text, Part.on"), sent("Out.out"))
    }

    /** Of the handlers of one class one runs, whichever takes the message; a listener of another class gets it as well. */
    fun testOneOfTheHandlersOfAClassRuns() {
        add("Many", "@KafkaHandler public void text(String m) { } @KafkaHandler public void number(Integer m) { }", before = "@KafkaListener(topics = \"orders\")")
        listener("Pay", "\"orders\"")
        send("kafka.send(\"orders\", \"x\");")
        val sent = MessageLinks(project).sends(method("Out.out")).single()
        val either = "one of these runs: Many.number, Many.text"
        assertEquals(listOf("Many.number" to either, "Many.text" to either), sent.conditions.map { (listener, condition) -> CallTargets.node(listener).display to condition.full }.sortedBy { it.first })
    }

    fun testListenersInTestsDontCount() {
        myFixture.addFileToProject("src/test/java/shop/PayTest.java", "package shop;\n$imports\npublic class PayTest { @KafkaListener(topics = \"orders\") public void on(String m) { } }")
        send("kafka.send(\"orders\", \"x\");")
        assertEquals(listOf("Kafka orders · $none"), sent("Out.out"))
    }

    // ---- RabbitMQ and JMS ----

    fun testTheSameNameOnAnotherBrokerIsAnotherName() {
        add("Rabbit", "@RabbitListener(queues = \"orders\") public void on(String m) { }")
        add("Jms", "@JmsListener(destination = \"orders\") public void on(String m) { }")
        listener("Kafka", "\"orders\"")
        add("Out", "KafkaTemplate<String, String> kafka; RabbitTemplate rabbit; AmqpTemplate amqp; JmsTemplate jms; public void out() { kafka.send(\"orders\", \"a\"); rabbit.convertAndSend(\"orders\", \"b\"); amqp.convertSendAndReceive(\"orders\", \"c\"); jms.convertAndSend(\"orders\", \"d\"); jms.convertAndSend(\"e\"); }")
        assertEquals(
            listOf("Kafka orders → Kafka.on", "RabbitMQ orders → Rabbit.on", "RabbitMQ orders → Rabbit.on", "JMS orders → Jms.on", "JMS · it goes to the template's default, which the configuration files don't name"),
            sent("Out.out"),
        )
    }

    fun testAnExchangeReachesTheQueuesBoundToIt() {
        fun bound(name: String, exchange: String, type: String?, key: String) = add(
            name,
            "@RabbitListener(bindings = @QueueBinding(value = @Queue(\"q-$name\"), exchange = @Exchange(name = \"$exchange\"${type?.let { ", type = \"$it\"" }.orEmpty()}), key = $key)) public void on(String m) { }",
        )
        bound("Direct", "shop", null, "{\"paid\", \"placed\"}")
        bound("Topic", "events", "topic", "\"order.*.eu\"")
        bound("Deep", "events", "topic", "\"order.#\"")
        bound("Fan", "all", "fanout", "\"\"")
        add("Queue", "@RabbitListener(queues = \"placed\") public void on(String m) { }")
        add("Out", """
            RabbitTemplate rabbit;
            public void out() {
              rabbit.convertAndSend("shop", "placed", "a"); rabbit.convertAndSend("shop", "lost", "b");
              rabbit.convertAndSend("events", "order.new.eu", "c"); rabbit.convertAndSend("events", "order", "d"); rabbit.convertAndSend("events", "order.a.b.eu", "e");
              rabbit.convertAndSend("all", "", "f"); rabbit.convertAndSend("", "placed", "g"); rabbit.convertAndSend("q-Direct", "h");
            }
        """)
        val unbound = "no listener in this project says it is bound to that exchange with that key"
        assertEquals(
            listOf(
                "RabbitMQ exchange shop, key placed → Direct.on", "RabbitMQ exchange shop, key lost · $unbound",
                "RabbitMQ exchange events, key order.new.eu → Deep.on, Topic.on", "RabbitMQ exchange events, key order → Deep.on", "RabbitMQ exchange events, key order.a.b.eu → Deep.on",
                "RabbitMQ exchange all → Fan.on", "RabbitMQ placed → Queue.on", "RabbitMQ q-Direct → Direct.on",
            ),
            sent("Out.out"),
        )
    }

    fun testATemplateWithAnExchangeOfItsOwnSendsToNoQueue() {
        add("Queue", "@RabbitListener(queues = \"placed\") public void on(String m) { }")
        add("Setup", "RabbitTemplate rabbit(RabbitTemplate made) { made.setExchange(\"shop\"); return made; }")
        add("Out", "RabbitTemplate rabbit; public void out() { rabbit.convertAndSend(\"placed\", \"a\"); }")
        assertEquals(listOf("RabbitMQ placed · a template of this application has an exchange of its own"), sent("Out.out"))
    }

    fun testQueuesAndTopicsOfJmsAreNotMixed() {
        add("Jms", "@JmsListener(destination = \"orders\") public void on(String m) { }")
        add("Setup", "JmsTemplate topics(JmsTemplate made) { made.setPubSubDomain(true); return made; }")
        add("Out", "JmsTemplate jms; public void out() { jms.convertAndSend(\"orders\", \"a\"); }")
        assertEquals(listOf("JMS orders · this application has both queues and topics, which can share a name"), sent("Out.out"))
    }

    // ---- several applications, several brokers ----

    fun testAnotherApplicationOnTheSameBrokerAndOnAnother() {
        for ((app, address) in listOf("a" to "kafka:9092", "b" to "kafka:9092", "c" to "elsewhere:9092")) config("application.yml", "spring:\n  kafka:\n    bootstrap-servers: $address\ntopic: orders", app)
        listener("Near", "\"\${topic}\"", app = "b")
        listener("Far", "\"\${topic}\"", app = "c")
        listener("Unknown", "\"orders\"", app = "d")
        send("kafka.send(topic, \"x\");", fields = "@Value(\"\${topic}\") String topic;", app = "a")
        assertEquals(listOf("Kafka orders → Near.on, Unknown.on"), sent("Out.out"))
    }

    fun testOnlyAListenerOnAnotherBrokerIsSaid() {
        config("application.yml", "spring.kafka.bootstrap-servers: kafka:9092", "a")
        config("application.yml", "spring.kafka.bootstrap-servers: elsewhere:9092", "c")
        listener("Far", "\"orders\"", app = "c")
        send("kafka.send(\"orders\", \"x\");", app = "a")
        assertEquals(listOf("Kafka orders · Far.on listens to that name on another broker"), sent("Out.out"))
    }

    /** Which of the two the template uses isn't known. */
    fun testAnApplicationWithTwoBrokers() {
        listener("Pay", "\"orders\"")
        add("Setup", "void one(java.util.Map<String, Object> m) { m.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, \"one:9092\"); } void two(java.util.Map<String, Object> m) { m.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, \"two:9092\"); }")
        send("kafka.send(\"orders\", \"x\");")
        assertEquals(listOf("Kafka orders · this application uses more than one Kafka broker"), sent("Out.out"))
    }

    fun testAListenerWithABrokerOfItsOwn() {
        config("application.yml", "spring.kafka.bootstrap-servers: kafka:9092")
        add("Pay", "@KafkaListener(topics = \"orders\", properties = \"bootstrap.servers=elsewhere:9092\") public void on(String m) { }")
        send("kafka.send(\"orders\", \"x\");")
        assertEquals(listOf("Kafka orders · Pay.on listens to that name on another broker"), sent("Out.out"))
    }

    /** The same key means the same topic only in one application. */
    fun testAKeyWithoutAValueInTwoApplications() {
        listener("Pay", "\"\${topic}\"", app = "a")
        listener("Far", "\"\${topic}\"", app = "b")
        send("kafka.send(topic, \"x\");", fields = "@Value(\"\${topic}\") String topic;", app = "a")
        assertEquals(listOf("Kafka \${topic} → Pay.on"), sent("Out.out"))
    }

    // ---- from the listener's side ----

    fun testWhoSendsToAListener() {
        listener("Pay", "\"orders\"")
        send("if (true) kafka.send(\"orders\", \"x\"); kafka.send(\"other\", \"y\");")
        add("More", "KafkaTemplate<String, String> kafka; Runnable later = () -> kafka.send(\"orders\", \"x\");")
        val found = MessageLinks(project).sendersOf(method("Pay.on"))
        assertEquals(listOf("kafka.send(\"orders\", \"x\")", "kafka.send(\"orders\", \"x\")"), found.map { it.call.text })
        assertEquals(listOf("More.java", "Out.java"), found.map { it.call.containingFile.name }.sorted())
        assertEquals(emptyList<Sent>(), MessageLinks(project).sendersOf(method("Out.out")))
    }
}
