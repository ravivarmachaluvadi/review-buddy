package org.springframework.kafka.annotation;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

@Retention(RetentionPolicy.RUNTIME)
@org.springframework.messaging.handler.annotation.MessageMapping
public @interface KafkaListener {
    String[] topics() default {}; String topicPattern() default ""; String id() default ""; String groupId() default "";
    String containerFactory() default ""; String[] properties() default {}; TopicPartition[] topicPartitions() default {};
}
