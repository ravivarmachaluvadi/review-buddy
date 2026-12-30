package org.apache.rocketmq.spring.annotation;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

@Retention(RetentionPolicy.RUNTIME)
public @interface RocketMQMessageListener {
    String topic(); String consumerGroup(); String selectorExpression() default "*";
}
