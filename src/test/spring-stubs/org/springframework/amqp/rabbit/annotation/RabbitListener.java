package org.springframework.amqp.rabbit.annotation;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

@Retention(RetentionPolicy.RUNTIME)
public @interface RabbitListener {
    String[] queues() default {}; Queue[] queuesToDeclare() default {}; QueueBinding[] bindings() default {}; String id() default "";
}
