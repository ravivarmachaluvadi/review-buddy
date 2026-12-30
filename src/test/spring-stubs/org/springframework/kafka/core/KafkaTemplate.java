package org.springframework.kafka.core;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.messaging.Message;

public class KafkaTemplate<K, V> {
    public Object send(String topic, V data) { return null; }
    public Object send(String topic, K key, V data) { return null; }
    public Object send(ProducerRecord<K, V> record) { return null; }
    public Object send(Message<?> message) { return null; }
    public Object sendDefault(V data) { return null; }
    public void setDefaultTopic(String topic) {}
}
