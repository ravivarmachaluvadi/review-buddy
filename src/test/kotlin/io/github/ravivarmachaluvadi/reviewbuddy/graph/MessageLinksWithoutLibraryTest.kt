package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/** Phase 7c, with none of the libraries there (a folder opened without its build): what the imports say has to do. */
class MessageLinksWithoutLibraryTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = JAVA_21

    private fun sent(file: String, code: String): List<String> {
        val added = myFixture.addFileToProject(file, "package shop;\n" + code.trimIndent())
        return MessageLinks(project).sendsIn(added).map { sent -> sent.message.text + (sent.listeners.firstOrNull()?.let { " → ${CallTargets.node(it).display}" } ?: " · ${sent.why}") }
    }

    fun testKafka() {
        myFixture.addFileToProject("application.properties", "topic=paid")
        myFixture.addFileToProject("shop/Pay.java", "package shop; import org.springframework.kafka.annotation.KafkaListener; public class Pay { @KafkaListener(topics = \"orders\") public void on(String m) { } @KafkaListener(topics = \"paid\") public void paid(String m) { } }")
        assertEquals(
            listOf("Kafka orders → Pay.on", "Kafka paid → Pay.paid", "Kafka orders → Pay.on", "Kafka · the name is worked out while the code runs"),
            sent("shop/Out.java", """
                import static org.springframework.kafka.support.KafkaHeaders.TOPIC;
                import org.springframework.beans.factory.annotation.Value;
                import org.springframework.kafka.core.KafkaTemplate;
                import org.springframework.messaging.Message;
                import org.springframework.messaging.support.MessageBuilder;
                public class Out {
                  KafkaTemplate<String, String> kafka;
                  @Value("${'$'}{topic}") String topic;
                  void out() {
                    kafka.send("orders", "x");
                    kafka.send(topic, "x");
                    Message<String> message = MessageBuilder.withPayload("x").setHeader(TOPIC, "orders").build();
                    kafka.send(message);
                    kafka.send(Names.unknown(), "x");
                  }
                }
            """),
        )
    }

    /** Two texts can be a queue and its message, never surely an exchange and a key. */
    fun testRabbit() {
        myFixture.addFileToProject("shop/Queue.java", "package shop; import org.springframework.amqp.rabbit.annotation.RabbitListener; public class Queue { @RabbitListener(queues = \"orders\") public void on(String m) { } }")
        assertEquals(
            listOf("RabbitMQ orders → Queue.on", "RabbitMQ · the name is worked out while the code runs"),
            sent("shop/Out.java", """
                import org.springframework.amqp.core.AmqpTemplate;
                public class Out { AmqpTemplate amqp; void out() { amqp.convertAndSend("orders", "x"); amqp.convertAndSend(Names.EXCHANGE.get(), Names.KEY.get(), "x"); } }
            """),
        )
    }

    /** One text alone is the message, not the queue's name; what changes the message afterwards isn't the message. */
    fun testTheMessageIsNotTakenForAName() {
        myFixture.addFileToProject("shop/Queue.java", """
            package shop;
            import org.springframework.amqp.rabbit.annotation.RabbitListener;
            import org.springframework.jms.annotation.JmsListener;
            public class Queue {
              @RabbitListener(queues = "orders") public void on(String m) { }
              @JmsListener(destination = "orders") public void jms(String m) { }
            }
        """.trimIndent())
        val rabbit = "RabbitMQ orders → Queue.on"
        val jms = "JMS orders → Queue.jms"
        val default = "JMS · it goes to the template's default, which the configuration files don't name"
        assertEquals(
            listOf("RabbitMQ · it goes to the template's default, which isn't looked for", rabbit, rabbit, rabbit, default, default, jms, jms),
            sent("shop/Out.java", """
                import org.springframework.amqp.core.AmqpTemplate;
                import org.springframework.amqp.core.MessagePostProcessor;
                import org.springframework.jms.core.JmsTemplate;
                public class Out {
                  AmqpTemplate amqp;
                  JmsTemplate jms;
                  MessagePostProcessor later;
                  void out() {
                    amqp.convertAndSend("orders");
                    amqp.convertAndSend("orders", "x", m -> m);
                    amqp.convertAndSend("orders", "x", later);
                    amqp.convertAndSend("", "orders", "x", later);
                    jms.convertAndSend("orders");
                    jms.convertAndSend("orders", m -> m);
                    jms.convertAndSend("orders", "x", m -> m);
                    jms.send("orders", s -> null);
                  }
                }
            """),
        )
    }
}
