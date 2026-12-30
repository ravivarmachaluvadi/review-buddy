package org.apache.rocketmq.spring.core;

public interface RocketMQReplyListener<T, R> {
    R onMessage(T message);
}
