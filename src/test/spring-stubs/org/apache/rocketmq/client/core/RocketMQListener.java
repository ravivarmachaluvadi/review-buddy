package org.apache.rocketmq.client.core;

public interface RocketMQListener {
    String consume(String messageView);
}
