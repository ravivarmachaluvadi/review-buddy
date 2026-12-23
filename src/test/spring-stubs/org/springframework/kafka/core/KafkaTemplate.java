package org.springframework.kafka.core;

public class KafkaTemplate<K, V> {
    public Object send(String topic, V data) { return null; }
    public Object send(String topic, K key, V data) { return null; }
}
