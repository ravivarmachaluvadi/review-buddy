package org.apache.rocketmq.client.annotation;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

@Retention(RetentionPolicy.RUNTIME)
public @interface RocketMQMessageListener {
    String topic() default ""; String tag() default "";
}
