package io.awspring.cloud.sqs.annotation;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

@Retention(RetentionPolicy.RUNTIME)
@org.springframework.messaging.handler.annotation.MessageMapping
public @interface SqsListener {
    String[] value() default {}; String[] queueNames() default {};
}
